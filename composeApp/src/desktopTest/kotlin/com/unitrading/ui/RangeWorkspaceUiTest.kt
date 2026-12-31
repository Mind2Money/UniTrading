package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.ChartSession
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class RangeWorkspaceUiTest {
    private class Broker(val timeBroker: OfflineOrderBroker = OfflineOrderBroker()) : BrokerPlugin by timeBroker, RangeChartFeed {
        override val rangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
        val watched = mutableListOf<Set<RangeSeries>>()
        override fun watchRangeCharts(series: Set<RangeSeries>) {
            watched += series
            val before = rangeCharts.value
            rangeCharts.value = series.associateWith { key ->
                before[key] ?: RangeChartSnapshot(
                    candles = (0..39).map { i ->
                        val at = timeBroker.time - 60_000 + i / 2 * 2_000
                        RangeCandle("bar-$i", at, 549975, 550125, 549950, 550075, 8)
                    },
                    requestedAtMs = timeBroker.time, subscribed = true, historyBars = 40,
                )
            }
        }
        override fun retryRangeChart(series: RangeSeries) {}
        fun update(series: RangeSeries) {
            val before = rangeCharts.value.getValue(series)
            val last = before.candles.last()
            val next = last.copy(key = "new", high = 550975, close = 550925)
            rangeCharts.value = rangeCharts.value + (series to before.copy(candles = before.candles + next,
                liveUpdates = 1, lastLiveAtMs = timeBroker.time))
        }
    }

    @Test fun desktopRangeTabsShareDuplicatesAndRenderTheirOwnBars() = verify(ChartPlatform.DESKTOP)
    @Test fun tabletRangeTabsShareDuplicatesAndRenderTheirOwnBars() = verify(ChartPlatform.ANDROID)
    @Test fun ipadRangeTabsShareDuplicatesAndRenderTheirOwnBars() = verify(ChartPlatform.IOS)
    @Test fun narrowPhoneCanLeaveLegacyRangeButCannotSelectOrAddRange() = runDesktopComposeUiTest(width = 400, height = 800) {
        val store = MemorySnapshotStore().apply {
            write("chart-v1", """{"chartRangeTicks":{"main":2000},"customRangeTicks":[8,2000]}""")
        }
        val broker = Broker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(400.dp, 800.dp)) { TradingScreen(runtime) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 2000) in broker.rangeCharts.value }
        onNodeWithText("2000r").assertExists()
        onNodeWithTag("range-inline-menu").assertDoesNotExist()
        onNodeWithTag("interval-menu").performClick()
        onNodeWithTag("phone-period-range").assertDoesNotExist()
        onNodeWithTag("phone-quick-5").performClick()
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.isEmpty() }
        onNodeWithTag("interval-menu").performClick()
        onNodeWithTag("phone-period-all").performClick()
        onNodeWithText("Range").assertDoesNotExist()
        onNodeWithTag("interval-group-range").assertDoesNotExist()
        onNodeWithTag("range-custom-ticks").assertDoesNotExist()
        onNodeWithTag("range-option-2000").assertDoesNotExist()
        assertTrue(broker.timeBroker.placed.isEmpty())
    }
    @Test fun narrowTabletCanSwitchBetweenRangeAndTime() = verifyNarrow(800, 600, ChartPlatform.ANDROID)

    @Test fun desktopSessionsFollowTimeAndRangeTabs() = verifyRangeSessionTabs(ChartPlatform.DESKTOP)
    @Test fun androidTabletSessionsFollowTimeAndRangeTabs() = verifyRangeSessionTabs(ChartPlatform.ANDROID)
    @Test fun ipadSessionsFollowTimeAndRangeTabs() = verifyRangeSessionTabs(ChartPlatform.IOS)

    private fun verifyRangeSessionTabs(platform: ChartPlatform) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val broker = Broker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, listOf("TESTZ6", "OTHRZ6"))
        val windows = FakePanelWindows()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform,
                LocalPanelWindowHost provides windows.takeIf { platform == ChartPlatform.DESKTOP }) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        fun chooseRth() {
            onNodeWithTag("chart-session-menu").performScrollTo().performClick()
            onNodeWithTag("chart-session-REGULAR").performClick()
        }
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH")
        chooseRth()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("main") == ChartSession.REGULAR }
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        if (onAllNodesWithTag("workspace-blank").fetchSemanticsNodes().isNotEmpty()) onNodeWithTag("workspace-blank").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("chart-symbol").assertIsDisplayed().performClick()
        onNodeWithTag("symbol-option-OTHRZ6").performClick()
        chooseRth()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("c1") == ChartSession.REGULAR }
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        onNodeWithTag("range-option-10").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            runtime.chartPreferences.preferences.value.sessionForChart("c1") == ChartSession.ELECTRONIC &&
                RangeSeries("OTHRZ6", 10) in broker.rangeCharts.value
        }
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH")
        chooseRth()
        onNodeWithTag("chart-session-range-notice").assertIsDisplayed()
        assertEquals(ChartSession.ELECTRONIC, runtime.chartPreferences.preferences.value.sessionForChart("c1"))
        onNodeWithText("确定").performClick()
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("RTH")
        assertEquals(ChartSession.REGULAR, runtime.chartPreferences.preferences.value.sessionForChart("main"))
        assertTrue(RangeSeries("OTHRZ6", 10) in broker.rangeCharts.value, "Background Range tab must remain subscribed")
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH")
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        chooseRth()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("c1") == ChartSession.REGULAR }
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(store).preferences.value.sessionForChart("c1"))
        assertEquals(ChartSession.REGULAR, ChartPreferencesController(store).preferences.value.sessionForChart("main"))
        assertTrue(broker.timeBroker.placed.isEmpty())
    }

    @Test fun restoredLegacyRangeAndRthIsNormalizedToEth() = runDesktopComposeUiTest(width = 700, height = 600) {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"chartSessions":{"main":"REGULAR"},"chartRangeTicks":{"main":10}}""")
        val broker = Broker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(700.dp, 600.dp)) { TradingScreen(runtime) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 10) in broker.rangeCharts.value }
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH").performClick()
        onNodeWithTag("chart-session-REGULAR").performClick()
        onNodeWithTag("chart-session-range-notice").assertIsDisplayed()
        assertEquals(ChartSession.ELECTRONIC, runtime.chartPreferences.preferences.value.sessionForChart("main"))
        onNodeWithText("确定").performClick()
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.chartRangeTicks["main"] == null }
        runOnIdle { runBlocking { runtime.chartPreferences.setChartSessionFor("main", ChartSession.REGULAR) } }
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("main") == ChartSession.REGULAR }
    }

    @Test fun phoneSettingsCannotSetRthWhileRangeIsActive() = runDesktopComposeUiTest(width = 400, height = 800) {
        val broker = Broker()
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"chartRangeTicks":{"main":10}}""") }
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(400.dp, 800.dp)) { TradingScreen(runtime) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 10) in broker.rangeCharts.value }
        onNodeWithTag("nav-3").performClick()
        onNodeWithTag("settings-chart-session").performScrollTo().performClick()
        onNodeWithTag("settings-chart-session-REGULAR").performClick()
        onNodeWithTag("chart-session-range-notice").assertIsDisplayed()
        assertEquals(ChartSession.ELECTRONIC, runtime.chartPreferences.preferences.value.sessionForChart("main"))
    }

    @Test fun sessionChoiceFollowsEachSplitChart() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(OfflineOrderBroker()), includeDemoBrokers = false).apply { paused.value = true }
        val windows = FakePanelWindows()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalPanelWindowHost provides windows) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        onNodeWithTag("chart-session-menu").performScrollTo().performClick()
        mainClock.autoAdvance = false
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("chart-session-REGULAR").performClick()
        mainClock.advanceTimeBy(1000)
        waitUntil(timeoutMillis = 10_000) { runtime.chartPreferences.preferences.value.sessionForChart("main") == ChartSession.REGULAR }
        val other = onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("split-cell-split1")))
        val size = other.fetchSemanticsNode().size
        other.performMouseInput { click(Offset(size.width * .65f, size.height * .65f)) }
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH").performClick()
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("chart-session-ELECTRONIC").performClick()
        mainClock.advanceTimeBy(1000)
        waitUntil(timeoutMillis = 10_000) { runtime.chartPreferences.preferences.value.chartSessions["split1"] == ChartSession.ELECTRONIC }
        mainClock.autoAdvance = true
        val current = runtime.chartPreferences.preferences.value
        assertEquals(ChartSession.ELECTRONIC, current.sessionForChart("split1"))
        assertEquals(ChartSession.REGULAR, current.sessionForChart("main"))
        val restored = ChartPreferencesController(store).preferences.value
        assertEquals(ChartSession.ELECTRONIC, restored.sessionForChart("split1"))
        assertEquals(ChartSession.REGULAR, restored.sessionForChart("main"))
    }

    @Test fun rangeInOneSplitDoesNotChangeOtherSplitSession() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = Broker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        val windows = FakePanelWindows()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalPanelWindowHost provides windows) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        fun chooseRth() {
            onNodeWithTag("chart-session-menu").performScrollTo().performClick()
            onNodeWithTag("chart-session-REGULAR").performClick()
        }
        chooseRth()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("main") == ChartSession.REGULAR }
        onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        // The new cell inherits RTH. This fixture only has out-of-session bars, so the
        // empty cell must be selectable even when there is no trading-chart canvas.
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag("split-cell-split1").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(ChartSession.REGULAR, runtime.chartPreferences.preferences.value.sessionForChart("split1"))
        val other = onNodeWithTag("split-cell-split1")
        val size = other.fetchSemanticsNode().size
        other.performMouseInput { click(Offset(size.width * .65f, size.height * .65f)) }
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("RTH")
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        onNodeWithTag("range-option-10").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.sessionForChart("split1") == ChartSession.ELECTRONIC }
        assertEquals(ChartSession.REGULAR, runtime.chartPreferences.preferences.value.sessionForChart("main"))
        onNodeWithTag("chart-session-menu").performScrollTo().assertTextContains("ETH")
        chooseRth()
        onNodeWithTag("chart-session-range-notice").assertIsDisplayed()
        assertEquals(ChartSession.ELECTRONIC, runtime.chartPreferences.preferences.value.sessionForChart("split1"))
    }

    @Test fun olderRangeFavoritesDisappearAndTimeFavoritesKeepTheirDefaults() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        store.write("chart-v1", """{"favoriteRangeTicks":[10,100,500]}""")
        val broker = Broker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        listOf(1, 5, 15, 60).forEach { onNodeWithTag("interval-inline-$it").assertExists() }
        onNodeWithTag("range-inline-100").assertDoesNotExist()
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        onNodeWithTag("range-favorite-100").assertDoesNotExist()
        onNodeWithTag("range-option-100").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 100) in broker.rangeCharts.value }
        onNodeWithTag("range-interval-active").assertTextContains("100r")
    }

    @Test fun replayKeepsTimeIntervalsWithoutRangeOptions() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = Broker(OfflineOrderBroker(replaySymbols = true))
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.timeBroker.replayArchive }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("range-inline-menu").assertExists()
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("historical-replay").fetchSemanticsNodes().isNotEmpty() }
        onNode(hasTestTag("interval-menu") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        onNodeWithTag("interval-group-range").assertDoesNotExist()
        onNodeWithTag("range-option-100").assertDoesNotExist()
        onNodeWithTag("interval-option-5").assertExists()
        assertTrue(broker.timeBroker.placed.isEmpty())
    }

    private fun verifyNarrow(width: Int, height: Int, platform: ChartPlatform) = runDesktopComposeUiTest(width = width, height = height) {
        val broker = Broker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        for (ticks in listOf(10, 50, 100, 200, 1000)) onNodeWithTag("range-option-$ticks").assertExists()
        for (ticks in listOf(1, 4, 8, 12, 21, 54, 500, 2000)) onNodeWithTag("range-option-$ticks").assertDoesNotExist()
        onNodeWithTag("range-custom-ticks").performScrollTo().performTextReplacement("2000")
        onNodeWithTag("range-apply-custom").performClick()
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 2000) in broker.rangeCharts.value }
        onNodeWithTag("range-interval-active").performScrollTo().assertTextContains("2000r")
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.isEmpty() }
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        onNodeWithTag("range-option-2000").performScrollTo().assertExists()
        onNodeWithTag("range-remove-2000").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("range-option-2000").fetchSemanticsNodes().isEmpty() }
        assertTrue(broker.rangeCharts.value.isEmpty())
        assertTrue(broker.timeBroker.placed.isEmpty())
    }

    private fun verify(platform: ChartPlatform) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = Broker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        runtime.marketWatch.update(broker.descriptor.id, listOf("TESTZ6", "OTHRZ6"))
        val windows = FakePanelWindows()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform,
                LocalPanelWindowHost provides windows.takeIf { platform == ChartPlatform.DESKTOP }) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        fun choose(ticks: Int) {
            onNodeWithTag("interval-menu").performScrollTo().performClick()
            onNodeWithTag("interval-group-range").performClick()
            if (ticks in listOf(10, 50, 100, 200, 1000)) {
                onNodeWithTag("range-option-$ticks").performScrollTo().performClick()
            } else {
                onNodeWithTag("range-custom-ticks").performScrollTo().performTextReplacement(ticks.toString())
                onNodeWithTag("range-apply-custom").performClick()
            }
            waitForIdle()
        }
        val first = RangeSeries("TESTZ6", 4)
        val second = RangeSeries("TESTZ6", 8)
        choose(4)
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.keys == setOf(first) }
        onNodeWithTag("trading-chart").assertExists()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        if (onAllNodesWithTag("workspace-blank").fetchSemanticsNodes().isNotEmpty()) onNodeWithTag("workspace-blank").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(setOf(first), broker.rangeCharts.value.keys)
        choose(8)
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.keys == setOf(first, second) }
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("range-interval-active").assertTextContains("4r")
        runOnIdle { broker.update(second) }
        onNodeWithTag("interval-menu").performScrollTo().performClick()
        onNodeWithTag("interval-group-range").performClick()
        onNodeWithTag("range-diagnostics").performClick()
        onNodeWithTag("range-diagnostic-report").assertTextContains("5509.25", substring = true)
        onNode(hasText("关闭") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("range-interval-active").assertTextContains("8r")
        onNodeWithText("5509.25", useUnmergedTree = true).assertExists()
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            broker.rangeCharts.value.keys == setOf(first) && broker.timeBroker.watched.lastOrNull()?.contains("TESTZ6" to Timeframe.M5) == true
        }
        for (ticks in listOf(10, 50, 100, 200, 500, 1000, 2000)) {
            choose(ticks)
            waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.keys == setOf(first, RangeSeries("TESTZ6", ticks)) }
            onNodeWithTag("range-interval-active").assertTextContains("${ticks}r")
        }
        assertTrue(broker.timeBroker.placed.isEmpty())
    }
}
