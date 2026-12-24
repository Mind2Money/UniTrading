package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.compilePine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PineChartWorkersTest {
    @Test fun hidingAnActiveIndicatorKeepsIntrabarUpdatesAndTheSameWorker() = runBlocking<Unit> {
        val state = ChartPineState(this)
        val instrument = Instrument("MES", "MES", "Futures", 2, tickValueMicrosPerLot = 1)
        val script = ChartPineState.Script("live", """
            //@version=6
            indicator("Hidden")
            varip int ticks = 0
            ticks += 1
            plot(ticks)
        """.trimIndent(), emptyMap(), emptyMap())
        val context = ChartPineState.Context("live", instrument, Timeframe.M1, 0, 0, null, false, false)
        try {
            var initial: Long? = null
            var owner: kotlinx.coroutines.Job? = null
            for (i in 1..5) {
                val bars = listOf(Candle(0L, 1000, 1200, 950, 1000L + i))
                val input = ChartPineInput(bars, false, true, emptyMap(), i.toLong(), emptySet(), emptyMap(),
                    emptyList(), emptyMap(), emptyMap(), emptyList(), null, emptySet(), PineChartContext.wholeFeed(bars))
                state.submit(context, listOf(script), if (i in 2..4) emptySet() else setOf(script.id), input)
                val worker = withTimeout(10_000) {
                    state.snapshot.first { it.workers[script]?.run?.candles == bars }.workers.getValue(script)
                }
                if (i == 1) {
                    owner = worker.owner
                    initial = worker.run?.firstNanos
                    assertTrue((initial ?: -1L) >= 0L)
                }
                assertEquals(initial, worker.run?.firstNanos)
                assertTrue((worker.run?.latestNanos ?: -1L) >= 0L)
                assertTrue(owner === worker.owner)
                assertEquals(i.toDouble(), worker.run?.result?.plots?.single()?.samples?.get(0))
            }
        } finally {
            state.clear()
        }
    }

    @Test fun missingTimeframeIsPendingUntilItArrivesAndOnlySuccessfulCalculationsAreTimed() = runBlocking<Unit> {
        val state = ChartPineState(this)
        val instrument = Instrument("MES", "MES", "Futures", 2, tickValueMicrosPerLot = 1)
        val context = ChartPineState.Context("live", instrument, Timeframe.M1, 0, 0, null, false, false)
        val script = ChartPineState.Script("mtf", """
            indicator("Slow")
            plot(request.security("", "5", close))
        """.trimIndent(), emptyMap(), emptyMap())
        val bars = List(12) { Candle(it * 60_000L, 1000, 1200, 950, 1000L + it) }
        val input = ChartPineInput(bars, false, true, emptyMap(), 666_000L, emptySet(), emptyMap(),
            emptyList(), emptyMap(), emptyMap(), emptyList(), null, emptySet(), PineChartContext.wholeFeed(bars))
        suspend fun awaitRun(predicate: (ChartPineRun) -> Boolean) = withTimeout(5_000) {
            state.snapshot.first { it.workers[script]?.run?.let(predicate) == true }.workers.getValue(script).run!!
        }
        try {
            state.submit(context, listOf(script), setOf(script.id), input)
            val waiting = awaitRun { Timeframe.M5 in it.requests || it.error != null }
            assertEquals(null, waiting.error)
            assertTrue(waiting.pending.orEmpty().contains(Timeframe.M5.label))
            assertEquals(null, waiting.firstNanos)
            val feed = bars.filterIndexed { i, _ -> i % 5 == 0 }
            state.submit(context, listOf(script), setOf(script.id), input.copy(feeds = mapOf(Timeframe.M5 to feed)))
            val ready = awaitRun { it.result != null || it.error != null }
            assertEquals(null, ready.error)
            assertEquals(null, ready.pending)
            assertEquals("Slow", ready.title)
            assertEquals(bars.size, ready.candles.size)
            assertTrue((ready.firstNanos ?: -1L) >= 0L)
            assertEquals(ready.firstNanos, ready.latestNanos)
            assertTrue(Timeframe.M5 in ready.requests)
        } finally {
            state.clear()
        }
    }

    @Test fun phoneCapsActualEvaluationAcrossLiveAndReplayWithoutChangingDesktop() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = ChartPineState(scope)
        val instrument = Instrument("MES", "MES", "Futures", 2, tickValueMicrosPerLot = 1)
        val script = ChartPineState.Script("avg", "//@version=6\nindicator(\"Mean\")\nplot(ta.sma(close, 20))", emptyMap(), emptyMap())
        val data = List(5_201) { Candle(it * 60_000L, 1000, 1300, 1000, 1100L + it % 20) }
        val desktop = ChartPineState.Context("source", instrument, Timeframe.M1, 0, 0, null, false, false)
        val phone = desktop.copy(phone = true)
        suspend fun evaluate(context: ChartPineState.Context, bars: List<Candle>, expected: Int) {
            val input = ChartPineInput(bars = bars, confirmed = context.replay != null, live = context.replay == null,
                feeds = emptyMap(), clock = null, replayPartialFrames = emptySet(), unavailable = emptyMap(),
                crossInstruments = emptyList(), crossFeeds = emptyMap(), crossUnavailable = emptyMap(), warmup = emptyList(),
                tape = null, replayCrossPartialFrames = emptySet(), chart = PineChartContext.wholeFeed(bars))
            state.submit(context, listOf(script), setOf(script.id), input)
            val worker = withTimeout(10_000) {
                state.snapshot.first {
                    val run = it.workers[script]?.run
                    it.context == context && run != null && (run.error != null || run.candles.lastOrNull() == bars.last())
                }.workers.getValue(script)
            }
            val run = requireNotNull(worker.run)
            assertEquals(null, run.error)
            assertEquals(expected, worker.historyLimit)
            assertEquals(bars.takeLast(expected), run.candles)
            val values = requireNotNull(run.result).plots.single().values
            assertEquals(expected, values.size)
            assertEquals(11.095, requireNotNull(values.last()), 1e-8)
        }
        try {
            evaluate(desktop, data, 5_000)
            evaluate(phone, data.dropLast(1), 2_000)
            evaluate(phone, data, 2_000)
            evaluate(phone.copy(replay = "replay"), data.dropLast(200), 2_000)
            evaluate(desktop, data, 5_000)
        } finally {
            state.clear()
            scope.cancel()
        }
    }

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

    @Test fun cachedScriptsKeepIntrabarStateSeparateThroughEditsAndChartChanges() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val first = ChartPineState(scope)
        val second = ChartPineState(scope)
        val es = Instrument("MES", "MES", "Futures", 2, tickValueMicrosPerLot = 1)
        val a = ChartPineState.Context("MES workspace", es, Timeframe.M1, 0, 0, null, false, false)
        val b = a.copy(source = "MNQ workspace", instrument = es.copy(symbol = "MNQ"), frame = Timeframe.M5)
        val source = """
            //@version=6
            indicator("State isolation")
            step = input.int(1, "Step", minval=1)
            var int committed = 0
            varip int ticks = 0
            committed += step
            if barstate.isrealtime
                ticks += 1
            plot(committed)
            plot(ticks)
            plot(close)
        """.trimIndent()
        val key = compilePine(source).inputs.single().key
        val scripts = List(6) { i -> ChartPineState.Script(i.toString(), source, mapOf(key to (i + 1).toString()), emptyMap()) }
        val kept = scripts.dropLast(1)
        val changed = kept.first().copy(inputs = mapOf(key to "11"))
        val replacement = listOf(changed) + kept.drop(1)
        val random = Random(36_113)
        val history = List(12) { 1_000L + random.nextInt(20) }
        fun input(frame: Timeframe, close: Long): ChartPineInput {
            val bars = history.mapIndexed { index, price ->
                Candle(index * frame.millis, price, maxOf(price, close), minOf(price, close), if (index == 11) close else price)
            }
            return ChartPineInput(bars, confirmed = false, live = true, feeds = emptyMap(), clock = null,
                replayPartialFrames = emptySet(), unavailable = emptyMap(), crossInstruments = emptyList(),
                crossFeeds = emptyMap(), crossUnavailable = emptyMap(), warmup = emptyList(), tape = null,
                replayCrossPartialFrames = emptySet(), chart = PineChartContext.wholeFeed(bars))
        }
        fun ChartPineState.update(context: ChartPineState.Context, definitions: List<ChartPineState.Script>, close: Long) =
            submit(context, definitions, definitions.mapTo(mutableSetOf()) { it.id }, input(context.frame, close))

        suspend fun ChartPineState.await(
            context: ChartPineState.Context, definitions: List<ChartPineState.Script>, close: Long,
            tickCount: Int, editedCount: Int = tickCount,
        ): ChartPineState.Snapshot {
            val ready = withTimeout(10_000) {
                snapshot.first { snap ->
                    snap.context == context && snap.workers.keys == definitions.toSet() && definitions.all { script ->
                        val plots = snap.workers[script]?.run?.result?.plots ?: return@all false
                        val step = script.inputs.getValue(key).toInt()
                        plots[0].values.last() == 12.0 * step &&
                            plots[1].values.last() == (if (script == changed) editedCount else tickCount).toDouble() &&
                            plots[2].values.last() == close / 100.0
                    }
                }
            }
            for ((script, work) in ready.workers) {
                val values = work.run!!.result!!.plots[0].values
                val step = script.inputs.getValue(key).toInt()
                assertEquals((1..history.size).map { it.toDouble() * step }, values.toList())
            }
            return ready
        }

        try {
            first.update(a, scripts, 1_025)
            second.update(b, scripts, 1_150)
            val initial = first.await(a, scripts, 1_025, 1)
            second.await(b, scripts, 1_150, 1)
            val oldJob = checkNotNull(initial.workers.getValue(scripts.first()).owner)
            val removedJob = checkNotNull(initial.workers.getValue(scripts.last()).owner)
            first.update(a, replacement, 1_035)
            second.update(b, scripts, 1_160)
            first.await(a, replacement, 1_035, tickCount = 2, editedCount = 1)
            second.await(b, scripts, 1_160, 2)
            assertTrue(oldJob.isCancelled)
            assertTrue(removedJob.isCancelled)
            first.update(b, replacement, 1_125)
            first.await(b, replacement, 1_125, 1)
            second.await(b, scripts, 1_160, 2)
        } finally {
            first.clear()
            second.clear()
            scope.cancel()
        }
    }
}
