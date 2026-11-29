package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class RegularSeriesTest {
    private val open = Instant.parse("2024-01-08T14:30:00Z").toEpochMilliseconds()
    private fun bar(offset: Int, price: Long = 100L, volume: Long = 1L) =
        Candle(open + offset * 60_000L, price, price, price, price, volume)

    @Test fun changedMinuteReplacesItsHighAndVolumeAndOnlyClosedBucketsAreSaved() {
        val series = RegularSeries("@MES", Timeframe.M5, emptyList())
        val incoming = listOf(bar(0), bar(1, 120, 3))
        series.update(incoming, incoming, reseed = true)
        series.caughtUp()
        assertTrue(series.closed.isEmpty())
        val corrected = listOf(bar(0), bar(1, 105, 2))
        series.update(corrected, corrected.takeLast(1), reseed = false)
        assertEquals(Candle(open, 100, 105, 100, 105, 3), series.display.single())
        val next = bar(5)
        series.update(corrected + next, listOf(next), reseed = false)
        assertEquals(series.display.first(), series.closed.single())
        assertEquals(2, series.display.size)
        val historical = listOf(bar(0, 103), corrected.last(), next)
        series.update(historical, historical.take(1), reseed = false)
        assertEquals(Candle(open, 103, 105, 103, 105, 3), series.closed.single())
    }

    @Test fun lateCorrectionSurvivesPublicationOfAnOlderHistoricalPage() {
        val series = RegularSeries("@ES", Timeframe.M5, emptyList())
        val initial = bar(0)
        series.beginBackfill()
        series.backfill(listOf(initial))
        val corrected = bar(0, 110, 4)
        series.update(listOf(corrected, bar(5)), listOf(corrected), reseed = false)
        series.backfill(listOf(initial.copy(timeMs = open - 86_400_000L), initial))
        assertEquals(corrected, series.closed.last())
        assertEquals(corrected, series.display.last())
    }

    @Test fun firstMinuteAfterCloseSealsShortFinalBucketAndReconnectCannotSaveAGap() {
        val series = RegularSeries("@ES", Timeframe.H1, emptyList())
        val minutes = listOf(bar(360), bar(404, 110))
        series.update(minutes, minutes, reseed = true)
        series.caughtUp()
        assertTrue(series.closed.isEmpty())
        series.update(minutes + bar(405), listOf(bar(405)), reseed = false)
        val last = series.closed.single()
        assertEquals(110L, last.close)
        series.restart()
        series.update(listOf(bar(0), bar(1), bar(60)), listOf(bar(0), bar(1), bar(60)), reseed = true)
        assertEquals(listOf(last), series.closed)
    }
}
