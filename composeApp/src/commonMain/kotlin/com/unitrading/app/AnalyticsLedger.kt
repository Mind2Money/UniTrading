package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.datetime.*

/** One login and subaccount only. Identifiers stay opaque, even if a broker embeds separators. */
internal data class LedgerAccount(val broker: BrokerDescriptor, val login: String, val accountId: String)
internal data class OrderKey(val symbol: String, val orderId: String)
private data class FillKey(val symbol: String, val orderId: String, val fillId: String)
private val Execution.key get() = FillKey(symbol, orderId, id)

internal enum class FillIssue { NO_PAIR, NET_MISMATCH, UNKNOWN_SIDE, CONFLICT, INCOMPLETE }
internal data class LedgerFill(
    val fill: Execution, val closes: List<ClosedTrade>, val allocated: Long?, val issue: FillIssue?,
) {
    fun matches(query: String) = fill.matches(query) || closes.any { it.id.has(query) }
}
internal data class LedgerOrder(val key: OrderKey, val pending: PendingOrder?, val fills: List<LedgerFill>) {
    fun matches(query: String) = key.symbol.has(query) || key.orderId.has(query) || fills.any { it.matches(query) }
}
internal class AnalyticsLedger(
    val account: LedgerAccount?, val fills: List<LedgerFill>, val orders: List<LedgerOrder>,
) {
    val issues = fills.filter { it.issue != null }
}

private fun String.has(query: String) = contains(query, ignoreCase = true)
private fun Execution.matches(query: String) = id.has(query) || orderId.has(query) || symbol.has(query)
internal fun ClosedTrade.matches(query: String): Boolean =
    query.isBlank() || symbol.has(query) || id.has(query) || positionId.has(query) ||
        evidence?.let { it.first.matches(query) || it.second.matches(query) } == true

private fun <T> List<T>.quantity(value: (T) -> Long): Long? =
    runCatching { fold(0L) { total, row -> checkedAdd(total, value(row)) } }.getOrNull()

private fun signed(side: Side, lots: Long) = if (side == Side.BUY) lots else -lots

/** This diagnostic uses the complete current replay, never the selected month or cached executions. */
private fun replayDifferences(account: LedgerAccount?, snapshot: AccountSnapshot?): Set<String> {
    if (snapshot == null || !snapshot.holdingsComplete || account?.broker?.environment !in
        listOf(BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_TEST)) return emptySet()
    val held = snapshot.positions.groupBy { it.symbol }
    return snapshot.executions.distinct().groupBy { it.symbol }.filter { (symbol, fills) ->
        val replay = fills.quantity { signed(it.side, it.lotsHundredths) }
        val broker = held[symbol].orEmpty().quantity { signed(it.side, it.lotsHundredths) }
        replay == null || broker == null || replay != broker
    }.keys
}

/**
 * Read-only join of the existing account snapshot and the account's merged close cache.
 * Only the pairing provided by a broker adapter can allocate quantity. No date, price,
 * direction or position heuristic can create a close or alter a monetary result.
 */
internal fun analyticsLedger(
    account: LedgerAccount?, snapshot: AccountSnapshot?, all: List<ClosedTrade>,
    symbol: String?, month: LocalDate?, zone: TimeZone,
    dates: AnalysisDates = AnalysisDates(false, zone, CmeTradingCalendars.snapshots.value),
    historical: List<Execution> = emptyList(),
): AnalyticsLedger {
    if (snapshot != null && snapshot.accountId != account?.accountId) return AnalyticsLedger(account, emptyList(), emptyList())
    fun includes(contract: String, date: LocalDate): Boolean {
        if (symbol != null && contract != symbol) return false
        if (month == null) return true
        return date.month == month.month && date.year == month.year
    }
    val mismatch = replayDifferences(account, snapshot)
    val live = snapshot?.executions.orEmpty()
    val originals = linkedMapOf<FillKey, Execution>()
    val conflicts = mutableSetOf<FillKey>()
    val linked = mutableMapOf<FillKey, MutableList<ClosedTrade>>()
    fun register(fill: Execution) {
        val first = originals.getOrPut(fill.key) { fill }
        if (first != fill) {
            if (first.copy(tradingDay = null) != fill.copy(tradingDay = null) ||
                first.tradingDay != null && fill.tradingDay != null && first.tradingDay != fill.tradingDay) conflicts += fill.key
            else if (first.tradingDay == null) originals[fill.key] = fill
        }
    }
    live.forEach(::register)
    val liveKeys = originals.keys.toSet()
    historical.forEach(::register)
    for (row in all) {
        val pair = row.evidence ?: continue
        for (fill in listOf(pair.first, pair.second)) {
            if (fill.symbol != row.symbol || fill.id.isBlank() || fill.orderId.isBlank()) continue
            register(fill)
            linked.getOrPut(fill.key) { mutableListOf() }.add(row)
        }
    }
    val positions = snapshot?.positions.orEmpty().groupBy { it.symbol }
    val results = originals.mapNotNull { (key, fill) ->
        val closes = linked[key].orEmpty()
        // A close in this month must also expose the other leg from a previous month.
        if (!includes(fill.symbol, dates.fill(fill)) && closes.none { includes(it.symbol, dates.close(it).date) }) return@mapNotNull null
        val amount = closes.quantity { it.lotsHundredths }
        val problem = when {
            key in conflicts || amount == null || amount !in 0..fill.lotsHundredths -> FillIssue.CONFLICT
            !fill.sideKnown -> FillIssue.UNKNOWN_SIDE
            key in liveKeys && fill.symbol in mismatch -> FillIssue.NET_MISMATCH
            amount == fill.lotsHundredths -> null
            snapshot?.holdingsComplete == false -> FillIssue.INCOMPLETE
            // A remaining quantity may still be open. The position never establishes a fill match.
            key in liveKeys && positions[fill.symbol].orEmpty().any { it.side == fill.side && it.lotsHundredths > 0 } -> null
            else -> FillIssue.NO_PAIR
        }
        LedgerFill(fill, closes.filter { includes(it.symbol, dates.close(it).date) }, amount.takeUnless { problem == FillIssue.CONFLICT }, problem)
    }.sortedByDescending { it.fill.timeMs }
    val byOrder = results.filter { it.fill.orderId.isNotBlank() }.groupBy { OrderKey(it.fill.symbol, it.fill.orderId) }
    val pending = snapshot?.orders.orEmpty().filter { it.id.isNotBlank() }
        .associateBy { OrderKey(it.request.symbol, it.id) }
    val orders = (byOrder.keys + pending.keys).mapNotNull { key ->
        val order = pending[key]
        val trades = byOrder[key].orEmpty()
        if (trades.isEmpty() && (order == null || !includes(key.symbol, dates.assign(key.symbol, order.createdAtMs).date))) return@mapNotNull null
        LedgerOrder(key, order, trades)
    }.sortedByDescending { it.fills.firstOrNull()?.fill?.timeMs ?: it.pending?.createdAtMs }
    return AnalyticsLedger(account, results, orders)
}
