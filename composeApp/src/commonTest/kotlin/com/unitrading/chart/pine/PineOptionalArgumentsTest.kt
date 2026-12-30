package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Local defaults for the optional slots in the v6 registry. Platform output
 * comparisons are separate from the binding and behavior checks here. */
class PineOptionalArgumentsTest {
    private val instrument = Instrument("MESZ6", "Micro E-mini S&P 500", "Futures", 2, 25, 1)
    private val bars = List(4) { Candle(it * 60_000L, 100, 200, 100, 150) }
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Defaults\")\n" + body.trimIndent())
    private fun run(body: String) = runPine(compile(body), bars, instrument, Timeframe.M1)

    @Test fun sliceOmissionsKeepTheOriginalBackingAndExclusiveEnd() {
        val inputs = mapOf(
            "array.slice(a)" to listOf(3, 99, 2, 3),
            "a.slice()" to listOf(3, 99, 2, 3),
            "array.slice(id=a, index_from=1)" to listOf(2, 1, 99, 3),
            "a.slice(1)" to listOf(2, 1, 99, 3),
            "array.slice(index_to=2, id=a)" to listOf(2, 99, 2, 3),
            "a.slice(index_to=1)" to listOf(1, 99, 2, 3),
        )
        for ((invocation, expected) in inputs) {
            val result = run("""
                a = array.from(1, 2, 3)
                view = $invocation
                view.set(0, 99)
                plot(view.size())
                plot(a.get(0))
                plot(a.get(1))
                plot(a.get(2))
            """)
            assertEquals(expected.map(Int::toDouble), result.plots.map { it.values.last() }, invocation)
        }
        for (invocation in listOf("a.slice(3)", "array.slice(a, index_to=0)", "a.slice(index_to=4)", "a.slice(1, 1)")) {
            assertFailsWith<PineException>(invocation) { run("a = array.from(1, 2, 3)\nplot($invocation.size())") }
        }
    }

    @Test fun insertAcceptsAnOmittedIndexOnlyWhenTheValueIsNamed() {
        for (invocation in listOf("array.insert(id=a, value=7)", "array.insert(a, value=7)", "a.insert(value=7)")) {
            val result = run("""
                a = array.from(1, 2, 3)
                $invocation
                a.insert(1, 8)
                array.insert(a, a.size(), 9)
                plot(a.size())
                plot(a.get(0))
                plot(a.get(1))
                plot(a.get(2))
                plot(a.last())
            """)
            assertEquals(listOf(6.0, 7.0, 8.0, 1.0, 9.0), result.plots.map { it.values.last() }, invocation)
        }
        val invalid = listOf("array.insert(a, 2.0)", "a.insert(2.0)", "array.insert(a, 2)", "a.insert(2)",
            "a.insert(index=0)", "array.insert(value=2.0)", "a.insert(value=true)", "a.insert(value=1, value=2)",
            "a.insert(index=1.5, value=2)", "a.slice(index_to=true)", "array.slice()")
        for (invocation in invalid) {
            assertFailsWith<PineException>(invocation) { compile("a = array.from(1.0, 2.0)\n$invocation\nplot(0)") }
        }
    }

    @Test fun tableOmissionsResetOnlyTheTargetFieldForBothCallForms() {
        val setup = """
            var t = table.new(position.top_right, 2, 1)
            table.cell(t, 0, 0, "old", width=20, height=30, text_halign=text.align_left, text_valign=text.align_top,
                    text_color=color.red, text_size=22, bgcolor=color.blue, tooltip="tip", text_formatting=text.format_bold)
            table.cell(t, 1, 0, "control")
        """.trimIndent()
        val before = run(setup).paneTables.single().cells.getValue(0)
        val control = run(setup).paneTables.single().cells.getValue(1)
        val cases = mapOf(
            "text" to before.copy(text = ""),
            "tooltip" to before.copy(tooltip = ""),
            "text_color" to before.copy(color = control.color),
            "bgcolor" to before.copy(background = null),
            "width" to before.copy(width = 0f),
            "height" to before.copy(height = 0f),
            "text_halign" to before.copy(horizontal = PineTextAlign.CENTER),
            "text_valign" to before.copy(vertical = PineTextVertical.CENTER),
        )
        for ((field, expected) in cases) {
            val name = "cell_set_$field"
            for (call in listOf("table.$name(t, 0, 0)", "table.$name(table_id=t, row=0, column=0)",
                "t.$name(0, 0)", "t.$name(row=0, column=0)")) {
                val table = run("$setup\n$call").paneTables.single()
                assertEquals(expected, table.cells[0], call)
                assertEquals(control, table.cells[1], call)
            }
            assertFailsWith<PineException>(field) { compile("$setup\nt.$name(0)") }
        }
        assertNull(run("$setup\nt.cell_set_text_color(0, 0, na)").paneTables.single().cells.getValue(0).color)
        assertFailsWith<PineException> { compile("$setup\nt.cell_set_width(0, 0, color.red)") }
        assertFailsWith<PineException> { compile("$setup\nt.cell_set_text(0, 0, 9)") }
        assertFailsWith<PineException> { run("$setup\nt.cell_set_text(2, 0)") }
    }

    @Test fun fillUsesOrdinaryReferencePairsUnlessGradientSlotsArePresent() {
        val setup = "p = plot(close)\nq = plot(open)\nh = hline(2)\nk = hline(1)\n"
        val result = run(setup + """
            fill(p, q)
            fill(plot1=p, plot2=q, title="No ink", show_last=1, fillgaps=true)
            fill(h, k)
            fill(hline1=h, hline2=k, title="Levels")
            fill(p, q, top_color=#123456, bottom_color=#ABCDEF, bottom_value=1)
            fill(p, q, top_value=2, top_color=#123456, bottom_color=#ABCDEF)
            fill(p, q, top_value=2, bottom_value=1, bottom_color=#ABCDEF)
            fill(p, q, top_value=2, bottom_value=1, top_color=#123456)
            fill(p, q, 2, 1, #123456, #ABCDEF)
        """.trimIndent())
        assertEquals(9, result.fills.size)
        for (fill in result.fills.take(4)) assertNull(fill.gradient)
        assertTrue(result.fills[1].fillGaps)
        for (fill in result.fills.take(8)) assertTrue(fill.colors.all { it == null })
        for (i in 4..8) {
            val gradient = assertNotNull(result.fills[i].gradient)
            assertEquals(if (i == 4) Double.NaN else 2.0, gradient.top.last())
            assertEquals(if (i == 5) Double.NaN else 1.0, gradient.bottom.last())
            assertEquals(if (i == 6) null else 0xff123456.toInt(), gradient.topColors.last())
            assertEquals(if (i == 7) null else 0xffabcdef.toInt(), gradient.bottomColors.last())
        }
        assertTrue(result.fills.last().colors.all { it == 0xff123456.toInt() })
        for (call in listOf("fill(p, h)", "fill(p)", "fill(p, q, color=1)", "fill(h, k, top_value=2)",
            "fill(p, q, color=color.blue, top_color=color.red)", "fill(p, q, top_value=true)")) {
            assertFailsWith<PineException>(call) { compile(setup + call) }
        }
    }

    @Test fun noArgumentChangeUsesTheExecutingPeriodWithTheSameFirstBarRule() {
        val plots = run("""
            plot(timeframe.change() ? 1 : 0)
            plot(timeframe.change("") ? 1 : 0)
            plot(timeframe.change(timeframe.period) ? 1 : 0)
            plot(timeframe.change("2") ? 1 : 0)
        """).plots
        for (plot in plots.take(3)) assertContentEquals(doubleArrayOf(0.0, 1.0, 1.0, 1.0), plot.values)
        assertContentEquals(doubleArrayOf(0.0, 0.0, 1.0, 0.0), plots.last().values)
        assertFailsWith<PineException> { compile("plot(timeframe.change(2) ? 1 : 0)") }
        assertFailsWith<PineException> { run("plot(timeframe.change(\"1H\") ? 1 : 0)") }
    }
}
