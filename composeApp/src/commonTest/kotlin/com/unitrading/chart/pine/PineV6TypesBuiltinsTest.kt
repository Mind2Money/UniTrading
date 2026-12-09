package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineV6TypesBuiltinsTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val candles = listOf(10.0, 11.0, 13.0, 12.0, 15.0).mapIndexed { index, close ->
        val value = (close * 100).toLong()
        Candle(index * 60_000L, value, value + 100, value - 100, value, (index + 1).toLong())
    }
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Test\", overlay=true)\n${body.trimIndent()}")
    private fun run(body: String) = runPine(compile(body), candles, instrument, Timeframe.M1)

    @Test fun anExplicitEmptyTimeframeChangeUsesTheCurrentTimeframe() {
        val result = run("""
            plot(timeframe.change(timeframe="") ? 1 : 0)
            plot(timeframe.change(timeframe.period) ? 1 : 0)
            plot(timeframe.change("3") ? 1 : 0)
        """)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 1.0, 1.0, 1.0), result.plots[0].values)
        assertContentEquals(result.plots[0].values, result.plots[1].values)
        assertContentEquals(doubleArrayOf(0.0, 0.0, 0.0, 1.0, 0.0), result.plots[2].values)
        assertFailsWith<PineException> { run("plot(timeframe.change(\"1H\") ? 1 : 0)") }
    }

    @Test fun arrayAggregatesSkipMissingValuesInsideSlices() {
        val plots = run("""
            var array<float> values = array.from(100.0, na, -2.0, 5.0, 200.0)
            slice = values.slice(1, 4)
            plot(slice.sum())
            plot(slice.avg())
            plot(slice.min())
            plot(slice.max())
            plot(values.slice(1, 2).sum())
        """).plots
        assertEquals(listOf(3.0, 1.5, -2.0, 5.0), plots.take(4).map { it.values.last() })
        assertTrue(plots.last().values.last().isNaN())
    }

    @Test fun tripleQuotedTextAndWrappedLinesPreserveTheirContentsAndLineNumbers() {
        val source = listOf(
            "//@version=6", "indicator(\"Test\")", "text = \"\"\"first",
            "   second // is text", "third\"\"\"", "number = 1 + // comment",
            " // still a comment", "  2 +", "     3", "plot(number)",
        ).joinToString("\r\n")
        val statements = parsePine(source).statements
        val text = assertIs<PineStmt.Declare>(statements[1]).initializer as PineExpr.Literal
        assertEquals("first\n   second // is text\nthird", text.value)
        assertEquals(3, text.line)
        val result = runPine(compilePine(source), candles, instrument, Timeframe.M1)
        assertContentEquals(DoubleArray(candles.size) { 6.0 }, result.plots.single().values)
        val apostrophes = "s = " + "'''" + "a\nb" + "'''"
        assertEquals("a\nb", (assertIs<PineStmt.Declare>(parsePine(apostrophes).statements.single()).initializer as PineExpr.Literal).value)
    }

    @Test fun blockCommentsRemainUnsupportedAndAreNotConfusedWithStrings() {
        val error = assertFailsWith<PineException> { parsePine("x = 1 /* no */") }
        assertTrue(error.message.orEmpty().contains("//"))
        assertEquals("/* text */", (assertIs<PineStmt.Declare>(parsePine("s = \"/* text */\"").statements.single()).initializer as PineExpr.Literal).value)
    }

    @Test fun checksTypesAndQualifiersWhileAcceptingIntegerToFloat() {
        val valid = """
            //@version=6
            const int PERIOD = 3
            const string TITLE = "Typed"
            indicator(TITLE)
            simple int n = PERIOD
            float integerWidened = 1
            float value = ta.ema(close, n)
            plot(value + integerWidened)
        """.trimIndent()
        assertEquals("Typed", runPine(compilePine(valid), candles, instrument, Timeframe.M1).title)
        val invalid = listOf(
            "int x = 1.0\nplot(x)",
            "bool flag = na\nplot(1)",
            "if 1\n    x = 1\nplot(close)",
            "x = true + 2\nplot(x)",
            "const float x = close\nplot(x)",
            "series int n = 3\nplot(ta.ema(close, n))",
            "f(const int n) => n\nplot(f(input.int(3)))",
            "bool x = true\nplot(na(x) ? 1 : 0)",
            "bool x = true\nplot(nz(x) ? 1 : 0)",
            "plot(5[1])",
            "plot(\"a\" < \"b\" ? 1 : 0)",
            "int n = math.round(1.5)\nplot(close, offset=bar_index)",
        )
        invalid.forEach { source -> assertFailsWith<PineException>(source) { compile(source) } }
    }

    @Test fun inferredQualifierIncludesLaterReassignmentAndConditionalFlow() {
        assertFailsWith<PineException> { compile("""
            int n = 2
            plot(ta.ema(close, n))
            n := bar_index
        """) }
        assertFailsWith<PineException> { compile("""
            int n = 2
            if close > open
                n := 3
            plot(ta.ema(close, n))
        """) }
        assertFailsWith<PineException> { compile("""
            const int n = 2
            n := 3
            plot(n)
        """) }
        assertFailsWith<PineException> { compile("""
            var int n = 2
            n += 1
            plot(ta.ema(close, n))
        """) }
        assertEquals(2.0, run("int n = math.round(1.5)\nplot(n)").plots.single().values.last())
        assertEquals(99.0, run("plot(-1 % 100)").plots.single().values.last())
    }

    @Test fun arrayFromInfersElementTypePerUserFunctionCallAndSupportsMethods() {
        val result = run("""
            build(x) => array.from(x, x)
            int[] ints = build(3)
            array<float> decimals = build(1.5)
            decimals.push(2.5)
            decimals.push(0.5)
            decimals.sort(order.descending)
            copy = decimals.copy()
            copy.fill(1.0, 1, 3)
            parts = str.split("a,b,c", ",")
            plot(ints.sum())
            plot(decimals.first())
            plot(decimals.median())
            plot(copy.variance())
            plot(parts.size())
        """)
        assertContentEquals(DoubleArray(5) { 6.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(5) { 2.5 }, result.plots[1].values)
        assertContentEquals(DoubleArray(5) { 1.5 }, result.plots[2].values)
        assertEquals(0.5625, result.plots[3].values.last(), 1e-10)
        assertContentEquals(DoubleArray(5) { 3.0 }, result.plots[4].values)
    }

    @Test fun boolArraysDefaultToFalseInV6() {
        val result = run("""
            array<bool> flags = array.new<bool>(2)
            plot(flags.first() ? 1 : 0)
        """)
        assertContentEquals(DoubleArray(5) { 0.0 }, result.plots.single().values)
    }

    @Test fun enumValuesAreTypedAndCanBeChangedThroughIndicatorSettings() {
        val script = compile("""
            enum Direction
                Up = "上涨"
                Down = "下跌"
            Direction selected = input.enum(Direction.Up, "方向", options=[Direction.Up, Direction.Down])
            var array<Direction> values = array.new<Direction>()
            if barstate.isfirst
                values.push(selected)
            plot(selected == Direction.Up ? 1 : -1)
            plot(str.tostring(values.first()) == "上涨" ? 1 : -1)
        """)
        val spec = script.inputs.single()
        assertEquals(PineInputKind.ENUM, spec.kind)
        assertEquals(listOf("上涨", "下跌"), spec.enumOptions.map { it.title })
        val initial = runPine(script, candles, instrument, Timeframe.M1)
        assertContentEquals(DoubleArray(5) { 1.0 }, initial.plots[0].values)
        val changed = runPine(script, candles, instrument, Timeframe.M1, inputOverrides = mapOf(spec.key to "Direction.Down"))
        assertContentEquals(DoubleArray(5) { -1.0 }, changed.plots[0].values)
        assertContentEquals(DoubleArray(5) { -1.0 }, changed.plots[1].values)
    }

    @Test fun userDefinedObjectsPreserveReferenceIdentityAndCopyFields() {
        val result = run("""
            type Point
                int index = bar_index
                float price = close
                bool active = true
            var Point point = Point.new()
            point.price := close
            Point other = point.copy()
            other.price += 1
            var array<Point> stored = array.new<Point>()
            if barstate.isfirst
                stored.push(point)
            Point first = stored.first()
            flag = if bar_index > 0
                first.active
            plot(point.index)
            plot(first.price)
            plot(other.price)
            plot(flag ? 1 : 0)
        """)
        assertContentEquals(DoubleArray(5) { 0.0 }, result.plots[0].values)
        assertContentEquals(doubleArrayOf(10.0, 11.0, 13.0, 12.0, 15.0), result.plots[1].values)
        assertContentEquals(doubleArrayOf(11.0, 12.0, 14.0, 13.0, 16.0), result.plots[2].values)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 1.0, 1.0, 1.0), result.plots[3].values)
        val intrabar = run("type P\n    int x = 0\nvarip P p = P.new()\nplot(p.x)")
        assertContentEquals(DoubleArray(5) { 0.0 }, intrabar.plots.single().values)
        assertFailsWith<PineException> { compile("varip box unsupported = na\nplot(0)") }
        assertFailsWith<PineException> { compile("type P\n    int x = 0\np = P.new()\np.x := close\nplot(p.x)") }
    }

    @Test fun objectsRollbackFieldChangesOnRealtimeUpdates() {
        val script = compile("""
            type Counter
                int count = 0
            var Counter c = Counter.new()
            c.count += 1
            plot(c.count)
        """)
        val state = PineRealtimeSession(script, instrument, Timeframe.M1, 0xFF363A45.toInt(), 0xFFFFFFFF.toInt(), emptyMap())
        val initial = candles.take(3)
        assertEquals(3.0, assertNotNull(state.update(initial, true, false)).plots.single().values.last())
        val revised = initial.dropLast(1) + initial.last().copy(close = 1350, high = 1450)
        assertEquals(3.0, assertNotNull(state.update(revised, true, false)).plots.single().values.last())
        assertEquals(3.0, assertNotNull(state.update(revised, true, true)).plots.single().values.last())
        assertEquals(4.0, assertNotNull(state.update(revised + candles[3], true, false)).plots.single().values.last())
    }

    @Test fun mapAndMatrixSupportTypedMethodsAndCopies() {
        val result = run("""
            var map<string, float> prices = map.new<string, float>()
            prices.put("close", close)
            array<string> keys = prices.keys()
            array<float> values = prices.values()
            map<string, float> duplicate = prices.copy()
            var matrix<int> grid = matrix.new<int>(2, 2, 0)
            grid.set(row=0, column=1, value=bar_index)
            matrix<int> another = grid.copy()
            plot(prices.get("close"))
            plot(keys.size())
            plot(values.first())
            plot(duplicate.contains("close") ? 1 : 0)
            plot(another.get(row=0, column=1))
            plot(grid.rows() + grid.columns())
        """)
        assertContentEquals(doubleArrayOf(10.0, 11.0, 13.0, 12.0, 15.0), result.plots[0].values)
        assertContentEquals(DoubleArray(5) { 1.0 }, result.plots[1].values)
        assertContentEquals(result.plots[0].values, result.plots[2].values)
        assertContentEquals(DoubleArray(5) { 1.0 }, result.plots[3].values)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 2.0, 3.0, 4.0), result.plots[4].values)
        assertContentEquals(DoubleArray(5) { 4.0 }, result.plots[5].values)
        assertFailsWith<PineException> { compile("m = map.new<string, int>()\nm.put(1, 2)\nplot(1)") }
        assertFailsWith<PineException> { compile("m = matrix.new<int>(2, 2, 0)\nplot(m.get(0))") }
        assertFailsWith<PineException> { compile("m = map.new<line, int>()\nplot(1)") }
    }

    @Test fun mapsAndMatricesRollbackOnRealtimeUpdates() {
        val script = compile("""
            var map<string, int> counts = map.new<string, int>()
            var matrix<int> grid = matrix.new<int>(1, 1, 0)
            counts.put("count", nz(counts.get("count"), 0) + 1)
            grid.set(0, 0, grid.get(0, 0) + 1)
            plot(counts.get("count"))
            plot(grid.get(0, 0))
        """)
        val state = PineRealtimeSession(script, instrument, Timeframe.M1, 0xFF363A45.toInt(), 0xFFFFFFFF.toInt(), emptyMap())
        val initial = candles.take(3)
        val revised = initial.dropLast(1) + initial.last().copy(close = 1350, high = 1450)
        for (value in listOf(state.update(initial, true, false), state.update(revised, true, false), state.update(revised, true, true)))
            assertTrue(assertNotNull(value).plots.all { it.values.last() == 3.0 })
        assertTrue(assertNotNull(state.update(revised + candles[3], true, false)).plots.all { it.values.last() == 4.0 })
    }

    @Test fun genericFunctionReturnsBooleanOrNaPerCallSite() {
        val result = run("""
            optional(x) =>
                if close > open
                    x
            bool value = optional(true)
            float other = optional(1.5)
            plot(value ? 1 : 0)
            plot(na(other) ? 1 : 0)
        """)
        assertContentEquals(DoubleArray(5) { 0.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(5) { 1.0 }, result.plots[1].values)
    }

    @Test fun bollingerAndMacdMatchEquivalentPrimitiveFunctions() {
        val result = run("""
            [basis, upper, lower] = ta.bb(close, 2, 2)
            [macd, signal, hist] = ta.macd(close, 2, 3, 2)
            fast = ta.ema(close, 2)
            slow = ta.ema(close, 3)
            ref = fast - slow
            refSignal = ta.ema(ref, 2)
            plot(basis - ta.sma(close, 2))
            plot(upper - (basis + 2 * ta.stdev(close, 2)))
            plot(lower - (basis - 2 * ta.stdev(close, 2)))
            plot(macd - ref)
            plot(signal - refSignal)
            plot(hist - (ref - refSignal))
        """)
        for (plot in result.plots) assertTrue(plot.values.filter(Double::isFinite).all { kotlin.math.abs(it) < 1e-10 })
        assertTrue(result.plots.all { it.values.any(Double::isFinite) })
    }

    @Test fun vwmaAndSupertrendUseVolumesAndWilderAtr() {
        val result = run("""
            [line, direction] = ta.supertrend(1, 2)
            plot(ta.vwma(close, 2))
            plot(line)
            plot(direction)
        """)
        assertTrue(result.plots[0].values[0].isNaN())
        assertEquals((10.0 + 2 * 11.0) / 3, result.plots[0].values[1], 1e-10)
        assertEquals(0.0, result.plots[1].values[0])
        assertEquals(13.0, result.plots[1].values[1], 1e-10)
        assertEquals(1.0, result.plots[2].values[1])
        assertEquals(-1.0, result.plots[2].values.last())
    }

    @Test fun pivotsAndValueWhenAreConfirmedWithoutLookingAhead() {
        val result = run("""
            highPivot = ta.pivothigh(close, 1, 1)
            lowPivot = ta.pivotlow(close, 1, 1)
            previous = ta.valuewhen(close > close[1], close, 1)
            plot(highPivot)
            plot(lowPivot)
            plot(previous)
        """)
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, 13.0, Double.NaN), result.plots[0].values)
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 12.0), result.plots[1].values)
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, 11.0, 11.0, 13.0), result.plots[2].values)
        val defaultHigh = run("plot(ta.pivothigh(1, 1))")
        assertEquals(14.0, defaultHigh.plots.single().values[3], 1e-10)
    }

    @Test fun compositeIndicatorsRollbackAndRecomputeOnRealtimeTicks() {
        val script = compile("""
            [basis, upper, lower] = ta.bb(close, 2, 2)
            [macd, signal, hist] = ta.macd(close, 2, 3, 2)
            [trend, direction] = ta.supertrend(1, 2)
            plot(upper)
            plot(hist)
            plot(trend)
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0xFF363A45.toInt(), 0xFFFFFFFF.toInt(), emptyMap())
        val initial = candles.take(3)
        assertNotNull(session.update(initial, true, false))
        val revised = initial.dropLast(1) + initial.last().copy(close = 1350, high = 1450)
        val update = assertNotNull(session.update(revised, true, false))
        val full = runPine(script, revised, instrument, Timeframe.M1, lastBarConfirmed = false)
        update.plots.zip(full.plots).forEach { (a, b) -> assertEquals(b.values.last(), a.values.last(), 1e-9) }
    }
}
