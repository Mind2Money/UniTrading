package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only an EOH on the original subscription can prove an overlap. For a short
 * seconds gap require every native bar from the saved anchor through the current
 * interval. A hole, duplicate, stale snapshot or live tick cannot satisfy it. */
internal class NativeChartTail(private val anchor: Long, private val step: Long, val count: Int) {
    val ready = CompletableDeferred<Boolean>()
    private val snapshot = mutableListOf<Candle>()

    fun record(bars: List<Candle>, valid: Boolean, historical: Boolean, eoh: Boolean): List<Candle>? {
        if (ready.isCompleted) return null
        if (!valid || historical && bars.size > count - snapshot.size) {
            ready.complete(false)
            return null
        }
        if (historical) snapshot.addAll(bars)
        if (!eoh) return null
        snapshot.sortBy { it.timeMs }
        val matches = snapshot.size == count && snapshot.indices.all { snapshot[it].timeMs == anchor + step * it }
        ready.complete(matches)
        return snapshot.takeIf { matches }
    }
}

/** Only authenticated, native, closed spans count. Never infer coverage from two timestamps. */
internal suspend fun readPineHistory(
    cache: CandleCache, series: Pair<String, Timeframe>, from: Long, until: Long, time: Long,
    warning: String?, current: suspend () -> Unit,
    fetch: suspend (Long, Long) -> HistoricalRangeResult,
): HistoricalRangeResult {
    val saved = cache.history(series, time)
    current()
    // Range limits are exclusive. Stop at the native open of the first still-forming
    // bar rather than cutting through a closed bar at an arbitrary wall-clock offset.
    val firstMutable = time - series.second.millis + 1
    val closed = minOf(until, saved.candles.getOrNull(lowerBound(saved.candles, firstMutable))?.timeMs ?: time)
    val gaps = mutableListOf<CandleHistorySpan>()
    val output = ArrayList<Candle>()
    var cursor = from
    val spans = saved.coverage.sortedBy { it.start }
    for (span in spans) {
        val start = maxOf(cursor, span.start)
        val end = minOf(closed, span.end)
        if (end <= start) continue
        val a = lowerBound(saved.candles, start)
        val b = lowerBound(saved.candles, end)
        if (a == b) continue
        if (start > cursor) gaps.add(CandleHistorySpan(cursor, start))
        output.addAll(saved.candles.subList(a, b))
        cursor = end
    }
    if (cursor < until) gaps.add(CandleHistorySpan(cursor, until))
    ApiDiagnostics.cache(HistoryLookup.DISK, output.isNotEmpty())
    if (gaps.isEmpty()) return HistoricalRangeResult(output, warning, true, HistoricalRequestStatistics(0, 0))
    // Sequential native pages share the normal scheduler. Do not refetch covered islands.
    val fetched = ArrayList<Candle>()
    var requests = 0
    var largest = 0
    for (gap in gaps) {
        current()
        val response = fetch(gap.start, gap.end)
        current()
        check(response.cacheable) { "指标历史完整性未确认" }
        response.requestStatistics?.let {
            requests += it.requests
            largest = maxOf(largest, it.largestReply)
        }
        fetched.addAll(response.candles)
        val split = lowerBound(response.candles, firstMutable)
        val confirmed = response.candles.subList(0, split)
        val end = minOf(gap.end, response.candles.getOrNull(split)?.timeMs
            ?: maxOf(firstMutable, (confirmed.lastOrNull()?.timeMs ?: 0L) + series.second.millis))
        if (confirmed.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            try {
                cache.saveRange(series, confirmed, CandleHistorySpan(gap.start, end), time)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A disk error cannot invalidate an otherwise complete broker response.
            }
        }
    }
    return HistoricalRangeResult(mergeCandleHistory(output, fetched), warning, true, HistoricalRequestStatistics(requests, largest))
}
