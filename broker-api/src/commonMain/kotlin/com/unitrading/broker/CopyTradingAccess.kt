package com.unitrading.broker

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A Copy-only, immutable view of the login's write barrier. Manual trading still reads
 * MarketSnapshot.tradingReady. A missing transport, a resync or an unowned command blocks all. */
data class CopyReadiness(
    val available: Boolean = false,
    val pending: List<Wait> = emptyList(),
) {
    companion object {
        val READY = CopyReadiness(available = true)
        val BLOCKED = CopyReadiness()
    }

    data class Wait(val key: String, val account: String, val acceptedResize: String? = null)

    fun allows(account: String, exit: CopyLiquidation? = null, registering: String? = null): Boolean =
        available && account.isNotBlank() && pending.all {
            it.account.isNotBlank() && (it.account != account || it.key == registering ||
                exit != null && exit.account == account && it.acceptedResize != null && it.acceptedResize in exit.legs)
        }
}

/** Only the original native position close and cleanup of its verified legs may proceed
 * alongside an acknowledged size edit. A missing receipt never qualifies. */
class CopyLiquidation(val account: String, val position: Position, orders: List<PendingOrder>,
                      readiness: CopyReadiness? = null) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CopyLiquidation>
    val legs: Set<String> = orders.filter { leg ->
        leg.positionId == position.id && leg.request.symbol == position.symbol && leg.isProtection &&
            leg.request.side != position.side && leg.id.isNotBlank() &&
            leg.request.kind == (if (leg.role == OrderRole.STOP_LOSS) OrderKind.STOP else OrderKind.LIMIT) &&
            orders.none { it.stopLossOrderId == leg.id || it.takeProfitOrderId == leg.id }
    }.mapTo(mutableSetOf()) { it.id }
    val resizing = readiness?.pending.orEmpty().mapNotNullTo(mutableSetOf()) { wait ->
        wait.acceptedResize?.takeIf { wait.account == account && it in legs }
    }
}

interface CopyTradingAccess {
    val copyReadiness: CopyReadiness
    fun previewCopy(account: String, request: OrderRequest): OrderPreview

    /** Called only on an inconsistent, owned follower book. True means one attempt was scheduled. */
    suspend fun shrinkCopyProtection(account: String, position: Position, fence: CopyWriteFence): Boolean
}

fun BrokerPlugin.copyReady(account: String, exit: CopyLiquidation? = null): Boolean =
    if (this is CopyTradingAccess) market.value.connected && copyReadiness.allows(account, exit)
    else market.value.tradingReady && market.value.connected
