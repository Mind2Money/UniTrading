package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException

/**
 * A checked close is tied to its exact OHLCV, not just a timestamp. Keep at most
 * one hour (30 M2 bars) alongside the chart, using the same account, clear fences
 * and symbol parser. An absent, changed or legacy chart row never inherits a check.
 * Only the broker lock mutates [recent]. Disk I/O happens outside that lock.
 */
internal class RithmicCloseChecks(store: CandleCacheStore?, identity: String, capacity: Int) {
    private val disk = CandleCache(store, "rithmic-checked-v1-$identity", minOf(capacity, 30))
    private val recent = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()

    suspend fun read(series: Pair<String, Timeframe>, at: Long) =
        if (series.second.composedFromMinutes()) disk.history(series, at).candles else emptyList()

    suspend fun save(series: Pair<String, Timeframe>, rows: List<Candle>, at: Long) {
        if (rows.isEmpty()) return
        try { disk.saveChart(series, rows, at) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* A lost check leads to an extra read, never a guessed confirmation. */ }
    }

    fun record(series: Pair<String, Timeframe>, rows: List<Candle>, restored: Boolean = false) {
        val frame = series.second
        if (rows.isEmpty() || !frame.composedFromMinutes()) return
        val limit = Timeframe.HOUR / frame.seconds
        val old = recent[series].orEmpty()
        val tail = rows.takeLast(limit)
        val merged = if (restored) mergeCandleHistory(tail, old, limit) else mergeCandleHistory(old, tail, limit)
        val from = merged.last().timeMs + frame.millis - Timeframe.H1.millis
        recent[series] = merged.dropWhile { it.timeMs < from }
    }

    fun matching(series: Pair<String, Timeframe>, chart: List<Candle>): List<Candle> =
        recent[series].orEmpty().filter { row -> chart.getOrNull(lowerBound(chart, row.timeMs)) == row }
}

/** Subtract already verified opens. A failed or partial reply leaves its holes eligible. */
internal fun uncheckedWindows(from: Long, until: Long, frame: Timeframe, verified: List<Candle>): List<CandleHistorySpan> {
    val result = mutableListOf<CandleHistorySpan>()
    var start = from
    for (row in verified) {
        if (row.timeMs < start) continue
        if (row.timeMs >= until) break
        if (start < row.timeMs) result.add(CandleHistorySpan(start, row.timeMs))
        start = row.timeMs + frame.millis
    }
    if (start < until) result.add(CandleHistorySpan(start, until))
    return result
}
