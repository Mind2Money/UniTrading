package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlin.test.*

class FormingBarJoinTest {
    private val hour = 1_800_000_000_000L / 3_600_000L * 3_600_000L

    @Test fun hourlyJoinPreservesOpeningAndExtremesAndDoesNotDoubleCountVolume() {
        val join = FormingBarJoin(Timeframe.H1, hour + 42 * 60_000 + 10_000)
        val minutes = (0..42).map { i ->
            Candle(hour + i * 60_000, if (i == 0) 2717600 else 2717500,
                if (i == 4) 2718200 else 2718000, if (i == 7) 2711675 else 2717000, 2717500, 10)
        }
        // Before the cutoff belongs to replay; the first post-cutoff trade belongs to live.
        join.trade(join.boundary - 1, 2690000, 100)
        join.trade(join.boundary, 2717300, 3)
        join.trade(join.boundary + 500, 2717250, 4)
        assertEquals(Candle(hour, 2717600, 2718200, 2711675, 2717250, 437), join.finish(minutes)?.single())
    }

    @Test fun missingPeriodStartNeverProducesAnApparentlyCompleteCandle() {
        val join = FormingBarJoin(Timeframe.H1, hour + 20 * 60_000)
        join.trade(join.boundary, 2717300, 1)
        assertNull(join.finish(emptyList()))
        assertNull(join.finish(listOf(Candle(hour + 60_000, 2717000, 2717100, 2716900, 2717000, 1))))
    }

    @Test fun crossingAnHourKeepsTheOldBarAndOpensTheNewBarFromLive() {
        val join = FormingBarJoin(Timeframe.H1, hour + 59 * 60_000 + 12_000)
        val minutes = (0 until 60).map { Candle(hour + it * 60_000, 100, 110, 90, 105, 1) }
        join.trade(hour + 3_600_000, 120, 2)
        assertEquals(listOf(Candle(hour, 100, 110, 90, 105, 60), Candle(hour + 3_600_000, 120, 120, 120, 120, 2)), join.finish(minutes))
    }

    @Test fun secondPeriodsUseClosedSecondsForThePrefix() {
        val frame = Timeframe.ofSeconds(30)
        val start = barStart(hour, frame)
        val join = FormingBarJoin(frame, start + 10_100)
        assertEquals(Timeframe.ofSeconds(1), join.sourceFrame)
        val seconds = (0..10).map { Candle(start + it * 1_000L, 100, 101, 99, 100, 1) }
        join.trade(join.boundary, 105, 3)
        assertEquals(Candle(start, 100, 105, 99, 105, 14), join.finish(seconds)?.single())
    }
}
