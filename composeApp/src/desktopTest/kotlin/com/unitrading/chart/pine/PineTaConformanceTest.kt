package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal val taTestInstrument = Instrument("TA_PARITY", "TA parity", "Stock", 2, tickValueMicrosPerLot = 1)

internal const val TA_RELATIVE_TOLERANCE = 2e-10

internal fun taValueMatches(expected: Double, actual: Double, absoluteTolerance: Double = 1e-8, relativeTolerance: Double = TA_RELATIVE_TOLERANCE): Boolean =
    if (expected.isNaN()) actual.isNaN()
    else actual.isFinite() && abs(expected - actual) <= maxOf(absoluteTolerance, abs(expected) * relativeTolerance)

class PineTaConformanceTest {
    private val bars = taReferenceCandles(108)
    private val chartFrame = Timeframe.M5

    @Test
    fun everyNativeNameMatchesTheIndependentReference() {
        val inventory = pineFunctionSignatures.keys.filter { it.startsWith("ta.") }.map { "$it()" }.toSet() + pineTaVariables
        assertEquals(69, inventory.size)
        assertEquals(69, pineTaProbes.size)
        assertEquals(inventory, pineTaProbes.map { it.api }.toSet())
        assertEquals(84, pineTaProbes.sumOf { it.declarationColumns().size })
        val reference = PineTaReference(bars)
        forAllProbes { probe ->
            assertEquals(probe.values.indices.toList(), probe.declarationColumns().values.flatten().sorted())
            val result = runPine(compilePine(probe.source()), bars, taTestInstrument, chartFrame)
            assertRows(probe, reference.expected(probe.api), result)
        }
    }

    @Test
    fun everyDeclarationMatchesWithTiesAndZeroVolumeWithoutMissingSources() {
        val tied = bars.mapIndexed { index, bar ->
            val close = 10_000L + (index / 11 % 4) * 25
            bar.copy(open = close, high = close, low = close, close = close,
                volume = if (index % 17 in 6..10) 0 else 30 + index.toLong() % 5)
        }
        val reference = PineTaReference(tied, includeMissing = false)
        forAllProbes { probe ->
            val result = runPine(compilePine(probe.source(includeMissing = false)), tied, taTestInstrument, chartFrame)
            assertRows(probe, reference.expected(probe.api), result)
        }
    }

    @Test
    fun everyNativeNameMatchesInAHigherTimeframeRequest() {
        // One chart bar at each 5m close isolates the target expression and gaps-on mapping.
        val chart = bars.map { it.copy(timeMs = it.timeMs + 4 * Timeframe.M1.millis) }
        val reference = PineTaReference(bars)
        forAllProbes { probe ->
            val request = PineSecurityContext(mapOf(chartFrame to bars))
            val result = runPine(compilePine(probe.source(request = true)), chart, taTestInstrument, Timeframe.M1, security = request)
            assertRows(probe, reference.expected(probe.api), result)
        }
    }

    @Test
    fun everyNativeNameRollsBackOpenUpdatesAndCommitsTheClose() {
        val openBar = bars.last()
        val updatedPrice = openBar.close + 195
        val updated = bars.dropLast(1) + openBar.copy(close = updatedPrice, high = maxOf(openBar.high, updatedPrice),
            volume = (openBar.volume ?: 0) + 72)
        val closingPrice = openBar.close - 227
        val closing = bars.dropLast(1) + openBar.copy(close = closingPrice, low = minOf(openBar.low, closingPrice),
            volume = (openBar.volume ?: 0) + 197)
        val next = closing + taReferenceCandles(bars.size + 1).last()
        val steps = listOf(bars to false, updated to false, closing to true, next to false)
            .map { (sample, confirmed) -> Triple(sample, confirmed, PineTaReference(sample)) }
        forAllProbes { probe ->
            val session = PineRealtimeSession(compilePine(probe.source()), taTestInstrument, chartFrame,
                foreground = 0, background = 0, inputs = emptyMap())
            for ((sample, confirmed, reference) in steps) {
                val result = assertNotNull(session.update(sample, realtime = true, lastConfirmed = confirmed))
                assertRows(probe, reference.expected(probe.api), result)
            }
        }
    }

    @Test
    fun largerPeriodsAndHistoryApplyOnlyWhereRequested() {
        val longBars = taReferenceCandles(6_200)
        val default = script("plot(ta.cum(1))")
        val declared = script("plot(ta.cum(1))\nplot(ta.sma(close, 5000))", ", calc_bars_count=6000")
        assertEquals(5_000.0, runPine(default, longBars, taTestInstrument, chartFrame).plots.single().values.last())
        val result = runPine(declared, longBars, taTestInstrument, chartFrame)
        assertEquals(6_000.0, result.plots.first().values.last())
        assertEquals(longBars.takeLast(5_000).map { it.close / 100.0 }.average(), result.plots.last().values.last(), 1e-9)
        val explicit = runPine(default, longBars, taTestInstrument, chartFrame,
            inputOverrides = mapOf(PINE_CALCULATED_BARS_INPUT to "6100"))
        assertEquals(6_100.0, explicit.plots.single().values.last())
        val wide = runPine(default, taReferenceCandles(20_020), taTestInstrument, chartFrame,
            inputOverrides = mapOf(PINE_CALCULATED_BARS_INPUT to "20000"))
        assertEquals(20_000.0, wide.plots.single().values.last())

        val request = script("""plot(request.security(syminfo.tickerid, "5", ta.cum(1), calc_bars_count=6000))""")
        val lastMinute = longBars.last().copy(timeMs = longBars.last().timeMs + 4 * Timeframe.M1.millis)
        val context = PineSecurityContext(mapOf(chartFrame to longBars))
        assertEquals(6_000.0, runPine(request, listOf(lastMinute), taTestInstrument, Timeframe.M1,
            security = context).plots.single().values.last())
    }

    @Test
    fun growingSeriesPeriodRetainsEarlierSamples() {
        val samples = taReferenceCandles(2_300)
        val source = script("""
            length = bar_index < 2200 ? 3 : 2048
            plot(ta.sma(close, length))
            plot(ta.highestbars(high, length))
        """)
        val result = runPine(source, samples, taTestInstrument, chartFrame)
        val window = samples.takeLast(2_048)
        assertEquals(window.map { it.close / 100.0 }.average(), result.plots[0].values.last(), 1e-9)
        val highest = window.indexOfLast { it.high == window.maxOf(Candle::high) }
        assertEquals((highest - window.lastIndex).toDouble(), result.plots[1].values.last())
    }

    @Test
    fun theExpandedTaCallBudgetKeepsIndependentState() {
        val source = script(buildString {
            repeat(MAX_TA_SITES) { appendLine("value$it = ta.ema(close + $it, 3)") }
            appendLine("plot(value${MAX_TA_SITES - 1} - value0)")
        })
        val result = runPine(source, bars, taTestInstrument, chartFrame)
        assertEquals((MAX_TA_SITES - 1).toDouble(), result.plots.single().values.last(), 1e-9)
    }

    @Test
    fun typesAndNamedOverloadsAreCheckedBeforeEvaluation() {
        listOf(
            "plot(ta.ema(close, bar_index + 1))",
            "plot(ta.variance(close, 5, 1))",
            "plot(ta.kcw(close, 5, close))",
            "plot(ta.falling(close, 4.5) ? 1 : 0)",
            "plot(ta.percentile_linear_interpolation(close, 7, true))",
        ).forEach { assertFailsWith<PineException>(it) { script(it) } }
        val source = script("""
            float median = ta.median(bar_index, 4)
            int range = ta.range(bar_index, 5)
            int mode = ta.mode(bar_index % 3, 5)
            [_, direction] = ta.supertrend(2.0, 5)
            plot(ta.stoch(source=close, high=high, low=low, length=5))
            plot(ta.stoch(source=close, peak=high, valley=low, period=5))
        """)
        val result = runPine(source, bars, taTestInstrument, chartFrame)
        assertTrue(result.plots[0].values.contentEquals(result.plots[1].values))
    }

    private fun script(body: String, indicatorArguments: String = "") =
        compilePine("//@version=6\nindicator(\"TA parity\"$indicatorArguments)\n" + body.trimIndent())

    private fun forAllProbes(check: (PineTaProbe) -> Unit) {
        val errors = pineTaProbes.mapNotNull { probe -> runCatching { check(probe) }.exceptionOrNull()?.let { "${probe.api} ${it.message}" } }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }

    private fun assertRows(probe: PineTaProbe, expected: List<DoubleArray>, result: PineResult) {
        assertEquals(expected.size, result.plots.size, "plot count")
        for ((column, series) in expected.withIndex()) {
            val actual = result.plots[column].values
            assertEquals(series.size, actual.size, probe.values[column])
            for ((bar, value) in series.withIndex()) {
                assertTrue(taValueMatches(value, actual[bar]), "${probe.values[column]} at bar $bar expected $value, got ${actual[bar]}")
            }
        }
    }
}
