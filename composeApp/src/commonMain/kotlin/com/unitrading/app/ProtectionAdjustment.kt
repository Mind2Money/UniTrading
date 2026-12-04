package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/** A recovery reminder is written before sending an order which can change an existing protection. */
@Serializable
internal data class ProtectionRecovery(val key: String, val broker: String, val account: String, val symbol: String)

internal class ProtectionRecoveries(private val store: SnapshotStore, private val io: CoroutineContext = Dispatchers.Default) {
    private val lock = Mutex()
    private val loaded = runCatching { store.read(KEY)?.let { Json.decodeFromString<List<ProtectionRecovery>>(it) }.orEmpty() }
    private var saved = loaded.getOrDefault(emptyList())
    private val active = mutableSetOf<String>()
    private val warnings = MutableStateFlow(saved)
    val unread = warnings.asStateFlow()

    private fun publish() { warnings.value = saved.filterNot { it.key in active } }
    private suspend fun save(items: List<ProtectionRecovery>): Boolean = try {
        withContext(io) { store.write(KEY, Json.encodeToString(items)) }
        saved = items
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { false }

    suspend fun begin(item: ProtectionRecovery): Boolean = lock.withLock {
        if (loaded.isFailure || saved.any { it.key == item.key }) return@withLock false
        if (!save(saved + item)) return@withLock false
        active += item.key
        publish()
        true
    }

    /** Leave a durable reminder if the operation fails or if clearing the reminder itself fails. */
    suspend fun finish(item: ProtectionRecovery, successful: Boolean) = lock.withLock {
        if (successful) save(saved.filterNot { it.key == item.key })
        active -= item.key
        publish()
    }

    suspend fun dismiss(item: ProtectionRecovery) = lock.withLock {
        if (item.key !in active) save(saved.filterNot { it.key == item.key })
        publish()
    }

    private companion object { const val KEY = "pending-protection-adjustments-v1" }
}

internal sealed interface ProtectionPlan {
    data object None : ProtectionPlan
    data object Ambiguous : ProtectionPlan
    data class Ready(val position: Position, val legs: List<PendingOrder>, val executions: Set<String>) : ProtectionPlan
}

/** Only an already identified, unchanged position protection may be replaced. */
internal fun protectionPlan(snapshot: AccountSnapshot, order: OrderRequest): ProtectionPlan {
    if (order.kind != OrderKind.MARKET) return ProtectionPlan.None
    val positions = snapshot.positions.filter { it.symbol == order.symbol }
    if (positions.isEmpty()) return ProtectionPlan.None
    if (positions.size != 1) return ProtectionPlan.Ambiguous
    val position = positions.single()
    val relevant = snapshot.orders.filter { it.request.symbol == order.symbol && it.request.side != position.side }
    val ids = listOfNotNull(position.stopLossOrderId, position.takeProfitOrderId)
    if (ids.isEmpty() && relevant.isEmpty() && position.stopLoss == null && position.takeProfit == null) return ProtectionPlan.None
    if (!position.protectionEditable || ids.isEmpty() || ids.distinct().size != ids.size || relevant.any { it.id !in ids })
        return ProtectionPlan.Ambiguous
    val legs = ids.map { id -> snapshot.orders.singleOrNull { it.id == id } ?: return ProtectionPlan.Ambiguous }
    if (legs.any { it.positionId != position.id || it.request.symbol != order.symbol || it.request.side == position.side ||
            !it.isProtection || !it.protectionReplaceable || it.request.entryPrice == null ||
            it.request.lotsHundredths - it.filledLotsHundredths != position.lotsHundredths })
        return ProtectionPlan.Ambiguous
    if (position.stopLossOrderId?.let { id -> legs.singleOrNull { it.id == id }?.let {
            it.role == OrderRole.STOP_LOSS && it.request.entryPrice == position.stopLoss
        } != true } == true || position.takeProfitOrderId?.let { id -> legs.singleOrNull { it.id == id }?.let {
            it.role == OrderRole.TAKE_PROFIT && it.request.entryPrice == position.takeProfit
        } != true } == true) return ProtectionPlan.Ambiguous
    if ((position.stopLoss == null) != (position.stopLossOrderId == null) ||
        (position.takeProfit == null) != (position.takeProfitOrderId == null)) return ProtectionPlan.Ambiguous
    return ProtectionPlan.Ready(position, legs, snapshot.executions.mapTo(mutableSetOf()) { it.id })
}

/**
 * Waits for this specific market order's complete fills and resulting broker position. Then cancels only the captured
 * protection orders and recreates their prices against the confirmed remaining position. A lost/ambiguous receipt,
 * concurrent fill or changed protection stops the process; it is never retried blindly.
 */
internal class ProtectionAdjuster(private val timeoutMs: Long = 20_000) {
    private sealed interface Observation {
        data class Ready(val snapshot: AccountSnapshot) : Observation
        data class Stop(val message: String) : Observation
    }

    private suspend fun observe(session: AccountSession, broker: BrokerPlugin, inspect: (AccountSnapshot) -> Observation?): Observation =
        withTimeoutOrNull(timeoutMs) {
            combine(session.state, broker.market) { state, market -> if (market.connected && market.tradingReady) inspect(state) else null }
                .first { it != null }!!
        } ?: Observation.Stop("券商未在规定时间内确认，请检查实际持仓和保护单")

    suspend fun adjust(session: AccountSession, broker: BrokerPlugin, plan: ProtectionPlan.Ready, request: OrderRequest,
        entryId: String?, requestId: String,
        cancel: suspend (String, String) -> TradeResult,
        protect: suspend (String, Position, Long?, Long?) -> TradeResult): String? {
        if (entryId.isNullOrBlank()) return "市价单回执没有可核对的订单 ID"
        val initial = plan.position
        val expectedSigned = (if (initial.side == Side.BUY) initial.lotsHundredths else -initial.lotsHundredths) +
            (if (request.side == Side.BUY) request.lotsHundredths else -request.lotsHundredths)
        val ids = plan.legs.map { it.id }.toSet()
        fun currentSigned(snapshot: AccountSnapshot): Long? {
            val positions = snapshot.positions.filter { it.symbol == request.symbol }
            if (positions.size > 1) return null
            val p = positions.singleOrNull() ?: return 0
            return if (p.side == Side.BUY) p.lotsHundredths else -p.lotsHundredths
        }
        fun unrelatedFills(snapshot: AccountSnapshot) = snapshot.executions.any {
            it.symbol == request.symbol && it.id !in plan.executions && it.orderId != entryId
        }
        fun invalidEntryFills(snapshot: AccountSnapshot) = snapshot.executions.any {
            it.orderId == entryId && it.id !in plan.executions &&
                (it.symbol != request.symbol || it.side != request.side || it.lotsHundredths <= 0)
        }
        fun completed(snapshot: AccountSnapshot) = snapshot.executions.filter { it.orderId == entryId && it.id !in plan.executions }
            .distinctBy { it.id }.sumOf { it.lotsHundredths }
        fun unexpected(snapshot: AccountSnapshot): String? = when {
            unrelatedFills(snapshot) -> "调整期间出现其他成交"
            invalidEntryFills(snapshot) -> "市价单成交方向或品种与请求不一致"
            completed(snapshot) > request.lotsHundredths -> "市价单成交数量与请求不一致"
            else -> null
        }
        val filled = observe(session, broker) { state ->
            unexpected(state)?.let { return@observe Observation.Stop(it) }
            if (completed(state) == request.lotsHundredths && currentSigned(state) == expectedSigned) Observation.Ready(state) else null
        }
        if (filled is Observation.Stop) return filled.message
        var state = (filled as Observation.Ready).snapshot
        val current = state.positions.singleOrNull { it.symbol == request.symbol }
        if (state.orders.any { it.request.symbol == request.symbol && it.request.side != initial.side && it.id !in ids && it.id != entryId })
            return "出现新的或无法识别的退出订单"
        // The broker may already have resized both legs. Do not replace protection that is already correct.
        if (expectedSigned != 0L && current != null && current.side == initial.side && current.protectionEditable &&
            current.stopLoss == initial.stopLoss && current.takeProfit == initial.takeProfit &&
            listOfNotNull(current.stopLossOrderId, current.takeProfitOrderId).toSet() == ids &&
            plan.legs.all { old -> state.orders.singleOrNull { it.id == old.id }?.let {
                it.request.lotsHundredths - it.filledLotsHundredths == current.lotsHundredths
            } == true }) return null

        for ((index, old) in plan.legs.withIndex()) {
            unexpected(state)?.let { return it }
            if (currentSigned(state) != expectedSigned) return "仓位在调整期间发生变化"
            val active = state.orders.singleOrNull { it.id == old.id }
            // Order identity, price and direction must still be exactly those captured before the market order.
            if (active != null && (active.request.symbol != old.request.symbol || active.request.side != old.request.side ||
                active.request.kind != old.request.kind || active.request.entryPrice != old.request.entryPrice ||
                active.request.lotsHundredths != old.request.lotsHundredths || !active.protectionReplaceable ||
                active.filledLotsHundredths != old.filledLotsHundredths)) return "原保护单已变化"
            if (active != null) {
                val result = cancel("${requestId.take(40)}-c$index", old.id)
                if (!result.accepted || result.outcome == CommandOutcome.UNKNOWN) return "撤销原保护单未获明确确认：${result.message}"
            }
            // An order disappearing from the active list is insufficient: it may have filled instead of cancelling.
            val verification = session.confirmProtectionCancelled(old.id, old.filledLotsHundredths)
            if (!verification.accepted || verification.outcome == CommandOutcome.UNKNOWN) return verification.message
            val removed = observe(session, broker) { next ->
                unexpected(next)?.let { return@observe Observation.Stop(it) }
                if (currentSigned(next) != expectedSigned) return@observe Observation.Stop("撤单期间仓位发生变化")
                if (next.orders.none { it.id == old.id }) Observation.Ready(next) else null
            }
            if (removed is Observation.Stop) return removed.message
            state = (removed as Observation.Ready).snapshot
        }
        unexpected(state)?.let { return it }
        if (currentSigned(state) != expectedSigned || state.orders.any { it.id in ids }) return "原保护单或仓位状态尚未确认"
        if (expectedSigned == 0L || (expectedSigned > 0) != (initial.side == Side.BUY)) return null
        val target = state.positions.singleOrNull { it.symbol == request.symbol } ?: return "调整后仓位不存在"
        if (!target.protectionEditable || target.stopLoss != null || target.takeProfit != null || state.orders.any {
                it.request.symbol == request.symbol && it.request.side != target.side
            }) return "出现新的或无法识别的退出订单"
        val result = protect("${requestId.take(40)}-p", target, initial.stopLoss, initial.takeProfit)
        if (!result.accepted || result.outcome == CommandOutcome.UNKNOWN) return "重建保护单未获明确确认：${result.message}"
        val restored = observe(session, broker) { next ->
            unexpected(next)?.let { return@observe Observation.Stop(it) }
            if (currentSigned(next) != expectedSigned) return@observe Observation.Stop("重建保护时仓位发生变化")
            val p = next.positions.singleOrNull { it.symbol == request.symbol }
            val replacementIds = p?.let { listOfNotNull(it.stopLossOrderId, it.takeProfitOrderId) }.orEmpty()
            val matches = p != null && p.protectionEditable && p.stopLoss == initial.stopLoss && p.takeProfit == initial.takeProfit &&
                replacementIds.size == ids.size && replacementIds.none { it in ids } && replacementIds.all { id ->
                    next.orders.singleOrNull { it.id == id }?.let { it.request.lotsHundredths - it.filledLotsHundredths == p.lotsHundredths } == true
                }
            if (matches) Observation.Ready(next) else null
        }
        return (restored as? Observation.Stop)?.message
    }
}
