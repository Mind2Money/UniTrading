package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.regularChartBucket

/** One target period. The last open candle is display-only. All methods run under the broker lock. */
internal class RegularSeries(private val symbol: String, private val frame: Timeframe, cached: List<Candle>) {
    var closed = cached
        private set
    var display = cached
        private set
    private var stream = emptyList<Candle>()
    private var liveDuringRead: List<Candle>? = null
    private var joined = false
    private var lastMinute = Long.MIN_VALUE

    fun restart() {
        stream = emptyList()
        liveDuringRead = null
        joined = false
        lastMinute = Long.MIN_VALUE
    }

    fun beginBackfill() { liveDuringRead = emptyList() }

    /** Historical chunks replace the verified snapshot. Keep the more recent stream on top. */
    fun backfill(bars: List<Candle>) {
        val revised = liveDuringRead.orEmpty()
        val historicalEnd = bars.lastOrNull()?.timeMs
        closed = if (historicalEnd == null) bars else mergeCandles(bars, revised.takeWhile { it.timeMs <= historicalEnd })
        // A freshly confirmed historical bucket supersedes a streamed snapshot from an
        // earlier subscription. The current forming bucket is always newer than bars.
        bars.lastOrNull()?.let { last -> stream = stream.dropWhile { it.timeMs <= last.timeMs } }
        display = mergeCandles(closed, stream)
    }

    fun caughtUp() {
        joined = true
        liveDuringRead = null
        checkpoint(stream)
    }

    private fun checkpoint(candidates: List<Candle>) {
        if (!joined || candidates.isEmpty()) return
        if (lastMinute == Long.MIN_VALUE) return
        val closedThrough = regularChartBucket(symbol, frame, lastMinute) ?: lastMinute
        val finished = candidates.filter { it.timeMs < closedThrough }
        if (finished.isNotEmpty()) closed = mergeCandles(closed, finished)
    }

    /** [minutes] is the verified, sorted M1 chart including any revisions in [incoming]. */
    fun update(minutes: List<Candle>, incoming: List<Candle>, reseed: Boolean) {
        if (minutes.isEmpty()) return
        lastMinute = minutes.last().timeMs
        val updates = if (reseed) {
            aggregateRegularMinutes(symbol, frame, minutes)
        } else {
            val first = minutes.first().timeMs
            val coveredFrom = first - first % 60_000L
            val buckets = incoming.mapNotNull { regularChartBucket(symbol, frame, it.timeMs) }.distinct()
            buckets.filter { it >= coveredFrom }.flatMap { start ->
                val from = minutes.lowerBound(start)
                val until = minutes.lowerBound(start + frame.millis)
                aggregateRegularMinutes(symbol, frame, minutes.subList(from, until), coveredFrom)
            }
        }
        val previous = stream.lastOrNull()
        if (updates.isNotEmpty()) {
            if (!reseed && liveDuringRead != null) liveDuringRead = mergeCandles(liveDuringRead.orEmpty(), updates)
            stream = mergeCandles(stream, updates)
            display = mergeCandles(display, updates)
        }
        // A later source minute (including an ETH minute after the regular close)
        // seals the prior bucket. Revisions of older minutes rebuild their own buckets.
        if (joined) {
            if (previous != null && regularBucketEnd(previous.timeMs, frame) <= lastMinute)
                checkpoint(listOf(previous))
            checkpoint(updates)
        }
    }
}

private fun List<Candle>.lowerBound(time: Long): Int {
    val index = binarySearchBy(time) { it.timeMs }
    return if (index < 0) -index - 1 else index
}
