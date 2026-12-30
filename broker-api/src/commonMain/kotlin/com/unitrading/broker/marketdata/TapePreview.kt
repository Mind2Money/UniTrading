package com.unitrading.broker.marketdata

import com.unitrading.broker.CmeElectronicSession
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A disconnected chart can still show these prints. Only confirmed intervals may
 * seed the next worker. The rest never becomes an atomic tape or a disk cache. */
internal class TapePreview(
    val key: TradeContract,
    val intervals: List<CmeElectronicSession>,
    val rows: List<TapePrint>,
    val confirmed: List<LongRange>,
    val route: String?,
) {
    // Replace whole milliseconds, not individual identical anonymous executions.
    // Historical snapshots and new-session deltas must never share sequence IDs.
    fun combine(current: TradeBatch): TradeBatch {
        if (rows.isEmpty()) return current.copy(gap = true)
        val fresh = current.added
        val pendingIds = rows.mapNotNullTo(hashSetOf()) { it.trade.tradeId }
        val replaced = if (pendingIds.isEmpty()) emptySet() else fresh.mapNotNullTo(hashSetOf()) {
            it.trade.tradeId?.takeIf(pendingIds::contains)
        }
        val joined = ArrayList<TapePrint>(rows.size + fresh.size)
        var i = 0
        // Both snapshots are already in exchange order. Merge in a single pass.
        for (p in rows) {
            val t = p.trade
            while (i < fresh.size && fresh[i].trade.timeMs < t.timeMs) joined.add(fresh[i++])
            if ((i == fresh.size || fresh[i].trade.timeMs != t.timeMs) && t.tradeId !in replaced)
                joined.add(TapePrint(Long.MIN_VALUE + joined.size, t))
        }
        while (i < fresh.size) joined.add(fresh[i++])
        return current.copy(added = joined, reset = true, gap = true)
    }
}

/** Compact interval list. Only ranges acknowledged by the serial decoder are eligible. */
internal fun List<LongRange>.withCoverage(next: LongRange): List<LongRange> {
    if (next.isEmpty()) return this
    val sorted = (this + listOf(next)).sortedBy { it.first }
    val result = mutableListOf<LongRange>()
    for (range in sorted) {
        val prior = result.lastOrNull()
        if (prior == null || prior.last + 1 < range.first) result.add(range)
        else result[result.lastIndex] = prior.first..maxOf(prior.last, range.last)
    }
    return result
}

/** Per broker instance. Never record account IDs, raw packets, secrets or prices. */
internal class TapeEvents(private val provider: MarketProvider) {
    private val lines = MutableStateFlow<List<String>>(emptyList())
    fun add(symbol: String, event: String) {
        val line = "${Clock.System.now()} $provider $symbol $event"
        lines.update { (it.takeLast(95) + line) }
    }
    fun report() = lines.value.joinToString("\n")
}
