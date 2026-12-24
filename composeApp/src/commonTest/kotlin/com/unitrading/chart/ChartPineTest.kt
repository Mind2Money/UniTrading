package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.chart.pine.MAX_PINE_BARS
import com.unitrading.chart.pine.PineChartContext
import kotlinx.coroutines.test.advanceTimeBy
import com.unitrading.chart.pine.PinePlot
import com.unitrading.chart.pine.PinePlotSamples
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
import kotlin.test.assertNull

class ChartPineTest {
    private fun bar(time: Long) = Candle(time, 10_000, 10_100, 9_900, 10_000)
    private val candles = (1L..8).map { bar(it * 60_000) }

    private fun input(left: Long) = ChartPineInput(candles, false, true, emptyMap(), null, emptySet(),
        emptyMap(), emptyList(), emptyMap(), emptyMap(), emptyList(), null, emptySet(),
        PineChartContext(leftTime = left, rightTime = candles.last().timeMs))

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun boundsCoalesceButReleaseFlushesAndAnOldTimerCannotOverwriteNewerData() = runTest {
        val feed = PineChartFeed(this, input(0))
        repeat(12) { i ->
            feed.submit(input(i + 1L), pressed = true)
            advanceTimeBy(4)
            assertEquals(0L, feed.value.chart.leftTime)
        }
        val latest = input(13).copy(clock = 890L, bars = candles.dropLast(1) + candles.last().copy(close = 10_050))
        feed.submit(latest, pressed = true)
        assertEquals(890L, feed.value.clock)
        assertEquals(10_050L, feed.value.bars.last().close)
        assertEquals(0L, feed.value.chart.leftTime)
        feed.submit(latest, pressed = false)
        assertEquals(latest, feed.value)
        advanceTimeBy(100)
        assertEquals(latest, feed.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun wheelsHaveBoundedLatencyAndBarChangesBypassTheTimer() = runTest {
        val feed = PineChartFeed(this, input(0))
        repeat(8) {
            feed.submit(input(it + 1L), false)
            advanceTimeBy(8)
        }
        runCurrent()
        assertEquals(input(8), feed.value)
        feed.submit(input(9), false)
        val closed = input(10).copy(confirmed = true)
        feed.submit(closed, false)
        assertEquals(closed, feed.value)
        val next = input(11).copy(bars = candles + bar(540_000))
        feed.submit(next, false)
        assertEquals(next, feed.value)
        feed.submit(next.copy(chart = input(12).chart), false)
        feed.clear()
        advanceTimeBy(100)
        assertEquals(next, feed.value)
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
            val plot = PinePlot(1, "Line", PinePlotSamples(values.size).apply {
                values.forEachIndexed { i, value -> write(i, value, 0xFF000000.toInt()) }
            }, PinePlotStyle.LINE, 1f, 0, 0.0, true)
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
            val plot = PinePlot(1, "Line", PinePlotSamples(size).apply { repeat(size) { write(it, it.toDouble(), -1) } },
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
