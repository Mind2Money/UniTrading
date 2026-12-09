package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.PineChartContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class PineChartWorkersTest {
    @Test fun simultaneousIndicatorsKeepAllResultsThroughUpdatesAndRemoval() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = ChartPineState(scope)
        val instrument = Instrument("MES", "MES", "Futures", 2, tickValueMicrosPerLot = 1)
        val scripts = List(6) { index -> ChartPineState.Script(index.toString(),
            "//@version=6\nindicator(\"Worker $index\", overlay=${index % 2 == 0})\nplot(close + $index)", emptyMap(), emptyMap())
        }
        fun input(bars: List<Candle>) = ChartPineInput(bars = bars, confirmed = false, live = true, feeds = emptyMap(),
            clock = null, replayPartialFrames = emptySet(), unavailable = emptyMap(), crossInstruments = emptyList(),
            crossFeeds = emptyMap(), crossUnavailable = emptyMap(), warmup = emptyList(), tape = null,
            replayCrossPartialFrames = emptySet(), chart = PineChartContext.wholeFeed(bars))
        val first = List(30) { Candle(it * 60_000L, 1000, 1300, 1000, 1100) }
        val revised = first.dropLast(1) + first.last().copy(close = 1200)
        val active = scripts.mapTo(mutableSetOf()) { it.id }
        try {
            repeat(8) { iteration ->
                val context = ChartPineState.Context(iteration, instrument, Timeframe.M1, 0, 0, null, false, false)
                state.submit(context, scripts, active, input(first))
                suspend fun check(expectedScripts: List<ChartPineState.Script>, expectedClose: Double) {
                    val ready = withTimeout(5_000) {
                        state.snapshot.first { snapshot ->
                            snapshot.context == context && snapshot.workers.keys == expectedScripts.toSet() &&
                                expectedScripts.all { script ->
                                    snapshot.workers[script]?.run?.result?.plots?.single()?.values?.lastOrNull() ==
                                        expectedClose + script.id.toInt()
                                }
                        }
                    }
                    assertEquals(expectedScripts.size, ready.workers.size)
                }
                check(scripts, 11.0)
                val kept = scripts.dropLast(1)
                state.submit(context, kept, active, input(revised))
                check(kept, 12.0)
            }
        } finally {
            state.clear()
            scope.cancel()
        }
    }
}
