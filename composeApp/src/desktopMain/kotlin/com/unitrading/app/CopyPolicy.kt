package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/** Called from the common risk guard. Always look up the account, never the selected tab. */
internal class DesktopCopyPolicy(
    private val registry: BrokerRegistry,
    private val state: StateFlow<CopyView>,
    private val pause: (String, CopyAccount, String) -> Unit,
    private val reject: (CopyAccount, String, String) -> Unit,
    private val refreshLive: (suspend (CopyGroup) -> Unit)? = null,
) : CopyRiskPolicy, CopyGrowthPreflight {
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

    private fun AccountSnapshot.cash(key: CopyAccount) =
        balanceMicros.takeIf { accountId == key.account && balanceKnown && balanceConfirmed }

    private class Feed(val key: CopyAccount, val plugin: BrokerPlugin, val state: StateFlow<AccountSnapshot>)

    /** Capture only local session flows. Open a session before entering the wire guard,
     * which can then validate the very same flows without issuing any broker requests. */
    private fun CopyView.liveFeeds(g: CopyGroup, broker: BrokerPlugin, session: AccountSession): List<Feed> {
        if (!broker.descriptor.environment.live) return emptyList() // a demo cannot lead a LIVE follower
        val feeds = mutableListOf(Feed(g.master, broker, session.state))
        for (key in runningFollowers[g.id].orEmpty() + g.master) {
            val plugin = registry.plugins.singleOrNull { it.descriptor.id == key.broker }
                ?: error("${key.account} 已离线，请核对复制组")
            if (!plugin.descriptor.environment.live || (key == g.master && plugin === broker)) continue
            feeds += Feed(key, plugin, plugin.openSession(key.account).state)
        }
        return feeds
    }

    private fun CopyView.current(feed: Feed): Boolean {
        val balance = feed.state.value.cash(feed.key) ?: return false
        return registry.plugins.any { it === feed.plugin } && capacities[feed.key]?.liveBalanceMicros == balance
    }

    private fun AccountSnapshot.growth(action: RiskCheck): Boolean = when (action) {
        is RiskCheck.Place -> with(action.request) {
            lotsHundredths > 0 && !(kind == OrderKind.MARKET && fitsBesideUngrouped(this@growth, this)) &&
                !newOrderExposure(this@growth, false, this).harmless
        }
        is RiskCheck.Change -> orders.singleOrNull { it.id == action.orderId }?.let { old ->
            val quantity = action.lotsHundredths ?: return@let false
            old.role == OrderRole.ENTRY && !old.reduceOnly && quantity > old.request.lotsHundredths &&
                !editedOrderExposure(this, false, old, quantity).harmless
        } == true
        else -> false
    }

    override suspend fun beforeGrowth(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): (() -> Boolean)? {
        val view = state.value
        val group = view.running(broker, session) ?: return null
        if (!broker.descriptor.environment.live || !session.state.value.growth(action)) return null
        entryRefusal(broker, session, action)?.let { error(it) }
        val feeds = view.liveFeeds(group, broker, session)
        for (feed in feeds) require(feed.state.value.cash(feed.key) != null) {
            "${feed.key.account} 实盘余额未确认，暂不能增加仓位"
        }
        if (feeds.any { !view.current(it) }) {
            requireNotNull(refreshLive) { "实盘额度待重新试算" }(group)
        }
        return {
            val latest = state.value
            group.id in latest.active && group in latest.groups &&
                latest.trialSetups[group.id] == view.trialSetups[group.id] &&
                latest.runningFollowers[group.id] == view.runningFollowers[group.id] &&
                feeds.all { latest.current(it) }
        }
    }

    fun restricted(view: CopyView, g: CopyGroup): CopyAccount? =
        g.master.takeIf { it in manageOnly } ?: g.followers.firstOrNull {
            !it.paused && it.account in view.runningFollowers[g.id].orEmpty() && it.account in manageOnly
        }?.account

    private fun CopyView.budgets(g: CopyGroup): Collection<CopyQuota> {
        // Leader writes use restrictionFor. A sibling's reject must not cancel
        // another follower's dispatch for an already confirmed leader fill.
        if (g.master in manageOnly) return emptyList()
        val setup = trialSetups[g.id] ?: return emptyList()
        return g.quotas(capacities, setup)?.values?.toList().orEmpty()
    }

    private fun CopyTrialSetup?.restriction(): String {
        val allowed = this?.scope?.joinToString("、")
        return "复制交易运行中，主账户仅允许开仓 ${allowed ?: "已选合约"}"
    }

    private fun CopyView.suspendedRoute(g: CopyGroup, symbol: String): CopyAccount? {
        val delivery = copyDelivery(symbol) ?: return null
        val running = runningFollowers[g.id].orEmpty()
        return routes.entries.firstOrNull { (key, route) ->
            route.mode != CopyRouteMode.READY && key.account in running &&
                g.followers.any { it.account == key.account && !it.paused } && copyDelivery(key.symbol) == delivery
        }?.key?.account
    }

    private fun CopyTrialSetup.leaderBindingCurrent(g: CopyGroup, symbol: String): Boolean {
        if (selections.none { it.continuousSymbol != null }) return true
        val main = registry.plugins.singleOrNull { it.descriptor.id == g.master.broker } ?: return false
        return bindingCurrent(main.instruments, symbol)
    }

    /** Scope and route restrictions must not prevent a confirmed reduction or protection edit. */
    private fun CopyView.restrictionFor(g: CopyGroup, symbol: String): String? {
        val setup = trialSetups[g.id]
        if (setup != null && !setup.leaderBindingCurrent(g, symbol)) return COPY_BINDING_CHANGED
        if (setup?.allows(symbol) != true) return setup.restriction()
        restricted(this, g)?.let { return "${it.account} 仅管理持仓，请暂停并核对后重启复制组" }
        val child = suspendedRoute(g, symbol) ?: return null
        return "${child.account} 的 $symbol 复制异常，请先核对并恢复该合约"
    }

    private fun safeWhileBlocked(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): Boolean {
        if (action is RiskCheck.Change) {
            val order = session.state.value.orders.singleOrNull { it.id == action.orderId } ?: return false
            val quantity = action.lotsHundredths
            if (order.role == OrderRole.ENTRY && quantity != null && action.price == order.request.entryPrice &&
                quantity > order.filledLotsHundredths && quantity < order.request.lotsHundredths) return true
        }
        return followerOrderRefusal(broker, session, action) == null
    }

    override fun entryRefusal(broker: BrokerPlugin, session: AccountSession, action: RiskCheck): String? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        val symbol = when (action) {
            is RiskCheck.Place -> action.request.symbol
            is RiskCheck.Change -> session.state.value.orders.singleOrNull { it.id == action.orderId }
                ?.request?.symbol ?: return "原委托已变化"
            else -> return null
        }
        val reason = view.restrictionFor(g, symbol) ?: return null
        return reason.takeUnless { safeWhileBlocked(broker, session, action) }
    }

    override fun room(broker: BrokerPlugin, session: AccountSession, order: OrderRequest): Long? {
        val view = state.value
        val g = view.running(broker, session) ?: return null
        if (view.restrictionFor(g, order.symbol) != null) {
            if (followerOrderRefusal(broker, session, RiskCheck.Place(order)) != null) return 0L
            return session.state.value.positions.singleOrNull { it.symbol == order.symbol }?.lotsHundredths ?: 0L
        }
        // A ticket preview may precede the first write after a cash change. Do not
        // reject it against a stale, smaller trial. reserve() enforces all fresh limits.
        if (broker.descriptor.environment.live && g.master !in manageOnly) {
            val feeds = runCatching { view.liveFeeds(g, broker, session) }.getOrNull() ?: return 0L
            if (feeds.any { it.state.value.cash(it.key) == null }) return 0L
            val stale = feeds.filterNot { view.current(it) }.mapTo(mutableSetOf()) { it.key }
            if (stale.isNotEmpty()) {
                val setup = view.trialSetups[g.id] ?: return 0L
                val quotas = g.quotas(view.capacities, setup) ?: return 0L
                val unchanged = quotas.filterKeys { it !in stale }.values
                if (unchanged.isEmpty()) return null
                return reservations.room(g.master, session.state.value, unchanged, order)
            }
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
        val reason = view.restrictionFor(g, symbol)
        if (reason != null) {
            require(safeWhileBlocked(broker, session, action)) { reason }
            return object : CopyRiskReservation {
                override fun validForSend() = safeWhileBlocked(broker, session, action)
                override fun finish(result: TradeResult?) = Unit
            }
        }
        val feeds = if (broker.descriptor.environment.live && before.growth(action))
            view.liveFeeds(g, broker, session) else emptyList()
        require(feeds.all { view.current(it) }) { "实盘余额或额度已变化，请重新核对" }
        val budgets = view.budgets(g)
        val reservation = reservations.reserve(g.master, before, budgets, action) { reject(g.master, it, symbol) } ?: return null
        return object : CopyRiskReservation by reservation {
            override fun validForSend(): Boolean {
                val latest = state.value
                val current = session.state.value
                val liveGroup = latest.groups.find { it.id == g.id } ?: return false
                return g.id in latest.active && liveGroup.master == g.master &&
                    latest.restrictionFor(liveGroup, symbol) == null &&
                    (feeds.isEmpty() || (latest.runningFollowers[g.id] == view.runningFollowers[g.id] &&
                        feeds.all { latest.current(it) })) &&
                    latest.trialSetups[g.id] == setup && latest.budgets(liveGroup) == budgets &&
                    before.accountId == current.accountId && current.holdingsComplete &&
                    before.positions == current.positions && before.orders == current.orders
            }
        }
    }

    /** Also called at the wire fence. No broker call, subscription, or network proof. */
    fun refusal(g: CopyGroup, rule: CopyFollower, leader: AccountSnapshot, child: AccountSnapshot, order: OrderRequest): String? {
        val view = state.value
        val setup = view.trialSetups[g.id] ?: return "请核对复制合约"
        if (!setup.leaderBindingCurrent(g, order.symbol)) return COPY_BINDING_CHANGED
        if (!setup.allows(order.symbol)) return "不在复制合约范围"
        val follower = registry.plugins.singleOrNull { it.descriptor.id == rule.account.broker }
            ?: return "跟随账户已离线"
        if (follower.descriptor.environment.live) {
            val cash = child.cash(rule.account) ?: return "跟随账户实盘余额未确认"
            if (cash != view.capacities[rule.account]?.liveBalanceMicros) return "跟随账户实盘余额已变化，请核对额度"
        }
        val budgets = view.budgets(g)
        if (budgets.isEmpty() || rule.account in manageOnly) return "额度待核对"
        if (leader.copyUsage() == null) return "主账户持仓或委托待核对"
        if (budgets.exceeded(leader)) return "主账户超出整组上限"
        val quota = view.capacities[rule.account]?.quota(setup.symbol,
            setup.ratios[rule.account] ?: return "换算比例待核对", rule.maxContracts) ?: return "额度待核对"
        val now = child.copyLots() ?: return "跟随账户持仓或委托待核对"
        val pending = reservations.pendingLots(rule.account, child, reconcile = false)
        val micro = isCopyMicro(order.symbol)
        if (order.lotsHundredths > quota.single(micro)) return "跟随账户单笔委托超限"
        if (order.lotsHundredths > quota.available(micro, now + pending)) return "跟随账户总持仓超限"
        return null
    }
}
