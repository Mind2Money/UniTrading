package com.unitrading.chart.pine

import com.unitrading.app.jvmReplayArchive
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.FuturesContractSpec
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import com.unitrading.chart.pineAllocatedBytes
import java.io.File
import java.lang.management.ManagementFactory
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.runBlocking

/** Optional desktop benchmark. Pass a local unmodified script and the portable replay-data directory.
 * The CSV contains timings and digests only. Never print, copy or export the user's source. */
internal object PineLocalReplayBenchmark {
    private val instrument = Instrument("@MNQ", "Micro Nasdaq", "Futures", 2, tickSize = 25L,
        tickValueMicrosPerLot = 500_000L, futures = FuturesContractSpec("MNQ", "CME", 2.0, null))

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        require(args.size in 3..4) { "<script> <replay-data> <regular|moving|close> [repetitions]" }
        val moving = when (args[2]) {
            "moving" -> true
            "regular", "close" -> false
            else -> error("Expected regular, moving or close")
        }
        val count = if (moving) 1000 else 5000
        val ticks = if (moving) 7 else 13
        val archive = jvmReplayArchive(File(args[1]))
        suspend fun load(frame: Timeframe, start: String) = archive.read(instrument.symbol, frame, 2,
            CandleHistorySpan(Instant.parse(start).toEpochMilli(), Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()))
            .history.candles
        val minutes = load(Timeframe.M1, "2025-12-01T00:00:00Z").takeLast(65_000)
        val daily = load(Timeframe.D1, "2021-01-01T00:00:00Z").filter { it.timeMs < minutes.last().timeMs }
        val feeds = listOf(1, 5, 15, 60, 240).associate { size ->
            val frame = Timeframe.ofMinutes(size)
            val bars = if (size == 1) minutes else
                aggregateCmeElectronicBars(minutes, frame, minutes.first().timeMs, emptyList(), null)
            frame to bars.takeLast(5000)
        } + (Timeframe.D1 to daily)
        val chart = feeds.getValue(Timeframe.M5).takeLast(count)
        require(chart.size == count)
        val script = compilePine(File(args[0]).readText())
        val cpu = ManagementFactory.getThreadMXBean().takeIf { it.isCurrentThreadCpuTimeSupported && it.isThreadCpuTimeEnabled }
        val collectors = ManagementFactory.getGarbageCollectorMXBeans()
        println("mode,rep,tick,nanos,allocated,chartBars,targetBars,sha256,phase,cpuNanos,gcCount")
        // Isolate the chart close from a simultaneous replacement of higher-timeframe history.
        // Freeze the secondary feeds at the last completed window before this sequence begins.
        val startIndex = chart.lastIndex - 64
        val fixed = if (args[2] == "close") feeds.mapValues { (frame, rows) ->
            rows.takeWhile { pineSecurityWindow(it, frame, instrument, false, true).end <= chart[startIndex].timeMs }
        } else emptyMap()
        repeat(args.getOrNull(3)?.toInt() ?: 5) { rep ->
            val cache = PineTargetCache.forChart(false)
            val session = PineRealtimeSession(script, instrument, Timeframe.M5, 0xff303030.toInt(), -1, emptyMap())
            fun measure(i: Int, phase: String, bars: List<Candle>, rows: Map<Timeframe, List<Candle>>,
                asOf: Long, confirmed: Boolean) {
                val metrics = PineExecutionMetrics()
                val context = PineSecurityContext(rows, electronic = true,
                    crossFeeds = mapOf((pineSessionFeedKey(instrument.symbol, false) to Timeframe.M5) to rows.getValue(Timeframe.M5)),
                    asOf = asOf, targetCache = cache)
                context.executionMetrics = metrics
                val gc = collectors.sumOf { it.collectionCount }
                val startCpu = cpu?.currentThreadCpuTime
                val before = pineAllocatedBytes()
                val start = System.nanoTime()
                val result = checkNotNull(session.update(bars, true, confirmed, context))
                val nanos = System.nanoTime() - start
                val bytes = before?.let { pineAllocatedBytes()?.minus(it) }
                val elapsedCpu = startCpu?.let { cpu.currentThreadCpuTime - it }
                val collections = collectors.sumOf { it.collectionCount } - gc
                if (phase == "close") check(metrics.chartBars > 0) { "Expected a live close" }
                val hash = digest(result, context)
                println("${args[2]},$rep,$i,$nanos,${bytes ?: ""},${metrics.chartBars},${metrics.targetBars},$hash,$phase,${elapsedCpu ?: ""},$collections")
            }
            if (args[2] == "close") {
                for (i in 0..64) {
                    val index = startIndex + i
                    val bar = chart[index]
                    val end = pineSecurityWindow(bar, Timeframe.M5, instrument, false, true).end
                    val open = bar.copy(high = bar.open, low = bar.open, close = bar.open, volume = null)
                    val prior = chart.subList(0, index)
                    measure(i, if (i == 0) "load" else "append", prior + open, fixed, bar.timeMs, false)
                    val price = if (i % 2 == 0) bar.close else bar.close - 25L
                    measure(i, "tick", prior + bar.copy(low = minOf(bar.low, price), close = price), fixed, end - 1, false)
                    measure(i, "close", chart.subList(0, index + 1), fixed, end, true)
                }
                return@repeat
            }
            for (i in 0..ticks) {
                val last = chart.last()
                val price = last.close + 25L * (i % 7)
                val bars = if (i == 0) chart else chart.dropLast(1) + last.copy(close = price, high = maxOf(last.high, price))
                val rows = if (!moving || i == 0) feeds else feeds.mapValues { (tf, data) ->
                    if (tf.seconds in 301 until 86400) revise(data, price) else data
                }
                val phase = when (i) { 0 -> "load"; ticks -> "close"; else -> "tick" }
                measure(i, phase, bars, rows, last.timeMs + Timeframe.M5.millis / 2 + i * 100L, i == ticks)
            }
        }
    }

    private fun revise(rows: List<Candle>, price: Long): List<Candle> {
        val last = rows.last()
        return rows.dropLast(1) + last.copy(close = price, high = maxOf(price, last.high), low = minOf(price, last.low))
    }

    private fun digest(result: PineResult, context: PineSecurityContext): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: Any?) {
            hash.update(value.toString().toByteArray())
            hash.update(0)
        }
        add(context.requested)
        add(context.crossRequested)
        add(result.levels)
        add(result.logs)
        add(result.visualOrder)
        for (plot in result.candlePlots) {
            add(plot.title)
            add(plot.opens.contentToString())
            add(plot.highs.contentToString())
            add(plot.lows.contentToString())
            add(plot.closes.contentToString())
            add(plot.colors.contentToString())
            add(plot.wickColors.contentToString())
            add(plot.borderColors.contentToString())
        }
        for (fill in result.fills) fill.gradient?.let {
            add(it.top.contentToString())
            add(it.bottom.contentToString())
            add(it.topColors.contentToString())
            add(it.bottomColors.contentToString())
        }
        for (alert in result.alerts) { add(alert.title); add(alert.message) }
        add(result.drawings)
        add(result.marks)
        add(result.priceTables)
        add(result.paneTables)
        add(result.alertCalls)
        add(result.barColors.contentToString())
        add(result.backgrounds.contentToString())
        add(result.priceBackgrounds.contentToString())
        for (plot in result.plots) {
            add(plot.title)
            add(plot.values.contentToString())
            add(plot.colors.contentToString())
        }
        for (fill in result.fills) add(fill.colors.contentToString())
        for (alert in result.alerts) add(alert.values.contentToString())
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
}
