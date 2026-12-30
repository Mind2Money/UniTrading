package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.RangeCandle
import kotlin.math.abs
import kotlin.test.*

class ChartGeometryTest {
    @Test fun extremaOnlyUseVisibleWicksAndPreferTheLastTie() {
        val bars = listOf(35L to 0L, 21L to 8L, 24L to 7L, 24L to 8L, 27L to 2L).mapIndexed { i, (high, low) ->
            Candle(i.toLong(), 12, high, low, 12)
        }
        assertEquals(VisibleExtremes(3, 2), visibleExtremes(bars, bars.indices) { it in 1..3 })
        assertEquals(VisibleExtremes(4, 4), visibleExtremes(bars, 1..4) { true })
        assertNull(visibleExtremes(bars, bars.indices) { false })
        assertNull(visibleExtremes(emptyList(), IntRange.EMPTY) { true })
    }

    @Test fun verticalDragKeepsCenterAndScalesWithPlotHeight() {
        for (height in listOf(400f, 1400f)) {
            val start = PriceScale(100.0, 500.0, 20f, 20f + height)
            val next = start.zoom(-height / 10, 4.0)
            assertEquals(400 * kotlin.math.exp(-.6), next.high - next.low, .001)
            assertEquals(300.0, (next.low + next.high) / 2, .001)
            assertEquals(start.low, next.zoom(height / 10, 4.0).low, .001)
            assertEquals(4.0, next.zoom(-height, 4.0).let { it.high - it.low }, .001)
        }
    }

    @Test fun rangeViewportTracksBarIdentityInsteadOfTimestamp() {
        fun bar(key: String, time: Long) = RangeCandle(key, time, 100, 101, 99, 100)
        val old = (0 until 100).map { bar("$it", (it / 3).toLong()) }
        val view = ChartViewport(20.0, 30.0)
        val appended = old + bar("100", old.last().timeMs)
        assertEquals(31.0, view.followingRange(old, appended).offset)
        val prepended = listOf(bar("older", -1)) + old
        assertEquals(30.0, view.followingRange(old, prepended).offset)
        assertEquals(0.0, ChartViewport(20.0, 0.0).followingRange(old, appended).offset)
        assertEquals(old[20].timeMs, rangeSlotTime(old, 20))
        assertNull(rangeSlotTime(old, -1))
        assertNull(rangeSlotTime(old, old.size))
    }
    @Test fun replayTimeTicksCoverTheEntireViewportFromTheFirstBarAndAfterPanning() {
        for (period in listOf(1_000L, 60_000L, 300_000L, 86_400_000L)) {
            val first = Candle(1_700_000_040_000L, 100, 101, 99, 100)
            val bars = listOf(first)
            for (offset in listOf(0.0, -40.0, -64.0)) {
                val view = ChartViewport(80.0, offset)
                val slots = view.slots(bars.size)
                val ticks = replayTimeAxisTicks(bars, slots, view.count, period, 1000f, 80f)
                assertEquals(4, ticks.size, "The time axis should span empty slots too: $slots, period=$period")
                assertTrue(ticks.all { it in slots })
                assertTrue(ticks.zipWithNext().all { (a, b) -> b - a == 20 })
                for (tick in ticks) assertEquals(first.timeMs + tick * period, slotTime(bars, tick, period))
            }
        }
        assertTrue(replayTimeAxisTicks(emptyList(), -79..0, 80.0, 60_000L, 1000f, 80f).isEmpty())
    }

    @Test fun replayTimeTicksSurviveRepeatedMissingBarsAndUseTheActualBarTime() {
        val period = 60_000L
        val bars = List(240) { i -> Candle(1_700_000_040_000L + i * period * 2, 100, 101, 99, 100) }
        val viewport = ChartViewport(80.0)
        val slots = viewport.slots(bars.size)
        val ticks = replayTimeAxisTicks(bars, slots, viewport.count, period, 800f, 80f)
        assertTrue(ticks.size >= 3, "Missing intervals must not suppress every following label")
        assertTrue(ticks.zipWithNext().all { (a, b) -> b - a >= 20 })
        ticks.forEach { assertEquals(bars[it].timeMs, slotTime(bars, it, period)) }
    }

    @Test fun replayTimeTicksFollowTheSameCandlesAcrossMinuteAndSecondUpdates() {
        for (period in listOf(1_000L, 5_000L, 60_000L)) {
            val bars = (0 until 240).map { i -> Candle(1_700_000_000_000L + i * period, 100, 101, 99, 100) }
            val view = ChartViewport(80.0, 0.0)
            fun ticks(series: List<Candle>) = replayTimeAxisTicks(series, view.range(series.size), view.count, period, 800f, 80f)
                .associate { i -> series[i].timeMs to (i - view.start(series.size)) }
            val before = ticks(bars.take(200))
            val after = ticks(bars.take(201))
            val common = before.keys intersect after.keys
            assertTrue(common.size >= 2, "Existing labels must survive the next bar: period=$period")
            for (time in common) assertEquals(before.getValue(time) - 1, after.getValue(time), .0001,
                "The same time moves with its candle, rather than changing at a fixed position")
            val intrabar = bars.take(200).dropLast(1) + bars[199].copy(high = 102, close = 101)
            assertEquals(before, ticks(intrabar), "Updates within the current bar must not move the time ticks")
        }
    }

    @Test fun replayTimeTicksStayAnchoredWhenPanningOrHistoryIsPrepended() {
        val period = 60_000L
        val bars = (0 until 250).map { i -> Candle(1_700_000_000_000L + i * period + if (i >= 140) 86_400_000L else 0, 100, 101, 99, 100) }
        val view = ChartViewport(80.0, 30.0)
        fun ticks(series: List<Candle>, viewport: ChartViewport) = replayTimeAxisTicks(series, viewport.range(series.size), viewport.count, period, 800f, 80f)
            .map { series[it].timeMs }.toSet()
        val before = ticks(bars, view)
        val afterPan = ticks(bars, view.copy(offset = 31.0))
        assertTrue((before intersect afterPan).size >= 2)
        val prefix = (1..20).reversed().map { i -> Candle(bars.first().timeMs - i * period, 100, 101, 99, 100) }
        assertEquals(before, ticks(prefix + bars, view), "Adding older history must not relabel the view")
        val indices = replayTimeAxisTicks(bars, view.range(bars.size), view.count, period, 800f, 80f)
        assertTrue(indices.zipWithNext().all { (a, b) -> b - a >= 20 }, "Session gaps must not crowd adjacent labels")
        assertTrue(replayTimeAxisTicks(bars, IntRange.EMPTY, 80.0, period, 800f, 80f).isEmpty())
    }

    @Test fun replayGridHoldsWithinRangeAndExpandsImmediatelyOnABreakout() {
        val target = PriceScale(9_990.0, 10_010.0, 20f, 340f)
        var held = replayAxisWindow(null, target, 0, tickSize = 25)
        val original = held.scale
        // Multiple updates to one bar, seconds and irregular bars use the same price thresholds.
        for (time in listOf(0L, 1L, 999L, 1_000L, 60_000L)) {
            for (price in listOf(10_050.0, 9_950.0, 10_025.0)) {
                held = replayAxisWindow(held, target.copy(low = price - 25, high = price + 25), time, 25)
                assertEquals(original, held.scale)
            }
        }
        val gap = target.copy(low = 9_900.0, high = 12_000.0)
        held = replayAxisWindow(held, gap, 61_000L, 25)
        assertTrue(held.scale.high > gap.high && held.scale.low < gap.low)
        val expanded = held.scale
        repeat(25) { held = replayAxisWindow(held, target, 61_000L, 25) }
        assertEquals(expanded, held.scale, "Repeated updates to one bar cannot cause contraction")
        repeat(15) { held = replayAxisWindow(held, target, 62_000L + it, 25) }
        assertEquals(expanded, held.scale)
        held = replayAxisWindow(held, target, 63_000L, 25)
        assertEquals(original, held.scale)
    }

    @Test fun priceLabelsFitShortAndTallPanesWithoutGettingTooDense() {
        assertEquals(1, priceAxisIntervals(0f, 1f, 14f))
        assertEquals(2, priceAxisIntervals(128f, 1f, 14f))
        assertEquals(7, priceAxisIntervals(500f, 1f, 14f))
        assertEquals(10, priceAxisIntervals(1600f, 1f, 14f))
        assertEquals(2, priceAxisIntervals(256f, 2f, 28f))
        assertTrue(priceAxisIntervals(500f, 1f, 50f) <= 4)
    }
    @Test fun candleBodiesGrowWithTheirSlotsAndNeverOverlap() {
        for (density in listOf(.6f, 1f, 2f, 3f)) {
            var previous = 0f
            var previousGap = 0f
            for (slot in listOf(.1f, .5f, 1f, 2f, 4f, 8f, 16f, 32f, 64f, 128f, 512f)) {
                val widths = candleWidths(slot, density)
                assertTrue(widths.body > previous, "body must grow when its slot grows: $slot")
                assertTrue(widths.body < slot, "neighbouring bodies must have a positive gap: $slot")
                assertTrue(widths.wick > 0f && widths.wick <= widths.body, "wick remains inside the body slot")
                val gap = slot - widths.body
                assertTrue(gap > previousGap, "the gap must grow with zoom: $slot")
                assertTrue(gap >= slot * .119f && gap <= slot * .281f, "keep a proportional gap")
                previous = widths.body
                previousGap = gap
            }
            assertTrue(candleWidths(2f, density).body > candleWidths(1.99f, density).body,
                "body width must not jump backwards at the two-pixel boundary")
        }
        assertEquals(1.12f, 4f - candleWidths(4f, 1f).body, .0001f, "normal zoom retains its previous gap")
        assertEquals(CandleWidths(0f, 0f), candleWidths(0f, 1f))
        assertEquals(CandleWidths(0f, 0f), candleWidths(Float.NaN, 1f))
    }
    @Test fun pixelWidthLimitKeepsLatestEdgeOrHistoricalCenter() {
        val following = ChartViewport(count = 1200.0, offset = 0.0).fitPixelWidth(300f, 5_000)
        assertEquals(600.0, following.count)
        assertEquals(0.0, following.offset)
        val historic = ChartViewport(count = 1200.0, offset = 1000.0)
        val limited = historic.fitPixelWidth(300f, 5_000)
        assertEquals(historic.start(5_000) + historic.count / 2, limited.start(5_000) + limited.count / 2, .0001)
        assertEquals(ChartViewport(), ChartViewport().fitPixelWidth(900f, 1_000))
        assertEquals(12.0, ChartViewport(count = 80.0).fitPixelWidth(5f, 1_000).count)
        val underPointer = ChartViewport(count = 100.0, offset = 1000.0)
        val limitedWheel = underPointer.zoomAt(100f, .25f, 5_000, maxVisibleCandleCount(300f))
        assertEquals(600.0, limitedWheel.count)
        assertEquals(underPointer.start(5_000) + .25 * underPointer.count, limitedWheel.start(5_000) + .25 * limitedWheel.count, .0001)
        assertEquals(2400.0, maxVisibleCandleCount(1_200f))
        assertEquals(2400.0, maxVisibleCandleCount(1_920f))
        assertEquals(1000.0, maxVisibleCandleCount(500f))
    }
    @Test fun invertedAndLogarithmicAxesRoundTripOrderPrices() {
        for (log in listOf(false, true)) for (inverted in listOf(false, true)) {
            val scale = PriceScale(100.0, 10_000.0, 20f, 620f, logarithmic = log, inverted = inverted)
            for (price in listOf(100L, 250L, 1_000L, 7_500L, 10_000L)) {
                assertEquals(price, scale.price(scale.y(price), 1), "log=$log inverted=$inverted price=$price")
            }
            assertTrue(if (inverted) scale.y(250) < scale.y(7_500) else scale.y(250) > scale.y(7_500))
            val dragged = scale.pinch(1.5, .35f, .65f, 1.0)
            assertTrue(abs(scale.price(20f + .35f * 600f, 1) - dragged.price(20f + .65f * 600f, 1)) <= 1)
        }
    }
    @Test fun lockedRatioSurvivesTimeZoomAndResize() {
        for (log in listOf(false, true)) {
            val scale = PriceScale(1_000.0, 10_000.0, 0f, 400f, logarithmic = log)
            val ratio = scale.barRatio(80.0, 800f)
            val changed = scale.copy(bottom = 500f).withBarRatio(ratio, 40.0, 1000f)
            assertEquals(ratio, changed.barRatio(40.0, 1000f), 1e-8)
        }
    }
    @Test fun pinchKeepsTimeAndPriceAnchoredAndHonorsLimits() {
        val original = ChartViewport(80.0, 100.0)
        val zoomed = original.pinch(2.0, .3f, .6f, 1000)
        assertEquals(40.0, zoomed.count)
        assertEquals(original.start(1000) + .3 * original.count, zoomed.start(1000) + .6 * zoomed.count, .00001)
        val scale = PriceScale(100.0, 500.0, 0f, 400f)
        val prices = scale.pinch(2.0, .25f, .75f, 4.0)
        assertEquals(200.0, prices.high - prices.low)
        assertEquals(400.0, prices.high - .75 * (prices.high - prices.low))
        assertEquals(12.0, original.pinch(100000.0, .5f, .5f, 1000).count)
        assertEquals(2400.0, original.pinch(.00001, .5f, .5f, 1000).count)
        assertEquals(original, original.pinch(Double.NaN, .5f, .5f, 1000))
        assertEquals(scale, scale.pinch(0.0, .5f, .5f, 4.0))
    }

    @Test fun axesZoomIndependentlyAndContinuousPanAllowsFutureSpace() {
        val original = ChartViewport()
        val zoomed = original.zoom(100f, 500f, 200)
        assertTrue(zoomed.count < original.count)
        assertEquals(original.start(200) + original.count / 2, zoomed.start(200) + zoomed.count / 2, .00001)
        val panned = original.pan(-.5f, 500f, 200)
        assertTrue(panned.offset < 0 && panned.offset > -1)
        assertEquals(120..199, original.range(200))
        val scale = PriceScale(100.0, 500.0, 0f, 400f)
        val expanded = scale.zoom(-100f, 4.0)
        assertTrue(expanded.high - expanded.low < scale.high - scale.low)
        assertEquals(300.0, (expanded.low + expanded.high) / 2)
        assertEquals(scale.y(300) + 50, scale.pan(50f).y(300), .001f)
        assertTrue(original.zoom(100000f, 500f, 200).count >= 12)
        assertTrue(original.zoom(-100000f, 500f, 200).count <= 1000)
        assertTrue(original.pan(100000f, 500f, 200).range(200).first >= 0)
    }
    @Test fun wheelKeepsAFollowingChartOnTheNewestBar() {
        val following = ChartViewport(80.0, 0.0)
        val out = following.zoomAt(3f, .25f, 1_000)
        assertTrue(out.count > following.count, "Rolling towards the user shows more bars")
        assertEquals(0.0, out.offset)
        val into = following.zoomAt(-3f, .25f, 1_000)
        assertTrue(into.count < following.count)
        assertEquals(0.0, into.offset)
        assertEquals(-10.0, ChartViewport(80.0, -10.0).zoomAt(1f, .5f, 1_000).offset, "Space left after the last bar stays as it is")
    }
    @Test fun wheelKeepsTheBarUnderThePointerWhileLookingBack() {
        val before = ChartViewport(100.0, 200.0)
        for (ticks in listOf(-2f, 2f)) {
            val after = before.zoomAt(ticks, .25f, 1_000)
            assertEquals(before.start(1_000) + .25 * before.count, after.start(1_000) + .25 * after.count, .00001)
        }
    }
    @Test fun wheelStopsAtTheNewestBarAndItsLimits() {
        val after = ChartViewport(80.0, 2.0).zoomAt(10f, 0f, 1_000)
        assertEquals(0.0, after.offset, "Zooming out of the recent past does not open space after the newest bar")
        assertEquals(2400.0, ChartViewport().zoomAt(1_000f, .5f, 1_000).count)
        assertEquals(12.0, ChartViewport().zoomAt(-1_000f, .5f, 1_000).count)
        val scale = PriceScale(100.0, 500.0, 0f, 400f)
        val wider = scale.zoomWheel(1f, 4.0)
        assertTrue(wider.high - wider.low > scale.high - scale.low)
        assertEquals(300.0, (wider.low + wider.high) / 2, .00001)
        assertEquals(scale.high - scale.low, scale.zoomWheel(1f, 4.0).zoomWheel(-1f, 4.0).let { it.high - it.low }, .001)
        assertEquals(4.0, scale.zoomWheel(-1_000f, 4.0).let { it.high - it.low }, .00001)
    }
    @Test fun priceWheelKeepsThePriceUnderThePointerOnEveryAxis() {
        for (log in listOf(false, true)) for (inverted in listOf(false, true)) {
            val before = PriceScale(100.0, 2500.0, 20f, 620f, logarithmic = log, inverted = inverted)
            for (y in listOf(20f, 170f, 320f, 470f, 620f)) {
                val after = before.zoomWheel(-1f, 4.0, y)
                assertEquals(before.valueAt(y), after.valueAt(y), 1e-7)
                assertEquals(before.barRatio(80.0, 900f) / 1.2, after.barRatio(80.0, 900f), 1e-7)
                val restored = after.zoomWheel(1f, 4.0, y)
                assertEquals(before.low, restored.low, 1e-7)
                assertEquals(before.high, restored.high, 1e-7)
            }
        }
    }

    @Test fun fractionalPriceWheelStepsAccumulateAndIgnoreInvalidInput() {
        val before = PriceScale(2000.0, 3200.0, 20f, 620f)
        val full = before.zoomWheel(-1f, 4.0, 170f)
        val parts = (1..8).fold(before) { scale, _ -> scale.zoomWheel(-.125f, 4.0, 170f) }
        assertEquals(1000.0, full.high - full.low, 1e-8)
        assertEquals(full.low, parts.low, 1e-8)
        assertEquals(full.high, parts.high, 1e-8)
        for (ticks in listOf(0f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY))
            assertEquals(before, before.zoomWheel(ticks, 4.0, 170f))
        assertEquals(before, before.zoomWheel(1f, 4.0, Float.NaN))
        assertEquals(before.zoomWheel(-1f, 4.0, before.top), before.zoomWheel(-1f, 4.0, 0f))
        val tight = before.zoomWheel(-1000f, 4.0, 170f)
        assertEquals(4.0, tight.high - tight.low, 1e-8)
        assertEquals(before.valueAt(170f), tight.valueAt(170f), 1e-8)
    }

    @Test fun coordinateRoundTripAndTickSnapping() {
        val scale = PriceScale(100.0, 500.0, 20f, 420f)
        for (price in 105L..495L step 5) assertTrue(abs(scale.price(scale.y(price), 5) - price) <= 5)
        assertEquals(500L, scale.price(-100f, 5))
        assertEquals(100L, scale.price(999f, 5))
        assertEquals(0L, scale.price(113.2f, 5) % 5)
    }
    @Test fun emptyAndConstantChartsHaveRange() {
        for (candles in listOf(emptyList(), listOf(Candle(0, 100, 100, 100, 100)))) {
            val scale = PriceScale.from(candles, emptyList(), 0f, 100f)
            assertTrue(scale.high > scale.low)
            assertTrue(scale.y(100).isFinite())
        }
    }
    @Test fun theAutomaticAxisCentresOnThePriceAndKeepsTradingPricesInView() {
        val bars = (0 until 20).map { Candle(it.toLong(), 1_000, 1_010L + it, 990L - it, 1_000) }
        val centred = PriceScale.centered(bars, emptyList(), 1_000.0, 0f, 100f)
        assertEquals(1_000.0, (centred.low + centred.high) / 2, .00001)
        val fitted = PriceScale.from(bars, emptyList(), 0f, 100f)
        assertEquals(fitted.high - fitted.low, centred.high - centred.low, .00001, "as tall as the bars need")
        // A stop far below widens the axis on both sides: the price stays in the middle.
        val stop = PriceScale.centered(bars, listOf(800), 1_000.0, 0f, 100f)
        assertEquals(1_000.0, (stop.low + stop.high) / 2, .00001)
        assertTrue(stop.low < 800)
        assertTrue(PriceScale.centered(emptyList(), emptyList(), 1.0, 0f, 100f).let { it.high > it.low && it.low >= 0.0 })
    }
    @Test fun theCentreStaysUntilThePriceMovesAQuarterOfTheAxis() {
        assertEquals(1_000.0, PriceScale.followedCenter(null, 1_000, 100.0))
        assertEquals(1_000.0, PriceScale.followedCenter(1_000.0, 1_020, 100.0), "a small move keeps the bars still")
        assertEquals(1_030.0, PriceScale.followedCenter(1_000.0, 1_030, 100.0), "a larger one centres again")
    }
    @Test fun aKeptAxisMustStillSuitTheBars() {
        val fitted = PriceScale(1_000.0, 1_100.0, 0f, 100f)
        assertTrue(PriceScale(1_020.0, 1_080.0, 0f, 1f).suits(fitted))
        assertFalse(PriceScale(2_000.0, 2_100.0, 0f, 1f).suits(fitted), "the market moved away from it")
        assertFalse(PriceScale(0.0, 1_000_000.0, 0f, 1f).suits(fitted), "prices in other units")
        assertFalse(PriceScale(1_049.0, 1_050.0, 0f, 1f).suits(fitted))
    }
    @Test fun nearbyPriceLabelsStaySeparateAndInsideBounds() {
        assertEquals(listOf(100f, 125f, 150f), spreadLabelCenters(listOf(100f, 105f, 110f), 20f, 200f, 25f))
        assertEquals(listOf(150f, 175f, 200f), spreadLabelCenters(listOf(180f, 190f, 199f), 20f, 200f, 25f))
        assertEquals(listOf(20f), spreadLabelCenters(listOf(-5f), 20f, 200f, 25f))
        assertEquals(emptyList(), spreadLabelCenters(emptyList(), 20f, 200f, 25f))
        assertEquals(listOf(20f, 25f, 30f), spreadLabelCenters(listOf(20f, 20f, 20f), 20f, 30f, 25f))
    }
    @Test fun reservedRoomKeepsStackedLinesClearOfNeighboursAndBounds() {
        // Middle label reserves 10px above and below: neighbours move away by the gap plus the reservation.
        assertEquals(listOf(100f, 135f, 170f), spreadLabelCenters(listOf(100f, 105f, 110f), 20f, 400f, 25f, listOf(0f, 10f, 0f), listOf(0f, 10f, 0f)))
        // Reservations also keep the stacked lines inside the axis.
        assertEquals(listOf(35f), spreadLabelCenters(listOf(10f), 20f, 400f, 25f, listOf(15f), listOf(0f)))
        assertEquals(listOf(385f), spreadLabelCenters(listOf(399f), 20f, 400f, 25f, listOf(0f), listOf(15f)))
        // Without room for the reservation the layout falls back to uniform spacing instead of overlapping.
        assertEquals(spreadLabelCenters(listOf(50f, 60f), 0f, 30f, 25f), spreadLabelCenters(listOf(50f, 60f), 0f, 30f, 25f, listOf(0f, 100f), listOf(0f, 0f)))
        assertEquals(spreadLabelCenters(listOf(100f, 105f, 110f), 20f, 200f, 25f), spreadLabelCenters(listOf(100f, 105f, 110f), 20f, 200f, 25f, listOf(0f, 0f, 0f), listOf(0f, 0f, 0f)))
    }
    @Test fun seriesChangesKeepTheBarsOnScreen() {
        fun bars(range: IntRange) = range.map { Candle(it.toLong(), 100, 100, 100, 100) }
        val moved = ChartViewport(offset = 30.0)
        assertEquals(moved, moved.following(bars(100..199), bars(0..199)), "older history lands off-screen")
        assertEquals(32.0, moved.following(bars(0..99), bars(0..101)).offset, "new bars push the view back")
        assertEquals(31.0, moved.following(bars(0..1999), bars(1..2000)).offset, "a full series drops its oldest bar")
        assertEquals(60.0, ChartViewport(offset = 20.0).following(bars(0..49) + bars(90..99), bars(0..99)).offset, "a filled gap right of the view counts")
        assertEquals(20.0, ChartViewport(offset = 20.0).following(bars(0..9) + bars(50..99), bars(0..99)).offset, "a filled gap left of the view does not")
        val latest = ChartViewport()
        assertEquals(latest, latest.following(bars(100..199), bars(0..199)))
        assertEquals(latest, latest.following(bars(0..99), bars(0..101)))
        val space = ChartViewport(offset = -5.0)
        assertEquals(space, space.following(bars(100..199), bars(0..199)))
        assertEquals(-4.0, space.following(bars(0..99), bars(0..100)).offset, "the next bar fills the space after the newest one")
        assertEquals(moved, moved.following(emptyList(), bars(0..199)))
        assertEquals(0.0, moved.following(bars(0..99), emptyList()).offset, "an emptied series cannot leave the view past its end")
    }
    @Test fun slotsContinuePastTheLoadedBars() {
        val following = ChartViewport(80.0, 0.0)
        assertEquals(120..199, following.slots(200), "a following view ends on the newest bar")
        assertEquals(160, following.slotAt(.5, 200))
        assertEquals(199, following.slotAt(1.0, 200), "the right edge belongs to the last slot")
        assertEquals(199, following.slotAt(5.0, 200), "right of the plot")
        assertEquals(120, following.slotAt(-.2, 200), "left of the plot")
        val space = ChartViewport(80.0, -10.0)
        assertEquals(130..199, space.range(200))
        assertEquals(130..209, space.slots(200), "ten empty slots follow the newest bar")
        assertEquals(199, space.slotAt(69.5 / 80, 200))
        assertEquals(200, space.slotAt(70.5 / 80, 200), "the first slot after the newest bar")
        assertEquals(209, space.slotAt(.999, 200))
        assertEquals(130..210, ChartViewport(80.0, -10.4).slots(200), "a slot cut by an edge of the plot counts")
        val short = ChartViewport(80.0, 0.0)
        assertEquals(0..29, short.range(30))
        assertEquals(-50..29, short.slots(30), "a short history leaves slots before its oldest bar")
        assertEquals(-50, short.slotAt(.001, 30))
        assertEquals(-1, short.slotAt(49.5 / 80, 30))
        assertEquals(0, short.slotAt(50.5 / 80, 30))
    }
    @Test fun slotTimesContinueOnePeriodPerSlotPastEitherEnd() {
        val bars = listOf(1_000L, 1_060L, 1_300L).map { Candle(it, 100, 100, 100, 100) }
        assertEquals(1_060L, slotTime(bars, 1, 60))
        assertEquals(1_300L, slotTime(bars, 2, 60), "a loaded bar keeps its own time after a gap")
        assertEquals(1_360L, slotTime(bars, 3, 60))
        assertEquals(1_480L, slotTime(bars, 5, 60))
        assertEquals(940L, slotTime(bars, -1, 60))
        assertNull(slotTime(emptyList(), 0, 60))
    }
    @Test fun viewportCannotEscapeHistory() {
        assertEquals(IntRange.EMPTY, visibleRange(0, 100, 0))
        assertEquals(0..9, visibleRange(10, 100, 10000))
        assertEquals(80..99, visibleRange(100, 20, 0))
        assertEquals(0..19, visibleRange(100, 20, 10000))
        assertEquals(0, candleIndex(-99f, 0f, 100f, 10))
        assertEquals(9, candleIndex(999f, 0f, 100f, 10))
    }
}

