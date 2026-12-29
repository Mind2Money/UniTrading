package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import kotlinx.coroutines.sync.Mutex

/**
 * Bounded, best-effort sharing between independent workers. Only a calendar reduction
 * or an explicit built-in numeric projection may enter this cache. No scripts, chart
 * jobs, mutable Pine objects, intrabar state or replay data are retained.
 */
internal object PineSharedTargets {
    private const val LIMIT = 12L * 1024 * 1024
    private data class Key(val instrument: Instrument, val resolution: PineResolution,
        val regular: Boolean, val electronic: Boolean, val projection: String?)
    private class Entry(val key: Key, val source: List<Candle>, val bars: List<Candle>,
        val series: PineTargetSeries, val size: Long)
    private val lock = Mutex()
    private val entries = ArrayDeque<Entry>()
    private var bytes = 0L

    private fun get(key: Key, candles: List<Candle>, metrics: PineExecutionMetrics?): Entry? {
        if (!lock.tryLock()) return null
        // Never hold the lock while comparing thousands of rows or executing Pine.
        val candidate = try { entries.lastOrNull { it.key == key } } finally { lock.unlock() }
        if (candidate == null || candles.size != candidate.source.size ||
            !pineSamePrefix(candidate.source, candles, candles.size)) return null
        metrics?.let { it.sharedHits++ }
        return candidate
    }

    private fun put(entry: Entry) {
        if (entry.size > LIMIT || !lock.tryLock()) return
        try {
            val previous = entries.indexOfFirst { it.key == entry.key }
            if (previous >= 0) bytes -= entries.removeAt(previous).size
            while (entries.size >= 32 || bytes + entry.size > LIMIT) bytes -= entries.removeFirst().size
            entries.addLast(entry)
            bytes += entry.size
        } finally { lock.unlock() }
    }

    fun calendar(instrument: Instrument, resolution: PineResolution, regular: Boolean, electronic: Boolean,
        candles: List<Candle>, metrics: PineExecutionMetrics?, build: () -> List<PineCalendarBar>,
    ): Pair<List<Candle>, List<PineSecurityWindow>> {
        val key = Key(instrument, resolution, regular, electronic, null)
        get(key, candles, metrics)?.let { return it.bars to it.series.first }
        val rows = build()
        val bars = rows.map { it.candle }
        val windows = rows.map { it.window }
        val size = 1024L + candles.size * 112L + bars.size * 176L
        if (size <= LIMIT) put(Entry(key, candles.toList(), bars, windows to emptyList(), size))
        return bars to windows
    }

    fun projection(instrument: Instrument, resolution: PineResolution, regular: Boolean, electronic: Boolean,
        candles: List<Candle>, column: String, metrics: PineExecutionMetrics?, build: () -> PineTargetEvaluation,
    ): PineTargetEvaluation {
        val key = Key(instrument, resolution, regular, electronic, column)
        get(key, candles, metrics)?.let { return PineTargetEvaluation(it.series) }
        val result = build()
        val size = 1024L + candles.size * 224L
        if (size <= LIMIT) put(Entry(key, candles.toList(), emptyList(),
            result.series.first.toList() to result.series.second.toList(), size))
        return result
    }
}
