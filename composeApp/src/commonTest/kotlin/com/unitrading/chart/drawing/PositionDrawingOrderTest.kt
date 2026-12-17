package com.unitrading.chart.drawing

import com.unitrading.broker.*
import com.unitrading.chart.IndicatorInterval
import com.unitrading.chart.IndicatorIntervalRange
import com.unitrading.chart.IndicatorVisibility
import kotlinx.serialization.json.Json
import kotlin.test.*

class PositionDrawingOrderTest {
    private val spec = Instrument("MES", "MES", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, maxLotsHundredths = 10_000, quantityDecimals = 0, minStopTicks = 1)
    private val quote = Quote(550_000, 550_025, 1)
    private fun drawing(long: Boolean, entry: Long): Drawing {
        val direction = if (long) 1 else -1
        return Drawing("d", if (long) DrawingTool.LONG_POSITION else DrawingTool.SHORT_POSITION,
            listOf(DrawingPoint(1, entry.toDouble()), DrawingPoint(2, entry.toDouble()), DrawingPoint(1, (entry + direction * 200).toDouble()),
                DrawingPoint(1, (entry - direction * 100).toDouble())), params = mapOf("accountSize" to 1000.0, "riskPercent" to 1.0))
    }
    @Test fun longUsesAskForLimitOrStopAndKeepsBothProtectionPrices() {
        val stop = positionDrawingOrder(drawing(true, 550_050), spec, quote)
        assertEquals(OrderKind.STOP, stop.kind)
        assertEquals(Side.BUY, stop.side)
        assertEquals(200L, stop.lotsHundredths)
        assertEquals(549_950L, stop.stopLoss)
        assertEquals(550_250L, stop.takeProfit)
        assertTrue(stop.fromPositionDrawing)
        assertEquals(OrderKind.LIMIT, positionDrawingOrder(drawing(true, 550_025), spec, quote).kind)
        assertEquals(OrderKind.LIMIT, positionDrawingOrder(drawing(true, 550_000), spec, quote).kind)
    }
    @Test fun shortUsesBidForLimitOrStopIncludingEqualPrice() {
        assertEquals(OrderKind.STOP, positionDrawingOrder(drawing(false, 549_975), spec, quote).kind)
        assertEquals(OrderKind.LIMIT, positionDrawingOrder(drawing(false, 550_000), spec, quote).kind)
        assertEquals(OrderKind.LIMIT, positionDrawingOrder(drawing(false, 550_025), spec, quote).kind)
    }
    @Test fun invalidRiskPriceOrUnavailableContractNeverProducesAnOrder() {
        assertFailsWith<IllegalArgumentException> { positionDrawingOrder(drawing(true, 550_001), spec, quote) }
        assertFailsWith<IllegalArgumentException> { positionDrawingOrder(drawing(true, 550_000).copy(params = mapOf("accountSize" to 1.0, "riskPercent" to 1.0)), spec, quote) }
        assertFailsWith<IllegalArgumentException> { positionDrawingOrder(drawing(true, 550_000), spec.copy(isContinuous = true), quote) }
    }
    @Test fun visibilityPresetsUseExactTimeframeAndPreserveOldDefaults() {
        val d = drawing(true, 550_000)
        assertTrue(d.visibleOn(Timeframe.M1))
        val only = d.copy(timeVisibility = DrawingTimeVisibility.CURRENT, visibilityReferenceSeconds = Timeframe.ofMinutes(8).seconds)
        assertTrue(only.visibleOn(Timeframe.ofMinutes(8)))
        assertFalse(only.visibleOn(Timeframe.M5))
        assertFalse(only.visibleOn(Timeframe.ofMinutes(10)))
        val above = only.copy(timeVisibility = DrawingTimeVisibility.CURRENT_AND_ABOVE)
        assertFalse(above.visibleOn(Timeframe.M5)); assertTrue(above.visibleOn(Timeframe.ofMinutes(8))); assertTrue(above.visibleOn(Timeframe.M15))
        val below = only.copy(timeVisibility = DrawingTimeVisibility.CURRENT_AND_BELOW)
        assertTrue(below.visibleOn(Timeframe.M5)); assertTrue(below.visibleOn(Timeframe.ofMinutes(8))); assertFalse(below.visibleOn(Timeframe.M15))
        assertFalse(d.copy(hiddenIntervals = setOf(IntervalBucket.MINUTES)).visibleOn(Timeframe.M1))
    }

    @Test fun entryMovesTogetherAndOffsetsRoundTripOnBothSides() {
        for (long in listOf(true, false)) {
            val original = drawing(long, 550_000)
            val initial = PositionInputs.from(original, spec)
            assertEquals("8", initial.target.ticks)
            assertEquals("4", initial.stop.ticks)
            val moved = initial.moved("5501.00", spec)
            assertEquals(if (long) "5503.00" else "5499.00", moved.target.price)
            assertEquals(if (long) "5500.00" else "5502.00", moved.stop.price)
            val next = moved.copy(target = moved.level(spec, true, ticks = "16"),
                stop = moved.level(spec, false, price = if (long) "5499.50" else "5502.50"))
            val d = assertNotNull(next.resolve(original, spec))
            assertEquals(original.points.map { it.timeMs }, d.points.map { it.timeMs })
            assertEquals(listOf(550100.0, 550100.0), d.points.take(2).map { it.price })
            assertEquals("6", next.stop.ticks)
            assertEquals(next, PositionInputs.from(d, spec))
            val request = positionDrawingOrder(d, spec, quote)
            assertEquals(d.points[2].price.toLong(), request.takeProfit)
            assertEquals(d.points[3].price.toLong(), request.stopLoss)
            assertNull(next.moved("5500.01", spec).resolve(original, spec))
            assertNull(next.copy(target = next.stop).resolve(original, spec))
            assertNull(next.copy(lots = "0.5").resolve(original, spec))
            assertNull(next.copy(leverage = "0").resolve(original, spec))
        }
    }

    @Test fun protectionPricesEnteredBeforeTheEntryAreRetainedAndRevalidated() {
        for (long in listOf(true, false)) {
            val d = drawing(long, 550_000)
            val empty = PositionInputs.from(d, spec).moved("", spec)
            val tp = if (long) "5502.00" else "5498.00"
            val sl = if (long) "5499.00" else "5501.00"
            val draft = empty.copy(target = empty.level(spec, true, price = tp), stop = empty.level(spec, false, price = sl))
            assertNull(draft.resolve(d, spec))
            assertNull(draft.moved("5500.01", spec).resolve(d, spec))
            val restored = draft.moved("5500.00", spec)
            assertEquals(PositionInputs.Level("8", tp), restored.target)
            assertEquals(PositionInputs.Level("4", sl), restored.stop)
            assertEquals(d.points, assertNotNull(restored.resolve(d, spec)).points)
        }
    }

    @Test fun fixedRiskManualFxAndLeverageUseTheSameWholeLotsAsReview() {
        val d = drawing(true, 550_000)
        val fixed = PositionInputs.from(d, spec).switchRisk()
        assertEquals("10", fixed.risk)
        assertEquals("1", fixed.switchRisk().risk)
        fun quantity(input: PositionInputs) = positionDrawingOrder(assertNotNull(input.resolve(d, spec)), spec, quote).lotsHundredths
        assertEquals(200L, quantity(fixed.copy(lots = "4")))
        assertEquals(100L, quantity(fixed.copy(lots = "1")))
        assertEquals(100L, quantity(fixed.copy(leverage = "30")))
        assertEquals(100L, quantity(fixed.copy(currency = "CAD", rate = "2")))
        assertNull(fixed.copy(currency = "CAD", rate = "").resolve(d, spec))
        assertNull(fixed.copy(risk = "1001").resolve(d, spec))
        assertNull(fixed.copy(risk = "NaN").resolve(d, spec))
        assertFailsWith<IllegalArgumentException> { quantity(fixed.copy(leverage = "2")) }
    }

    @Test fun chosenStatisticsAndLabelsAffectTheRenderedSceneAndSurviveDefaults() {
        val d = drawing(false, 40000).copy(style = DrawingStyle(showPrices = true), position = PositionOptions(alwaysShow = false, stopColor = "#123456",
            targetOpacity = .4f, precision = 2, statistics = setOf(PositionStat.SL_TICKS, PositionStat.QUANTITY)))
        val ctx = testContext()
        assertTrue(buildScene(d, ctx).parts.none { it is TextPart })
        val labels = buildScene(d, ctx, expanded = true).parts.filterIsInstance<TextPart>().map { it.text }
        assertEquals(2, labels.size)
        assertTrue(labels.any { "止损" in it && "4 ticks" in it })
        assertTrue(labels.any { "数量" in it && ".50" in it })
        val all = d.copy(position = d.position.copy(alwaysShow = true, statistics = PositionStat.entries.toSet()))
        assertEquals(3, buildScene(all, ctx).parts.filterIsInstance<TextPart>().size)
        assertEquals(3, buildScene(all, ctx).marks.filterIsInstance<PriceMark>().size)
        assertTrue(buildScene(all.copy(style = all.style.copy(showPrices = false)), ctx).marks.none { it is PriceMark })
        val fresh = drawing(false, 40500)
        val defaults = Json.decodeFromString<DrawingDefaults>(Json.encodeToString(DrawingDefaults.of(all)))
        assertEquals(all.position, defaults.applyTo(fresh).position)
        assertEquals(fresh.points, defaults.applyTo(fresh).points)
    }

    @Test fun customRangesApplyToEveryToolAndRangeChartsIndependently() {
        val visibility = IndicatorVisibility(mapOf(
            IndicatorInterval.SECONDS to IndicatorIntervalRange(false),
            IndicatorInterval.MINUTES to IndicatorIntervalRange(from = 5, through = 15),
            IndicatorInterval.HOURS to IndicatorIntervalRange(from = 2),
            IndicatorInterval.DAYS to IndicatorIntervalRange(from = 1, through = 3),
        ), rangeBars = false)
        for (tool in DrawingTool.entries) {
            val d = newDrawing(tool, "id", emptyList()).withVisibility(visibility)
            assertFalse(d.visibleOn(Timeframe.ofSeconds(15)), tool.name)
            assertFalse(d.visibleOn(Timeframe.M1))
            assertTrue(d.visibleOn(Timeframe.M5))
            assertTrue(d.visibleOn(Timeframe.M15))
            assertFalse(d.visibleOn(Timeframe.ofMinutes(30)))
            assertFalse(d.visibleOn(Timeframe.ofMinutes(60)))
            assertTrue(d.visibleOn(Timeframe.ofMinutes(120)))
            assertTrue(d.visibleOn(Timeframe.ofMinutes(1440)))
            assertFalse(d.visibleOn(Timeframe.ofMinutes(1440 * 4)))
            assertFalse(d.visibleOn(Timeframe.M5, rangeChart = true))
            assertTrue(d.withVisibility(visibility.copy(rangeBars = true)).visibleOn(Timeframe.M1, rangeChart = true))
            assertEquals(visibility, Json.decodeFromString<Drawing>(Json.encodeToString(d)).visibility)
        }
    }

    @Test fun presetsConvertToEquivalentEditableRangesWithoutChangingTimeUnits() {
        val samples = listOf(15, 60, 480, 900, 3600, 7200, 86400, 172800).map { Timeframe.ofSeconds(it) }
        for (mode in DrawingTimeVisibility.entries) for (reference in samples) {
            val old = drawing(true, 40000).copy(timeVisibility = mode, visibilityReferenceSeconds = reference.seconds)
            val edited = old.withVisibility(old.editableVisibility())
            for (frame in samples) assertEquals(old.visibleOn(frame), edited.visibleOn(frame), "$mode $reference $frame")
        }
    }
}
