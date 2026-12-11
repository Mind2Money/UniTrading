package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartPineInput
import com.unitrading.chart.ChartPineState
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Exercises the same asynchronous indicator state used by the desktop chart, without an account or window. */
internal object NativePineLifecycleProbe {
    private const val seed = 3603
    private val start = 1_797_031_800_000L
    private val instruments = listOf("MES1!", "ES1!", "MNQZ6", "NQZ6").map {
        Instrument(it, "Lifecycle fixture", "Futures", 2, 25, 1)
    }
    private val queryFrames = listOf(Timeframe.M5, Timeframe.M15)
    private val frames = listOf(Timeframe.M1, Timeframe.M5)

    private fun candles(instrument: Instrument, frame: Timeframe): List<Candle> {
        val random = Random(seed + instrument.symbol.hashCode())
        val base = 550_000L + 100_000L * instruments.indexOf(instrument)
        val open = start - start % frame.millis
        return List((360 * Timeframe.M5.millis / frame.millis).toInt()) { i ->
            val price = base + 25 * random.nextLong(-30, 31)
            Candle(open + i * frame.millis, price, price + 50, price - 50, price, 42)
        }
    }

    private val series = instruments.associateWith { instrument ->
        (frames + queryFrames).distinct().associateWith { candles(instrument, it) }
    }

    private val drawings = ChartPineState.Script("boxes", """
        //@version=6
        indicator("Lifecycle drawings", overlay=true, max_boxes_count=12)
        if barstate.isconfirmed and bar_index % 17 == 0
            box.new(bar_index, high, bar_index + 1, low)
        plot(ta.sma(close, 5))
    """.trimIndent(), emptyMap(), emptyMap())

    private val dynamic = ChartPineState.Script("mtf", """
        //@version=6
        indicator("Lifecycle MTF", dynamic_requests=true)
        symbol = close >= open[1] ? "MNQZ6" : "NQZ6"
        tf = bar_index % 2 == 0 ? "5" : "15"
        plot(request.security(symbol, tf, ta.ema(close, 8)))
    """.trimIndent(), emptyMap(), emptyMap())

    private fun tick(series: List<Candle>, sequence: Long): List<Candle> {
        val last = series.last()
        return series.dropLast(1) + last.copy(close = last.close + 25 * (sequence % 3 - 1))
    }

    private fun input(instrument: Instrument, frame: Timeframe, sequence: Long, revision: Long): ChartPineInput {
        val rows = tick(series.getValue(instrument).getValue(frame), sequence)
        fun version(symbol: String) = NativeHistoryVersion(symbol, 1L, revision, NativeFuturesMode.BACK_ADJUSTED, true)
        val cross = instruments.drop(2).flatMap { peer ->
            queryFrames.map { period -> (peer.symbol to period) to series.getValue(peer).getValue(period) }
        }.toMap()
        return ChartPineInput(rows, false, true, emptyMap(), rows.last().timeMs + sequence % 1_000, emptySet(), emptyMap(),
            instruments, cross, emptyMap(), emptyList(), null, emptySet(), PineChartContext(),
            PineHistoryVersions(version(instrument.symbol), cross = cross.mapValues { version(it.key.first) }))
    }

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        require(args.size == 3)
        val (revision, duration, path) = args
        val durationSeconds = duration.toLong()
        require(durationSeconds >= 1)
        val active = List(4) { ChartPineState(this) }
        val retired = ArrayDeque<WeakReference<Any>>()
        var startedJobs = 0
        var retiredJobs = 0
        var cancelledJobs = 0
        var topology = 0
        var published = 0L
        var sequence = 0L
        var lastSample = -30L
        val startNs = System.nanoTime()
        fun elapsed() = (System.nanoTime() - startNs) / 1_000_000_000L
        fun remember(value: Any) {
            retired.addLast(WeakReference(value))
            if (retired.size > 384) retired.removeFirst()
        }
        fun recordRetirements(before: ChartPineState.Snapshot, after: ChartPineState.Snapshot) {
            val owners = after.workers.values.mapNotNull { it.owner }.toSet()
            for (worker in before.workers.values) {
                val job = worker.owner ?: continue
                if (job in owners) continue
                remember(job)
                worker.run?.result?.let { remember(it) }
                retiredJobs++
                if (job.isCancelled) cancelledJobs++
            }
            startedJobs += (owners - before.workers.values.mapNotNull { it.owner }.toSet()).size
        }
        File(path).bufferedWriter().use { csv ->
            csv.appendLine("source_revision,elapsed_seconds,ticks,live_workers,drawing_objects,cross_dependencies,post_gc_heap_bytes,retired_reachable,created_jobs,retired_jobs,cancelled_jobs,topology_changes,published_checks")
            fun sample() {
                System.gc()
                val snapshots = active.map { it.snapshot.value }
                val live = snapshots.flatMap { it.workers.values }
                val output = live.mapNotNull { it.run?.result }
                val requested = live.sumOf { it.run?.crossRequests.orEmpty().size }
                val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
                csv.appendLine("$revision,${elapsed()},$sequence,${live.size},${output.sumOf { it.drawings.size }},$requested,$heap," +
                    "${retired.count { it.get() != null }},$startedJobs,$retiredJobs,$cancelledJobs,$topology,$published")
                csv.flush()
            }
            do {
                val topologyRevision = sequence / 12
                val refresh = sequence % 12 == 0L
                val selected = (topologyRevision % active.size).toInt()
                if (refresh) topology++
                for ((index, chart) in active.withIndex()) {
                    val changed = index == selected
                    val instrument = instruments[((topologyRevision + index) / 2 % 2).toInt()]
                    val frame = frames[((topologyRevision + index) % 2).toInt()]
                    val indicatorList = if (changed && topologyRevision % 3 == 1L) listOf(dynamic) else listOf(drawings, dynamic)
                    val visible = if (changed && topologyRevision % 3 == 2L) setOf(dynamic.id) else indicatorList.map { it.id }.toSet()
                    val context = ChartPineState.Context(instrument.symbol, instrument, frame, 0, 0, null, false, false)
                    val before = chart.snapshot.value
                    val news = input(instrument, frame, sequence, topologyRevision)
                    chart.submit(context, indicatorList, visible, news)
                    recordRetirements(before, chart.snapshot.value)
                    if (refresh) {
                        val output = withTimeout(15_000) {
                            var result = chart.snapshot.value.workers.getValue(dynamic).run
                            while (result == null || !result.currentFor(news, false)) {
                                delay(10)
                                result = chart.snapshot.value.workers.getValue(dynamic).run
                            }
                            result
                        }
                        check(output.error == null && output.result != null && output.crossRequests.isNotEmpty()) {
                            "Dynamic worker failed: ${output.error}, ${output.crossRequests}"
                        }
                        published++
                    }
                }
                sequence++
                if (elapsed() - lastSample >= 30 || sequence == 1L) {
                    sample()
                    lastSample = elapsed()
                }
                delay(120)
            } while (elapsed() < durationSeconds)
            val jobs = active.flatMap { it.snapshot.value.workers.values.mapNotNull { worker -> worker.owner } }.toMutableList()
            for (chart in active) {
                val before = chart.snapshot.value
                chart.clear()
                recordRetirements(before, chart.snapshot.value)
            }
            for (job: Job in jobs) withTimeout(15_000) { job.join() }
            jobs.clear()
            delay(100)
            check(active.all { it.snapshot.value.workers.isEmpty() } && startedJobs == retiredJobs && retiredJobs == cancelledJobs)
            sample()
        }
    }
}
