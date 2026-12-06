package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import com.unitrading.broker.Candle
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.chart.chartSessionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Warm-up bars belong to the indicator calculation, so the user can keep the same chart and replay window. */
@Composable
internal fun rememberPineWarmup(
    historySource: Any?, symbol: String, timeframe: Timeframe, regular: Boolean, limit: Int, visible: List<Candle>,
    load: suspend (Timeframe, Long, Long) -> HistoricalRangeResult,
): List<Candle> {
    if (historySource == null || limit <= visible.size || visible.isEmpty()) return emptyList()
    val day = Timeframe.D1.millis
    val first = visible.first().timeMs
    // Whole-day boundaries keep the history request stable while the recent window moves.
    val until = (first / day + 1) * day
    val padding = if (timeframe.isSeconds) 0L else 7 * day
    val start = (until - limit * timeframe.millis - padding).coerceAtLeast(0) / day * day
    val latestLoad by rememberUpdatedState(load)
    return key(historySource, symbol, timeframe, regular, start, until) {
        produceState(emptyList<Candle>()) {
            val source = chartSessionSource(symbol, timeframe, regular)
            try {
                val raw = latestLoad(source, start, until).candles
                value = withContext(Dispatchers.Default) {
                    val ordered = raw.sortedBy(Candle::timeMs).distinctBy(Candle::timeMs)
                    if (regular && timeframe.seconds <= Timeframe.DAY)
                        aggregateRegularMinutes(symbol, timeframe, ordered, start) else ordered
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The indicator can still use all history already loaded on its chart.
            }
        }.value
    }
}
