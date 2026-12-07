package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PineBuiltinCoverageTest {
    private val instrument = Instrument("ES", "E-mini", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 12_500_000)
    private fun bars(count: Int) = List(count) { i -> Candle(i * 60_000L, 100, 105, 95, 100L + i, 1) }
    private fun compile(body: String, declaration: String = "") =
        compilePine("//@version=6\nindicator(\"Built-in coverage\"$declaration)\n" + body.trimIndent())

    private fun run(body: String, count: Int = 1) = runPine(compile(body), bars(count), instrument, Timeframe.M1)
    private fun values(body: String): List<Double> = run(body).plots.map { it.values.single() }

    @Test fun referenceNamesAreRegistered() {
        val expected = assertNotNull(javaClass.getResourceAsStream("/pine-v6/builtin-api-v6.txt")).use { file ->
            file.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }.toSet()
        }
        assertEquals(mapOf("ta" to 67, "math" to 28, "array" to 55, "matrix" to 49, "table" to 23, "chart" to 17, "session" to 9),
            expected.groupingBy { it.substringBefore('.') }.eachCount())
        val registered = pineFunctionSignatures.keys + pineArraySignatures.keys + pineCollectionSignatures.keys +
            pineTableSignatures.keys + pineChartPointSignatures.keys + pineDrawingEnumerations + pineMarketNames + pineConstants.keys
        val aliases = expected.filter { it.startsWith("array.new_") }
        assertEquals(emptySet(), expected - registered - aliases.toSet() - setOf("array.new<type>", "matrix.new<type>", "chart.point"))
        for (name in aliases) compile("var a = $name()\nplot(a.size())")
        compile("chart.point a = chart.point.now(close)\nplot(a.price)\n" +
            "var a2 = array.new<float>()\nvar m = matrix.new<float>()\nplot(a2.size() + m.rows())")
    }

    @Test fun arrayStatisticsMatchTradingViewProbes() {
        val actual = values("""
            a = array.from(6.0, float(na), 1.0, -2.0, 1.0)
            ai = array.from(-2, 1, 1, 6)
            zi = ai.standardize()
            empty = array.new_float()
            bools = array.from(false, true, true)
            one = array.from(5.0)
            plot(array.abs(ai).first())
            plot(ai.first())
            plot(ai.avg())
            plot(ai.max(nth=2))
            plot(ai.min(1))
            plot(array.from(3.0, 7.0, 4.0).mode())
            plot(a.percentrank(0))
            plot(a.percentrank(2))
            plot(a.percentrank(3))
            plot(a.percentrank(1))
            plot(a.percentile_nearest_rank(25))
            plot(a.percentile_linear_interpolation(25))
            plot(a.percentile_linear_interpolation(50))
            plot(array.from(-2.0,1.0,1.0,6.0).percentile_linear_interpolation(20))
            plot(array.covariance(id1=array.from(1, 2, 3), id2=array.from(0.5, 1.5, 4.0)))
            plot(array.covariance(array.from(1, 2, 3), array.from(1, 2, 3), false))
            plot(zi.get(0))
            plot(a.standardize().get(1))
            plot(one.standardize().first())
            plot(one.percentrank(0))
            plot(array.new_bool().every() ? 1 : 0)
            plot(bools.every() ? 1 : 0)
            plot(bools.some() ? 1 : 0)
            plot(array.new_bool().some() ? 1 : 0)
            plot(empty.standardize().size())
            plot(array.from(1, 2).median())
            plot(array.from(1, 2).stdev())
        """)
        compare(listOf(2.0, -2.0, 1.5, 1.0, 1.0, 3.0, 75.0, 50.0, 0.0, Double.NaN,
            1.0, Double.NaN, 1.0, -1.1, 7.0 / 6, 1.0, -1.2185435917, Double.NaN, 1.0, Double.NaN,
            0.0, 0.0, 1.0, 0.0, 0.0, 1.5, .5), actual)
        assertFailsWith<PineException> { run("plot(array.from(1, 2, 3).max(5))") }
        assertFailsWith<PineException> { compile("plot(array.from(1.0).every() ? 1 : 0)") }
    }

    @Test fun arraySearchAndRecordSortUsePineBounds() {
        val actual = values("""
            type Item
                string name
                int score
            data = array.from(Item.new("C", 6), Item.new("B", 2), Item.new("A", 2))
            orderByName = data.sort_indices(sort_field="name")
            data.sort(sort_field=1)
            sorted = array.from(2, 2, 6)
            empty = array.new_int()
            plot(orderByName.get(0))
            plot(data.first().score)
            plot(data.binary_search(2, "score"))
            plot(data.binary_search_leftmost(2, sort_field="score"))
            plot(data.binary_search_rightmost(2, sort_field=1))
            plot(sorted.binary_search(4))
            plot(sorted.binary_search_leftmost(1))
            plot(sorted.binary_search_leftmost(4))
            plot(sorted.binary_search_rightmost(4))
            plot(sorted.binary_search_rightmost(8))
            plot(empty.binary_search(2))
            plot(empty.binary_search_leftmost(2))
            plot(empty.binary_search_rightmost(2))
        """)
        assertEquals(listOf(2.0, 2.0, 1.0, 0.0, 1.0, -1.0, 0.0, 1.0, 2.0, 3.0, -1.0, 0.0, 0.0), actual)
        val sequence = (1..512).joinToString(",")
        assertEquals(listOf(512.0), values("plot(array.from($sequence).size())"))
    }

    @Test fun matrixReorderingAndStatisticsPreserveObjectAndCopySemantics() {
        val actual = values("""
            m = matrix.new<int>()
            m.add_row(0, array.from(3, 4))
            m.add_row(1, array.from(1, 2))
            c = m.copy()
            m.sort()
            plot(m.get(0,0))
            m.swap_rows(row1=0, row2=1)
            m.swap_columns(column1=0, column2=1)
            plot(m.get(0,0))
            m.reverse()
            plot(m.get(0,0))
            sub = m.submatrix(from_row=0, to_row=2, from_column=1, to_column=2)
            plot(sub.get(1,0))
            z = matrix.concat(id1=m, id2=c)
            plot(m.rows())
            plot(z.rows())
            plot(c.get(0,0))
            plot(z.min())
            plot(z.max())
            plot(z.avg())
            plot(z.median())
            plot(z.mode())
            k = matrix.kron(id1=sub, id2=matrix.new<int>(1, 2, 3))
            plot(k.get(1,1))
            plot(z.is_square() ? 1 : 0)
        """)
        assertEquals(listOf(1.0, 4.0, 1.0, 4.0, 4.0, 4.0, 3.0, 1.0, 4.0, 2.5, 2.5, 1.0, 12.0, 0.0), actual)
    }

    @Test fun matrixFactorizationsMatchTradingViewAndLinearAlgebraInvariants() {
        val actual = values("""
            m = matrix.new<float>()
            m.add_row(0, array.from(2.0, 4.0))
            m.add_row(1, array.from(6.0, 8.0))
            p = m.pow(2)
            e = m.eigenvalues()
            v = m.eigenvectors()
            rotation = matrix.new<float>(2,2,0.0)
            rotation.set(0,1,-1.0)
            rotation.set(1,0,1.0)
            ce = rotation.eigenvalues()
            cv = rotation.eigenvectors()
            r = matrix.new<float>()
            r.add_row(0, array.from(1.0,2.0,3.0))
            r.add_row(1, array.from(2.0,4.0,6.0))
            inv = m.inv()
            pinv = r.pinv()
            rebuilt = r.mult(pinv).mult(r)
            ve = m.mult(v)
            plot(m.det())
            plot(inv.get(1,0))
            plot(p.get(0,1))
            plot(m.pow(0).get(0,0))
            plot(e.get(0))
            plot(e.get(1))
            plot(ve.get(0,0) - e.get(0)*v.get(0,0))
            plot(ve.get(1,1) - e.get(1)*v.get(1,1))
            plot(ce.get(0))
            plot(ce.get(1))
            plot(cv.get(0,0) * cv.get(1,1) - cv.get(1,0)*cv.get(0,1))
            plot(r.rank())
            plot(r.transpose().rank())
            plot(pinv.get(2,1))
            plot(rebuilt.get(1,2))
        """)
        compare(listOf(-8.0, .75, 40.0, 1.0, -.7445626465, 10.7445626465,
            0.0, 0.0, 0.0, 0.0, -1.0, 1.0, 1.0, 6.0 / 70, 6.0), actual)
        assertFailsWith<PineException> { run("plot(matrix.new<float>(2,2,1.0).inv().get(0,0))") }
        assertFailsWith<PineException> { run("plot(matrix.new<float>(2,3,1.0).det())") }
    }

    @Test fun matrixPredicatesHandleRectangularShapesAndMissingValues() {
        val actual = values("""
            zero = matrix.new<int>(2,2,0)
            diag = zero.copy()
            diag.set(0,0,1)
            diag.set(1,1,1)
            anti = zero.copy()
            anti.set(0,1,-1)
            anti.set(1,0,1)
            plot(diag.is_square() ? 1 : 0)
            plot(zero.is_zero() ? 1 : 0)
            plot(diag.is_binary() ? 1 : 0)
            plot(diag.is_identity() ? 1 : 0)
            plot(diag.is_diagonal() ? 1 : 0)
            plot(anti.is_antidiagonal() ? 1 : 0)
            plot(anti.is_triangular() ? 1 : 0)
            plot(diag.is_triangular() ? 1 : 0)
            plot(diag.is_symmetric() ? 1 : 0)
            plot(anti.is_antisymmetric() ? 1 : 0)
            plot(matrix.new<float>(1,2,0.5).is_stochastic() ? 1 : 0)
            plot(matrix.new<float>(1,2,float(na)).is_stochastic() ? 1 : 0)
        """)
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.0, 1.0, 1.0, 1.0, 1.0, 0.0), actual)
    }

    @Test fun tableSettersUpdateOnlyTheirPropertiesAndTableAllUsesCreationOrder() {
        val result = run("""
            first = table.new(position.top_left, 1, 1)
            other = table.new(position.bottom_right, 1, 1)
            table.cell(first, 0, 0, str.tostring(matrix.new<int>(1,2,1)), tooltip="hint")
            table.cell(other, 0, 0, "delete")
            t = table.all.first()
            t.set_bgcolor(#010203)
            t.set_frame_color(#111213)
            t.set_frame_width(3)
            t.set_border_color(#212223)
            t.set_border_width(2)
            t.cell_set_text_color(0,0,#414243)
            t.cell_set_width(0,0,12.5)
            t.cell_set_height(0,0,25.5)
            t.cell_set_text_size(0,0,size.huge)
            t.cell_set_text_halign(0,0,text.align_right)
            t.cell_set_text_valign(0,0,text.align_bottom)
            table.all.last().delete()
            plot(table.all.size())
        """)
        assertEquals(1.0, result.plots.single().values.single())
        val table = result.paneTables.single()
        assertEquals(0xFF010203.toInt(), table.background)
        assertEquals(0xFF111213.toInt(), table.frameColor)
        assertEquals(3, table.frameWidth)
        assertEquals(0xFF212223.toInt(), table.borderColor)
        assertEquals(2, table.borderWidth)
        val cell = table.cells.getValue(0)
        assertEquals("[1, 1]", cell.text)
        assertEquals("hint", cell.tooltip)
        assertEquals(0xFF414243.toInt(), cell.color)
        assertEquals(12.5f, cell.width)
        assertEquals(25.5f, cell.height)
        assertEquals(36, cell.size)
        assertEquals(PineTextAlign.RIGHT, cell.horizontal)
        assertEquals(PineTextVertical.BOTTOM, cell.vertical)
        assertFailsWith<PineException> { run("t = table.new(position.top_left,1,1)\narray.push(table.all,t)") }
    }

    @Test fun chartViewportUpdatesAllBarsAndIndependentScriptsReuseResults() {
        val script = compile("""
            inside = time >= chart.left_visible_bar_time and time <= chart.right_visible_bar_time
            plot(inside ? close : na)
            plot(chart.is_heikinashi ? 1 : 0)
            plot(chart.is_standard or chart.is_renko or chart.is_range or chart.is_linebreak or chart.is_kagi or chart.is_pnf ? 1 : 0)
        """)
        val samples = bars(5)
        val first = PineChartContext(PineChartType.STANDARD, 60_000, 180_000)
        val next = PineChartContext(PineChartType.HEIKIN_ASHI, 120_000, 240_000)
        val runner = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val before = assertNotNull(runner.update(samples, false, true, chart = first))
        val after = assertNotNull(runner.update(samples, false, true, chart = next))
        assertTrue(before.plots[0].values[3].isFinite())
        assertTrue(before.plots[0].values[4].isNaN())
        assertTrue(after.plots[0].values[1].isNaN())
        assertTrue(after.plots[0].values[4].isFinite())
        assertContentEquals(DoubleArray(5) { 1.0 }, after.plots[1].values)
        assertContentEquals(DoubleArray(5), after.plots[2].values)
        val plain = compile("plot(close)")
        assertFalse(plain.usesChartViewport)
        val unaffected = PineRealtimeSession(plain, instrument, Timeframe.M1, 0, 0, emptyMap())
        assertSame(unaffected.update(samples, false, true, chart = first), unaffected.update(samples, false, true, chart = next))
    }

    @Test fun taMedianAllowsTheIntegerOverload() {
        val values = run("int result = ta.median(bar_index, 2)\nplot(result)", count = 3).plots.single().values
        assertTrue(values[0].isNaN())
        assertEquals(.5, values[1])
        assertEquals(1.5, values[2])
    }

    private fun compare(expected: List<Double>, actual: List<Double>) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            val value = expected[i]
            val result = actual[i]
            assertTrue(if (value.isNaN()) result.isNaN() else abs(value - result) < 1e-9,
                "Output $i expected $value, was $result")
        }
    }
}
