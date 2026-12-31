package com.unitrading.app

import com.unitrading.broker.*

/**
 * Built once per UI snapshot. These data never participate in route decisions, review
 * equality, or disk persistence. In particular, changing quotes must not invalidate a review.
 */
internal class CopyDisplay {
    val pnl = mutableMapOf<CopyAccount, CopyPnl>()
    val prices = mutableMapOf<CopyRouteKey, CopyPositionPrices>()
    val orders = mutableMapOf<CopyAccount, List<CopyWorkingOrder>>()
    val executions = mutableMapOf<CopyAccount, List<Execution>>()
    val specs = mutableMapOf<CopyRouteKey, Instrument>()
    val closed = mutableMapOf<CopyAccount, List<ClosedTrade>>()

    fun capture(key: CopyAccount, book: CopyBook, broker: BrokerPlugin, snapshot: AccountSnapshot) {
        if (!book.complete || snapshot.accountId != key.account) return
        if (snapshot.trades.isNotEmpty()) closed[key] = snapshot.trades
        val usd = broker.accounts.singleOrNull { it.id == key.account }?.currency == "USD"
        if (usd) snapshot.dailyPnl?.let {
            pnl[key] = CopyPnl(it.totalMicros, it.realizedMicros, it.openMicros, it.tradingDay, it.updatedAtMs)
        }
        // Keep the broker's immutable execution list by reference, including fully closed symbols.
        if (snapshot.executions.isNotEmpty()) executions[key] = snapshot.executions
        val symbols = book.rows.mapTo(hashSetOf()) { it.symbol }
        snapshot.executions.forEach { symbols.add(it.symbol) }
        if (symbols.isEmpty()) return
        val catalog = broker.instruments.filter { it.symbol in symbols && it.copyEligible() }.groupBy { it.symbol }
        for ((symbol, matches) in catalog) {
            specs[CopyRouteKey(key, symbol)] = matches.singleOrNull() ?: continue
        }
        if (snapshot.orders.isNotEmpty()) orders[key] = snapshot.orders.map { order ->
            val req = order.request
            val spec = specs[CopyRouteKey(key, req.symbol)]
            val price = spec?.let { req.entryPrice?.let(it::formatPrice) }
            CopyWorkingOrder(order.id, req.symbol, price, req.lotsHundredths - order.filledLotsHundredths,
                order.role, req.side, order.createdAtMs)
        }
        val quotes = broker.market.value.quotes
        for (row in book.rows) {
            if (row.positionId == null || row.unresolved) continue
            val position = snapshot.positions.singleOrNull { it.id == row.positionId && it.symbol == row.symbol } ?: continue
            val route = CopyRouteKey(key, row.symbol)
            val spec = specs[route] ?: continue
            val quote = quotes[row.symbol]
            val mark = quote?.takeIf { usd && it.bid > 0 && it.ask >= it.bid }?.let {
                runCatching { positionPnl(spec, position, it) }.getOrNull()
            }
            prices[route] = CopyPositionPrices(spec.formatPrice(position.entryPrice),
                position.stopLoss?.let(spec::formatPrice), position.takeProfit?.let(spec::formatPrice),
                quote?.lastTrade?.takeIf { it > 0 }?.let(spec::formatPrice), mark)
        }
    }
}

/** A missing amount is never a zero. Known, conflicting broker session dates cannot be summed. */
internal fun CopyView.groupPnl(group: CopyGroup): CopyPnl {
    val members = group.members()
    val rows = members.mapNotNull { pnl[it] }
    val dates = rows.mapNotNull { it.tradingDay }.distinct()
    if (rows.size != members.size || rows.isEmpty() || dates.size > 1) return CopyPnl(null, null, null)
    fun sum(amount: (CopyPnl) -> Long?): Long? {
        var value = 0L
        for (row in rows) {
            val part = amount(row) ?: return null
            value = try { Math.addExact(value, part) } catch (_: ArithmeticException) { return null }
        }
        return value
    }
    return CopyPnl(sum { it.total }, sum { it.realized }, sum { it.floating }, dates.singleOrNull(),
        rows.mapNotNull { it.updatedAtMs }.minOrNull())
}
