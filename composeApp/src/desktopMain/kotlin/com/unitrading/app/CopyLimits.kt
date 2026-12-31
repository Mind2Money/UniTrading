package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A local ceiling, never an order proof. The broker id contains the login/system.
 * Preserve the environment separately to prevent reusing a demo value in a live session. */
@Serializable
internal data class StoredCopyLimit(
    val key: CopyAccount, val environment: BrokerEnvironment, val value: CopyCapacity,
    val brokerMax: Int? = null,
    val contract: String = "", // unscoped legacy limits must be checked again
    val userCeiling: Int? = null,
)

// Read legacy manual limits even if the old file predates the userCeiling field.
internal val StoredCopyLimit.manualCeiling: Int?
    get() = userCeiling ?: value.max.takeIf { value.source.startsWith("自定义") }

internal data class CopyCeilings(val broker: Int?, val manual: Int?, val effective: Int?)

/** Always compare like units. An RMS account limit is expressed in Mini, even
 * when the selected trial and the user's own ceiling are expressed in Micro. */
internal fun StoredCopyLimit.forDisplay(symbol: String, ratio: Int?): CopyCapacity {
    val rms = value.rms
    val broker = if (rms == null) brokerMax else {
        val micro = isCopyMicro(symbol)
        val account = rms.account?.let { if (micro) it * rms.ratio else it }
        listOfNotNull(account, if (micro) rms.microProduct else rms.miniProduct).minOrNull()
    }
    val effective = ratio?.let { value.quota(symbol, it)?.remaining(symbol, 0L)?.div(100)?.toInt() }
    return value.copy(ceilings = CopyCeilings(broker, manualCeiling, effective))
}

internal fun CopyGroup.members() = listOf(master) + followers.map { it.account }

internal fun AccountSnapshot.copyBalance(): Long {
    require(balanceKnown && balanceConfirmed) { "账户余额待确认，请稍后再试" }
    return balanceMicros
}

internal suspend fun probeCopyLimit(
    key: CopyAccount, plugin: BrokerPlugin, session: AccountSession, hints: OrderCapacityCache,
    previous: StoredCopyLimit?, spec: Instrument, setup: CopyTrialSetup, liveRefresh: Boolean = false,
    clearManual: Boolean = false,
): StoredCopyLimit {
    val account = session.state.value
    val live = plugin.descriptor.environment.live
    val cash = if (live) account.copyBalance() else null
    require(!liveRefresh || live)
    require(!clearManual || (!liveRefresh && previous?.manualCeiling != null)) { "请重新核对手动上限" }
    require(plugin.copyReady(key.account) && account.holdingsComplete &&
        account.accountId == key.account && (account.positions.isEmpty() || liveRefresh && account.copyLots() != null)) { "${key.account} 请在账户就绪且空仓时试算" }
    require(spec.copyEligible() && copyDelivery(spec.symbol) == setup.contract) { "试算合约不一致" }
    val value = if (plugin is RithmicBroker) {
        requireNotNull(plugin.copyRms(key.account, spec)) { "${key.account} 缺少 RMS 账户上限，请确认本地额度" }
    } else {
        // A trial against an existing net must not get credit for reducing it.
        val side = account.positions.singleOrNull { it.symbol == spec.symbol }?.side ?: Side.BUY
        val request = OrderRequest(spec.symbol, side, OrderKind.MARKET, 100)
        val hint = (previous?.brokerMax ?: previous?.value?.max)?.times(100L) ?: hints.hint(key.broker, key.account, spec.symbol, request.side)
        val result = withContext(CopyOrderOrigin) { session.orderCapacity(request, hint) }
        val qty = requireNotNull(result.maximumLotsHundredths) { result.message ?: "试算无结果，请确认本地额度" }
        require(qty >= 0 && qty % 100 == 0L) { "试算数量无效" }
        val additional = (qty / 100).coerceAtMost(COPY_QTY_CEILING.toLong()).toInt()
        // TDV reports room for a new ticket. Only add back proven held exposure in
        // the trial's own units. Do not credit resting orders, in-flight writes or
        // unrelated positions. A non-flat probe cannot raise the prior gross limit.
        val held = if (liveRefresh) account.positions.singleOrNull { it.symbol == spec.symbol }
            ?.lotsHundredths?.div(100L) ?: 0L else 0L
        val max = if (held == 0L) additional else minOf(held + additional,
            (previous?.brokerMax ?: previous?.value?.max ?: additional).toLong()).toInt()
        CopyCapacity(max, "TDV · ${spec.symbol} $side", System.currentTimeMillis(), max > 0,
            if (isCopyMicro(spec.symbol)) "Micro" else "Mini", probedAdditional = additional)
    }
    if (live) {
        val after = session.state.value
        require(after.accountId == key.account && after.holdingsComplete && after.copyBalance() == cash &&
            after.positions == account.positions && after.orders == account.orders) { "试算期间账户状态变化，请重新确认" }
    }
    // A refresh can tighten the measured limit, never remove the user's ceiling.
    // An explicit removal takes effect only after a positive broker confirmation.
    require(!clearManual || value.valid && value.max > 0) { "试算未确认可用额度，已保留手动上限" }
    val manual = if (clearManual) null else previous?.manualCeiling
    val measured = value.copy(liveBalanceMicros = cash)
    val effective = if (manual == null) measured else {
        val unit = if (isCopyMicro(spec.symbol)) "Micro" else "Mini"
        val allowed = measured.quota(spec.symbol, setup.ratios.getValue(key))?.remaining(spec.symbol, 0L) ?: 0L
        measured.copy(max = minOf(manual, (allowed / 100).toInt()), unit = unit, source = "自定义 · ${spec.symbol}",
            valid = measured.valid && allowed > 0L)
    }
    return StoredCopyLimit(key, plugin.descriptor.environment, effective, value.max, setup.contract, manual)
}

internal fun Collection<CopyQuota>.exceeded(snapshot: AccountSnapshot): Boolean {
    val lots = snapshot.copyLots() ?: return true
    return isEmpty() || any { q ->
        q.exceeds(lots) || snapshot.orders.any { order ->
            order.role == OrderRole.ENTRY && !order.reduceOnly &&
                order.request.lotsHundredths - order.filledLotsHundredths > q.single(isCopyMicro(order.request.symbol))
        }
    }
}

internal fun CopyGroup.limit(
    cached: Map<CopyAccount, CopyCapacity>, setup: CopyTrialSetup,
    snapshot: AccountSnapshot?, reservations: CopyReservations,
): CopyLimit? {
    val quotas = quotas(cached, setup) ?: return null
    val pending = snapshot?.let { reservations.pendingLots(master, it) } ?: CopyLots()
    val used = snapshot?.copyLots()?.plus(pending)
    fun lots(value: Long) = (value / 100).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val selected = quotas.mapValues { (_, q) -> q.remaining(setup.symbol, 0) }
    val max = selected.values.min()
    // Ties after rounding to an integer Mini can hide a tighter fractional pool.
    val limiting = selected.filterValues { it == max }.keys.sortedBy { quotas.getValue(it).capacity }.toSet()
    val limitingQuota = quotas.getValue(limiting.first())
    val use = snapshot?.let(limitingQuota::usage)
    val details = CopyLimitDetail(limitingQuota.capacity, quotas.binding(false, used), quotas.binding(true, used))
    val mini = details.mini.contracts
    val micro = details.micro.contracts
    fun totalRoom(micro: Boolean) = if (used == null) 0 else
        lots(quotas.values.minOf { it.available(micro, used, perOrder = false) })
    return CopyLimit(lots(max), lots(use?.held ?: 0L), lots(use?.working ?: 0L), lots(pending.weighted(limitingQuota.miniWeight)),
        if (isCopyMicro(setup.symbol)) micro else mini, limiting,
        lots(quotas.values.minOf { it.available(false, CopyLots(), perOrder = false) }),
        lots(quotas.values.minOf { it.available(true, CopyLots(), perOrder = false) }), mini, micro, details, totalRoom(false), totalRoom(true))
}

internal fun AccountSnapshot.copyLots(): CopyLots? {
    val all = copyUsage()?.total ?: return null
    val micro = copyUsage { if (isCopyMicro(it)) 1L else 0L }?.total ?: return null
    return CopyLots(all - micro, micro)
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
        val symbol: String, var lots: Long, val previous: Long, val changed: String?,
        val requested: Long, val side: Side, val before: Map<String, Execution>? = null,
        val priorFilled: Long = 0L, var id: String? = null, val replacedVersion: Long? = null,
    ) {
        /** An acknowledgement alone cannot prove settlement. Match the order quantity
         * and also reconcile subsequent trades, including a fast close in the same frame. */
        fun reflected(snapshot: AccountSnapshot, terminalLots: Long? = null): Boolean {
            val orderId = id ?: return false
            val matching = snapshot.orders.filter { it.id == orderId }
            if (matching.size > 1) return false
            val resting = matching.singleOrNull()
            if (resting != null && (terminalLots != null || resting.role != OrderRole.ENTRY || resting.reduceOnly ||
                resting.request.symbol != symbol || resting.request.side != side ||
                resting.request.lotsHundredths != requested ||
                replacedVersion != null && resting.version <= replacedVersion)) return false
            val total = resting?.filledLotsHundredths ?: terminalLots ?: requested
            if (total !in priorFilled..requested || total % 100L != 0L) return false
            if (resting != null && total == priorFilled) return true // fully counted in working exposure
            val positions = snapshot.positions.filter { it.symbol == symbol }
            if (positions.size > 1) return false
            var net = previous
            var own = priorFilled
            val seen = mutableSetOf<String>()
            for (fill in snapshot.executions) {
                if (fill.symbol != symbol) continue
                if (fill.id.isBlank() || !seen.add(fill.id)) return false
                val baseline = before?.get(fill.id)
                if (baseline != null) {
                    if (baseline != fill) return false
                    continue
                }
                // Child trades are tracked by CopyLink. Without a captured baseline,
                // only its own fills may be used for early reflection.
                if (before == null && fill.orderId != orderId) continue
                if (!fill.sideKnown || fill.lotsHundredths !in 1..Int.MAX_VALUE.toLong() ||
                    fill.lotsHundredths % 100L != 0L) return false
                if (fill.orderId == orderId) {
                    if (fill.side != side) return false
                    own += fill.lotsHundredths
                }
                net += fill.side.direction * fill.lotsHundredths
            }
            return own == total && net == (positions.singleOrNull()?.net ?: 0L)
        }
    }
    private val entries = mutableMapOf<CopyAccount, MutableList<Pending>>()

    @Synchronized fun clear(key: CopyAccount) { entries.remove(key) }

    private fun AccountSnapshot.canReconcile(key: CopyAccount) =
        holdingsComplete && accountId == key.account

    /** Read only broker-confirmed local terminal records. No suspension while the
     * ledger lock is held, and never release a replacement reservation by reused ID. */
    suspend fun reconcileTerminal(
        key: CopyAccount, snapshot: AccountSnapshot, terminal: suspend (symbol: String, id: String) -> Long?,
    ) {
        if (!snapshot.canReconcile(key)) return
        val candidates = synchronized(this) {
            pendingLots(key, snapshot)
            entries[key].orEmpty().mapNotNull { entry ->
                val id = entry.id ?: return@mapNotNull null
                if (snapshot.orders.any { it.id == id }) null else entry to id
            }
        }
        for ((entry, id) in candidates) {
            val lots = terminal(entry.symbol, id) ?: continue
            synchronized(this) {
                val active = entries[key]
                if (active != null && entry in active && entry.id == id && entry.reflected(snapshot, lots)) active.remove(entry)
            }
        }
    }

    @Synchronized
    fun pendingLots(key: CopyAccount, snapshot: AccountSnapshot, reconcile: Boolean = true): CopyLots {
        val pending = entries[key] ?: return CopyLots()
        // An edit replaces a receipt only when this exact quantity is visible
        // in the broker book or has filled. Until then reserve increases only.
        if (snapshot.canReconcile(key)) {
            val replaced = pending.filter { it.changed != null && it.id != null && it.reflected(snapshot) }
            for (edit in replaced) {
                val index = pending.indexOf(edit)
                if (index < 0) continue
                pending.subList(0, index).removeAll { it.id == edit.id }
                edit.lots = edit.requested - edit.priorFilled
            }
        }
        var result = CopyLots()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (snapshot.canReconcile(key) && entry.reflected(snapshot)) {
                // Working quantity already counts in copyLots. Keep the receipt until
                // a full fill or a verified terminal report settles the remainder.
                if (reconcile && snapshot.orders.none { it.id == entry.id }) iterator.remove()
            } else result = result.plus(entry.symbol, entry.lots)
        }
        return result
    }

    fun outstanding(key: CopyAccount, snapshot: AccountSnapshot, reconcile: Boolean = true) =
        pendingLots(key, snapshot, reconcile).total

    @Synchronized
    fun hasUnsettled(key: CopyAccount, snapshot: AccountSnapshot, symbol: String): Boolean {
        if (!snapshot.canReconcile(key)) return true
        pendingLots(key, snapshot)
        return entries[key].orEmpty().any { copyDelivery(it.symbol) == copyDelivery(symbol) }
    }

    @Synchronized
    fun room(key: CopyAccount, snapshot: AccountSnapshot, quotas: Collection<CopyQuota>, order: OrderRequest): Long {
        if (!snapshot.canReconcile(key)) return 0
        val usage = snapshot.copyLots() ?: return 0
        val pending = pendingLots(key, snapshot)
        val against = snapshot.positions.singleOrNull { it.symbol == order.symbol && it.side != order.side }
        // No credit for an unconfirmed exit. A market reversal may cross the prior
        // net but the whole new ticket must still respect the native order ceiling.
        val reversed = if (against != null && order.kind == OrderKind.MARKET && pending.total == 0L &&
            snapshot.orders.none { it.request.symbol == order.symbol && !it.isProtection }) against.lotsHundredths else 0L
        val used = (usage + pending).plus(order.symbol, -reversed)
        val micro = isCopyMicro(order.symbol)
        return quotas.minOfOrNull { quota ->
            minOf(quota.single(micro), reversed + quota.available(micro, used))
        } ?: 0L
    }

    @Synchronized
    fun reserve(key: CopyAccount, snapshot: AccountSnapshot, quotas: Collection<CopyQuota>, action: RiskCheck,
                onReject: (String) -> Unit): CopyRiskReservation? {
        val order: OrderRequest
        val changed: String?
        val increase: Long
        var priorFilled = 0L
        var replacedVersion: Long? = null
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
                if (old.reduceOnly || qty == old.request.lotsHundredths) return null
                if (qty < old.request.lotsHundredths && (old.isProtection || entries[key].orEmpty().none { it.id == changed }))
                    return null
                require(!old.isProtection && qty >= old.filledLotsHundredths && qty > 0 && qty % 100 == 0L) { "请先核对保护数量" }
                pendingLots(key, snapshot)
                require(entries[key].orEmpty().none { it.changed == changed && !it.reflected(snapshot) }) { "上一笔修改待核对" }
                priorFilled = old.filledLotsHundredths
                replacedVersion = old.version
                order = old.request.copy(lotsHundredths = qty)
                increase = (qty - old.request.lotsHundredths).coerceAtLeast(0L)
            }
            else -> return null
        }
        val reducingEdit = increase == 0L && changed != null
        if (!reducingEdit) require(increase > 0 && increase % 100 == 0L && quotas.isNotEmpty() &&
            quotas.all { order.lotsHundredths <= it.single(isCopyMicro(order.symbol)) } &&
            increase <= room(key, snapshot, quotas, order)) { "超过复制组开仓上限，请核对持仓、挂单及在途委托" }
        val item = Pending(order.symbol, increase, snapshot.positions.singleOrNull { it.symbol == order.symbol }?.net ?: 0L,
            changed, order.lotsHundredths, order.side,
            snapshot.executions.filter { it.symbol == order.symbol }.associateBy { it.id }, priorFilled,
            replacedVersion = replacedVersion)
        entries.getOrPut(key) { mutableListOf() }.add(item)
        return CopyRiskReservation { result ->
            synchronized(this) {
                when (result?.outcome) {
                    CommandOutcome.REJECTED, CommandOutcome.NOT_SENT -> entries[key]?.remove(item)
                    else -> {
                        // UNKNOWN may still identify a broker order. Keep the budget
                        // until matching fills or an authoritative terminal record.
                        item.id = item.changed ?: result?.entityId?.takeIf { it.isNotBlank() }
                    }
                }
            }
            if (result?.outcome == CommandOutcome.REJECTED) onReject(result.message)
            if (result == null || result.outcome == CommandOutcome.UNKNOWN) onReject("委托结果不明，已保留在途额度")
        }
    }

    @Synchronized fun uncertain(key: CopyAccount, snapshot: AccountSnapshot): List<String> {
        if (snapshot.canReconcile(key)) pendingLots(key, snapshot)
        return entries[key].orEmpty().filterNot { it.reflected(snapshot) }.map {
            "${it.symbol} · ${it.id ?: "编号未知"} · ${it.requested / 100} 张"
        }
    }

    @Synchronized fun submitted(key: CopyAccount, id: String, order: OrderRequest, previous: Long, before: List<Execution>? = null) {
        entries.getOrPut(key) { mutableListOf() }.add(Pending(order.symbol, order.lotsHundredths, previous,
            null, order.lotsHundredths, order.side, before?.associateBy { it.id }, id = id))
    }

    @Synchronized fun settled(key: CopyAccount, id: String) { entries[key]?.removeAll { it.id == id } }
}
