package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.CachedCapacity
import com.unitrading.app.HYPERPROP_BROKER_ID
import com.unitrading.app.OrderCapacityCache
import com.unitrading.broker.*
import com.unitrading.tradovate.ApiDiagnostics
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate

/** A legacy number is for display only. Check the actual order again at the point of use. */
internal class CapacityVerification(val session: AccountSession, val input: OrderRequest, val result: OrderCapacity) {
    fun matches(order: OrderRequest) = order.symbol == input.symbol && order.sourceSymbol == input.sourceSymbol &&
        order.kind == input.kind && order.side == input.side &&
        (order.kind == OrderKind.MARKET || order.entryPrice == input.entryPrice) && session.capacityCurrent(order, result)
}

internal data class QuantityCapacityState(
    val maximum: Long? = null, val message: String? = null, val loading: Boolean = false,
    val reducible: Long? = null, val sizedUnder: String? = null,
    val countdown: CapacityCountdown? = null,
    val onDemand: Boolean = false, val panels: TicketPanels? = null, val available: Boolean = true,
    val reference: CapacityReference? = null,
    val referenceOnly: Boolean = false, val verification: CapacityVerification? = null,
    /** A current local projection can scale the quantity picker. It cannot authorize a trade. */
    val localMaximum: Long? = null,
) {
    val checkedMaximum: Long? get() = when {
        referenceOnly -> null
        verification != null -> forOrder(verification.input)
        else -> maximum
    }
    val pickerMaximum: Long? get() = checkedMaximum ?: localMaximum?.takeIf { reducible == null }
    fun forOrder(order: OrderRequest): Long? = maximum?.takeIf { !referenceOnly && verification?.matches(order) != false }
}

/** Both the notice and the order form read this one timer. It never calls the session. */
internal class CapacityCountdown(val quota: CapacityQuota, clock: TimeSource = TimeSource.Monotonic) {
    private val started = clock.markNow()
    private fun remaining() = (quota.nextReleaseMs - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(0)
    var seconds by mutableLongStateOf((remaining() + 999) / 1000)
        private set
    suspend fun run() {
        while (true) {
            val ms = remaining()
            seconds = (ms + 999) / 1000
            if (ms == 0L) return
            delay((ms - 1) % 1000 + 1)
        }
    }
    fun text(): String = if (seconds == 0L) "预计首个试算额度已释放，请手动刷新确认"
        else "当前额度 ${quota.used} / ${quota.limit} · 首个额度预计在 ${seconds / 60} 分 ${seconds % 60} 秒后恢复"
}

// A fresh identity for each committed Tradovate transition, including A -> B -> A.
// Other brokers retain structural equality on the original rows.
private data class CapacitySnapshot(val rows: List<*>, val version: Any?)

/**
 * Tradovate runs this workflow only with a mounted ticket and adds proof expiry and budget guards.
 * Cache then network: the last limit the server gave for this account, contract and side shows at once, and a check runs
 * behind it. Only a different answer from the server replaces it; a failed check changes nothing. The check runs when the
 * order context or the account's positions and orders change, never on a quantity or protection edit or a balance update.
 */
@Composable
internal fun rememberQuantityCapacity(cache: OrderCapacityCache, brokerId: String, session: AccountSession, instrument: Instrument, draft: OrderDraft,
    account: AccountSnapshot, ready: Boolean, localDemo: Boolean, requirePanel: Boolean = false, onLocalLimit: (String, CapacityCountdown) -> Unit = { _, _ -> }): Pair<QuantityCapacityState, (() -> Unit)?> {
    if (localDemo) return QuantityCapacityState(instrument.maxLotsHundredths) to null
    val checks = session.quantityChecks
    if (checks != null && brokerId.startsWith("tradovate-"))
        return rememberTicketCapacity(cache, brokerId, session, checks, instrument, draft, account, ready, requirePanel, onLocalLimit)
    val entry = if (draft.kind == OrderKind.MARKET) null else instrument.parsePrice(draft.entry)
    val symbol = instrument.executionSymbol
    val cacheKey = symbol?.let { OrderCapacityCache.key(brokerId, session.account.id, it, draft.side) }
    val rithmic = brokerId.startsWith("rithmic-")
    val dynamicCapacity = brokerId == HYPERPROP_BROKER_ID || rithmic
    // Portfolio limits are per live subaccount. Never revive a persisted capacity on a new session.
    val holdings = listOf(account.orderCapacityRevision, account.holdingsComplete) + account.positions.map { listOf(it.symbol, it.side, it.lotsHundredths) } +
        account.orders.map { listOf(it.id, it.request.symbol, it.request.side, it.request.lotsHundredths, it.filledLotsHundredths, it.role, it.reduceOnly) }
    val tradovate = brokerId.startsWith("tradovate-")
    val notifyLimit by rememberUpdatedState(onLocalLimit)
    var timer by remember(session, brokerId, ready) { mutableStateOf<CapacityCountdown?>(null) }
    LaunchedEffect(timer) { timer?.run() }
    val version = if (tradovate) remember(holdings) { Any() } else null
    val latestHoldings by rememberUpdatedState(CapacitySnapshot(holdings, version))
    val context = listOf(session, instrument.symbol, symbol, draft.side, draft.kind, entry, ready, brokerId, session.account.id)
    // Publish a completed answer and its message together. A concurrent writer cannot inject its
    // answer into a loading form via the shared hint flow.
    var cached by remember(context) { mutableStateOf(if (dynamicCapacity) null else cache.entries.value[cacheKey.orEmpty()]) }
    var proof by remember(context) { mutableStateOf<CapacityVerification?>(null) }
    var confirmedVersion by remember(context) { mutableStateOf<Any?>(null) }
    var refresh by remember(context) { mutableIntStateOf(0) }
    var refreshing by remember(context) { mutableStateOf(true) }
    var liveCapacity by remember(context) { mutableStateOf<OrderCapacity?>(null) }
    // Why there is no limit to show yet; a limit already known outranks it.
    var unavailable by remember(context, refresh) { mutableStateOf<String?>(null) }
    val triggers = remember { CapacityTriggers(ApiDiagnostics::capacityCause) }
    val refreshKey = refresh
    LaunchedEffect(context, refresh, if (tradovate) brokerId else null, if (tradovate) session.account.id else null) {
        val observe = ApiDiagnostics.enabled && tradovate
        if (observe) triggers.restart(session.account.id.hashCode(), session.hashCode(),
            instrument.symbol.hashCode() * 31 + symbol.hashCode(), entry.hashCode(),
            draft.side.hashCode() * 31 + draft.kind.hashCode(), ready, refreshKey)
        if (symbol == null || cacheKey == null || !ready || (draft.kind != OrderKind.MARKET && entry == null)) {
            unavailable = if (!ready) "账户或行情尚未就绪" else "请先输入有效的订单价格"
            refreshing = false
            return@LaunchedEffect
        }
        // Conflated, not restarted: an account push during a check must not throw the check away.
        var covered: Any? = null
        var reload = rithmic && refreshKey > 0
        snapshotFlow { latestHoldings }.conflate().collect { snapshot ->
            if (observe) triggers.holdings(snapshot.rows)
            // conflate retains a pending emission even when the previous 400 ms wait
            // already included it. Never consume a transition that arrived during the check.
            if (snapshot.version != null && snapshot.version === covered) return@collect
            // A Rithmic table refresh changes the account revision as it completes. Replay
            // that revision locally without a second loading cycle or another network call.
            if (!rithmic || reload) refreshing = true
            if (!rithmic) delay(400) // Coalesce typing and account pushes for network checks.
            val request = OrderRequest(symbol, draft.side, draft.kind, instrument.minLotsHundredths, entry, sourceSymbol = instrument.symbol.takeIf { instrument.isContinuous })
            val dispatched = latestHoldings.version
            val result = try {
                if (reload) {
                    reload = false
                    session.refreshOrderCapacity(request)
                } else session.orderCapacity(request, if (dynamicCapacity) null else cache.hint(brokerId, session.account.id, symbol, draft.side))
            }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { OrderCapacity(message = "可下单数量暂时无法确认，请刷新") }
            val maximum = result.maximumLotsHundredths
            // Keep the inline message on every refusal, but only notify once until a check succeeds.
            val quota = result.localQuota
            if (tradovate && quota != null) {
                if (timer == null || timer?.seconds == 0L) {
                    val next = CapacityCountdown(quota)
                    timer = next
                    notifyLimit(result.message.orEmpty(), next)
                }
            } else timer = null
            // Failure and zero (including a temporarily locked account) keep their pending follow-up.
            covered = if (maximum != null && maximum > 0) dispatched else null
            if (maximum != null) {
                unavailable = null
                if (dynamicCapacity) liveCapacity = result else {
                    val value = CachedCapacity(maximum, result.message)
                    val persisted = cache.put(cacheKey, value)
                    cached = value
                    liveCapacity = if (!persisted && tradovate) OrderCapacity(maximum, "缓存写入失败，仅本次会话可用") else null
                    if (tradovate) {
                        confirmedVersion = dispatched
                        proof = CapacityVerification(session, request, result)
                    }
                }
            } else {
                liveCapacity = null
                unavailable = result.message ?: "可下单数量未知"
            }
            refreshing = false
        }
    }
    // Other plugins can still receive a new hint from another open form when idle.
    val previous = if (!tradovate && !dynamicCapacity && !refreshing)
        cache.entries.collectAsState().value[cacheKey.orEmpty()] else cached
    val state = when {
        rithmic && refreshing -> QuantityCapacityState(message = "正在核对 Rithmic 上限", loading = true)
        dynamicCapacity && refreshing -> QuantityCapacityState(message = "正在核对 Hyperprop 基础上限", loading = true)
        dynamicCapacity && liveCapacity != null -> QuantityCapacityState(liveCapacity?.maximumLotsHundredths, liveCapacity?.message)
        previous != null && refreshing -> QuantityCapacityState(previous.maximum,
            "正在核对券商上限，当前显示上次缓存", loading = true)
        previous != null && unavailable != null -> QuantityCapacityState(previous.maximum,
            "当前显示上次缓存的上限；本次校验失败：$unavailable", loading = false)
        previous != null && tradovate && (confirmedVersion !== version || proof?.let { it.matches(it.input) } != true) ->
            QuantityCapacityState(previous.maximum, "当前显示上次缓存，需重新确认", referenceOnly = true)
        previous != null -> QuantityCapacityState(previous.maximum, liveCapacity?.message ?: previous.message,
            loading = refreshing, verification = proof)
        unavailable != null -> QuantityCapacityState(message = unavailable)
        else -> QuantityCapacityState(message = "正在确认可下单数量", loading = true)
    }
    val rendered = if (tradovate && (refreshing || unavailable != null)) state.copy(referenceOnly = true) else state
    return (if (timer != null && unavailable != null && !refreshing) rendered.copy(countdown = timer) else rendered) to
        { refreshing = true; refresh++ }
}

internal fun OrderPreview.withCapacity(request: OrderRequest?, capacity: QuantityCapacityState): OrderPreview {
    val maximum = capacity.forOrder(request ?: return this) ?: return this
    if (request.lotsHundredths <= maximum) return this
    return copy(errors = errors + "下单数量超过当前可下单上限，请调整数量")
}

internal fun confirmationHint(order: OrderRequest): String {
    val direction = if (order.side == Side.BUY) "买入" else "卖出"
    val kind = when (order.kind) {
        OrderKind.MARKET -> "市价"
        OrderKind.STOP -> "突破"
        OrderKind.LIMIT -> "限价"
    }
    return "请在下单面板选择同一合约、$direction、$kind" +
        (if (order.kind == OrderKind.MARKET) "" else "及相同入场价") + "，再点“重新确认可下单数量”"
}

internal suspend fun QuantityCapacityState.submitConfirmed(order: OrderRequest, submit: suspend () -> TradeResult): TradeResult {
    val proof = verification?.takeIf { !referenceOnly && it.matches(order) &&
        order.lotsHundredths in 1..(it.result.maximumLotsHundredths ?: 0L) }
        ?: return TradeResult(false, confirmationHint(order))
    return kotlinx.coroutines.withContext(ReviewedCapacity(order, proof.result)) { submit() }
}
