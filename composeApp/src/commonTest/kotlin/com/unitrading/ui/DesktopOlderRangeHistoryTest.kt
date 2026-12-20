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

    private class Days : SessionRangeChartFeed {
        override val rangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
        override fun watchRangeCharts(series: Set<RangeSeries>) {}
        override fun retryRangeChart(series: RangeSeries) {}
        val calls = mutableListOf<CmeElectronicSession>()
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        var empty = false
        override suspend fun rangeDay(series: RangeSeries, boundary: List<RangeCandle>,
            day: CmeElectronicSession): List<RangeCandle>? {
            calls += day
            gate?.await()
            if (fail) return null
            return if (empty) emptyList() else listOf(RangeCandle("id:${day.openMs}", day.openMs, 1, 2, 1, 1))
        }
    }

    private fun at(t: String) = kotlin.time.Instant.parse(t).toEpochMilliseconds()

    @Test fun rangeAfterTenThousandAlignsOnceThenAdvancesOneDayPerGesture() = runTest {
        val feed = Days()
        val loader = DesktopOlderRangeHistory(feed, RangeSeries("MESZ6", 4), backgroundScope, 10_000)
        val open = at("2026-11-01T23:00:00Z")
        val recent = List(10_000) { bar(open + it + 5_000L) }
        loader.retainAndAlign(recent.dropLast(1));runCurrent()
        assertTrue(feed.calls.isEmpty())
        repeat(10) { loader.retainAndAlign(recent); runCurrent() }
        assertEquals(listOf(open), feed.calls.map { it.openMs })
        val gesture = assertNotNull(loader.dragAction(recent))
        repeat(100) { gesture(open); runCurrent(); loader.request(recent, automatic = true) }
        assertEquals(2, feed.calls.size)
        assertEquals(CmeElectronicSession(at("2026-10-29T22:00:00Z"),at("2026-10-30T21:00:00Z")), feed.calls.last())
        assertNotNull(loader.dragAction(recent)).invoke(loader.older.first().timeMs); runCurrent()
        assertEquals(at("2026-10-28T22:00:00Z"), feed.calls.last().openMs)
        assertEquals(10_003,loader.displayed(recent).size)
    }

    @Test fun rangeCannotSkipUnverifiedDayOrPublishAfterClose() = runTest {
        val feed = Days()
        val loader = DesktopOlderRangeHistory(feed, RangeSeries("MESZ6", 4), backgroundScope, 10_000)
        val edge = at("2026-11-01T23:00:00Z")
        val recent = listOf(bar(edge))
        feed.fail = true
        loader.request(recent); runCurrent()
        feed.fail = false; feed.empty = true
        loader.request(recent); runCurrent()
        feed.empty = false
        loader.request(recent); runCurrent()
        assertEquals(3,feed.calls.size)
        assertEquals(1,feed.calls.distinct().size)
        assertEquals(1,loader.older.size)
        feed.gate = CompletableDeferred()
        loader.request(recent); runCurrent()
        repeat(50) { loader.request(recent) }
        assertEquals(4,feed.calls.size)
        loader.dispose();feed.gate?.complete(Unit);runCurrent()
        assertEquals(1,loader.older.size)
    }

    @Test fun rangeAlignmentKeepsDisplacedKeysAndUsesVerifiedEmptyPrefix() = runTest {
        val feed = Days().apply { gate = CompletableDeferred(); empty = true }
        val loader = DesktopOlderRangeHistory(feed, RangeSeries("NQZ6", 8), backgroundScope, 3)
        val t = at("2026-11-02T01:00:00Z")
        val all = List(4) { bar(t + it * 500L) }
        loader.retainAndAlign(all.take(3));runCurrent()
        loader.retainAndAlign(all.drop(1));feed.gate?.complete(Unit);runCurrent()
        assertEquals(all, loader.displayed(all.drop(1)))
        feed.empty = false
        loader.request(all.drop(1));runCurrent()
        assertEquals(at("2026-10-29T22:00:00Z"), feed.calls.last().openMs)
    }
}
