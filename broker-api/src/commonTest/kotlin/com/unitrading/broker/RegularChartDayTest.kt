package com.unitrading.broker

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RegularChartDayTest {
    @Test fun suppliedCloseCanFallInsideAnHourlyBucket() {
        // Exercise the 13:50 example on a synthetic clock, without assigning it to any exchange date.
        val zone = TimeZone.of("America/Chicago")
        val minute = Timeframe.M1.millis
        fun day(time: Long) = RegularChartDay(time, zone) { date ->
            fun at(hour: Int, min: Int) = LocalDateTime(date, LocalTime(hour, min)).toInstant(zone).toEpochMilliseconds()
            listOf(CmeElectronicSession(at(8, 30), at(13, 50)))
        }
        val session = day(0L)
        val open = session.nextOpenOrEnd(Long.MIN_VALUE)
        val close = open + 320 * minute
        val lastHour = close - 20 * minute
        assertEquals(lastHour, session.bucket(close - minute, Timeframe.H1))
        assertEquals(close, session.sessionAt(close - minute)?.bucketEnd(lastHour, Timeframe.H1))
        assertNull(session.sessionAt(close))
        val bars = listOf(lastHour, close - minute, close, close + minute).mapIndexed { index, time ->
            Candle(time, 100, 100L + index, 100, 100, 1)
        }
        assertEquals(listOf(Candle(lastHour, 100, 101, 100, 100, 2)),
            aggregateRegularMinutes("TEST", Timeframe.H1, bars, ::day))
    }
}
