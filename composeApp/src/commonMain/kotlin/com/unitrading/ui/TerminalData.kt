package com.unitrading.ui

import com.unitrading.broker.*
import com.unitrading.chart.tickDistance

internal enum class TerminalFilter { ALL, LONG, SHORT, CURRENT, ATTENTION }
internal enum class PositionSort { CONTRACT, QUANTITY, ENTRY, LAST, PNL }
internal enum class ExitState { BOTH, STOP, TARGET, NONE, SIZE, VERIFY }

internal data class PositionRow(
    val position: Position,
    val spec: Instrument?,
    val orders: List<PendingOrder>,
    val state: ExitState,
    val last: Long?,
    val mark: Long?,
    val pnl: Long?,
    val ticks: Long?,
    val quoteTime: Long?,
    val localDemo: Boolean = false,
) {
    fun level(role: OrderRole): Long? {
        val matching = orders.filter { it.role == role }
        if (matching.isNotEmpty()) return matching.singleOrNull()?.request?.entryPrice
        return if (role == OrderRole.STOP_LOSS) position.stopLoss else position.takeProfit
    }
}

/** Two exits protect the same position. Never add SL and TP sizes, or infer remote orders from levels. */
internal data class ExitCoverage(val stop: Long, val target: Long) {
    val paired get() = minOf(stop, target)
}

internal fun PositionRow.exitCoverage(): ExitCoverage? {
    val p = position
    if (state == ExitState.VERIFY || spec == null || p.lotsHundredths <= 0) return null
    if (orders.isEmpty() && localDemo) return ExitCoverage(
        if (p.stopLoss != null) p.lotsHundredths else 0L, if (p.takeProfit != null) p.lotsHundredths else 0L)
    if (orders.any { o ->
            val price = o.request.entryPrice
            val reported = if (o.role == OrderRole.STOP_LOSS) p.stopLoss else p.takeProfit
            price == null || (reported != null && reported != price) || o.request.lotsHundredths > p.lotsHundredths
        }) return null
    fun size(role: OrderRole) = orders.singleOrNull { it.role == role }?.request?.lotsHundredths ?: 0L
    return ExitCoverage(size(OrderRole.STOP_LOSS), size(OrderRole.TAKE_PROFIT))
}

internal fun terminalRows(account: AccountSnapshot, groups: TerminalOrders, specs: Map<String, Instrument>,
    market: MarketSnapshot, localDemo: Boolean): List<PositionRow> {
    val uncertain = groups.rows.filter { it.role == OrderRole.UNRESOLVED || it.isProtection }
        .mapTo(mutableSetOf()) { it.request.symbol }
    return account.positions.map { p ->
        val spec = specs[p.symbol]
        val q = market.quotes[p.symbol]?.takeIf { market.connected }
        val mark = q?.let { if (p.side == Side.BUY) it.bid else it.ask }?.takeIf { it > 0 }
        val exits = groups.onPosition[p.id].orEmpty()
        val reliable = market.connected && account.holdingsComplete && p.symbol !in uncertain && spec != null
        val check = protectionCheck(p, exits, reliable)
        // Local demo levels are part of the position itself and always cover the remaining size.
        // For remote accounts, only explicitly linked working orders count as protection.
        val embedded = localDemo && reliable && p.protectionNote.isNullOrBlank() && exits.isEmpty() &&
            p.lotsHundredths > 0 && p.stopLossOrderId == null && p.takeProfitOrderId == null
        val stop = if (embedded) p.stopLoss != null else exits.any { it.role == OrderRole.STOP_LOSS }
        val target = if (embedded) p.takeProfit != null else exits.any { it.role == OrderRole.TAKE_PROFIT }
        val state = when {
            check == ProtectionCheck.MISMATCH -> ExitState.SIZE
            !embedded && (check == ProtectionCheck.UNVERIFIED || exits.any { it.request.entryPrice == null } ||
                exits.any { o -> (if (o.role == OrderRole.STOP_LOSS) p.stopLoss else p.takeProfit)
                    ?.let { it != o.request.entryPrice } == true }) -> ExitState.VERIFY
            stop && target -> ExitState.BOTH
            stop -> ExitState.STOP
            target -> ExitState.TARGET
            else -> ExitState.NONE
        }
        val pnl = if (q != null && mark != null && spec != null && spec.tickValueMicrosPerLot > 0)
            runCatching { positionPnl(spec, p, q) }.getOrNull() else null
        PositionRow(p, spec, exits, state, q?.lastTrade, mark, pnl,
            spec?.let { tickDistance(it, p.side, p.entryPrice, mark) }, q?.timeMs, localDemo)
    }
}

internal data class TerminalQuery(val search: String, val filter: TerminalFilter, val current: String?) {
    val active get() = search.isNotBlank() || filter != TerminalFilter.ALL

    fun accepts(symbol: String, spec: Instrument?, side: Side?, state: ExitState? = null): Boolean {
        val query = search.trim()
        if (query.isNotEmpty() && !symbol.contains(query, true) && spec?.name?.contains(query, true) != true &&
            spec?.futures?.exchange?.contains(query, true) != true) return false
        return when (filter) {
            TerminalFilter.ALL -> true
            TerminalFilter.LONG -> side == Side.BUY
            TerminalFilter.SHORT -> side == Side.SELL
            TerminalFilter.CURRENT -> symbol == current
            TerminalFilter.ATTENTION -> state != null && state != ExitState.BOTH
        }
    }
}

internal fun List<PositionRow>.forDisplay(query: TerminalQuery, sort: PositionSort?, ascending: Boolean,
    ticks: Boolean): List<PositionRow> {
    val rows = filter { query.accepts(it.position.symbol, it.spec, it.position.side, it.state) }
    if (sort == null) return rows
    // Convert each fixed-point price using its own decimal scale, including hidden precision.
    fun price(row: PositionRow, number: Long?) = if (row.spec == null || number == null) null
        else formatFixed(number, row.spec.priceDecimals).toDoubleOrNull()
    fun <T : Comparable<T>> order(a: T?, b: T?): Int = when {
        a == null -> if (b == null) 0 else 1
        b == null -> -1
        ascending -> a.compareTo(b)
        else -> b.compareTo(a)
    }
    return rows.sortedWith(Comparator { a, b ->
        when (sort) {
            PositionSort.CONTRACT -> order(a.position.symbol, b.position.symbol)
            PositionSort.QUANTITY -> order(a.position.lotsHundredths, b.position.lotsHundredths)
            PositionSort.ENTRY -> order(price(a, a.position.entryPrice), price(b, b.position.entryPrice))
            PositionSort.LAST -> order(price(a, a.last ?: a.mark), price(b, b.last ?: b.mark))
            PositionSort.PNL -> if (ticks) order(a.ticks, b.ticks) else order(a.pnl, b.pnl)
        }
    })
}

// Never imply a zero result or a complete subtotal if a quote, contract or fee is missing.
internal fun terminalSum(values: List<Long?>): Long? {
    if (values.isEmpty()) return null
    var sum = 0L
    for (item in values) {
        if (item == null) return null
        sum = try { checkedAdd(sum, item) } catch (_: IllegalArgumentException) { return null }
    }
    return sum
}

internal data class TerminalSummary(val count: Int, val quantity: Long?, val buys: Long?, val attention: Int,
    val amount: Long?, val unit: String?)

internal fun terminalSummary(rows: List<PositionRow>, orders: List<PendingOrder>, fills: List<Execution>,
    trades: List<ClosedTrade>, section: TerminalSection, specs: Map<String, Instrument>): TerminalSummary {
    val quantities = when (section) {
        TerminalSection.POSITIONS -> rows.map { it.position.symbol to it.position.lotsHundredths }
        TerminalSection.ORDERS -> orders.map { it.request.symbol to it.request.lotsHundredths }
        TerminalSection.EXECUTIONS -> fills.map { it.symbol to it.lotsHundredths }
        TerminalSection.CLOSED_TRADES -> trades.map { it.symbol to it.lotsHundredths }
    }
    val unit = quantities.map { specs[it.first]?.quantityUnit }.distinct().singleOrNull()
    val total = if (unit != null) terminalSum(quantities.map { it.second }) else null
    val buys = if (total != null && section == TerminalSection.POSITIONS)
        terminalSum(rows.map { if (it.position.side == Side.BUY) it.position.lotsHundredths else 0L }) else null
    val amount = when (section) {
        TerminalSection.POSITIONS -> terminalSum(rows.map { it.pnl })
        TerminalSection.CLOSED_TRADES -> terminalSum(trades.map { it.netPnlMicros })
        else -> null
    }
    return TerminalSummary(quantities.size, total, buys, rows.count { it.state != ExitState.BOTH }, amount, unit)
}

/** Only points observed for this account while the panel is open. No fabricated history. */
internal class TerminalSeries {
    private data class Stamp(val symbol: String, val side: Side, val entry: Long, val size: Long, val opened: Long)
    private class Trace(val stamp: Stamp, var time: Long, var points: List<Long>)
    private val traces = mutableMapOf<String, Trace>()
    fun record(rows: List<PositionRow>): Map<String, List<Long>> {
        val ids = rows.mapTo(mutableSetOf()) { it.position.id }
        traces.keys.retainAll(ids)
        for (row in rows) {
            val p = row.position
            val now = row.quoteTime
            val value = row.pnl
            if (now == null || value == null) { traces.remove(p.id); continue }
            val key = Stamp(p.symbol, p.side, p.entryPrice, p.lotsHundredths, p.openedAtMs)
            val old = traces[p.id]
            if (old == null || old.stamp != key || now < old.time) traces[p.id] = Trace(key, now, listOf(value))
            else if (now != old.time || old.points.last() != value) {
                old.points = (old.points.takeLast(47) + value)
                old.time = now
            }
        }
        return traces.mapValues { it.value.points }
    }
}
