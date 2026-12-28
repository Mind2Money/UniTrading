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
        require(args.size in 3..4) { "<script> <replay-data> <regular|moving> [repetitions]" }
        val moving = when (args[2]) {
            "moving" -> true
            "regular" -> false
            else -> error("Expected regular or moving")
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
        println("mode,rep,tick,nanos,allocated,chartBars,targetBars,sha256")
        repeat(args.getOrNull(3)?.toInt() ?: 5) { rep ->
            val cache = PineTargetCache.forChart(false)
            val session = PineRealtimeSession(script, instrument, Timeframe.M5, 0xff303030.toInt(), -1, emptyMap())
            for (i in 0..ticks) {
                val last = chart.last()
                val price = last.close + 25L * (i % 7)
                val bars = if (i == 0) chart else chart.dropLast(1) + last.copy(close = price, high = maxOf(last.high, price))
                val rows = if (!moving || i == 0) feeds else feeds.mapValues { (tf, data) ->
                    if (tf.seconds in 301 until 86400) revise(data, price) else data
                }
                val metrics = PineExecutionMetrics()
                val context = PineSecurityContext(rows, electronic = true,
                    crossFeeds = mapOf((pineSessionFeedKey(instrument.symbol, false) to Timeframe.M5) to feeds.getValue(Timeframe.M5)),
                    asOf = last.timeMs + Timeframe.M5.millis / 2 + i * 100L, targetCache = cache)
                context.executionMetrics = metrics
                val before = pineAllocatedBytes()
                val start = System.nanoTime()
                val result = checkNotNull(session.update(bars, true, i == ticks, context))
                val nanos = System.nanoTime() - start
                val bytes = before?.let { pineAllocatedBytes()?.minus(it) }
                println("${args[2]},$rep,$i,$nanos,${bytes ?: ""},${metrics.chartBars},${metrics.targetBars},${digest(result)}")
            }
        }
    }

    private fun revise(rows: List<Candle>, price: Long): List<Candle> {
        val last = rows.last()
        return rows.dropLast(1) + last.copy(close = price, high = maxOf(price, last.high), low = minOf(price, last.low))
    }

    private fun digest(result: PineResult): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: Any?) {
            hash.update(value.toString().toByteArray())
            hash.update(0)
        }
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
