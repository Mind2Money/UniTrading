package com.unitrading.app

import com.unitrading.broker.Candle
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.chart.drawing.*
import kotlin.test.*

class AlertRulesTest {
    private val base = AlertRule("id", "feed", "NQ", 2, 25, Timeframe.M1, "test", AlertCondition.CROSS, 100,
        frequency = AlertFrequency.EVERY)
    private fun quote(ms: Long, price: Long, level: Double = 100.0) =
        AlertSample(ms, price, AlertBounds(level, 200.0), ms / 60000 * 60000)
    private fun hits(rule: AlertRule, vararg sequence: Long): List<Long> {
        val evaluator = AlertEvaluator()
        var current = rule
        return sequence.asList().mapIndexedNotNull { i, price ->
            evaluator.observe(current, quote(i * 1000L, price))?.let { hit ->
                current = current.copy(firedAt = hit.time, firedBar = hit.bar)
                hit.time
            }
        }
    }

    @Test fun directionalCrossingDoesNotFireOnEveryQuoteAboveTheLine() {
        assertEquals(listOf(1000L, 4000L), hits(base, 99, 100, 101, 110, 99))
        assertEquals(listOf(2000L), hits(base.copy(condition = AlertCondition.UP), 101, 99, 101, 102))
        assertEquals(listOf(1000L), hits(base.copy(condition = AlertCondition.DOWN), 101, 99, 101, 102))
        assertEquals(listOf(2000L, 3000L), hits(base.copy(condition = AlertCondition.ABOVE), 99, 100, 101, 102))
        assertEquals(listOf(2000L), hits(base.copy(condition = AlertCondition.BELOW), 100, 100, 99))
    }
    @Test fun rangesIncludeTheirBoundariesAndCheckTransitions() {
        assertEquals(listOf(1000L, 4000L), hits(base.copy(condition = AlertCondition.ENTER), 50, 100, 180, 300, 200))
        assertEquals(listOf(3000L), hits(base.copy(condition = AlertCondition.EXIT), 50, 100, 180, 300, 200))
    }
    @Test fun breakoutsRequireMovingStrictlyBeyondTheBoundaryAndCanSkipTheZone() {
        val upper = base.copy(condition = AlertCondition.BREAK_HIGH)
        val lower = base.copy(condition = AlertCondition.BREAK_LOW)
        assertEquals(listOf(2000L, 5000L), hits(upper, 150, 200, 201, 210, 70, 220))
        assertEquals(listOf(2000L, 5000L), hits(lower, 150, 100, 99, 80, 210, 90))
        assertTrue(hits(upper, 205, 206, 207).isEmpty())
        assertTrue(hits(lower, 95, 94, 93).isEmpty())
    }

    @Test fun respectsOnceBarAndCooldown() {
        for (mode in listOf(AlertFrequency.ONCE, AlertFrequency.BAR)) {
            assertEquals(listOf(1000L), hits(base.copy(frequency = mode), 95, 105, 92, 106))
        }
        assertEquals(listOf(1000L, 4000L), hits(base.copy(frequency = AlertFrequency.INTERVAL, cooldownSeconds = 3),
            90, 110, 90, 110, 90))
    }
    @Test fun aCloseIsConfirmedOnlyAfterTheNextQuoteAndNeverUsesItsPrice() {
        val evaluator = AlertEvaluator()
        val rule = base.copy(frequency = AlertFrequency.CLOSE)
        listOf(quote(1, 101), quote(2, 99), quote(60_000, 98), quote(65_000, 120)).forEach {
            assertNull(evaluator.observe(rule, it))
        }
        assertEquals(quote(65_000, 120), evaluator.observe(rule, quote(121_000, 95)))
        assertNull(evaluator.observe(rule, quote(122_000, 90)))
    }
    @Test fun movingLineAndOutOfOrderQuotes() {
        val state = AlertEvaluator()
        assertNull(state.observe(base, quote(10, 99)))
        assertNull(state.observe(base, quote(10, 99)))
        assertNull(state.observe(base, quote(9, 150)))
        assertNotNull(state.observe(base, quote(11, 99, 98.0)))
    }
    @Test fun usesChartBarCoordinatesAcrossClosedSessionsAndRespectsDirection() {
        val a = DrawingPoint(0, 100.0)
        val b = DrawingPoint(600_000, 140.0)
        val bars = listOf(0L, 60_000L, 600_000L).map { Candle(it, 1, 1, 1, 1) }
        fun at(tool: DrawingTool, time: Long, right: Boolean = false, points: List<DrawingPoint> = listOf(a, b)) =
            newDrawing(tool, "line", points).alertBounds(time, Timeframe.M1, bars, right)
        assertEquals(AlertBounds(120.0), at(DrawingTool.TREND_LINE, 60_000))
        assertNull(at(DrawingTool.TREND_LINE, 660_000))
        assertEquals(AlertBounds(160.0), at(DrawingTool.TREND_LINE, 660_000, true))
        assertEquals(AlertBounds(160.0), at(DrawingTool.RAY, 660_000))
        assertNull(at(DrawingTool.RAY, 660_000, points = listOf(b, a)))
        assertEquals(AlertBounds(80.0), at(DrawingTool.EXTENDED_LINE, -60_000))
        assertEquals(AlertBounds(100.0, 140.0), at(DrawingTool.RECTANGLE, 60_000))
        assertNull(at(DrawingTool.RECTANGLE, 660_000))
        assertEquals(AlertBounds(100.0), at(DrawingTool.HORIZONTAL_LINE, -60_000))
        assertNull(at(DrawingTool.HORIZONTAL_RAY, -60_000))
        assertNull(at(DrawingTool.TREND_LINE, 0, points = listOf(a, a)))
        assertNull(at(DrawingTool.VERTICAL_LINE, 0))
    }
    @Test fun templatesUseFixedPointQuotesAndValidateTickSizes() {
        val rule = base.copy(template = "{{ticker}} {{interval}} {{alert_price}} {{close}} {{condition}}")
        assertEquals("NQ 1分钟 1.00 1.25 穿越", rule.message(quote(1000, 125)))
        assertNull(rule.validation())
        assertNotNull(rule.copy(price = 103).validation())
        assertNotNull(rule.copy(condition = AlertCondition.ENTER, upper = 99).validation())
        assertNotNull(rule.copy(channels = emptySet()).validation())
        assertNotNull(rule.copy(frequency = AlertFrequency.INTERVAL).validation())
        assertFalse(rule.copy(expires = 2000L).active(2000))
        assertEquals(45L, AlertPrice.AUTO.of(Quote(45, 50, 1)))
        assertNull(AlertPrice.LAST.of(Quote(45, 50, 1)))
        assertEquals(48L, AlertPrice.AUTO.of(Quote(45, 50, 1, 48)))
        assertEquals(50L, AlertPrice.ASK.of(Quote(45, 50, 1, 48)))
    }
}
