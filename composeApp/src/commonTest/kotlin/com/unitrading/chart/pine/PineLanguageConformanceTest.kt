package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineLanguageConformanceTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val bars = List(8) { i ->
        val price = 10000L + i * 100
        Candle(i * 60_000L, price, price, price, price, 1)
    }

    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Language conformance\")\n${body.trimIndent()}")
    private fun run(body: String) = runPine(compile(body), bars, instrument, Timeframe.M1)

    @Test fun callerShadowingCannotChangeAFunctionParameterDefault() {
        val snippet = """
            const int fallback = 3
            pick(int length = fallback) => length
            call(int fallback) => pick()
            plot(call(bar_index))
            plot(pick(length=5))
        """.trimIndent()
        val plots = run(snippet).plots
        assertContentEquals(DoubleArray(bars.size) { 3.0 }, plots[0].values)
        assertContentEquals(DoubleArray(bars.size) { 5.0 }, plots[1].values)
        val error = assertFailsWith<PineException> { compile(snippet.replace("length=5", "missing=5")) }
        assertEquals(7, error.line)
        assertTrue(error.detail.contains("missing") || error.detail.contains("参数签名"))
    }

    @Test fun skippedBooleanOperandsDoNotAdvanceTheirTaInstances() {
        val plots = run("""
            active = bar_index % 2 == 0
            withAnd = active and ta.cum(1) >= 2
            withOr = not active or ta.cum(1) >= 3
            plot(withAnd ? 1 : 0)
            plot(withOr ? 1 : 0)
            plot(ta.cum(1))
        """).plots
        assertContentEquals(doubleArrayOf(0.0, 0.0, 1.0, 0.0, 1.0, 0.0, 1.0, 0.0), plots[0].values)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0), plots[1].values)
        assertContentEquals(DoubleArray(bars.size) { (it + 1).toDouble() }, plots[2].values)
    }

    @Test fun localParameterHistoryReadsTheLastCommittedValueAtTheRequestedBar() {
        val plots = run("""
            sample(float x, int offset) => x[offset]
            plot(bar_index % 3 == 0 ? sample(close, 2) : na)
            plot(bar_index % 3 == 0 ? sample(close, 4) : na)
            plot(sample(close, 2))
        """).plots
        assertTrue(plots[0].values.first().isNaN())
        assertEquals(100.0, plots[0].values[3])
        assertEquals(103.0, plots[0].values[6])
        assertEquals(100.0, plots[1].values[6])
        assertEquals(104.0, plots[2].values[6])
    }

    @Test fun onceIsConditionalHasAnIndependentCallScopeAndReturnsNoValue() {
        val source = """
            fire(int from, int value) =>
                var int counter = 0
                once bar_index >= from
                    counter += value
                counter
            var int first = 0
            once
                first += 7
            plot(first)
            plot(fire(2, 3))
            plot(fire(3, 5))
        """.trimIndent()
        val plots = run(source).plots
        assertContentEquals(DoubleArray(bars.size) { 7.0 }, plots[0].values)
        assertContentEquals(DoubleArray(bars.size) { if (it >= 2) 3.0 else 0.0 }, plots[1].values)
        assertContentEquals(DoubleArray(bars.size) { if (it >= 3) 5.0 else 0.0 }, plots[2].values)

        val numeric = assertFailsWith<PineException> { compile(source.replace("once bar_index >= from", "once bar_index")) }
        assertEquals(5, numeric.line)
        assertTrue(numeric.detail.contains("once 条件") && numeric.detail.contains("bool"))
        val returned = assertFailsWith<PineException> { compile("""
            f() =>
                once
                    log.info("first")
            x = f()
        """) }
        assertEquals(6, returned.line)
        assertTrue(returned.detail.contains("无返回值"))
    }

    @Test fun numericConversionsDynamicLoopsAndBoolHistoryUseV6Rules() {
        val plots = run("""
            int limit = 8
            int total = 0
            for i = 0 to limit
                limit := 2
                if i == 1
                    continue
                total += i
            flag = close > 0
            plot(total)
            plot(5 / 2)
            plot(int(5 / 2))
            plot(flag[1] != flag ? 1 : 0)
        """).plots
        assertEquals(listOf(2.0, 2.5, 2.0, 1.0), plots.map { it.values.first() })
        assertEquals(0.0, plots[3].values.last())
        val error = assertFailsWith<PineException> { compile("bool flag = 1\nplot(flag ? 1 : 0)") }
        assertEquals(3, error.line)
        assertTrue(error.detail.contains("需要 bool 类型"))
    }
}
