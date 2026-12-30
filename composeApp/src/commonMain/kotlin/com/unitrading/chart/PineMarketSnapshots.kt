package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.chart.pine.PineBarSnapshot
import com.unitrading.chart.pine.PineWarmBars
import com.unitrading.chart.pine.pineReplaySample
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Feed-scoped read-only inputs. Chart owners call prepare on the UI thread. The bounded
 * identity cache contains no script, settings, execution context or broker subscription.
 */
internal class PineMarketSnapshots {
    private val snapshots = ArrayDeque<PineBarSnapshot>()
    private var totalRows = 0

    private fun snapshot(raw: List<Candle>, previous: List<Candle>?): List<Candle> {
        if (raw.isEmpty() || raw is PineBarSnapshot) return raw
        if (previous is PineBarSnapshot && previous.wraps(raw)) return previous
        snapshots.lastOrNull { it.wraps(raw) }?.let { return it }
        val view = PineBarSnapshot(raw, previous as? PineBarSnapshot)
        snapshots.addLast(view)
        totalRows += view.size
        while (snapshots.size > 24 || totalRows > 160_000) totalRows -= snapshots.removeFirst().size
        return view
    }

    private fun <K> batch(raw: Map<K, List<Candle>>, previous: Map<K, List<Candle>>?): Map<K, List<Candle>> {
        if (raw.isEmpty()) return raw
        if (previous != null && raw.size == previous.size && raw.all { (key, list) ->
                val old = previous[key]
                old === list || old is PineBarSnapshot && old.wraps(list)
            }) return previous
        return raw.mapValues { (key, list) -> snapshot(list, previous?.get(key)) }
    }

    fun prepare(input: ChartPineInput, previous: ChartPineInput?): ChartPineInput = input.copy(
        bars = snapshot(input.bars, previous?.bars),
        feeds = batch(input.feeds, previous?.feeds),
        crossFeeds = batch(input.crossFeeds, previous?.crossFeeds),
    )

    // Warm-up joins happen off the UI thread. Reuse one view per feed publication and limit.
    private class Joined(val bars: List<Candle>, val warmup: List<Candle>, val limit: Int, val result: PineBarSnapshot)
    private val joined = ArrayDeque<Joined>()
    private val lock = Mutex()

    suspend fun history(input: ChartPineInput, limit: Int): List<Candle> {
        val bars = input.bars
        val warmup = input.warmup
        if (warmup.isEmpty() || bars.size >= limit || bars.isEmpty()) return pineReplaySample(bars, limit)
        return lock.withLock {
            val previous = joined.lastOrNull { it.warmup === warmup && it.limit == limit }
            if (previous?.bars === bars) return@withLock previous.result
            val combined = pineChartWarmupSample(bars, warmup, limit)
            if (combined === bars) return@withLock bars
            val snapshot = PineBarSnapshot(combined, previous?.result)
            joined.addLast(Joined(bars, warmup, limit, snapshot))
            if (joined.size > 8) joined.removeFirst()
            snapshot
        }
    }
}

/** The warm-up loader has sorted and deduplicated its result. The displayed feed wins overlaps. */
internal fun pineChartWarmupSample(candles: List<Candle>, warmup: List<Candle>, limit: Int): List<Candle> {
    if (candles.isEmpty() || candles.size >= limit || warmup.isEmpty()) return pineReplaySample(candles, limit)
    val at = warmup.binarySearchBy(candles.first().timeMs) { it.timeMs }
    val end = if (at < 0) -at - 1 else at
    if (end == 0) return candles
    return PineWarmBars(warmup.subList(maxOf(0, end - (limit - candles.size)), end), candles)
}
