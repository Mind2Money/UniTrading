package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

class RegularHistoryBackfillTest {
    private val jan8 = Instant.parse("2024-01-08T14:30:00Z").toEpochMilliseconds() // Monday, Chicago 08:30
    private val day = 86_400_000L
    private val minute = 60_000L

    private fun session(open: Long, count: Int = 405): List<Candle> =
        List(count) { i -> Candle(open + i * minute, 100, 102, 98, 101, 3) }

    @Test fun recentBarsPublishBeforeOlderRangesAndWarmReloadRevisesInOneRead() = runTest {
        val source = (0 until 19).filter { it % 7 < 5 }.flatMap { session(jan8 + it * day) }
        val now = source.last().timeMs + minute
        val snapshots = mutableListOf<List<Candle>>()
        val windows = mutableListOf<Pair<Long, Long>>()
        val full = readRegularHistory("@MES", Timeframe.M1, now, emptyList(), { start, end ->
            windows += start to end
            source.filter { it.timeMs in start until end }
        }) { bars, _ -> snapshots += bars }
        assertTrue(full)
        assertTrue(snapshots.first().size in 1 until CHART_BARS)
        assertTrue(windows.zipWithNext().all { (newer, older) -> older.second == newer.first })
        val saved = snapshots.last()
        assertEquals(source.takeLast(CHART_BARS), saved)

        val revised = source.last().copy(close = 102, volume = 9)
        val newSource = source.dropLast(1) + revised
        var reads = 0
        assertTrue(readRegularHistory("@MES", Timeframe.M1, now, saved, { start, end ->
            reads++
            newSource.filter { it.timeMs in start until end }
        }) { bars, complete ->
            assertTrue(complete)
            assertEquals(newSource.takeLast(CHART_BARS), bars)
        })
        assertEquals(1, reads)
    }

    @Test fun formingBucketWaitsForCloseAndOneBlankWindowDoesNotEndTheSearch() = runTest {
        val now = jan8 + 6 * minute
        val source = session(jan8, 7) + session(jan8 - 24 * day, 5) // Friday, Dec 15
        val snapshots = mutableListOf<List<Candle>>()
        val full = readRegularHistory("@NQ", Timeframe.M5, now, emptyList(), { start, end ->
            source.filter { it.timeMs in start until end }
        }) { bars, _ -> snapshots += bars }
        assertFalse(full)
        assertEquals(listOf(jan8), snapshots.first().map { it.timeMs })
        assertEquals(listOf(jan8 - 24 * day, jan8), snapshots.last().map { it.timeMs })
        assertEquals(15L, snapshots.last().last().volume)
    }

    @Test fun warmCacheStaysIntactWhenARecentPageIsFollowedByAFailedRejoin() = runTest {
        val old = session(jan8 - 28 * day)
        val current = session(jan8)
        val result = runCatching {
            readRegularHistory("@ES", Timeframe.M1, jan8 + 405 * minute, old, { start, _ ->
                if (start < jan8 - 7 * day) error("connection lost")
                current
            }) { _, _ -> throw AssertionError("A disconnected tail must not replace the saved history") }
        }
        assertEquals("connection lost", result.exceptionOrNull()?.message)
    }

    @Test fun fullUnjoinedTailIsShownWithoutPublishingAReplacementCheckpoint() = runTest {
        val old = session(jan8 - 28 * day, 2)
        val current = session(jan8, 5)
        var visible = emptyList<Candle>()
        val full = readRegularHistory("@ES", Timeframe.M1, jan8 + 5 * minute, old,
            readRange = { start, end -> current.filter { it.timeMs in start until end } }, targetBars = 2,
            publishUnjoined = { visible = it }) { _, _ -> throw AssertionError("unjoined history must not be cached") }
        assertTrue(full)
        assertEquals(current.takeLast(2), visible)
    }

    @Test fun repeatedNonemptyBrokerPageCannotConfirmAMinuteRange() {
        val load = ChartLoad(emptyList(), jan8 - day, extended = true, requireRangeCoverage = true)
        val minutes = session(jan8, 5)
        load.beginPage()
        load.accept(minutes, historical = true, endOfHistory = true, validPacket = true)
        assertEquals(jan8, load.nextPageBefore)
        load.beginPage()
        load.accept(minutes, historical = true, endOfHistory = true, validPacket = true)
        assertTrue(load.failed)
        assertFalse(load.complete)
    }

    @Test fun shortLastHourlyBarIsClosedAtTheSessionBoundary() = runTest {
        val source = session(jan8)
        val now = jan8 + 405 * minute
        var bars = emptyList<Candle>()
        readRegularHistory("GC", Timeframe.H1, now, emptyList(), { start, end ->
            source.filter { it.timeMs in start until end }
        }) { snapshot, _ -> bars = snapshot }
        assertEquals(7, bars.size)
        assertEquals(jan8 + 360 * minute, bars.last().timeMs)
        assertEquals(45L * 3, bars.last().volume)
    }
}
