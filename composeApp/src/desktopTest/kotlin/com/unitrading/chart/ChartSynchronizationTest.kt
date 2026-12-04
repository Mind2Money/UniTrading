package com.unitrading.chart

import com.unitrading.broker.Candle
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChartSynchronizationTest {
    private fun bars(period: Long, count: Int, start: Long = 0L) =
        List(count) { Candle(start + it * period, 100L, 110L, 95L, 105L) }

    @Test fun timeAlignsTheRightEdgeWithoutChangingScale() {
        val minute = bars(60_000L, 600)
        val fiveMinute = bars(300_000L, 120)
        val source = ChartViewport(count = 30.0, offset = 8.25).timeWindow(minute, 60_000L)!!
        val aligned = ChartViewport(count = 45.0).alignedWith(source, fiveMinute, 300_000L, dateRange = false)
        assertEquals(45.0, aligned.count)
        assertEquals(source.end, aligned.timeWindow(fiveMinute, 300_000L)?.end)
    }

    @Test fun dateRangeAlignsBothEdgesEvenWhenTheCoarserChartShowsLessThanOneWholeBar() {
        val minute = bars(60_000L, 600)
        val hourly = bars(3_600_000L, 10)
        val source = ChartViewport(count = 20.5, offset = 3.25).timeWindow(minute, 60_000L)!!
        val aligned = ChartViewport().alignedWith(source, hourly, 3_600_000L, dateRange = true)
        assertEquals(source, aligned.timeWindow(hourly, 3_600_000L))
    }

    @Test fun aSessionGapCanBeAlignedButDoesNotShowACrosshairOnAnOldBar() {
        val friday = bars(60_000L, 60)
        val monday = bars(60_000L, 120, 3 * 86_400_000L)
        val candles = friday + monday
        val wanted = ChartTimeWindow(120_000L, 86_400_000L, followsLatest = false)
        val aligned = ChartViewport().alignedWith(wanted, candles, 60_000L, dateRange = true)
        assertEquals(wanted, aligned.timeWindow(candles, 60_000L))
        assertNull(linkedCandleIndex(candles, 86_400_000L, 60_000L, rangeBars = false))
        assertEquals(60, linkedCandleIndex(candles, monday.first().timeMs + 30_000L, 60_000L, rangeBars = false))
    }
}
