package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.MAX_PINE_BARS
import com.unitrading.chart.pine.PinePlot
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.PineHistoryVersions
import com.unitrading.chart.pine.PinePlotStyle
import com.unitrading.chart.pine.PineResult
import com.unitrading.chart.pine.PineWorkers
import com.unitrading.chart.pine.pineWorkerParallelism
import com.unitrading.ui.ChartPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChartPineTest {
    private fun bar(time: Long) = Candle(time, 10_000, 10_100, 9_900, 10_000)
    private val candles = (1L..8).map { bar(it * 60_000) }

    @Test fun staleVersionsAndReplayClockCannotPublishPortfolioIndicatorOutput() {
        val requested = "MNQ1!" to Timeframe.M5
        val unrelated = "NQ1!" to Timeframe.M5
        fun stamp(symbol: String, rev: Long) = NativeHistoryVersion(symbol, 30, rev, NativeFuturesMode.BACK_ADJUSTED, true)
        val main = stamp("MES1!", 1)
        val original = PineHistoryVersions(main, cross = mapOf(requested to stamp(requested.first, 2)))
        val result = ChartPineRun(crossRequests = setOf(requested), versions = original, replayClock = 900_000L)
        val input = ChartPineInput(candles, true, false, emptyMap(), 900_000L, emptySet(), emptyMap(), emptyList(),
            mapOf(requested to candles), emptyMap(), emptyList(), null, emptySet(), PineChartContext(), original)
        assertTrue(result.currentFor(input.copy(versions = original.copy(cross = original.cross + (unrelated to stamp(unrelated.first, 4)))), false))
        assertFalse(result.currentFor(input.copy(clock = 800_000L), true))
        assertFalse(result.currentFor(input.copy(versions = original.copy(cross = mapOf(requested to stamp(requested.first, 3)))), false))
        assertFalse(result.currentFor(input.copy(versions = original.copy(cross = mapOf(requested to
            stamp(requested.first, 2).copy(sourceRevisionFingerprint = 101L)))), false))
        assertEquals(emptyList(), retainPendingFeeds(mapOf(requested to emptyList()), input.crossFeeds) { false }[requested])
        assertEquals(candles, retainPendingFeeds(mapOf(requested to emptyList()), input.crossFeeds) { true }[requested])
    }

    @Test fun pineWorkersReserveACoreAndCapConcurrencyByPlatform() {
        assertEquals(1, pineWorkerParallelism(1, ChartPlatform.DESKTOP))
        assertEquals(1, pineWorkerParallelism(2, ChartPlatform.ANDROID))
        assertEquals(3, pineWorkerParallelism(4, ChartPlatform.DESKTOP))
        assertEquals(6, pineWorkerParallelism(16, ChartPlatform.DESKTOP))
        assertEquals(4, pineWorkerParallelism(16, ChartPlatform.ANDROID))
        assertEquals(4, pineWorkerParallelism(16, ChartPlatform.IOS))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun longHistoriesLeaveSlotsForOrdinaryWork() = runTest {
        val workers = PineWorkers(8, ChartPlatform.ANDROID)
        val finish = CompletableDeferred<Unit>()
        var started = 0
        val pending = List(4) { index ->
            launch {
                val largeScript = index % 2 == 1
                val bars = if (largeScript) MAX_PINE_BARS else MAX_PINE_BARS + 1
                workers.withHistoryBudget(bars, hasManyDeclarations = largeScript) {
                    started++
                    finish.await()
                }
            }
        }
        runCurrent()
        assertEquals(2, started)
        assertEquals("tick", workers.withHistoryBudget(MAX_PINE_BARS) { "tick" })
        assertEquals("small", workers.withHistoryBudget(MAX_PINE_BARS / 2 - 1, hasManyDeclarations = true) { "small" })
        pending.first().cancel()
        runCurrent()
        assertEquals(3, started)
        finish.complete(Unit)
        pending.joinAll()
        assertEquals(4, started)
    }

    @Test fun alignsPrependAndRolloverButRejectsInteriorChanges() {
        val replay = candles.subList(2, 7)
        assertEquals(2, pineSampleOffset(replay, candles))
        assertEquals(-1, pineSampleOffset(replay, candles.drop(3)))
        assertEquals(2, pineSampleOffset(replay, candles.mapIndexed { index, bar -> if (index == 4) bar.copy(high = 10_300) else bar }))
        assertNull(pineSampleOffset(replay, candles.filterIndexed { index, _ -> index != 4 }))
        assertNull(pineSampleOffset(replay, listOf(bar(900_000))))
    }

    @Test fun pricesCanExpandTheAxisButArbitraryOutputsCannotFlattenIt() {
        fun pane(vararg values: Double): ChartPinePanel {
            val plot = PinePlot(1, "Line", values, Array(values.size) { 0xFF000000.toInt() }, PinePlotStyle.LINE, 1f, 0, 0.0, true)
            val result = PineResult("Overlay", true, listOf(plot), emptyList(), emptyList(), emptyList(), emptyList(), emptyArray(), emptyArray())
            return ChartPinePanel(result, 0)
        }
        val range = candles.indices
        val near = pane(98.0, 102.0)
        val far = pane(1e10, 9e16)
        val negative = pane(-1e10, 0.0)
        assertEquals(listOf(9_800L, 10_200L), pineOverlayScaleValues(listOf(near, far, negative), range, range, candles, 60_000, 100.0))
        assertEquals(emptyList(), pineOverlayScaleValues(listOf(far), range, range, candles, 60_000, 100.0))
    }

    @Test fun warmupPrefixAppliesOnlyToItsIndicatorAndDoesNotShiftTheChart() {
        val current = candles.drop(5)
        val warmup = pineChartWarmupSample(current, candles, 8)
        assertEquals(candles, warmup)
        fun result(size: Int): PineResult {
            val plot = PinePlot(1, "Line", DoubleArray(size) { it.toDouble() }, Array(size) { -1 },
                PinePlotStyle.LINE, 1f, 0, 0.0, true)
            return PineResult("Overlay", true, listOf(plot), emptyList(), emptyList(), emptyList(), emptyList(),
                emptyArray(), emptyArray())
        }
        val configs = listOf("warm", "normal").map { IndicatorConfig(it, IndicatorKind.PINE) }
        val runs = mapOf(
            "warm" to ChartPineRun(result(warmup.size), candles = warmup),
            "normal" to ChartPineRun(result(current.size), candles = current),
        )
        val panels = mergeChartIndicators(configs, emptyList(), runs, current)
        assertEquals(listOf(-5, 0), panels.map { it.pine?.offset })
        assertEquals(listOf(5..7, 0..2), panels.map { it.pine?.local(current.indices) })
    }

    @Test fun indicatorFormatControlsReadoutAndSupportsHighPrecision() {
        val instrument = Instrument("MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
        val result = PineResult("RSI", false, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyArray(), emptyArray(),
            valueFormat = "price", precision = 2)
        assertEquals("37.50", formatPineResultValue(37.5, result, instrument))
        assertEquals("37.50%", formatPineResultValue(37.5, result.copy(valueFormat = "percent"), instrument))
        assertEquals("0.1250000000", formatPineResultValue(.125, result.copy(precision = 10), instrument))
        assertEquals("1.50K", formatPineResultValue(1_500.0, result.copy(valueFormat = "volume"), instrument))
    }
}
