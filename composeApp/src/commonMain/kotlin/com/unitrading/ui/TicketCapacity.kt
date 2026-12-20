package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.CachedCapacity
import com.unitrading.app.OrderCapacityCache
import com.unitrading.broker.*
import com.unitrading.tradovate.ApiDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** TradingScreen also exists with every order panel closed. Count actual mounted tickets. */
internal class TicketPanels {
    var count by mutableIntStateOf(0)
}

private data class SingleAnswer(val input: OrderRequest, val result: QuantityCheckResult, val version: Any)

/** This effect observes read-only metadata. Position and order pushes never enqueue a search. */
@Composable
internal fun rememberTicketCapacity(
    cache: OrderCapacityCache, brokerId: String, session: AccountSession, checks: QuantityChecks,
    instrument: Instrument, draft: OrderDraft, account: AccountSnapshot, ready: Boolean,
    requirePanel: Boolean, onLocalLimit: (String, CapacityCountdown) -> Unit,
): Pair<QuantityCapacityState, () -> Unit> {
    val panels = remember(session) { TicketPanels() }
    val visible = !requirePanel || panels.count > 0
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
    val holdings = listOf<Any?>(account.orderCapacityRevision) +
        account.positions.map { listOf(it.symbol, it.side, it.lotsHundredths) } +
        account.orders.map { listOf(it.id, it.version, it.request, it.filledLotsHundredths, it.role, it.reduceOnly, it.ocoGroup) }
    val version = remember(holdings) { Any() }
    var previous by remember(context) { mutableStateOf(cache.entries.value[key.orEmpty()]) }
    var verifiedOn by remember(context) { mutableStateOf<Any?>(null) }
    var proof by remember(context) { mutableStateOf<CapacityVerification?>(null) }
    var single by remember(context, order) { mutableStateOf<SingleAnswer?>(null) }
    var manual by remember(context, visible) { mutableIntStateOf(0) }
    var singleRequest by remember(context, order, visible) { mutableIntStateOf(0) }
    var loading by remember(context, visible) { mutableStateOf(false) }
    var checking by remember(context, order, visible) { mutableStateOf(false) }
    var error by remember(context) { mutableStateOf<String?>(null) }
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

    // Two independent actions. No dependency on incoming pushes, configuration revisions,
    // quote ticks or the expiry notification. Never turn a single check into a search.
    val reduction = account.positions.any { it.symbol == symbol && it.side != draft.side && it.lotsHundredths > 0 }
    val refused = reference?.explicitDenial == true
    // A push that happens to close an opposing position must never start a
    // background search on its own. Only sample eligibility on ticket use.
    val initialReduction = remember(context, visible) { reduction }
    val automatic = manual == 0 && singleRequest == 0 && refused && !initialReduction
    val latestVersion by rememberUpdatedState(version)
    LaunchedEffect(context, visible, manual, automatic) {
        if (!visible || !valid || input == null || key == null || (manual == 0 && !automatic)) return@LaunchedEffect
        if (automatic && reduction) return@LaunchedEffect
        if (!automatic) {
            proof = null
            loading = true
            delay(400)
        }
        val basis = latestVersion
        val hint = cache.hint(brokerId, session.account.id, input.symbol, draft.side)
        try {
            loading = true
            val result = if (automatic) checks.firstDeniedCheck(input, hint) ?: return@LaunchedEffect
                else session.orderCapacity(input, hint)
            quota(result.localQuota, result.message)
            val maximum = result.maximumLotsHundredths
            if (maximum != null) {
                val cached = CachedCapacity(maximum, result.message)
                writeFailed = !cache.put(key, cached)
                previous = cached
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

    LaunchedEffect(context, visible, order, singleRequest) {
        if (!visible || !valid || order == null || singleRequest == 0) return@LaunchedEffect
        checking = true
        single = null
        val basis = latestVersion
        try {
            val result = checks.check(QuantityCheck(order))
            quota(result.quota, result.message)
            if (basis === latestVersion) single = SingleAnswer(order, result, basis)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { single = SingleAnswer(order, QuantityCheckResult(QuantityDecision.UNKNOWN,
            order.lotsHundredths, "该数量校验未完成"), basis) }
        finally { checking = false }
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
    val answer = single?.takeIf { it.version === version }
    var expired by remember(answer) { mutableStateOf(false) }
    LaunchedEffect(answer) {
        if (answer != null && answer.result.decision !in listOf(QuantityDecision.NOT_SENT, QuantityDecision.UNKNOWN)) {
            delay(checks.remainingMs(answer.input, answer.result))
            expired = true
        }
    }

    val live = verified?.takeIf { it.matches(it.input) && checks.remainingMs(it.input, it.result) > 0 }
    val cached = previous
    val history = cached?.let { "历史参考 ${instrument.formatQuantity(it.maximum)} ${instrument.quantityUnit}，需重新确认" }
    val message = when {
        !ready -> "账户或行情尚未就绪"
        session.account.readOnly -> "当前账户只读"
        symbol == null -> "执行合约待确认"
        !valid -> "请先输入有效的订单价格"
        loading -> "正在核对券商上限"
        error != null -> listOfNotNull(error, history).joinToString(" · ")
        live == null -> history ?: "尚未确认最大数量"
        writeFailed -> "缓存写入失败，仅本次会话可用"
        else -> live.result.message
    }
    val singleText = answer?.let {
        if (expired || (it.result.decision !in listOf(QuantityDecision.NOT_SENT, QuantityDecision.UNKNOWN) &&
                checks.remainingMs(it.input, it.result) == 0L)) "该数量的校验已失效"
        else if (it.result.quota != null) "本次未确认交易数量，可使用右上角的平仓功能。"
        else it.result.message
    }
    val canCheck = order != null && order.lotsHundredths in instrument.minLotsHundredths..instrument.maxLotsHundredths &&
        order.lotsHundredths % instrument.lotStepHundredths == 0L
    return QuantityCapacityState(
        maximum = live?.result?.maximumLotsHundredths ?: cached?.maximum, message = message,
        loading = loading, referenceOnly = live == null, verification = live,
        onDemand = true, panels = panels, available = valid,
        reference = reference, singleText = singleText, checking = checking,
        checkSingle = if (canCheck && valid) ({ singleRequest++ }) else null,
    ) to { if (valid) manual++ }
}
