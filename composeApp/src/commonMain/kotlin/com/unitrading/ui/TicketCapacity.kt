package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.CachedCapacity
import com.unitrading.app.OrderCapacityCache
import com.unitrading.broker.*
import com.unitrading.tradovate.ApiDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/** TradingScreen also exists with every order panel closed. Count actual mounted tickets. */
internal class TicketPanels {
    var count by mutableIntStateOf(0)
}

private const val PROTECTION_SETTLE_MS = 2_000L

// Only this resolved projection is in whole contracts. Other risk rows can use different native units.
private val CapacityReference?.fundedNext: Boolean get() = this?.status?.startsWith("FUNDEDNEXT_") == true
private val CapacityReference?.localLots: Long? get() =
    this?.takeIf { it.status == "FUNDEDNEXT_LOCAL" }?.remainingNative?.takeIf { it in 0L..Long.MAX_VALUE / 100L }?.times(100L)

// Used only to choose the delay before an automatic search. Never use this key to validate
// a proof. An unpaired, partially filled or ambiguous exit follows the ordinary update path.
private fun AccountSnapshot.searchOrders(): List<PendingOrder> = orders.map { order ->
    if (!holdingsComplete || !order.isProtection || !order.editable || order.positionId == null ||
        order.filledLotsHundredths != 0L || order.request.entryPrice == null) return@map order
    val position = positions.singleOrNull { it.id == order.positionId } ?: return@map order
    val linked = when (order.role) {
        OrderRole.STOP_LOSS -> position.stopLossOrderId == order.id && order.request.kind == OrderKind.STOP
        OrderRole.TAKE_PROFIT -> position.takeProfitOrderId == order.id && order.request.kind == OrderKind.LIMIT
        else -> false
    }
    if (!linked || !position.protectionEditable || position.symbol != order.request.symbol ||
        position.side == order.request.side || position.lotsHundredths != order.request.lotsHundredths) order
    else order.copy(version = 0, createdAtMs = 0, request = order.request.copy(entryPrice = null))
}

/** Reuse the current session's exact result on a return visit. Quantity edits only update the local reference. */
@Composable
internal fun rememberTicketCapacity(
    cache: OrderCapacityCache, brokerId: String, session: AccountSession, checks: QuantityChecks,
    instrument: Instrument, draft: OrderDraft, account: AccountSnapshot, ready: Boolean,
    requirePanel: Boolean, onLocalLimit: (String, CapacityCountdown) -> Unit,
): Pair<QuantityCapacityState, () -> Unit> {
    val panels = remember(session) { TicketPanels() }
    val mounted = panels.count > 0
    val visible = !requirePanel || mounted
    val symbol = instrument.executionSymbol
    val price = if (draft.kind == OrderKind.MARKET) null else instrument.parsePrice(draft.entry)
    val input = symbol?.let {
        OrderRequest(it, draft.side, draft.kind, instrument.minLotsHundredths, price,
            sourceSymbol = instrument.symbol.takeIf { instrument.isContinuous })
    }
    val order = draft.request(instrument)
    val context = listOf(session, brokerId, session.account.id, input, ready)
    val key = symbol?.let { OrderCapacityCache.key(brokerId, session.account.id, it, draft.side) }
    val valid = ready && input != null && !session.account.readOnly &&
        (draft.kind == OrderKind.MARKET || price != null && price > 0 && price % instrument.tickSize == 0L)
    val report by rememberUpdatedState(onLocalLimit)
    var timer by remember(session, ready) { mutableStateOf<CapacityCountdown?>(null) }
    LaunchedEffect(timer) { timer?.run() }
    fun quota(q: CapacityQuota?, text: String?) {
        if (q == null) timer = null
        else if (timer == null || timer?.seconds == 0L) {
            val next = CapacityCountdown(q)
            timer = next
            report(text.orEmpty(), next)
        }
    }

    var reference by remember(context, visible) { mutableStateOf<CapacityReference?>(null) }
    val currentLots by rememberUpdatedState(order?.lotsHundredths ?: 0L)
    LaunchedEffect(context, visible) {
        if (!visible || input == null) return@LaunchedEffect
        delay(400)
        // Only the read-only local projection is recollected on a size edit.
        snapshotFlow { currentLots }.collectLatest { lots ->
            checks.reference(input.copy(lotsHundredths = lots)).collect { reference = it }
        }
    }
    val positions = account.positions.map { listOf(it.symbol, it.side, it.lotsHundredths) }
    val holdings = listOf<Any?>(account.orderCapacityRevision) + positions +
        account.orders.map { listOf(it.id, it.version, it.request, it.filledLotsHundredths, it.role, it.reduceOnly, it.ocoGroup) }
    val version = remember(holdings, account.holdingsComplete) { Any() }
    // The raw version revokes the previous proof immediately and cancels any in-flight
    // effect. Only a confirmed exit price edit gets a longer trailing window.
    val searchOrders = remember(version, account.positions, account.orders) { account.searchOrders() }
    val firstVersion = remember(context, visible, mounted, account.orderCapacityRevision,
        account.holdingsComplete, positions, searchOrders) { version }
    var previous by remember(context) { mutableStateOf(cache.entries.value[key.orEmpty()]) }
    var verifiedOn by remember(context, visible) { mutableStateOf<Any?>(null) }
    var proof by remember(context, visible) { mutableStateOf<CapacityVerification?>(null) }
    // A manual refresh applies to this exact input only. Subsequent pushes must
    // never inherit manual priority or bypass the automatic request budget.
    var manual by remember(context, mounted, version) { mutableIntStateOf(0) }
    var loading by remember(context, mounted, manual, version) { mutableStateOf(false) }
    var error by remember(context, mounted, version) { mutableStateOf<String?>(null) }
    var writeFailed by remember(context) { mutableStateOf(false) }
    val triggers = remember { CapacityTriggers(ApiDiagnostics::capacityCause) }
    LaunchedEffect(context, manual) {
        if (ApiDiagnostics.enabled) triggers.restart(session.account.id.hashCode(), session.hashCode(),
            instrument.symbol.hashCode() * 31 + symbol.hashCode(), price.hashCode(),
            draft.side.hashCode() * 31 + draft.kind.hashCode(), ready, manual)
    }

    LaunchedEffect(context, manual, holdings) {
        if (ApiDiagnostics.enabled) triggers.holdings(holdings)
    }

    val reduction = account.positions.any { it.symbol == symbol && it.side != draft.side && it.lotsHundredths > 0 }
    val flat = account.holdingsComplete && account.positions.isEmpty()
    // Non-panel callers keep their one-time rule-denial fallback only.
    val initialReduction = remember(context, visible) { reduction }
    val fallback = !mounted && manual == 0 && reference?.explicitDenial == true && !initialReduction &&
        reference?.status != "FUNDEDNEXT_PENDING" && reference.localLots == null
    val latestVersion by rememberUpdatedState(version)
    val automatic = manual == 0
    LaunchedEffect(context, visible, mounted, manual, fallback, if (mounted) version else null) {
        if (!visible || !valid || input == null || key == null) return@LaunchedEffect
        if (automatic && (reduction || (!mounted && !fallback))) return@LaunchedEffect
        val basis = latestVersion
        proof = null
        error = null
        try {
            // Switching charts can remount the form. Do not spend dry runs or restart
            // the proof lifetime just because the old ticket became visible again.
            if (mounted && automatic) {
                val saved = checks.cachedMaximum(input)
                val maximum = saved?.maximumLotsHundredths
                if (saved != null && maximum != null) {
                    if (latestVersion !== basis) return@LaunchedEffect
                    if (flat && !reference.fundedNext) previous = CachedCapacity(maximum, saved.message)
                    if (checks.remainingMs(input, saved) > 0) {
                        verifiedOn = basis
                        proof = CapacityVerification(session, input, saved)
                    }
                    return@LaunchedEffect
                }
            }
            // Keep manual refresh enabled while a burst of edits settles. No probe is
            // running yet, and an explicit refresh cancels this effect immediately.
            val reprice = mounted && automatic && firstVersion !== version
            if (reprice) delay(PROTECTION_SETTLE_MS)
            loading = true
            if (!fallback && !reprice) delay(400)
            if (mounted && automatic) {
                // Wait for initial risk metadata so it cannot invalidate an in-flight search.
                // Later rule, quote and proof-expiry notifications do not restart this effect.
                val metadata = kotlinx.coroutines.withTimeoutOrNull(5000) {
                    snapshotFlow { reference }.first { it != null && it.status != "LOADING" && it.status != "FUNDEDNEXT_PENDING" }
                }
                if (metadata.localLots != null || reference?.status == "FUNDEDNEXT_PENDING") return@LaunchedEffect
                if (metadata == null || metadata.status in setOf("COOLDOWN", "THROTTLED", "PENALTY", "CAPTCHA", "LOCKED",
                        "UNAUTHORIZED", "UNAVAILABLE", "ROUTE", "METADATA")) {
                    error = "暂未确认上限，请稍后刷新"
                    return@LaunchedEffect
                }
            }
            if (latestVersion !== basis) return@LaunchedEffect
            val hint = if (reference.fundedNext) null else cache.hint(brokerId, session.account.id, input.symbol, draft.side)
            val result = when {
                !automatic -> session.orderCapacity(input, hint)
                fallback -> checks.firstDeniedCheck(input, hint)
                else -> checks.preflight(input, hint)
            } ?: run {
                if (mounted && reference.localLots == null) error = "自动核对暂停，请稍后刷新"
                return@LaunchedEffect
            }
            if (latestVersion !== basis) return@LaunchedEffect
            quota(result.localQuota, result.message)
            val maximum = result.maximumLotsHundredths
            if (maximum != null) {
                val cached = CachedCapacity(maximum, result.message)
                // An open position in ANY product can reduce the result. Never save that as a flat
                // limit. The broker alone persists eligible FundedNext baselines, scoped by subaccount.
                if (flat && reference != null && !reference.fundedNext) {
                    writeFailed = !cache.put(key, cached)
                    previous = cached
                }
                error = null
                if (basis === latestVersion && checks.remainingMs(input, result) > 0) {
                    verifiedOn = basis
                    proof = CapacityVerification(session, input, result)
                }
            } else error = if (result.localQuota != null) "本次未确认数量上限，可使用右上角的平仓功能。"
                else result.message ?: "上限暂时未知"
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "上限校验未完成，请手动重试" }
        finally { loading = false }
    }

    // The broker timestamps reception, so storage latency consumes part of the 15 seconds.
    // A single, cancellable notification updates presentation without touching the network.
    val verified = proof?.takeIf { verifiedOn === version }
    LaunchedEffect(verified) {
        if (verified != null) {
            delay(checks.remainingMs(verified.input, verified.result))
            if (proof === verified) proof = null
        }
    }
    val live = verified?.takeIf { it.matches(it.input) && checks.remainingMs(it.input, it.result) > 0 }
    val local = reference.localLots?.takeIf { valid && !reduction && account.holdingsComplete && live == null }
    val cached = previous?.takeUnless { reference.fundedNext || !flat }
    val busy = loading && !(automatic && (local != null || reference?.status == "FUNDEDNEXT_PENDING"))
    val message = when {
        !ready -> "账户或行情尚未就绪"
        session.account.readOnly -> "当前账户只读"
        symbol == null -> "执行合约待确认"
        !valid -> "请先输入有效的订单价格"
        busy -> "正在核对券商上限"
        error != null && (!automatic || local == null) -> error
        reduction && live == null -> "减仓不套用开仓上限"
        local != null || (live == null && reference?.status == "FUNDEDNEXT_PENDING") -> null
        live == null && cached != null -> "上限仅供参考，可刷新"
        live == null -> "尚未确认最大数量"
        writeFailed -> "缓存写入失败，仅本次会话可用"
        else -> live.result.message
    }
    return QuantityCapacityState(
        maximum = live?.result?.maximumLotsHundredths ?: local ?: cached?.maximum, message = message,
        loading = busy, referenceOnly = live == null, verification = live, localMaximum = local,
        onDemand = true, panels = panels, available = valid,
        reference = reference, countdown = timer,
    ) to { if (valid) manual++ }
}
