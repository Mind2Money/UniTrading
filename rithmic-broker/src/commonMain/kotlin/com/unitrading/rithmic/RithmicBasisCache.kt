package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Verified small ranges recovered for a forming bar and native M1 closes, keyed by the dated
 * contract. These ranges can be disjoint. They never displace a chart's deep replay checkpoint.
 * Normal one-second and one-minute charts retain their own configured history depth.
 */
internal class RithmicBasisCache(
    store: CandleCacheStore?, identity: String, capacity: Int,
    private val charts: CandleCache,
) {
    private val seconds = CandleCache(store, "rithmic-basis-v1-$identity", 3_600)
    private val minutes = CandleCache(store, "rithmic-basis-v1-$identity", capacity)
    private val writes = Mutex()

    private fun cache(frame: Timeframe) = when (frame) {
        ONE_SECOND -> seconds
        Timeframe.M1 -> minutes
        else -> error("Unsupported basis")
    }

    /** A delayed repair must not overwrite an official close received while the request was in flight. */
    suspend fun remember(contract: String, frame: Timeframe, rows: List<Candle>, at: Long,
                         official: Boolean = false) {
        if (rows.isEmpty() || contract.startsWith("@")) return
        val step = frame.millis
        if (rows.any { it.timeMs % step != 0L || it.timeMs > at - step }) return
        val key = contract to frame
        try {
            writes.withLock {
                val disk = cache(frame)
                val accepted = if (official || frame.isSeconds) rows else {
                    val prior = disk.history(key, at).candles
                    rows.filterNot { row -> prior.binarySearch { it.timeMs.compareTo(row.timeMs) } >= 0 }
                }
                if (accepted.isNotEmpty()) disk.saveRange(key, accepted,
                    CandleHistorySpan(rows.first().timeMs, rows.last().timeMs + step), at)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Disposable disk state must not block live charts. */ }
    }

    /** Load from matching symbols only. Never stitch the current dated contract into alias history. */
    suspend fun read(key: Pair<String, Timeframe>, at: Long, chart: List<Candle>? = null): List<Candle> {
        val rows = chart ?: charts.history(key, at).candles
        val small = if (key.first.startsWith("@")) emptyList() else cache(key.second).history(key, at).candles
        return mergeCandleHistory(rows, small).filter { it.timeMs <= at - key.second.millis }
    }
}

/** Return only the contiguous, fully closed tail. Neither elapsed wall time nor absence of
 * a trade in a lost connection proves that a minute/second was empty. */
internal fun projectedTail(rows: List<Candle>, frame: Timeframe, at: Long, limit: Int): List<Candle> {
    if (rows.isEmpty() || !frame.localIntraday()) return emptyList()
    val step = if (frame.isSeconds) 1_000L else 60_000L
    val width = (frame.millis / step).toInt()
    val result = mutableListOf<Candle>()
    var end = barStart(at, frame)
    var index = lowerBound(rows, end)
    while (index >= width && result.size < limit) {
        val start = end - frame.millis
        index -= width
        var bar = rows[index]
        if (bar.timeMs != start) break
        for (i in 1 until width) {
            val next = rows[index + i]
            if (next.timeMs != start + step * i) return result.asReversed()
            bar = bar.addLater(next)
        }
        result.add(bar)
        end = start
    }
    return result.asReversed()
}

/** A short new island must not hide an older checkpoint. Let the native replay bridge the gap. */
internal fun joinVerifiedTail(cached: List<Candle>, tail: List<Candle>, frame: Timeframe, limit: Int): List<Candle> {
    if (tail.isEmpty()) return cached
    if (cached.isEmpty()) return tail
    if (tail.first().timeMs > cached.last().timeMs + frame.millis) return cached
    // A minute projection may extend a native chart, but must not rewrite its closed bars.
    return if (frame.composedFromMinutes()) mergeCandleHistory(tail, cached, limit)
    else mergeCandleHistory(cached, tail, limit)
}

/** Reuse only the dense prefix starting at this precise boundary. Sparse seconds require
 * a fresh overlap check against the current subscription. */
internal fun verifiedPrefix(rows: List<Candle>, start: Long, end: Long, step: Long): List<Candle> {
    val first = lowerBound(rows, start)
    var i = first
    var t = start
    while (i < rows.size && t < end && rows[i].timeMs == t) { i++; t += step }
    return rows.subList(first, i)
}
