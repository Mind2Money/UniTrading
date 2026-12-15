package com.unitrading.chart

import androidx.compose.ui.geometry.Rect
import com.unitrading.app.*
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.drawing.*
import com.unitrading.ui.alertLevelsForChart
import kotlin.test.*

class ChartAlertMarksTest {
    private val mnq = Instrument("MNQ", "Micro Nasdaq", "Futures", 2, 25, 500_000)
    private val price = AlertRule("a", "feed", "MNQ", 2, 25, Timeframe.M1, "Price", AlertCondition.UP, 2_660_000)
    private val scale = PriceScale(2_650_000.0, 2_670_000.0, 0f, 400f)
    private val plot = Rect(0f, 0f, 600f, 400f)
    private fun levels(vararg rules: AlertRule, drawing: Drawing? = null) =
        alertLevelsForChart(rules.toList(), "feed", mnq, 300_000, { drawing }, { emptyList() })

    @Test fun exactFeedContractAndPriceScaleAreRequired() {
        val matching = levels(price, price.copy(symbol = "MNQZ6"), price.copy(symbol = "NQ"),
            price.copy(feed = "other"), price.copy(decimals = 6), price.copy(tick = 10))
        assertEquals(listOf(ChartAlertLevel("a", "Price", 2_660_000)), matching)
        assertEquals("26600.00", mnq.formatPrice(matching.single().price))
    }

    @Test fun rangesAndDuplicatePricesLeaveTheOrderTagFree() {
        val zone = price.copy(id = "b", condition = AlertCondition.ENTER, upper = 2_660_025)
        val reserved = Rect(400f, 190f, 600f, 212f)
        val marks = placeAlertMarks(levels(price, zone), scale, plot, listOf(reserved), 22f, 4f, mnq::formatPrice) { 90f }
        assertEquals(2, marks.size)
        assertEquals(200f, marks.first().y)
        assertEquals("26600.00 ×2", marks.first().label)
        assertEquals("26600.25", marks.last().label)
        assertTrue(marks.none { it.bounds!!.overlaps(reserved) })
        assertFalse(marks.first().bounds!!.overlaps(marks.last().bounds!!))
    }

    @Test fun offscreenPricesShowOnlyTheNearestPerEdgeEvenWhenInverted() {
        val items = levels(price.copy(price = 2_690_000), price.copy(price = 2_680_000), price.copy(price = 2_620_000))
        fun labels(s: PriceScale) = placeAlertMarks(items, s, plot, emptyList(), 22f, 4f, mnq::formatPrice) { 100f }
            .map { it.label }
        assertEquals(listOf("↑ 26800.00", "↓ 26200.00"), labels(scale))
        assertEquals(listOf("↑ 26200.00", "↓ 26800.00"), labels(scale.copy(inverted = true)))
    }

    @Test fun drawingUsesLiveGeometryInsteadOfTheStoredAnchor() {
        val line = DrawingTarget("main", "MNQ", "line", DrawingTool.TREND_LINE)
        val rule = price.copy(drawing = line)
        val item = newDrawing(line.tool, line.id, listOf(DrawingPoint(0, 2_660_000.0), DrawingPoint(600_000, 2_661_000.0)))
        assertEquals(2_660_500L, levels(rule, drawing = item).single().price)
        assertTrue(levels(rule, drawing = item).single().projected)
        assertTrue(levels(rule).isEmpty())
    }
}
