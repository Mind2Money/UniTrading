package com.unitrading.ui

import com.unitrading.broker.*

internal enum class OrderStage(val zh: String, val en: String) {
    SUBMITTING("正在提交", "Submitting"),
    ACCEPTED("已受理 · 等待回报", "Accepted · awaiting update"),
    WORKING("已挂单", "Working"),
    PARTIAL("部分成交", "Partially filled"),
    FILLED("已成交", "Filled"),
    CANCELLING("撤单处理中", "Cancelling"),
    CANCELLED("已撤单", "Cancelled"),
    REMAINDER("部分成交 · 余单已撤", "Partially filled · remainder cancelled"),
    REJECTED("操作未通过", "Rejected"),
    NOT_SENT("未发送", "Not sent"),
    CHECK("结果待核对", "Verify order status"),
}

internal fun TradeResult.orderStage(cancelling: Boolean) = when (outcome) {
    CommandOutcome.ACCEPTED -> when {
        !accepted -> OrderStage.CHECK
        cancelling -> OrderStage.CANCELLING
        else -> OrderStage.ACCEPTED
    }
    CommandOutcome.UNKNOWN -> OrderStage.CHECK
    CommandOutcome.NOT_SENT -> OrderStage.NOT_SENT
    CommandOutcome.REJECTED -> OrderStage.REJECTED
}

/** Match broker evidence only. A missing working order does not establish a fill or a cancellation. */
internal data class OrderReceipt(
    val account: String, val id: String, val request: OrderRequest, val cancelling: Boolean, val previous: Long = 0,
) {
    fun stage(snapshot: AccountSnapshot, cancelled: Boolean): OrderStage {
        val total = request.lotsHundredths
        if (snapshot.accountId != account || id.isBlank() || total <= 0L) return OrderStage.CHECK
        val working = snapshot.orders.singleOrNull { it.id == id }
        if (working != null && (working.request.symbol != request.symbol || working.request.side != request.side)) return OrderStage.CHECK
        val executed = snapshot.executions.asSequence().filter {
            it.orderId == id && it.symbol == request.symbol && it.sideKnown && it.side == request.side && it.lotsHundredths > 0L
        }.distinctBy { it.id }.sumOf { it.lotsHundredths }
        val filled = maxOf(previous, working?.filledLotsHundredths ?: 0L, executed)
        return when {
            filled > total -> OrderStage.CHECK
            filled == total -> OrderStage.FILLED
            cancelled && filled > 0L -> OrderStage.REMAINDER
            cancelled -> OrderStage.CANCELLED
            cancelling -> OrderStage.CANCELLING
            filled > 0L -> OrderStage.PARTIAL
            working != null && working.request.kind != OrderKind.MARKET -> OrderStage.WORKING
            else -> OrderStage.ACCEPTED
        }
    }
}
