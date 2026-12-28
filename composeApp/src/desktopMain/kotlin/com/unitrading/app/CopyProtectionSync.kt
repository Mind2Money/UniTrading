package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import com.unitrading.tradovate.TradovateBroker

internal val Position.copyLevels get() = stopLoss to takeProfit
internal val Position.copyLegs get() = stopLossOrderId to takeProfitOrderId

/** Optional means that a verified empty set is allowed. Never turn incomplete,
 * ambiguous, partially sized or unlinked protection into a naked order. */
internal fun CopyFrame.protectionIssue(requireStop: Boolean = false): String? {
    val p = position ?: return "持仓未确认"
    if (orders.any { it.role == OrderRole.UNRESOLVED }) return "委托归属未确认"
    if (!p.protectionEditable) return p.protectionNote ?: "保护单关联或数量未确认"
    val legs = orders.filter { leg ->
        leg.isProtection && (leg.positionId != null || entries.none {
            leg.id == it.stopLossOrderId || leg.id == it.takeProfitOrderId
        })
    }
    fun issue(role: OrderRole, id: String?, price: Long?, kind: OrderKind, label: String): String? {
        val rows = legs.filter { it.role == role }
        if (id == null && price == null && rows.isEmpty()) return null
        val leg = rows.singleOrNull()
        if (leg == null || id.isNullOrBlank() || price == null || price <= 0 ||
            leg.id != id || leg.positionId != p.id || leg.request.symbol != p.symbol ||
            leg.request.side == p.side || leg.request.kind != kind || leg.request.entryPrice != price)
            return "${label}单归属或价格未确认"
        if (!leg.editable) return "${label}单状态待确认"
        if (leg.filledLotsHundredths < 0 || leg.request.lotsHundredths - leg.filledLotsHundredths != p.lotsHundredths)
            return "${label}单剩余数量与净仓不符"
        return null
    }
    if (p.stopLossOrderId != null && p.stopLossOrderId == p.takeProfitOrderId) return "保护单编号重复"
    issue(OrderRole.STOP_LOSS, p.stopLossOrderId, p.stopLoss, OrderKind.STOP, "止损")?.let { return it }
    issue(OrderRole.TAKE_PROFIT, p.takeProfitOrderId, p.takeProfit, OrderKind.LIMIT, "止盈")?.let { return it }
    return if (requireStop && p.stopLoss == null) "未设置止损，本组要求足额止损" else null
}

/** Use only local broker evidence for an ID previously bound to this position.
 * A missing price or an empty pending list is not proof of a cancellation. */
internal suspend fun CopyEndpoint.protectionCancelled(id: String) = when (plugin) {
    is TradovateBroker -> plugin.copyProtectionCancelled(key.account, spec.symbol, id)
    is RithmicBroker -> plugin.copyProtectionCancelled(key.account, spec.symbol, id)
    else -> plugin.capabilities.atomicProtectionEdit && plugin.capabilities.removeProtection
}

internal data class CopyProtectionEdit(
    val before: Position,
    val levels: Pair<Long?, Long?>,
    val cancel: PendingOrder? = null,
    val replaceSingle: Boolean = false,
) {
    val label get() = when {
        cancel != null -> if (cancel.role == OrderRole.STOP_LOSS) "撤销跟随止损" else "撤销跟随止盈"
        replaceSingle -> "将单条保护改为止损止盈组合"
        before.stopLoss == null && levels.first != null -> if (levels.second != null) "新增止损止盈组合" else "新增跟随止损"
        before.takeProfit == null && levels.second != null -> "新增跟随止盈"
        else -> "调整持仓保护"
    }

    /** The broker's second write follows its own confirmed cancellation. Permit only
     * that exact transition, with the leader and the follower's fills unchanged. */
    fun afterReplacementCancel(old: CopyFrame, now: CopyFrame): Boolean {
        val p = now.position ?: return false
        return replaceSingle && old.orders.size == 1 && old.orders.single().isProtection &&
            now.orders.isEmpty() && now.fills == old.fills && p.id == before.id && p.symbol == before.symbol &&
            p.side == before.side && p.lotsHundredths == before.lotsHundredths &&
            p.entryPrice == before.entryPrice && p.openedAtMs == before.openedAtMs &&
            p.stopLoss == null && p.takeProfit == null && now.protectionIssue() == null
    }

    /** One side of an OCO can cancel its sibling. Rebuild a needed survivor only
     * after BOTH exact old IDs are confirmed cancelled and the position is current. */
    suspend fun confirmed(p: Position, cancelled: suspend (String) -> Boolean): Boolean {
        if (p.id != before.id || p.side != before.side) return false
        if (cancel != null) {
            if (!cancelled(cancel.id)) return false
            val other = if (cancel.role == OrderRole.STOP_LOSS) before.takeProfitOrderId else before.stopLossOrderId
            if (other != null && p.stopLoss == null && p.takeProfit == null) return cancelled(other)
        }
        if (levels != p.copyLevels) return false
        if (replaceSingle) return before.copyLegs.toList().filterNotNull().none { it in p.copyLegs.toList() }
        return (levels.first == null || before.stopLossOrderId == null || p.stopLossOrderId == before.stopLossOrderId) &&
            (levels.second == null || before.takeProfitOrderId == null || p.takeProfitOrderId == before.takeProfitOrderId)
    }
}

/** Plan one checked write at a time. TDV and Rithmic remove legs by order ID,
 * not by passing null to modifyProtection. Re-read the book between writes. */
internal fun CopyFrame.nextProtectionEdit(desired: Pair<Long?, Long?>, caps: BrokerCapabilities): CopyProtectionEdit? {
    val p = requireNotNull(position)
    val (stop, take) = desired
    val dropStop = p.stopLoss != null && stop == null
    val dropTake = p.takeProfit != null && take == null
    if (!caps.modifyProtection) return null
    if (dropStop || dropTake) {
        // When removing both, keep the stop until the target is confirmed gone.
        val levels = if (dropTake) p.stopLoss to null else null to p.takeProfit
        if (caps.removeProtection) return CopyProtectionEdit(p, levels)
        if (!caps.ocoProtection) return null
        val id = if (dropTake) p.takeProfitOrderId else p.stopLossOrderId
        val leg = orders.singleOrNull { it.id == id && it.isProtection && it.positionId == p.id } ?: return null
        if (leg.filledLotsHundredths != 0L || !leg.editable) return null
        return CopyProtectionEdit(p, levels, cancel = leg)
    }
    val adding = p.stopLoss == null && stop != null || p.takeProfit == null && take != null
    val existing = p.stopLoss != null || p.takeProfit != null
    if (adding && caps.ocoProtection) return CopyProtectionEdit(p, desired, replaceSingle = existing)
    if (p.stopLoss != null && p.stopLoss != stop) return CopyProtectionEdit(p, stop to p.takeProfit)
    if (adding && (!caps.addPositionProtection || existing && !caps.atomicProtectionEdit)) return null
    return CopyProtectionEdit(p, if (adding && !caps.atomicProtectionEdit && stop != null) stop to p.takeProfit else desired)
}
