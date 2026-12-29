package com.unitrading.app

import com.unitrading.broker.*

/**
 * The desktop owner supplies these local, non-blocking hooks to every session of the same runtime.
 * Membership outlives a pause. The limit on a leader is only active while its group is running.
 * No broker calls or waits on the desktop operation queue are allowed from these hooks.
 */
internal interface CopyRiskPolicy {
    fun isFollower(broker: BrokerPlugin, id: String): Boolean
    fun pauseFollower(broker: BrokerPlugin, id: String)

    /** An active desktop group can restrict entry to its reviewed expiry. */
    fun entryRefusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): String? = null

    /** Upper bound in hundredths for a ticket. A preview never consumes any of the room. */
    fun room(broker: BrokerPlugin, session: AccountSession, order: OrderRequest): Long? = null

    /** Recheck and reserve immediately before a manual write, or throw with a refusal reason. */
    fun reserve(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): CopyRiskReservation?
}

/** Optional desktop check. Run outside command and storage locks, then recheck
 * the captured group and broker balances when the order reaches the queue. */
internal fun interface CopyGrowthPreflight {
    suspend fun beforeGrowth(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): (() -> Boolean)?
}

internal fun interface CopyRiskReservation {
    /** A missing response has an unknown outcome. It must not release the reservation as a rejection. */
    fun finish(result: TradeResult?)
    fun validForSend(): Boolean = true
}

internal const val COPY_RISK_LOCK = "该账户已加入复制组，移除后才能修改交易风控。暂停复制不会解除限制。"
internal const val COPY_ENTRY_LOCK = "跟随账户禁止手动开仓、加仓和反手。可撤单、市价减仓或平仓，手动操作会暂停该账户复制。"

/**
 * A manual exit must remain an exit on the latest snapshot. A new resting order on these net
 * accounts has no reduce-only guarantee. It could open the other side after the position closes.
 * Existing broker-managed stops and targets may be maintained after stopping automatic management.
 */
internal fun followerOrderRefusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck?): String? {
    if (action == null) return null // explicit close or cancel, also available with incomplete data
    val snapshot = session.state.value
    if (snapshot.accountId != session.account.id || !snapshot.holdingsComplete || broker.capabilities.hedging)
        return "持仓尚未核清，请使用撤单或平仓。"
    val allowed = when (action) {
        is RiskCheck.Place -> with(action.request) {
            kind == OrderKind.MARKET && lotsHundredths > 0 && stopLoss == null && takeProfit == null &&
                newOrderExposure(snapshot, false, this).reduces && fitsBesideUngrouped(snapshot, this)
        }
        is RiskCheck.Change -> snapshot.orders.singleOrNull { it.id == action.orderId }?.let { order ->
            val lots = action.lotsHundredths ?: order.request.lotsHundredths
            (order.isProtection || order.reduceOnly) && lots > order.filledLotsHundredths &&
                lots <= order.request.lotsHundredths && editedOrderExposure(snapshot, false, order, lots).reduces
        } == true
        is RiskCheck.PositionStop -> snapshot.positions.any { it.id == action.positionId }
        is RiskCheck.OrderStop -> false
    }
    return COPY_ENTRY_LOCK.takeUnless { allowed }
}
