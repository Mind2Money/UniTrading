package com.unitrading.broker

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Quantities in the model are hundredths. Both native modify APIs take total contracts. */
data class ProtectionShrink(val account: String, val position: Position, val order: PendingOrder,
    val total: Long, val requestId: String)

/**
 * Driven only by a live change in signed net position, never by an order submission,
 * a startup snapshot, a fill prediction or a replay. State belongs to the adapter mutex.
 * Corrections are serial through the adapter's ordinary command/acknowledgement barrier.
 */
class ProtectionResizer(
    private val scope: CoroutineScope,
    private val mutex: Mutex,
    private val snapshot: (String) -> AccountSnapshot?,
    private val ready: (String) -> Boolean,
    private val linked: (String, List<PendingOrder>) -> Boolean,
    private val modify: suspend (ProtectionShrink) -> TradeResult,
    private val warn: (String, String) -> Unit,
    private val allowLateExitFills: Boolean = false,
) {
    private class Plan(
        val account: String,
        val position: Position,
        val legs: Map<String, PendingOrder>,
        val trackCoverage: Boolean,
        val increasing: Boolean,
        // Only quantities handed to the wire may arrive late after a newer net position.
        val dispatched: MutableMap<String, Long>,
        val fence: CopyWriteFence?,
        // A previous partial fill of the very same confirmed copy basket can
        // already have resized one or both legs when the next fill arrives.
        val priorCoverage: Long?,
        val copyReady: (() -> Boolean)? = null,
    )
    private val PendingOrder.remaining get() = request.lotsHundredths - filledLotsHundredths
    private fun Plan.needsEdit(order: PendingOrder) = order.remaining > position.lotsHundredths ||
        (trackCoverage && order.remaining < position.lotsHundredths)

    private fun sameLeg(a: PendingOrder, b: PendingOrder) = a.id == b.id && a.role == b.role &&
        a.ocoGroup == b.ocoGroup && a.request.kind == b.request.kind && a.request.side == b.request.side

    /** Called at the very last transport gate with the account mutex held. */
    fun dispatched(write: ProtectionShrink) {
        val plan = plans[write.account to write.position.id] ?: return
        if (plan.position === write.position) plan.dispatched[write.order.id] = write.total * 100
    }

    // Keep simultaneous subaccounts from both passing the idle check before the first
    // command has registered its acknowledgement. Never hold the state lock across I/O.
    private val dispatch = Mutex()
    private val plans = mutableMapOf<Pair<String,String>, Plan>()
    private val session = kotlin.random.Random.nextLong().toULong().toString(16)
    private var serial = 0L

    fun reset() = plans.clear()

    private fun legs(state: AccountSnapshot, p: Position) = state.orders.filter {
        it.positionId == p.id && it.request.symbol == p.symbol && it.request.side != p.side &&
            (it.role == OrderRole.STOP_LOSS || it.role == OrderRole.TAKE_PROFIT)
    }

    /** Called while the adapter holds its state mutex. Replacing a plan invalidates even queued writes. */
    fun changed(before: AccountSnapshot, after: AccountSnapshot, positionId: String) =
        changed(before, after, positionId, followGrowth = false)

    /** Opt in per adapter. An intentionally partial bracket must never be scaled up. */
    fun changed(before: AccountSnapshot, after: AccountSnapshot, positionId: String, followGrowth: Boolean) =
        changed(before, after, positionId, followGrowth, null)

    /** A paused Copy worker withdraws permission for unsent follower-only growth adjustments. */
    fun changed(before: AccountSnapshot, after: AccountSnapshot, positionId: String,
                followGrowth: Boolean, fence: CopyWriteFence?, priorCoverage: Long? = null,
                copyReady: (() -> Boolean)? = null) {
        if (before.accountId != after.accountId) return
        val account = before.accountId
        val key = account to positionId
        val old = before.positions.singleOrNull { it.id == positionId }
        val p = after.positions.singleOrNull { it.id == positionId }
        if (old == null || p == null || old.side != p.side || old.symbol != p.symbol ||
            (!followGrowth && p.lotsHundredths > old.lotsHundredths)) {
            plans.remove(key)
            return
        }
        if (old.lotsHundredths == p.lotsHundredths) return
        val ongoing = plans.remove(key)
        if (p.lotsHundredths <= 0 || p.lotsHundredths % 100 != 0L) return
        val prior = legs(before, old)
        if (prior.isEmpty()) return
        val increasing = p.lotsHundredths > old.lotsHundredths
        val sameSet = ongoing != null && ongoing.legs.size == prior.size &&
            prior.all { leg -> ongoing.legs[leg.id]?.let { sameLeg(it, leg) } == true }
        val pending = if (sameSet) ongoing.dispatched.toMutableMap() else mutableMapOf()
        val full = followGrowth && prior.all { leg ->
            leg.filledLotsHundredths == 0L && leg.remaining > 0 &&
                (leg.remaining == old.lotsHundredths || leg.remaining == p.lotsHundredths ||
                    (sameSet && ongoing.trackCoverage &&
                        (leg.remaining == ongoing.legs.getValue(leg.id).remaining || leg.remaining == pending[leg.id])))
        }
        if (prior.all { it.remaining == p.lotsHundredths } && pending.isEmpty()) return
        if (prior.size > 2 || prior.distinctBy { it.role }.size != prior.size ||
            (increasing && !full) || prior.any { it.remaining > old.lotsHundredths &&
                it.remaining > p.lotsHundredths && !sameSet }) {
            warn(account, "${p.symbol} 仓位变化后保护单归属或数量不明确，请核对。")
            return
        }
        if (!full && prior.none { it.remaining > p.lotsHundredths }) return
        val plan = Plan(account, p, prior.associateBy { it.id }, full, increasing, pending, fence, priorCoverage, copyReady)
        plans[key] = plan
        scope.launch { run(key, plan) }
    }

    /** A live order can arrive AFTER the net-position event. Copy can request a
     * second look once the fill ledger agrees. Never expand, invent a leg, take
     * over an active native plan or touch an unbound/ambiguous order. */
    fun shrinkCopy(account: String, p: Position, fence: CopyWriteFence, available: () -> Boolean): Boolean {
        val key = account to p.id
        val state = snapshot(account) ?: return false
        if (key in plans || state.accountId != account || !state.holdingsComplete || !available() ||
            state.positions.singleOrNull { it.symbol == p.symbol } != p || p.lotsHundredths <= 0 ||
            p.lotsHundredths % 100 != 0L || !fence.allowsSend()) return false
        val exits = legs(state, p)
        if (exits.size !in 1..2 || exits.distinctBy { it.role }.size != exits.size ||
            exits.distinctBy { it.id }.size != exits.size || exits.none { it.remaining > p.lotsHundredths } ||
            exits.any { it.id.isBlank() || it.remaining <= 0L ||
                it.request.kind != (if (it.role == OrderRole.STOP_LOSS) OrderKind.STOP else OrderKind.LIMIT) } ||
            state.orders.any { it.request.symbol == p.symbol && it !in exits }) return false
        val plan = Plan(account, p, exits.associateBy { it.id }, false, false, mutableMapOf(), fence, null, available)
        if (current(plan) == null) return false
        plans[key] = plan
        scope.launch { run(key, plan) }
        return true
    }

    // A net reduction may reach us before the matching exit fill. Keep the same
    // linked bracket, and only shrink excess. Never grow a partially filled leg.
    private fun lateReduction(plan: Plan, leg: PendingOrder, baseline: PendingOrder): Boolean =
        allowLateExitFills && !plan.increasing && plan.fence == null &&
            leg.filledLotsHundredths > baseline.filledLotsHundredths &&
            leg.request.lotsHundredths <= baseline.request.lotsHundredths &&
            leg.remaining >= plan.position.lotsHundredths

    private fun current(plan: Plan): List<PendingOrder>? {
        val state = snapshot(plan.account) ?: return null
        if (!state.holdingsComplete || state.accountId != plan.account) return null
        val p = state.positions.singleOrNull { it.id == plan.position.id } ?: return null
        if (p.side != plan.position.side || p.symbol != plan.position.symbol || p.lotsHundredths != plan.position.lotsHundredths) return null
        val orders = legs(state,p)
        if (plan.copyReady != null && !plan.trackCoverage && (orders.size != plan.legs.size ||
            state.orders.any { it.request.symbol == p.symbol && it !in orders } ||
            orders.any { order ->
                val original = plan.legs[order.id]
                original == null || order.createdAtMs != original.createdAtMs ||
                    order.request.entryPrice != original.request.entryPrice
            })) return null
        if (plan.trackCoverage && orders.size != plan.legs.size) return null
        if (orders.any { leg ->
            val baseline = plan.legs[leg.id]
            baseline == null || !sameLeg(baseline, leg) ||
                (if (plan.trackCoverage && !lateReduction(plan, leg, baseline)) {
                    leg.filledLotsHundredths != 0L || leg.remaining <= 0 ||
                        (leg.remaining != baseline.remaining && leg.remaining != p.lotsHundredths &&
                            leg.remaining != plan.priorCoverage && leg.remaining != plan.dispatched[leg.id])
                } else leg.request.lotsHundredths > baseline.request.lotsHundredths) ||
                leg.filledLotsHundredths < baseline.filledLotsHundredths ||
                leg.filledLotsHundredths !in 0..leg.request.lotsHundredths ||
                leg.request.lotsHundredths % 100 != 0L || leg.filledLotsHundredths % 100 != 0L ||
                (leg.request.entryPrice ?: 0) <= 0L
        }) return null
        // Increasing protection requires exclusive ownership of all opposite-side orders.
        if (orders.any { it.remaining < p.lotsHundredths && plan.needsEdit(it) } &&
            state.orders.any { it.request.symbol == p.symbol && it.request.side != p.side && it.id !in plan.legs }) return null
        if (orders.isEmpty() || !linked(plan.account,orders)) return null
        return orders
    }

    /** Also used inside the transport's final write gate. Never overwrite a newer price or an unrelated quantity. */
    fun valid(write: ProtectionShrink): Boolean {
        val plan = plans[write.account to write.position.id] ?: return false
        return plan.fence?.allowsSend() != false && plan.position === write.position && current(plan)?.any { it == write.order } == true &&
            write.total * 100 == write.position.lotsHundredths + write.order.filledLotsHundredths &&
            plan.needsEdit(write.order)
    }

    private suspend fun run(key: Pair<String,String>, plan: Plan) {
        val sent = mutableSetOf<String>()
        val p = plan.position
        var failure: String? = null
        try {
            // Let native OCO updates and closely spaced partial fills settle. Waiting is local only.
            val pollMs = if (plan.trackCoverage) 50L else 100L
            delay(2 * pollMs)
            repeat(if (plan.trackCoverage) 200 else 100) {
                dispatch.withLock {
                    val edit = mutex.withLock select@{
                        if (plans[key] !== plan || plan.fence?.allowsSend() == false) return
                        if (!(plan.copyReady?.invoke() ?: ready(plan.account))) return@select null
                        val active = current(plan) ?: return@select null
                        val order = active.filter { plan.needsEdit(it) }
                            .minByOrNull { if (it.role == OrderRole.STOP_LOSS) 0 else 1 } ?: return
                        if (order.id in sent) return@select null
                        val total = (order.filledLotsHundredths + p.lotsHundredths) / 100
                        if (total !in 1..Int.MAX_VALUE.toLong()) return@select null
                        ProtectionShrink(plan.account,p,order,total,"resize-$session-${++serial}")
                    }
                    if (edit != null) {
                        sent.add(edit.order.id)
                        val result = if (plan.copyReady == null) modify(edit)
                            else withContext(CopyOrderOrigin) { modify(edit) }
                        if (!result.accepted) {
                            failure = "修改未确认，请核对保护数量。"
                            return
                        }
                    }
                }
                delay(pollMs)
            }
            failure = "保护单未能自动核实，请核对数量。"
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = "保护数量调整失败，请核对。" }
        finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (plans[key] === plan) {
                        plans.remove(key)
                        failure?.let {
                            val action = if (plan.increasing) "加仓" else "减仓"
                            warn(plan.account, "${p.symbol} ${action}后$it")
                        }
                    }
                }
            }
        }
    }
}
