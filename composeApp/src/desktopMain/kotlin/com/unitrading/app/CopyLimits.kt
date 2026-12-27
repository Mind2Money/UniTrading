package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode

/** A local ceiling, never an order proof. The broker id contains the login/system.
 * Preserve the environment separately to prevent reusing a demo value in a live session. */
@Serializable
internal data class StoredCopyLimit(
    val key: CopyAccount, val environment: BrokerEnvironment, val value: CopyCapacity,
    val brokerMax: Int? = null,
)

internal fun CopyGroup.members() = listOf(master) + followers.map { it.account }

internal fun CopyGroup.ceilings(cached: Map<CopyAccount, CopyCapacity>): Map<CopyAccount, Int>? {
    if (needsReview) return null
    val result = mutableMapOf<CopyAccount, Int>()
    for (member in members()) {
        val entry = cached[member]?.takeIf { it.valid && it.max in 1..COPY_QTY_CEILING } ?: return null
        val rule = followers.firstOrNull { it.account == member }
        val max = minOf(entry.max, rule?.maxContracts ?: COPY_QTY_CEILING)
        // Sub-unit ratios never relax the raw minimum. Include paused members.
        result[member] = if (rule?.size == CopySize.RATIO && rule.value > 1.0)
            BigDecimal.valueOf(max.toLong()).divide(BigDecimal.valueOf(rule.value), 0, RoundingMode.DOWN).intValueExact()
        else max
    }
    return result
}

/** Both sides are account limits in RMS. Product, micro and single-order limits
 * are still evaluated on the actual order by the broker. Reading these flows makes no request. */
internal suspend fun RithmicBroker.copyRmsMax(id: String): Int? {
    val sides = Side.entries.map { ratioInfo(id, "", null, it).first() }
    require(sides.none { it.incomplete }) { "RMS 额度不完整，请先刷新账户" }
    if (sides.any { it.accountSide == 0L }) return 0
    return sides.minOfOrNull { (it.accountSide ?: return null).coerceIn(0L, COPY_QTY_CEILING.toLong()).toInt() }
}

internal suspend fun probeCopyLimit(
    key: CopyAccount, plugin: BrokerPlugin, session: AccountSession, hints: OrderCapacityCache,
    previous: StoredCopyLimit?,
): StoredCopyLimit {
    val account = session.state.value
    require(plugin.market.value.tradingReady && plugin.market.value.connected && account.holdingsComplete &&
        account.accountId == key.account && account.positions.isEmpty()) { "${key.account} 请在账户就绪且空仓时试算" }
    val max: Int
    val source: String
    val environment = plugin.descriptor.environment
    if (plugin is RithmicBroker) {
        max = requireNotNull(plugin.copyRmsMax(key.account)) { "${key.account} 缺少 RMS 账户上限，请确认本地额度" }
        source = "RMS"
    } else {
        // One account initialization, using the ordinary throttled search and only a
        // currently loaded dated contract. No chart changes or background subscriptions.
        val quotes = plugin.market.value.quotes
        val specs = plugin.instruments.filter { it.copyEligible() }
        val spec = requireNotNull(specs.firstOrNull { quotes[it.symbol]?.ask != null } ?: specs.firstOrNull()) {
            "${key.account} 没有可试算的到期合约，请确认本地额度"
        }
        val request = OrderRequest(spec.symbol, Side.BUY, OrderKind.MARKET, 100)
        val hint = previous?.value?.max?.times(100L) ?: hints.hint(key.broker, key.account, spec.symbol, request.side)
        val result = session.orderCapacity(request, hint)
        val qty = requireNotNull(result.maximumLotsHundredths) { result.message ?: "试算无结果，请确认本地额度" }
        require(qty >= 0 && qty % 100 == 0L) { "试算数量无效" }
        max = (qty / 100).coerceAtMost(COPY_QTY_CEILING.toLong()).toInt()
        source = "TDV · ${spec.symbol} BUY"
    }
    return StoredCopyLimit(key, environment, CopyCapacity(max, source, System.currentTimeMillis(), max > 0), max)
}

internal fun CopyGroup.limit(
    cached: Map<CopyAccount, CopyCapacity>, snapshot: AccountSnapshot?, pending: Long,
): CopyLimit? {
    val ceilings = ceilings(cached) ?: return null
    val max = ceilings.values.min()
    val limiting = ceilings.filterValues { it == max }.keys
    val use = snapshot?.copyUsage()
    val available = if (use == null) 0L else (max * 100L - use.total - pending).coerceAtLeast(0L)
    fun lots(value: Long) = (value / 100).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    return CopyLimit(max, lots(use?.held ?: 0L), lots(use?.working ?: 0L), lots(pending), lots(available), limiting)
}

internal data class CopyUsage(val held: Long, val working: Long) {
    val total get() = held + working
}

/** Gross across products/expiries. Exclude only positively identified reducing
 * orders and dormant brackets. No credit in advance for a pending reduction. */
internal fun AccountSnapshot.copyUsage(): CopyUsage? {
    if (!holdingsComplete) return null
    var held = 0L
    var working = 0L
    for (p in positions) {
        if (p.lotsHundredths !in 1..Int.MAX_VALUE.toLong() || p.lotsHundredths % 100 != 0L) return null
        held += p.lotsHundredths
    }
    for (o in orders) {
        if (o.reduceOnly) continue
        val qty = o.request.lotsHundredths
        if (qty !in 1..Int.MAX_VALUE.toLong() || o.filledLotsHundredths !in 0..qty ||
            qty % 100 != 0L || o.filledLotsHundredths % 100 != 0L) return null
        val left = qty - o.filledLotsHundredths
        if (o.isProtection) {
            if (positions.any { p ->
                p.id == o.positionId && p.symbol == o.request.symbol && p.side != o.request.side &&
                    left <= p.lotsHundredths
            }) continue
            if (orders.any { entry ->
                entry.role == OrderRole.ENTRY && entry.request.symbol == o.request.symbol &&
                    entry.request.side != o.request.side && o.positionId == null &&
                    o.id == (if (o.role == OrderRole.STOP_LOSS) entry.stopLossOrderId else entry.takeProfitOrderId)
            }) continue
            return null
        }
        if (o.role != OrderRole.ENTRY) return null
        working += left
    }
    return CopyUsage(held, working)
}

/** Synchronous because the command lock and the broker's final fence may be on
 * different threads. No I/O or broker operations while holding this monitor. */
internal class CopyReservations {
    private class Pending(
        val symbol: String, val lots: Long, val previous: Long, val changed: String?,
        val requested: Long, var id: String? = null,
    )
    private val entries = mutableMapOf<CopyAccount, MutableList<Pending>>()

    @Synchronized fun clear(key: CopyAccount) { entries.remove(key) }

    @Synchronized
    fun outstanding(key: CopyAccount, snapshot: AccountSnapshot, reconcile: Boolean = true): Long {
        val pending = entries[key] ?: return 0L
        fun reflected(item: Pending): Boolean {
            if (!snapshot.holdingsComplete) return false
            val id = item.id ?: return false
            val resting = snapshot.orders.singleOrNull { it.id == id && it.request.symbol == item.symbol }
            val fills = snapshot.executions.filter { it.orderId == id && it.symbol == item.symbol }
            val net = snapshot.positions.singleOrNull { it.symbol == item.symbol }?.net ?: 0L
            // Never free a reservation on acknowledgement alone, or on a fill
            // that has yet to reach holdings. Replacements can retain their id.
            return if (resting != null && resting.request.lotsHundredths == item.requested &&
                (resting.filledLotsHundredths == 0L || net != item.previous)) true
            else fills.isNotEmpty() && fills.all { it.sideKnown } &&
                fills.sumOf { it.lotsHundredths } >= item.requested &&
                net == item.previous + fills.sumOf { it.side.direction * it.lotsHundredths }
        }
        if (!reconcile) return pending.sumOf { if (reflected(it)) 0L else it.lots }
        pending.removeAll(::reflected)
        return pending.sumOf { it.lots }
    }

    @Synchronized
    fun room(key: CopyAccount, snapshot: AccountSnapshot, max: Int, order: OrderRequest): Long {
        val usage = snapshot.copyUsage() ?: return 0
        val pending = outstanding(key, snapshot)
        val spare = max * 100L - usage.total - pending
        val against = snapshot.positions.singleOrNull { it.symbol == order.symbol && it.side != order.side }
        // Only a market reversal with no competing orders can cross the existing
        // net. No negative credit for an as-yet unconfirmed close or reduction.
        val reversed = if (against != null && order.kind == OrderKind.MARKET && pending == 0L &&
            snapshot.orders.none { it.request.symbol == order.symbol && !it.isProtection }) against.lotsHundredths else 0L
        return (spare + reversed * 2).coerceAtLeast(0L)
    }

    @Synchronized
    fun reserve(key: CopyAccount, snapshot: AccountSnapshot, max: Int, action: RiskCheck,
                onReject: (String) -> Unit): CopyRiskReservation? {
        val order: OrderRequest
        val changed: String?
        val increase: Long
        when (action) {
            is RiskCheck.Place -> {
                changed = null
                order = action.request
                val opposite = snapshot.positions.singleOrNull { it.symbol == order.symbol && it.side != order.side }
                if (opposite != null && order.kind == OrderKind.MARKET && order.lotsHundredths <= opposite.lotsHundredths &&
                    fitsBesideUngrouped(snapshot, order) && outstanding(key, snapshot) == 0L) return null
                increase = order.lotsHundredths
            }
            is RiskCheck.Change -> {
                val qty = action.lotsHundredths ?: return null
                changed = action.orderId
                val old = requireNotNull(snapshot.orders.singleOrNull { it.id == changed }) { "原委托已变化" }
                if (qty <= old.request.lotsHundredths || old.reduceOnly) return null
                require(!old.isProtection) { "请先核对保护数量" }
                order = old.request.copy(lotsHundredths = qty)
                increase = qty - old.request.lotsHundredths
            }
            else -> return null
        }
        require(increase > 0 && increase % 100 == 0L && max > 0 &&
            increase <= room(key, snapshot, max, order)) { "跟单组开仓上限 ${max} 张，请核对持仓、挂单及在途委托" }
        val item = Pending(order.symbol, increase, snapshot.positions.singleOrNull { it.symbol == order.symbol }?.net ?: 0L,
            changed, order.lotsHundredths)
        entries.getOrPut(key) { mutableListOf() }.add(item)
        return CopyRiskReservation { result ->
            synchronized(this) {
                when (result?.outcome) {
                    CommandOutcome.REJECTED, CommandOutcome.NOT_SENT -> entries[key]?.remove(item)
                    CommandOutcome.ACCEPTED -> item.id = item.changed ?: result.entityId?.takeIf { it.isNotBlank() }
                    else -> Unit // ambiguous result continues to occupy the budget
                }
            }
            if (result?.outcome == CommandOutcome.REJECTED) onReject(result.message)
            if (result == null || result.outcome == CommandOutcome.UNKNOWN) onReject("委托结果不明，已保留在途额度")
        }
    }

    @Synchronized fun submitted(key: CopyAccount, id: String, order: OrderRequest, previous: Long) {
        entries.getOrPut(key) { mutableListOf() }.add(Pending(order.symbol, order.lotsHundredths, previous,
            null, order.lotsHundredths, id))
    }

    @Synchronized fun settled(key: CopyAccount, id: String) { entries[key]?.removeAll { it.id == id } }
}
