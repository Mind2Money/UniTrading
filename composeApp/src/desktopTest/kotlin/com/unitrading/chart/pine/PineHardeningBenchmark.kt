package com.unitrading.chart.pine

import com.sun.management.ThreadMXBean
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.Timeframe
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import kotlinx.coroutines.runBlocking
import kotlin.math.ceil
import kotlin.random.Random
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Both source revisions compile this same test-only workload. */
internal object PineHardeningBenchmark {
    private const val seed = 3603
    private const val sampleCount = 10_000
    private const val warmup = 2_000
    private val frame = Timeframe.M1
    private val targetFrame = Timeframe.M5
    private val chart = Instrument("MES1!", "Benchmark MES", "Futures", 2, 25, 1)
    private val target = chart.copy(symbol = "MNQZ6")
    private val targetKey = target.symbol to targetFrame
    private val instruments = listOf(chart, target)
    private val allocator = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
        ?.also { it.isThreadAllocatedMemoryEnabled = true }

    private fun script(bars: Int, mtf: Boolean) = compilePine(
        """
        //@version=6
        indicator("Hardening load", calc_bars_count=$bars, overlay=true, max_lines_count=24)
        confirmedValue() =>
            varip int n = 0
            if barstate.isnew
                n := 0
            n += 1
            ta.ema(close, 16) + n * 0.0000001
        """.trimIndent() + if (mtf) {
            "\npeer = request.security(\"MNQZ6\", \"5\", confirmedValue())" +
                "\nplot(ta.ema(close, 16) - peer)"
        } else "\nplot(ta.ema(close, 16) + ta.sma(close, 12))",
    )

    private class Workload(size: Int, shift: Int = 0) {
        private val random = Random(seed)
        private var price = 550_000L
        val main = List(size) { i ->
            val open = price
            price += 25L * random.nextInt(-4, 5)
            Candle((i + shift) * frame.millis, open, maxOf(price, open) + 25, minOf(price, open) - 25, price, random.nextLong(10, 100))
        }
        val peer = main.chunked(5).map { group ->
            Candle(group.first().timeMs, group.first().open * 3, group.maxOf { it.high } * 3,
                group.minOf { it.low } * 3, group.last().close * 3, group.sumOf { it.volume ?: 0 })
        }
    }

    private fun tick(values: List<Candle>, amount: Long) = object : AbstractList<Candle>() {
        private val replaced = values.last().let { row ->
            val price = row.close + amount
            row.copy(close = price, high = maxOf(price, row.high), low = minOf(price, row.low))
        }
        override val size get() = values.size
        override fun get(index: Int) = if (index == lastIndex) replaced else values[index]
    }

    private class Worker(val script: PineScript, val mtf: Boolean) {
        val cache = PineTargetCache()
        val meter = PineExecutionMetrics()
        val runtime = PineRealtimeSession(script, chart, frame, 0, 0, emptyMap())
        var rebuilds = 0L
        var ticks = 0L

        fun update(main: List<Candle>, peer: List<Candle>, at: Long, revision: Long, replay: Boolean = false) {
            val mainVersion = NativeHistoryVersion(chart.symbol, 1, revision, NativeFuturesMode.BACK_ADJUSTED, true)
            val version = PineHistoryVersions(mainVersion, cross = if (mtf) mapOf(targetKey to mainVersion.copy(seriesId = target.symbol))
                else emptyMap())
            val context = PineSecurityContext(emptyMap(), asOf = at, replay = replay, instruments = instruments,
                crossFeeds = if (mtf) mapOf(targetKey to peer) else emptyMap(), targetCache = cache, versions = version)
            context.executionMetrics = meter
            val used = meter.chartBars
            val result = checkNotNull(runtime.update(main, realtime = !replay, lastConfirmed = replay, security = context))
            check(result.plots.single().values.last().isFinite())
            if (meter.chartBars - used > 1) rebuilds++
            ticks++
        }
    }

    private fun gcCount() = ManagementFactory.getGarbageCollectorMXBeans().sumOf { maxOf(0, it.collectionCount) }
    private fun gcTime() = ManagementFactory.getGarbageCollectorMXBeans().sumOf { maxOf(0, it.collectionTime) }
    private fun allocated() = allocator?.getThreadAllocatedBytes(Thread.currentThread().threadId()) ?: -1L
    private fun percentile(values: List<Long>, percent: Double) = values[(ceil(percent * values.size).toInt() - 1).coerceAtLeast(0)]

    private fun bench(revision: String, name: String, bars: Int, output: File) {
        require(bars in 5_000..MAX_PINE_EXTENDED_BARS)
        val chartCount = when (name) { "single", "smt" -> 1; "dual", "repair" -> 2; "four" -> 4; else -> error(name) }
        val withMtf = name != "single"
        val data = Workload(bars)
        val ordinary = script(bars, false)
        val multiframe = if (withMtf) script(bars, true) else ordinary
        val workers = List(chartCount) {
            if (withMtf) listOf(Worker(ordinary, false), Worker(multiframe, true)) else listOf(Worker(ordinary, false))
        }.flatten()
        var history = data.main
        var revisionNumber = 0L
        val clock = data.main.last().timeMs
        fun one(index: Int) {
            if (name == "repair" && index in listOf(warmup + 2_000, warmup + 6_000)) {
                val changed = if (index < warmup + 6_000) 7 else 17
                history = history.mapIndexed { i, bar -> if (i == changed) bar.copy(volume = bar.volume!! + 1) else bar }
                revisionNumber++
            }
            val change = (index % 13 - 6) * 25L
            val main = tick(history, change)
            val peer = if (withMtf) tick(data.peer, 3 * change) else data.peer
            workers.forEach { it.update(main, peer, clock + index + 1, revisionNumber) }
        }
        repeat(warmup, ::one)
        val rebuildsBefore = workers.sumOf(Worker::rebuilds)
        val barsBefore = workers.sumOf { it.meter.chartBars }
        val targetBefore = workers.sumOf { it.meter.targetBars }
        val checkpointBefore = workers.sumOf { it.meter.checkpoints }
        val allocatedBefore = allocated()
        val gc0 = gcCount()
        val gcTime0 = gcTime()
        val latency = LongArray(sampleCount)
        val allStart = System.nanoTime()
        repeat(sampleCount) { i ->
            val start = System.nanoTime()
            one(warmup + i)
            latency[i] = System.nanoTime() - start
        }
        val elapsed = System.nanoTime() - allStart
        val allocation = allocated().let { if (it < 0L) -1L else it - allocatedBefore }
        val collections = gcCount() - gc0
        val gcMs = gcTime() - gcTime0
        val rebuilds = workers.sumOf(Worker::rebuilds) - rebuildsBefore
        if (name == "repair") check(rebuilds == workers.size * revisionNumber) else check(rebuilds == 0L)
        File(output.path + ".csv").bufferedWriter().use { csv ->
            csv.appendLine("sample,elapsed_ns")
            latency.forEachIndexed { index, value -> csv.appendLine("${index + 1},$value") }
        }
        val ordered = latency.sorted()
        output.writeText(buildJsonObject {
            put("source_revision", revision)
            put("scenario", name)
            put("bars", bars)
            put("seed", seed)
            put("warmup", warmup)
            put("samples", sampleCount)
            put("p50_ns", percentile(ordered, .50))
            put("p90_ns", percentile(ordered, .90))
            put("p95_ns", percentile(ordered, .95))
            put("p99_ns", percentile(ordered, .99))
            put("maximum_ns", ordered.last())
            put("ticks_per_second", sampleCount * 1e9 / elapsed)
            put("allocated_bytes", allocation)
            put("gc_count", collections)
            put("gc_ms", gcMs)
            put("chart_count", chartCount)
            put("runtimes", workers.size)
            put("mtf_caches", workers.count(Worker::mtf))
            put("chart_bars", workers.sumOf { it.meter.chartBars } - barsBefore)
            put("target_bars", workers.sumOf { it.meter.targetBars } - targetBefore)
            put("checkpoint_events", workers.sumOf { it.meter.checkpoints } - checkpointBefore)
            put("checkpoint_bytes", workers.sumOf { it.cache.checkpointBytes })
            put("history_revisions", revisionNumber)
            put("full_rebuilds", rebuilds)
            put("java", System.getProperty("java.version"))
            put("processors", Runtime.getRuntime().availableProcessors())
            put("heap_cap", Runtime.getRuntime().maxMemory())
        }.toString() + "\n")
    }

    private fun soak(revision: String, seconds: Long, output: File) {
        require(seconds > 0L)
        val ordinary = script(5_000, false)
        val multiframe = script(5_000, true)
        var data = Workload(5_000)
        var workers = List(4) { Worker(if (it % 2 == 0) ordinary else multiframe, it % 2 == 1) }.toMutableList()
        val collected = ArrayDeque<WeakReference<Worker>>()
        val started = System.nanoTime()
        var measuredAt = -60L
        var ticks = 0L
        var topologyChanges = 0L
        var replayCycles = 0L
        var revisions = 0L
        var ledgerRecords = 0
        var seenBytes = 0L
        val snapshotDirectory = File(output.parentFile, "soak-disk").toPath()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000_000L
        output.bufferedWriter().use { csv ->
            csv.appendLine("source_revision,elapsed_seconds,ticks,runtimes,mtf_caches,checkpoint_bytes,post_gc_heap_bytes,released_alive,topology_changes,replay_cycles,history_revisions,roll_records")
            while (elapsed() < seconds) {
                val time = elapsed()
                if (ticks > 0 && ticks % 100 == 0L) {
                    val index = (topologyChanges % workers.size).toInt()
                    collected.addLast(WeakReference(workers[index]))
                    if (collected.size > 128) collected.removeFirst()
                    val mtf = index % 2 == 1
                    workers[index] = Worker(if (mtf) multiframe else ordinary, mtf)
                    topologyChanges++
                }
                if (ticks > 0 && ticks % 450 == 0L) {
                    data = Workload(5_000, (revisions % 120).toInt() + 1)
                    revisions++
                    ledgerRecords = runBlocking { NativeRecoveryProbe.exercise(snapshotDirectory, revisions) }
                    val replay = Worker(multiframe, true)
                    replay.update(data.main.dropLast(10), data.peer.dropLast(2), data.main[data.main.lastIndex - 10].timeMs + 1,
                        revisions, replay = true)
                    replay.cache.clear()
                    collected.addLast(WeakReference(replay))
                    if (collected.size > 128) collected.removeFirst()
                    replayCycles++
                }
                val at = data.main.last().timeMs + ticks % 50_000 + 1
                val delta = 25 * (ticks % 13 - 6)
                val main = tick(data.main, delta)
                val peer = tick(data.peer, 3 * delta)
                workers.forEach { it.update(main, peer, at, revisions) }
                ticks++
                if (time - measuredAt >= 60) {
                    measuredAt = time
                    System.gc()
                    Thread.sleep(100)
                    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
                    seenBytes = workers.sumOf { it.cache.checkpointBytes }
                    csv.appendLine("$revision,$time,$ticks,${workers.size},${workers.count(Worker::mtf)},$seenBytes,$heap," +
                        "${collected.count { it.get() != null }},$topologyChanges,$replayCycles,$revisions,$ledgerRecords")
                    csv.flush()
                }
                Thread.sleep(30)
            }
            workers.forEach { it.cache.clear(); collected.addLast(WeakReference(it)) }
            workers.clear()
            System.gc()
            Thread.sleep(200)
            val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
            csv.appendLine("$revision,${elapsed()},$ticks,0,0,0,$heap,${collected.count { it.get() != null }}," +
                "$topologyChanges,$replayCycles,$revisions,$ledgerRecords")
            csv.flush()
        }
        check(ticks > 0 && seenBytes >= 0)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "bench" -> bench(args[1], args[2], args[3].toInt(), File(args[4]))
            "soak" -> soak(args[1], args[2].toLong(), File(args[3]))
            else -> error("Use bench <sha> <single|smt|dual|four|repair> <bars> <json> or soak <sha> <seconds> <csv>")
        }
    }
}
