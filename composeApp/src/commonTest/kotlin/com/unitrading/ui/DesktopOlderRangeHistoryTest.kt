package com.unitrading.ui

import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopOlderRangeHistoryTest {
    private fun bar(time: Long) = RangeCandle("seq:$time:0:x", time, 100, 102, 99, 101)
    private class Feed : RangeChartFeed {
        override val rangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
        var requests = 0
        var gate: CompletableDeferred<Unit>? = null
        override fun watchRangeCharts(series: Set<RangeSeries>) {}
        override fun retryRangeChart(series: RangeSeries) {}
        override suspend fun olderRange(series: RangeSeries, boundary: List<RangeCandle>): List<RangeCandle> {
            requests++
            gate?.await()
            val time = boundary.first().timeMs - 1_000
            return listOf(RangeCandle("seq:$time:0:x", time, 100, 102, 99, 101), boundary.first())
        }
    }

    @Test fun olderBarsAreOnlyRequestedOnPanAndAreKeptInTheChart() = runTest {
        val feed = Feed()
        val loader = DesktopOlderRangeHistory(feed, RangeSeries("MESZ6", 4), backgroundScope)
        val recent = listOf(bar(10_000), bar(11_000))
        assertEquals(0, feed.requests)
        loader.request(recent); runCurrent()
        assertEquals(listOf(9_000L, 10_000L, 11_000L), loader.displayed(recent).map { it.timeMs })
        loader.request(recent); runCurrent()
        assertEquals(2, feed.requests)
        assertEquals(8_000L, loader.displayed(recent).first().timeMs)
    }

    @Test fun clearingOrClosingCancelsAnOlderRangePage() = runTest {
        val feed = Feed().apply { gate = CompletableDeferred() }
        val loader = DesktopOlderRangeHistory(feed, RangeSeries("MESZ6", 4), backgroundScope)
        loader.request(listOf(bar(10_000))); runCurrent()
        loader.dispose(); feed.gate?.complete(Unit); runCurrent()
        assertTrue(loader.older.isEmpty())
    }
}
