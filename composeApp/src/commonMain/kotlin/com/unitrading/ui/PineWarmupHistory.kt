package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import com.unitrading.broker.Candle
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.Timeframe
import com.unitrading.broker.NativeChartDemand
import com.unitrading.broker.NativeContinuousMarket
import com.unitrading.broker.NATIVE_HISTORY_PAGE_BARS
import com.unitrading.broker.HistoricalRangeStatus
import com.unitrading.broker.mergeCandleHistory
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.chart.chartSessionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PineWarmupCache {
    data class Range(val source: Any, val symbol: String, val timeframe: Timeframe, val regular: Boolean, val start: Long, val end: Long)

    private var last: Pair<Range, List<Candle>>? = null

    fun get(range: Range): List<Candle>? = last?.takeIf { it.first == range }?.second
    fun set(range: Range, bars: List<Candle>) { last = range to bars }
    fun clear() { last = null }
}

/** Warm-up bars belong to the indicator calculation, so the user can keep the same chart and replay window. */
@Composable
internal fun rememberPineWarmup(
    historySource: Any?, symbol: String, timeframe: Timeframe, regular: Boolean, limit: Int, visible: List<Candle>,
    cache: PineWarmupCache? = null,
    load: suspend (Timeframe, Long, Long) -> HistoricalRangeResult,
): List<Candle> {
    if (historySource == null || limit <= visible.size || visible.isEmpty()) return emptyList()
    val day = Timeframe.D1.millis
    val first = visible.first().timeMs
    // Whole-day boundaries keep the history request stable while the recent window moves.
    val until = (first / day + 1) * day
    val padding = if (timeframe.isSeconds) 0L else 7 * day
    val start = (until - limit * timeframe.millis - padding).coerceAtLeast(0) / day * day
    val range = PineWarmupCache.Range(historySource, symbol, timeframe, regular, start, until)
    val latestLoad by rememberUpdatedState(load)
    return key(range, cache) {
        produceState(cache?.get(range).orEmpty()) {
            if (cache?.get(range) != null) return@produceState
            val source = chartSessionSource(symbol, timeframe, regular)
            try {
                val raw = latestLoad(source, start, until).candles
                value = withContext(Dispatchers.Default) {
                    val ordered = raw.sortedBy(Candle::timeMs).distinctBy(Candle::timeMs)
                    if (regular && timeframe.seconds <= Timeframe.DAY)
                        aggregateRegularMinutes(symbol, timeframe, ordered, start) else ordered
                }
                if (value.isNotEmpty()) cache?.set(range, value)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The indicator can still use all history already loaded on its chart.
            }
        }.value
    }
}

/** Extra history is driven by the indicator's bounded lookback and has a separate request budget. */
internal suspend fun NativeContinuousMarket.fetchNativePineWarmup(symbol: String, frame: Timeframe, from: Long,
    until: Long, needed: Int): HistoricalRangeResult {
    if (needed <= 0) return HistoricalRangeResult(emptyList())
    var cursor = until
    var rows = emptyList<Candle>()
    var basis: com.unitrading.broker.NativeHistoryPriceBasis? = null
    var latest = HistoricalRangeResult(emptyList())
    val windows = (needed.coerceAtMost(32_768) + NATIVE_HISTORY_PAGE_BARS - 1) / NATIVE_HISTORY_PAGE_BARS + 2
    repeat(windows) {
        if (rows.size >= needed || cursor <= from) return latest.copy(candles = rows.takeLast(needed))
        latest = nativeChartPage(symbol, frame, from, cursor, NativeChartDemand.PINE_WARMUP, needed - rows.size)
        val returned = latest.nativeVersion?.priceBasis()
        if (basis != null && returned != basis) return latest.copy(candles = emptyList())
        basis = returned
        if (latest.missingCoverage.isNotEmpty() && latest.connectedCoverage?.end != cursor)
            return latest.copy(candles = rows.takeLast(needed))
        rows = mergeCandleHistory(latest.candles, rows)
        val next = latest.nextBefore
        if (next == null || next >= cursor || latest.status == HistoricalRangeStatus.SOURCE_LIMIT ||
            latest.status == HistoricalRangeStatus.RETRY) return latest.copy(candles = rows.takeLast(needed))
        cursor = next
    }
    return latest.copy(candles = rows.takeLast(needed))
}
