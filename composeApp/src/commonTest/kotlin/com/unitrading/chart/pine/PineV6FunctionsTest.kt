package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineV6FunctionsTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val candles = listOf(10.0, 11.0, 13.0, 12.0).mapIndexed { i, price ->
        val scaled = (price * 100).toLong()
        Candle(i * 60_000L, scaled, scaled, scaled, scaled, 1L)
    }
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Test\", overlay=true)\n${body.trimIndent()}")
    private fun run(body: String) = runPine(compile(body), candles, instrument, Timeframe.M1)

    @Test fun functionArgumentsLocalsDefaultsAndInlineStatements() {
        val result = run("""
            scale(float x, float multiplier = 1 + 1) => base = x * multiplier, base + 1
            nullable(float x = na) => na(x) ? 7 : x
            plot(scale(close))
            plot(scale(multiplier = 3, x = close))
            plot(nullable())
        """)
        assertContentEquals(doubleArrayOf(21.0, 23.0, 27.0, 25.0), result.plots[0].values)
        assertContentEquals(doubleArrayOf(31.0, 34.0, 40.0, 37.0), result.plots[1].values)
        assertContentEquals(DoubleArray(4) { 7.0 }, result.plots[2].values)
        assertFailsWith<PineException> { compile("f(x) => x + 1\nplot(x)") }
    }

    @Test fun tuplesCanComeFromAFunctionConditionalAndSwitch() {
        val result = run("""
            bands(float x, float width = 2) =>
                [x + width, x, x - width]
            [top, _, bottom] = bands(close)
            [a, b] = if close > 11
                [top, bottom]
            else
                [0, 0]
            [c, d] = switch bar_index
                0 => [1, 2]
                => [3, 4]
            plot(a + b)
            plot(c * 10 + d)
        """)
        assertContentEquals(doubleArrayOf(0.0, 0.0, 26.0, 24.0), result.plots[0].values)
        assertContentEquals(doubleArrayOf(12.0, 34.0, 34.0, 34.0), result.plots[1].values)
        assertFailsWith<PineException> { run("f() => [1, 2]\n[a, b, c] = f()\nplot(a)") }
    }

    @Test fun separateFunctionCallsHaveIndependentVarAndHistory() {
        val result = run("""
            cumulative(float x) =>
                var float total = 0
                total += x
                total
            prior(float x) => x[1]
            plot(cumulative(close))
            plot(cumulative(close * 2))
            plot(prior(close))
            plot(prior(close * 2))
        """)
        assertContentEquals(doubleArrayOf(10.0, 21.0, 34.0, 46.0), result.plots[0].values)
        assertContentEquals(doubleArrayOf(20.0, 42.0, 68.0, 92.0), result.plots[1].values)
        assertContentEquals(doubleArrayOf(Double.NaN, 10.0, 11.0, 13.0), result.plots[2].values)
        assertContentEquals(doubleArrayOf(Double.NaN, 20.0, 22.0, 26.0), result.plots[3].values)
    }

    @Test fun nestedCallsDoNotShareTechnicalIndicatorState() {
        val result = run("""
            smooth(float x) => ta.ema(x, 2)
            wrapper(float x) => smooth(x)
            plot(wrapper(close))
            plot(wrapper(close * 2))
        """)
        for (i in candles.indices) assertEquals(result.plots[0].values[i] * 2, result.plots[1].values[i], 1e-10)
    }

    @Test fun functionBooleanDefaultsAndGlobalArrayMutationFollowV6() {
        val result = run("""
            var values = array.new_float(0)
            add(float x) => values.push(x)
            condition(bool x) =>
                if x
                    true
            add(close)
            plot(values.size())
            plot(condition(false) == false ? 1 : 0)
        """)
        assertContentEquals(doubleArrayOf(1.0, 2.0, 3.0, 4.0), result.plots[0].values)
        assertContentEquals(DoubleArray(4) { 1.0 }, result.plots[1].values)
    }

    @Test fun realtimeFunctionVaripIsIndependentPerCallSite() {
        val state = PineRealtimeSession(compile("""
            updates(float step) =>
                varip float count = 0
                count += step
                count
            plot(updates(1))
            plot(updates(10))
        """), instrument, Timeframe.M1, 0xFF363A45.toInt(), 0xFFFFFFFF.toInt(), emptyMap())
        val initial = candles.take(2)
        val a = assertNotNull(state.update(initial, true, false))
        assertEquals(2.0, a.plots[0].values.last()); assertEquals(20.0, a.plots[1].values.last())
        val b = assertNotNull(state.update(initial.dropLast(1) + initial.last().copy(close = 1200), true, false))
        assertEquals(3.0, b.plots[0].values.last()); assertEquals(30.0, b.plots[1].values.last())
        assertEquals(2.0, a.plots[0].values.last())
    }

    @Test fun loopsSupportDynamicBoundsBreakContinueAndReturns() {
        val result = run("""
            limit = 4
            sum = 0
            for i = 0 to limit
                if i == 1
                    continue
                if i == 2
                    limit := 2
                sum += i
            j = 0
            while j < 10
                j += 1
                if j == 3
                    break
            last = for n = 1 to 3
                n * 2
            var first = for n = 1 to 3
                n * 2
            plot(sum)
            plot(j)
            plot(last)
            plot(first)
        """)
        assertContentEquals(DoubleArray(4) { 2.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(4) { 3.0 }, result.plots[1].values)
        assertContentEquals(DoubleArray(4) { 6.0 }, result.plots[2].values)
        assertContentEquals(DoubleArray(4) { 2.0 }, result.plots[3].values)
    }

    @Test fun arraysSupportMethodFormsIndexesCopiesAndStatistics() {
        val result = run("""
            var vals = array.new_float(0)
            if barstate.isfirst
                vals.push(2)
                vals.unshift(1)
                vals.insert(2, 3)
            clone = vals.copy()
            clone.reverse()
            total = 0.0
            for [i, value] in clone
                total += i * value
            plot(vals.avg())
            plot(total)
            plot(clone.first() * 10 + clone.last())
            plot(vals.includes(2) ? vals.lastindexof(2) : -1)
            plot(vals.get(-1))
        """)
        assertContentEquals(DoubleArray(4) { 2.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(4) { 4.0 }, result.plots[1].values)
        assertContentEquals(DoubleArray(4) { 31.0 }, result.plots[2].values)
        assertContentEquals(DoubleArray(4) { 1.0 }, result.plots[3].values)
        assertContentEquals(DoubleArray(4) { 3.0 }, result.plots[4].values)
    }

    @Test fun stringsHandleOccurrencesBoundariesAndMissingSearch() {
        val result = run("""
            s = str.upper(str.replace("a-b-b", "b", "x", 1))
            ok = str.contains(s, "B-X") and str.startswith(s, "A-") and str.endswith(s, "-X")
            plot(ok ? 1 : 0)
            plot(str.pos(s, "B"))
            plot(na(str.pos(s, "z")) ? 1 : 0)
            plot(str.substring(s, 2, 3) == "B" ? 1 : 0)
            plot(str.lower(str.replace_all(s, "-", "")) == "abx" ? 1 : 0)
        """)
        assertContentEquals(DoubleArray(4) { 1.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(4) { 2.0 }, result.plots[1].values)
        for (index in 2..4) assertContentEquals(DoubleArray(4) { 1.0 }, result.plots[index].values)
    }

    @Test fun compilerRejectsRecursionMutatingParametersAndGlobalsAndSeriesForSimple() {
        assertFailsWith<PineException> { compile("f(x) => f(x)\nplot(f(1))") }
        assertFailsWith<PineException> { compile("f(x) =>\n    x := 1\n    x\nplot(f(1))") }
        assertFailsWith<PineException> { compile("v = 0\nf() =>\n    v := 1\n    v\nplot(f())") }
        assertFailsWith<PineException> { compile("f(simple float x) => x\nplot(f(close))") }
        assertEquals(4.0, run("f(simple float x) => x\nplot(f(input.float(4)))").plots.single().values.last())
        assertFailsWith<PineException> { compile("break\nplot(close)") }
    }

    @Test fun unboundedLoopsRemainInterruptibleAndBounded() {
        val error = assertFailsWith<PineException> { run("while true\n    x = 1\nplot(close)") }
        assertTrue(error.message.orEmpty().contains("计算量"))
    }
}
