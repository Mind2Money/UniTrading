package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineQualifierConformanceTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val bars = List(6) { i ->
        val price = 10000L + i * 100
        Candle(i * 60_000L, price, price, price, price, 1)
    }

    private fun compile(text: String, observe: ((PineCallType) -> Unit)? = null) =
        compilePine("//@version=6\nindicator(\"Qualifier conformance\")\n${text.trimIndent()}", emptyMap(), observe)

    @Test fun declaredParametersPromoteButUntypedParametersInheritTheirArgument() {
        val calls = mutableListOf<PineCallType>()
        val script = compile("""
            typed(int period) => period
            generic(period) => period
            size = input.int(3)
            plot(ta.ema(close, generic(size)))
            plot(typed(3))
            plot(generic(3))
        """, calls::add)
        assertEquals("series int", calls.single { it.name == "typed" }.resultType)
        assertEquals(listOf("input int", "const int"), calls.filter { it.name == "generic" }.map { it.resultType })
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots
        assertContentEquals(DoubleArray(bars.size) { 3.0 }, plots[1].values)
        assertContentEquals(plots[1].values, plots[2].values)

        val error = assertFailsWith<PineException> { compile("""
            typed(int period) => period
            plot(ta.ema(close, typed(3)))
        """) }
        assertEquals(4, error.line)
        assertTrue(error.detail.contains("ta.ema 的 length") && error.detail.contains("simple") && error.detail.contains("series"))
    }

    @Test fun intrinsicSimpleRequirementPropagatesThroughExpressionsAndNestedCalls() {
        val calls = mutableListOf<PineCallType>()
        val snippet = """
            average(int period) =>
                n = math.abs(period - 1) + 1
                ta.ema(close, n)
            outer(int period) => average(period)
            period = input.int(3)
            plot(outer(period))
            plot(ta.ema(close, period))
        """.trimIndent()
        val script = compile(snippet, calls::add)
        assertEquals(listOf("series float", "simple int"), calls.first { it.name == "ta.ema" }.argumentTypes)
        val plots = runPine(script, bars, instrument, Timeframe.M1).plots
        assertContentEquals(plots[1].values, plots[0].values)

        val error = assertFailsWith<PineException> { compile(snippet.replace("outer(period))", "outer(bar_index))")) }
        assertEquals(8, error.line)
        assertTrue(error.detail.contains("period") && error.detail.contains("simple") && error.detail.contains("series"))
    }

    @Test fun referenceConstProtectsTheIdAndLeavesTheObjectSeriesAndMutable() {
        val calls = mutableListOf<PineCallType>()
        val source = """
            const chart.point anchor = chart.point.from_index(0, 100)
            anchor.price := 102
            plot(anchor.price)
        """.trimIndent()
        val result = runPine(compile(source, calls::add), bars, instrument, Timeframe.M1)
        assertContentEquals(DoubleArray(bars.size) { 102.0 }, result.plots.single().values)
        assertEquals(listOf("series float"), calls.single { it.name == "plot" }.argumentTypes)
        val assign = assertFailsWith<PineException> { compile(source.replace("anchor.price := 102", "anchor := chart.point.from_index(0, 102)")) }
        assertEquals(4, assign.line)
        assertTrue(assign.detail.contains("重新赋值"))
        val weak = assertFailsWith<PineException> { compile(source.replace("const chart.point", "simple chart.point")) }
        assertEquals(3, weak.line)
        assertTrue(weak.detail.contains("simple") && weak.detail.contains("series"))
    }

    @Test fun strongestQualifierAppliesToEveryTupleItemAndConditionalResult() {
        val source = """
            pair(source, period) => [source, period]
            [price, size] = pair(close, 3)
            mixed = if bar_index == 0
                2
            else
                3
            plot(ta.ema(price, SIZE))
        """.trimIndent()
        compile(source.replace("SIZE", "3"))
        for (variable in listOf("size", "mixed")) {
            val error = assertFailsWith<PineException> { compile(source.replace("SIZE", variable)) }
            assertEquals(9, error.line, variable)
            assertTrue(error.detail.contains("ta.ema 的 length") && error.detail.contains("series"), variable)
        }
    }

    @Test fun mathRandomAcceptsSeriesIntegerSeedWithTheSameDeterministicBounds() {
        val source = "plot(math.random(min=1, max=2, seed=bar_index + 11))"
        val calls = mutableListOf<PineCallType>()
        val script = compile(source, calls::add)
        val first = runPine(script, bars, instrument, Timeframe.M1).plots.single().values
        val repeat = runPine(script, bars, instrument, Timeframe.M1).plots.single().values
        assertEquals("series int", calls.single { it.name == "math.random" }.argumentTypes.last())
        assertContentEquals(first, repeat)
        assertTrue(first.all { it in 1.0..<2.0 } && first.distinct().size == bars.size)

        val invalid = assertFailsWith<PineException> { compile(source.replace("bar_index + 11", "close")) }
        assertEquals(3, invalid.line)
        assertTrue(invalid.detail.contains("math.random 的 seed") && invalid.detail.contains("int"))
    }
}
