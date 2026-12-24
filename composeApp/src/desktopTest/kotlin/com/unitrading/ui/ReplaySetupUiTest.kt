package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.graphics.toAwtImage
import com.unitrading.app.UiLanguage
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ReplayHistoryCache
import com.unitrading.app.plus
import com.unitrading.broker.*
import com.unitrading.chart.ReplayDailyLoss
import com.unitrading.chart.ReplayDrawdown
import com.unitrading.chart.parseChartTime
import kotlinx.coroutines.awaitCancellation
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ReplaySetupUiTest {
    @get:Rule val compose = createComposeRule()
    @Test fun fixedArchiveGridResolvesOnlySelectedMissingProductsAndKeepsBrokerSymbols() {
        val data = OfflineOrderBroker(replaySymbols = true)
        val searches = mutableListOf<String>()
        val broker = object : BrokerPlugin by data {
            override suspend fun searchInstruments(query: String) {
                searches += query
                if (query == "ES") {
                    val found = data.spec.copy(symbol = "ES1!", priceDecimals = 3)
                    data.catalog.value = data.catalog.value.copy(instruments = data.instruments + found)
                }
            }
        }
        var language by mutableStateOf(UiLanguage.ENGLISH)
        compose.setContent {
            CompositionLocalProvider(LocalLanguage provides language) {
                TradingTheme {
                    ReplaySetupDialog(broker, remember { ReplayHistoryCache(archive = data.replayArchive) { data.time } },
                        data.instruments + data.spec.copy(symbol = "MES1!"), data.spec, ChartTimeZone.SHANGHAI,
                        data.time, Timeframe.M5, onDismiss = {}, onReady = { error("No replay requested") })
                }
            }
        }
        compose.onNodeWithTag("replay-assets").performScrollTo().performClick()
        compose.onNodeWithTag("replay-setup-timezone-value").assertTextContains("Shanghai", substring = true)
        val roots = listOf("ES", "NQ", "GC", "CL", "MES", "MNQ", "MGC", "MCL")
        val grid = compose.onAllNodes(hasAnyAncestor(hasTestTag("replay-assets-panel")) and hasClickAction()).fetchSemanticsNodes()
        assertEquals(roots.map { "replay-select-@$it" }, grid.map { it.config[SemanticsProperties.TestTag] })
        for (root in roots) compose.onNodeWithTag("replay-select-@$root").assertTextEquals(root)
        compose.onNodeWithTag("replay-select-@MES").assertIsSelected()
        compose.onNodeWithTag("replay-select-@MNQ").performClick().assertIsSelected()
        compose.runOnIdle { assertTrue(searches.isEmpty()) }
        compose.onNodeWithTag("replay-select-@NQ").performClick().assertIsNotSelected()
        compose.onNodeWithTag("replay-load-error").assertTextContains("Continuous contract unavailable", substring = true)
        compose.onNodeWithTag("replay-select-@ES").performClick().assertIsSelected()
        compose.onNodeWithText("ES1!", substring = true).assertExists()
        compose.onNodeWithTag("replay-begin").assertIsNotEnabled()
        compose.runOnIdle { language = UiLanguage.CHINESE }
        compose.onNodeWithTag("replay-select-@ES").assertIsSelected().performClick()
        compose.onNodeWithTag("replay-begin").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf("NQ", "ES"), searches)
            assertTrue(data.placed.isEmpty())
        }
    }

    @Test fun changingLanguageKeepsTheSelectedDrawdownAndUsesCompactEnglishLabels() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val cache = ReplayHistoryCache(archive = broker.replayArchive) { broker.time }
        var language by mutableStateOf(UiLanguage.CHINESE)
        compose.setContent {
            CompositionLocalProvider(LocalLanguage provides language) {
                TradingTheme {
                    ReplaySetupDialog(broker, cache, broker.instruments, broker.spec, ChartTimeZone.SHANGHAI,
                        broker.time, Timeframe.M5, onDismiss = {}, onReady = { error("No replay requested") })
                }
            }
        }
        compose.onNodeWithTag("replay-toggle-rules").performScrollTo().performClick()
        compose.onNodeWithTag("replay-overnight-allow").performScrollTo()
        val fixed = compose.onNodeWithTag("replay-drawdown-STATIC")
        val eod = compose.onNodeWithTag("replay-drawdown-EOD")
        val tdd = compose.onNodeWithTag("replay-drawdown-TDD")
        fixed.assertTextEquals("静态")
        eod.assertTextEquals("日终追踪").assertIsSelected()
        tdd.performScrollTo().assertTextEquals("浮动追踪").performClick()
        compose.runOnIdle { language = UiLanguage.ENGLISH }
        fixed.assertTextEquals("Static")
        eod.assertTextEquals("EOD").assertIsNotSelected()
        val last = tdd.assertTextEquals("TDD").assertIsSelected().fetchSemanticsNode()
        assertTrue(last.boundsInRoot.width >= last.size.width - 1f, "The full TDD chip should fit on desktop")
        fixed.performScrollTo().performClick()
        compose.runOnIdle { language = UiLanguage.CHINESE }
        fixed.assertTextEquals("静态").assertIsSelected()
        tdd.assertTextEquals("浮动追踪").assertIsNotSelected()
    }

    @Test fun defaultsAndNoDailyStopFollowTotalLoss() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val ready = AtomicReference<ReplayPrepared?>(null)
        compose.setContent { TradingTheme {
            ReplaySetupDialog(broker, ReplayHistoryCache(archive = broker.replayArchive) { broker.time }, broker.instruments, broker.spec,
                ChartTimeZone.SHANGHAI, broker.time, Timeframe.M5, onDismiss = {}, onReady = { ready.set(it) })
        } }
        compose.onNodeWithTag("replay-toggle-rules").performScrollTo().performClick()
        compose.onNodeWithTag("replay-overnight-allow").performScrollTo()
        compose.onNodeWithTag("replay-daily-soft").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("replay-drawdown-EOD").assertIsSelected()
        compose.onNodeWithTag("replay-daily-loss").performScrollTo().assertIsEnabled().assertTextContains("1000")
        compose.onNodeWithTag("replay-daily-none").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("replay-daily-loss").performScrollTo().assertIsNotEnabled().assertTextContains("2000")
        compose.onNodeWithTag("replay-total-loss").performTextClearance()
        compose.onNodeWithTag("replay-total-loss").performTextInput("3500")
        compose.onNodeWithTag("replay-daily-loss").assertTextContains("3500")
        compose.onNodeWithTag("replay-daily-soft").performScrollTo().performClick()
        compose.onNodeWithTag("replay-daily-loss").performScrollTo().assertIsEnabled().assertTextContains("1000")
        compose.onNodeWithTag("replay-daily-none").performScrollTo().performClick()
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { ready.get() != null }
        val prepared = assertNotNull(ready.get())
        val window = prepared.windows.getValue(broker.spec.symbol)
        val counts = window.before.counts + window.after.counts
        assertEquals(window.candles.size, counts.fromBroker)
        compose.onNodeWithTag("replay-minute-history-${broker.spec.symbol}").performScrollTo()
            .assertTextContains("券商返回 ${counts.fromBroker} 根", substring = true)
        val risk = prepared.riskConfig
        assertEquals(ReplayDailyLoss.NONE, risk.dailyLossMode)
        assertEquals(ReplayDrawdown.EOD, risk.mode)
        assertEquals(3_500_000_000L, risk.maxDailyLossMicros)
        assertEquals(risk.maxDrawdownMicros, risk.maxDailyLossMicros)
    }

    @Test fun randomStartFillsBothDateFieldsBeforeReplayBegins() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val zone = ChartTimeZone.SHANGHAI
        val today = Instant.fromEpochMilliseconds(broker.time).toLocalDateTime(TimeZone.of(zone.zoneId)).date
        var opened = false
        compose.setContent { TradingTheme {
            ReplaySetupDialog(broker, ReplayHistoryCache(archive = broker.replayArchive) { broker.time }, broker.instruments, broker.spec,
                zone, broker.time, Timeframe.M1, onDismiss = {}, onReady = { opened = true })
        } }
        compose.onNodeWithTag("replay-random-dates").performScrollTo().assertIsEnabled().performClick()
        fun date(tag: String) = LocalDate.parse(compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        val from = date("replay-range-start-value")
        val to = date("replay-range-end-value")
        assertTrue(from in LocalDate(2026, 11, 1)..today && to in LocalDate(2026, 11, 1)..today)
        assertTrue(from < to)
        assertFalse(opened)
    }

    @Test fun startTimeAndReplayZoneSetTheExactMinuteAndKeepWarmupSeparate() {
        val base = OfflineOrderBroker(replaySymbols = true)
        val expectedStart = assertNotNull(parseChartTime("2026-12-02 15:30", "UTC"))
        val bars = (-1L..1L).map { Candle(expectedStart + it * Timeframe.M1.millis, 550_000, 550_025, 549_975, 550_000) }
        val broker = object : BrokerPlugin by base {
            override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long) =
                HistoricalRangeResult(bars.filter { it.timeMs in startMs until endMs })
        }
        val store = MemorySnapshotStore()
        val preferences = ChartPreferencesController(store)
        val ready = AtomicReference<ReplayPrepared?>(null)
        compose.setContent { TradingTheme {
            ReplaySetupDialog(broker, ReplayHistoryCache(archive = base.replayArchive) { base.time }, broker.instruments, base.spec,
                ChartTimeZone.SHANGHAI, base.time, Timeframe.M1, saveReplayTimeZone = preferences::setReplayTimeZone,
                onDismiss = {}, onReady = { ready.set(it) })
        } }
        compose.onNodeWithTag("replay-setup-timezone").performScrollTo().performClick()
        compose.onNodeWithTag("replay-timezone-CHICAGO").performScrollTo().performClick()
        compose.onNodeWithTag("replay-setup-timezone-value").assertTextContains("芝加哥", substring = true)
        compose.onNodeWithTag("replay-range-start").performScrollTo().performClick()
        compose.onNodeWithTag("replay-calendar-next-month").performClick()
        compose.onNodeWithTag("replay-calendar-2026-12-02").performClick()
        compose.onNodeWithTag("replay-start-time").performScrollTo().performClick()
        compose.onNodeWithTag("replay-start-hour").performTextReplacement("24")
        compose.onNodeWithTag("replay-start-time-apply").assertIsNotEnabled()
        compose.onNodeWithTag("replay-start-hour").performTextReplacement("09")
        compose.onNodeWithTag("replay-start-minute").performTextReplacement("30")
        compose.onNodeWithTag("replay-start-time-apply").performClick()
        compose.onNodeWithTag("replay-start-time-value").assertTextContains("09:30")
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { ready.get() != null }
        val result = assertNotNull(ready.get())
        assertEquals(ChartTimeZone.CHICAGO, result.zone)
        assertEquals(expectedStart, result.range.start)
        val window = result.windows.getValue(base.spec.symbol)
        assertEquals(listOf(bars.first()), window.before.candles)
        assertEquals(bars.drop(1), window.after.candles)
        val restored = ChartPreferencesController(store).preferences.value
        assertEquals(ChartTimeZone.CHICAGO, restored.replayTimeZone)
        assertEquals(ChartTimeZone.SHANGHAI, restored.chartTimeZone)
    }

    @Test fun setupOmitsOnlyTheRequestedExplanations() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        compose.setContent { TradingTheme {
            ReplaySetupDialog(broker, ReplayHistoryCache(archive = broker.replayArchive) { broker.time }, broker.instruments, broker.spec,
                ChartTimeZone.SHANGHAI, broker.time, Timeframe.M5, onDismiss = {}, onReady = {})
        } }
        compose.onNodeWithText("分钟行情按图表时区读取，日线使用券商交易日。", substring = true).assertDoesNotExist()
        compose.onNodeWithText("触及日亏损后，本次考核失败。", substring = true).assertDoesNotExist()
        compose.onNodeWithText("触及日亏损后暂停开仓并撤销挂单，下一交易日恢复。", substring = true).assertDoesNotExist()
        compose.onNodeWithText("交易日按芝加哥时间 17:00 切换", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("replay-toggle-rules").performScrollTo().performClick()
        compose.onNodeWithTag("replay-overnight-allow").performScrollTo().assertExists()
        compose.onNodeWithTag("replay-use-cache").performScrollTo().assertExists()
        compose.onNodeWithText("0%").assertExists()
        compose.onNodeWithTag("replay-consistency").performScrollTo().performClick()
        listOf(0, 20, 30, 40, 50).forEach { compose.onNodeWithTag("replay-consistency-$it").assertExists() }
        compose.onNodeWithTag("replay-consistency-40").performClick()
        compose.onNodeWithText("40%").assertExists()
        val folder = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "composeApp/build/replay-consistency-ui").also { it.mkdirs() }
        ImageIO.write(compose.onNodeWithTag("replay-setup").captureToImage().toAwtImage(), "png", File(folder, "setup.png"))
    }
    @Test fun failedLoadStaysOnSetupAndAllowsRetry() {
        val base = OfflineOrderBroker(replaySymbols = true)
        val broker = object : BrokerPlugin by base {
            override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long) =
                HistoricalRangeResult(emptyList())
        }
        val ready = AtomicBoolean(false)
        compose.setContent { TradingTheme {
            ReplaySetupDialog(broker, ReplayHistoryCache(archive = base.replayArchive) { base.time }, broker.instruments, base.spec,
                ChartTimeZone.SHANGHAI, base.time, Timeframe.M5, onDismiss = {}, onReady = { ready.set(true) })
        } }
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("replay-load-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("replay-load-error").assertTextContains("没有已收线的", substring = true)
        compose.onNodeWithTag("replay-begin").assertIsEnabled()
        compose.onNodeWithTag("replay-setup").assertExists()
        assertFalse(ready.get())
    }
    @Test fun cancellingTheLoadNeverOpensReplay() {
        val base = OfflineOrderBroker(replaySymbols = true)
        val started = AtomicInteger(0)
        val cancelled = AtomicInteger(0)
        val ready = AtomicBoolean(false)
        val dismissed = AtomicBoolean(false)
        val broker = object : BrokerPlugin by base {
            override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
                started.incrementAndGet()
                try { awaitCancellation() } finally { cancelled.incrementAndGet() }
            }
        }
        compose.setContent { TradingTheme {
            var open by remember { mutableStateOf(true) }
            if (open) ReplaySetupDialog(broker, ReplayHistoryCache(archive = base.replayArchive) { base.time }, broker.instruments, base.spec,
                ChartTimeZone.SHANGHAI, base.time, Timeframe.M5,
                onDismiss = { dismissed.set(true); open = false }, onReady = { ready.set(true) })
        } }
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { started.get() > 0 }
        compose.onNodeWithText("取消加载").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { dismissed.get() && cancelled.get() > 0 }
        compose.onNodeWithTag("replay-setup").assertDoesNotExist()
        assertFalse(ready.get())
    }
}
