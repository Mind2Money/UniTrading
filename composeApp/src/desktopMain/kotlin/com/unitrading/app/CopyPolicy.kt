package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/** Called from the common risk guard. Always look up the account, never the selected tab. */
internal class DesktopCopyPolicy(
    private val registry: BrokerRegistry,
    private val state: StateFlow<CopyView>,
    private val pause: (String, CopyAccount, String) -> Unit,
    private val reject: (CopyAccount, String) -> Unit,
) : CopyRiskPolicy {
    val reservations = CopyReservations()
    val stopped = ConcurrentHashMap.newKeySet<CopyAccount>()
    val manageOnly = ConcurrentHashMap.newKeySet<CopyAccount>()

    private fun CopyAccount.matches(broker: BrokerPlugin, id: String) = account == id &&
        (this.broker == broker.descriptor.id || registry.plugins.any {
            it.descriptor.id == this.broker && it.descriptor.environment == broker.descriptor.environment
        })

    override fun isFollower(broker: BrokerPlugin, id: String) =
        state.value.groups.any { group -> group.followers.any { it.account.matches(broker, id) } }

    override fun pauseFollower(broker: BrokerPlugin, id: String) {
        for (g in state.value.groups) {
            val f = g.followers.firstOrNull { it.account.matches(broker, id) } ?: continue
            if (!f.paused) pause(g.id, f.account, "手动管理账户")
        }
    }

    private fun CopyView.running(broker: BrokerPlugin, session: AccountSession) =
        groups.firstOrNull { it.id in active && it.master.matches(broker, session.account.id) }

    private fun CopyView.maximum(g: CopyGroup) =
        if (g.master in manageOnly) 0 else g.ceilings(capacities)?.values?.minOrNull() ?: 0

    override fun room(broker: BrokerPlugin, session: AccountSession, order: OrderRequest): Long? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        return reservations.room(g.master, session.state.value, view.maximum(g), order)
    }

    override fun reserve(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): CopyRiskReservation? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        val before = session.state.value
        val max = view.maximum(g)
        val reservation = reservations.reserve(g.master, before, max, action) { reject(g.master, it) } ?: return null
        return object : CopyRiskReservation by reservation {
            // A queued manual leader order must still fit at the last write gate.
            // Reject a changed exposure instead of growing against a stale review.
            override fun validForSend(): Boolean {
                val latest = state.value
                val current = session.state.value
                return g.id in latest.active && latest.groups.find { it.id == g.id }?.master == g.master &&
                    latest.maximum(g) >= max && before.accountId == current.accountId && current.holdingsComplete &&
                    before.positions == current.positions && before.orders == current.orders
            }
        }
    }

    /** Also called at the wire fence. No broker call, subscription, or network proof. */
    fun refusal(g: CopyGroup, rule: CopyFollower, leader: AccountSnapshot, child: AccountSnapshot, order: OrderRequest): String? {
        val view = state.value
        val max = view.maximum(g)
        if (max <= 0 || rule.account in manageOnly) return "额度待核对"
        val used = leader.copyUsage() ?: return "主账户持仓或委托待核对"
        if (used.total > max * 100L) return "主账户超出整组上限"
        val cap = minOf(view.capacities.getValue(rule.account).max, rule.maxContracts)
        val now = child.copyUsage() ?: return "跟随账户持仓或委托待核对"
        val pending = reservations.outstanding(rule.account, child, reconcile = false)
        if (now.total + pending + order.lotsHundredths > cap * 100L) return "跟随账户总持仓超限"
        return null
    }
}
