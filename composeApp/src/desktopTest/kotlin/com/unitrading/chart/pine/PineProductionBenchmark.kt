package com.unitrading.chart.pine

import com.sun.management.ThreadMXBean
import com.unitrading.DesktopSnapshotStore
import com.unitrading.broker.*
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.ref.Reference
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.time.Instant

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

    private fun nativeStartup(count: Int) = buildJsonObject {
        val raw = market(count).bars
        val product = FuturesProductId("CME", "ES", "America/Chicago")
        val entries = listOf("ESM6" to "2026-06-19", "ESU6" to "2026-09-18", "ESZ6" to "2026-12-18")
        val contracts = entries.mapIndexed { i, (symbol, expiry) ->
            val day = LocalDate.parse(expiry)
            val id = i + 1L
            DatedFuturesContract(product, BrokerFuturesId("local-benchmark", 1, id, id, symbol), day.year,
                day.month.ordinal + 1, day, cmeIndexLastTradeAt(day), 2, 25, 50.0, "USD", true)
        }
        val dates = listOf("2026-06-09", "2026-06-15", "2026-09-14").map(LocalDate::parse)
        val opens = listOf("2026-06-08T22:00:00Z", "2026-06-14T22:00:00Z", "2026-09-13T22:00:00Z")
            .map { Instant.parse(it).toEpochMilliseconds() }
        val borders = (1..2).map { i -> FuturesRollBoundary(contracts[i - 1], contracts[i], opens[i], dates[i],
            LocalDate.parse(if (i == 1) "2026-06-12" else "2026-09-11"), "CME_CALENDAR", "benchmark") }
        val timeline = FuturesTimeline(contracts[0], borders)
        val rows = raw.chunked((count + 2) / 3).mapIndexed { i, batch ->
            val first = batch.first().timeMs
            batch.map { bar -> bar.copy(timeMs = opens[i] + bar.timeMs - first) }
        }
        val close = rows.last().last().timeMs + minute.millis
        val evidence = borders.mapIndexed { i, cut ->
            fun quote(id: BrokerFuturesId, value: Long) = FuturesReferenceQuote(id, cut.referenceDate,
                FuturesReferencePriceType.DAILY_CLOSE, value, "ETH", "benchmark", cut.effectiveAt - 1)
            FuturesRollEvidence(cut, quote(cut.old.broker, 500_000), quote(cut.next.broker, 500_000L + if (i == 0) 5_000 else -2_000))
        }
        val location = Files.createTempDirectory("unitrading-native-benchmark-").toFile()
        try {
            val files = DesktopSnapshotStore(location.toPath())
            val disk = object : CandleCacheStore {
                override suspend fun read(key: String) = files.read(key)
                override suspend fun write(key: String, value: String) = files.write(key, value)
            }
            fun writer() = CandleCache(disk, "benchmark-dated", maxBars = count, provenance = "benchmark", requireExplicitCoverage = true)
            fun restore() = runBlocking {
                val cache = writer()
                val records = FuturesRollLedger(disk, "ledger").snapshot()
                val dated = contracts.flatMapIndexed { i, contract ->
                    cache.history(contract.broker.symbol to minute, close).candles.map { candle ->
                        DatedFuturesBar(contract.broker, candle, dates[i], candle.timeMs + minute.millis, opens[i], "benchmark")
                    }
                }
                check(dated.size == count)
                NativeFuturesHistory(timeline, dated, minute, emptyList(), records)
            }
            put("input_bars", count)
            put("cold_raw_and_ledger_write", sample(6) {
                files.keys().forEach(files::delete)
                runBlocking {
                    val cache = writer()
                    for ((i, contract) in contracts.withIndex()) {
                        val key = contract.broker.symbol to minute
                        check(cache.history(key, close).candles.isEmpty())
                        val batch = rows[i]
                        cache.saveRange(key, batch, CandleHistorySpan(batch.first().timeMs, batch.last().timeMs + minute.millis), close)
                    }
                    FuturesRollLedger(disk, "ledger").commit(evidence, close)
                }
            })
            put("raw_files_bytes", location.listFiles().orEmpty().sumOf { it.length() })
            put("fixture_cold_fetches", contracts.size)
            put("fixture_warm_fetches", 0)
            put("fixture_warm_hits", contracts.size)
            put("warm_raw_and_ledger_read", sample(8) { restore() })
            val saved = restore()
            put("continuous_raw_and_adjusted", sample(12) {
                for (mode in listOf(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED))
                    check(saved.project(minute, mode, close).candles.size == count)
            })
            put("four_hour_projection", sample(12) {
                check(saved.project(Timeframe.ofMinutes(240), NativeFuturesMode.BACK_ADJUSTED, close).candles.isNotEmpty())
            })
            val scripts = listOf(compilePine(source(count)), compilePine("//@version=6\nindicator(\"Other\", calc_bars_count=$count)\nplot(ta.rsi(close, 14))"))
            fun compute(history: NativeFuturesHistory) {
                val chart = history.project(minute, NativeFuturesMode.BACK_ADJUSTED, close).candles
                val feed = history.project(target, NativeFuturesMode.UNADJUSTED, close).candles
                for (chartInstrument in listOf(instrument, peer)) for (script in scripts) {
                    val context = PineSecurityContext(mapOf(target to feed), asOf = close, instruments = listOf(instrument, peer),
                        crossFeeds = mapOf((peer.symbol to target) to feed), targetCache = PineTargetCache())
                    check(runPine(script, chart, chartInstrument, minute, security = context).plots.single().values.isNotEmpty())
                }
            }
            put("warm_start_two_charts_four_indicators", sample(6) { compute(restore()) })
            put("roll_rebuild_two_charts_four_indicators", sample(6) { compute(saved) })
        } finally {
            location.deleteRecursively()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2 || args.size == 3 && args[2] == "continuous-cache") {
            "pineProductionBenchmark <tested revision> <output JSON> [continuous-cache]"
        }
        if (args.size == 3) {
            val report = buildJsonObject {
                put("source_revision", args[0])
                put("seed", seed)
                put("workloads", buildJsonArray { listOf(5000, 10_000, 20_000).forEach { add(nativeStartup(it)) } })
            }
            File(args[1]).apply { parentFile?.mkdirs(); writeText("$report\n") }
            return
        }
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
                        check(result.plots.single().values.last().isFinite())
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
        }
        File(args[1]).apply { parentFile?.mkdirs(); writeText("$report\n") }
    }
}
