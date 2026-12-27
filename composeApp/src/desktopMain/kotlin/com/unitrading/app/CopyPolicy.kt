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

    private fun CopyView.budgets(g: CopyGroup): Collection<CopyQuota> {
        if (g.master in manageOnly) return emptyList()
        val setup = trialSetups[g.id] ?: return emptyList()
        return g.quotas(capacities, setup)?.values?.toList().orEmpty()
    }

    private fun CopyTrialSetup?.restriction(): String {
        val allowed = this?.let { listOfNotNull(it.symbol, copyTrialPeer(it.symbol)).joinToString("、") }
        return "跟单运行中，主账户仅允许开仓 ${allowed ?: "已选合约"}"
    }

    override fun entryRefusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): String? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        val setup = view.trialSetups[g.id]
        val symbol = when (action) {
            is RiskCheck.Place -> action.request.symbol
            is RiskCheck.Change -> session.state.value.orders.singleOrNull { it.id == action.orderId }?.request?.symbol
            else -> return null
        }
        if (symbol != null && setup?.allows(symbol) == true) return null
        return if (followerOrderRefusal(broker, session, action) == null) null else setup.restriction()
    }

    override fun room(broker: BrokerPlugin, session: AccountSession, order: OrderRequest): Long? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        if (view.trialSetups[g.id]?.allows(order.symbol) != true) {
            if (followerOrderRefusal(broker, session, RiskCheck.Place(order)) != null) return 0L
            return session.state.value.positions.singleOrNull { it.symbol == order.symbol }?.lotsHundredths ?: 0L
        }
        return reservations.room(g.master, session.state.value, view.budgets(g), order)
    }

    override fun reserve(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): CopyRiskReservation? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        val before = session.state.value
        val setup = view.trialSetups[g.id]
        val symbol = when (action) {
            is RiskCheck.Place -> action.request.symbol
            is RiskCheck.Change -> requireNotNull(before.orders.singleOrNull { it.id == action.orderId }) { "原委托已变化" }.request.symbol
            else -> return null
        }
        if (setup?.allows(symbol) != true) {
            // An outside position can arrive from another terminal. Keep explicit
            // exits available but never let a queued exit turn into a fresh entry.
            require(followerOrderRefusal(broker, session, action) == null) { setup.restriction() }
            return object : CopyRiskReservation {
                override fun validForSend() = followerOrderRefusal(broker, session, action) == null
                override fun finish(result: TradeResult?) = Unit
            }
        }
        val budgets = view.budgets(g)
        val reservation = reservations.reserve(g.master, before, budgets, action) { reject(g.master, it) } ?: return null
        return object : CopyRiskReservation by reservation {
            override fun validForSend(): Boolean {
                val latest = state.value
                val current = session.state.value
                return g.id in latest.active && latest.groups.find { it.id == g.id }?.master == g.master &&
                    latest.trialSetups[g.id] == setup && latest.budgets(g) == budgets &&
                    before.accountId == current.accountId && current.holdingsComplete &&
                    before.positions == current.positions && before.orders == current.orders
            }
        }
    }

    /** Also called at the wire fence. No broker call, subscription, or network proof. */
    fun refusal(g: CopyGroup, rule: CopyFollower, leader: AccountSnapshot, child: AccountSnapshot, order: OrderRequest): String? {
        val view = state.value
        val setup = view.trialSetups[g.id] ?: return "请核对跟单合约"
        if (!setup.allows(order.symbol)) return "不在跟单合约范围"
        val budgets = view.budgets(g)
        if (budgets.isEmpty() || rule.account in manageOnly) return "额度待核对"
        if (leader.copyUsage() == null) return "主账户持仓或委托待核对"
        if (budgets.exceeded(leader)) return "主账户超出整组上限"
        val quota = view.capacities[rule.account]?.quota(setup.symbol,
            setup.ratios[rule.account] ?: return "换算比例待核对", rule.maxContracts) ?: return "额度待核对"
        val now = quota.usage(child) ?: return "跟随账户持仓或委托待核对"
        val pending = reservations.outstanding(rule.account, child, reconcile = false, weight = quota::weight)
        val raw = child.copyUsage() ?: return "跟随账户持仓或委托待核对"
        val rawPending = reservations.outstanding(rule.account, child, reconcile = false)
        if (order.lotsHundredths > quota.remaining(order.symbol, now.total + pending, raw.total + rawPending))
            return "跟随账户总持仓超限"
        return null
    }
}
