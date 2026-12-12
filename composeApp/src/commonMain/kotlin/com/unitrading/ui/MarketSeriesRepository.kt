package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.Timeframe

internal data class ChartHistoryIdentity(val feed: BrokerPlugin, val symbol: String, val timeframe: Timeframe,
    val regular: Boolean, val resetRevision: Long, val mode: NativeFuturesMode? = null)

/** Lives with the market screen/feed. Leases belong to loaders; verified coverage and prices belong to the series. */
internal class MarketSeriesRepository(private val maxSeries: Int = 32, private val maxBars: Int = 240_000) {
    private val entries = linkedMapOf<ChartHistoryIdentity, Series>()

    internal class Series(private val prune: () -> Unit = {}) {
        var older by mutableStateOf(emptyList<Candle>())
        var recent by mutableStateOf(emptyList<Candle>())
        var version by mutableStateOf<NativeHistoryVersion?>(null)
        var warning by mutableStateOf<String?>(null)
        var coverage = emptyList<CandleHistorySpan>()
        var missing = emptyList<CandleHistorySpan>()
        var viewport by mutableStateOf(emptyList<Candle>())
        var viewportCoverage: CandleHistorySpan? = null
        var cursor: Long? = null
        var sourceStart: Long? = null
        var updatedAt: Long? = null
        var leases = 0
            private set

        fun activate() { leases++ }
        fun release() { leases = (leases - 1).coerceAtLeast(0); prune() }
        fun changed() { prune() }
    }

    fun series(key: ChartHistoryIdentity): Series {
        val current = entries.remove(key)
        return (current ?: Series(::trim)).also { entries[key] = it }
    }

    fun invalidate(feed: BrokerPlugin, symbol: String, currentReset: Long) {
        entries.keys.removeAll { it.feed === feed && it.symbol == symbol && it.resetRevision != currentReset }
    }

    private fun trim() {
        var retained = entries.values.sumOf { it.older.size + it.recent.size + it.viewport.size }
        val candidates = entries.iterator()
        while ((retained > maxBars || entries.size > maxSeries) && candidates.hasNext()) {
            val next = candidates.next().value
            if (next.leases > 0) continue
            retained -= next.older.size + next.recent.size + next.viewport.size
            candidates.remove()
        }
    }
}
