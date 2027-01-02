package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import com.unitrading.DesktopSnapshotStore
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.rithmic.RmsTicketFixture
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class RithmicRatioUiTest {
    @Test fun pfFilesUseAnIndependentNamespaceAndPreserveExactAccountIdentity() {
        val directory = Files.createTempDirectory("rms-pf")
        try {
            runBlocking {
                val disk = DesktopSnapshotStore(directory)
                val pf = LocalRithmicPfStore(disk)
                val first = "paper/LucidTrading/example.user/fcm/ib/ACC1"
                val other = "paper/LucidTrading/example-user/fcm/ib/ACC1"
                pf.write(first, "first")
                pf.write(other, "second")
                val restored = LocalRithmicPfStore(DesktopSnapshotStore(directory))
                assertEquals("first", restored.read(first))
                assertEquals("second", restored.read(other))
                assertNull(restored.read(first.replace("ACC1", "ACC2")))
                assertNull(restored.read(first.replace("paper", "live")))
                assertNull(restored.read(first.replace("ib/", "ib2/")))
                assertEquals(2, disk.keys().size)
                assertTrue(disk.keys().all { it.matches(Regex("rithmic-pf-v1-[a-f0-9]{64}")) })
                assertNull(LocalRithmicRatios(disk).read(first, "ACC1"))
                assertTrue(OrderCapacityCache(disk).entries.value.isEmpty())
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun pfReferenceClearsOnSwitchAndLabelsHistorySeparately() = runDesktopComposeUiTest(width = 380, height = 180) {
        val first = MutableSharedFlow<CapacityReference?>(replay = 1)
        val second = MutableSharedFlow<CapacityReference?>(replay = 1)
        val estimate = CapacityReference("RITHMIC_PF_LOCAL", "LucidTrading · 本地估算可开 17 张", 17)
        val historical = CapacityReference("RITHMIC_PF_HISTORY", "LucidTrading · 历史空仓上限 1 张，仅供参考")
        first.tryEmit(estimate)
        var source by mutableStateOf(first)
        var language by mutableStateOf(UiLanguage.CHINESE)
        setContent {
            TradingTheme {
                CompositionLocalProvider(LocalLanguage provides language) { RithmicPfReference(source) }
            }
        }
        fun row() = onNodeWithTag("rithmic-pf-reference")
        row().assertTextEquals(estimate.message)
        runOnIdle { source = second }
        row().assertDoesNotExist()
        runOnIdle { first.tryEmit(estimate.copy(remainingNative = 22)) }
        row().assertDoesNotExist()
        runOnIdle { second.tryEmit(historical) }
        row().assertTextEquals(historical.message)
        runOnIdle { language = UiLanguage.ENGLISH }
        row().assertTextEquals("LucidTrading · Previous flat-account limit 1 contract, reference only")
        runOnIdle { second.tryEmit(estimate.copy(message = estimate.message + " · 本次会话有效")) }
        row().assertTextEquals("LucidTrading · Estimated room 17 contracts · This session only")
        runOnIdle { second.tryEmit(null) }
        row().assertDoesNotExist()
    }

    @Test fun perLoginAndAccountChoiceSurvivesReopeningDesktopStorage() {
        val directory = Files.createTempDirectory("rms-accounts")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            runBlocking {
                val saved = LocalRithmicRatios(DesktopSnapshotStore(directory))
                val f = RmsTicketFixture(scope, saved)
                f.broker.connect()
                f.broker.setMicroRatio("ACC1", 4)
                val key = f.broker.descriptor.id
                assertEquals(4, saved.read(key, "ACC1"))
                assertNull(saved.read("other-$key", "ACC1"))
                assertNull(saved.read(key, "ACC2"))
                assertFailsWith<IllegalArgumentException> { f.broker.setMicroRatio("ACC1", 0) }
                assertFailsWith<IllegalArgumentException> { f.broker.setMicroRatio("ACC1", 101) }
                f.broker.disconnect()
                val reopened = LocalRithmicRatios(DesktopSnapshotStore(directory))
                val g = RmsTicketFixture(scope, reopened)
                g.broker.connect()
                val req = OrderRequest("MNQZ6", Side.BUY, OrderKind.MARKET, 100)
                assertEquals(800, g.broker.openSession("ACC1").orderCapacity(req).maximumLotsHundredths)
                assertEquals(2000, g.broker.openSession("ACC2").orderCapacity(req).maximumLotsHundredths)
                g.broker.setMicroRatio("ACC1", null)
                assertNull(LocalRithmicRatios(DesktopSnapshotStore(directory)).read(key, "ACC1"))
                g.broker.disconnect()
            }
        } finally { scope.cancel(); directory.toFile().deleteRecursively() }
    }

    @Test fun realDesktopTicketRecalculatesAfterSaveSwitchAndManualRefresh() = runDesktopComposeUiTest(width = 475, height = 950) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val disk = MemorySnapshotStore()
        val ratios = LocalRithmicRatios(disk)
        val fixture = RmsTicketFixture(scope, ratios)
        val broker = fixture.broker
        try {
            runBlocking {
                broker.connect()
                broker.searchInstruments("MNQ")
                broker.watch("MNQZ6", Timeframe.M5)
            }
            waitUntil(timeoutMillis = 5_000) { broker.instruments.any { it.symbol == "@MNQ" && it.tradeSymbol == "MNQZ6" } }
            val spec = broker.instruments.first { it.symbol == "@MNQ" }
            val cache = OrderCapacityCache(disk)
            val pluginId = broker.descriptor.id
            val key = OrderCapacityCache.key(pluginId, "ACC1", "MNQZ6", Side.BUY)
            runBlocking { cache.put(key, CachedCapacity(200)) }
            val draft = OrderDraft(quantity = "1", side = Side.BUY)
            val order = OrderRequest("MNQZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MNQ")
            var selected by mutableStateOf("ACC1")
            var state = QuantityCapacityState()
            val presets = RiskPresets(disk)
            setContent {
                val session = remember(selected) { broker.openSession(selected) }
                val account by key(session) { session.state.collectAsState() }
                val editor = remember(session) { TicketEditor(presets, broker, session.account, AccountBrackets()) }
                val (capacity, refresh) = rememberQuantityCapacity(cache, pluginId, session, spec, draft, account, true, false)
                state = capacity
                TradingTheme {
                    DesktopTicket(editor, spec, broker.market.value.quotes["MNQZ6"], broker.capabilities, draft,
                        {}, session.preview(order), false, {}, Modifier.fillMaxSize(), broker.descriptor.environment, capacity,
                        refresh, false, {}, order, session.account.name, "Rithmic", null)
                }
            }
            fun expect(lots: Long) {
                waitUntil(timeoutMillis = 8_000) {
                    !state.loading && state.checkedMaximum == lots * 100 &&
                        onAllNodes(hasTestTag("capacity-confirm-status") and hasText("$lots 张", substring = true))
                            .fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                onNodeWithTag("capacity-confirm-status").assertTextContains("$lots 张", substring = true)
            }
            fun click(tag: String) { onNodeWithTag(tag).performClick() }
            expect(20)
            onNodeWithTag("rithmic-pf-reference").assertDoesNotExist()
            val calls = fixture.accountRequests to fixture.productRequests
            onNodeWithTag("rithmic-ratio-status", useUnmergedTree = true).assertTextContains("10", substring = true)
            click("rithmic-ratio")
            click("rithmic-ratio-manual")
            onNodeWithTag("rithmic-ratio-value").performTextReplacement("0")
            onNodeWithTag("rithmic-ratio-save").assertIsNotEnabled()
            onNodeWithTag("rithmic-ratio-value").performTextReplacement("5")
            click("rithmic-ratio-save")
            expect(10)
            assertEquals(5, runBlocking { ratios.read(pluginId, "ACC1") })
            runOnIdle { selected = "ACC2" }
            expect(20)
            runOnIdle { selected = "ACC1" }
            expect(10)
            click("rithmic-ratio")
            click("rithmic-ratio-auto")
            click("rithmic-ratio-save")
            expect(20)
            assertEquals(calls, fixture.accountRequests to fixture.productRequests)
            fixture.setSingleOrderCap(2)
            click("capacity-refresh")
            expect(2)
            assertEquals(calls.first + 1, fixture.accountRequests)
            assertEquals(calls.second + 1, fixture.productRequests)
            assertEquals(0, fixture.orders)
        } finally { broker.disconnect(); scope.cancel() }
    }
}
