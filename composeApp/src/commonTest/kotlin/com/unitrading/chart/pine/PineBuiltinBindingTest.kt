package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class PineBuiltinBindingTest {
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Binding\")\n" + body.trimIndent())

    private fun rejects(valid: String, invalid: String, diagnostic: String) {
        compile(valid)
        val error = assertFailsWith<PineException> { compile(invalid) }
        assertTrue(error.detail.contains(diagnostic), "Expected $diagnostic, received ${error.detail}")
        assertEquals(invalid.trimIndent().lines().size + 2, error.line)
    }

    @Test fun collectionFunctionsValidateTheSameReceiverAndElementsAsMethods() {
        val matrix = "m = matrix.new<float>(1, 1, 1.0)\n"
        rejects(matrix + "matrix.set(m, 0, 0, 2)", matrix + "matrix.set(true, 0, 0, 2)", "matrix<> 类型")
        rejects(matrix + "m.add_row(1, array.from(2.0))", matrix + "m.add_row(1, array.from(true))", "array<float> 类型")
        rejects(matrix + "m.avg()", matrix + "matrix.avg(array.from(1.0))", "matrix<> 类型")
        val map = "m = map.new<string, float>()\n"
        rejects(map + "map.get(m, \"price\")", map + "map.get(true, \"price\")", "map<> 类型")
        rejects(map + "map.put(m, \"price\", 3)", map + "m.put(\"price\", true)", "float 类型")
    }

    @Test fun drawingOverloadsRejectWrongCoordinatesAndReferenceKinds() {
        val drawings = "l = line.new(0, 1, 1, 2)\nb = box.new(0, 2, 1, 1)\n"
        rejects(drawings + "line.get_x1(l)", drawings + "line.get_x1(b)", "line 类型")
        rejects(drawings + "box.get_bottom(b)", drawings + "box.get_bottom(l)", "box 类型")
        rejects(drawings + "line.new(x1=1, y1=1, x2=2, y2=2)",
            drawings + "line.new(x1=true, y1=1, x2=2, y2=2)", "x1 需要 int 类型")
        rejects(drawings + "label.new(chart.point.now(close), text=\"Price\")",
            drawings + "label.new(chart.point.now(close), text=true)", "text 需要 string 类型")
        compile("line l = line(na)\nbox b = box(na)\nlabel tag = label(na)\nplot(1)")
    }

    @Test fun visualsAndDataRequestsCheckTypesAndInputQualifier() {
        rejects("barcolor(color.red)", "barcolor(true)", "color 类型")
        rejects("bgcolor(color.blue)", "bgcolor(5)", "color 类型")
        rejects("hline(input.float(10))", "hline(close)", "input 或更弱限定符")
        rejects("plot(str.length(str.tostring(close, format.mintick)))",
            "plot(str.length(str.tostring(close, true)))", "format 需要 string")
        rejects("plot(request.splits(syminfo.tickerid, splits.numerator))",
            "plot(request.splits(true, splits.numerator))", "ticker 需要 string 类型")
    }

    @Test fun timestampBindsOnlyOneCompleteOverload() {
        val source = compile("""
            plot(timestamp("2026-12-01T15:00:00Z"))
            plot(timestamp("America/New_York", 2026, 12, 1, 10))
            plot(timestamp(timezone="UTC", day=1, year=2026, month=12, hour=15))
            plot(timestamp(2026, 12, 1))
            plot(timestamp(year=2026, month=12, day=1))
        """)
        val instrument = Instrument("MESZ6", "CME", "Futures", 2, 25, 1)
        val result = runPine(source, listOf(Candle(0L, 100L, 100L, 100L, 100L, 1L)), instrument, Timeframe.M5)
            .plots.map { it.values.single() }
        val expected = Instant.parse("2026-12-01T15:00:00Z").toEpochMilliseconds().toDouble()
        assertEquals(listOf(expected, expected, expected), result.take(3))
        assertEquals(result[3], result[4])
        rejects("plot(timestamp(2026, 12, 1))", "plot(timestamp())", "缺少参数")
        rejects("plot(timestamp(2026, 12, 1))", "plot(timestamp(year=2026, month=12))", "缺少参数")
        rejects("plot(timestamp(2026, 12, 1))", "plot(timestamp(2026, 12, 1.5))", "day 需要 int 类型")
        rejects("plot(timestamp(2026, 12, 1))", "plot(timestamp(year=2026, year=2026, month=12, day=1))", "重复")
    }
}
