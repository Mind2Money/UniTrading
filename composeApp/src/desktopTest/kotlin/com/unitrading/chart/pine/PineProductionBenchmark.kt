package com.unitrading.chart.pine

import com.sun.management.ThreadMXBean
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.ref.Reference
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil
import kotlin.random.Random

internal object PineProductionBenchmark {
    private const val seed = 3603
    private const val warmup = 3
    private const val samples = 64
    private val minute = Timeframe.M1
    private val target = Timeframe.M5
    private val instrument = Instrument("BENCH", "Benchmark", "Stock", 2, tickValueMicrosPerLot = 1)
    private val peer = instrument.copy(symbol = "PEER")
    private val allocator = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
        ?.also { it.isThreadAllocatedMemoryEnabled = true }
    private val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }

    private fun source(bars: Int, retained: Boolean = true) = """
        //@version=6
        indicator("Production benchmark", calc_bars_count=$bars, max_lines_count=32, overlay=true)
        sample() =>
            ${if (retained) "varip" else "var"} int ticks = 0
            if barstate.isnew
                ticks := 0
            ticks += 1
            ta.ema(close, 16) + ticks * 0.00000001
        peer = request.security("PEER", "5", sample())
        value = ta.sma(close, 12) + peer
        var array<line> marks = array.new<line>()
        if bar_index % 250 == 0
            marks.push(line.new(bar_index, close, bar_index + 1, close))
            if marks.size() > 16
                line.delete(marks.shift())
        plot(value)
    """.trimIndent()

    private class Market(val bars: List<Candle>, val feed: List<Candle>) {
        val now = bars.last().timeMs + minute.millis / 2
        fun context(cache: PineTargetCache, revised: List<Candle> = feed, meter: Any? = null, offset: Long = 0): PineSecurityContext =
            PineSecurityContext(emptyMap(), asOf = now + offset, instruments = listOf(peer),
                crossFeeds = mapOf((peer.symbol to target) to revised), targetCache = cache).also {
                if (meter != null) it.javaClass.getDeclaredField("executionMetrics").apply { isAccessible = true }.set(it, meter)
            }
    }

    private fun market(count: Int): Market {
        val random = Random(seed)
        var price = 550_000L
        val bars = List(count) { index ->
            val open = price
            price += random.nextInt(-4, 5) * 25L
            Candle(index * minute.millis, open, maxOf(open, price) + 25, minOf(open, price) - 25, price,
                random.nextLong(1, 400))
        }
        val feed = bars.chunked(5).map { group ->
            Candle(group.first().timeMs, group.first().open + 900_000, group.maxOf { it.high } + 900_000,
                group.minOf { it.low } + 900_000, group.last().close + 900_000, group.sumOf { it.volume ?: 0 })
        }
        return Market(bars, feed)
    }

    private fun revise(values: List<Candle>, amount: Long): List<Candle> = object : AbstractList<Candle>() {
        override val size: Int get() = values.size
        private val updated = values.last().let { last ->
            val price = last.close + amount
            last.copy(close = price, high = maxOf(price, last.high), low = minOf(price, last.low))
        }
        override fun get(index: Int): Candle = if (index == lastIndex) updated else values[index]
    }

    private fun newMeter(): Any? = runCatching { Class.forName("com.unitrading.chart.pine.PineExecutionMetrics").getDeclaredConstructor().newInstance() }.getOrNull()
    private fun counter(owner: Any?, key: String): Long? = owner?.let {
        runCatching { it.javaClass.getDeclaredField(key).apply { isAccessible = true }.getLong(it) }.getOrNull()
    }

    private fun gcCount() = ManagementFactory.getGarbageCollectorMXBeans().sumOf { maxOf(0, it.collectionCount) }
    private fun gcTime() = ManagementFactory.getGarbageCollectorMXBeans().sumOf { maxOf(0, it.collectionTime) }
    private fun usedHeap() = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used

    private fun sample(count: Int, action: (Int) -> Unit) = buildJsonObject {
        val latencies = LongArray(count)
        val thread = Thread.currentThread().threadId()
        heapPools.forEach { it.resetPeakUsage() }
        val allocated = allocator?.getThreadAllocatedBytes(thread)
        val gc0 = gcCount()
        val time0 = gcTime()
        for (i in 0 until count) {
            val started = System.nanoTime()
            action(i)
            latencies[i] = System.nanoTime() - started
        }
        latencies.sort()
        fun percentile(fraction: Double) = latencies[(ceil(count * fraction).toInt() - 1).coerceIn(0, count - 1)]
        put("samples", count)
        put("p50_ns", percentile(.50))
        put("p95_ns", percentile(.95))
        put("p99_ns", percentile(.99))
        put("allocated_bytes", allocated?.let { start -> allocator?.getThreadAllocatedBytes(thread)?.minus(start) }?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
        put("sum_heap_pool_peaks_bytes", heapPools.sumOf { it.peakUsage.used })
        put("gc_count", gcCount() - gc0)
        put("gc_time_ms", gcTime() - time0)
    }

    private fun measureRetained(data: Market, script: PineScript): Long {
        val readers = List(8) { PineTargetCache() }
        repeat(2) { System.gc() }
        val before = usedHeap()
        for (cache in readers) check(runPine(script, data.bars, instrument, minute,
            lastBarConfirmed = false, security = data.context(cache)).plots.single().values.last().isFinite())
        repeat(2) { System.gc() }
        val after = usedHeap()
        Reference.reachabilityFence(readers)
        return (after - before) / readers.size
    }

    /** Measure single-row updates separately from the chart renderer and explicit flat-array exports. */
    private fun realtimeCase(name: String, data: Market, lower: Boolean, clockOnly: Boolean, body: String) = buildJsonObject {
        val chart = if (lower) data.feed else data.bars
        val resolution = if (lower) target else minute
        val compiled = compilePine("//@version=6\nindicator(\"Realtime\", overlay=true, calc_bars_count=${chart.size})\n$body")
        val live = PineRealtimeSession(compiled, instrument, resolution, 0, 0, emptyMap())
        val cache = PineTargetCache.forChart(false)
        val metrics = PineExecutionMetrics()
        val feeds = if (lower) mapOf(minute to data.bars) else emptyMap()
        val opened = data.bars.last().timeMs + 1_000L
        fun tick(i: Int) {
            val bars = if (clockOnly) chart else revise(chart, i + 1L)
            val sources = if (lower && !clockOnly) mapOf(minute to revise(data.bars, i + 1L)) else feeds
            val now = opened + if (clockOnly) i * 1_000L else i.toLong()
            val context = PineSecurityContext(sources, asOf = now, targetCache = cache).also { it.executionMetrics = metrics }
            val result = checkNotNull(live.update(bars, true, false, context))
            val values = result.plots.first().samples
            check(values[values.lastIndex].isFinite())
        }
        repeat(12, ::tick)
        val beforeChart = metrics.chartBars
        val beforeTarget = metrics.targetBars
        val beforeHits = cache.hits
        val beforeMisses = cache.misses
        put("case", name)
        put("chart_bars", chart.size)
        put("source_bars", if (lower) data.bars.size else 0)
        // 52 seconds including warm-up, without crossing the next 1-minute boundary.
        put("updates", sample(if (lower) 40 else samples) { tick(it + 12) })
        put("chart_bars_evaluated", metrics.chartBars - beforeChart)
        put("target_bars_evaluated", metrics.targetBars - beforeTarget)
        put("target_cache_hits", cache.hits - beforeHits)
        put("target_cache_misses", cache.misses - beforeMisses)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "pineProductionBenchmark <tested revision> <output JSON>" }
        val report = buildJsonObject {
            put("source_revision", args[0])
            put("seed", seed)
            put("warmup", warmup)
            put("environment", buildJsonObject {
                put("os", System.getProperty("os.name"))
                put("arch", System.getProperty("os.arch"))
                put("jvm", System.getProperty("java.version"))
                put("processors", Runtime.getRuntime().availableProcessors())
                put("max_heap_bytes", Runtime.getRuntime().maxMemory())
                put("arguments", JsonArray(ManagementFactory.getRuntimeMXBean().inputArguments.map(::JsonPrimitive)))
            })
            put("tick_read", "paged_last_sample")
            put("workloads", buildJsonArray {
                for (count in listOf(5000, 10_000, 20_000)) {
                    val data = market(count)
                    val text = source(count)
                    var compiled = compilePine(text)
                    repeat(warmup) {
                        compiled = compilePine(text)
                        runPine(compiled, data.bars, instrument, minute, security = data.context(PineTargetCache()))
                    }
                    val compilation = sample(12) { compiled = compilePine(text) }
                    val first = sample(8) {
                        val live = PineRealtimeSession(compiled, instrument, minute, 0, 0, emptyMap())
                        checkNotNull(live.update(data.bars, true, false, data.context(PineTargetCache())))
                    }
                    val history = sample(8) {
                        check(runPine(compiled, data.bars, instrument, minute,
                            security = data.context(PineTargetCache())).plots.isNotEmpty())
                    }
                    val cache = PineTargetCache()
                    val meter = newMeter()
                    val live = PineRealtimeSession(compiled, instrument, minute, 0, 0, emptyMap())
                    checkNotNull(live.update(data.bars, true, false, data.context(cache, meter = meter)))
                    var drawings = 0
                    var subscriptions = 0
                    val beforeChart = counter(meter, "chartBars")
                    val beforeTarget = counter(meter, "targetBars")
                    val beforeCheckpoints = counter(meter, "checkpoints")
                    val beforeRequests = counter(meter, "targetEvaluations")
                    val beforeHits = counter(cache, "hits")
                    val ticks = sample(samples) { i ->
                        val feed = revise(data.feed, (i + 1) * 25L)
                        val context = data.context(cache, feed, meter, i + 1L)
                        val result = checkNotNull(live.update(revise(data.bars, (i + 1) * 25L), true, false, context))
                        val plot = result.plots.single().samples
                        check(plot[plot.lastIndex].isFinite())
                        drawings = result.drawings.size
                        subscriptions += context.crossRequested.size + context.requested.size
                    }
                    val retained = measureRetained(data, compiled)
                    val seriesAlone = measureRetained(data, compilePine(source(count, retained = false)))
                    add(buildJsonObject {
                        put("input_bars", count)
                        put("compilation", compilation)
                        put("startup", first)
                        put("full_history", history)
                        put("ticks", ticks)
                        fun difference(key: String, owner: Any?, attr: String, before: Long?) =
                            put(key, before?.let { counter(owner, attr)?.minus(it) }?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
                        difference("chart_bars_evaluated", meter, "chartBars", beforeChart)
                        difference("target_bars_evaluated", meter, "targetBars", beforeTarget)
                        difference("checkpoints", meter, "checkpoints", beforeCheckpoints)
                        difference("target_computations", meter, "targetEvaluations", beforeRequests)
                        difference("target_cache_hits", cache, "hits", beforeHits)
                        put("logical_market_subscriptions_seen", subscriptions)
                        put("drawings", drawings)
                        put("estimated_retained_checkpoint_bytes", counter(cache, "checkpointBytes")?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
                        put("retained_heap_per_context_bytes", retained)
                        put("retained_heap_without_ticks_per_context_bytes", seriesAlone)
                        put("retained_heap_increment_per_checkpoint_bytes", retained - seriesAlone)
                    })
                    println("Production benchmark $count bars, $samples ticks")
                }
            })
            put("realtime_cases", buildJsonArray {
                val minutes = market(5_000)
                val body = """
                    [o,h,l,c,v] = request.security_lower_tf("", "1", [open,high,low,close,volume])
                    plot(o.first() + h.max() + l.min() + c.last() + v.sum())
                """.trimIndent()
                add(realtimeCase("lower_ohlcv", minutes, true, false, body))
                add(realtimeCase("lower_ohlcv_clock", minutes, true, true, body))
                val candles = market(20_000)
                val visual = "plot(close)\nplotcandle(open,high,low,close"
                add(realtimeCase("candles", candles, false, false, "$visual)"))
                add(realtimeCase("candles_show_last", candles, false, false, "$visual,show_last=100)"))
            })
        }
        File(args[1]).apply { parentFile?.mkdirs(); writeText("$report\n") }
    }
}
