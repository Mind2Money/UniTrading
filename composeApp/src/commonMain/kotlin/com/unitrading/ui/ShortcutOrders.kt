package com.unitrading.ui

import com.unitrading.app.GuardedAccountSession
import com.unitrading.app.TradingAction
import com.unitrading.app.requestId
import com.unitrading.broker.*

internal fun shortcutQuantity(
    action: TradingAction, presets: List<String>, draft: OrderDraft, instrument: Instrument, maximum: Long,
): String? {
    if (action == TradingAction.INCREASE || action == TradingAction.DECREASE)
        return draft.steppedQuantity(instrument, action == TradingAction.INCREASE, maximum)
    val preset = action.preset?.let(presets::getOrNull) ?: return null
    val lots = instrument.parseQuantity(preset) ?: return null
    if (lots !in instrument.minLotsHundredths..minOf(maximum, instrument.maxLotsHundredths) ||
        instrument.lotStepHundredths <= 0 || lots % instrument.lotStepHundredths != 0L) return null
    return instrument.formatQuantity(lots)
}

internal fun AccountSnapshot.shortcutPosition(symbol: String?, selected: String?): Position? {
    val matches = positions.filter { it.symbol == symbol }
    return matches.singleOrNull() ?: matches.singleOrNull { it.id == selected }
}

/** Operate only on the confirmed snapshot. Stop on any uncertain outcome or externally changed order. */
internal suspend fun cancelReviewedOrders(
    session: GuardedAccountSession, reviewed: List<PendingOrder>, stillCurrent: () -> Boolean,
): TradeResult {
    val changed = "挂单或账户已更新，已停止撤单，请核对剩余挂单。"
    val current = session.state.value.orders
    if (reviewed.isEmpty() || reviewed.size != current.size || reviewed.toSet() != current.toSet()) return TradeResult(false, changed)
    for (order in reviewed) {
        if (!stillCurrent()) return TradeResult(false, changed)
        // Cancelling one leg can also cancel its OCO sibling.
        val remaining = session.state.value.orders.firstOrNull { it.id == order.id } ?: continue
        if (remaining != order) return TradeResult(false, changed)
        val result = session.cancelReviewedOrder(requestId(), order)
        if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) return result
    }
    return TradeResult(true, "已提交撤单请求，请核对挂单状态。")
}
