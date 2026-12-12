package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.time.Clock

/** Shares a live chart feed but never forwards a trading command to that feed's account. */
internal class HyperpropChartBroker(
    internal val source: BrokerPlugin,
    private val personal: HyperpropPersonalSession,
    private val sourceAvailable: () -> Boolean = { true },
    internal val sourceAccountId: String? = null,
) : BrokerPlugin by source {
    internal val chartSourceId: String = source.descriptor.id
    override val descriptor = BrokerDescriptor(HYPERPROP_BROKER_ID, "Hyperprop",
        "个人 API 的账户数据；行情来自 ${source.descriptor.name}。交易权限由个人密钥及 Hyperprop 账户授权决定。", simulated = false, environment = BrokerEnvironment.HYPERPROP)
    override val accounts = personal.check.accounts.map { AccountInfo(it.id, listOfNotNull(it.number, it.firm, it.accountType ?: "账户类型未提供").joinToString(" · "),
        readOnly = personal.check.scope != "trade") }
    override val instruments get() = source.instruments
    override val capabilities = BrokerCapabilities(orderKinds = OrderKind.entries.toSet(), modifyProtection = true, modifyPendingOrders = false,
        hedging = false, resynchronize = true, addProtection = true, removeProtection = true, atomicProtectionEdit = false,
        modifyPendingProtection = false)
    override val tradeFills: Flow<TradeFill> = emptyFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ownsSession = true
    private var active = true
    private val ready = MutableStateFlow(false)
    private val uncertain = MutableStateFlow(false)
    private val mutating = MutableStateFlow(false)
    private val status = MutableStateFlow("正在同步 Hyperprop 账户")
    private val catalogMutable = MutableStateFlow(BrokerCatalog(source.catalog.value.instruments, accounts))
    override val catalog: StateFlow<BrokerCatalog> = catalogMutable.asStateFlow()
    private val marketMutable = MutableStateFlow(source.market.value.copy(tradingReady = false, statusMessage = status.value))
    override val market: StateFlow<MarketSnapshot> = marketMutable.asStateFlow()
    private val snapshots = accounts.associate { account ->
        val balance = personal.check.accounts.first { it.id == account.id }.balance?.let { parseFixed(it, 6) }
        account.id to MutableStateFlow(AccountSnapshot(account.id, balance ?: 0, balanceKnown = balance != null, equityKnown = false, marginKnown = false))
    }
    private val accountDetailsMutable = MutableStateFlow<Map<String, HyperpropAccountDetails>>(emptyMap())
    internal val accountDetails: StateFlow<Map<String, HyperpropAccountDetails>> = accountDetailsMutable.asStateFlow()
    private val journalMutable = MutableStateFlow<Map<String, HyperpropJournalState>>(emptyMap())
    internal val journals: StateFlow<Map<String, HyperpropJournalState>> = journalMutable.asStateFlow()
    private val journalLock = Mutex()
    private val syncLock = Mutex()
    private val writeLock = Mutex()
    private val results = mutableMapOf<String, TradeResult>()
    init {
        scope.launch { source.catalog.collect { catalogMutable.value = BrokerCatalog(it.instruments, accounts) } }
        scope.launch { combine(source.market, ready, status, uncertain, mutating) { feed, synced, text, unknown, busy ->
            feed.copy(connected = feed.connected, tradingReady = feed.connected && synced && !unknown && !busy && active && sourceAvailable(),
                statusMessage = "$text · 行情 ${source.descriptor.name}")
        }.collect { marketMutable.value = it } }
        scope.launch {
            source.market.collect { feed ->
                val now = Clock.System.now().toEpochMilliseconds()
                val specs = source.catalog.value.instruments
                snapshots.forEach { (id, state) -> state.update { previous ->
                    hyperpropApplyDrawdown(hyperpropEstimateEquity(previous, feed, specs, now), accountDetailsMutable.value[id] ?: HyperpropAccountDetails())
                } }
            }
        }
        scope.launch {
            while (isActive) {
                try { resynchronize() } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { ready.value = false; status.value = "Hyperprop 同步失败，持仓或订单状态未确认" }
                delay(4_000)
            }
        }
    }
    override suspend fun resynchronize() {
        syncLock.lock()
        try {
            val accountData = personal.read("/trade/accounts")
            val positionData = personal.read("/trade/positions")
            val orderData = personal.read("/trade/orders/pending")
            val specs = source.catalog.value.instruments
            val details = accounts.associate { account -> account.id to hyperpropAccountDetails(accountData, account.id) }
            val next = accounts.associate { account ->
                val figures = hyperpropAccountFigures(accountData, account.id, Clock.System.now().toEpochMilliseconds())
                val positions = hyperpropPositions(positionData, account.id, specs)
                val orders = hyperpropWorkingOrders(orderData, account.id, specs)
                // Account and position responses are separate snapshots; a pre-fill equity cannot mark an open futures position.
                val safeFigures = if (positions.isNotEmpty()) figures.copy(equityKnown = false, equityMicros = 0) else figures
                val snapshot = safeFigures.copy(positions = hyperpropBindProtections(positions, orders), orders = orders,
                    trades = snapshots.getValue(account.id).value.trades,
                    orderCapacityRevision = details.getValue(account.id).capacityRevision)
                account.id to hyperpropApplyDrawdown(hyperpropEstimateEquity(snapshot, source.market.value, specs,
                    Clock.System.now().toEpochMilliseconds()), details.getValue(account.id))
            }
            accountDetailsMutable.value = details
            next.forEach { (id, snapshot) -> snapshots.getValue(id).value = snapshot }
            status.value = if (uncertain.value) "交易结果待核对，请到 Hyperprop 核对后重新连接" else "Hyperprop 账户已同步 · 交易权限以密钥和账户授权为准"
            ready.value = true
        } finally { syncLock.unlock() }
    }
    internal suspend fun refreshJournal(accountId: String, fromMs: Long) {
        require(accounts.any { it.id == accountId }) { "账户未授权" }
        journalLock.withLock {
            journalMutable.update { it + (accountId to (it[accountId] ?: HyperpropJournalState()).copy(loading = true)) }
            try {
                val result = personal.readJournal(accountId, fromMs, source.catalog.value.instruments)
                journalMutable.update { it + (accountId to result) }
                if (result.tradesLoaded) snapshots.getValue(accountId).update { it.copy(trades = result.trades) }
            } catch (cancel: CancellationException) {
                journalMutable.update { it + (accountId to (it[accountId] ?: HyperpropJournalState()).copy(loading = false)) }
                throw cancel
            } catch (_: Exception) {
                journalMutable.update { it + (accountId to (it[accountId] ?: HyperpropJournalState()).copy(loading = false, complete = false,
                    message = "订单日志读取失败，请刷新或在 Hyperprop 核对。")) }
            }
        }
    }
    internal suspend fun takeSession(): HyperpropPersonalSession = writeLock.withLock {
        check(active && ownsSession) { "Hyperprop 连接已关闭" }
        active = false
        ownsSession = false
        scope.cancel()
        personal
    }
    override fun disconnect() { active = false; scope.cancel(); if (ownsSession) { ownsSession = false; personal.close() } }
    override fun openSession(accountId: String): AccountSession {
        val account = accounts.firstOrNull { it.id == accountId } ?: error("账户未授权")
        return object : AccountSession {
            override val account = account
            override val state = snapshots.getValue(accountId).asStateFlow()
            override fun preview(request: OrderRequest): OrderPreview {
                val error = entryError(account, request)
                if (error != null) return OrderPreview(null, errors = listOf(error), marginKnown = false, feesKnown = false)
                val quote = source.market.value.quotes[request.symbol]!!
                val entry = if (request.kind == OrderKind.MARKET) (if (request.side == Side.BUY) quote.ask else quote.bid) else request.entryPrice
                val onlyReduce = hyperpropRequiresReduceOnly(accountDetailsMutable.value[accountId], state.value, request)
                return OrderPreview(entry, marginKnown = false, feesKnown = false, quoteRevision = source.market.value.revision,
                    warnings = listOf("请核对 Hyperprop 到期合约；报价来自 ${source.descriptor.name}，成交以 Hyperprop 为准") +
                        if (onlyReduce) listOf("本单将作为仅减仓单提交；持仓减少后可能被缩量或取消") else emptyList())
            }
            override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(null, errors = listOf("挂单修改正在验证"))
            override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity {
                if (!ready.value || uncertain.value || mutating.value) return OrderCapacity(message = "Hyperprop 账户状态未确认")
                return hyperpropOrderCapacity(accountDetailsMutable.value[accountId], state.value, request)
            }
            override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = refused()
            override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult = write(requestId) {
                entryError(account, request)?.let { throw IllegalArgumentException(it) }
                val spec = source.catalog.value.instruments.first { it.symbol == (request.sourceSymbol ?: request.symbol) }
                val body = hyperpropOrderBody(accountId, request.symbol, if (request.side == Side.BUY) "buy" else "sell",
                    when (request.kind) { OrderKind.MARKET -> "market"; OrderKind.LIMIT -> "limit"; OrderKind.STOP -> "stop" },
                    (request.lotsHundredths / 100).toInt(), request.entryPrice?.let { formatFixed(it, spec.priceDecimals) } ?: "")
                val withBrackets = JsonObject(body + buildMap {
                    request.stopLoss?.let { put("stop_loss", Json.parseToJsonElement(formatFixed(it, spec.priceDecimals))) }
                    request.takeProfit?.let { put("take_profit", Json.parseToJsonElement(formatFixed(it, spec.priceDecimals))) }
                    if (hyperpropRequiresReduceOnly(accountDetailsMutable.value[accountId], state.value, request))
                        put("reduce_only", JsonPrimitive(true))
                })
                "/trade/order" to withBrackets
            }
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult = write(requestId) {
                checkMutable(account)
                val position = state.value.positions.firstOrNull { it.id == positionId } ?: throw IllegalArgumentException("持仓已结束或未同步")
                require(position.lotsHundredths > 0 && position.lotsHundredths % 100 == 0L) { "持仓数量无效" }
                val body = hyperpropOrderBody(accountId, position.symbol, if (position.side == Side.BUY) "sell" else "buy", "market", (position.lotsHundredths / 100).toInt(), "")
                "/trade/order" to JsonObject(body + ("reduce_only" to JsonPrimitive(true)))
            }
            override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult = write(requestId) {
                checkMutable(account)
                require(state.value.orders.any { it.id == orderId }) { "订单已结束或未同步" }
                "/trade/order/cancel" to buildJsonObject { put("account_id", accountId); put("order_id", orderId) }
            }
            override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
                val reviewed = state.value.positions.firstOrNull { it.id == positionId }
                    ?: return TradeResult(false, "持仓已结束或未同步")
                return write(requestId, verify = {
                    state.value.positions.firstOrNull { it.id == positionId }?.let {
                        it.side == reviewed.side && it.lotsHundredths == reviewed.lotsHundredths && it.protectionEditable &&
                            it.stopLoss == stopLoss && it.takeProfit == takeProfit
                    } == true
                }) {
                checkMutable(account)
                val position = state.value.positions.firstOrNull { it.id == positionId } ?: throw IllegalArgumentException("持仓已结束或未同步")
                require(position.version == expectedVersion && position.protectionEditable && position.protectionRevision != null) { "持仓或保护单关系已变化" }
                val changedStop = stopLoss != position.stopLoss
                val changedTarget = takeProfit != position.takeProfit
                require(changedStop != changedTarget) { "每次只能修改一条止盈或止损" }
                val spec = source.catalog.value.instruments.firstOrNull { it.executionSymbol == position.symbol } ?: throw IllegalArgumentException("合约规格未确认")
                val quote = source.market.value.quotes[position.symbol]
                val binding = bindHyperpropContract(source.descriptor.id, spec, position.symbol)
                hyperpropContractError(binding, source.descriptor.id, spec, position.symbol, quote, Clock.System.now().toEpochMilliseconds())?.let { throw IllegalArgumentException(it) }
                positionProtectionError(spec, position, quote, stopLoss, takeProfit)?.let { throw IllegalArgumentException(it) }
                val price = if (changedStop) stopLoss else takeProfit
                if (price == null) {
                    val orderId = (if (changedStop) position.stopLossOrderId else position.takeProfitOrderId)
                        ?: throw IllegalArgumentException("该保护由多张订单组成，请在 Hyperprop 中逐项移除")
                    "/trade/order/detach-bracket" to buildJsonObject {
                        put("account_id", accountId); put("order_id", orderId); put("leg", if (changedStop) "stop_loss" else "take_profit")
                    }
                } else "/trade/position/set-bracket" to buildJsonObject {
                    put("account_id", accountId); put("contract", position.symbol)
                    put(if (changedStop) "stop_loss" else "take_profit", Json.parseToJsonElement(formatFixed(price, spec.priceDecimals)))
                }
                }
            }
            private fun refused() = TradeResult(false, "Hyperprop 主界面交易正在验证，当前只读")
        }
    }

    private fun checkMutable(account: AccountInfo) {
        require(active) { "账户已切换，请重新检查后操作" }
        require(!account.readOnly) { "当前密钥没有交易权限" }
        require(ready.value && !uncertain.value && !mutating.value) { "账户状态未确认，请在 Hyperprop 核对" }
    }

    private suspend fun write(requestId: String, verify: (() -> Boolean)? = null, prepare: () -> Pair<String, JsonObject>): TradeResult = writeLock.withLock {
        results[requestId]?.let { return@withLock it }
        if (requestId.isBlank() || requestId.length > 255 || requestId.any { it.code < 32 || it.code == 127 }) return@withLock TradeResult(false, "交易请求标识无效")
        try { resynchronize() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { ready.value = false; return@withLock TradeResult(false, "服务器状态同步失败，本次未发送交易请求") }
        val (path, body) = try { prepare() } catch (error: IllegalArgumentException) { return@withLock TradeResult(false, error.message ?: "交易参数无效") }
        mutating.value = true
        try {
            val outcome = personal.command(path, body, requestId)
            val result = when (outcome.succeeded) {
                true -> TradeResult(true, outcome.status, outcome.id)
                false -> TradeResult(false, outcome.status, outcome.id)
                null -> TradeResult(false, outcome.status, outcome.id, CommandOutcome.UNKNOWN)
            }
            if (outcome.succeeded == null) uncertain.value = true
            try { resynchronize() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { ready.value = false }
            if (result.accepted && verify != null) {
                repeat(3) {
                    if (ready.value && verify()) return@repeat
                    delay(250)
                    try { resynchronize() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { ready.value = false }
                }
            }
            val confirmed = if (result.accepted && verify != null && (!ready.value || !verify())) {
                uncertain.value = true
                TradeResult(false, "保护操作已发送，但最终状态未确认；请到 Hyperprop 核对后重新连接", outcome = CommandOutcome.UNKNOWN)
            } else result
            results[requestId] = confirmed
            confirmed
        } catch (rejected: HyperpropRejectedException) {
            TradeResult(false, rejected.message ?: "Hyperprop 拒绝了请求").also { results[requestId] = it }
        } catch (cancel: CancellationException) {
            uncertain.value = true
            results[requestId] = TradeResult(false, "请求中断，订单结果待核对", outcome = CommandOutcome.UNKNOWN)
            throw cancel
        } catch (_: Exception) {
            uncertain.value = true
            TradeResult(false, "订单结果待核对，请在 Hyperprop 确认后重新连接", outcome = CommandOutcome.UNKNOWN).also { results[requestId] = it }
        } finally { mutating.value = false }
    }

    private fun entryError(account: AccountInfo, request: OrderRequest): String? {
        if (request.nativePin != null || request.sourceSymbol?.let(::nativeFuturesProduct) != null) return "该券商没有已核实的自建合约映射"
        if (account.readOnly) return "当前密钥没有交易权限"
        if (personal.check.accounts.firstOrNull { it.id == account.id }?.onlyPerpetualMarkets == true)
            return "当前账户没有期货市场权限，请选择 CME 期货账户"
        if (!active || !sourceAvailable() || !ready.value || uncertain.value || mutating.value || !source.market.value.connected)
            return "账户或行情尚未就绪，请先核对连接"
        val spec = source.catalog.value.instruments.firstOrNull { it.symbol == (request.sourceSymbol ?: request.symbol) }
            ?: return "行情合约规格不可用"
        if (request.lotsHundredths < 100 || request.lotsHundredths % 100 != 0L || request.lotsHundredths > 100_000_000L)
            return "期货数量必须为正整数张"
        val binding = try { bindHyperpropContract(source.descriptor.id, spec, request.symbol) }
            catch (e: IllegalArgumentException) { return e.message ?: "合约未确认" }
        val quote = source.market.value.quotes[request.symbol]
        hyperpropContractError(binding, source.descriptor.id, spec, request.symbol, quote, Clock.System.now().toEpochMilliseconds())?.let { return it }
        if (request.kind != OrderKind.MARKET && request.entryPrice?.let { it > 0 && it % spec.tickSize == 0L } != true)
            return "请输入符合最小变动单位的价格"
        val capacity = hyperpropOrderCapacity(accountDetailsMutable.value[account.id], snapshots.getValue(account.id).value, request)
        val maximum = capacity.maximumLotsHundredths
        if (maximum != null && request.lotsHundredths > maximum)
            return capacity.message?.let { "$it，请调整数量" } ?: "下单数量超过 Hyperprop 基础规则估算上限，请调整数量"
        if ((request.stopLoss != null || request.takeProfit != null) &&
            hyperpropRequiresReduceOnly(accountDetailsMutable.value[account.id], snapshots.getValue(account.id).value, request))
            return "当前额度下本单需作为仅减仓单提交；请取消本单止盈止损，并检查账户规则和挂单"
        return entryProtectionError(spec, request, quote!!)
    }
}

internal val BrokerPlugin.chartSourceId: String
    get() = (this as? HyperpropChartBroker)?.chartSourceId ?: descriptor.id

/** Both accounts operate on the same underlying market subscription. */
internal val BrokerPlugin.chartFeed: BrokerPlugin
    get() = (this as? HyperpropChartBroker)?.source ?: this
