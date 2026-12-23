package com.unitrading.ui

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.unitrading.DesktopSnapshotStore
import java.nio.file.Files
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TicketDefaultsUiTest {
    private val cash = TicketTerms(sl = TicketUnit.CASH, stop = "100")
    private val risk = TicketTerms(risk = "75", ceiling = "3", sl = TicketUnit.TICKS, stop = "8",
        tp = TicketUnit.R, target = "2")

    @Test fun accountCurrencyAndBrokerBoundariesSurviveRestart() = runBlocking {
        val disk = MemorySnapshotStore()
        val presets = RiskPresets(disk)
        val a = presets.id("tdv", "1", "USD")
        val b = presets.id("tdv", "2", "USD")
        assertTrue(presets.defaults.save(a, cash))
        assertTrue(presets.defaults.save(b, risk))
        val restarted = RiskPresets(disk)
        assertEquals(cash, restarted.defaults.state.value[a])
        assertEquals(risk, restarted.defaults.state.value[b])
        assertNull(restarted.defaults.state.value[restarted.id("tdv", "1", "EUR")])
        assertNull(restarted.defaults.state.value[restarted.id("rim", "1", "USD")])
        assertTrue(restarted.defaults.clear(a))
        assertEquals(mapOf(b to risk), RiskPresets(disk).defaults.state.value)
    }

    @Test fun noPricesOrInvalidEdits() = runBlocking {
        val disk = MemorySnapshotStore()
        val repo = TicketDefaults(disk)
        assertTrue(repo.save("a", risk.copy(sl = TicketUnit.PRICE, stop = "27593.00")))
        assertNull(disk.read("ticket-relative-settings-v1")?.takeIf { "27593" in it })
        assertFalse(repo.save("a", risk.copy(ceiling = "")))
        assertFalse(repo.save("a", risk.copy(stop = "-1")))
        assertFalse(repo.save("a", cash.copy(stop = "oops")))
        assertFalse(repo.save("a", risk.copy(sl = TicketUnit.CASH)))
        assertEquals(risk.copy(sl = TicketUnit.PRICE, stop = ""), TicketDefaults(disk).state.value["a"])
    }

    @Test fun selectedUnitsPersistWithoutNumbersAndPriceCanOverwriteRelativeDefaults() = runBlocking {
        val disk = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        val account = broker.accounts.first()
        fun open(id: String) = TicketEditor(RiskPresets(disk), broker, account.copy(id = id), AccountBrackets())
        val a = open("A")
        for (sl in TicketUnit.entries.filterNot { it == TicketUnit.R }) for (tp in TicketUnit.entries) {
            val modes = TicketTerms(sl = sl, tp = tp)
            assertTrue(a.presets.defaults.save(a.id, modes))
            assertEquals(TicketTerms(), open("B").terms)
            assertEquals(modes, open("A").terms)
        }
        assertTrue(a.presets.defaults.save(a.id, TicketTerms()))
        assertEquals(TicketTerms(), open("A").presets.defaults.state.value[a.id])
        assertFalse(a.presets.defaults.save(a.id, TicketTerms(sl = TicketUnit.R)))
        assertTrue(a.presets.defaults.clear(a.id))
        assertNull(open("A").presets.defaults.state.value[a.id])
    }

    @Test fun savedModesSurviveSwitchingAndOpeningANewDesktopStore() = runDesktopComposeUiTest(width = 1440, height = 960) {
        val directory = Files.createTempDirectory("ticket-modes")
        try {
            val broker = RiskFixture(children = listOf(AccountInfo("100", "A"), AccountInfo("200", "B")))
            val runtime = TradingRuntime(DesktopSnapshotStore(directory), listOf(broker)).apply { paused.value = true }
            runBlocking {
                InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) }
                runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING)
            }
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
            }
            fun open() {
                if (onAllNodesWithTag("order-sl-unit").fetchSemanticsNodes().isEmpty()) onNodeWithTag("rail-order").performClick()
            }
            fun switch(id: String) {
                onNodeWithTag("quick-account-picker").performClick()
                onNodeWithTag("quick-account-$id").performClick()
                waitForIdle()
                open()
            }
            fun save() {
                onNodeWithTag("ticket-settings-save").performScrollTo().performClick()
                onNodeWithTag("ticket-settings-confirm").performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("ticket-settings-confirm").fetchSemanticsNodes().isEmpty() }
            }
            open()
            onNodeWithTag("order-sl-unit").performScrollTo().performClick()
            onNodeWithTag("order-sl-TICKS").performClick()
            onNodeWithTag("order-sl").performScrollTo().performTextReplacement("14")
            onNodeWithTag("order-tp-unit").performScrollTo().performClick()
            onNodeWithTag("order-tp-R").performClick()
            save()
            switch("200")
            onNodeWithTag("order-sl-unit").assertTextContains("价格")
            onNodeWithTag("order-tp-unit").assertTextContains("价格")
            onNodeWithTag("order-tp-unit").performScrollTo().performClick()
            onNodeWithTag("order-tp-CASH").performClick()
            save()
            switch("100")
            onNodeWithTag("order-sl").assertTextContains("14")
            onNodeWithTag("order-tp").assertTextContains("2")
            val restart = RiskPresets(DesktopSnapshotStore(directory))
            val accounts = broker.catalog.value.accounts
            val first = TicketEditor(restart, broker, accounts.first { it.id == "100" }, AccountBrackets())
            val second = TicketEditor(restart, broker, accounts.first { it.id == "200" }, AccountBrackets())
            assertEquals(TicketTerms(sl = TicketUnit.TICKS, stop = "14", tp = TicketUnit.R, target = "2"), first.terms)
            assertEquals(TicketTerms(tp = TicketUnit.CASH), second.terms)
            assertTrue(broker.source.placed.isEmpty())
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun entryStaysCenteredAsTheTicketGrowsAndShrinks() = runDesktopComposeUiTest(width = 1100, height = 940) {
        val broker = OfflineOrderBroker()
        val editor = TicketEditor(RiskPresets(MemorySnapshotStore()), broker, broker.accounts.first(), AccountBrackets())
        val width = mutableStateOf(330)
        val kind = mutableStateOf(OrderKind.LIMIT)
        setContent {
            TradingTheme {
                DesktopTicket(editor, broker.spec, Quote(8152, 8154, 0), broker.capabilities,
                    OrderDraft(kind = kind.value, quantity = "1", entry = "81.53"), {}, null, false, {},
                    Modifier.width(width.value.dp).height(900.dp), broker.descriptor.environment, QuantityCapacityState(),
                    null, false, null, null, "A", "Demo", null)
            }
        }
        for (mode in listOf(OrderKind.LIMIT, OrderKind.STOP)) for (w in listOf(330, 520, 820, 360)) {
            runOnIdle { kind.value = mode; width.value = w }
            waitForIdle()
            val row = onNodeWithTag("order-entry-row").fetchSemanticsNode().boundsInRoot
            val field = onNodeWithTag("order-entry").assertTextContains("81.53").fetchSemanticsNode().boundsInRoot
            assertEquals(row.center.x, field.center.x, 1f, "width $w, $mode")
        }
    }

    @Test fun failedWriteDoesNotReplaceLastGoodValue() = runBlocking {
        val disk = MemorySnapshotStore()
        assertTrue(TicketDefaults(disk).save("a", cash))
        val repo = TicketDefaults(object : SnapshotStore by disk {
            override fun write(key: String, value: String) = error("full")
        })
        assertFalse(repo.save("a", risk))
        assertEquals(cash, repo.state.value["a"])
    }

    @Test fun manualSaveAndRestartNeverSubmit() = runDesktopComposeUiTest(width = 360, height = 640) {
        val disk = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        fun fresh() = TicketEditor(RiskPresets(disk), broker, broker.accounts.first(), AccountBrackets())
        val editor = fresh().apply { terms = cash }
        setContent { TradingTheme { SaveTicketSettings(editor, broker.spec, OrderDraft(quantity = "1"), false) } }
        onNodeWithTag("ticket-settings-save").performClick()
        onNodeWithTag("ticket-settings-confirm").performClick()
        waitUntil(timeoutMillis = 5000) { editor.presets.defaults.state.value[editor.id] == cash }
        assertEquals(cash, fresh().terms)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun narrowReviewShowsQuantityAndPreventsInvalidSubmit() = runDesktopComposeUiTest(width = 320, height = 460) {
        val broker = OfflineOrderBroker()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.2f)) {
                TradingTheme {
                    OrderReviewCard(true, broker.spec, Side.BUY, OrderKind.LIMIT, 400, 550000, 550000,
                        null, null, "account", "login", "Demo", "@TEST", false, false, {}, { error("invalid") },
                        OrderPreview(null, errors = listOf("offline error")))
                }
            }
        }
        onNodeWithTag("confirm-action").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("confirm-error").performScrollTo().assertIsDisplayed()
        onNodeWithTag("cancel-order-review").assertIsDisplayed()
    }

    @Test fun authorsAccessAndIcons() {
        val mine = Listing(1, "NW Gauss", true, "protected")
        assertTrue(mine.matchesCatalog(" li ", "protected", true, "Alice"))
        assertFalse(mine.matchesCatalog("Gauss", "invite", true, "Alice"))
        assertFalse(mine.copy(mine = false).matchesCatalog("NW", "", true, "Alice"))
        assertTrue(mine.copy(mine = false, author = "Bob").matchesCatalog("BOB", "", false, "Alice"))
        with(SettingsGlyph) {
            val icons = listOf(theme, language, font, layout, session, sample, timezone, candles, template, label,
                watermark, history, divider, cache, replay)
            assertEquals(15, icons.map { it.name }.distinct().size)
        }
    }

    @Test fun appearanceAndCachePanel() = runDesktopComposeUiTest(width = 1440, height = 930) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
        }
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        onNodeWithTag("settings-chart-section").assertExists()
        onNodeWithTag("settings-candle-cache").performScrollTo().performClick()
        onNodeWithTag("candle-cache-count-input").performTextReplacement("1")
        onNodeWithTag("candle-cache-count-save").assertIsNotEnabled()
        onNodeWithTag("candle-cache-search").performTextReplacement("NO_MATCH")
        onNodeWithTag("candle-cache-sort").performClick()
        onNodeWithTag("candle-cache-delete").assertIsNotEnabled()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun portraitTabletReplayPanelCanCollapse() = runDesktopComposeUiTest(width = 768, height = 1024) {
        val spec = OfflineOrderBroker().spec
        val bars = (0..30).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingTheme {
                    HistoricalReplayDialog(ReplayInput(spec, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList()),
                        tablet = true) {}
                }
            }
        }
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-order-ticket").assertIsDisplayed()
        onNodeWithTag("ticket-settings-save").assertDoesNotExist()
        onNodeWithTag("replay-order-collapse").performClick()
        onNodeWithTag("replay-order-ticket").assertDoesNotExist()
    }
}
