package com.unitrading.app

import com.unitrading.broker.*

/**
 * Owned by the desktop controller dispatcher. Route workers, group closes and
 * reconnect checks have different lifetimes, but share a single exit per net.
 * A cancellation after transport admission leaves the marker in place.
 */
internal class CopyExitBook {
    private class Pending(val position: Position, val seen: Set<String>) {
        var sending = true
        var order: String? = null
    }

    private val pending = mutableMapOf<CopyRouteKey, Pending>()

    fun reconcile(key: CopyRouteKey, frame: CopyFrame): Boolean {
        val old = pending[key] ?: return true
        if (old.sending || frame.closingFills(old.position, old.seen, old.order) == null) return false
        pending.remove(key)
        return true
    }

    // A leader may retain an entry which fills in the same update as the close.
    // Called only after a positive close receipt. Match the entire zero crossing
    // even on brokers that return a contract ID instead of an exit order ID.
    fun confirmLeaderExit(key: CopyRouteKey, before: CopyFrame, after: CopyFrame): Boolean {
        val old = pending[key] ?: return true
        if (old.sending || old.position != before.position) return false
        val ids = hashSetOf<String>()
        val retained = before.entries.associateBy { it.id }
        val used = mutableMapOf<String, Long>()
        var net = before.net
        var crossed = false
        for (fill in after.fills) {
            if (fill.id in old.seen) continue
            if (!fill.sideKnown || fill.id.isBlank() || !ids.add(fill.id) ||
                fill.lotsHundredths <= 0L || fill.lotsHundredths % 100L != 0L) return false
            if (!crossed) {
                if (fill.side == old.position.side || fill.orderId in retained ||
                    fill.lotsHundredths > kotlin.math.abs(net)) return false
            } else {
                val order = retained[fill.orderId] ?: return false
                val total = Math.addExact(used[order.id] ?: 0L, fill.lotsHundredths)
                if (order.id.isBlank() || order.request.side != fill.side ||
                    total > order.request.lotsHundredths - order.filledLotsHundredths) return false
                used[order.id] = total
            }
            net = Math.addExact(net, fill.side.direction * fill.lotsHundredths)
            if (net == 0L) crossed = true
        }
        if (!crossed || net != after.net || after.orders.any { it.role == OrderRole.UNRESOLVED } ||
            after.net == 0L && !copyExposure(false, after.orders).leaderReady) return false
        pending.remove(key)
        return true
    }

    fun requireSettled(account: CopyAccount, snapshot: AccountSnapshot) {
        for (key in pending.keys.filter { it.account == account }) {
            val symbol = key.symbol
            require(snapshot.holdingsComplete && snapshot.positions.none { it.symbol == symbol } &&
                reconcile(key, CopyFrame(null, snapshot.orders.filter { it.request.symbol == symbol },
                    snapshot.executions.filter { it.symbol == symbol }))) { "$symbol 上次平仓结果待核对，未重新启动" }
        }
    }

    suspend fun close(account: CopyAccount, session: AccountSession, id: String, position: Position): TradeResult {
        val key = CopyRouteKey(account, position.symbol)
        val snapshot = session.state.value
        val fills = snapshot.executions.filter { it.symbol == key.symbol }
        val frame = CopyFrame(position, snapshot.orders.filter { it.request.symbol == key.symbol }, fills)
        if (snapshot.accountId != account.account || !snapshot.holdingsComplete ||
            snapshot.positions.singleOrNull { it.symbol == key.symbol } != position)
            return TradeResult(false, "平仓前仓位已变化", outcome = CommandOutcome.NOT_SENT)
        check(reconcile(key, frame)) { "${key.symbol} 上次平仓结果待核对，禁止重复平仓" }
        val marker = Pending(position, fills.mapTo(hashSetOf()) { it.id })
        pending[key] = marker
        try {
            val result = if (session is GuardedAccountSession) session.closeReviewedPosition(id, position)
                else session.closePosition(id, position.id)
            marker.order = result.exitOrder(position)
            if (result.outcome == CommandOutcome.NOT_SENT || result.outcome == CommandOutcome.REJECTED)
                pending.remove(key)
            return result
        } finally {
            marker.sending = false
        }
    }
}
