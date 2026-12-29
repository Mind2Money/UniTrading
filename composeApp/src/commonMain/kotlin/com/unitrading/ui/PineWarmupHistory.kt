package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import com.unitrading.broker.Candle
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ReplaySession
import com.unitrading.chart.aggregateChartMinutes
import com.unitrading.chart.chartSessionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PineWarmupCache {
    data class Range(val source: Any, val symbol: String, val timeframe: Timeframe, val regular: Boolean, val start: Long, val end: Long,
        val custom: ReplaySession? = null)

    private var last: Pair<Range, List<Candle>>? = null

    fun get(range: Range): List<Candle>? = last?.takeIf { it.first == range }?.second
    fun set(range: Range, bars: List<Candle>) { last = range to bars }
    fun clear() { last = null }
}

/** Warm-up bars belong to the indicator calculation, so the user can keep the same chart and replay window. */
@Composable
internal fun rememberPineWarmup(
    historySource: Any?, symbol: String, timeframe: Timeframe, regular: Boolean, limit: Int, visible: List<Candle>,
    cache: PineWarmupCache? = null, custom: ReplaySession? = null,
    load: suspend (Timeframe, Long, Long) -> HistoricalRangeResult,
): List<Candle> {
    if (historySource == null || limit <= visible.size || visible.isEmpty()) return emptyList()
    // Weekly RTH already uses the provider's paged regular-day history. Don't start a
    // second unbounded minute download or feed raw minutes to a weekly calculation.
    if (regular && timeframe == Timeframe.W1) return emptyList()
    val day = Timeframe.D1.millis
    val first = visible.first().timeMs
    // Whole-day boundaries keep the history request stable while the recent window moves.
    val until = (first / day + 1) * day
    val padding = if (timeframe.isSeconds) 0L else 7 * day
    val start = (until - limit * timeframe.millis - padding).coerceAtLeast(0) / day * day
    val range = PineWarmupCache.Range(historySource, symbol, timeframe, regular, start, until, custom)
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
                        aggregateChartMinutes(symbol, timeframe, ordered, start, custom) else ordered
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
