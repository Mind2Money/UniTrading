package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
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
    @Test fun narrowPhoneCanSwitchBetweenRangeAndTime() = verifyNarrow(400, 800, ChartPlatform.ANDROID)
    @Test fun narrowTabletCanSwitchBetweenRangeAndTime() = verifyNarrow(800, 600, ChartPlatform.ANDROID)

    @Test fun rangeFavoritesAreSortedBeforeTimeIntervalsAndSurviveRestart() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val broker = Broker()
        val runtime = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        fun rangeLeft(ticks: Int) = onNodeWithTag("range-inline-$ticks").fetchSemanticsNode().boundsInRoot.left
        val initial = listOf(10, 100, 500, 1000, 2000).map(::rangeLeft)
        assertEquals(initial.sorted(), initial)
        assertTrue(initial.last() < onNodeWithTag("interval-inline-5").fetchSemanticsNode().boundsInRoot.left)

        onNodeWithTag("range-inline-100").performClick()
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 100) in broker.rangeCharts.value }
        onNodeWithTag("range-interval-active").assertTextContains("100r")
        onNodeWithTag("range-inline-menu").performScrollTo().performClick()
        onNodeWithTag("range-favorite-500").performScrollTo().performClick()
        onNodeWithTag("range-favorite-4").performScrollTo().performClick()
        onNodeWithTag("range-option-10").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 10) in broker.rangeCharts.value }
        onNodeWithTag("range-inline-500").assertDoesNotExist()
        assertTrue(rangeLeft(4) < onNodeWithTag("range-interval-active").fetchSemanticsNode().boundsInRoot.left)
        assertTrue(onNodeWithTag("range-interval-active").fetchSemanticsNode().boundsInRoot.left < rangeLeft(100))
        assertTrue(rangeLeft(2000) < onNodeWithTag("interval-inline-5").fetchSemanticsNode().boundsInRoot.left)
        val restored = ChartPreferencesController(store).preferences.value.favoriteRangeTicks
        assertTrue(4 in restored && 500 !in restored, "Range favorites should survive reopening")
    }

    @Test fun replayKeepsTimeIntervalsWithoutRangeOptions() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = Broker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("range-inline-100").assertExists()
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").performScrollTo().performClick()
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
        onNodeWithTag("range-option-2000").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { RangeSeries("TESTZ6", 2000) in broker.rangeCharts.value }
        onNodeWithTag("range-interval-active").performScrollTo().assertTextContains("2000r")
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.isEmpty() }
        onNodeWithTag("range-inline-menu").performScrollTo().assertExists()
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
            onNodeWithTag("range-option-$ticks").performScrollTo().performClick()
            waitForIdle()
        }
        val first = RangeSeries("TESTZ6", 4)
        val second = RangeSeries("TESTZ6", 8)
        choose(4)
        waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.keys == setOf(first) }
        onNodeWithTag("trading-chart").assertExists()
        onNodeWithTag("chart-new-workspace").performScrollTo().performClick()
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
        onNodeWithText("关闭").performClick()
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("range-interval-active").assertTextContains("8r")
        onNodeWithText("5509.25", useUnmergedTree = true).assertExists()
        onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            broker.rangeCharts.value.keys == setOf(first) && broker.timeBroker.watched.lastOrNull()?.contains("TESTZ6" to Timeframe.M5) == true
        }
        for (ticks in listOf(10, 100, 500, 1000, 2000)) {
            choose(ticks)
            waitUntil(timeoutMillis = 5_000) { broker.rangeCharts.value.keys == setOf(first, RangeSeries("TESTZ6", ticks)) }
            onNodeWithTag("range-interval-active").assertTextContains("${ticks}r")
        }
        assertTrue(broker.timeBroker.placed.isEmpty())
    }
}
