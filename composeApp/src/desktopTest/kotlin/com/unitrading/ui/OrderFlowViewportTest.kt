package com.unitrading.ui

import com.unitrading.broker.MarketTrade
import com.unitrading.chart.pine.PineSessionPrints
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrderFlowViewportTest {
    @Test fun timeTicksUseOnlyOccupiedSlotsAndClipLinkedEdgeCandles() {
        assertEquals(emptyList(), FlowAxis(0).timeTicks(900f))
        assertEquals(listOf(0), FlowAxis(1).timeTicks(900f))
        assertEquals(listOf(0, 9, 19), FlowAxis(20, slots = 60).timeTicks(840f))
        val axis = FlowAxis(20, slots = 60, lead = 37f)
        assertEquals(listOf(0, 9, 19), axis.timeTicks(840f))
        assertTrue(axis.timeTicks(840f).all { axis.x(it) >= 37f / 60 })
        val sparse = FlowAxis(11, inset = .25f, slots = 11)
        assertEquals(listOf(0, 2, 5, 7, 10), sparse.timeTicks(840f))
        val linked = FlowAxis(22, lead = -.75f, width = 20.5f)
        val ticks = linked.timeTicks(925f)
        assertTrue(ticks.size > 1 && ticks.first() != 0 && ticks.last() != 21)
        assertTrue(ticks.all { linked.x(it) in 0f..1f })
    }

    @Test fun continuousSessionCanMoveBothWaysWithTheSameLimitsAsTheChart() {
        val times = (1L..100L).toList()
        val nav = FlowTime(continuous = true).apply { show(FlowPreset.SESSION) }
        val view = nav.window(times, 30)
        // Multiple events in one display frame must not drop fractional movement.
        repeat(3) { view.pan(.001f) }
        var shifted = nav.window(times, 30)
        assertEquals(.008f, shifted.axis().x(0), .00001f)
        assertEquals(100, shifted.slots)
        assertFalse(shifted.following)
        shifted.pan(.397f)
        shifted = nav.window(times, 30)
        assertEquals(0, shifted.start)
        assertEquals(.405f, shifted.axis().x(0), .0001f)
        assertEquals(null, shifted.axis().index(.1f))
        val more = (0L..105L).toList()
        val backfilled = nav.window(more, 30)
        assertEquals(.405f, backfilled.axis().x(1), .0001f)
        assertEquals(100, backfilled.slots)
        nav.latest()
        assertTrue(nav.window(more, 30).following)
        assertEquals(106, nav.window(more, 30).count)
        nav.window(times, 30).pan(-3f)
        shifted = nav.window(times, 30)
        assertEquals(80, shifted.start)
        assertEquals(20, shifted.count)
        assertEquals(null, shifted.axis().index(.6f))
        assertEquals(.005f, shifted.axis().x(0), .00001f)
        shifted.pan(3f)
        shifted = nav.window(times, 30)
        assertEquals(.805f, shifted.axis().x(0), .00001f)
        assertEquals(20, shifted.count)
        assertEquals(100, shifted.slots)
    }

    @Test fun panningInThePastReconcilesPrependAppendAndCursorX() {
        val nav = FlowTime(continuous = true)
        val times = (100L..299L).toList()
        val view = nav.window(times, 40)
        view.pan(.31f)
        val historical = nav.window(times, 40)
        val before = historical.axis(.03f)
        val mid = checkNotNull(before.index(.5f))
        val time = times[historical.start + mid]
        val backfill = (1L..303L).toList()
        val amended = nav.window(backfill, 40)
        val after = amended.axis(.03f)
        assertEquals(before.x(mid), after.x(mid), .00001f)
        assertEquals(time, backfill[amended.start + checkNotNull(after.index(.5f))])
        amended.zoom(1.5f, .5f)
        val zoomed = nav.window(backfill, 40)
        assertEquals(time, backfill[zoomed.start + checkNotNull(zoomed.axis(.03f).index(.5f))])
    }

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

    @Test fun sessionHistoryIsNotTheLimitForZoomOut() {
        val times = (1L..985L).toList()
        val nav = FlowTime(continuous = true).apply { show(FlowPreset.SESSION) }
        val maximum = com.unitrading.chart.maxVisibleCandleCount(1300f).toInt()
        fun window() = nav.window(times, 35, maximum = maximum)
        assertEquals(times.size, window().slots)
        window().zoom(.25f, .5f)
        val full = window()
        assertEquals(maximum, full.slots)
        assertEquals(985, full.count)
        assertEquals(0, full.start)
        assertEquals(null, full.axis().index(.4f))
        assertEquals(984, full.axis().index(.9999f))
        full.center(200)
        assertEquals(985, window().count)
        window().pan(-.5f)
        assertTrue(window().count in 1..985)
        nav.show(FlowPreset.SESSION)
        assertEquals(985, window().slots)
        nav.reset()
        nav.window(listOf(985L), 35, maximum = maximum).zoom(.5f, .3f)
        assertEquals(35, window().slots)
    }

    @Test fun nativeDrawingCoordinatesMatchPaddedAndPannedFlowAxes() {
        val times = (0L..984L).toList()
        val nav = FlowTime(continuous = true).apply { show(FlowPreset.SESSION) }
        fun check() {
            val win = nav.window(times, 35, maximum = 2400)
            val axis = win.axis(BubbleColumns(1060f).inset(win.slots))
            val plot = axis.chartViewport(times.size, win.start)
            for (i in 0 until win.count) {
                val fraction = (win.start + i - plot.start(times.size) + .5) / plot.count
                assertEquals(axis.x(i).toDouble(), fraction, .00001)
            }
        }
        check()
        nav.window(times, 35, maximum = 2400).zoom(.4f, .41f)
        check()
        nav.window(times, 35, maximum = 2400).pan(.368f)
        check()
        nav.window(times, 35, maximum = 2400).zoom(40f, .8f)
        check()
        nav.window(times, 35, maximum = 2400).pan(-.61f)
        check()
    }
}
