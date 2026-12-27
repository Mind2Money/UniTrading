package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

/** A local ceiling, never an order proof. The broker id contains the login/system.
 * Preserve the environment separately to prevent reusing a demo value in a live session. */
@Serializable
internal data class StoredCopyLimit(
    val key: CopyAccount, val environment: BrokerEnvironment, val value: CopyCapacity,
    val brokerMax: Int? = null,
    val contract: String = "", // unscoped legacy limits must be checked again
)

internal fun CopyGroup.members() = listOf(master) + followers.map { it.account }

/** Both sides come from the existing local RMS book. Only account limits are
 * Mini-equivalent. The product cap is in native contracts, even for a Micro. */
internal suspend fun RithmicBroker.copyRms(id: String, spec: Instrument, manual: Boolean = false): CopyCapacity? {
    val sides = Side.entries.map { ratioInfo(id, spec.symbol, spec.futures?.productCode, it).first() }
    require(sides.none { it.incomplete }) { "RMS 额度不完整，请先刷新账户" }
    fun Long.clamped() = coerceIn(0L, COPY_QTY_CEILING.toLong()).toInt()
    val product = sides.mapNotNull { it.productSide }.minOrNull()?.clamped()
    val max = when {
        sides.any { it.accountSide == 0L } || product == 0 -> 0
        // A manually supplied ceiling must still respect every known side.
        manual -> sides.mapNotNull { it.accountSide }.minOrNull()?.clamped()
            ?: if (product != null) COPY_QTY_CEILING else return null
        else -> sides.minOf { (it.accountSide ?: return null).clamped() }
    }
    return CopyCapacity(max, "RMS · ${spec.symbol}", System.currentTimeMillis(), max > 0, "Mini", product)
}

internal suspend fun probeCopyLimit(
    key: CopyAccount, plugin: BrokerPlugin, session: AccountSession, hints: OrderCapacityCache,
    previous: StoredCopyLimit?, spec: Instrument, setup: CopyTrialSetup,
): StoredCopyLimit {
    val account = session.state.value
    require(plugin.market.value.tradingReady && plugin.market.value.connected && account.holdingsComplete &&
        account.accountId == key.account && account.positions.isEmpty()) { "${key.account} 请在账户就绪且空仓时试算" }
    require(spec.copyEligible() && copyDelivery(spec.symbol) == setup.contract) { "试算合约不一致" }
    val value = if (plugin is RithmicBroker) {
        requireNotNull(plugin.copyRms(key.account, spec)) { "${key.account} 缺少 RMS 账户上限，请确认本地额度" }
    } else {
        val request = OrderRequest(spec.symbol, Side.BUY, OrderKind.MARKET, 100)
        val hint = previous?.value?.max?.times(100L) ?: hints.hint(key.broker, key.account, spec.symbol, request.side)
        val result = session.orderCapacity(request, hint)
        val qty = requireNotNull(result.maximumLotsHundredths) { result.message ?: "试算无结果，请确认本地额度" }
        require(qty >= 0 && qty % 100 == 0L) { "试算数量无效" }
        val max = (qty / 100).coerceAtMost(COPY_QTY_CEILING.toLong()).toInt()
        CopyCapacity(max, "TDV · ${spec.symbol} BUY", System.currentTimeMillis(), max > 0,
            if (isCopyMicro(spec.symbol)) "Micro" else "Mini")
    }
    return StoredCopyLimit(key, plugin.descriptor.environment, value, value.max, setup.contract)
}

internal fun Collection<CopyQuota>.exceeded(snapshot: AccountSnapshot): Boolean {
    val raw = snapshot.copyUsage() ?: return true
    return isEmpty() || any { q ->
        (q.rawCapacity != null && raw.total > q.rawCapacity) ||
            (q.usage(snapshot)?.total ?: Long.MAX_VALUE) > q.capacity
    }
}

internal fun CopyGroup.limit(
    cached: Map<CopyAccount, CopyCapacity>, setup: CopyTrialSetup,
    snapshot: AccountSnapshot?, reservations: CopyReservations,
): CopyLimit? {
    val quotas = quotas(cached, setup) ?: return null
    val raw = snapshot?.copyUsage()
    val rawUsed = if (raw == null) 0L else raw.total + reservations.outstanding(master, snapshot)
    fun lots(value: Long) = (value / 100).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val selected = quotas.mapValues { (_, q) -> q.remaining(setup.symbol, 0) }
    val max = selected.values.min()
    val limiting = selected.filterValues { it == max }.keys
    val limitingQuota = quotas.getValue(limiting.first())
    fun pending(q: CopyQuota) = snapshot?.let { reservations.outstanding(master, it, weight = q::weight) } ?: 0L
    val use = snapshot?.let(limitingQuota::usage)
    fun available(q: CopyQuota, weight: Long): Long {
        val total = snapshot?.let(q::usage)?.total ?: return 0L
        return q.remaining(weight, total + pending(q), rawUsed)
    }
    val mini = lots(quotas.values.minOf { available(it, it.miniWeight.toLong()) })
    val micro = lots(quotas.values.minOf { available(it, 1L) })
    return CopyLimit(lots(max), lots(use?.held ?: 0L), lots(use?.working ?: 0L), lots(pending(limitingQuota)),
        if (isCopyMicro(setup.symbol)) micro else mini, limiting,
        lots(quotas.values.minOf { it.remaining(it.miniWeight.toLong(), 0) }),
        lots(quotas.values.minOf { it.remaining(1L, 0) }), mini, micro)
}

internal data class CopyUsage(val held: Long, val working: Long) {
    val total get() = held + working
}

/** Gross across products/expiries. Exclude only positively identified reducing
 * orders and dormant brackets. No credit in advance for a pending reduction. */
internal fun AccountSnapshot.copyUsage(weight: (String) -> Long = { 1L }): CopyUsage? {
    if (!holdingsComplete) return null
    var held = 0L
    var working = 0L
    for (p in positions) {
        if (p.lotsHundredths !in 1..Int.MAX_VALUE.toLong() || p.lotsHundredths % 100 != 0L) return null
        held += p.lotsHundredths * weight(p.symbol)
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
        working += left * weight(o.request.symbol)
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
    fun outstanding(key: CopyAccount, snapshot: AccountSnapshot, reconcile: Boolean = true,
                    weight: (String) -> Long = { 1L }): Long {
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
        if (!reconcile) return pending.sumOf { if (reflected(it)) 0L else it.lots * weight(it.symbol) }
        pending.removeAll(::reflected)
        return pending.sumOf { it.lots * weight(it.symbol) }
    }

    @Synchronized
    fun room(key: CopyAccount, snapshot: AccountSnapshot, quotas: Collection<CopyQuota>, order: OrderRequest): Long {
        val usage = snapshot.copyUsage() ?: return 0
        val pending = outstanding(key, snapshot)
        val against = snapshot.positions.singleOrNull { it.symbol == order.symbol && it.side != order.side }
        // Only a market reversal with no competing orders can cross the existing
        // net. No negative credit for an as-yet unconfirmed close or reduction.
        val reversed = if (against != null && order.kind == OrderKind.MARKET && pending == 0L &&
            snapshot.orders.none { it.request.symbol == order.symbol && !it.isProtection }) against.lotsHundredths else 0L
        return quotas.minOfOrNull { quota ->
            val weighted = quota.usage(snapshot) ?: return 0L
            val reserved = outstanding(key, snapshot, weight = quota::weight)
            reversed + quota.remaining(order.symbol, weighted.total + reserved - reversed * quota.weight(order.symbol),
                usage.total + pending - reversed)
        } ?: 0L
    }

    @Synchronized
    fun reserve(key: CopyAccount, snapshot: AccountSnapshot, quotas: Collection<CopyQuota>, action: RiskCheck,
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
        require(increase > 0 && increase % 100 == 0L && quotas.isNotEmpty() &&
            increase <= room(key, snapshot, quotas, order)) { "超过跟单组开仓上限，请核对持仓、挂单及在途委托" }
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
