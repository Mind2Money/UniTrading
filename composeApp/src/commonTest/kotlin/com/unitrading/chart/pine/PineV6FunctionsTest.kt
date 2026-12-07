package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.exp
import kotlin.math.sqrt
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

    @Test fun ordinaryOverloadsUseTypedArgumentsAndSeparateCallSites() {
        val plots = run("""
            adjust(int value) => value + 100
            adjust(float value) => value * 2.0
            adjust(bool value) => not value
            adjust(float value, int units, float offset = 1.0) => value * units + offset
            through(value) => adjust(value)
            plot(through(bar_index))
            plot(through(close))
            plot(through(close > 11) ? 1 : 0)
            plot(adjust(units=3, value=close))
        """).plots
        assertContentEquals(doubleArrayOf(100.0, 101.0, 102.0, 103.0), plots[0].values)
        assertContentEquals(doubleArrayOf(20.0, 22.0, 26.0, 24.0), plots[1].values)
        assertContentEquals(doubleArrayOf(1.0, 1.0, 0.0, 0.0), plots[2].values)
        assertContentEquals(doubleArrayOf(31.0, 34.0, 40.0, 37.0), plots[3].values)
        assertFailsWith<PineException> { compile("f(float x) => x\nf(float x, int scale=2) => x*scale\nplot(f(close))") }
        assertFailsWith<PineException> { compile("f(int x) => x\nf(float x) => x\nplot(f(true))") }
    }

    @Test fun skippedLocalCallsReadTheLastCommittedValueAtEachOffset() {
        val plots = run("""
            previous(float x) =>
                float local = x
                local[1]
            priorEven = bar_index % 2 == 0 ? previous(close) : na
            priorOdd = bar_index % 2 != 0 ? previous(close * 10) : na
            plot(priorEven)
            plot(priorOdd)
        """).plots
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, 10.0, Double.NaN), plots[0].values)
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, 110.0), plots[1].values)
    }

    @Test fun wideScriptsKeepIndependentHistoriesForRepeatedFunctionCalls() {
        val calls = 72
        val steps = 24
        val script = compile(buildString {
            appendLine("accumulate(float price) =>")
            appendLine("    var float total = 0.0")
            appendLine("    total += price")
            appendLine("    float part0 = total")
            for (step in 1..steps) appendLine("    float part$step = part${step - 1} + 1")
            appendLine("    part$steps")
            appendLine("float sum = 0.0")
            repeat(calls) { appendLine("sum += accumulate(close + $it)") }
            appendLine("plot(sum)")
        })
        val expected = doubleArrayOf(10.0, 21.0, 34.0, 46.0).mapIndexed { index, total ->
            calls * (total + steps) + (index + 1) * (0 until calls).sum().toDouble()
        }.toDoubleArray()
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        assertNotNull(session.update(candles.dropLast(1), realtime = false, lastConfirmed = true))
        val result = assertNotNull(session.update(candles, realtime = true, lastConfirmed = false))
        assertContentEquals(expected, result.plots.single().values)
    }

    @Test fun booleanExpressionHistoryIsFalseBeforeItsFirstCommittedValue() {
        val plot = run("""
            flag() => bar_index % 2 == 0
            plot(flag()[1] ? 1 : 0)
        """).plots.single()
        assertContentEquals(doubleArrayOf(0.0, 1.0, 0.0, 1.0), plot.values)
    }

    @Test fun numericHistoriesAndPolymorphicFunctionCallsKeepTheirTypes() {
        val script = compile("""
            combine(a, b) => a + b
            price = close * 2 + bar_index
            var float total = 0.0
            total += close
            plot(combine(price[1], total))
            plot(combine("Pine", " Script") == "Pine Script" ? 1 : 0)
            plot(price[9] != close ? 1 : 0)
        """)
        assertTrue(script.numericVariables.getValue("root").containsAll(listOf("price", "total")))
        val plots = runPine(script, candles, instrument, Timeframe.M1).plots
        assertContentEquals(doubleArrayOf(Double.NaN, 41.0, 57.0, 74.0), plots[0].values)
        assertContentEquals(DoubleArray(candles.size) { 1.0 }, plots[1].values)
        assertContentEquals(DoubleArray(candles.size), plots[2].values)
    }

    @Test fun rollingOffsetsMatchAWindowScanAcrossTiesGapsAndChangingLengths() {
        val bars = List(2_200) { candles.first().copy(timeMs = it * 60_000L) }
        val script = compile("""
            x = bar_index % 9 == 0 ? na : bar_index * 17 % 23
            length = bar_index % 3 == 0 ? 999 : bar_index % 5 == 0 ? 1 : 11
            plot(ta.highestbars(x, length))
            plot(ta.lowestbars(x, length))
        """)
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots
        for (i in bars.indices) {
            val length = if (i % 3 == 0) 999 else if (i % 5 == 0) 1 else 11
            val recent = if (i + 1 < length) emptyList() else (i downTo 0).asSequence().filter { it % 9 != 0 }.take(length).toList()
            val high = recent.maxByOrNull { it * 17 % 23 }
            val low = recent.minByOrNull { it * 17 % 23 }
            assertEquals(high?.let { (it - i).toDouble() } ?: Double.NaN, plots[0].values[i], "highest at bar $i")
            assertEquals(low?.let { (it - i).toDouble() } ?: Double.NaN, plots[1].values[i], "lowest at bar $i")
        }
    }

    @Test fun almaAndRankStatisticsMatchIndependentValues() {
        val bars = listOf(1000L, 1200L, 1500L, 1200L).mapIndexed { i, price ->
            Candle(i * 60_000L, price, price, price, price, 10)
        }
        val script = compile("""
            gapped = bar_index == 1 ? na : close
            shifted = 1000000000000 + gapped
            plot(ta.alma(close, 3, 0.75, 6, floor=true))
            plot(ta.rci(close, 4))
            plot(ta.percentrank(close, 3))
            plot(ta.percentrank(gapped, 3))
            plot(ta.percentile_nearest_rank(gapped, 3, 50))
            plot(ta.correlation(shifted, -2 * shifted, 3))
            plot(ta.dev(close, 3))
            plot(ta.swma(close))
            plot(ta.tsi(bar_index + 1, 2, 3))
        """)
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots
        val offCenter = exp(-2.0)
        val expected = listOf(
            (24 * offCenter + 15) / (1 + 2 * offCenter), Double.NaN, 200.0 / 3.0,
            100.0 / 3.0, 15.0, -1.0, 4.0 / 3.0, 76.0 / 6.0, Double.NaN,
        )
        expected.zip(plots).forEachIndexed { index, (value, plot) ->
            if (value.isNaN()) assertTrue(plot.values.last().isNaN())
            else assertEquals(value, plot.values.last(), 1e-10, "plot $index")
        }
    }

    @Test fun localSplitArraysDoNotAccumulateAcrossHistoryAndRealtimeRollback() {
        val script = compile("""
            minutes(string source) =>
                parts = str.split(source, ":")
                str.tonumber(array.get(parts, 0)) * 60 + str.tonumber(array.get(parts, 1))
            plot(minutes(str.tostring(int(close)) + ":30") + minutes("12:00") + minutes("06:30"))
        """)
        assertEquals(1, script.temporaryArrayCalls.size)
        val bars = List(MAX_PINE_BARS) { index -> Candle(index * 60_000L, 1_000, 1_000, 1_000, 1_000, 1) }
        val worker = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val before = assertNotNull(worker.update(bars, true, false))
        assertContentEquals(DoubleArray(bars.size) { 1740.0 }, before.plots.single().values)
        val revised = bars.dropLast(1) + bars.last().copy(close = 1_100, high = 1_100)
        val after = assertNotNull(worker.update(revised, true, false))
        assertEquals(1800.0, after.plots.single().values.last())
        assertEquals(1740.0, before.plots.single().values.last())
    }

    @Test fun returnedAliasedAndHistoryReferencedSplitArraysAreRetained() {
        val script = compile("""
            returned(string source) =>
                parts = str.split(source, ":")
                n = array.size(parts)
                parts
            history(string source) =>
                parts = str.split(source, ":")
                bar_index > 0 ? str.tonumber(array.get(parts[1], 0)) : -1
            aliasValue(string source) =>
                parts = str.split(source, ":")
                alias = parts
                array.set(alias, 0, "7")
                str.tonumber(array.get(parts, 0))
            value = str.tostring(bar_index) + ":30"
            a = returned(value)
            plot(bar_index > 0 ? str.tonumber(array.get(a[1], 0)) : -1)
            plot(history(value))
            plot(aliasValue(value))
        """)
        assertTrue(script.temporaryArrayCalls.isEmpty())
        val result = runPine(script, candles, instrument, Timeframe.M1)
        assertContentEquals(doubleArrayOf(-1.0, 0.0, 1.0, 2.0), result.plots[0].values)
        assertContentEquals(result.plots[0].values, result.plots[1].values)
        assertContentEquals(DoubleArray(candles.size) { 7.0 }, result.plots[2].values)
    }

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

    @Test fun arraySizeLoopBoundsFollowResizedAndReplacedArrays() {
        val result = run("""
            grow = array.from(1, 2, 3)
            grown = 0
            for i = 0 to grow.size() - 1
                if i == 0
                    grow.push(4)
                grown += 1
            shrink = array.from(1, 2, 3, 4)
            shrunk = 0
            for i = 0 to array.size(shrink) - 1
                shrink.pop()
                shrunk += 1
            replace = array.from(1, 2)
            replaced = 0
            for i = 0 to replace.size() - 1
                if i == 0
                    replace := array.from(1, 2, 3)
                replaced += 1
            plot(grown)
            plot(shrunk)
            plot(replaced)
        """)
        assertContentEquals(DoubleArray(candles.size) { 4.0 }, result.plots[0].values)
        assertContentEquals(DoubleArray(candles.size) { 2.0 }, result.plots[1].values)
        assertContentEquals(DoubleArray(candles.size) { 3.0 }, result.plots[2].values)
    }

    @Test fun boundedWorkOnEachBarCanCompleteTheWholeHistory() {
        val code = compile("""
            count = 0
            for i = 1 to 2200
                count += 1
            plot(count)
        """)
        val hourly = List(MAX_PINE_BARS) { candles.first().copy(timeMs = Timeframe.H1.millis * it) }
        val result = runPine(code, hourly, instrument, Timeframe.H1)
        assertContentEquals(DoubleArray(hourly.size) { 2_200.0 }, result.plots.single().values)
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
