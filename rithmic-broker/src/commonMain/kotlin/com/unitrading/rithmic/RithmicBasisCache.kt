package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only seconds have their own recovery cache. A chart and its prefix read exactly
 * the same verified M1 ledger, with no overlay from the legacy basis file. */
internal class RithmicBasisCache(
    store: CandleCacheStore?, identity: String, capacity: Int,
    private val charts: CandleCache,
    private val checks: RithmicCloseChecks = RithmicCloseChecks(store, identity, capacity),
) {
    private val seconds = CandleCache(store, "rithmic-basis-v1-$identity", 3_600)
    private val writes = Mutex()

    suspend fun remember(contract: String, frame: Timeframe, rows: List<Candle>, at: Long) {
        if (rows.isEmpty() || contract.startsWith("@")) return
        val step = frame.millis
        if (rows.any { it.timeMs % step != 0L || it.timeMs > at - step }) return
        val key = contract to frame
        try {
            writes.withLock {
                if (frame == ONE_SECOND) seconds.saveRange(key, rows,
                    CandleHistorySpan(rows.first().timeMs, rows.last().timeMs + step), at)
                else {
                    // Recovery is fill-only. Only the broker may replace an existing minute.
                    require(frame == Timeframe.M1)
                    val previous = checks.inspect(key, at).rows.mapTo(mutableSetOf()) { it.timeMs }
                    val delta = rows.filter { it.sane() && it.timeMs !in previous }.associate {
                        it.timeMs to CheckedClose(it, it, at, CloseSource.HISTORY, cacheRevision())
                    }
                    checks.pages.write(key, RithmicCloseChecks.Update(delta.keys, delta, emptyList(), emptyList()))
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Never block a live chart on the disk. */ }
    }

    suspend fun read(key: ReviewKey, at: Long, chart: List<Candle>? = null): List<Candle> {
        if (key.second == Timeframe.M1) return chart ?: checks.inspect(key, at).rows
        require(key.second == ONE_SECOND)
        val rows = chart ?: charts.history(key, at).candles
        val small = if (key.first.startsWith("@")) emptyList() else seconds.history(key, at).candles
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
