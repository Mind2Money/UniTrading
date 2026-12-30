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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class PineWarmupCache {
    data class Range(val source: Any, val symbol: String, val timeframe: Timeframe, val regular: Boolean, val start: Long, val end: Long,
        val custom: ReplaySession? = null)

    // Used by produceState on the UI dispatcher. Background tasks only build immutable lists.
    private val saved = linkedMapOf<Range, List<Candle>>()
    private val loading = mutableMapOf<Range, CompletableDeferred<List<Candle>?>>()

    fun get(range: Range) = saved[range]

    suspend fun loadOnce(range: Range, load: suspend () -> List<Candle>): List<Candle> {
        while (true) {
            saved[range]?.let { return it }
            val pending = loading[range]
            if (pending != null) {
                pending.await()?.let { return it }
                // The tab that owned this request was closed. A remaining tab can take over.
                continue
            }
            val task = CompletableDeferred<List<Candle>?>()
            loading[range] = task
            try {
                val bars = load()
                if (loading[range] === task && bars.isNotEmpty()) {
                    saved[range] = bars
                    while (saved.size > 8 || saved.values.sumOf { it.size } > 160_000)
                        saved.remove(saved.keys.first())
                }
                task.complete(bars)
                return bars
            } catch (failure: Throwable) {
                if (failure !is CancellationException) task.completeExceptionally(failure)
                throw failure
            } finally {
                if (loading[range] === task) loading.remove(range)
                task.complete(null)
            }
        }
    }

    fun clear() {
        saved.clear()
        loading.clear()
    }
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
            suspend fun fetch(): List<Candle> {
                val source = chartSessionSource(symbol, timeframe, regular)
                val raw = latestLoad(source, start, until).candles
                return withContext(Dispatchers.Default) {
                    val ordered = raw.sortedBy(Candle::timeMs).distinctBy(Candle::timeMs)
                    if (regular && timeframe.seconds <= Timeframe.DAY)
                        aggregateChartMinutes(symbol, timeframe, ordered, start, custom) else ordered
                }
            }
            try {
                value = cache?.loadOnce(range, ::fetch) ?: fetch()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The indicator can still use all history already loaded on its chart.
            }
        }.value
    }
}
