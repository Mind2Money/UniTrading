package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineRegressionChannelTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val bars = listOf(100L, 300L, 200L, 600L, 700L).mapIndexed { index, price ->
        Candle(index * 60_000L, price, price, price, price, 1)
    }

    private fun compile(body: String) =
        compilePine("//@version=6\nindicator(\"Regression test\", overlay=true)\n${body.trimIndent()}")

    @Test fun regressionChannelFollowsReferenceLinesAndRealtimeRevisions() {
        // Adapted from TradingView's v6 example, “Filling the space between lines”.
        val script = compile("""
            int length = input.int(3)
            var line basis = line.new(na, na, na, na, extend=extend.right, color=chart.fg_color)
            var line upper = line.new(na, na, na, na, extend=extend.right, color=color.teal)
            var line lower = line.new(na, na, na, na, extend=extend.right, color=color.maroon)
            var linefill upperFill = linefill.new(basis, upper, color.new(color.teal, 80))
            var linefill lowerFill = linefill.new(basis, lower, color.new(color.maroon, 80))
            basis.set_xy1(bar_index - length + 1, ta.linreg(close, length, length - 1))
            basis.set_xy2(bar_index, ta.linreg(close, length, 0))
            float squared = 0.0
            for ago = 0 to length - 1
                squared += math.pow(close[ago] - basis.get_price(bar_index - ago), 2)
            float width = math.sqrt(squared / length) * 2
            upper.set_xy1(basis.get_x1(), basis.get_y1() + width)
            upper.set_xy2(basis.get_x2(), basis.get_y2() + width)
            lower.set_xy1(basis.get_x1(), basis.get_y1() - width)
            lower.set_xy2(basis.get_x2(), basis.get_y2() - width)
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val initial = assertNotNull(session.update(bars, true, false))
        val (upper, lower) = initial.drawings.filterIsInstance<PineDrawing.LineFill>()
        assertEquals(2.0, upper.first.x1)
        assertEquals(4.0, upper.first.x2)
        assertEquals(2.5, upper.first.y1, 1e-12)
        assertEquals(7.5, upper.first.y2, 1e-12)
        assertEquals(7.5 + sqrt(2.0), upper.second.y2, 1e-12)
        assertEquals(7.5 - sqrt(2.0), lower.second.y2, 1e-12)
        assertEquals(PineExtend.RIGHT, upper.first.extend)
        assertEquals(PineExtend.RIGHT, upper.second.extend)

        val revised = bars.dropLast(1) + bars.last().copy(high = 800, close = 800)
        val latest = assertNotNull(session.update(revised, true, false))
        val updated = latest.drawings.filterIsInstance<PineDrawing.LineFill>().first()
        assertEquals(25.0 / 3, updated.first.y2, 1e-12)
        assertEquals(runPine(script, revised, instrument, Timeframe.M1, chartForeground = 0, chartBackground = 0).drawings,
            latest.drawings)
        assertEquals(7.5, upper.first.y2, 1e-12)
    }

    @Test fun linefillReplacementAndLineDeletionInvalidateOldHandles() {
        val script = compile("""
            var line firstLine = line.new(0, 1, 2, 1)
            var line secondLine = line.new(0, 2, 2, 2)
            var linefill original = linefill.new(firstLine, secondLine, color.red)
            var linefill replacement = linefill(na)
            if bar_index == 1
                replacement := linefill.new(line1=secondLine, line2=firstLine, color=color.green)
                original.delete()
            if bar_index == 2
                replacement.set_color(color.blue)
            float value = replacement.get_line1().get_y1()
            if bar_index == 3
                line.delete(firstLine)
            plot(value)
            plot(na(replacement.get_line2()) ? 0 : 1)
        """)
        val result = runPine(script, bars.take(3), instrument, Timeframe.M1)
        val fill = result.drawings.filterIsInstance<PineDrawing.LineFill>().single()
        assertEquals(PINE_BLUE, fill.color)
        assertEquals(2.0, result.plots.first().values.last())
        val deleted = runPine(script, bars, instrument, Timeframe.M1)
        assertTrue(deleted.drawings.none { it is PineDrawing.LineFill })
        assertEquals(listOf(0.0, 1.0, 1.0, 0.0, 0.0), deleted.plots.last().values.toList())
    }

    @Test fun regressionIncludesMissingInputsAndAcceptsSeriesLengths() {
        val script = compile("""
            int length = bar_index % 2 == 0 ? 2 : 3
            float source = bar_index == 2 ? na : close
            plot(ta.linreg(source=source, length=length, offset=-1))
        """)
        val values = runPine(script, bars, instrument, Timeframe.M1).plots.single().values
        assertTrue(values.take(4).all { it.isNaN() })
        assertEquals(8.0, values.last(), 1e-12)
        assertFailsWith<PineException> { compile("plot(ta.linreg(close, 3, bar_index))") }
    }

    @Test fun regressionUsesTheSupportedFullHistoryWindow() {
        val bars = List(MAX_PINE_HISTORY) { index ->
            val price = 100L + index * 3
            Candle(index * 60_000L, price, price, price, price, 1)
        }
        val script = compile("plot(ta.linreg(close, $MAX_PINE_HISTORY, 0))")
        val values = runPine(script, bars, instrument, Timeframe.M1).plots.single().values
        assertTrue(values[values.lastIndex - 1].isNaN())
        assertEquals(bars.last().close / 100.0, values.last(), 1e-10)
    }
}
