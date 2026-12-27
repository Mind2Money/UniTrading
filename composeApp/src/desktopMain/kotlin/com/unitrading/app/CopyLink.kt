package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.sign
import kotlin.coroutines.EmptyCoroutineContext

internal data class CopyFrame(
    val position: Position?, val orders: List<PendingOrder>, val fills: List<Execution>
) {
    val net get() = position?.net ?: 0L
    val entries get() = orders.filter { it.role == OrderRole.ENTRY }
    fun clean() = position == null && orders.isEmpty()

    fun covered(): Boolean {
        val p = position ?: return false
        if (!p.protectionEditable || p.stopLoss == null || p.stopLossOrderId == null) return false
        val legs = orders.filter { it.isProtection }
        fun matches(id: String?, role: OrderRole) = legs.singleOrNull { it.role == role }?.let {
            it.id == id && it.positionId == p.id && it.request.side != p.side &&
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

/** One sequential worker per binding. New snapshots are coalesced, never queued as orders. */
internal class CopyLink(
    private val master: CopyEndpoint, private val child: CopyEndpoint, private val plan: CopyPlan,
    private val mode: CopyMode, initialMaster: CopyFrame, initialChild: CopyFrame,
    private val enabled: () -> Boolean,
    private val report: (String) -> Unit,
    private val audit: (String) -> Unit
) {
    private val source = CopyLedger(initialMaster.fills)
    private val destination = CopyLedger(initialChild.fills)
    private val allowed = mutableSetOf<String>()
    private var mirror: Pair<String, String>? = null
    private var riskTarget = 0L
    private var lastProtection: Pair<Long?, Long?>? = null
    private var waitingSince: Long? = null
    private var lastSource: CopyFrame? = null
    private var lastChild: CopyFrame? = null
    private var settled = false

    init {
        require(initialMaster.clean() && initialChild.clean()) { "启动前主从合约必须空仓且无挂单" }
        require(master.live || !child.live) { "模拟账户不能带实盘" }
    }

    private fun pending(reason: String, limit: Long = 5000) {
        val now = System.nanoTime()
        val start = waitingSince ?: now.also { waitingSince = it }
        check((now - start) / 1_000_000 < limit) { "$reason 超时，请人工核对" }
        report("等待 · $reason")
    }

    private fun synced(note: String) {
        waitingSince = null
        settled = true
        report(note)
    }

    private fun unchanged(m: CopyFrame, f: CopyFrame) =
        enabled() && master.frame() == m && child.frame() == f

    suspend fun step() {
        try { evaluate() }
        catch (_: Updating) {
            settled = false
            pending("券商更新持仓")
        }
    }

    private suspend fun evaluate() {
        val m = master.frame()
        val f = child.frame()
        if (!master.ready || !child.ready) {
            settled = false
            return pending("交易通道就绪", 15000)
        }
        if (settled && m == lastSource && f == lastChild) return
        settled = false
        lastSource = m
        lastChild = f
        source.observe(m.fills) { true }
        destination.observe(f.fills) { it.orderId in allowed }
        if (source.net != m.net || destination.net != f.net) return pending("持仓与逐笔成交一致")
        if (f.orders.any { it.role == OrderRole.UNRESOLVED } || m.orders.any { it.role == OrderRole.UNRESOLVED })
            return pending("确认委托归属")
        check(f.entries.all { it.id == mirror?.second }) { "跟随账户出现其他委托，请核对" }
        if (f.position == null && f.orders.any { it.isProtection } && mirror == null) return pending("保护单清理")
        if (mode == CopyMode.ORDER && resting(m, f)) return
        val p = m.position
        if (p == null) riskTarget = 0
        if (f.net != 0L && m.net.sign != f.net.sign) {
            close(m, f)
            riskTarget = 0
            return
        }
        if (p == null) {
            lastProtection = null
            return synced("同步 · 空仓")
        }
        if (plan.rule.protection != CopyProtection.INDEPENDENT && p.stopLoss == null && f.position == null)
            return pending("主仓止损，未开仓")
        val target = if (plan.rule.size == CopySize.RISK && riskTarget.sign == m.net.sign) riskTarget
            else plan.target(m.net, p.entryPrice, p.stopLoss).also { riskTarget = it }
        if (target == 0L) {
            if (f.net != 0L) close(m, f) else synced("同步 · 目标不足一张")
            return
        }
        if (target != f.net) {
            val delta = target - f.net
            val side = if (delta > 0) Side.BUY else Side.SELL
            val order = OrderRequest(plan.dest.symbol, side, OrderKind.MARKET, abs(delta))
            val request = if (f.position != null) order else attach(order, p.entryPrice, p.stopLoss, p.takeProfit)
            val growth = abs(target) > abs(f.net) && f.position != null
            if (growth) {
                if (!f.covered())
                    return pending("加仓前核对已有保护")
                if (plan.rule.protection != CopyProtection.INDEPENDENT && p.stopLoss == null)
                    return pending("主仓止损未确认，不追加仓位")
            }
            val before = child.session.state.value
            val result = place(m, f, request, abs(target) > abs(f.net)) ?: return
            allowed.add(result)
            waitForCopy("市价跟单尚未完全成交") {
                val latest = child.frame()
                latest.net == target && latest.entries.isEmpty() && latest.fills.filter { it.orderId == result }
                    .sumOf { it.lotsHundredths * it.side.direction } == delta
            }
            if (growth && child.plugin is RithmicBroker) {
                child.plugin.confirmCopiedGrowth(child.key.account, before, plan.dest.symbol, result)
            }
            lastProtection = null
            return
        }
        val actual = requireNotNull(f.position)
        val protection = plan.protection(actual.side, p.entryPrice, p.stopLoss, p.takeProfit, actual.entryPrice)
        val levels = actual.stopLoss to actual.takeProfit
        if (protection.first == null && levels.first != null) return pending("主仓止损已撤，保留跟随止损")
        if (protection.first != null && levels.first == null && !actual.protectionEditable)
            return pending("跟随止损未确认，请立即核对")
        if (levels.first == null) return pending("跟随止损尚未确认，请立即核对")
        if (!f.covered()) return pending("保护单归属或数量与仓位不符", 12000)
        if ((levels.second == null) != (protection.second == null))
            return pending("止盈腿不一致，保留现有保护")
        protection.first?.let { verifyBudget(actual.side, actual.entryPrice, it, actual.lotsHundredths) }
        if (lastProtection != null && levels != lastProtection) error("跟随账户保护价被单独修改，请核对")
        if (levels != protection) {
            val changeStop = levels.first != protection.first
            val stop = protection.first
            val take = if (changeStop && levels.second != null) levels.second else protection.second
            mutate(m, f, "调整持仓保护") { id ->
                modifyProtection(id, actual.id, actual.version, stop, take)
            } ?: return
            lastProtection = null
            waitForCopy("持仓保护未确认") {
                child.frame().position.let { it == null || it.stopLoss == stop && it.takeProfit == take }
            }
            return
        }
        lastProtection = levels
        synced("同步 · ${target / 100} 张")
    }

    private fun attach(order: OrderRequest, basis: Long, sl: Long?, tp: Long?): OrderRequest {
        val q = child.plugin.market.value.quotes[order.symbol]
        val entry = order.entryPrice ?: requireNotNull(if (order.side == Side.BUY) q?.ask else q?.bid) { "跟随合约缺少报价，请加入自选" }
        val (stop, take) = plan.protection(order.side, basis, sl, tp, entry)
        requireNotNull(stop) { "入场跟单必须有止损" }
        verifyBudget(order.side, entry, stop, order.lotsHundredths)
        return order.copy(stopLoss = stop, takeProfit = take)
    }

    private fun verifyBudget(side: Side, entry: Long, stop: Long, qty: Long) {
        if (plan.rule.size == CopySize.RISK && (entry - stop).sign == side.direction.sign) {
            val cost = java.math.BigDecimal.valueOf(abs(entry - stop))
                .multiply(java.math.BigDecimal.valueOf(plan.dest.tickValueMicrosPerLot))
                .multiply(java.math.BigDecimal.valueOf(qty / 100))
            require(cost <= java.math.BigDecimal.valueOf(plan.rule.value).movePointRight(6)
                .multiply(java.math.BigDecimal.valueOf(plan.dest.tickSize))) { "跟随报价超出风险预算" }
        }
    }

    private suspend fun place(m: CopyFrame, f: CopyFrame, order: OrderRequest, increasing: Boolean): String? =
        child.queue.withLock {
            child.awaitReady()
            if (!unchanged(m, f)) return@withLock null
            val session = child.session
            val check = session.preview(order)
            require(check.valid) { check.errors.firstOrNull() ?: "委托预检失败" }
            val checks = session.quantityChecks
            var deadline: Long? = null
            val proof = if (increasing && checks != null) {
                val exact = checks.check(QuantityCheck(order))
                val now = System.nanoTime()
                val remaining = checks.remainingMs(order, exact)
                require(exact.decision == QuantityDecision.ACCEPTED && exact.lotsHundredths == order.lotsHundredths &&
                    remaining > 0) { exact.message.ifBlank { "当前手数试算未通过" } }
                deadline = now + remaining * 1_000_000
                EmptyCoroutineContext
            } else if (increasing) {
                val capacity = session.orderCapacity(order)
                require(order.lotsHundredths in 1..(capacity.maximumLotsHundredths ?: 0) && session.capacityCurrent(order, capacity)) {
                    capacity.message ?: "容量不足或没有可用额度"
                }
                ReviewedCapacity(order, capacity)
            } else EmptyCoroutineContext
            if (!unchanged(m, f)) return@withLock null
            val id = requestId()
            val job = currentCoroutineContext().job
            val fence = CopyWriteFence {
                job.isActive && (deadline?.let { System.nanoTime() - it < 0L } ?: true) && unchanged(m, f)
            }
            audit("提交 ${order.kind} ${order.side} ${order.lotsHundredths / 100} 张 · $id")
            val result = withContext(CopyOrderOrigin + proof + fence) { session.placeOrder(id, order) }
            val orderId = requireNotNull(result.requireCopyAccepted()) { "券商未返回订单编号，暂停核对" }
            audit("已受理 · $id → $orderId")
            orderId
        }

    private suspend fun mutate(m: CopyFrame, f: CopyFrame, note: String,
                               write: suspend AccountSession.(String) -> TradeResult): TradeResult? = child.queue.withLock {
        child.awaitReady()
        if (!unchanged(m, f)) return@withLock null
        val id = requestId()
        audit("$note · $id")
        val result = withContext(CopyOrderOrigin) { child.session.write(id) }
        result.requireCopyAccepted()
        result
    }

    private suspend fun close(m: CopyFrame, f: CopyFrame) {
        val position = requireNotNull(f.position)
        mutate(m, f, "平仓") {
            if (this is GuardedAccountSession) closeReviewedPosition(it, position) else closePosition(it, position.id)
        } ?: return
        val old = f.fills.mapTo(hashSetOf()) { it.id }
        waitForCopy("平仓尚未确认") {
            val frame = child.frame()
            frame.clean() && frame.fills.filterNot { it.id in old }.sumOf { it.side.direction * it.lotsHundredths } == -f.net
        }
        // A liquidate command can return a symbol, not a working order ID. Accept only
        // fills in the closing direction that exactly offset the previously owned net.
        val after = try { child.frame() } catch (_: Updating) { error("平仓后账户正在更新，需核对") }
        destination.observe(after.fills) { it.side != position.side }
        check(destination.net == 0L) { "平仓成交与仓位不一致" }
        lastProtection = null
    }

    /** Only one outstanding entry per contract. Reserve its full remaining exposure.
     * Never send a market top-up while its cancel/fill is ambiguous. */
    private suspend fun AccountSession.cancelMapped(id: String, order: PendingOrder) =
        if (this is GuardedAccountSession) cancelReviewedOrder(id, order) else cancelOrder(id, order.id)

    private suspend fun resting(m: CopyFrame, f: CopyFrame): Boolean {
        val entries = m.entries.filter { it.request.kind != OrderKind.MARKET }
        val binding = mirror
        if (binding == null) {
            if (m.position != null || entries.isEmpty()) return false
            if (f.position != null) return false
            require(entries.size == 1) { "同一合约有多笔入场委托，暂停核对" }
            val leader = entries.single()
            if (leader.filledLotsHundredths != 0L) { pending("部分成交回报"); return true }
            if (plan.rule.protection != CopyProtection.INDEPENDENT && leader.request.stopLoss == null) {
                pending("等待挂单止损")
                return true
            }
            val request = mirrored(leader)
            if (request == null) { synced("目标不足一张"); return true }
            val id = place(m, f, request, true) ?: return true
            allowed.add(id)
            mirror = leader.id to id
            audit("委托映射 ${leader.id} → $id")
            waitForCopy("跟随委托未确认") {
                child.frame().let { s -> s.entries.any { it.id == id } || s.fills.any { it.orderId == id } }
            }
            return true
        }
        val leader = entries.singleOrNull { it.id == binding.first }
        val follower = f.entries.singleOrNull { it.id == binding.second }
        if (leader == null) {
            if (follower != null) {
                mutate(m, f, "撤销剩余委托") { cancelMapped(it, follower) } ?: return true
                waitForCopy("撤单尚未确认") { child.frame().entries.none { it.id == follower.id } }
                mirror = null
                return true
            }
            if (f.fills.none { it.orderId == binding.second }) error("跟随挂单消失且没有成交，请核对")
            mirror = null
            return false
        }
        if (follower == null) {
            if (f.fills.none { it.orderId == binding.second }) error("跟随挂单被单独撤销")
            pending("跟随先成交，等待主单成交")
            return true
        }
        check(entries.size == 1) { "多笔入场委托冲突" }
        val desired = requireNotNull(mirrored(leader)) { "修改后目标不足一张，请核对挂单" }
        val original = follower.request
        check(original.kind == desired.kind && original.side == desired.side) { "订单方向或类型发生变化" }
        val price = requireNotNull(desired.entryPrice)
        val resize = original.lotsHundredths != desired.lotsHundredths
        if (resize) {
            check(m.net == 0L && f.net == 0L && follower.filledLotsHundredths == 0L && leader.filledLotsHundredths == 0L) {
                "部分成交后不自动修改数量"
            }
            mutate(m, f, "改量前撤单") { cancelMapped(it, follower) } ?: return true
            waitForCopy("改量原单撤销") { child.frame().entries.none { it.id == follower.id } }
            mirror = null
            check(child.frame().let { it.fills == f.fills && it.clean() }) { "撤单期间账户变化，未重挂" }
            return true
        }
        if (original != desired) {
            if (original.stopLoss == null || (original.takeProfit == null) != (desired.takeProfit == null)) {
                pending("等待挂单保护腿一致")
                return true
            }
            val move = price != original.entryPrice
            val editStop = original.stopLoss != desired.stopLoss
            val profit = if (editStop) original.takeProfit else desired.takeProfit
            mutate(m, f, "修改跟随委托") { id ->
                when {
                    move -> modifyOrder(id, follower.id, follower.version, price)
                    else -> modifyOrderProtection(id, follower.id, follower.version, desired.stopLoss, profit)
                }
            } ?: return true
            waitForCopy("挂单修改未确认") {
                val now = child.frame().entries.singleOrNull { it.id == follower.id }?.request
                now == null || when {
                    move -> now.entryPrice == price
                    else -> now.stopLoss == desired.stopLoss && now.takeProfit == profit
                }
            }
        } else synced("已挂单 · ${binding.second} · 净仓 ${f.net / 100}")
        return true
    }

    private fun mirrored(leader: PendingOrder): OrderRequest? {
        val r = leader.request
        val entry = requireNotNull(r.entryPrice)
        val units = plan.target(r.lotsHundredths, entry, r.stopLoss)
        if (units == 0L) return null
        return attach(OrderRequest(plan.dest.symbol, r.side, r.kind, units, plan.price(entry)), entry, r.stopLoss, r.takeProfit)
    }
}
