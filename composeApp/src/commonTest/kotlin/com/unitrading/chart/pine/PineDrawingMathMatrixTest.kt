package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineDrawingMathMatrixTest {
    private val symbol = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val bars = List(6) { index -> Candle(index * 60_000L, 1_000, 1_250, 800, 1_000L + index, 1) }

    private fun compile(body: String, libraries: Map<String, String> = emptyMap()) =
        compilePine("//@version=6\nindicator(\"Drawing and matrix\", overlay=true)\n${body.trimIndent()}", libraries)

    @Test fun arrowsAreStringsInInputsAndSurviveCopyAndStyleChanges() {
        val script = compile("""
            style = input.string(line.style_arrow_left, options = [line.style_arrow_left, line.style_arrow_right, line.style_arrow_both])
            if barstate.islast
                line a = line.new(time - 60000, 9, time, 11, xloc=xloc.bar_time, style=style)
                line b = a.copy()
                b.set_style(line.style_arrow_right)
                line c = a.copy()
                c.set_style(line.style_dashed)
                chart.point p = chart.point.from_index(0, 10)
                chart.point q = chart.point.from_index(2, 11)
                polyline.new(array.from(p, q), line_style=line.style_arrow_both)
        """)
        val styleKey = script.inputs.single().key
        val result = runPine(script, bars, symbol, Timeframe.M1, inputOverrides = mapOf(styleKey to "arrow_both"))
        val lines = result.drawings.filterIsInstance<PineDrawing.Line>()
        assertEquals(listOf(PineLineArrows.BOTH, PineLineArrows.RIGHT, PineLineArrows.NONE), lines.map { it.arrows })
        assertEquals(PineStroke.DASHED, lines.last().pattern)
        assertEquals(listOf(240_000.0, 300_000.0), listOf(lines.first().x1, lines.first().x2))
        assertEquals(PineLineArrows.BOTH, result.drawings.filterIsInstance<PineDrawing.Polyline>().single().arrows)
    }

    @Test fun objectsKeepFormattingAcrossCopiesAndLinefillEnumerationTracksDeletion() {
        val result = runPine(compile("""
            var line a = line.new(0, 8, 2, 8)
            var line b = line.new(0, 9, 2, 9)
            var linefill shade = linefill.new(a, b, color.red)
            var box bx = box.new(0, 11, 2, 9, text="box", text_font_family=font.family_monospace, text_formatting=text.format_italic)
            var label tag = label.new(1, 10, "label", text_formatting=text.format_bold)
            var table t = table.new(position.top_right, 1, 1)
            int fillsBefore = array.size(linefill.all)
            if bar_index == 1
                b.delete()
                box other = bx.copy()
                other.set_text_size(16)
                other.set_text_formatting(text.format_bold + text.format_italic)
                tag.set_text_formatting(text.format_none)
                table.cell(t, 0, 0, "cell", text_font_family=font.family_monospace, text_formatting=text.format_bold)
                t.cell_set_text_formatting(0, 0, text.format_italic)
            plot(fillsBefore)
            plot(array.size(linefill.all))
        """), bars, symbol, Timeframe.M1)
        assertEquals(1.0, result.plots[0].values[1])
        assertEquals(0.0, result.plots[1].values[1])
        val boxes = result.drawings.filterIsInstance<PineDrawing.Box>()
        assertEquals(listOf(2, 3), boxes.map { it.textFormatting })
        assertEquals(16f, boxes.last().textSize)
        assertTrue(boxes.all { it.monospace })
        assertEquals(0, result.drawings.filterIsInstance<PineDrawing.Label>().single().textFormatting)
        val cell = result.priceTables.single().cells.getValue(0)
        assertTrue(cell.monospace)
        assertEquals(2, cell.textFormatting)
    }

    @Test fun importedConstantsAndExportedMethodsCanProduceMatricesAndDrawings() {
        val source = """
            //@version=6
            library("Geometry")
            export const float angle = math.toradians(180)
            export const int width = math.ceil(math.sqrt(5))
            export matrixOf(float value = angle) =>
                matrix.new<float>(1, 2, value)
            export method meanRow(matrix<float> self) =>
                self.row(0).avg()
            export mark(simple string style = line.style_arrow_right) =>
                line.new(bar_index, close, bar_index + 1, close, style=style, width=width)
        """.trimIndent()
        val script = compile("""
            import Check/Geometry/2 as g
            angle = input.float(g.angle, options=[g.angle, math.pi / 2])
            if barstate.islast
                g.mark()
            plot(g.matrixOf().meanRow())
            plot(angle)
        """, mapOf("Check/Geometry/2" to source))
        assertEquals(PI.toString(), script.inputs.single().defaultValue)
        val result = runPine(script, bars, symbol, Timeframe.M1)
        assertEquals(listOf(PI, PI), result.plots.map { it.values.last() })
        val line = result.drawings.filterIsInstance<PineDrawing.Line>().single()
        assertEquals(3f, line.width)
        assertEquals(PineLineArrows.RIGHT, line.arrows)
    }

    @Test fun matrixArithmeticUsesDimensionsAndCopiesPrimitiveRowsAndColumns() {
        val result = runPine(compile("""
            var matrix<int> a = matrix.new<int>(2, 2, 0)
            var matrix<int> b = matrix.new<int>(2, 2, 2)
            var int trace = na
            var int product = na
            var int vector = na
            var int transposed = na
            var int removed = na
            var int independent = na
            var int elements = na
            if barstate.isfirst
                a.set(0, 0, 1)
                a.set(0, 1, 2)
                a.set(1, 0, 3)
                a.set(1, 1, 4)
                trace := a.trace()
                product := matrix.mult(id1=a, id2=b).get(1, 0)
                vector := a.mult(array.from(4, 5)).get(0)
                transposed := a.transpose().diff(1).sum(b).get(0, 1)
                matrix<int> c = a.copy()
                c.fill(9, 1, 2, 0, 1)
                array<int> r = c.row(1)
                array<int> col = c.col(0)
                r.set(0, 999)
                col.set(1, 999)
                independent := c.get(1, 0) + a.get(1, 0)
                c.add_col(1, array.from(11, 12))
                removed := c.remove_col(1).get(1)
                c.reshape(1, 4)
                elements := c.elements_count() + c.get(0, 3)
            plot(trace)
            plot(product)
            plot(vector)
            plot(transposed)
            plot(removed)
            plot(independent)
            plot(elements)
        """), bars, symbol, Timeframe.M1)
        assertEquals(listOf(5.0, 14.0, 14.0, 4.0, 12.0, 12.0, 8.0), result.plots.map { it.values.last() })
        val badShape = compile("""
            var matrix<float> a = matrix.new<float>(1, 2, 1)
            var matrix<float> b = matrix.new<float>(1, 2, 1)
            if barstate.isfirst
                a.mult(b)
            plot(close)
        """)
        assertTrue(assertFailsWith<PineException> { runPine(badShape, bars, symbol, Timeframe.M1) }.detail.contains("维度"))
    }

    @Test fun mintickAndSeededRandomRespectSymbolAndLiveUpdates() {
        val script = compile("""
            plot(math.round_to_mintick(1.125))
            plot(math.round_to_mintick(-1.125))
            plot(math.round_to_mintick(float(na)))
            plot(math.random(min=2, max=3, seed=7))
        """)
        val first = runPine(script, bars, symbol, Timeframe.M1)
        assertEquals(1.25, first.plots[0].values.last())
        assertEquals(-1.25, first.plots[1].values.last())
        assertTrue(first.plots[2].values.last().isNaN())
        val values = first.plots[3].values
        assertTrue(values.all { it > 2 && it < 3 } && values.toSet().size == values.size)
        assertContentEquals(values, runPine(script, bars, symbol, Timeframe.M1).plots[3].values)
        val session = PineRealtimeSession(script, symbol, Timeframe.M1, 0, 0, emptyMap())
        val initial = assertNotNull(session.update(bars, true, false))
        val revised = bars.dropLast(1) + bars.last().copy(close=1_120)
        val latest = assertNotNull(session.update(revised, true, false))
        assertContentEquals(values, initial.plots[3].values)
        assertContentEquals(values.dropLast(1), latest.plots[3].values.dropLast(1))
        assertEquals(2.1207360513905087, latest.plots[3].values.last(), 1e-15)
    }

    @Test fun longHistoryAndRepeatedLastBarLeaveSharedMatrixAndOlderResultsIntact() {
        val script = compile("""
            var matrix<float> seed = matrix.new<float>(100, 100, 3)
            var matrix<float> live = seed.copy()
            if barstate.islast
                live.set(0, 0, close)
            plot(live.row(0).get(0))
            plot(seed.get(0, 0))
            plot(array.sum(array.from(math.max(open, close), math.min(open, close))))
            plot(barstate.islast[1] ? 1 : 0)
        """)
        val longBars = List(60_000) { index ->
            Candle(index * 60_000L, 1_000, 1_250, 800, 1_025, 1)
        }
        val session = PineRealtimeSession(script, symbol, Timeframe.M1, 0, 0, emptyMap())
        val first = assertNotNull(session.update(longBars, true, false))
        val revised = longBars.dropLast(1) + longBars.last().copy(close=1_200)
        val second = assertNotNull(session.update(revised, true, true))
        assertEquals(60_000, second.plots.first().values.size)
        assertEquals(10.25, first.plots[0].values.last())
        assertEquals(12.0, second.plots[0].values.last())
        assertEquals(3.0, second.plots[1].values.last())
        assertEquals(20.25, second.plots[2].values[59_998])
        assertEquals(0.0, second.plots[3].values.last())
    }
}
