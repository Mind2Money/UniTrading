package com.unitrading.ui

import com.unitrading.broker.MarketTrade
import com.unitrading.chart.pine.PineSessionPrints
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrderFlowViewportTest {
    @Test fun pineTapeSnapshotsKeepEqualTimeTradesAcrossChunksBackfillAndCorrections() {
        val first = List(2050) { MarketTrade(it.toLong(), 550000, 1) }
        val base = PineSessionPrints.from(first)
        val tail = MarketTrade(2049, 550025, 3)
        val next = base.append(listOf(tail))
        val backfill = MarketTrade(1000, 549975, 2)
        val update = next.append(listOf(backfill))
        assertEquals(first, base)
        assertEquals(2051, next.size)
        assertEquals(tail, next.last())
        assertEquals(backfill, update[1001])
        assertEquals((first + tail + backfill).sortedBy { it.timeMs }, update)
    }

    @Test fun wheelBurstFollowsNewestAndDoesNotRebaseHistoryOnBackfill() {
        val nav = FlowTime()
        val times = (100L..199L).toList()
        val view = nav.window(times, 40)
        view.zoom(2f, .05f)
        view.zoom(2f, .05f)
        val tail = nav.window(times, 40)
        assertEquals(10, tail.count)
        assertEquals(100, tail.end)
        tail.pan(2f)
        val history = nav.window(times, 40)
        assertFalse(history.following)
        assertEquals(170L, times[history.start])
        val loaded = (0L..202L).toList()
        val anchored = nav.window(loaded, 40)
        assertEquals(170L, loaded[anchored.start])
        anchored.zoom(2f, .4f)
        val closer = nav.window(loaded, 40)
        assertEquals(172L, loaded[closer.start])
        nav.latest()
        assertEquals(5, nav.window(loaded, 40).count)
        assertEquals(loaded.size, nav.window(loaded, 40).end)
        nav.reset()
        assertEquals(40, nav.window(loaded, 40).count)
    }

    @Test fun wheelOnLiveBarKeepsTheIntendedWidthWhenHistoryArrives() {
        val times = (1L..100L).toList()
        for ((initial, minimum) in listOf(6 to 1, 42 to 3)) {
            val nav = FlowTime()
            val live = nav.window(times.takeLast(1), initial, minimum)
            assertEquals(1, live.count)
            live.zoom(.8f, .75f)
            live.zoom(1.2f, .25f)
            val filled = nav.window(times, initial, minimum)
            assertEquals(initial, filled.count)
            assertEquals(times.size, filled.end)
            assertTrue(filled.following)

            // Also preserve a prior user zoom if a temporary one-bar snapshot replaces the tape.
            filled.zoom(2f, .5f)
            nav.window(times.takeLast(1), initial, minimum).zoom(.8f, .5f)
            assertEquals(initial / 2, nav.window(times, initial, minimum).count)
        }
    }

    @Test fun partialWheelAndSmallDragsAccumulateWithinOneFrame() {
        val nav = FlowTime()
        val times = (1L..50L).toList()
        val view = nav.window(times, 4, 1)
        repeat(12) { view.zoom(1.025f, .5f) }
        val next = nav.window(times, 4, 1)
        assertEquals(3, next.count)
        repeat(10) { next.pan(.04f) }
        assertEquals(46, nav.window(times, 4, 1).start)
        assertEquals(1, nav.window(listOf(1L), 4).count)
        assertEquals(0, nav.window(listOf(1L), 4).start)
    }

    @Test fun priceAnchorTicksAndManualScaleStayValidWhenTheMarketMoves() {
        val scale = FlowScale()
        val auto = scale.range(100.0, 300.0, 4.0)
        assertTrue(scale.auto)
        assertEquals(.25f, auto.fraction(250L))
        auto.zoom(2f, .25f)
        auto.zoom(2f, .25f)
        val zoom = scale.range(100.0, 300.0, 4.0)
        assertEquals(50.0, zoom.span)
        assertEquals(.25f, zoom.fraction(250L))
        assertFalse(scale.auto)
        zoom.pan(.2f)
        assertEquals(222.5, scale.range(100.0, 300.0, 4.0).low, .00001)
        val shifted = scale.range(550.0, 620.0, 4.0)
        assertTrue(shifted.high >= 550.0 && shifted.low <= 620.0)
        scale.reset()
        assertEquals(4.0, scale.range(580.0, 580.0, 4.0).span)
        assertEquals(listOf(-100L, -50L, 0L, 50L, 100L), scale.range(-104.0, 124.0).ticks(5, 25L))
    }

    @Test fun bubbleSpacingCapsSparseAndZoomedChartsAndKeepsOverlayInsets() {
        val times = (0L..984L).toList()
        for (plot in listOf(160f, 220f, 383f, 684f, 1044f, 1920f, 3820f)) {
            val layout = BubbleColumns(plot)
            val nav = FlowTime()
            val start = nav.window(times, (plot / 16f).toInt().coerceIn(8, 70), minimum = layout.minimum)
            assertFalse(layout.expanded(start.count))
            start.zoom(128f, .25f)
            val enlarged = nav.window(times, start.count, minimum = layout.minimum)
            assertTrue(layout.expanded(enlarged.count))
            assertEquals(times.size, enlarged.end)
            for (n in listOf(1, 2, 3, enlarged.count)) {
                val slot = plot * (1f - 2f * layout.inset(n)) / n
                assertTrue(slot <= 104.001f, "slot=$slot plot=$plot n=$n")
            }
        }
        val layout = BubbleColumns(684f)
        assertEquals(29f / 684f, layout.inset(40))
        assertEquals((684f - 3 * 104f) / 2f / 684f, layout.inset(3))
    }

    @Test fun wheelAtSpacingLimitZoomsPricesThenGivesTheTimeAxisBack() {
        val scale = FlowScale()
        fun current() = scale.range(1000.0, 9000.0, 100.0)
        assertFalse(current().zoomLevels(.8f, .25f))
        assertTrue(scale.auto)
        assertTrue(current().zoomLevels(1.6160744f, .25f))
        assertFalse(scale.auto)
        assertEquals(.25f, current().fraction(7000), .0001f)
        assertTrue(current().zoomLevels(.6187834f, .25f))
        assertTrue(scale.auto)
        assertFalse(current().zoomLevels(.6187834f, .25f))
    }
}
