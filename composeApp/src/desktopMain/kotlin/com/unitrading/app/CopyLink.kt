package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.sign

// An unfilled entry may have dormant, explicitly linked bracket legs (TDV).
// Neither those orders nor a history of completed trades constitutes an open position.
internal fun copyExposure(hasPosition: Boolean, orders: List<PendingOrder>): CopyExposure {
    if (hasPosition) return CopyExposure.POSITION
    if (orders.isEmpty()) return CopyExposure.FLAT
    val entries = orders.filter { it.role == OrderRole.ENTRY }
    if (entries.isEmpty() || entries.any { it.request.kind == OrderKind.MARKET || it.filledLotsHundredths != 0L })
        return CopyExposure.REVIEW
    for (leg in orders) {
        if (leg.role == OrderRole.ENTRY) continue
        if (!leg.isProtection || leg.positionId != null || leg.filledLotsHundredths != 0L ||
            entries.none { entry ->
                entry.request.symbol == leg.request.symbol && entry.request.side != leg.request.side &&
                    leg.id == (if (leg.role == OrderRole.STOP_LOSS) entry.stopLossOrderId else entry.takeProfitOrderId)
            }) return CopyExposure.REVIEW
    }
    return CopyExposure.WORKING
}

internal data class CopyFrame(
    val position: Position?, val orders: List<PendingOrder>, val fills: List<Execution>
) {
    val net get() = position?.net ?: 0L
    val entries get() = orders.filter { it.role == OrderRole.ENTRY }
    fun clean() = position == null && orders.isEmpty()

    fun covered(): Boolean {
        val p = position ?: return false
        if (!p.protectionEditable || p.stopLoss == null || p.stopLossOrderId == null) return false
        val legs = orders.filter { leg ->
            leg.isProtection && (leg.positionId != null || entries.none { entry ->
                leg.id == entry.stopLossOrderId || leg.id == entry.takeProfitOrderId
            })
        }
        fun matches(id: String?, role: OrderRole) = legs.singleOrNull { it.role == role }?.let {
            it.id == id && it.positionId == p.id && it.request.side != p.side &&
                it.request.kind == (if (role == OrderRole.STOP_LOSS) OrderKind.STOP else OrderKind.LIMIT) &&
                it.request.entryPrice == (if (role == OrderRole.STOP_LOSS) p.stopLoss else p.takeProfit) &&
                it.request.lotsHundredths - it.filledLotsHundredths == p.lotsHundredths
        } == true
        return legs.size == (if (p.takeProfit != null) 2 else 1) &&
            matches(p.stopLossOrderId, OrderRole.STOP_LOSS) &&
            (p.takeProfit == null || matches(p.takeProfitOrderId, OrderRole.TAKE_PROFIT))
    }
}

private class Updating : IllegalStateException("券商正在更新持仓")
internal class CopyEndpoint(
    val plugin: BrokerPlugin, val session: AccountSession, val spec: Instrument,
    val queue: Mutex, val current: () -> Boolean
) {
    val key = CopyAccount(plugin.descriptor.id, session.account.id)
    val live get() = plugin.descriptor.environment.live
    val ready get() = plugin.market.value.tradingReady
    fun frame(): CopyFrame {
        val s = session.state.value
        require(current() && plugin.market.value.connected && s.accountId == key.account) {
            "账户离线、已更换或仓位数据不完整，请核对"
        }
        if (!s.holdingsComplete) throw Updating()
        val positions = s.positions.filter { it.symbol == spec.symbol }
        require(positions.size <= 1 && positions.all { it.lotsHundredths > 0 && it.lotsHundredths % 100 == 0L }) {
            "仅支持整数张净仓"
        }
        return CopyFrame(positions.singleOrNull(), s.orders.filter { it.request.symbol == spec.symbol },
            s.executions.filter { it.symbol == spec.symbol })
    }

    suspend fun awaitReady() {
        waitForCopy("交易连接未就绪") { frame(); ready }
    }
}

internal suspend fun waitForCopy(reason: String, condition: () -> Boolean) {
    check(withTimeoutOrNull(10000) {
        while (true) {
            try { if (condition()) break } catch (_: Updating) { /* PendingNew is transient. */ }
            delay(50)
        }
        true
    } == true) { "$reason，请人工核对，未重试" }
}

internal fun TradeResult.requireCopyAccepted(): String? {
    check(accepted && outcome == CommandOutcome.ACCEPTED) {
        if (outcome == CommandOutcome.UNKNOWN) "委托结果不明，禁止重试，请核对券商" else "指令未通过 · ${message.take(100)}"
    }
    return entityId?.takeIf { it.isNotBlank() }
}

/** One writer per matched symbol. Keep an accepted order until its fills, working quantity and
 * net position agree. Never issue a second order against a predicted position. */
internal class CopyLink(
    private val master: CopyEndpoint, private val child: CopyEndpoint, private val plan: CopyPlan,
    initialMaster: CopyFrame, initialChild: CopyFrame,
    private val enabled: () -> Boolean,
    private val report: (String) -> Unit,
    private val audit: (String) -> Unit,
    private val guardGrowth: (OrderRequest) -> String? = { null },
    private val submitted: (String, OrderRequest) -> Unit = { _, _ -> },
    private val rejected: (String) -> Unit = {},
    private val firstSeen: (String) -> Long? = { null },
    private val settledOrder: (String) -> Unit = {},
    private val interference: (String) -> Unit = {},
) {
    private class Flight(
        val id: String, val request: OrderRequest, val before: AccountSnapshot,
        val startNet: Long, val growing: Boolean,
    ) {
        val started = System.nanoTime()
        val target = startNet + request.side.direction * request.lotsHundredths
        var resized = 0L
        var cancelled = false
        var filled = 0L
    }

    private val source = CopyLedger(initialMaster.fills)
    private val destination = CopyLedger(initialChild.fills)
    private var flight: Flight? = null
    private var lastProtection: Pair<Long?, Long?>? = null
    private var lastLegs: Pair<String?, String?>? = null
    private var expectedProtection: Pair<Long?, Long?>? = null
    private var waiting: Pair<String, Long>? = null
    private var lastSource: CopyFrame? = null
    private var lastChild: CopyFrame? = null
    private var settled = false
    private var closingCycle = false
    private var growthBlocked: String? = null
    private var growthPrice: Long? = null
    private var growthSeen: Long? = null

    init {
        require(copyExposure(initialMaster.position != null, initialMaster.orders).leaderReady && initialChild.clean()) {
            "主账户须空仓，跟随账户须空仓且无挂单"
        }
        require(master.live || !child.live) { "模拟账户不能带实盘" }
    }

    private fun external(reason: String): Nothing {
        interference(reason)
        error(reason)
    }

    private fun manageOnly(reason: String) {
        if (growthBlocked == null) {
            growthBlocked = reason
            audit("仅管理持仓 · $reason")
        }
        report("仅管理持仓 · $growthBlocked")
    }

    private fun pending(reason: String, limit: Long = 5000, canExit: Boolean = false) {
        val now = System.nanoTime()
        val start = waiting?.takeIf { it.first == reason }?.second ?: now.also { waiting = reason to it }
        if ((now - start) / 1_000_000 >= limit) {
            if (canExit) return manageOnly("$reason 超时，请人工核对")
            external("$reason 超时，请人工核对")
        }
        report("等待 · $reason")
    }

    private fun synced(note: String) {
        waiting = null
        growthSeen = null
        settled = true
        report(growthBlocked?.let { "仅管理持仓 · $it" } ?: note)
    }

    private fun unchanged(m: CopyFrame, f: CopyFrame) =
        enabled() && master.frame() == m && child.frame() == f

    suspend fun step() {
        if (!enabled()) return
        try { evaluate() }
        catch (_: Updating) {
            settled = false
            pending("券商更新持仓")
        }
    }

    // Detect a round trip even if StateFlow coalesces the flat snapshot and the next
    // position has exactly the same account, symbol, side and quantity.
    private fun observe(m: CopyFrame, f: CopyFrame) {
        source.observe(m.fills) { fill ->
            val net = Math.addExact(source.net, fill.side.direction * fill.lotsHundredths)
            val changed = net.sign != source.net.sign
            if (changed && source.net != 0L && (f.net != 0L || flight != null)) closingCycle = true
            if (net != 0L && (changed || abs(net) > abs(source.net))) {
                val observed = firstSeen(fill.id) ?: System.nanoTime()
                // Another partial fill cannot refresh the deadline of older unprocessed lots.
                growthSeen = if (changed) observed else minOf(growthSeen ?: observed, observed)
                growthPrice = fill.price
            }
            true
        }
        val active = flight
        try {
            destination.observe(f.fills) { fill ->
                if (active == null || fill.orderId != active.id || fill.side != active.request.side ||
                    fill.lotsHundredths > active.request.lotsHundredths - active.filled)
                    external("发现非跟单成交或保护单触发，禁止自动重开")
                active.filled += fill.lotsHundredths
                true
            }
        } catch (e: IllegalArgumentException) {
            external(e.message ?: "跟随成交记录异常，请核对")
        }
        if (f.entries.any { it.id != active?.id || it.request.side != active.request.side ||
                it.request.kind != OrderKind.MARKET || it.request.lotsHundredths != active.request.lotsHundredths })
            external("跟随账户出现其他委托，请核对")
    }

    private suspend fun evaluate() {
        val m = master.frame()
        val f = child.frame()
        if (settled && m == lastSource && f == lastChild) return
        settled = false
        lastSource = m
        lastChild = f
        observe(m, f)
        if (destination.net != f.net) return pending("跟随持仓与逐笔成交一致")
        val active = flight
        if (active != null && active.growing && active.startNet != 0L &&
            active.filled > active.resized && child.plugin is RithmicBroker && enabled()) {
            // Confirm every actual partial fill. Do not wait for the full add-on before
            // scheduling the broker's stop-first resize for the newly exposed quantity.
            val ok = child.plugin.confirmCopiedGrowth(child.key.account, active.before, plan.dest.symbol, active.id,
                CopyWriteFence { enabled() })
            if (ok) active.resized = active.filled
            else if (!f.covered() && child.frame() == f) manageOnly("加仓保护数量未确认，请立即核对")
        }
        if (!master.ready || !child.ready) return pending("交易通道就绪", 15000)
        if (source.net != m.net) return pending("主仓与逐笔成交一致")
        val target = try { plan.target(m.net) } catch (limit: CopyLimitExceeded) {
            manageOnly(requireNotNull(limit.message))
            f.net
        }
        if (active != null && !settleFlight(active, m, f, target)) return
        if (f.orders.any { it.role == OrderRole.UNRESOLVED }) return pending("确认跟随委托归属")
        if (f.position == null && f.orders.any { it.isProtection }) return pending("保护单清理")
        val actual = f.position
        val levels = actual?.let { it.stopLoss to it.takeProfit }
        // TDV temporarily omits both prices on the position during a native resize.
        // Compare the broker's linked working legs in this window, not those nulls.
        val prior = lastProtection
        val legs = lastLegs
        if (prior != null && legs != null && expectedProtection == null && actual != null) {
            val changed = if (actual.protectionEditable)
                levels != prior || (actual.stopLossOrderId to actual.takeProfitOrderId) != legs
            else f.orders.any { order ->
                order.isProtection && (order.id !in listOfNotNull(legs.first, legs.second) ||
                    order.request.entryPrice != if (order.id == legs.first) prior.first else prior.second)
            }
            if (changed) external("跟随账户保护单被单独修改，请核对")
        }
        if (actual != null && (closingCycle || m.net.sign != f.net.sign || target == 0L)) {
            close(m, f)
            return
        }
        closingCycle = false
        val p = m.position ?: return synced("同步 · 空仓")
        if (target == 0L) return synced("同步 · 目标不足一张")
        val increasing = abs(target) > abs(f.net)
        if (abs(target) < abs(f.net)) {
            // Exits remain available after a size rejection or a missing stop on the leader.
            submitDelta(m, f, target, false)
            return
        }
        if (actual != null) {
            if (expectedProtection != null) {
                if (levels != expectedProtection)
                    return pending("持仓保护未确认", canExit = true)
                lastProtection = levels
                expectedProtection = null
            }
            if (!f.covered()) return pending("保护单归属或数量与仓位不符，请立即核对", 12000, canExit = true)
            lastProtection = levels
            lastLegs = actual.stopLossOrderId to actual.takeProfitOrderId
        }
        if (m.orders.any { it.role == OrderRole.UNRESOLVED } || !m.covered())
            return pending("主仓止损或保护数量未确认，保留已有保护", canExit = true)
        val desired = plan.protection(p.stopLoss, p.takeProfit)
        if (actual != null && levels != desired) {
            // Move an existing stop first. Never cancel a protective stop to recreate
            // an OCO just to add a target, or cancel an OCO sibling on its own.
            val stopChange = actual.stopLoss != desired.first
            val take = if (stopChange) actual.takeProfit else desired.second
            val caps = child.plugin.capabilities
            if (!stopChange && (take == null && !caps.removeProtection ||
                    actual.takeProfit == null && (!caps.addProtection || !caps.atomicProtectionEdit)))
                return manageOnly("该通道无法安全增删止盈，已保留止损，请核对")
            val result = mutate(m, f, "调整持仓保护") { id ->
                modifyProtection(id, actual.id, actual.version, desired.first, take)
            } ?: return
            if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) {
                expectedProtection = desired.first to take
                return manageOnly("保护修改未确认，请立即核对 · ${result.message.take(100)}")
            }
            expectedProtection = desired.first to take
            return
        }
        if (increasing && growthBlocked == null) submitDelta(m, f, target, true)
        else synced("同步 · ${target / 100} 张")
    }

    /** True only when this order has no working remainder and its accounted fills are final. */
    private suspend fun settleFlight(active: Flight, m: CopyFrame, f: CopyFrame, target: Long): Boolean {
        val working = f.entries.singleOrNull()
        val full = active.filled == active.request.lotsHundredths
        if (working == null && (full || active.cancelled)) {
            flight = null
            if (active.growing) settledOrder(active.id)
            if (!full) manageOnly("加仓余单已撤，禁止追单")
            return true
        }
        val elapsed = (System.nanoTime() - active.started) / 1_000_000
        val obsolete = closingCycle || target.sign != active.target.sign || abs(target) < abs(active.target) ||
            m.net.sign != active.target.sign || growthBlocked != null
        if (active.growing && !active.cancelled && working != null && !full && (obsolete || elapsed >= 2000)) {
            val result = mutate(m, f, "撤销未成交的跟单余量") { id ->
                if (this is GuardedAccountSession) cancelReviewedOrder(id, working) else cancelOrder(id, working.id)
            } ?: return false
            result.requireCopyAccepted()
            active.cancelled = true
            return false
        }
        if (elapsed >= 10000) external("市价跟单成交或撤销未确认，请检查持仓及保护，禁止追单")
        report("等待 · 市价跟单已成交 ${active.filled / 100}/${active.request.lotsHundredths / 100} 张")
        return false
    }

    private fun growthProblem(order: OrderRequest): String? {
        val seen = growthSeen ?: return "未收到主账户新成交"
        if (System.nanoTime() - seen > 2_000_000_000L) return "成交延迟超过 2 秒，未追单"
        val q = child.plugin.market.value.quotes[order.symbol] ?: return "缺少跟随合约报价"
        val quote = if (order.side == Side.BUY) q.ask else q.bid
        val price = plan.price(requireNotNull(growthPrice))
        if (abs(quote - price) > 4L * plan.dest.tickSize) return "报价偏离主账户成交超过 4 跳，未追单"
        return guardGrowth(order)
    }

    private suspend fun submitDelta(m: CopyFrame, f: CopyFrame, target: Long, growing: Boolean) {
        val delta = target - f.net
        val side = if (delta > 0) Side.BUY else Side.SELL
        val protection = if (f.position == null) plan.protection(m.position?.stopLoss, m.position?.takeProfit) else null
        val order = OrderRequest(plan.dest.symbol, side, OrderKind.MARKET, abs(delta),
            stopLoss = protection?.first, takeProfit = protection?.second)
        child.queue.withLock {
            child.awaitReady()
            if (!unchanged(m, f)) return
            if (growing) growthProblem(order)?.let { return manageOnly(it) }
            val session = child.session
            // Preview is local. The group's cached limits are checked again at the broker
            // send gate. No per-order TDV dry run or use of a stale ticket proof.
            val check = session.preview(order)
            if (!check.valid) {
                val reason = check.errors.firstOrNull() ?: "委托预检失败"
                if (growing) return manageOnly(reason)
                error(reason)
            }
            if (!unchanged(m, f)) return
            val before = session.state.value
            val id = requestId()
            val job = currentCoroutineContext().job
            val fence = CopyWriteFence {
                job.isActive && unchanged(m, f) && (!growing || growthProblem(order) == null)
            }
            audit("提交 ${order.kind} ${order.side} ${order.lotsHundredths / 100} 张 · $id")
            if (!fence.allowsSend()) {
                if (growing && unchanged(m, f)) manageOnly("发送前额度或报价变化，未追单")
                return
            }
            val result = try {
                withContext(CopyOrderOrigin + fence) { session.placeOrder(id, order) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                rejected("委托结果不明，请核对")
                external("委托结果不明，禁止重试，请核对券商")
            }
            if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) {
                if (result.outcome == CommandOutcome.UNKNOWN) {
                    rejected("委托结果不明 · ${result.message.take(100)}")
                    external("委托结果不明，禁止重试，请核对券商")
                }
                if (result.outcome != CommandOutcome.NOT_SENT) rejected(result.message)
                if (growing) return manageOnly("开仓未通过 · ${result.message.take(100)}")
            }
            val orderId = result.requireCopyAccepted() ?: run {
                rejected("券商未返回订单编号")
                external("券商未返回订单编号，暂停核对")
            }
            flight = Flight(orderId, order, before, f.net, growing)
            if (growing) {
                growthSeen = null
                submitted(orderId, order)
            }
            audit("已受理 · $id → $orderId")
        }
    }

    private suspend fun mutate(m: CopyFrame, f: CopyFrame, note: String, closing: Boolean = false,
                               write: suspend AccountSession.(String) -> TradeResult): TradeResult? = child.queue.withLock {
        child.awaitReady()
        if (!unchanged(m, f)) return@withLock null
        val id = requestId()
        val job = currentCoroutineContext().job
        val valid = { job.isActive && unchanged(m, f) }
        val fence = if (!closing) CopyWriteFence(valid)
            else CopyWriteFence(valid) { job.isActive && enabled() && child.frame().position == null }
        audit("$note · $id")
        if (!unchanged(m, f)) return@withLock null
        val result = withContext(CopyOrderOrigin + fence) { child.session.write(id) }
        // A newer net while queued requires a fresh decision. Only NOT_SENT is
        // proof that nothing went to the wire. Never replay uncertain requests.
        result.takeUnless { it.outcome == CommandOutcome.NOT_SENT && !valid() }
    }

    private suspend fun close(m: CopyFrame, f: CopyFrame) {
        val position = requireNotNull(f.position)
        val result = mutate(m, f, "平仓", closing = true) {
            if (this is GuardedAccountSession) closeReviewedPosition(it, position) else closePosition(it, position.id)
        } ?: return
        result.requireCopyAccepted()
        val old = f.fills.mapTo(hashSetOf()) { it.id }
        waitForCopy("平仓尚未确认") {
            val frame = child.frame()
            frame.clean() && frame.fills.filterNot { it.id in old }.sumOf { it.side.direction * it.lotsHundredths } == -f.net
        }
        val after = try { child.frame() } catch (_: Updating) { error("平仓后账户正在更新，需核对") }
        destination.observe(after.fills) { it.side != position.side }
        check(destination.net == 0L) { "平仓成交与仓位不一致" }
        lastProtection = null
        lastLegs = null
        expectedProtection = null
        closingCycle = false
    }
}
