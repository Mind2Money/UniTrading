package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** An opposite hotkey order reviewed against this particular net position. A resting limit must not hold the account lock. */
internal class KeyboardExit(val position: Position, val watchLimit: (suspend () -> TradeResult?) -> Unit)

private const val SETTLE_MS = 12_000L
private const val CHECK_CLOSE = "尚未确认平仓，请核对持仓及止损止盈单，勿重复下单。"
private const val CHECK_ORDERS = "保护单撤销未确认，请核对持仓及止损止盈单，勿重复下单。"
private const val CHECK_LINKS = "存在无法确认归属的挂单，请核对止损止盈单。"
private const val CHECK_LIMIT = "限价单状态未确认，请核对持仓及止损止盈单，勿重复下单。"

private fun AccountSnapshot.reservedLegs() = orders.flatMapTo(mutableSetOf()) {
    listOfNotNull(it.stopLossOrderId, it.takeProfitOrderId)
}

/**
 * Capture broker-confirmed links before a close. Both brokers can clear positionId, change editability and
 * reclassify a surviving OCO leg when they publish a flat position. Never infer ownership from price or side.
 */
internal class CloseProtection(
    private val broker: BrokerPlugin,
    private val session: AccountSession,
    before: AccountSnapshot,
    private val position: Position,
    private val exit: CopyLiquidation? = null,
) {
    private val accountId = before.accountId
    private val symbol = position.symbol
    private val others = before.positions.filter { it.symbol == symbol && it.id != position.id }.toSet()
    private val named = listOfNotNull(position.stopLossOrderId, position.takeProfitOrderId).filter { it.isNotBlank() }.toSet()
    private val lateIds = named - before.orders.map { it.id }.toSet() - before.reservedLegs()
    private val legs = buildMap {
        val reserved = before.reservedLegs()
        for (order in before.orders) {
            if (order.id.isBlank() || order.id in reserved || !order.opposes() || !order.isProtection) continue
            if (order.positionId != position.id && (order.positionId != null || order.id !in named)) continue
            if (order.role == OrderRole.STOP_LOSS && (order.request.kind != OrderKind.STOP || order.id == position.takeProfitOrderId) ||
                order.role == OrderRole.TAKE_PROFIT && (order.request.kind != OrderKind.LIMIT || order.id == position.stopLossOrderId)) continue
            put(order.id, order)
        }
    }

    private fun PendingOrder.opposes() = request.symbol == symbol && request.side != position.side

    private fun ready() = if (exit == null) broker.market.value.tradingReady else broker.copyReady(accountId, exit)

    private fun AccountSnapshot.sameScope() = accountId == this@CloseProtection.accountId &&
        session.account.id == accountId && broker.catalog.value.accounts.any { it.id == accountId && !it.readOnly } &&
        broker.market.value.connected

    private fun AccountSnapshot.closed() = holdingsComplete && positions.none { it.id == position.id } &&
        positions.filter { it.symbol == symbol }.toSet() == others && (others.isEmpty() || broker.capabilities.hedging)

    // Copy deliberately retains leader entries. A fresh fill of one of those
    // orders can reuse a net position ID and even its exact side and quantity.
    // Stop cleanup here. The controller still has to prove the zero crossing.
    private val retained = if (exit == null) emptySet() else before.orders.filter {
        it.request.symbol == symbol && it.role == OrderRole.ENTRY && it.id.isNotBlank()
    }.mapTo(hashSetOf()) { it.id }
    private val previousFills = if (retained.isEmpty()) emptySet() else before.executions.mapTo(hashSetOf()) { it.id }

    private fun AccountSnapshot.replaced() = positions.any {
        it.id == position.id && (it.symbol != symbol || it.side != position.side || it.lotsHundredths > position.lotsHundredths) ||
            it.symbol == symbol && it.id != position.id && it !in others
    } || retained.isNotEmpty() && positions.any { it.symbol == symbol } &&
        executions.any { it.symbol == symbol && it.orderId in retained && it.id !in previousFills }

    private fun PendingOrder.possibleExit() = opposes() && (positionId == null || positionId == position.id) &&
        (isProtection || role == OrderRole.UNRESOLVED || request.kind == OrderKind.STOP)

    // A broker can show an ambiguous exit as an ordinary limit after the position disappears.
    private val possible = before.orders.filter { it.possibleExit() }.map { it.id }.toSet() - before.reservedLegs()
    private fun AccountSnapshot.suspectIds(): Set<String> {
        val reserved = reservedLegs()
        return orders.filter { order ->
            order.id in legs || order.id in named || order.id !in reserved && (order.id in possible || order.possibleExit())
        }.mapTo(mutableSetOf()) { it.id }
    }

    // A position can name a leg before its working row arrives. Require the explicit id and matching terms.
    private fun PendingOrder.lateLeg() = id in lateIds && opposes() && request.lotsHundredths == position.lotsHundredths &&
        when (role) {
            OrderRole.STOP_LOSS -> id == position.stopLossOrderId && request.kind == OrderKind.STOP &&
                position.stopLoss != null && request.entryPrice == position.stopLoss
            OrderRole.TAKE_PROFIT -> id == position.takeProfitOrderId && request.kind == OrderKind.LIMIT &&
                position.takeProfit != null && request.entryPrice == position.takeProfit
            else -> false
        }

    private val hasProtection = named.isNotEmpty() || possible.isNotEmpty() ||
        position.stopLoss != null || position.takeProfit != null

    private fun warning(receipt: TradeResult, message: String): TradeResult {
        val ids = session.state.value.takeIf { it.accountId == accountId }?.suspectIds().orEmpty()
        val suffix = if (ids.isEmpty()) "" else ids.take(6).joinToString(", ", " #")
        // The original close was accepted. An uncertain follow-up must never invite resending the close.
        return receipt.copy(message = "$symbol · $message$suffix", outcome = CommandOutcome.UNKNOWN)
    }

    private suspend fun observe(test: (AccountSnapshot) -> Boolean?): Boolean =
        combine(session.state, broker.market, broker.catalog) { _, _, _ ->
            val current = session.state.value
            if (!current.sameScope() || current.replaced()) false else test(current)
        }.filterNotNull().first()

    /** Wait on account events only. Never put a timeout around a broker write or repeat an uncertain cancel. */
    private suspend fun confirmed(gone: String? = null): Boolean = withTimeoutOrNull(SETTLE_MS) {
        observe { state ->
            when {
                gone != null && !state.closed() -> false
                ready() && state.closed() && state.orders.none { it.id == gone } -> true
                else -> null
            }
        }
    } == true

    private fun AccountSnapshot.unchanged(old: PendingOrder, order: PendingOrder): Boolean =
        sameScope() && closed() && ready() && order.id !in reservedLegs() &&
            positions.none { it.stopLossOrderId == order.id || it.takeProfitOrderId == order.id } &&
            (order.positionId == null || order.positionId == position.id) &&
            (order.role == old.role || order.role == OrderRole.UNRESOLVED) &&
            (order.request == old.request || exit != null && order.id in exit.resizing &&
                old.request.lotsHundredths > order.request.lotsHundredths && order.remainingLots == position.lotsHundredths &&
                order.request == old.request.copy(lotsHundredths = order.request.lotsHundredths)) &&
            order.createdAtMs == old.createdAtMs &&
            order.filledLotsHundredths == old.filledLotsHundredths && order.remainingLots > 0 &&
            (order.ocoGroup == null || order.ocoGroup == old.ocoGroup)

    /** Called under the original subaccount command lock, both for direct closes and offsetting orders. */
    suspend fun settle(receipt: TradeResult): TradeResult {
        if (!receipt.accepted || receipt.outcome != CommandOutcome.ACCEPTED) {
            // Even a rejected liquidation may have affected the broker's working orders.
            return if (!hasProtection) receipt else receipt.copy(message = "${receipt.message} · $symbol · 请核对持仓及止损止盈单。")
        }
        try {
            if (!confirmed()) return warning(receipt, CHECK_CLOSE)
            for (id in legs.keys + lateIds) {
                val current = session.state.value
                val matches = current.orders.filter { it.id == id }
                if (matches.isEmpty()) continue // Native close or OCO already removed it.
                val order = matches.singleOrNull() ?: return warning(receipt, CHECK_LINKS)
                val old = legs[id] ?: order.takeIf { it.lateLeg() } ?: return warning(receipt, CHECK_LINKS)
                if (!current.unchanged(old, order)) return warning(receipt, CHECK_ORDERS)
                val result = session.cancelOrder(requestId(), id)
                if (result.outcome == CommandOutcome.UNKNOWN ||
                    !result.accepted && session.state.value.orders.any { it.id == id } ||
                    !confirmed(id)) return warning(receipt, CHECK_ORDERS)
            }
            val current = session.state.value
            if (!current.sameScope() || !current.closed() || !ready()) return warning(receipt, CHECK_CLOSE)
            if (current.suspectIds().isNotEmpty()) return warning(receipt, CHECK_LINKS)
            return if (legs.isEmpty() && named.isEmpty()) receipt else receipt.copy(message = "$symbol · 已确认平仓，关联止损止盈单已清除。")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return warning(receipt, CHECK_ORDERS)
        }
    }

    /** A passive exit can rest for hours. Observe only its exact broker id, without holding the mutex or blocking the UI. */
    suspend fun followLimit(receipt: TradeResult, exit: KeyboardExit, locked: suspend () -> TradeResult): TradeResult {
        if (!receipt.accepted || receipt.outcome != CommandOutcome.ACCEPTED || !hasProtection) return receipt
        val id = receipt.entityId?.takeIf { it.isNotBlank() && it !in legs } ?: return warning(receipt, CHECK_LIMIT)
        fun AccountSnapshot.filled() = executions.any { it.orderId == id && it.symbol == symbol && it.side != position.side }
        if (session.state.value.let { it.closed() && it.filled() && it.orders.none { order -> order.id == id } }) return settle(receipt)
        exit.watchLimit {
            // The acknowledgement can precede the first working-order or execution event.
            val seen = withTimeoutOrNull(SETTLE_MS) {
                observe { state -> true.takeIf { state.orders.any { it.id == id } || state.filled() || state.closed() } }
            }
            if (seen != true) return@watchLimit warning(receipt, CHECK_LIMIT)
            val ended = observe { state ->
                val order = state.orders.firstOrNull { it.id == id }
                when {
                    order == null -> true
                    !order.opposes() || order.request.kind != OrderKind.LIMIT -> false
                    state.closed() -> true
                    else -> null
                }
            }
            if (!ended) return@watchLimit warning(receipt, CHECK_LIMIT)
            // A cancellation can arrive before a fill report. Never clean up on disappearance of a limit alone.
            val filled = withTimeoutOrNull(SETTLE_MS) {
                observe { state -> true.takeIf { state.filled() && state.closed() && state.orders.none { it.id == id } } }
            }
            when {
                filled == true -> locked()
                session.state.value.closed() || filled == false -> warning(receipt, CHECK_LIMIT)
                else -> null // cancelled or only partially filled, keep protection
            }
        }
        return receipt
    }
}
