package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import com.unitrading.tradovate.TradovateBroker

/** Read only the broker's local order book. Absence from pending orders alone proves nothing. */
internal suspend fun BrokerPlugin.copyTerminal(key: CopyAccount, symbol: String, id: String): Long? = when (this) {
    is RithmicBroker -> copyTerminalLots(key.account, symbol, id)
    is TradovateBroker -> copyTerminalLots(key.account, symbol, id)
    else -> null
}

internal suspend fun BrokerPlugin.copyHasQuote(symbol: String) = when (this) {
    is RithmicBroker -> copyQuoteReady(symbol)
    is TradovateBroker -> copyQuoteReady(symbol)
    else -> market.value.quotes[symbol]?.let { it.bid > 0 && it.ask >= it.bid } == true
}

internal fun AccountSnapshot.copyBook(setup: CopyTrialSetup?): CopyBook {
    val symbols = (positions.map { it.symbol } + orders.map { it.request.symbol }).distinct().sorted()
    return CopyBook(symbols.map { symbol ->
        val held = positions.filter { it.symbol == symbol }
        val frame = CopyFrame(held.singleOrNull(), orders.filter { it.request.symbol == symbol }, emptyList())
        fun remaining(role: OrderRole, id: String?): Long? {
            val position = frame.position ?: return null
            if (id == null) return null
            val leg = frame.orders.singleOrNull { it.id == id && it.positionId == position.id &&
                it.role == role && it.request.side != position.side } ?: return null
            return (leg.request.lotsHundredths - leg.filledLotsHundredths).takeIf { it >= 0 }
        }
        CopyExposureRow(symbol, frame.net, frame.entries.size, frame.orders.count { it.isProtection },
            held.isEmpty() || frame.covered(), setup?.allows(symbol) == true,
            held.size > 1 || frame.orders.any { it.role == OrderRole.UNRESOLVED },
            frame.position?.id, frame.position?.version, frame.orders.associate { it.id to it.version },
            noStop = frame.position != null && frame.position.stopLoss == null && frame.protectionIssue() == null,
            stopLots = remaining(OrderRole.STOP_LOSS, frame.position?.stopLossOrderId),
            targetLots = remaining(OrderRole.TAKE_PROFIT, frame.position?.takeProfitOrderId))
    }, holdingsComplete)
}

/** The selected expiry is durable. Reconstruct scope from current holdings and working
 * orders even after renaming a group, a manual pause, or restarting the app. */
internal fun CopyView.reviewSymbols(key: CopyAccount): Set<String> =
    bound[key].orEmpty() + books[key]?.rows.orEmpty().filter { it.inScope }.map { it.symbol }

internal fun CopyBook.details(): String = buildList {
    if (!complete) add("数据不完整，请到交易通道核对")
    for (row in rows) {
        val protection = when {
            row.noStop -> "无止损"
            !row.covered -> "保护待核对"
            else -> "保护 ${row.protections}"
        }
        val note = if (!row.inScope) "范围外，未操作 · " else ""
        add("$note${row.symbol} 净仓 ${row.net / 100} 张 · 挂单 ${row.entries} · $protection" +
            if (row.unresolved) " · 归属待核对" else "")
    }
}.joinToString(" / ").ifEmpty { "已核对空仓" }

internal fun CopyBook.summary(): String = when {
    !complete || rows.any { it.unresolved } -> "持仓或委托未确认"
    rows.any { it.net != 0L } -> "${rows.count { it.net != 0L }} 个合约有持仓"
    rows.isNotEmpty() -> "空仓，仍有挂单或保护单"
    else -> "已核对空仓"
}
