package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlin.test.*

class ReplayStepTest {
    @Test fun sharedStepFollowsTheShortestVisibleChart() {
        assertEquals(listOf(Timeframe.M1),
            replayStepOptions(replayShortestVisibleFrame(listOf(Timeframe.M5, Timeframe.M1)), Timeframe.M1))
        assertEquals(listOf(Timeframe.M1, Timeframe.M5),
            replayStepOptions(replayShortestVisibleFrame(listOf(Timeframe.M15, Timeframe.H1, Timeframe.M5)), Timeframe.M1))
    }

    @Test fun choicesAdvanceOnlyOverLoadedSourceBars() {
        assertEquals(listOf(1, 3, 5, 15).map(Timeframe::ofMinutes), replayStepOptions(Timeframe.M15, Timeframe.M1))
        assertEquals(listOf(Timeframe.M1), replayStepOptions(Timeframe.M1, Timeframe.M1))
        assertEquals(listOf(Timeframe.M5), replayStepOptions(Timeframe.M5, Timeframe.M5))
        assertTrue(Timeframe.ofSeconds(1) in replayStepOptions(Timeframe.M1, Timeframe.ofSeconds(1)))
        assertFalse(Timeframe.D1 in replayStepOptions(Timeframe.M1, Timeframe.ofSeconds(1)))
        assertTrue(replayStepOptions(Timeframe.M1, Timeframe.M5).isEmpty())
    }
    @Test fun visibleChoicesFollowChartAndDivisibility() {
        val second = Timeframe.ofSeconds(1)
        assertEquals(listOf(second, Timeframe.M1, Timeframe.ofMinutes(8)), replayStepCandidates(Timeframe.ofMinutes(8)))
        assertEquals(listOf(second, Timeframe.M1, Timeframe.ofSeconds(90)), replayStepCandidates(Timeframe.ofSeconds(90)))
        assertEquals(listOf(second) + listOf(1, 3, 5, 15).map(Timeframe::ofMinutes), replayStepCandidates(Timeframe.M15))
        assertEquals(listOf(second) + listOf(1, 5, 10).map(Timeframe::ofMinutes), replayStepCandidates(Timeframe.ofMinutes(10)))
        assertEquals(listOf(second) + listOf(1, 3, 5, 10, 15, 30, 60).map(Timeframe::ofMinutes), replayStepCandidates(Timeframe.H1))
    }
    @Test fun switchingFromOneMinuteFinishesOnlyTheDevelopingBar() {
        val minute = Timeframe.M1.millis
        val ten = 600 * minute
        val bars = (0..120).map { Candle(ten + it * minute, 100, 100, 100, 100, 1) }
        for (step in listOf(Timeframe.M5, Timeframe.H1)) {
            val width = step.seconds / 60
            val first = replayStepThrough(bars[2].timeMs, step, Timeframe.M1, "@ES", false, false)
            assertEquals(bars[width - 1].timeMs, first)
            assertEquals(1, replayChartBars(bars, width - 1, Timeframe.M1, step, "@ES", false).size)
            assertEquals(bars[2 * width - 1].timeMs,
                replayStepThrough(first + minute, step, Timeframe.M1, "@ES", false, false))
        }
    }

    @Test fun gapsDoNotRevealTheNextBucketAndRegularHoursUseTheHalfHourOpen() {
        val minute = Timeframe.M1.millis
        val bars = listOf(0L, minute, 5 * minute, 6 * minute)
        fun advance(index: Int, frame: Timeframe) = bars.indexOfLast {
            it <= replayStepThrough(bars[index + 1], frame, Timeframe.M1, "@NQ", false, false)
        }
        assertEquals(1, advance(0, Timeframe.M5))
        assertEquals(2, advance(1, Timeframe.M1))
        assertEquals(3, advance(2, Timeframe.M5))
        fun utc(time: String) = kotlin.time.Instant.parse("2026-12-11T${time}:00Z").toEpochMilliseconds()
        assertEquals(utc("15:29"), replayStepThrough(utc("14:32"), Timeframe.H1, Timeframe.M1, "@ES", true, false))
        assertEquals(utc("21:14"), replayStepThrough(utc("21:02"), Timeframe.H1, Timeframe.M1, "@ES", true, false))
    }

    @Test fun regularReplayStepEndsAtTheCalendarEarlyClose() {
        val close = kotlin.time.Instant.parse("2026-11-27T18:15:00Z").toEpochMilliseconds()
        val lastMinute = close - Timeframe.M1.millis
        assertEquals(lastMinute, replayStepThrough(lastMinute, Timeframe.H1, Timeframe.M1, "@MES", true, false))
    }
}
