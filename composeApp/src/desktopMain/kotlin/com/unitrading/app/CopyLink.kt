package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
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

    fun covered() = protectionIssue(requireStop = true) == null
}

private class Updating : IllegalStateException("券商正在更新持仓")
internal class CopyEndpoint(
    val plugin: BrokerPlugin, val session: AccountSession, val spec: Instrument,
    val queue: CopyWriteQueue, val exits: CopyExitBook = CopyExitBook(), val current: () -> Boolean
) {
    constructor(plugin: BrokerPlugin, session: AccountSession, spec: Instrument, queue: Mutex, current: () -> Boolean) :
        this(plugin, session, spec, CopyWriteQueue(queue), current = current)
    val key = CopyAccount(plugin.descriptor.id, session.account.id)
    val live get() = plugin.descriptor.environment.live
    val ready get() = plugin.copyReady(key.account)
    fun exitReady(f: CopyFrame): Boolean = ready || f.position?.let {
        plugin.copyReady(key.account, CopyLiquidation(key.account, it, f.orders))
    } == true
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

    suspend fun awaitReady(exit: Boolean = false) {
        waitForCopy("交易连接未就绪") { val f = frame(); if (exit) exitReady(f) else ready }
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
    private val protectedExit: (String) -> Unit = {},
    private val onlyManage: (String) -> Unit = {},
    private val confirmedTerminal: suspend (orderId: String, filledLotsHundredths: Long) -> Boolean = { _, _ -> false },
    private val preflightGrowth: suspend (OrderRequest) -> Unit = {},
    private val reconciledFlat: () -> Unit = {},
    private val stillRestricted: () -> Boolean = { false },
    private val stoppedSnapshot: (CopyFrame) -> Unit = {},
    private val requireStop: Boolean = false,
    skipOpenCycle: Boolean = false,
    private val maxDelayMs: Int = 2000,
    private val maxDriftTicks: Int = 4,
    private val onReceipt: (CopyReceipt) -> Unit = {},
    private val onSkipped: (String?, String) -> Unit = { _, _ -> },
    private val onMiss: (List<String>, CopyOperation, String) -> Unit = { _, _, _ -> },
    private val busyChanged: (Boolean) -> Unit = {},
    private val onIntent: (String, String, Boolean) -> Unit = { _, _, _ -> },
    private val cancelledLeg: suspend (CopyEndpoint, String) -> Boolean = { side, id -> side.protectionCancelled(id) },
) {
    private class Flight(
        val id: String, val request: OrderRequest, val before: AccountSnapshot,
        val startNet: Long, val growing: Boolean, val timing: CopyTiming,
    ) {
        val started = System.nanoTime()
        val target = startNet + request.side.direction * request.lotsHundredths
        var resized = 0L
        var cancelRequested = false
        var cancelledForClose = false
        var warned = false
        var filled = 0L
    }

    private var waitingForFlat = skipOpenCycle
    val waitingForNextEntry get() = waitingForFlat
    private val source = CopyLedger(initialMaster.fills, initialMaster.net)
    private val destination = CopyLedger(initialChild.fills)
    private var flight: Flight? = null
    private var lastProtection: Pair<Long?, Long?>? = null
    private var lastLegs: Pair<String?, String?>? = null
    private var expectedProtection: CopyProtectionEdit? = null
    private var opening: OrderRequest? = null
    private var leaderLegs: Pair<String?, String?>? = null
    private var removalSince: Long? = null
    private var editBlocked: String? = null
    private var waiting: Pair<String, Long>? = null
    private var lastSource: CopyFrame? = null
    private var lastChild: CopyFrame? = null
    private var owned = false

    fun holding(previous: CopyHolding?): CopyHolding? {
        if (!owned || flight != null || closingSent || childExit || independent || waitingForFlat ||
            outsideEntry || routeStopped || expectedProtection != null) return null
        val m = lastSource ?: return null
        val f = lastChild ?: return null
        // A disconnect can split a leader's flat snapshot and its fill. Preserve
        // the pre-exit proof only while the follower is still exactly unchanged.
        if (!settled || closingCycle || growthBlocked != null)
            return previous?.takeIf { (m.net == 0L || source.net == 0L) && f == it.follower }
        if (f.net == 0L || m.net != source.net || f.net != destination.net || m.net == 0L ||
            f.net != plan.target(m.net) || f.entries.isNotEmpty() || m.orders.any { it.role == OrderRole.UNRESOLVED }) return null
        return CopyHolding(m, f)
    }

    private var settled = false
    private var closingCycle = false
    private var closingSent = false
    // A child exit must not be bought back from the leader's old fill. Continue
    // watching this delivery until the leader is flat, including partial exits.
    private var childExit = false
    private var independent = false
    private var outsideEntry = false
    private var growthBlocked: String? = null
    private val growth = CopyGrowth(plan)
    private var busy = false
    private var lastTrigger: CopyTrigger? = null
    private var closeTrigger: CopyTrigger? = null
    private var routeStopped = false
    private var rejectedReduction: Long? = null
    private val shrinkAttempts = mutableSetOf<Pair<Long, List<Pair<String, Long>>>>()

    init {
        require(maxDelayMs in COPY_DELAY_RANGE && maxDriftTicks in COPY_DRIFT_RANGE)
        val sourceReady = if (skipOpenCycle) initialMaster.position != null && initialMaster.orders.none { it.role == OrderRole.UNRESOLVED }
            else copyExposure(initialMaster.position != null, initialMaster.orders).leaderReady
        require(sourceReady && initialChild.clean()) {
            "主账户须空仓，跟随账户须空仓且无挂单"
        }
        require(master.live || !child.live) { "模拟账户不能带实盘" }
    }

    private fun external(reason: String): Nothing {
        interference(reason)
        error(reason)
    }

    private fun markBusy(next: Boolean) {
        if (next == busy) return
        busy = next
        busyChanged(next)
    }

    private fun skipGrowth(reason: String) {
        val trigger = growth.trigger ?: return
        onSkipped(trigger.fill.id, reason)
        onMiss(growth.fillIds(), if (destination.net == 0L) CopyOperation.OPEN else CopyOperation.ADD, reason)
        growth.clear()
    }

    private fun manageOnly(reason: String) {
        if (!closingCycle) skipGrowth(reason)
        if (growthBlocked == null) {
            growthBlocked = reason
            onlyManage(reason)
            audit("仅管理持仓 · $reason")
        }
        report("仅管理持仓 · $growthBlocked")
    }

    private fun pending(reason: String, limit: Long = 5000, canExit: Boolean = false) {
        val now = System.nanoTime()
        val start = waiting?.takeIf { it.first == reason }?.second ?: now.also { waiting = reason to it }
        if (start == now && reason.startsWith("主账户")) audit("等待 · $reason")
        val warning = partialWarning()
        if ((now - start) / 1_000_000 >= limit) {
            if (canExit || closingCycle || flight != null)
                return manageOnly("$reason 超时，${warning ?: "请人工核对"}")
            // An unresolved local snapshot is confined to this contract. External
            // interference is handled separately with account-wide isolation.
            error("$reason 超时，${warning ?: "请人工核对"}")
        }
        report(warning ?: "等待 · $reason")
    }

    // A delayed position or connection update must not hide a working order
    // disappearing after partial execution. Keep both the flight and quota.
    private fun partialWarning(): String? {
        val active = flight ?: return null
        val f = lastChild ?: return null
        if (active.filled !in 1 until active.request.lotsHundredths || f.entries.isNotEmpty()) return null
        val net = if (destination.net == f.net) "剩余净仓 ${f.net / 100} 张" else "剩余净仓待确认"
        val warning = "未确认 · 部分成交 · $net，余单未确认，请立即核对持仓与保护"
        if (!active.warned) {
            active.warned = true
            audit("$warning · ${active.id}")
        }
        return warning
    }

    private fun synced(note: String) {
        waiting = null
        growth.clear()
        settled = true
        report(growthBlocked?.let { "仅管理持仓 · $it" } ?: note)
    }

    private fun unchanged(m: CopyFrame, f: CopyFrame) =
        enabled() && master.frame() == m && child.frame() == f

    suspend fun step() {
        if (routeStopped || !enabled()) return
        try { evaluate() }
        catch (_: Updating) {
            settled = false
            pending("券商更新持仓", canExit = destination.net != 0L)
        } finally {
            if (growthBlocked != null || flight == null && expectedProtection == null) markBusy(false)
        }
    }

    // Detect a round trip even if StateFlow coalesces the flat snapshot and the next
    // position has exactly the same account, symbol, side and quantity.
    private fun observe(m: CopyFrame, f: CopyFrame) {
        source.observe(m.fills) sourceFill@{ fill ->
            val net = Math.addExact(source.net, fill.side.direction * fill.lotsHundredths)
            // A reviewed flat follower never catches up to the old position. Observe
            // that cycle through its closing fill, even if the next fill is batched
            // into the same broker snapshot. Only later fills can trigger growth.
            if (waitingForFlat) {
                if (net == 0L) {
                    waitingForFlat = false
                    closingCycle = true
                    closeTrigger = CopyTrigger(fill, firstSeen(fill.id) ?: System.nanoTime())
                }
                return@sourceFill true
            }
            val changed = net.sign != source.net.sign
            val trigger = CopyTrigger(fill, firstSeen(fill.id) ?: System.nanoTime())
            lastTrigger = trigger
            if (changed && source.net != 0L) {
                if (!closingCycle) closeTrigger = trigger
                closingCycle = true
                // Check even a flat follower. It may have an unfilled remainder
                // or an orphaned bracket. Leader entries remain untouched.
                if (!f.clean() || flight != null) {
                    val note = "主账户平仓 · 跟随核对中 · ${residual(f)}"
                    report(note)
                    audit(note)
                }
            }
            growth.observe(source.net, net, trigger)
            true
        }
        val active = flight
        try {
            destination.observe(f.fills) { fill ->
                if (active != null && fill.orderId == active.id && fill.side == active.request.side &&
                    fill.lotsHundredths <= active.request.lotsHundredths - active.filled) {
                    if (active.growing && active.startNet == 0L) owned = true
                    active.filled += fill.lotsHundredths
                    audit(active.timing.receipt(fill, active.filled, active.request.lotsHundredths))
                } else {
                    if (active != null && fill.orderId == active.id)
                        external("复制成交方向或数量异常，请核对")
                    owned = false
                    val before = destination.net
                    val next = Math.addExact(before, fill.side.direction * fill.lotsHundredths)
                    val exit = before != 0L && before.sign.toLong() != fill.side.direction
                    if (exit) {
                        childExit = true
                        val reason = ownProtection(fill) ?: "子账户独立减仓"
                        audit("$reason 已成交 · 剩余净仓 ${next / 100} 张，继续核对，不补仓")
                        // The broker can replace both linked legs during a partial exit.
                        lastLegs = null
                        lastProtection = null
                        opening = null
                    }
                    if (!exit || next != 0L && next.sign != before.sign) {
                        independent = true
                        // A broker may resize or replace a bracket on an external
                        // add. Validate the current coverage after trimming excess.
                        lastProtection = null
                        lastLegs = null
                        audit("子账户独立开仓 · 净仓 ${next / 100} 张，核对复制目标")
                    }
                }
                true
            }
        } catch (e: IllegalArgumentException) {
            external(e.message ?: "跟随成交记录异常，请核对")
        }
        val foreign = f.entries.any { it.id != active?.id }
        if (foreign && !outsideEntry) audit("子账户存在外部挂单，等待成交或撤单，不复制该挂单")
        outsideEntry = foreign
        if (active != null && f.entries.any { it.id == active.id && (it.request.side != active.request.side ||
                it.request.kind != OrderKind.MARKET || it.request.lotsHundredths != active.request.lotsHundredths) })
            external("跟随委托已变化，请核对")
    }

    /** Require a previously verified linked leg, an opposite fill and no crossing
     * of the owned net. A matching price alone never identifies an exit. */
    private fun ownProtection(fill: Execution): String? {
        val legs = lastLegs ?: return null
        if (fill.orderId.isBlank() || fill.side.direction == destination.net.sign.toLong() ||
            fill.lotsHundredths > abs(destination.net)) return null
        return when (fill.orderId) {
            legs.first -> "止损"
            legs.second -> "止盈"
            else -> null
        }
    }

    private fun resetPosition() {
        owned = false
        shrinkAttempts.clear()
        leaderLegs = null
        opening = null
        editBlocked = null
        removalSince = null
        rejectedReduction = null
        lastProtection = null
        lastLegs = null
        expectedProtection = null
    }

    private fun stopForReview(note: String, f: CopyFrame) {
        stoppedSnapshot(f)
        routeStopped = true
        audit(note)
        protectedExit(note)
    }

    private fun residual(f: CopyFrame) = "净仓 ${f.net / 100} 张 · 入场挂单 ${f.entries.size} 笔" +
        " · 保护单 ${f.orders.count { it.isProtection }} 笔 · 待核对 ${f.orders.count { it.role == OrderRole.UNRESOLVED }} 笔" +
        flight?.let { " · 在途 ${it.id}" }.orEmpty()

    private fun finishClose(f: CopyFrame) {
        if (!closingCycle) return
        check(f.clean() && destination.net == 0L && flight == null) { "平仓后请核对 · ${residual(f)}" }
        // The previous rejected entry no longer owns a position. Preserve any
        // genuinely new leader entry that arrived in the same snapshot.
        if (growthBlocked != null) {
            growthBlocked = null
            rejectedReduction = null
            reconciledFlat()
        }
        resetPosition()
        childExit = false
        independent = false
        val context = if (closeTrigger == null) "独立仓平仓" else "主账户平仓"
        val note = if (stillRestricted()) "$context · 跟随已核对空仓 · 账户仍受限，请核对后重启复制组"
            else "$context · 跟随已核对空仓，无挂单和保护单，继续复制"
        report(note)
        audit(note)
        closingCycle = false
        closeTrigger = null
    }

    private suspend fun evaluate() {
        val m = master.frame()
        val f = child.frame()
        if (settled && m == lastSource && f == lastChild) return
        settled = false
        lastSource = m
        lastChild = f
        observe(m, f)
        if (routeStopped) return
        val active = flight
        if (destination.net != f.net) return pending("跟随持仓与逐笔成交一致",
            canExit = destination.net != 0L || f.net != 0L)
        // A protective fill can arrive before the partial entry is fully settled.
        if (active != null && active.filled > 0L && opening != null && f.protectionIssue() == null) {
            val p = requireNotNull(f.position)
            // A later partial may report the other leg. Never forget a verified ID
            // or take ownership of a protective order the entry did not request.
            val order = active.request
            lastLegs = (lastLegs?.first ?: p.stopLossOrderId?.takeIf { order.stopLoss != null }) to
                (lastLegs?.second ?: p.takeProfitOrderId?.takeIf { order.takeProfit != null })
        }
        if (!independent && !childExit && active != null && active.growing && active.startNet != 0L &&
            active.filled > active.resized && child.plugin is RithmicBroker && enabled() &&
            active.before.positions.any { it.symbol == plan.dest.symbol && (it.stopLossOrderId != null || it.takeProfitOrderId != null) }) {
            // Confirm every actual partial fill. Do not wait for the full add-on before
            // scheduling the broker's stop-first resize for the newly exposed quantity.
            val ok = child.plugin.confirmCopiedGrowth(child.key.account, active.before, plan.dest.symbol, active.id,
                CopyWriteFence { enabled() })
            if (ok) active.resized = active.filled
            else if (f.protectionIssue() != null && child.frame() == f) manageOnly("加仓保护数量未确认，请立即核对")
        }
        // Position and execution streams are independent. A flat position can precede
        // its fill by seconds. Keep ownership of the existing net, without predicting
        // a fill or permitting a new entry during the gap.
        if (source.net != m.net) return pending("主仓与逐笔成交一致", canExit = f.net != 0L)
        val exiting = f.net != 0L && (closingCycle || waitingForFlat || m.net.sign != f.net.sign)
        if (!master.ready || !(if (exiting) child.exitReady(f) else child.ready))
            return pending("交易通道就绪", 15000, canExit = f.net != 0L)
        val target = try { plan.target(m.net) } catch (limit: CopyLimitExceeded) {
            manageOnly(requireNotNull(limit.message))
            f.net
        }
        if (active != null && !settleFlight(active, m, f, target)) return
        if (f.orders.any { it.role == OrderRole.UNRESOLVED }) return pending("确认跟随委托归属", canExit = f.net != 0L)
        if (f.position == null && f.orders.any { it.isProtection }) return pending("保护单清理")
        val actual = f.position
        // Require a complete book and a matching fill ledger on BOTH accounts.
        // One writer handles normal exits, partial protection and outside exposure.
        if (actual != null && (closingCycle || waitingForFlat || m.net.sign != f.net.sign || target == 0L)) {
            if (m.net == 0L) closingCycle = true
            if (!closingCycle && m.net != 0L) waitingForFlat = true
            close(m, f)
            return
        }
        val trimSurplus = independent && actual != null && abs(f.net) > abs(target) && rejectedReduction == null
        if (outsideEntry && !trimSurplus) {
            skipGrowth("子账户仍有外部挂单")
            return synced("子账户外部挂单待成交或撤销")
        }
        finishClose(f)
        if (actual == null && (childExit || waitingForFlat)) {
            resetPosition()
            independent = false
            childExit = false
            waitingForFlat = m.net != 0L
            skipGrowth("子账户已独立退出，本轮不补仓")
            if (waitingForFlat) return synced("子账户已空仓 · 等待主账户平仓后新开仓")
        }
        if (childExit && actual != null) manageOnly("子账户部分退出，继续管理剩余净仓 ${f.net / 100} 张，主账户平仓后恢复")
        if (trimSurplus) {
            audit("独立加仓 · 仅减超额 ${abs(f.net - target) / 100} 张，保留复制目标 ${target / 100} 张")
            submitDelta(m, f, target, false)
            return
        }
        independent = false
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
        val p = m.position ?: return synced("同步 · 空仓")
        if (target == 0L) return synced("未复制 · 复制目标超出上限")
        val increasing = abs(target) > abs(f.net)
        // Never retry a failed reduction against an unchanged target. Continue
        // managing linked protection and permit further reductions or a full exit.
        val priorTarget = rejectedReduction
        if (abs(target) < abs(f.net) && (priorTarget == null || abs(target) < abs(priorTarget))) {
            submitDelta(m, f, target, false)
            return
        }
        editBlocked?.let { return manageOnly(it) }
        if (actual != null) {
            f.protectionIssue()?.let {
                shrinkSurplus(f, actual)
                return pending("跟随账户$it，请核对", 12000, canExit = true)
            }
            shrinkAttempts.clear()
            // Brackets may arrive after the position. Never submit a second set
            // because the first snapshot did not contain all requested legs.
            opening?.let { order ->
                if (order.stopLoss == null && actual.stopLoss != null || order.takeProfit == null && actual.takeProfit != null)
                    external("跟随账户出现非复制交易的保护单，请核对")
                if (order.stopLoss != null && actual.stopLoss == null || order.takeProfit != null && actual.takeProfit == null)
                    return pending("跟随开仓保护单回报未齐，未重复提交", 12000, canExit = true)
                opening = null
            }
            expectedProtection?.let { edit ->
                if (!edit.confirmed(actual) { cancelledLeg(child, it) })
                    return pending("${edit.label}回报未确认，未重发", canExit = true)
                expectedProtection = null
                audit("${edit.label}已确认")
            }
            lastProtection = levels
            lastLegs = actual.copyLegs
        }
        m.protectionIssue(requireStop)?.let {
            removalSince = null
            return pending("主账户$it，暂不跟随开仓或加仓", canExit = true)
        }
        // Confirm the prior leader leg was actually cancelled. During a native
        // cancel/replace the app can briefly show neither stop nor target.
        val removed = listOfNotNull(leaderLegs?.first?.takeIf { p.stopLoss == null },
            leaderLegs?.second?.takeIf { p.takeProfit == null })
        if (removed.isNotEmpty() && actual != null) {
            if (removed.any { !cancelledLeg(master, it) })
                return pending("主账户保护单撤销未确认，保留跟随保护", canExit = true)
            if (master.plugin.capabilities.ocoProtection) {
                val since = removalSince ?: System.nanoTime().also { removalSince = it }
                if (System.nanoTime() - since < 500_000_000L)
                    return pending("核对主账户是否正在重建保护单", canExit = true)
            }
            if (!unchanged(m, f)) return
        }
        removalSince = null
        leaderLegs = p.copyLegs
        val desired = plan.protection(p.stopLoss, p.takeProfit)
        if (actual != null && levels != desired) {
            val edit = f.nextProtectionEdit(desired, child.plugin.capabilities)
                ?: return manageOnly(if (actual.stopLoss != null) "该通道无法安全修改保护，已保留止损，请核对"
                    else "保护单暂不可安全调整，请核对")
            val priority = if (actual.stopLoss != edit.levels.first || edit.replaceSingle) CopyPriority.STOP
                else CopyPriority.TARGET
            val result = mutate(m, f, edit.label, priority, replacement = edit.takeIf { it.replaceSingle }) { id ->
                val leg = edit.cancel
                if (leg == null) modifyProtection(id, actual.id, actual.version, edit.levels.first, edit.levels.second)
                else if (this is GuardedAccountSession) cancelReviewedOrder(id, leg)
                else cancelOrder(id, leg.id)
            } ?: return
            if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) {
                // A replacement can already have cancelled its old leg. Do not
                // retry against a changed book or abandon a verified exit.
                val reason = "${edit.label}未确认，已停止调整，请立即核对 · ${result.message.take(100)}"
                editBlocked = reason
                expectedProtection = edit
                return manageOnly(reason)
            }
            expectedProtection = edit
            waiting = null
            return
        }
        if (increasing && growthBlocked == null) return submitDelta(m, f, target, true)
        if (increasing) skipGrowth(requireNotNull(growthBlocked))
        synced("同步 · ${target / 100} 张" + if (p.stopLoss == null) " · 无止损" else "")
    }

    // A protective order can appear after the position update. Repair only an
    // oversized linked exit. Broker linkage, net, price and permission are checked
    // again at transport admission. Do not retry the same discrepancy every tick.
    private suspend fun shrinkSurplus(f: CopyFrame, p: Position) {
        val broker = child.plugin as? CopyTradingAccess ?: return
        if (!owned || expectedProtection != null || f.entries.isNotEmpty()) return
        val request = opening
        if (request != null && f.orders.any { leg ->
                leg.role == OrderRole.STOP_LOSS && request.stopLoss != leg.request.entryPrice ||
                    leg.role == OrderRole.TAKE_PROFIT && request.takeProfit != leg.request.entryPrice
            }) return
        if (f.orders.none { leg ->
                leg.isProtection && leg.positionId == p.id &&
                    leg.request.lotsHundredths - leg.filledLotsHundredths > p.lotsHundredths
            }) return
        val sizes = f.orders.map { it.id to it.request.lotsHundredths - it.filledLotsHundredths }.sortedBy { it.first }
        val attempt = f.net to sizes
        if (attempt in shrinkAttempts) return
        val job = currentCoroutineContext().job
        val fence = CopyWriteFence {
            job.isActive && enabled() && child.current() && master.current() &&
                child.session.state.value.let { now ->
                    now.accountId == child.key.account && now.holdingsComplete &&
                        now.positions.singleOrNull { it.symbol == p.symbol }?.let {
                            it.id == p.id && it.net == p.net && it.entryPrice == p.entryPrice && it.openedAtMs == p.openedAtMs
                        } == true && now.executions.filter { it.symbol == p.symbol } == f.fills
                }
        }
        if (broker.shrinkCopyProtection(child.key.account, p, fence)) {
            shrinkAttempts.add(attempt)
            audit("保护数量超过净仓，按实际剩余 ${p.lotsHundredths / 100} 张核对缩量")
        }
    }

    /** True only when this order has no working remainder and its accounted fills are final. */
    private suspend fun settleFlight(active: Flight, m: CopyFrame, f: CopyFrame, target: Long): Boolean {
        val working = f.entries.singleOrNull { it.id == active.id }
        val full = active.filled == active.request.lotsHundredths
        // Disappearance alone, or an accepted cancel request, is not a final
        // report. Wait for the terminal quantity to agree with the owned fills.
        if (working == null && (full || confirmedTerminal(active.id, active.filled))) {
            if (!unchanged(m, f)) return false
            flight = null
            if (active.growing) settledOrder(active.id)
            if (!full && active.cancelledForClose && closingCycle) {
                audit("主账户平仓 · 复制订单的未成交部分已撤销并核对 · ${active.id}")
            } else if (!full) {
                if (!active.growing) rejectedReduction = active.target
                val reason = "委托余量已终止，成交 ${active.filled / 100}/${active.request.lotsHundredths / 100} 张，禁止追单"
                // A remainder no longer wanted after a leader reduction/close
                // is not a missed entry. Only count a confirmed shortfall once.
                if (!closingCycle && target.sign == active.target.sign && abs(target) > abs(f.net) && active.growing) {
                    onSkipped(active.timing.masterId, reason)
                    active.timing.missed(reason, onMiss)
                } else if (!active.growing && !closingCycle) active.timing.missed(reason, onMiss)
                manageOnly(reason)
            }
            return true
        }
        val elapsed = (System.nanoTime() - active.started) / 1_000_000
        val obsolete = closingCycle || childExit || target.sign != active.target.sign || abs(target) < abs(active.target) ||
            m.net.sign != active.target.sign || growthBlocked != null
        if (active.growing && !active.cancelRequested && working != null && !full && (obsolete || elapsed >= 2000)) {
            val result = mutate(m, f, "撤销复制订单的未成交部分", CopyPriority.CANCEL) { id ->
                if (this is GuardedAccountSession) cancelReviewedOrder(id, working) else cancelOrder(id, working.id)
            } ?: return false
            active.cancelRequested = true
            active.cancelledForClose = closingCycle && result.accepted && result.outcome == CommandOutcome.ACCEPTED
            // A rejected cancellation can race a fill or a venue cancellation.
            // Keep reconciling this ID, without resending or releasing quota.
            if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED)
                manageOnly("撤单结果未确认，剩余净仓 ${f.net / 100} 张，请立即核对 · ${result.message.take(80)}")
            return false
        }
        if (elapsed >= 10000) {
            // Retain the flight while waiting for late fills or terminal evidence.
            // A delayed confirmation still permits a verified exit.
            manageOnly("市价复制单成交或撤销未确认，剩余净仓 ${f.net / 100} 张，请立即核对持仓与保护，禁止追单")
            return false
        }
        report(partialWarning() ?: if (active.cancelRequested)
            "未确认 · 撤销余单待核对，剩余净仓 ${f.net / 100} 张"
        else "等待 · 市价复制单已成交 ${active.filled / 100}/${active.request.lotsHundredths / 100} 张")
        return false
    }

    private fun marketProblem(order: OrderRequest): String? {
        val seen = growth.trigger?.seen ?: return "未收到主账户新成交"
        if (System.nanoTime() - seen > maxDelayMs * 1_000_000L) {
            val bound = if (maxDelayMs % 1000 == 0) "${maxDelayMs / 1000} 秒" else "$maxDelayMs 毫秒"
            return "成交延迟超过 $bound，未追单"
        }
        val q = child.plugin.market.value.quotes[order.symbol] ?: return "缺少跟随合约报价"
        val quote = if (order.side == Side.BUY) q.ask else q.bid
        if (!growth.within(quote, maxDriftTicks)) return "报价偏离主账户本次均价或末笔成交超过 $maxDriftTicks 跳，未追单"
        return null
    }

    private fun growthProblem(order: OrderRequest) = marketProblem(order) ?: guardGrowth(order)

    // A changed LIVE balance can require a new capacity check. Never hold the
    // order queue during this call, or reuse a decision made before suspension.
    private suspend fun preflight(order: OrderRequest): String? {
        marketProblem(order)?.let { return it }
        val elapsed = (System.nanoTime() - requireNotNull(growth.trigger).seen) / 1_000_000L
        return try {
            if (withTimeoutOrNull(maxDelayMs - elapsed) { preflightGrowth(order); true } == true) null
            else "额度核对超时，未追单"
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            "额度核对失败，未追单 · ${e.message.orEmpty().take(100)}"
        }
    }

    private fun timing(trigger: CopyTrigger?, action: CopyOperation): CopyTiming {
        val growing = action == CopyOperation.OPEN || action == CopyOperation.ADD
        val basis = if (growing) growth.average() else trigger?.fill?.price?.toBigDecimal()
            ?.movePointRight(plan.dest.priceDecimals - plan.source.priceDecimals)
        return CopyTiming(trigger, plan.dest, basis, onReceipt, action,
            if (growing) growth.fillIds() else listOfNotNull(trigger?.fill?.id))
    }

    // A definite rejection leaves the original position under management. Suppress
    // this reduction target only. A later smaller target, SL/TP or full close is safe.
    private fun reductionFailed(target: Long, reason: String) {
        rejectedReduction = target
        if (!independent) lastTrigger?.let { onMiss(listOf(it.fill.id), CopyOperation.REDUCE, reason) }
        val note = "减仓未通过，目标 ${target / 100} 张，不重复提交，继续管理保护和平仓 · ${reason.take(100)}"
        if (growthBlocked != null) audit(note)
        manageOnly(note)
    }

    private suspend fun submitDelta(m: CopyFrame, f: CopyFrame, target: Long, growing: Boolean) {
        val delta = target - f.net
        val side = if (delta > 0) Side.BUY else Side.SELL
        val protection = if (f.position == null) plan.protection(m.position?.stopLoss, m.position?.takeProfit) else null
        val order = OrderRequest(plan.dest.symbol, side, OrderKind.MARKET, abs(delta),
            stopLoss = protection?.first, takeProfit = protection?.second)
        markBusy(true)
        val action = when {
            !growing && independent -> CopyOperation.REPAIR
            !growing -> CopyOperation.REDUCE
            f.position == null -> CopyOperation.OPEN
            else -> CopyOperation.ADD
        }
        val timing = timing(if (growing) growth.trigger else lastTrigger.takeUnless { independent }, action)
        if (growing) {
            if (!unchanged(m, f)) return
            val problem = preflight(order)
            if (!enabled()) return
            if (problem != null) return manageOnly(problem)
            if (!unchanged(m, f)) return
            timing.enqueue()
        }
        val priority = when {
            !growing -> CopyPriority.REDUCE
            f.position == null -> CopyPriority.ENTRY
            else -> CopyPriority.ADD
        }
        child.awaitReady()
        child.queue.withLock(priority) {
            if (!child.ready || !master.ready || !unchanged(m, f)) return
            if (growing) growthProblem(order)?.let { return manageOnly(it) }
            val session = child.session
            // Preview is local. All cached limits are checked again at the send gate.
            val check = (child.plugin as? CopyTradingAccess)?.previewCopy(child.key.account, order)
                ?: session.preview(order)
            if (!check.valid) {
                val reason = check.errors.firstOrNull() ?: "委托预检失败"
                if (growing) return manageOnly(reason)
                return reductionFailed(target, reason)
            }
            if (!unchanged(m, f)) return
            val before = session.state.value
            val id = requestId()
            val job = currentCoroutineContext().job
            val fence = CopyWriteFence {
                job.isActive && unchanged(m, f) && (!growing || growthProblem(order) == null)
            }
            val protectionNote = if (growing && f.position == null && order.stopLoss == null) " · 无止损" else ""
            audit("提交 ${order.kind} ${order.side} ${order.lotsHundredths / 100} 张$protectionNote · $id")
            fun authorized(): Boolean {
                if (fence.allowsSend()) return true
                if (growing && unchanged(m, f)) manageOnly("发送前额度或报价变化，未追单")
                return false
            }
            if (!authorized()) return
            val label = when (priority) {
                CopyPriority.ENTRY -> "开仓"
                CopyPriority.ADD -> "加仓"
                else -> "减仓"
            }
            try {
                onIntent(id, label, growing)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (growing) return manageOnly("无法保存复制指令，未增加持仓")
                audit("减仓记录保存失败，请核对委托")
            }
            if (!authorized()) return
            val result = try {
                withContext(CopyOrderOrigin + fence) {
                    timing.dispatch()
                    session.placeOrder(id, order)
                }.also { timing.acknowledge() }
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
                if (!growing) {
                    if (result.outcome == CommandOutcome.NOT_SENT && !unchanged(m, f)) return
                    return reductionFailed(target, result.message)
                }
                if (result.outcome != CommandOutcome.NOT_SENT) rejected(result.message)
                return manageOnly("开仓未通过 · ${result.message.take(100)}")
            }
            val orderId = result.requireCopyAccepted() ?: run {
                rejected("券商未返回订单编号")
                external("券商未返回订单编号，暂停核对")
            }
            flight = Flight(orderId, order, before, f.net, growing, timing)
            if (growing && f.position == null) opening = order
            if (growing) {
                growth.clear()
                submitted(orderId, order)
            }
            audit("已受理 · $id → $orderId")
        }
    }

    private suspend fun mutate(m: CopyFrame, f: CopyFrame, note: String, priority: CopyPriority,
                               replacement: CopyProtectionEdit? = null,
                               write: suspend AccountSession.(String) -> TradeResult): TradeResult? {
        markBusy(true)
        val exit = priority == CopyPriority.CLOSE
        child.awaitReady(exit)
        return child.queue.withLock(priority) {
            if (!(if (exit) child.exitReady(f) else child.ready) || !master.ready || !unchanged(m, f)) return@withLock null
            val id = requestId()
            val job = currentCoroutineContext().job
            val valid = { job.isActive && unchanged(m, f) }
            val fence = when {
                priority == CopyPriority.CLOSE -> CopyWriteFence(valid) { job.isActive && enabled() && child.frame().position == null }
                replacement != null -> CopyWriteFence(valid = {
                    job.isActive && enabled() && master.frame() == m && child.frame().let {
                        it == f || replacement.afterReplacementCancel(f, it)
                    }
                }, cleanup = valid) // cancellation itself must match the original leg exactly
                else -> CopyWriteFence(valid)
            }
            audit("$note · $id")
            if (!valid()) return@withLock null
            onIntent(id, note, false)
            if (!valid()) return@withLock null
            val result = withContext(CopyOrderOrigin + fence) { child.session.write(id) }
            // A newer net while queued requires a fresh decision. Only NOT_SENT is
            // proof that nothing went to the wire. Never replay uncertain requests.
            result.takeUnless { replacement == null && it.outcome == CommandOutcome.NOT_SENT && !valid() }
        }
    }

    private suspend fun close(m: CopyFrame, f: CopyFrame) {
        check(!closingSent) { "平仓结果未确认，禁止重发，请人工核对" }
        val position = requireNotNull(f.position)
        val trigger = closeTrigger ?: lastTrigger.takeUnless { independent || waitingForFlat }
        val timing = timing(trigger, if (trigger == null) CopyOperation.REPAIR else CopyOperation.CLOSE)
        val result = mutate(m, f, "平仓", CopyPriority.CLOSE) {
            closingSent = true
            timing.dispatch()
            val receipt = child.exits.close(child.key, this, it, position)
            timing.acknowledge()
            if (receipt.outcome == CommandOutcome.NOT_SENT) closingSent = false
            receipt
        } ?: return
        // A close may have filled even when its response (or a subsequent
        // protection cleanup) is unknown. Observe only, never send another exit.
        val uncertain = result.outcome == CommandOutcome.UNKNOWN
        if (uncertain) {
            val note = "平仓回执待核对，等待成交、空仓和挂单清理，不重复平仓 · ${result.message.take(100)}"
            report(note)
            audit(note)
        } else {
            if (!result.accepted || result.outcome != CommandOutcome.ACCEPTED) timing.missed(result.message, onMiss)
            result.requireCopyAccepted()
        }
        val old = f.fills.mapTo(hashSetOf()) { it.id }
        val exitId = result.exitOrder(position)
        var warned = false
        var confirmed: CopyFrame? = null
        var prefix: List<Execution>? = null
        waitForCopy("平仓尚未确认，已停止该合约，禁止重发") {
            val frame = child.frame()
            if (!frame.clean() && !warned) {
                warned = true
                val note = "平仓回报待核对 · ${residual(frame)}"
                report(note)
                audit(note)
            }
            if (!child.exitReady(f)) return@waitForCopy false
            val exits = frame.closingFills(position, old, exitId) ?: return@waitForCopy false
            confirmed = frame
            prefix = exits
            true
        }
        val after = requireNotNull(confirmed)
        val exits = requireNotNull(prefix)
        var closed = 0L
        var hit: String? = null
        var unattributed = false
        destination.observe(exits) { fill ->
            if (fill.side == position.side || fill.lotsHundredths > abs(f.net) - closed)
                external("平仓时出现其他成交，请核对")
            closed += fill.lotsHundredths
            val leg = ownProtection(fill)
            when {
                leg != null -> hit = leg
                exitId != null && fill.orderId.isNotBlank() && fill.orderId != exitId ->
                    external("平仓订单编号与成交不符，可能存在外部交易，请核对")
                uncertain && (exitId == null || fill.orderId != exitId) -> unattributed = true
                else -> audit(timing.receipt(fill, closed, abs(f.net)))
            }
            true
        }
        check(destination.net == 0L) { "平仓成交与仓位不一致" }
        child.exits.reconcile(CopyRouteKey(child.key, position.symbol), after)
        closingSent = false
        // A full, ID-matched exit can precede another independent fill in the
        // same snapshot. Leave the tail for observe(), never reuse the old close.
        if (!after.clean() && !unattributed) {
            resetPosition()
            audit("已核对原平仓成交，继续处理后续独立成交或挂单")
            return
        }
        if (unattributed) {
            stopForReview("已空仓，平仓回执不明且成交来源待核对。本合约已暂停，未重发平仓", after)
            return
        }
        if (uncertain && hit == null) audit("平仓已复核 · 成交编号和数量一致，跟随空仓且无剩余委托")
        if (hit != null) audit("$hit 已成交，已核对空仓")
        if (closingCycle) finishClose(after) else resetPosition()
        independent = false
        childExit = false
    }
}
