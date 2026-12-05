package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.serialization.json.*
import kotlin.time.Instant

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.rows(): List<JsonObject> {
    require((this["success"] as? JsonPrimitive)?.booleanOrNull == true) { "交易数据读取失败" }
    return (this["data"] as? JsonArray)?.map { it as? JsonObject ?: error("交易数据格式错误") }
        ?: error("交易数据不可用")
}
private fun JsonObject.positionRows(): List<JsonObject> {
    require((this["success"] as? JsonPrimitive)?.booleanOrNull == true) { "持仓读取失败" }
    val data = this["data"]
    val positions = when (data) {
        is JsonArray -> data
        is JsonObject -> data["positions"] as? JsonArray ?: error("持仓列表不可用")
        else -> error("持仓数据不可用")
    }
    return positions.map { it as? JsonObject ?: error("持仓数据格式错误") }
}
private fun specFor(contract: String, specs: List<Instrument>): Instrument =
    specs.firstOrNull { !it.isContinuous && it.symbol == contract }
        ?: specs.firstOrNull { it.executionSymbol == contract }
        ?: throw IllegalArgumentException("缺少 $contract 的行情合约规格")
private fun exactPrice(row: JsonObject, field: String, spec: Instrument): Long =
    row.text(field)?.let { parseFixed(it, spec.priceDecimals) }?.takeIf { it > 0 && it % spec.tickSize == 0L }
        ?: throw IllegalArgumentException("$field 价格不可用或与最小变动不匹配")
// A multi-fill average can lie between ticks even though every execution is tick-aligned.
private fun positionAveragePrice(row: JsonObject, spec: Instrument): Long =
    row.text("avg_entry_price")?.let { parseFixed(it, spec.priceDecimals) }?.takeIf { it > 0 }
        ?: throw IllegalArgumentException("持仓均价不可用或超出精度")
private fun time(value: String?): Long = value?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() } ?: 0L

internal fun hyperpropAccountFigures(data: JsonObject, accountId: String, nowMs: Long): AccountSnapshot {
    val rows = data.rows().filter { it.text("id") == accountId }
    val row = rows.singleOrNull() ?: throw IllegalArgumentException("账户不存在或不唯一")
    fun money(field: String) = row.text(field)?.let { parseFixed(it, 6) }
    val balance = money("current_balance")
    val equity = money("equity")
    val daily = money("daily_pnl")
    return AccountSnapshot(accountId, balance ?: 0, equityMicros = equity ?: 0, balanceKnown = balance != null,
        equityKnown = equity != null, marginKnown = false,
        dailyPnl = daily?.let { DailyPnl(it, realizedMicros = it, updatedAtMs = nowMs) })
}

/** External quotes are estimates only. Missing, stale, disconnected or mismatched data makes equity unknown. */
internal fun hyperpropEstimateEquity(snapshot: AccountSnapshot, market: MarketSnapshot, specs: List<Instrument>, nowMs: Long): AccountSnapshot {
    if (snapshot.equityKnown && !snapshot.equityEstimated) return snapshot
    fun unavailable() = snapshot.copy(equityKnown = false, equityEstimated = false, equityMicros = 0)
    if (!snapshot.balanceKnown || !market.connected || snapshot.positions.isEmpty()) return unavailable()
    val floating = runCatching {
        snapshot.positions.fold(0L) { sum, position ->
            val spec = specs.firstOrNull { !it.isContinuous && it.symbol == position.symbol }
                ?: specs.firstOrNull { it.executionSymbol == position.symbol }
                ?: error("合约规格不可用")
            require(spec.tickValueMicrosPerLot > 0 && spec.tickSize > 0 && spec.currency.equals("USD", ignoreCase = true))
            val quote = market.quotes[position.symbol] ?: error("行情不可用")
            require(quote.bid > 0 && quote.ask >= quote.bid && quote.timeMs in (nowMs - 15_000)..(nowMs + 5_000))
            checkedAdd(sum, positionPnl(spec, position, quote))
        }
    }.getOrNull() ?: return unavailable()
    val equity = runCatching { checkedAdd(snapshot.balanceMicros, floating) }.getOrNull() ?: return unavailable()
    return snapshot.copy(equityMicros = equity, equityKnown = true, equityEstimated = true)
}

/** Parse only confirmed server positions; unknown data fails the entire snapshot instead of appearing flat. */
internal fun hyperpropPositions(data: JsonObject, accountId: String, specs: List<Instrument>): List<Position> = data.positionRows().mapNotNull { row ->
    val returnedAccount = row.text("account_id") ?: throw IllegalArgumentException("持仓缺少账户标识")
    if (returnedAccount != accountId) return@mapNotNull null
    val qty = row.text("quantity")?.toLongOrNull() ?: throw IllegalArgumentException("持仓数量不可用")
    if (qty == 0L) return@mapNotNull null
    require(qty != Long.MIN_VALUE && kotlin.math.abs(qty) <= 1_000_000) { "持仓数量超出支持范围" }
    val contract = row.text("contract") ?: throw IllegalArgumentException("持仓缺少到期合约")
    val spec = specFor(contract, specs)
    Position(id = row.text("positionId") ?: row.text("position_id") ?: "$accountId:$contract", symbol = contract, side = if (qty > 0) Side.BUY else Side.SELL,
        lotsHundredths = kotlin.math.abs(qty) * 100, entryPrice = positionAveragePrice(row, spec),
        openedAtMs = time(row.text("opened_at")), marginMicros = 0, protectionEditable = false, feesKnown = false,
        version = row.text("state_version")?.toLongOrNull()?.takeIf { it > 0 } ?: 0,
        protectionNote = "保护单关系尚未确认")
}

/** Preserve broker-reported bracket types; unknown roles are never guessed. */
internal fun hyperpropWorkingOrders(data: JsonObject, accountId: String, specs: List<Instrument>): List<PendingOrder> = data.rows().mapNotNull { row ->
    val returnedAccount = row.text("account_id") ?: throw IllegalArgumentException("订单缺少账户标识")
    if (returnedAccount != accountId) return@mapNotNull null
    if (row.text("status") !in setOf("pending", "working", "partially_filled")) return@mapNotNull null
    val contract = row.text("contract") ?: throw IllegalArgumentException("订单缺少到期合约")
    val spec = specFor(contract, specs)
    val qty = row.text("quantity")?.toLongOrNull()?.takeIf { it in 1..1_000_000 } ?: throw IllegalArgumentException("订单数量不可用")
    val filled = row.text("filled_quantity")?.toLongOrNull() ?: 0L
    require(filled in 0..qty) { "订单成交数量不可用" }
    val kind = when (row.text("order_type")) { "limit" -> OrderKind.LIMIT; "stop" -> OrderKind.STOP; else -> throw IllegalArgumentException("未知挂单类型") }
    val side = when (row.text("side")) { "buy" -> Side.BUY; "sell" -> Side.SELL; else -> throw IllegalArgumentException("未知订单方向") }
    val price = exactPrice(row, if (kind == OrderKind.LIMIT) "limit_price" else "stop_price", spec)
    val id = row.text("id")?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("订单缺少标识")
    val role = when (row.text("bracket_type")) { "stop_loss" -> OrderRole.STOP_LOSS; "take_profit" -> OrderRole.TAKE_PROFIT; else -> OrderRole.UNRESOLVED }
    PendingOrder(id = id, request = OrderRequest(contract, side, kind, qty * 100, entryPrice = price),
        createdAtMs = time(row.text("created_at") ?: row.text("processed_at")), role = role,
        positionId = if (role == OrderRole.UNRESOLVED) null else row.text("position_id"),
        version = time(row.text("updated_at")), editable = false, protectionEditable = false, filledLotsHundredths = filled * 100,
        reduceOnly = (row["reduce_only"] as? JsonPrimitive)?.booleanOrNull == true,
        note = "订单与保护关系待确认，请在 Hyperprop 核对")
}

/** Bind only server-identified bracket legs to the account's one net position per contract. */
internal fun hyperpropBindProtections(positions: List<Position>, orders: List<PendingOrder>): List<Position> = positions.map { position ->
    val matching = orders.filter { it.request.symbol == position.symbol && it.request.side != position.side &&
        (it.positionId == null || it.positionId == position.id) }
    val stops = matching.filter { it.role == OrderRole.STOP_LOSS }
    val targets = matching.filter { it.role == OrderRole.TAKE_PROFIT }
    fun covered(legs: List<PendingOrder>): Boolean {
        return legs.isEmpty() || (legs.map { it.request.entryPrice }.distinct().size == 1 &&
            legs.sumOf { it.request.lotsHundredths - it.filledLotsHundredths } == position.lotsHundredths)
    }
    val complete = position.version > 0 && matching.none { it.role == OrderRole.UNRESOLVED } && covered(stops) && covered(targets)
    val revision = if (complete) (stops + targets).sortedBy { it.id }.joinToString("|") {
        "${it.id}:${it.role}:${it.request.lotsHundredths}:${it.filledLotsHundredths}:${it.request.entryPrice}"
    }.ifEmpty { "none" } else null
    // Invalidate an open edit when either the broker's position version or one of its bracket legs changes.
    val revisionVersion = if (revision == null) position.version else
        ("${position.version}|${position.symbol}|${position.lotsHundredths}|$revision".hashCode().toLong() and 0x7fffffffL) + 1
    position.copy(stopLoss = stops.firstOrNull()?.request?.entryPrice, takeProfit = targets.firstOrNull()?.request?.entryPrice,
        version = revisionVersion, stopLossOrderId = stops.singleOrNull()?.id, takeProfitOrderId = targets.singleOrNull()?.id,
        protectionEditable = complete, protectionRevision = revision,
        protectionNote = if (complete) "按 Hyperprop 仓位保护同步" else "保护单关联或数量未确认，暂不可修改")
}
