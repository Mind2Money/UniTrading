package com.unitrading.broker.marketdata

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.MarketTrade

internal val printOrder = compareBy<TapePrint>(
    { it.trade.timeMs }, { it.trade.timeUs ?: 0L }, { it.trade.tradeId }, { it.sequence },
)

/** Single writer. Append in O(1) for live prints, merge a late historical page in one pass. */
internal class TradeWindow(
    contract: TradeContract,
    private val capacity: Int? = TAPE_CAPACITY,
    val intervals: List<CmeElectronicSession> = listOf(contract.tradingDay),
) {
    var contract = contract
        private set
    var throughMs = contract.tradingDay.openMs - 1
        private set
    val cacheable get() = !gap && rows.isNotEmpty()
    /** Ownership transfers only after the previous stream has stopped writing. */
    fun resume(key: TradeContract) {
        require(key.tradingDay == contract.tradingDay && key.instrument == contract.instrument &&
            key.session.provider == contract.session.provider)
        contract = key
        status = TapeStatus.SUBSCRIBING
    }

    private var rows = ArrayDeque<TapePrint>()
    private val ids = mutableSetOf<Long>()
    private var sequence = 0L
    private var truncated = false
    private var gap = false
    private var status = TapeStatus.SUBSCRIBING

    private var dayVolume = 0L
    private var needsSort = false

    init { require(capacity == null || capacity > 0) }

    fun snapshot(): TradeBatch {
        if (needsSort) {
            rows.sortWith(printOrder)
            needsSort = false
        }
        return TradeBatch(contract, status, added = rows.toList(), truncated = truncated, gap = gap)
    }

    /** The final millisecond may still have had prints in flight when the app stopped.
     * Re-request it as a unit. Rithmic can send identical prints without a trade id. */
    fun reopenDiskTail(): TradeWindow? {
        if (!cacheable || truncated) return null
        if (needsSort) { rows.sortWith(printOrder); needsSort = false }
        // Older clients could mark a newly subscribed live tail as a complete day.
        // Rebuild only this suspect Rithmic file. Keep valid prefixes and TDV caches.
        if (contract.session.provider == MarketProvider.RITHMIC) {
            val first = rows.first().trade.timeMs
            val elapsed = intervals.sumOf { (minOf(it.closeMs, throughMs) - it.openMs).coerceAtLeast(0L) }
            if (elapsed >= 900_000L && throughMs - first <= 180_000L) return null
        }
        while (rows.lastOrNull()?.trade?.timeMs == throughMs) {
            val t = rows.removeLast().trade
            dayVolume -= t.size
            t.tradeId?.let(ids::remove)
        }
        throughMs = rows.lastOrNull()?.trade?.timeMs ?: return null
        return this
    }

    fun accept(trades: List<MarketTrade>, next: TapeStatus, incomplete: Boolean = false): TradeBatch? {
        val previous = sequence
        val incoming = mutableListOf<TapePrint>()
        var changed = status != next || incomplete && !gap
        status = next
        gap = gap || incomplete
        for (trade in trades) {
            // Before ID tracking: an old delayed packet may reuse a new day's trade ID.
            if (!contract.tradingDay.contains(trade.timeMs) ||
                intervals.size > 1 && intervals.none { it.contains(trade.timeMs) }) continue
            if (trade.size <= 0 || trade.size > Long.MAX_VALUE / TAPE_CAPACITY ||
                trade.size > Long.MAX_VALUE - dayVolume ||
                trade.timeMs <= 0 || trade.price <= 0 || trade.price % contract.instrument.tickSize != 0L) {
                changed = changed || !gap
                gap = true
                continue
            }
            val id = trade.tradeId
            if (id != null && !ids.add(id)) continue
            if (capacity == null) dayVolume += trade.size
            throughMs = maxOf(throughMs, trade.timeMs)
            incoming.add(TapePrint(++sequence, trade))
        }
        if (incoming.isEmpty() && !changed) return null
        if (incoming.size > 1) incoming.sortWith(printOrder)
        val append = rows.isEmpty() || incoming.isEmpty() || printOrder.compare(rows.last(), incoming.first()) <= 0
        if (capacity == null) {
            // Keep the entire day. Do not copy the whole live tape for each earlier history page.
            if (!append) needsSort = true
            rows.addAll(incoming)
            return TradeBatch(contract, status, false, incoming, gap = gap)
        }
        if (append) {
            rows.addAll(incoming)
        } else {
            val merged = ArrayDeque<TapePrint>(rows.size + incoming.size)
            var index = 0
            for (old in rows) {
                while (index < incoming.size && printOrder.compare(incoming[index], old) < 0) merged.addLast(incoming[index++])
                merged.addLast(old)
            }
            while (index < incoming.size) merged.addLast(incoming[index++])
            rows = merged
        }
        val removed = mutableListOf<TapePrint>()
        var skipped = 0
        while (rows.size > capacity) {
            truncated = true
            val expired = rows.removeFirst()
            expired.trade.tradeId?.let(ids::remove)
            if (expired.sequence <= previous) removed.add(expired) else skipped++
        }
        return TradeBatch(contract, status, false, if (skipped == 0) incoming else incoming.drop(skipped), removed, truncated, gap)
    }
}
