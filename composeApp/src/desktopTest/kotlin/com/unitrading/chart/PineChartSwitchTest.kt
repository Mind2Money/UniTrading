package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.compilePine
import com.unitrading.chart.pine.runPine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PineChartSwitchTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 2, tickValueMicrosPerLot = 1)
    private val feed = Any()
    private fun source(market: Any = feed, account: String = "broker/A", revision: Long = 1L) =
        Triple(market to account, revision, 2L)
    private val primary = ChartPineState.Context(source(), instrument, Timeframe.M1, 0, -1, null, false, false)
    private val secondary = primary.copy(source = source(), frame = Timeframe.M5)
    private val other = primary.copy(source = source(), instrument = instrument.copy(symbol = "OTHER"))
    private val script = ChartPineState.Script("x", """
        //@version=6
        indicator("Trend")
        plot(ta.ema(close, 30))
    """.trimIndent(), emptyMap(), emptyMap())

    private fun data(context: ChartPineState.Context) = List(600) { i ->
        val price = 1000L + i % 47 + if (context.instrument.symbol == "OTHER") 300 else 0
        Candle(i * context.frame.millis, price, price + 50, price - 50, price, i + 1L)
    }

    private suspend fun ChartPineState.show(
        context: ChartPineState.Context, candles: List<Candle> = data(context), spec: ChartPineState.Script = script,
    ): ChartPineRun {
        val input = ChartPineInput(candles, context.replay != null, context.replay == null,
            emptyMap(), candles.lastOrNull()?.timeMs, emptySet(), emptyMap(), emptyList(), emptyMap(), emptyMap(),
            emptyList(), null, emptySet(), PineChartContext.wholeFeed(candles))
        submit(context, listOf(spec), setOf(spec.id), input)
        val ready = withTimeout(10_000) {
            snapshot.first {
                val run = it.workers[spec]?.run
                it.context == context && run != null && (run.error != null ||
                    if (candles.isEmpty()) run.pending == "等待行情" else run.candles == candles)
            }.workers.getValue(spec).run!!
        }
        assertEquals(null, ready.error)
        return ready
    }

    @Test fun switchRestoresOnlyAfterValidatingTheFeedAndRebindsCancellation() = runBlocking<Unit> {
        val state = ChartPineState(this)
        try {
            val original = state.show(primary)
            val first = state.snapshot.value.workers.getValue(script).owner!!
            state.show(secondary)
            assertTrue(first.isCancelled)
            assertEquals(null, state.show(primary, emptyList()).result)
            val reused = state.show(primary)
            assertNotSame(first, state.snapshot.value.workers.getValue(script).owner)
            assertEquals(0L, reused.statistics!!.chartBars)
            assertEquals("切换后复用历史", reused.statistics.reason)
            assertContentEquals(original.result!!.plots.single().values, reused.result!!.plots.single().values)
            state.show(other)
            val revised = data(primary).toMutableList().apply { this[lastIndex] = last().copy(close = 1041L) }
            val fresh = runPine(compilePine(script.source), revised, instrument, Timeframe.M1, lastBarConfirmed = false)
            val update = state.show(primary, revised)
            assertEquals(1L, update.statistics!!.chartBars)
            assertContentEquals(fresh.plots.single().values, update.result!!.plots.single().values)
        } finally { state.clear() }
    }

    @Test fun correctedInteriorBarOrChangedSourceCannotReuseOldOutput() = runBlocking<Unit> {
        val state = ChartPineState(this)
        try {
            state.show(primary)
            state.show(secondary)
            val revised = data(primary).toMutableList().apply { this[90] = this[90].copy(close = 1082L) }
            val corrected = state.show(primary, revised)
            assertEquals(revised.size.toLong(), corrected.statistics!!.chartBars)
            assertContentEquals(runPine(compilePine(script.source), revised, instrument, Timeframe.M1,
                lastBarConfirmed = false).plots.single().values, corrected.result!!.plots.single().values)

            state.show(secondary.copy(source = source(market = Any())))
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
            state.show(secondary.copy(source = source(account = "broker/B")))
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
            state.show(secondary.copy(source = source(revision = 2L)))
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
            state.show(primary.copy(frame = Timeframe.M5, regular = true))
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
            state.show(secondary.copy(replay = "other"))
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
            state.show(secondary)
            state.clear()
            assertEquals(600L, state.show(primary, revised).statistics!!.chartBars)
        } finally { state.clear() }
    }

    @Test fun suspendedIntervalsDoNotFabricateIntrabarUpdates() = runBlocking<Unit> {
        val state = ChartPineState(this)
        val events = script.copy(source = """
            indicator("Ticks")
            varip int n = 0
            n += 1
            plot(n)
        """.trimIndent())
        try {
            state.show(primary, spec = events)
            state.show(secondary, spec = events)
            val back = state.show(primary, spec = events)
            assertEquals(600L, back.statistics!!.chartBars)
            assertEquals(600.0, back.result!!.plots.single().values.last())
        } finally { state.clear() }
    }

    @Test fun phoneRetainsAtMostTwoInactiveSessions() = runBlocking<Unit> {
        val state = ChartPineState(this)
        try {
            val charts = listOf(primary, secondary, other, other.copy(frame = Timeframe.M5)).map { it.copy(phone = true) }
            charts.take(3).forEach { state.show(it) }
            assertEquals(0L, state.show(charts[0]).statistics!!.chartBars)
            state.show(charts[3])
            assertEquals(600L, state.show(charts[1]).statistics!!.chartBars)
        } finally { state.clear() }
    }
}
