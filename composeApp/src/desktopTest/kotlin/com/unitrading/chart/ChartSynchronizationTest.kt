package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.RangeCandle
import com.unitrading.app.ChartSyncSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChartSynchronizationTest {
    @Test fun theDefaultLinksOnlyTheCursorAndIgnoresExistingTimeWindows() {
        val settings = ChartSyncSettings()
        assertEquals(ChartSyncSettings(symbol = false, interval = false, crosshair = true, time = false, dateRange = false), settings)
        val shared = ChartSyncWorkspace()
        val pane = ChartPaneSynchronization(shared, "split1", settings)
        val point = LinkedChartCursor("main", "TEST", 90000L, 123L)
        val view = ChartTimeWindow(60000L, 120000L, false)
        shared.point(point)
        shared.move("main", view)
        assertEquals(point, pane.remoteCursor)
        assertNull(pane.remoteView)
        assertEquals(view, ChartPaneSynchronization(shared, "split1", settings.copy(time = true)).remoteView)
        assertNull(ChartPaneSynchronization(shared, "split1", settings.copy(crosshair = false)).remoteCursor)
    }

    private fun bars(period: Long, count: Int, start: Long = 0L) =
        List(count) { Candle(start + it * period, 100L, 110L, 95L, 105L) }

    @Test fun hoverMapsEmptySlotsOnBothSidesWithoutChangingLockOrGapSemantics() {
        val period = 60_000L
        val series = bars(period, 8, 5 * period) + bars(period, 4, 90 * period)
        fun slot(time: Long) = LinkedChartCursor("main", "TEST", time, null).slotIn(series, period, null, "TEST")
        for (i in -7..20) {
            val t = slotTime(series, i, period)!!
            assertEquals(i, slot(t))
            assertEquals(i, slot(t + period - 1))
        }
        assertNull(slot(30 * period))
        assertNull(linkedCandleIndex(series, 95 * period, period, false))
        assertNull(LinkedChartCursor("main", "TEST", 0, null).slotIn(emptyList(), period, null, "TEST"))
    }

    @Test fun fiveMinuteAndOneMinutePanesUseTheSameTimeEvenInTheMargin() {
        val minute = bars(60_000, 10)
        val five = bars(300_000, 2)
        for (i in -8..18) {
            val cursor = LinkedChartCursor("main", "TEST", slotTime(minute, i, 60_000)!!, 100L)
            assertEquals(i.floorDiv(5), cursor.slotIn(five, 300_000, null, "OTHER"))
        }
    }

    @Test fun rangeColumnsWithEqualTimestampsKeepTheirIdentityAndNoFutureIsProjected() {
        val ranges = listOf("a", "b", "c").map { RangeCandle(it, 1000, 100, 101, 99, 100) }
        val series = ranges.map(RangeCandle::asCandle)
        val point = LinkedChartCursor("main", "TEST", 1000L, 100L, "b")
        assertEquals(1, point.slotIn(series, 60_000L, ranges, "TEST"))
        assertEquals(2, point.slotIn(series, 60_000L, ranges, "OTHER"))
        assertNull(point.copy(time = 1001L).slotIn(series, 60_000L, ranges, "TEST"))
    }

    @Test fun partiallyVisibleSlotsStayInsideThePlotButOffscreenSlotsAreNotPinned() {
        assertEquals(15f, cursorSlotX(0f, 40f, 10f, 110f))
        assertEquals(60f, cursorSlotX(60f, 40f, 10f, 110f))
        assertEquals(105f, cursorSlotX(120f, 40f, 10f, 110f))
        assertNull(cursorSlotX(130f, 40f, 10f, 110f))
    }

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
