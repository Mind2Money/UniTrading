package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal const val pineMathGoldenResource = "/pine-v6/math-tradingview-v6.txt"
internal val pineMathGoldenExpressions = listOf(
    "math.abs(number=x)", "math.acos(angle=x)", "math.asin(angle=x)", "math.atan(angle=x)",
    "math.avg(x,-2,3)", "math.ceil(number=x)", "math.cos(angle=x)", "math.exp(number=x)",
    "math.floor(number=x)", "math.log(number=x)", "math.log10(number=x)", "math.max(x,-2,3)",
    "math.min(x,-2,3)", "math.pow(base=x,exponent=2)", "math.round(number=x)",
    "math.round(number=x/7,precision=3)", "math.round_to_mintick(number=x*syminfo.mintick)",
    "math.sign(number=x)", "math.sin(angle=x)", "math.sqrt(number=x)", "math.sum(source=s,length=length)",
    "math.tan(angle=x)", "math.todegrees(radians=x)", "math.toradians(degrees=x)",
    "math.pi", "math.e", "math.phi", "math.rphi", "math.round(1.234567890123456,100)",
    "math.round(1.005,2)", "math.round(1.234567890123456,16)", "math.round(1.234567890123456,17)",
    "math.random(min=2,max=3,seed=7)", "math.random(min=2,max=3,seed=7)",
)

class PineMathConformanceTest {
    private val instrument = Instrument("MATH", "Math", "Fixture", 5, tickSize = 1, tickValueMicrosPerLot = 1)
    private fun bars(count: Int) = List(count) { i -> Candle(i * 60_000L, 100, 100, 100, 100, 1) }
    private fun source(body: String, history: String = "") =
        "//@version=6\nindicator(\"Math conformance\"$history)\n" + body.trimIndent()
    private fun run(body: String, count: Int = 1, symbol: Instrument = instrument) =
        runPine(compilePine(source(body)), bars(count), symbol, Timeframe.M1)

    @Test fun allMathBuiltinsMatchTradingViewPineLogs() {
        val expressions = pineMathGoldenExpressions
        val supported = (pineFunctionSignatures.keys + pineConstants.keys).filter { it.startsWith("math.") }.toSet()
        assertEquals(28, supported.size)
        assertEquals(supported, expressions.map { it.substringBefore('(') }.toSet())
        val rows = assertNotNull(javaClass.getResourceAsStream(pineMathGoldenResource)).use { input ->
            input.bufferedReader().readLines().filter { it.startsWith("UNIMATH1|") }.map { it.split('|') }
        }
        assertEquals(12, rows.size)
        for (column in expressions.indices)
            assertTrue(rows.any { it.getOrNull(column + 3)?.toDoubleOrNull()?.isFinite() == true },
                "Missing finite TradingView sample for ${expressions[column]}")
        val setup = """
            n = bar_index
            x = switch n % 12
                0 => float(na)
                1 => -2.5
                2 => -1.0
                3 => -0.5
                4 => -0.25
                5 => 0.0
                6 => 0.25
                7 => 0.5
                8 => 1.0
                9 => 2.5
                10 => 10.0
                => 0.125
            s = n % 4 == 2 ? float(na) : float(n + 1)
            length = n % 2 == 0 ? 3 : 2
        """.trimIndent()
        val script = compilePine(source(setup + "\n" + expressions.joinToString("\n") { "plot($it)" }))
        val candles = bars(rows.size)
        val runtime = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        // The last log row is a confirmed realtime bar. The fixed-seed stream identifies its 40th evaluation.
        val result = finishRealtimeBar(runtime, candles, evaluations = 40)
        for ((index, row) in rows.withIndex()) {
            assertEquals(expressions.size + 3, row.size, "column count on bar $index")
            assertEquals(index, row[1].toInt())
            assertEquals(0.00001, row[2].toDouble())
            for ((column, expr) in expressions.withIndex()) {
                val target = row[column + 3].toDouble()
                compare(target, result.plots[column].values[index], "$expr on bar $index")
            }
        }
    }

    @Test fun mathSignAndNamedInverseTrigArgumentsUseV6Types() {
        val values = run("""
            const float negative = math.sign(number=-5)
            int positiveAbs = math.abs(number=-5)
            plot(negative)
            plot(positiveAbs)
            plot(math.acos(angle=0.0) + math.asin(angle=1.0) + math.atan(angle=1.0))
        """).plots.map { it.values.single() }
        assertEquals(listOf(-1.0, 5.0), values.take(2))
        compare(3.9269908169872414, values[2], "sum of inverse trig values")
        assertFailsWith<PineException> { compilePine(source("int bad = math.sign(5)\nplot(bad)")) }
        for (fn in listOf("acos", "asin", "atan"))
            assertFailsWith<PineException> { compilePine(source("plot(math.$fn(number=0.5))")) }
    }

    @Test fun variadicAggregatesSupportTheObservedAritiesAndRejectKeywordArguments() {
        val numbers = (1..4_096).joinToString(",")
        val result = run("""
            int smallest = math.min($numbers)
            int largest = math.max($numbers)
            float average = math.avg($numbers)
            plot(smallest)
            plot(largest)
            plot(average)
        """)
        assertEquals(listOf(1.0, 4096.0, 2048.5), result.plots.map { it.values.single() })
        for (name in listOf("min", "max", "avg")) {
            assertFailsWith<PineException> { compilePine(source("plot(math.$name(1))")) }
            assertFailsWith<PineException> { compilePine(source("plot(math.$name(number0=1,number1=2))")) }
        }
        assertTrue(run("plot(math.max(float(na),1))").plots.single().values.single().isNaN())
    }

    @Test fun roundRespectsObservedPrecisionAndTickBoundaries() {
        val rounded = run("""
            plot(math.round(-2.5))
            plot(math.round(2.4999999999999996))
            plot(math.round(-2.4999999999999996))
            plot(math.round(0.0449,1))
            plot(math.round(0.045,1))
            plot(math.round(0.0451,1))
            plot(math.round(0.00494,2))
            plot(math.round(0.00495,2))
            plot(math.round(0.0004994,3))
            plot(math.round(0.0004995,3))
            plot(math.round(-0.0004995,3))
            plot(math.round(1234.00495,2))
            plot(math.round(-1.005,2))
            plot(math.round(1234.5,0))
        """).plots.map { it.values.single() }
        assertEquals(listOf(-3.0, 3.0, -3.0, 0.0, 0.0, 0.1, 0.0, 0.01, 0.0, 0.001, -0.001, 1234.0, -1.01, 1235.0), rounded)
        for (precision in listOf("-1", "101", "1.5")) {
            val failure = assertFailsWith<PineException> { compilePine(source("plot(math.round(2.5,$precision))")) }
            assertTrue(failure.detail.contains("precision"))
            assertEquals(3, failure.line)
        }

        val dynamic = run("plot(math.round(1234.5,bar_index%2))", count = 4)
        assertContentEquals(doubleArrayOf(1235.0, 1234.5, 1235.0, 1234.5), dynamic.plots.single().values)
        val five = instrument.copy(priceDecimals = 2, tickSize = 5)
        val ticks = run("""
            plot(math.round_to_mintick(0.725))
            plot(math.round_to_mintick(-0.725))
            plot(math.round_to_mintick(0.7249))
            plot(math.round_to_mintick(float(na)))
        """, symbol = five).plots.map { it.values.single() }
        assertEquals(listOf(0.75, -0.75, 0.7), ticks.take(3))
        assertTrue(ticks.last().isNaN())
    }

    @Test fun seededRandomMatchesTradingViewAcrossMissingBoundsAndRealtimeTicks() {
        val script = compilePine(source("""
            plot(math.random(0,1,42))
            plot(math.random(0,1,-42))
            plot(math.random(bar_index == 0 ? float(na) : 0,1,42))
            plot(math.random(0,bar_index == 0 ? 0 : 1,42))
            plot(math.random(3,1,7))
            plot(math.random())
        """))
        val candles = bars(4)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        val expected = listOf(
            listOf(0.7275636800328681, 0.6832234717598454, 0.3087194553326598),
            listOf(0.2726154686397476, 0.0609497383707286, 0.2798902062508173),
        )
        for (column in expected.indices) for (i in expected[column].indices)
            compare(expected[column][i], result.plots[column].values[i], "seeded stream $column on bar $i")
        assertTrue(result.plots[2].values.first().isNaN())
        assertEquals(0.0, result.plots[3].values.first())
        for (column in 2..3) assertContentEquals(result.plots[0].values.drop(1), result.plots[column].values.drop(1))
        compare(1.5386019158799158, result.plots[4].values.first(), "reversed interval")
        assertTrue(result.plots.last().values.all { it >= 0 && it < 1 })
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val confirmed = finishRealtimeBar(session, candles, evaluations = 7)
        compare(0.7829017787900358, confirmed.plots[0].values.last(), "seed 42 after the seventh live evaluation")
        compare(0.7301518317460209, confirmed.plots[1].values.last(), "seed -42 after the seventh live evaluation")
        for (column in 2..3) compare(confirmed.plots[0].values.last(), confirmed.plots[column].values.last(), "advanced stream")
    }

    @Test fun randomSitesStayIndependentWhenRealtimeBranchesChange() {
        val script = compilePine(source("""
            float r = na
            if barstate.isrealtime
                if close > open
                    r := math.random(seed=7)
                else
                    r := math.random(seed=7)
            plot(r)
        """))
        val candles = bars(2)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val up = candles.dropLast(1) + candles.last().copy(close = 101)
        val down = candles.dropLast(1) + candles.last().copy(close = 99)
        fun evaluate(sample: List<Candle>): Double =
            assertNotNull(session.update(sample, realtime = true, lastConfirmed = false)).plots.single().values.last()
        compare(0.7306990420600421, evaluate(up), "first draw in the up branch")
        compare(0.7306990420600421, evaluate(down), "first draw in the down branch")
        compare(0.7491696031336331, evaluate(up), "second draw in the up branch")
    }

    @Test fun aDynamicSeedInitializesEachCallSiteOnlyAtItsFirstExecution() {
        val script = compilePine(source("""
            int seed = bar_index % 2 == 0 ? 7 : 1234
            plot(math.random(0, 1, seed))
            plot(math.random(0, 1, seed))
            float late = na
            if bar_index % 3 == 1
                late := math.random(0, 1, seed)
            plot(late)
        """))
        val result = runPine(script, bars(60), instrument, Timeframe.M1)
        val first = java.util.Random(7)
        val late = java.util.Random(1234)
        for (index in 0 until 60) {
            val expected = first.nextDouble()
            compare(expected, result.plots[0].values[index], "dynamic seed at $index")
            compare(expected, result.plots[1].values[index], "independent dynamic seed at $index")
            val value = result.plots[2].values[index]
            if (index % 3 == 1) compare(late.nextDouble(), value, "late call at $index") else assertTrue(value.isNaN())
        }
    }

    @Test fun longFixedAndVariableSumsMatchAnIndependentWindowAndRealtimeUpdates() {
        val count = 13_000
        val script = compilePine(source("""
            n = bar_index
            length = n % 3 == 0 ? 5000 : n % 3 == 1 ? 4999 : 4097
            sample = n % 11 == 3 ? float(na) : (close - open) * 100000
            plot(math.sum(source=sample,length=length))
            plot(math.sum(sample,5000))
        """, ", calc_bars_count=$count"))
        val wholePrices = LongArray(count) { 100L + (17 * it % 41) - 20 }
        val history = bars(count).mapIndexed { i, bar -> bar.copy(close = wholePrices[i]) }
        val result = runPine(script, history, instrument, Timeframe.M1)
        val prefix = LongArray(count + 1)
        var valid = 0
        for (i in history.indices) {
            if (i % 11 != 3) {
                prefix[valid + 1] = prefix[valid] + wholePrices[i] - 100
                valid++
            }
            val length = when (i % 3) { 0 -> 5_000; 1 -> 4_999; else -> 4_097 }
            for ((column, window) in listOf(length, 5_000).withIndex()) {
                val expected = if (valid < window) Double.NaN else (prefix[valid] - prefix[valid - window]).toDouble()
                compare(expected, result.plots[column].values[i], "length $window on bar $i", tolerance = 1e-8)
            }
        }
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        assertNotNull(session.update(history, true, false))
        val final = history.dropLast(1) + history.last().copy(close = 140)
        val live = assertNotNull(session.update(final, true, false))
        val rebuilt = runPine(script, final, instrument, Timeframe.M1, lastBarConfirmed = false)
        for (column in 0..1) compare(rebuilt.plots[column].values.last(), live.plots[column].values.last(), "live sum $column")
        val tooLong = assertFailsWith<PineException> { run("plot(math.sum(close,5001))") }
        assertTrue(tooLong.detail.contains("5000"))
    }

    @Test fun libraryConstantsAndNestedMathExpressionsAreAvailableToInputs() {
        val libs = mapOf(
            "Local/Angles/1" to """
                //@version=6
                library("Angles")
                export const float halfTurn = math.toradians(degrees=180)
                export const bool selected = math.sign(-7) == -1.0 and halfTurn > 3.0
            """.trimIndent(),
            "Local/Formula/1" to """
                //@version=6
                library("Formula")
                import Local/Angles/1 as a
                const float scale = a.selected ? math.avg(1, 1.01) : a.halfTurn
                export const float defaultValue = math.round(scale,2)
                export const float remainder = float(-5 % 3)
            """.trimIndent(),
        )
        val script = compilePine(source("""
            import Local/Formula/1 as f
            value = input.float(f.defaultValue,options=[f.defaultValue,2.0])
            plot(value + f.remainder)
        """), libs)
        assertEquals("1.01", script.inputs.single().defaultValue)
        assertEquals(2.01, runPine(script, bars(1), instrument, Timeframe.M1).plots.single().values.single())
    }

    private fun finishRealtimeBar(session: PineRealtimeSession, candles: List<Candle>, evaluations: Int): PineResult {
        val history = candles.dropLast(1)
        var result: PineResult? = null
        repeat(evaluations) { i ->
            val revision = candles.last().copy(volume = i.toLong() + 1)
            result = session.update(history + revision, realtime = true, lastConfirmed = i == evaluations - 1)
        }
        return assertNotNull(result)
    }

    private fun compare(expected: Double, actual: Double, description: String, tolerance: Double = 2e-15) {
        if (expected.isNaN()) assertTrue(actual.isNaN(), "$description expected na, got $actual")
        else assertEquals(expected, actual, maxOf(tolerance, abs(expected) * tolerance), description)
    }
}
