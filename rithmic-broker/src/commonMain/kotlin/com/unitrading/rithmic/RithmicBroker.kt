package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.diagnostics.ApiSource
import com.unitrading.broker.diagnostics.ApiRequestLog
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Clock

/** History depth per series: twice the largest indicator period, like the Tradovate adapter. */
const val RITHMIC_CHART_BARS = 2500
/** A small recent window gets the first screen on a cold cache before the deep backfill. */
private const val RITHMIC_FIRST_PAGE_BARS = 320
/** Load the latest 2,000 completed bars before extending into older history. */
private const val RITHMIC_RECENT_BARS = 2_000
private const val QUOTE_FRESH_MS = 15_000L
/** Upper bound for the list loaded at login; anything beyond it stays reachable through search. */
private const val PRODUCT_LIST_LIMIT = 200
/** How often an idle background history reader looks for work without being woken. */
private const val PRELOAD_IDLE_MS = 15_000L
/** Before a continuous series whose front month is not resolved yet is tried again. */
private const val PRELOAD_ROUTE_RETRY_MS = 15_000L
/** Before a failed series is read again; multiplied by its number of failures. */
private const val PRELOAD_RETRY_MS = 5 * 60_000L
/** Before a series the server had no bars for is asked for again. */
private const val PRELOAD_EMPTY_RETRY_MS = 60 * 60_000L
/** Minute-bar replay can lag the live close by tens of seconds. */
private val CLOSED_MINUTE_RETRY_DELAYS_MS = listOf(1_000L, 4_000L, 10_000L, 20_000L, 30_000L)
// Absolute deadlines from the close: +3s, +10s, +30s, +60s.
private val AUDIT_DELAYS_MS = listOf(3_000L, 7_000L, 20_000L, 30_000L)
private const val LIVE_CLOSE_CLOCK_SKEW_MS = 2_000L
private const val UNPAIRED_PROTECTION = "止损和止盈是两张互不关联的订单，成交一条不会撤销另一条"
private const val REMOVE_BY_CANCEL = "这里不能移除止损/止盈；要去掉一条，请撤销它的挂单"
/** How long adding the second protection line waits for the server to show the first one cancelled before giving up. */
private const val REPLACE_WAIT_MS = 10_000L

/**
 * R | Protocol API adapter. Four plant connections (ticker, order, PnL, history) share one login;
 * every number shown comes from the server, and nothing is ever re-sent after an unknown result.
 */
class RithmicBroker(
    private val credentials: RithmicCredentials,
    private val wire: RithmicWire = KtorRithmicWire(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val candleCacheStore: CandleCacheStore? = null,
    private val chartCacheBars: Int = RITHMIC_CHART_BARS,
    private val chartCacheCapacity: Int = chartCacheBars,
    private val automaticHistoryLimit: Int = Int.MAX_VALUE,
    private val sharedHistoryScheduler: HistoryReplayScheduler? = null,
    private val ratioStore: RithmicRatioStore? = null,
    private val cacheIdentity: String = credentials.brokerId,
    private val onDemandHistory: Boolean = false,
    private val pfStore: RithmicPfStore? = null,
) : BrokerPlugin, CopyTradingAccess, RegularChartHistory, SessionRangeChartFeed, ChartHistoryRecovery, AnalyticsHistoryProvider, BrokerExchangeClock {
    private val reportedTime = MutableStateFlow<Long?>(null)
    override val exchangeTimeMs = reportedTime.asStateFlow()

    // Under lock, share a coarse clock across accounts. Quote display may use receipt time
    // for an undated packet, but such a packet must never unlock a risk setting.
    private fun noteExchangeTime(time: Long?) {
        if (time == null) return
        val previous = reportedTime.value
        if (previous == null || time / 10_000L > previous / 10_000L) reportedTime.value = time
    }

    private val api = RithmicApiMeter()
    val apiUsage: StateFlow<RithmicApiUsage> = api.usage
    override val descriptor = BrokerDescriptor(credentials.brokerId,
        if (credentials.systemName.trim().startsWith("Rithmic", ignoreCase = true)) credentials.systemName.trim() else "Rithmic · ${credentials.systemName.trim()}",
        "R | Protocol 行情与净额期货账户", simulated = !credentials.environment.live,
        environment = when (credentials.environment) {
            RithmicEnvironment.TEST -> BrokerEnvironment.RITHMIC_TEST
            RithmicEnvironment.PAPER -> BrokerEnvironment.RITHMIC_PAPER
            RithmicEnvironment.LIVE -> BrokerEnvironment.RITHMIC_LIVE
        })
    // A pending entry's bracket is a distance in ticks, which a new entry price takes along.
    override val capabilities = BrokerCapabilities(hedging = false, resynchronize = true,
        addProtection = false, removeProtection = false, atomicProtectionEdit = false, ocoProtection = true,
        bracketsFollowEntry = true, secondHistory = true)
    private val mutableCatalog = MutableStateFlow(BrokerCatalog(emptyList(), emptyList()))
    override val catalog: StateFlow<BrokerCatalog> = mutableCatalog.asStateFlow()
    override val instruments get() = catalog.value.instruments
    override val accounts get() = catalog.value.accounts
    private val mutableMarket = MutableStateFlow(MarketSnapshot(connected = false, tradingReady = false, statusMessage = "尚未连接"))
    override val market: StateFlow<MarketSnapshot> = mutableMarket.asStateFlow()
    private val alertQuotes = QuoteEvents()
    override val quoteEvents = alertQuotes.events
    override val quoteConnection = alertQuotes.connection
    private val tradeEvents = MutableSharedFlow<TradeFill>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val tradeFills = tradeEvents.asSharedFlow()
    private val tape: SharedTradeFeed = SharedTradeFeed(MarketProvider.RITHMIC, scope, catalog, now) {
        scope.launch { if (marketReady && !stopped) syncQuoteSubscriptions() }
    }
    override val marketData: MarketDataSource get() = tape
    // Under lock. A ticker may already be live when a view asks for today's history.
    private val tapeJoins = mutableMapOf<TradeStream, TapeJoin>()
    private val flowWindow = RithmicOrderFlow()
    private val mutableOrderFlow = MutableStateFlow(OrderFlowSnapshot())
    override val orderFlow: StateFlow<OrderFlowSnapshot> = mutableOrderFlow.asStateFlow()
    private val orderFlowSyncLock = Mutex()
    private var requestedOrderFlow: String? = null
    private var requestedFlowRevision = 0L
    private var activeFlowRevision = -1L
    private var orderFlowExecution: String? = null
    private var subscribedDepth: String? = null
    private var flowPublishJob: Job? = null

    private val lock = Mutex()
    private val commandLock = Mutex()
    private val connectLock = Mutex()
    private val chartLock = Mutex()
    /** The recent pages of every chart bypass this; only deeper background history is serialized. */
    private val chartBackfillLock = Mutex()
    private val historyScheduler = sharedHistoryScheduler ?: HistoryReplayScheduler()
    private data class HistoryFocus(val symbol: String, val timeframe: Timeframe?, val range: RangeSeries?)
    private val focusedHistory = MutableStateFlow<HistoryFocus?>(null)
    private val foregroundHistory = MutableStateFlow(true)
    private val quoteSyncLock = Mutex()
    private val specLocks = mutableMapOf<String, Mutex>()
    private val specSlots = Semaphore(4)
    private val productListSlots = Semaphore(2)
    private var ticker: RithmicPlant? = null
    private var orderPlant: RithmicPlant? = null
    private var pnlPlant: RithmicPlant? = null
    private var historyPlant: RithmicPlant? = null
    private var fcmId = ""
    private var ibId = ""
    private var userType = RithmicEnums.USER_TYPE_TRADER
    private var accountInfos = emptyList<AccountInfo>()
    private var tradeRoutes = emptyMap<String, String>()
    private val specs = mutableMapOf<String, RithmicSpec>()
    /** [candidates] are the exchanges listing the product, routable ones first; the first that names a front month becomes [exchange]. */
    private data class ContinuousRoute(val productCode: String, val exchange: String, val tradeSymbol: String?, val checkedAt: Long?, val status: String?, val candidates: List<String> = listOf(exchange))
    private val continuousRoutes = mutableMapOf<String, ContinuousRoute>()
    private val orders = mutableMapOf<String, RithmicOrder>()
    // A mapping fallback (previous value or zero) is not terminal fill evidence.
    private val confirmedCopyTotals = mutableSetOf<String>()
    private val fills = mutableMapOf<String, RithmicFill>()
    private val positions = mutableMapOf<Pair<String, String>, RithmicPosition>()
    private val financials = mutableMapOf<String, RithmicFinancials>()
    private var risks = emptyMap<String, RithmicRisk>()
    private val rmsBooks = MutableStateFlow<Map<String, RmsBook>>(emptyMap())
    private val pf = pfStore?.takeUnless { credentials.environment == RithmicEnvironment.TEST }
        ?.let { RithmicPfLimits(scope, lock, it) }
    private val rmsRefreshLock = Mutex()
    private val ratioWriteLock = Mutex()
    private var rmsRevision = 0L
    private val brackets = mutableMapOf<String, BracketLevels>()
    private data class QuoteSides(val bid: Long?, val ask: Long?, val time: Long, val bidSize: Long? = null, val askSize: Long? = null)
    private val quoteSides = mutableMapOf<String, QuoteSides>()
    private data class QuoteTrade(val price: Long?, val reference: Long?, val time: Long)
    private val quoteTrades = mutableMapOf<String, QuoteTrade>()
    private var quotes = emptyMap<String, Quote>()
    private val subscribedQuotes = mutableSetOf<String>()
    // Dated contracts own the tape. An alias, its dated chart and every panel share the same stream.
    private val intraday = mutableMapOf<String, RithmicIntraday>()
    private val nativeFeeds = mutableSetOf<Pair<String, Timeframe>>()
    private var history = emptyMap<Pair<String, Timeframe>, List<Candle>>()
    private var electronicSources = emptyMap<Pair<String, Timeframe>, Pair<String, Timeframe>>()
    private val calendarRevisions = mutableMapOf<Pair<String, Timeframe>, String>()
    private var electronicHistory = emptyMap<Pair<String, Timeframe>, List<Candle>>()
    /** Only completed candles from the broker may become disk checkpoints. */
    private val confirmedHistory = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    /** Last on-disk checkpoint read for each chart; live-built candles are never trusted anchors. */
    private val trustedChartCache = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    // Non-audited native resolutions (e.g. seconds) retain their original namespace.
    // Neither the minute ledger nor its dependent charts read prices from v4.
    private var candleCache = CandleCache(candleCacheStore, "rithmic-v4-$cacheIdentity", chartCacheCapacity)
    // Explicit electronic ranges have their own session and dependency stamps.
    private var dayPages = RithmicDerivedPages(candleCacheStore, cacheIdentity, chartCacheCapacity)
    private val liveReviewStatus = MutableStateFlow<List<RithmicReviewStatus>>(emptyList())
    val reviewStatus: StateFlow<List<RithmicReviewStatus>> = liveReviewStatus.asStateFlow()
    private var checks = RithmicCloseChecks(candleCacheStore, cacheIdentity, chartCacheCapacity, liveReviewStatus)
    private var basis = RithmicBasisCache(candleCacheStore, cacheIdentity, chartCacheCapacity, candleCache, checks)
    private val auditTimers = mutableMapOf<ReviewKey, Job>()
    private val auditGeneration = mutableMapOf<ReviewKey, Long>()
    private val lastAudit = mutableMapOf<ReviewKey, Long>()
    private val interrupted = mutableMapOf<ReviewKey, List<Long>>()
    private fun audited(key: ReviewKey) = candleCacheStore != null &&
        (key.second.composedFromMinutes() || key.second == Timeframe.M1)
    private val regular = RegularHistory(candleCacheStore, "rithmic-v4-$cacheIdentity", chartCacheBars, scope, now, chartCacheCapacity,
        ::historyPriority,
        auditedRead = if (candleCacheStore == null) null else ::regularCheckedHistory,
        auditedWrite = if (candleCacheStore == null) null else ::queueRangeAudit,
        identity = cacheIdentity, read = ::regularRange)
    override val regularHistory = regular.history
    override fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) =
        regular.watch(visible, if (candleCacheStore == null || onDemandHistory) emptyList() else prefetch)
    /** Continuous series showing their dated contract alone because the alias had no bars. They stay out of the cache, so the next run asks the alias again. */
    private val singleContractSeries = mutableSetOf<Pair<String, Timeframe>>()
    /** Series whose live bars are subscribed: one for each chart series being watched. */
    private val barSubscriptions = mutableSetOf<Pair<String, Timeframe>>()
    private val barSubscriptionContracts = mutableMapOf<Pair<String, Timeframe>, String>()
    /** Closed timestamps from the active native stream take precedence over an in-flight bootstrap. */
    private val nativeClosedStarts = mutableMapOf<Pair<String, Timeframe>, MutableSet<Long>>()
    /** An intraday stream is live only after its current bar has a verified prefix. */
    private val joiningBars = mutableMapOf<Pair<String, Timeframe>, FormingBarBootstrap>()
    private val mutableMinutePreviews = MutableStateFlow(emptyMap<String, Candle>())
    /** Only for painting the first minute while the history plant is catching up. */
    val minutePreviews = mutableMinutePreviews.asStateFlow()
    private val joiningJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val verifiedStreams = mutableSetOf<Pair<String, Timeframe>>()
    private val rangeTargets = MutableStateFlow(emptySet<RangeSeries>())
    private val mutableRangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
    override val rangeCharts = mutableRangeCharts.asStateFlow()
    private val rangeChartLock = Mutex()
    /** Range histories are requested only for open charts and replayed one at a time. */
    private var rangeCache = candleCacheStore?.let { RangeHistoryCache(it, "rithmic-$cacheIdentity", chartCacheCapacity) }
    private val rangeSubscriptions = mutableMapOf<RangeSeries, RithmicRangeStream>()
    /** Series read whole in the background so that their charts open from the cache, most wanted first. */
    private val preloadTargets = MutableStateFlow<List<Pair<String, Timeframe>>>(emptyList())
    private val preloadWake = Channel<Unit>(2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private fun wakePreload() { repeat(2) { preloadWake.trySend(Unit) } }
    private var preloadJob: Job? = null
    private val preloadRunning = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val preloadDeepRunning = mutableSetOf<Pair<String, Timeframe>>()
    private val preloadDeepPending = mutableSetOf<Pair<String, Timeframe>>()
    private val preloadDeepRetryAt = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val preloadRetryAt = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val preloadFailures = mutableMapOf<Pair<String, Timeframe>, Int>()
    private var accountFlows = emptyMap<String, MutableStateFlow<AccountSnapshot>>()
    private val localEvents = mutableMapOf<String, List<ActivityEvent>>()
    private val results = mutableMapOf<String, Pair<String, TradeResult>>()
    private val unknownCommands = mutableSetOf<String>()
    private val attemptedRecovery = mutableSetOf<String>()
    private data class Awaiting(val account: String, val kind: String, val entity: String?, val tag: String, val started: Long,
        val expectedPrice: Long? = null, val baselineSequence: String? = null, val symbol: String? = null, val resizeTotal: Long? = null, val resizeAccepted: Boolean = false)
    private val awaiting = mutableMapOf<String, Awaiting>()
    private val notifiedFills = mutableSetOf<String>()
    // Capture net quantity before sending. The position stream may already include the fill by notification time.
    private data class SoundIntent(val account: String, val symbol: String, val side: Side, val closing: Long)
    private val soundIntents = linkedMapOf<String, SoundIntent>()
    private val marketAdds = RithmicMarketAdds { account, symbol ->
        awaiting.values.any { it.account == account && it.symbol == symbol && it.resizeAccepted }
    }
    // Only receipts from this connection can authorize increasing protection for a copied entry.
    private val copiedBaskets = linkedMapOf<Pair<String, String>, Long>()
    private var connected = false
    private var marketReady = false
    private val cacheResetState = MutableStateFlow(false)
    private var cacheResetting: Boolean
        get() = cacheResetState.value
        set(value) { cacheResetState.value = value }
    /** Changes whenever a connection is invalidated, fencing replies from an earlier session. */
    private var marketGeneration = 0L
    private var connecting = false
    private var synchronizing = false
    private var stopped = false
    private var problem = "正在连接 Rithmic"
    /** Every chart series kept live. The first is the chart the user works on: it is served first and owns the leader check. */
    private var watched: List<Pair<String, Timeframe>> = emptyList()
    private val watching: Pair<String, Timeframe>? get() = watched.firstOrNull()
    private var quoteWatchSymbols = emptySet<String>()
    private val watchJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val completedChartReplays = mutableSetOf<Pair<String, Timeframe>>()
    private val chartIssues = MutableStateFlow(emptyMap<Pair<String, Timeframe>, ChartHistoryIssue>())
    private var quoteWatchJob: Job? = null
    private var maintenance: Job? = null
    private var reconnectJob: Job? = null
    private var recoveryJob: Job? = null
    /** Leader checks in flight, by continuous symbol. */
    private val continuousJobs = mutableMapOf<String, Job>()
    private var productListJob: Job? = null
    private var liveSince = 0L

    // ───────────────────────────── connection ─────────────────────────────

    suspend fun connect(onProgress: (String) -> Unit = {}) = withContext(scope.coroutineContext.minusKey(Job)) {
        check(!stopped)
        connectLock.withLock {
            val connectingGeneration = lock.withLock {
                marketGeneration++
                connecting = true; connected = false; marketReady = false; problem = "正在连接 ${descriptor.name}"
                watchJobs.values.forEach { it.cancel() }
                closedReplayJobs.values.forEach { it.cancel() }
                preloadRunning.values.forEach { it.cancel() }
                resetChartStreams()
                resetRangeCharts()
                resetOrderFlow("连接已重置，等待重新订阅"); publish()
                marketGeneration
            }
            regular.connectionLost()
            onProgress(problem)
            closePlants(logout = false)
            val gateway = credentials.normalizedGateway
            try {
                val systems = systemNames(gateway)
                if (systems.isNotEmpty() && systems.none { it.equals(credentials.systemName.trim(), ignoreCase = true) })
                    throw RithmicRemoteException("system", "系统名称“${credentials.systemName}”不在该网关提供的列表中：${systems.joinToString("、")}")
                onProgress("正在登录 Rithmic 订单服务…")
                val order = openPlant("order", gateway, ::orderEvent)
                order.login(credentials, RithmicEnums.INFRA_ORDER)
                loadLoginInfo(order)
                loadAccounts(order)
                val loginStamps = lock.withLock { accountInfos.associate { it.id to pf?.stamp(it.id) } }
                onProgress("服务器已返回 ${accountInfos.size} 个账户，正在读取交易路由、订单和成交…")
                loadTradeRoutes(order)
                lock.withLock { synchronizing = true; protectionResizer.reset(); marketAdds.reset(); copiedBaskets.clear(); orders.clear(); confirmedCopyTotals.clear(); fills.clear(); brackets.clear() }
                for (account in accountInfos) subscribeAccount(order, account.id)
                lock.withLock { synchronizing = false }
                onProgress("正在登录盈亏服务…")
                val pnl = openPlant("pnl", gateway, ::pnlEvent)
                pnl.login(credentials, RithmicEnums.INFRA_PNL)
                lock.withLock { positions.clear(); financials.clear(); reportedTime.value = null }
                for (account in accountInfos) subscribePnl(pnl, account.id)
                onProgress("正在登录行情服务…")
                val connection = MarketSession(MarketProvider.RITHMIC)
                val tick = openPlant("ticker", gateway) { tickerEvent(it, connection) }
                tick.login(credentials, RithmicEnums.INFRA_TICKER, aggregatedQuotes = false)
                lock.withLock { quoteSides.clear(); quoteTrades.clear(); quotes = emptyMap(); subscribedQuotes.clear() }
                onProgress("正在登录历史数据服务…")
                val hist = openPlant("history", gateway, ::historyEvent)
                hist.login(credentials, RithmicEnums.INFRA_HISTORY)
                lock.withLock { barSubscriptions.clear(); barSubscriptionContracts.clear(); nativeFeeds.clear() }
                onProgress("正在加载合约规格…")
                val wanted = lock.withLock { (orders.values.filter { it.active }.map { it.symbol to it.exchange } +
                    positions.values.filter { it.net != 0L }.map { it.symbol to it.exchange } + fills.values.map { it.symbol to "" }).distinct() }
                withTimeoutOrNull(30_000) { hydrateSpecs(wanted) }
                lock.withLock {
                    check(marketGeneration == connectingGeneration && order.connected && pnl.connected && tick.connected && hist.connected) {
                        "连接期间服务中断，请重试"
                    }
                    connected = true; marketReady = true; connecting = false; liveSince = now()
                    tape.connected(connection)
                    problem = if (accountInfos.isEmpty()) "当前登录没有可访问的交易账户" else "已连接 · ${descriptor.name} · 净额持仓"
                    rebuild()
                    // The initial RMS replies precede the P&L snapshot. The empty
                    // placeholder created by loadAccounts is never proof of flatness.
                    for ((id, stamp) in loginStamps) acceptPf(id, stamp)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                closePlants(logout = true)
                lock.withLock { connecting = false; connected = false; marketReady = false; problem = safeRithmicMessage(error.message ?: "连接失败"); publish() }
                throw error
            }
        }
        // Rithmic has no contract list to read at login, so start from the product the Tradovate adapter loads;
        // with an empty catalog the app would stop on its manual search page.
        if (lock.withLock { marketReady && specs.isEmpty() }) {
            onProgress("正在加载默认合约…")
            try { withTimeoutOrNull(15_000) { searchInstruments("MES", backgroundSpecs = true) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* The manual search page stays available. */ }
        }
        onProgress(problem)
        watched.forEach { startWatch(it, restart = true) }
        reconcileRangeCharts()
        regular.reconnected()
        refreshQuoteWatch()
        wakePreload()
        scope.launch { syncOrderFlow() }
        startMaintenance()
        productListJob?.cancel()
        productListJob = scope.launch { syncProductList() }
    }

    private suspend fun openPlant(name: String, gateway: String, onEvent: suspend (ProtoMessage) -> Unit): RithmicPlant {
        lateinit var plant: RithmicPlant
        plant = RithmicPlant(name, wire.socket(gateway), scope, now, onEvent, { reason ->
            scope.launch {
                val active = lock.withLock {
                    val current = when (name) {
                        "order" -> orderPlant === plant
                        "pnl" -> pnlPlant === plant
                        "ticker" -> ticker === plant
                        "history" -> historyPlant === plant
                        else -> false
                    }
                    if (stopped || !current) return@withLock false
                    marketGeneration++
                    connected = false; marketReady = false; problem = "$reason，正在等待重新连接"
                    watchJobs.values.forEach { it.cancel() }
                    closedReplayJobs.values.forEach { it.cancel() }
                    preloadRunning.values.forEach { it.cancel() }
                    resetChartStreams()
                    resetRangeCharts()
                    resetOrderFlow("连接中断，逐笔窗口已清空"); publish()
                    true
                }
                if (active) { regular.connectionLost(); scheduleReconnect() }
            }
        }, historyScheduler = historyScheduler.takeIf { name == "history" }, api = api)
        plant.start()
        when (name) { "order" -> orderPlant = plant; "pnl" -> pnlPlant = plant; "ticker" -> ticker = plant; "history" -> historyPlant = plant }
        return plant
    }

    /** Documented handshake: ask a fresh connection for the system names, then close it before logging in. */
    private suspend fun systemNames(gateway: String): List<String> = try {
        val probe = RithmicPlant("probe", wire.socket(gateway), scope, now, {}, {}, api = api)
        probe.start()
        try { withTimeout(10_000) { probe.request(Rt.REQUEST_SYSTEM_INFO) {} }.flatMap { it.strings(Rf.SYSTEM_NAME) }.distinct() }
        finally { probe.close(logout = false) }
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { emptyList() }

    private suspend fun loadLoginInfo(order: RithmicPlant) {
        // An FCM/IB-less reply still logs in; account-scoped requests then go out unscoped, as the public clients do.
        val info = order.request(Rt.REQUEST_LOGIN_INFO) {}.lastOrNull { it.has(Rf.FCM_ID) || it.has(Rf.IB_ID) || it.has(Rf.USER_TYPE) }
        fcmId = info?.str(Rf.FCM_ID)?.trim() ?: ""
        ibId = info?.str(Rf.IB_ID)?.trim() ?: ""
        userType = info?.int(Rf.USER_TYPE)?.takeIf { it in 1..3 } ?: RithmicEnums.USER_TYPE_TRADER
    }

    private suspend fun loadAccounts(order: RithmicPlant) {
        val rows = order.request(Rt.REQUEST_ACCOUNT_LIST) { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); int32(Rf.USER_TYPE, userType) }
        val mapped = rows.mapNotNull { row ->
            val id = row.str(Rf.ACCOUNT_ID)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return@mapNotNull null
            AccountInfo(id, row.str(Rf.ACCOUNT_NAME)?.trim()?.takeIf { it.isNotEmpty() } ?: id, row.str(Rf.ACCOUNT_CURRENCY)?.trim()?.ifEmpty { null } ?: "USD")
        }.distinctBy { it.id }
        // A login reads the line afresh, so what a dropped connection left behind cannot stand in for it.
        val lines = rows.mapNotNull { row -> row.str(Rf.ACCOUNT_ID)?.trim()?.takeIf { id -> mapped.any { it.id == id } }?.let { it to parseRiskUpdate(row, null) } }.toMap()
        lock.withLock {
            risks = lines
            rmsBooks.value = emptyMap()
            accountInfos = mapped
            pf?.bind(credentials, fcmId, ibId, mapped)
            accountFlows = mapped.associate { it.id to (accountFlows[it.id] ?: MutableStateFlow(AccountSnapshot(it.id, 0, balanceKnown = false, equityKnown = false, marginKnown = false))) }
        }
    }

    private suspend fun loadTradeRoutes(order: RithmicPlant) {
        val rows = order.request(Rt.REQUEST_TRADE_ROUTES) { bool(Rf.SUBSCRIBE_FLAG, true) }
        lock.withLock { tradeRoutes = routesFrom(rows, tradeRoutes) }
    }

    private fun routesFrom(rows: List<ProtoMessage>, previous: Map<String, String>): Map<String, String> {
        val routes = previous.toMutableMap()
        val defaults = mutableSetOf<String>()
        for (row in rows) {
            val exchange = row.str(Rf.EXCHANGE)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val route = row.str(Rf.TRADE_ROUTE)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val status = row.str(Rf.ROUTE_STATUS)?.trim()?.lowercase()
            if (status != null && status.isNotEmpty() && status != "up" && status != "open" && status != "active") continue
            val isDefault = row.bool(Rf.IS_DEFAULT_ROUTE) == true
            if (isDefault || exchange !in defaults && exchange !in routes) routes[exchange] = route
            if (isDefault) defaults.add(exchange)
        }
        return routes
    }

    /** Only connect, explicit refresh and account resync read 304/306. Never poll on every price or lot edit. */
    private suspend fun reloadRms(order: RithmicPlant, accountId: String, initial: Boolean = false,
        explicit: Boolean = false) = rmsRefreshLock.withLock {
        if (orderPlant !== order) return@withLock
        val before = if (explicit && pf != null) lock.withLock { pfStamp(accountId) } else null
        fun ProtoWriter.account() { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId) }
        suspend fun read(template: Int): List<ProtoMessage>? = try {
            order.request(template, if (initial) 30_000 else 10_000) {
                account()
                if (template == Rt.REQUEST_ACCOUNT_RMS_INFO) int32(Rf.USER_TYPE, userType)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        val rows = read(Rt.REQUEST_ACCOUNT_RMS_INFO)
        val productRows = read(Rt.REQUEST_PRODUCT_RMS_INFO)
        val account = rows?.let { accountLimits(it, accountId) }
        val products = productRows?.let { productLimits(it, accountId) }
        val saved = if (!initial) null else try {
            ratioStore?.read(descriptor.id, accountId)?.takeIf { it in 1..100 }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        lock.withLock applyResults@{
            if (orderPlant !== order || accountInfos.none { it.id == accountId }) return@applyResults
            val previous = rmsBooks.value[accountId] ?: RmsBook(manual = saved)
            // Commit both tables together. A partial refresh may tighten the last known
            // limits, but must never discard a previously enforced ceiling.
            val partial = account == null || products == null ||
                previous.account.missingFrom(account) ||
                previous.products.any { (code, row) -> row.limits.missingFrom(products[code]?.limits) }
            val nextProducts = if (partial) previous.products.toMutableMap().apply {
                for ((root, row) in products.orEmpty()) {
                    val old = get(root)
                    put(root, row.copy(limits = old?.limits?.tighten(row.limits) ?: row.limits))
                }
            } else products.orEmpty()
            val nextAccount = if (partial) previous.account.tighten(account ?: RmsLimits()) else requireNotNull(account)
            val next = previous.copy(account = nextAccount, products = nextProducts, incomplete = partial, revision = ++rmsRevision)
            rmsBooks.value = rmsBooks.value + (accountId to next)
            if (rows != null) parseRiskSettings(rows, accountId, risks[accountId])?.let { risks = risks + (accountId to it) }
            if (!initial) rebuild()
            if (explicit) acceptPf(accountId, before)
        }
    }

    private fun pfFlat(id: String): Boolean {
        val slot = pf?.get(id) ?: return false
        val snapshot = accountFlows[id]?.value ?: return false
        if (stopped || !market.value.tradingReady || !slot.settled || !snapshot.holdingsComplete ||
            snapshot.positions.isNotEmpty() || snapshot.orders.isNotEmpty() ||
            positions.values.any { it.accountId == id && it.net != 0L } ||
            orders.values.any { it.accountId == id && it.active } ||
            awaiting.values.any { it.account == id } || unknownCommands.isNotEmpty()) return false
        return true
    }

    private fun pfStamp(id: String): RithmicPfLimits.Stamp? = pf?.stamp(id)?.let {
        if (pfFlat(id)) it else it.copy(version = -1)
    }

    private fun acceptPf(id: String, before: RithmicPfLimits.Stamp?) {
        val pf = pf ?: return
        val book = rmsBooks.value[id] ?: return
        pf.accept(id, book, before ?: return, pfFlat(id), now())
    }

    /** A separate display stream. Never substitutes for the live order or risk-sizing check. */
    fun pfReference(accountId: String, symbol: String, side: Side): Flow<CapacityReference?> {
        val limits = pf ?: return flowOf(null)
        return limits.changes.map {
            val input = lock.withLock {
                val slot = limits.get(accountId) ?: return@withLock null
                if (slot.invalid || !slot.settled || stopped || !market.value.tradingReady) return@withLock null
                val snapshot = accountFlows[accountId]?.value?.takeIf { it.holdingsComplete } ?: return@withLock null
                val rms = rmsBooks.value[accountId] ?: return@withLock null
                val spec = specs[symbol] ?: return@withLock null
                if (spec.instrument.isContinuous || spec.productCode?.uppercase() != rmsRoot(null, symbol) ||
                    cmeFuturesProduct(symbol) != null && cmeFuturesProduct(spec.instrument) == null) return@withLock null
                PfReferenceInput(slot.firm, symbol, side, snapshot, rms, slot.live, slot.historicalBook, slot.writeFailed)
            }
            input?.project()
        }.distinctUntilChanged()
    }

    fun ratioInfo(accountId: String, symbol: String, product: String?, side: Side): Flow<RithmicRatioInfo> {
        val root = rmsRoot(product, symbol)
        return rmsBooks.map { (it[accountId] ?: RmsBook()).info(root, side) }.distinctUntilChanged()
    }

    /** Only the selected subaccount is changed. The server's per-order ceilings are immutable. */
    suspend fun setMicroRatio(accountId: String, ratio: Int?) = ratioWriteLock.withLock {
        require(ratio == null || ratio in 1..100)
        require(rmsBooks.value.containsKey(accountId))
        withContext(NonCancellable) {
            ratioStore?.write(descriptor.id, accountId, ratio)
            lock.withLock save@{
                val before = rmsBooks.value[accountId] ?: return@save
                val next = before.copy(manual = ratio, revision = ++rmsRevision)
                rmsBooks.value = rmsBooks.value + (accountId to next)
                pf?.get(accountId)?.takeIf { it.live != null && !it.invalid }?.let {
                    it.live = next.pfProjection(it.firm, it.environment)
                    pf.changed()
                }
                rebuild()
            }
        }
    }

    private suspend fun subscribeAccount(order: RithmicPlant, accountId: String) {
        fun ProtoWriter.account() { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId) }
        order.request(Rt.REQUEST_SUBSCRIBE_ORDER_UPDATES) { account() }
        runCatching { order.request(Rt.REQUEST_SUBSCRIBE_BRACKET_UPDATES) { account() } }
        // The open-order snapshot arrives as notifications with is_snapshot; the reply itself only closes the request.
        order.request(Rt.REQUEST_SHOW_ORDERS, 30_000) { account() }
        refreshBrackets(order, accountId)
        reloadRms(order, accountId, initial = true)
        // Display data: a system without this stream costs the login nothing, so nothing waits for the reply.
        scope.launch {
            try { order.request(Rt.REQUEST_ACCOUNT_RMS_UPDATES) { account(); string(Rf.REQUEST, "subscribe"); int32(Rf.UPDATE_BITS, RithmicEnums.RMS_UPDATE_AUTO_LIQ_CURRENT_VALUE) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* The line stays at what the login read. */ }
        }
        try {
            val end = now() / 1_000
            val rows = order.request(Rt.REQUEST_SHOW_FILL_HISTORY, 30_000) {
                account(); string(Rf.INDEX_FORMAT, "ssboe"); int32(Rf.START_INDEX, (end - FILL_HISTORY_SECONDS).toInt()); int32(Rf.FINISH_INDEX, end.toInt()); int32(Rf.USER_MAX_COUNT, FILL_HISTORY_LIMIT)
            }
            lock.withLock { rows.mapNotNull { parseFill(it, now()) }.forEach { fills[it.id] = it }; notifiedFills.addAll(fills.keys) }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Missing history leaves the execution list shorter, never wrong. */ }
    }

    /**
     * Explicit analytics action only. The history reader shares replay slots but never
     * calls connect/resynchronize, publishes account state or touches live fill tracking.
     */
    override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch {
        val end = now() / 1_000
        val startMs = maxOf(fromMs, (end - FILL_HISTORY_SECONDS) * 1_000L)
        val stopMs = minOf(untilMs, end * 1_000L)
        if (startMs >= stopMs || end !in FILL_HISTORY_SECONDS..Int.MAX_VALUE.toLong())
            return HistoryBatch(fromMs, untilMs, gap = HistoryGap.WINDOW)
        val start = (startMs / 1_000L).toInt()
        fun net() = positions.values.filter { it.accountId == accountId && (symbol == null || it.symbol == symbol) }
            .associate { it.symbol to it.net }
        fun online() = connected && !stopped && !connecting && !synchronizing && orderPlant?.connected == true && pnlPlant?.connected == true
        val target = lock.withLock {
            if (!online()) return HistoryBatch(startMs, stopMs, gap = HistoryGap.UNAVAILABLE)
            if (accountInfos.none { it.id == accountId }) return HistoryBatch(startMs, stopMs, gap = HistoryGap.NO_PERMISSION)
            ReplayTarget(marketGeneration, checkNotNull(orderPlant), ticker, fcmId, ibId, net())
        }
        fun current() = online() && marketGeneration == target.generation && orderPlant === target.order &&
            accountInfos.any { it.id == accountId }
        val beforeSend: suspend () -> Boolean = { lock.withLock { current() } }
        // To verify an earlier gap, we need its complete suffix through the current net
        // position. Never report the verification suffix as part of the requested interval.
        var first = true
        val replay = readFillReplay(accountId, symbol, start, end.toInt()) { left, right ->
            if (!first) delay(250)
            first = false
            val lease = historyScheduler.acquire { 1 }
            try {
                target.order.checkedRequest(Rt.REQUEST_SHOW_FILL_HISTORY, 30_000, beforeSend) {
                    string(Rf.FCM_ID, target.fcm); string(Rf.IB_ID, target.ib); string(Rf.ACCOUNT_ID, accountId)
                    string(Rf.INDEX_FORMAT, "ssboe"); int32(Rf.START_INDEX, left); int32(Rf.FINISH_INDEX, right)
                    int32(Rf.USER_MAX_COUNT, FILL_HISTORY_LIMIT)
                }
            } finally { lease.release() }
        }
        // Old contracts can be absent from today's catalogue. Keep these reference
        // reads private to the query so the trading catalogue and subscriptions stay put.
        val localSpecs = lock.withLock { specs.toMutableMap() }
        val reference = target.ticker
        if (reference != null && replay.gap == null) {
            for ((contract, exchange) in replay.exchanges.filterKeys { it !in localSpecs }.entries.take(4)) {
                val info = try {
                    specSlots.withPermit {
                        reference.checkedRequest(Rt.REQUEST_REFERENCE_DATA, 10_000, beforeSend) {
                            string(Rf.SYMBOL, contract); string(Rf.EXCHANGE, exchange)
                        }.lastOrNull { it.str(Rf.SYMBOL) == contract && it.str(Rf.EXCHANGE) == exchange && it.has(Rf.MIN_FPRICE_CHANGE) }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { break }
                info?.let(::mapInstrument)?.let { localSpecs[contract] = it }
            }
        }
        val state = lock.withLock {
            if (!current()) return HistoryBatch(startMs, stopMs, gap = HistoryGap.FAILED, pages = replay.pages)
            val recent = fills.values.filter { it.accountId == accountId && (symbol == null || it.symbol == symbol) &&
                it.timeMs >= start * 1_000L }
            val stable = accountId in financials && net() == target.net && recent.none { it.timeMs >= end * 1_000L }
            ReplayState(orders.filterValues { it.accountId == accountId }, rmsBooks.value[accountId]?.products.orEmpty(), recent, stable)
        }
        return replay.reconcileHistory(accountId, startMs, stopMs, localSpecs, state.orders, state.fees, target.net, state.known, state.stable)
    }

    private suspend fun refreshBrackets(order: RithmicPlant, accountId: String) {
        fun ProtoWriter.account() { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId) }
        try {
            val targets = order.request(Rt.REQUEST_SHOW_BRACKETS) { account() }
            val stops = order.request(Rt.REQUEST_SHOW_BRACKET_STOPS) { account() }
            lock.withLock {
                for (row in targets) {
                    val id = row.str(Rf.BASKET_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val previous = brackets[id] ?: BracketLevels()
                    brackets[id] = previous.copy(targetTicks = parseTicks(row, Rf.TARGET_TICKS), targetQuantity = parseTicks(row, Rf.TARGET_QUANTITY))
                }
                for (row in stops) {
                    val id = row.str(Rf.BASKET_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val previous = brackets[id] ?: BracketLevels()
                    brackets[id] = previous.copy(stopTicks = parseTicks(row, Rf.STOP_TICKS), stopQuantity = parseTicks(row, Rf.STOP_QUANTITY))
                }
                rebuild()
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Bracket levels stay unknown; pending protection edits are then refused. */ }
    }

    private suspend fun subscribePnl(pnl: RithmicPlant, accountId: String) {
        fun ProtoWriter.account() { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId) }
        pnl.request(Rt.REQUEST_PNL_SNAPSHOT, 30_000) { account() }
        pnl.request(Rt.REQUEST_PNL_UPDATES) { account(); int32(Rf.REQUEST, RithmicEnums.REQUEST_SUBSCRIBE) }
    }

    private suspend fun closePlants(logout: Boolean) {
        val plants = listOfNotNull(ticker, orderPlant, pnlPlant, historyPlant)
        ticker = null; orderPlant = null; pnlPlant = null; historyPlant = null
        plants.forEach { runCatching { it.close(logout) } }
    }

    private fun scheduleReconnect() {
        if (stopped || reconnectJob?.isActive == true || connectLock.isLocked) return
        reconnectJob = scope.launch {
            for (attempt in 1..3) {
                delay(attempt * 3_000L)
                if (stopped) return@launch
                try { connect(); return@launch }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { lock.withLock { problem = "连接恢复失败（第 $attempt 次）；未重放任何交易指令"; publish() } }
            }
            lock.withLock { problem = "连接恢复失败，请重新登录；未重放任何交易指令"; publish() }
        }
    }

    private fun startMaintenance() {
        maintenance?.cancel()
        maintenance = scope.launch {
            while (isActive && !stopped) {
                delay(1_000)
                api.tick()
                val recover = lock.withLock {
                    pf?.checkSession(now())
                    // A calendar can arrive during a holiday. Rebuild from received bars even
                    // when there are no new ticks to wake the chart. Never resubscribe here.
                    val snapshot = CmeTradingCalendars.snapshots.value
                    val stale = electronicSources.filter { (display, source) ->
                        source in history && calendarRevisions[display] != snapshot.revision
                    }.values.distinct()
                    for (source in stale) updateTimeHistory(source, history.getValue(source), snapshot = snapshot)
                    val expired = awaiting.filter { (key, wait) -> now() - wait.started >= 30_000 && key !in attemptedRecovery }.keys
                    attemptedRecovery.addAll(expired)
                    unknownCommands.addAll(expired)
                    if (expired.isNotEmpty() || stale.isNotEmpty()) publish()
                    expired.isNotEmpty()
                }
                if (recover && recoveryJob?.isActive != true) recoveryJob = scope.launch {
                    try { resynchronize() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { lock.withLock { problem = "重新同步失败，未重发交易指令；请重试同步或在 R | Trader 核对"; publish() } }
                }
                val selected = watching?.first
                if (selected != null && lock.withLock { continuousRoutes[selected]?.let { route -> route.checkedAt == null || now() - route.checkedAt >= if (route.tradeSymbol == null) 60_000L else 6 * 3_600_000L } == true } && continuousJobs[selected]?.isActive != true) {
                    continuousJobs[selected] = scope.launch { refreshContinuous(selected) }
                }
            }
        }
    }

    override suspend fun resynchronize() = commandLock.withLock {
        val order = orderPlant; val pnl = pnlPlant
        check(!stopped && connected && order != null && pnl != null) { "账户连接已断开，请先恢复连接" }
        lock.withLock { protectionResizer.reset(); marketAdds.reset(); copiedBaskets.clear(); problem = "正在重新读取账户状态；不会重发交易指令"; publish() }
        val stamps = lock.withLock { accountInfos.associate { it.id to pfStamp(it.id) } }
        for (account in accountInfos) {
            order.request(Rt.REQUEST_SHOW_ORDERS, 30_000) { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, account.id) }
            refreshBrackets(order, account.id)
            reloadRms(order, account.id)
            pnl.request(Rt.REQUEST_PNL_SNAPSHOT, 30_000) { string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, account.id) }
        }
        val wanted = lock.withLock { (orders.values.filter { it.active }.map { it.symbol to it.exchange } + positions.values.filter { it.net != 0L }.map { it.symbol to it.exchange }).distinct() }
        hydrateSpecs(wanted)
        watching?.first?.takeIf { it in continuousRoutes }?.let { refreshContinuous(it) }
        lock.withLock {
            reconcile(fullSnapshot = true)
            problem = "账户状态已重新同步"
            rebuild()
            for ((id, before) in stamps) {
                pf?.get(id)?.let { slot ->
                    slot.unmatched.clear()
                    slot.uncertain = false
                }
                acceptPf(id, before)
            }
        }
    }

    override fun disconnect() {
        stopped = true
        scope.launch {
            lock.withLock {
                marketGeneration++
                connected = false; marketReady = false; problem = "已断开"
                pf?.close()
                resetChartStreams()
                resetRangeCharts(); resetOrderFlow("已断开，逐笔窗口已清空"); publish()
            }
            regular.connectionLost()
            maintenance?.cancel(); reconnectJob?.cancel(); watchJobs.values.toList().forEach { it.cancel() }; quoteWatchJob?.cancel(); recoveryJob?.cancel(); continuousJobs.values.toList().forEach { it.cancel() }; productListJob?.cancel()
            lock.withLock { preloadJob }?.cancel()
            closePlants(logout = true)
            saveCandleCache()
            wire.close()
            pf?.drain()
            scope.cancel()
        }
    }

    // ───────────────────────────── plant events ─────────────────────────────

    private suspend fun orderEvent(message: ProtoMessage) {
        when (message.templateId) {
            Rt.RITHMIC_ORDER_NOTIFICATION, Rt.EXCHANGE_ORDER_NOTIFICATION -> lock.withLock {
                val basket = message.str(Rf.BASKET_ID)?.trim() ?: return@withLock
                val previous = orders[basket]
                val next = parseOrderNotification(message, previous, now()) ?: return@withLock
                if (previous != null && previous.sequence != null && next.sequence != null && next.sequence < previous.sequence && next.timeMs < previous.timeMs) return@withLock
                orders[basket] = next
                if (previous != next) pf?.get(next.accountId)?.let { slot ->
                    val snapshot = message.bool(Rf.IS_SNAPSHOT) == true
                    if (!snapshot || next.active) pf.touch(next.accountId)
                    val delta = next.filled - (previous?.filled ?: 0L)
                    if (!snapshot && message.templateId == Rt.EXCHANGE_ORDER_NOTIFICATION &&
                        message.int(Rf.NOTIFY_TYPE) == RithmicEnums.NOTIFY_FILL &&
                        message.size(Rf.TOTAL_FILL_SIZE_64, Rf.TOTAL_FILL_SIZE) == null) slot.uncertain = true
                    if (!snapshot && connected && !connecting && !synchronizing && delta != 0L) {
                        when (next.side) {
                            Side.BUY -> slot.match(next.symbol, delta)
                            Side.SELL -> slot.match(next.symbol, -delta)
                            null -> slot.uncertain = true
                        }
                    }
                }
                if (!next.active && !message.str(Rf.STATUS).isNullOrBlank() &&
                    message.size(Rf.TOTAL_FILL_SIZE_64, Rf.TOTAL_FILL_SIZE) == next.filled)
                    confirmedCopyTotals.add(basket)
                else confirmedCopyTotals.remove(basket)
                val rejected = message.int(Rf.NOTIFY_TYPE) == RithmicEnums.NOTIFY_REJECT && message.templateId == Rt.EXCHANGE_ORDER_NOTIFICATION ||
                    next.status.trim().equals("rejected", ignoreCase = true) && !previous?.status.equals("rejected", ignoreCase = true)
                if (rejected && !synchronizing && message.bool(Rf.IS_SNAPSHOT) != true) {
                    pf?.invalidate(next.accountId)
                    val reason = listOfNotNull(message.str(Rf.REPORT_TEXT), message.str(Rf.TEXT)).firstOrNull { it.isNotBlank() } ?: "服务器拒绝"
                    localEvents[next.accountId] = ((localEvents[next.accountId] ?: emptyList()) +
                        ActivityEvent(now(), "订单 ${next.basketId}（${next.symbol}）被拒绝：${safeRithmicMessage(reason)}")).takeLast(200)
                }
                if (message.templateId == Rt.EXCHANGE_ORDER_NOTIFICATION && message.int(Rf.NOTIFY_TYPE) == RithmicEnums.NOTIFY_FILL) {
                    parseFill(message, now())?.let { fill ->
                        if (fill.id !in fills) {
                            fills[fill.id] = fill
                            if (connected && !connecting && !stopped && !synchronizing && message.bool(Rf.IS_SNAPSHOT) != true)
                                marketAdds.fill(fill)
                            else marketAdds.forget(fill.accountId, fill.symbol)
                            if (!synchronizing && message.bool(Rf.IS_SNAPSHOT) != true && now() >= liveSince && fill.id !in notifiedFills) {
                                notifiedFills.add(fill.id)
                                val role = when {
                                    next.isProtectionLeg && next.isStop -> OrderRole.STOP_LOSS
                                    next.isProtectionLeg && RithmicEnums.PRICE_LIMIT in setOf(next.priceType, next.origPriceType) -> OrderRole.TAKE_PROFIT
                                    else -> OrderRole.ENTRY
                                }
                                val intent = next.userTag?.let(soundIntents::get)?.takeIf {
                                    it.account == fill.accountId && it.symbol == fill.symbol && it.side == fill.side
                                }
                                val filled = maxOf(next.filled, fill.quantity)
                                val opening = role == OrderRole.ENTRY && intent != null && filled > intent.closing
                                val kind = when {
                                    next.isStop -> OrderKind.STOP
                                    next.priceType == RithmicEnums.PRICE_LIMIT -> OrderKind.LIMIT
                                    next.priceType == RithmicEnums.PRICE_MARKET -> OrderKind.MARKET
                                    else -> null
                                }
                                val partial = next.unfilled?.let { it > 0 } ?: next.quantity.takeIf { it > 0 }?.let { filled < it }
                                if (role != OrderRole.ENTRY || intent == null || opening) {
                                    tradeEvents.tryEmit(TradeFill(fill.accountId, fill.basketId, fill.id, role, fill.symbol,
                                        fill.side, kind, opensPosition = opening, partial = partial))
                                }
                            }
                        }
                    }
                }
                reconcile()
                rebuild()
                accountFlows[next.accountId]?.value?.let { marketAdds.check(it, next.symbol, protectionResizer) }
            }
            Rt.BRACKET_UPDATES -> lock.withLock {
                val id = message.str(Rf.BASKET_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: return@withLock
                val previous = brackets[id] ?: BracketLevels()
                brackets[id] = BracketLevels(
                    message.long(Rf.STOP_TICKS) ?: previous.stopTicks, message.long(Rf.STOP_QUANTITY) ?: previous.stopQuantity,
                    message.long(Rf.TARGET_TICKS) ?: previous.targetTicks, message.long(Rf.TARGET_QUANTITY) ?: previous.targetQuantity)
                reconcile()
                rebuild()
            }
            Rt.TRADE_ROUTE -> lock.withLock { tradeRoutes = routesFrom(listOf(message), tradeRoutes) }
            Rt.ACCOUNT_RMS_UPDATES -> lock.withLock {
                val account = message.str(Rf.ACCOUNT_ID)?.trim() ?: return@withLock
                if (account !in risks) return@withLock
                risks = risks + (account to parseRiskUpdate(message, risks[account]))
                if (message.has(Rf.BUY_LIMIT) || message.has(Rf.SELL_LIMIT) || message.has(Rf.MAX_ORDER_QUANTITY))
                    pf?.invalidate(account)
                rebuild()
            }
            Rt.FORCED_LOGOUT -> lock.withLock { problem = "Rithmic 服务器强制登出了订单连接"; publish() }
            Rt.REJECT -> lock.withLock { problem = "Rithmic 拒绝了一个请求：${message.failureMessage()}"; publish() }
        }
        val unknown = lock.withLock { orders.values.filter { it.active && it.symbol !in specs }.map { it.symbol to it.exchange }.distinct() }
        if (unknown.isNotEmpty()) scope.launch { hydrateSpecs(unknown) }
    }

    private suspend fun pnlEvent(message: ProtoMessage) {
        when (message.templateId) {
            Rt.INSTRUMENT_PNL_UPDATE -> {
                val account = message.str(Rf.ACCOUNT_ID)?.trim() ?: return
                val symbol = message.str(Rf.SYMBOL)?.trim() ?: return
                val position = lock.withLock {
                    val previous = positions[account to symbol]
                    val next = parsePosition(message, previous, now()) ?: return
                    val old = accountFlows[account]?.value
                    positions[account to symbol] = next
                    if ((previous?.net ?: 0L) != next.net) {
                        pf?.touch(account)
                        if (message.bool(Rf.IS_SNAPSHOT) != true && connected && !connecting && !synchronizing)
                            pf?.get(account)?.match(symbol, (previous?.net ?: 0L) - next.net)
                    }
                    reconcile()
                    rebuild()
                    val current = accountFlows[account]?.value
                    if (!connected || connecting || stopped || synchronizing || message.bool(Rf.IS_SNAPSHOT) == true) {
                        marketAdds.forget(account, symbol)
                    } else if (previous?.net != next.net && old != null && current != null) {
                        marketAdds.netChanged(old, current, symbol, protectionResizer)
                    }
                    next
                }
                if (lock.withLock { position.net != 0L && position.symbol !in specs }) scope.launch { hydrateSpecs(listOf(position.symbol to position.exchange)) }
            }
            Rt.ACCOUNT_PNL_UPDATE -> lock.withLock {
                val account = message.str(Rf.ACCOUNT_ID)?.trim() ?: return@withLock
                financials[account] = parseFinancials(message, financials[account], now()) ?: return@withLock
                noteExchangeTime(message.timeMs())
                rebuild()
            }
            Rt.FORCED_LOGOUT -> lock.withLock { problem = "Rithmic 服务器强制登出了盈亏连接"; publish() }
        }
    }

    private suspend fun tickerEvent(message: ProtoMessage, source: MarketSession) = lock.withLock {
        when (message.templateId) {
            Rt.BEST_BID_OFFER -> {
                val symbol = message.str(Rf.SYMBOL)?.trim() ?: return@withLock
                val spec = specs[symbol] ?: return@withLock
                val presence = message.long(Rf.PRESENCE_BITS) ?: 0
                val cleared = message.long(Rf.CLEAR_BITS) ?: 0
                val time = message.timeMs()?.also { noteExchangeTime(it) } ?: now()
                val previous = quoteSides[symbol]
                if (previous != null && previous.time > time + 60_000) return@withLock
                val bidCleared = cleared and RithmicEnums.PRESENCE_BID.toLong() != 0L
                val askCleared = cleared and RithmicEnums.PRESENCE_ASK.toLong() != 0L
                val bid = if (bidCleared) null else if (presence and RithmicEnums.PRESENCE_BID.toLong() != 0L || message.has(Rf.BID_PRICE)) message.double(Rf.BID_PRICE)?.let(spec.scale::units) ?: previous?.bid else previous?.bid
                val ask = if (askCleared) null else if (presence and RithmicEnums.PRESENCE_ASK.toLong() != 0L || message.has(Rf.ASK_PRICE)) message.double(Rf.ASK_PRICE)?.let(spec.scale::units) ?: previous?.ask else previous?.ask
                if (listOfNotNull(bid, ask).any { it <= 0 || it % spec.instrument.tickSize != 0L }) return@withLock
                val bidSize = if (bidCleared || bid == null) null else message.size(Rf.BID_SIZE_64, Rf.BID_SIZE)?.takeIf { it >= 0 }
                    ?: previous?.bidSize?.takeIf { bid == previous?.bid }
                val askSize = if (askCleared || ask == null) null else message.size(Rf.ASK_SIZE_64, Rf.ASK_SIZE)?.takeIf { it >= 0 }
                    ?: previous?.askSize?.takeIf { ask == previous?.ask }
                val next = QuoteSides(bid, ask, time, bidSize, askSize)
                quoteSides[symbol] = next
                if (collectingOrderFlow(symbol)) {
                    if (bid != null && ask != null && ask < bid) flowWindow.bbo(null, null, null, null)
                    else flowWindow.bbo(bid, bidSize, ask, askSize)
                    publishOrderFlow()
                }
                val b = next.bid
                val a = next.ask
                // One side gone (cleared or never seen) means no tradable quote; stale prices never linger.
                if (b == null || a == null || a < b) {
                    if (symbol in quotes) {
                        quotes = quotes - symbol
                        alertQuotes.publish(symbol, null, time, trade = false, book = true)
                        publish()
                    }
                    return@withLock
                }
                val trade = quoteTrades[symbol]
                val nextQuote = Quote(b, a, time, trade?.price, trade?.reference)
                quotes = quotes + (symbol to nextQuote)
                alertQuotes.publish(symbol, nextQuote, time, trade = false, book = true,
                    snapshot = message.bool(Rf.IS_SNAPSHOT) == true)
                publish()
            }
            Rt.LAST_TRADE -> {
                val symbol = message.str(Rf.SYMBOL)?.trim() ?: return@withLock
                val spec = specs[symbol] ?: return@withLock
                // The quote path rejects older prices. The independent tape can merge late prints by event time.
                tape.current(symbol)?.takeIf { it.contract.session === source }?.let { stream ->
                    val join = tapeJoins.getOrPut(stream) { TapeJoin(stream.contract.tradingDay) }
                    stream.offer { join.live(rithmicTradePacket(message, spec)) }
                }
                if (!marketReady || message.str(Rf.EXCHANGE)?.trim()?.let { it != spec.exchange } == true) return@withLock
                val time = message.timeMs()?.also { noteExchangeTime(it) } ?: now()
                val previous = quoteTrades[symbol]
                if (previous != null && time < previous.time) return@withLock
                val cleared = message.long(Rf.CLEAR_BITS) ?: 0L
                val tradeCleared = cleared and RithmicEnums.PRESENCE_LAST_TRADE.toLong() != 0L
                val changeCleared = cleared and RithmicEnums.PRESENCE_NET_CHANGE.toLong() != 0L
                val price = if (tradeCleared) null else message.double(Rf.TRADE_PRICE)?.let(spec.scale::units)
                    ?.takeIf { it > 0 && it % spec.instrument.tickSize == 0L }
                val current = if (tradeCleared) null else price ?: previous?.price
                val netChange = if (changeCleared) null else message.double(Rf.NET_CHANGE)?.let(spec.scale::units)
                // Rithmic's net change is measured from the exchange reference used for the session.
                val reference = if (changeCleared || tradeCleared) null else if (netChange != null && current != null)
                    (current - netChange).takeIf { it > 0 }
                else previous?.reference
                quoteTrades[symbol] = QuoteTrade(current, reference, time)
                quotes[symbol]?.let { quote ->
                    val nextQuote = quote.copy(lastTrade = current, settlement = reference)
                    quotes = quotes + (symbol to nextQuote)
                    if (price != null || tradeCleared) alertQuotes.publish(symbol, nextQuote, time, trade = true,
                        book = false, snapshot = message.bool(Rf.IS_SNAPSHOT) == true)
                    publish()
                }
                // A subscription snapshot seeds the quote but must not be counted as a new trade.
                if (message.bool(Rf.IS_SNAPSHOT) == true || price == null) return@withLock
                val size = message.size(Rf.TRADE_SIZE_64, Rf.TRADE_SIZE)?.takeIf { it >= 0 } ?: 0
                if (collectingOrderFlow(symbol) && size > 0) {
                    flowWindow.trade(price, size, time, message.int(Rf.TRANSACTION_TYPE))
                    publishOrderFlow()
                }
                // Quote snapshots and undated prints never establish chart coverage.
                if (message.timeMs() == null || (message.long(Rf.USECS) ?: 0L) !in 0..999_999L) return@withLock
                val print = rithmicTrade(price, size, time, message.int(Rf.TRANSACTION_TYPE))
                intraday[symbol]?.trade(print)
                // Daily bars follow the exchange trading date, not the UTC calendar day; only the server closes them.
                // The ticker can already cover the candle while the history plant changes its subscriptions.
                var changed = false
                for (series in watched) {
                    if (series.second.isDaily || executionSymbol(series.first) != symbol ||
                        series !in joiningBars && series !in verifiedStreams) continue
                    if (applyTrade(series, print, intraday[symbol])) changed = true
                }
                if (changed) publish()
            }
            Rt.ORDER_BOOK -> {
                val symbol = message.str(Rf.SYMBOL)?.trim() ?: return@withLock
                if (!collectingOrderFlow(symbol) || subscribedDepth != symbol) return@withLock
                val spec = specs[symbol] ?: return@withLock
                if (flowWindow.book(message, spec)) publishOrderFlow(immediate = message.int(Rf.BOOK_UPDATE_TYPE) in listOf(RithmicEnums.BOOK_CLEAR, RithmicEnums.BOOK_NONE))
            }
            Rt.FORCED_LOGOUT -> { marketReady = false; resetOrderFlow("行情连接已断开，逐笔窗口已清空"); problem = "Rithmic 服务器强制登出了行情连接"; publish() }
        }
    }

    private suspend fun historyEvent(message: ProtoMessage) = lock.withLock {
        when (message.templateId) {
            Rt.TICK_BAR -> {
                if (!marketReady || message.int(Rf.BAR_TYPE) != RangeBarFields.RANGE) return@withLock
                val symbol = message.str(Rf.SYMBOL)?.trim()
                val exchange = message.str(Rf.EXCHANGE)?.trim()
                val candidates = rangeSubscriptions.values.filter {
                    it.request.series in rangeTargets.value && it.request.series.symbol == symbol && it.request.spec.exchange == exchange
                }
                val stream = candidates.singleOrNull { it.request.matches(message, historical = false) }
                if (stream != null) {
                    stream.live(message, now())
                    publishRange(stream)
                } else if (message.str(RangeBarFields.SPECIFIER).isNullOrBlank()) {
                    // Without the size an update cannot be routed safely to either size of the same contract.
                    for (candidate in candidates) {
                        candidate.reject(RangeChartIssue.FORMAT_UNSUPPORTED)
                        publishRange(candidate)
                    }
                }
            }
            Rt.TIME_BAR -> {
                if (!marketReady || cacheResetting) return@withLock
                val symbol = message.str(Rf.SYMBOL)?.trim() ?: return@withLock
                val spec = specs[symbol] ?: return@withLock
                if (message.str(Rf.EXCHANGE)?.trim()?.let { it != spec.exchange } == true) return@withLock
                val type = message.int(Rf.BAR_TYPE)
                val period = parseTicks(message, Rf.BAR_PERIOD)
                if (type == RithmicEnums.BAR_MINUTE && period == 60L && (symbol to Timeframe.M1) in nativeFeeds) {
                    if (message.bool(Rf.IS_SNAPSHOT) == true) return@withLock
                    val minute = candleFrom(message, spec, Timeframe.M1) ?: return@withLock
                    if (minute.timeMs % 60_000L != 0L || minute.timeMs + 60_000L > now() + LIVE_CLOSE_CLOCK_SKEW_MS) return@withLock
                    checks.pages.bind(symbol, spec.exchange)
                    acceptMinute(symbol, minute)
                    return@withLock
                }
                // Template 200 requests minutes, but template 250 identifies minute bars in seconds.
                val candidates = barSubscriptions.filter { executionSymbol(it.first) == symbol &&
                    (type == null || period == null || barType(it.second) == type &&
                        (if (type == RithmicEnums.BAR_MINUTE) it.second.seconds else barPeriod(it.second)).toLong() == period) }
                // An unlabelled update must not be attributed to several different periods.
                if (candidates.map { it.second }.distinct().size != 1) return@withLock
                for (series in candidates) {
                    val frame = series.second
                    if (!frame.isDaily && (type != RithmicEnums.BAR_MINUTE || period == null || series !in watched ||
                            barSubscriptionContracts[series] != symbol || message.bool(Rf.IS_SNAPSHOT) == true)) continue
                    val bar = candleFrom(message, spec, frame) ?: continue
                    if (!frame.isDaily && bar.timeMs + frame.millis > now() + LIVE_CLOSE_CLOCK_SKEW_MS) continue
                    val merged = mergeBars(history[series].orEmpty(), listOf(bar))
                    if (!frame.isDaily) {
                        val closed = nativeClosedStarts.getOrPut(series) { mutableSetOf() }
                        closed.add(bar.timeMs)
                        closed.removeAll { it < (merged.firstOrNull()?.timeMs ?: bar.timeMs) }
                        // A native push can replace the preview, never certify its own history.
                        if (audited(series)) {
                            checks.enqueue(series, listOf(bar.timeMs))
                            runReviews(series)
                        } else confirmHistory(series, listOf(bar))
                    }
                    updateTimeHistory(series, merged, bar.timeMs)
                    regular.sourceChanged(series, merged, allowForming = frame.isDaily || series in verifiedStreams)
                    publish()
                    scheduleCandleCacheSave(series)
                }
            }
            Rt.FORCED_LOGOUT -> { problem = "Rithmic 服务器强制登出了历史数据连接"; publish() }
        }
    }

    // ───────────────────────────── instruments ─────────────────────────────

    override suspend fun searchInstruments(query: String) = searchInstruments(query, backgroundSpecs = false)

    private suspend fun searchInstruments(query: String, backgroundSpecs: Boolean) {
        val plant = ticker ?: return
        if (!connected || query.trim().length !in 1..32) return
        val text = query.trim().uppercase().removePrefix("@").removeSuffix("1!")
        if (text.isBlank()) return
        // A CONTAINS search for "ES" also returns every contract whose name says FUTURES, so a product-code query goes first.
        val byProduct = if (Regex("^[A-Z0-9]{1,6}$").matches(text)) plant.request(Rt.REQUEST_SEARCH_SYMBOLS, 30_000) { productSearch(text, null) }.filter { it.str(Rf.PRODUCT_CODE)?.trim() == text } else emptyList()
        val rows = byProduct.ifEmpty { plant.request(Rt.REQUEST_SEARCH_SYMBOLS, 30_000) {
            string(Rf.SEARCH_TEXT, text); int32(Rf.INSTRUMENT_TYPE, RithmicEnums.SEARCH_FUTURE); int32(Rf.SEARCH_PATTERN, RithmicEnums.PATTERN_CONTAINS)
        } }
        // A product query spans every exchange, including ones this login is not entitled to, so listings it can route go first.
        val routable = lock.withLock { tradeRoutes.keys.toSet() }
        val matches = rows.mapNotNull { row ->
            val symbol = row.str(Rf.SYMBOL)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 32 } ?: return@mapNotNull null
            val exchange = row.str(Rf.EXCHANGE)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val product = row.str(Rf.PRODUCT_CODE)?.trim()?.takeIf { it.isNotEmpty() }
            Triple(symbol, exchange, product)
        }.filter { (symbol, _, product) -> symbol != product && (symbol.startsWith(text) || product == text) } // A bare product row is the server's front-month alias.
            .sortedByDescending { it.second in routable }.distinctBy { it.first }
        val products = matches.mapNotNull { (_, exchange, product) -> product?.let { it to exchange } }.distinct()
            .filter { it.first == text || matches.size <= 3 }.groupBy({ it.first }, { it.second })
        lock.withLock {
            for ((product, exchanges) in products) {
                val key = "@$product"
                val current = continuousRoutes[key]
                if (current == null) continuousRoutes[key] = ContinuousRoute(product, exchanges.first(), null, null, "正在核实主力", exchanges)
                else if (current.tradeSymbol == null) continuousRoutes[key] = current.copy(candidates = exchanges)
            }
        }
        // The active front month has everything needed to start a chart. Do not make it wait
        // for reference data for every other month returned by a product search.
        for (product in products.keys) refreshContinuous("@$product")
        val otherSpecs = matches.filter { it.second in routable }.ifEmpty { matches }.take(60).map { it.first to it.second }
        if (backgroundSpecs) scope.launch { hydrateSpecs(otherSpecs) } else hydrateSpecs(otherSpecs)
    }

    /**
     * Fills the instrument list after login. The account's product RMS rows name what it may trade, micros included;
     * the time-of-interest list is older and lacks them, so it only serves a login without such rows.
     */
    private suspend fun syncProductList() {
        val plant = ticker ?: return
        val accountProducts = rmsBooks.value.values.flatMap { it.products.keys }.distinct()
        val products = accountProducts.map { it to null }.ifEmpty { timeOfInterestProducts(plant) }
        coroutineScope {
            products.take(PRODUCT_LIST_LIMIT).map { (product, exchange) ->
                launch { productListSlots.withPermit { loadProduct(plant, product, exchange) } }
            }.joinAll()
        }
        refreshQuoteWatch()
    }

    private suspend fun timeOfInterestProducts(plant: RithmicPlant): List<Pair<String, String?>> {
        val products = mutableListOf<Pair<String, String?>>()
        for (exchange in lock.withLock { tradeRoutes.keys.sorted() }) {
            try {
                plant.request(Rt.REQUEST_PRODUCT_CODES, 30_000) { string(Rf.EXCHANGE, exchange); bool(Rf.GIVE_TOI_PRODUCTS_ONLY, true) }
                    .mapNotNullTo(products) { row -> row.str(Rf.PRODUCT_CODE)?.trim()?.takeIf { it.isNotEmpty() }?.let { it to exchange } }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* The other exchanges still load, and search reaches this one. */ }
        }
        return products.distinctBy { it.first }
    }

    /** Product RMS rows carry no exchange, so ask where a product is listed among the exchanges this login can route. */
    private suspend fun listingExchange(plant: RithmicPlant, product: String): String? {
        val routable = lock.withLock { tradeRoutes.keys.toSet() }
        return plant.request(Rt.REQUEST_SEARCH_SYMBOLS, 30_000) { productSearch(product, null) }
            .filter { it.str(Rf.PRODUCT_CODE)?.trim() == product }
            .mapNotNull { it.str(Rf.EXCHANGE)?.trim() }.firstOrNull { it in routable }
    }

    /** Adds one product of the login list; a product the server refuses is left out, without an error for the user. */
    private suspend fun loadProduct(plant: RithmicPlant, product: String, exchange: String?) {
        val key = "@$product"
        if (lock.withLock { continuousRoutes[key]?.tradeSymbol != null }) return
        val (contract, listing) = try {
            val listing = exchange ?: listingExchange(plant, product) ?: return
            frontMonthContract(plant, product, listing, quiet = true) to listing
        } catch (_: TimeoutCancellationException) { return }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return }
        lock.withLock {
            val route = continuousRoutes[key] ?: ContinuousRoute(product, listing, null, null, null)
            continuousRoutes[key] = route.copy(exchange = listing, tradeSymbol = contract, checkedAt = now(), status = null)
            rebuild()
        }
    }

    /** Loads reference data once per symbol; concurrent callers for the same symbol share the request. */
    private suspend fun hydrateSpecs(symbols: List<Pair<String, String>>, quiet: Boolean = false) {
        val plant = ticker ?: return
        coroutineScope {
            symbols.distinctBy { it.first }.map { (symbol, exchange) -> launch {
                val specLock = lock.withLock { specLocks.getOrPut(symbol) { Mutex() } }
                specLock.withLock {
                    if (lock.withLock { symbol in specs }) return@withLock
                    specSlots.withPermit {
                        try {
                            val candidates = if (exchange.isNotBlank()) listOf(exchange) else lock.withLock { tradeRoutes.keys.toList() }.ifEmpty { listOf("CME") }
                            for (candidate in candidates) {
                                val data = plant.request(Rt.REQUEST_REFERENCE_DATA) { string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, candidate) }
                                    .lastOrNull { it.has(Rf.SYMBOL) && it.has(Rf.MIN_FPRICE_CHANGE) } ?: continue
                                val spec = mapInstrument(data) ?: continue
                                lock.withLock { if (symbol !in specs) { specs[symbol] = spec; rebuild() } }
                                break
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { if (!quiet) lock.withLock {
                            if (!problem.contains("主力无法确认")) problem = "部分合约规格无法加载，缺失规格的品种不可交易"
                        } }
                    }
                }
            } }.joinAll()
        }
        lock.withLock { rebuild() }
    }

    private fun ProtoWriter.productSearch(productCode: String, exchange: String?) {
        string(Rf.SEARCH_TEXT, productCode); string(Rf.PRODUCT_CODE, productCode)
        if (!exchange.isNullOrBlank()) string(Rf.EXCHANGE, exchange)
        int32(Rf.INSTRUMENT_TYPE, RithmicEnums.SEARCH_FUTURE); int32(Rf.SEARCH_PATTERN, RithmicEnums.PATTERN_CONTAINS)
    }

    /** Front-month resolution from the server; the continuous chart symbol trades the contract Rithmic names. */
    suspend fun refreshContinuous(symbol: String) {
        val plant = ticker ?: return
        val route = lock.withLock { continuousRoutes[symbol] } ?: return
        var found: Pair<String, String>? = null
        val failures = mutableListOf<String>()
        // The exchange that answered last goes first, so a refresh does not ask a refused one again.
        for (exchange in (listOf(route.exchange) + route.candidates).distinct()) {
            try { found = frontMonthContract(plant, route.productCode, exchange) to exchange; break }
            catch (_: TimeoutCancellationException) { failures += "$exchange：主力合约查询超时" }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { failures += "$exchange：${safeRithmicMessage(e.message ?: "主力合约不可用")}" }
        }
        val resolved = found
        val reason = failures.joinToString("；")
        val changed = lock.withLock {
            val current = continuousRoutes[symbol] ?: return@withLock false
            val changed = current.tradeSymbol != resolved?.first || resolved != null && current.exchange != resolved.second
            if (changed) barSubscriptions.filter { it.first == symbol }.forEach(::invalidateChartStream)
            continuousRoutes[symbol] = current.copy(exchange = resolved?.second ?: current.exchange, tradeSymbol = resolved?.first, checkedAt = now(), status = if (resolved == null) "主力无法确认：$reason" else null)
            if (resolved == null) problem = "$symbol 主力无法确认：$reason；连续合约下单已暂停"
            else if (problem.startsWith("$symbol 主力无法确认")) problem = "$symbol 主力已确认：${resolved.first}"
            rebuild()
            changed
        }
        if (requestedOrderFlow == symbol) syncOrderFlow()
        if (resolved != null) { refreshQuoteWatch(); watched.filter { it.first == symbol }.forEach { startWatch(it, restart = changed) } }
    }

    /** The dated contract the server names for a product on one exchange, with its specification loaded. */
    private suspend fun frontMonthContract(plant: RithmicPlant, productCode: String, exchange: String, quiet: Boolean = false): String {
        val reply = withTimeout(20_000) { plant.request(Rt.REQUEST_FRONT_MONTH) { string(Rf.SYMBOL, productCode); string(Rf.EXCHANGE, exchange); bool(Rf.NEED_UPDATES, false) } }
        val row = reply.lastOrNull { !it.str(Rf.TRADING_SYMBOL).isNullOrBlank() || !it.str(Rf.SYMBOL).isNullOrBlank() }
        var name = row?.str(Rf.TRADING_SYMBOL)?.trim()?.takeIf { it.isNotEmpty() } ?: row?.str(Rf.SYMBOL)?.trim()?.takeIf { it.isNotEmpty() && it != productCode }
        var contractExchange = row?.str(Rf.TRADING_EXCHANGE)?.trim()?.takeIf { it.isNotEmpty() } ?: exchange
        if (name == null) {
            // Rithmic Test answers the front-month request with "no data"; the nearest unexpired contract of the product stands in.
            val rows = plant.request(Rt.REQUEST_SEARCH_SYMBOLS, 30_000) { productSearch(productCode, exchange) }
            nearestContract(rows, productCode, exchange, yyyymmdd(now()))?.let { (contract, listed) -> name = contract; contractExchange = listed }
        }
        val contract = name ?: throw RithmicRemoteException("front-month", "服务器未返回主力合约")
        hydrateSpecs(listOf(contract to contractExchange), quiet)
        if (lock.withLock { contract !in specs }) throw RithmicRemoteException("front-month", "主力合约规格无法加载")
        return contract
    }

    private fun continuousInstrument(symbol: String, route: ContinuousRoute): Instrument? {
        val base = route.tradeSymbol?.let { specs[it] } ?: specs.values.firstOrNull { it.productCode == route.productCode } ?: return null
        return base.instrument.copy(symbol = symbol, name = "${base.instrument.name} 连续合约", category = "连续合约 · ${route.exchange}", isContinuous = true,
            tradeSymbol = route.tradeSymbol, tradeSymbolStatus = route.status, quoteSymbol = route.tradeSymbol)
    }

    /** Symbol a chart or order actually works with: the dated contract behind a continuous series. */
    private fun executionSymbol(symbol: String): String? = if (symbol.startsWith("@")) continuousRoutes[symbol]?.tradeSymbol else symbol

    // ───────────────────────────── quotes ─────────────────────────────

    override fun watchQuotes(symbols: Set<String>) {
        if (stopped || quoteWatchSymbols == symbols) return
        quoteWatchSymbols = symbols.toSet()
        refreshQuoteWatch()
    }

    private fun refreshQuoteWatch() {
        quoteWatchJob?.cancel()
        quoteWatchJob = scope.launch {
            if (!marketReady) return@launch
            for (symbol in quoteWatchSymbols) {
                if (lock.withLock { symbol !in specs && symbol !in continuousRoutes }) {
                    try { withTimeout(20_000) { searchInstruments(symbol) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Other rows still subscribe. */ }
                }
            }
            syncQuoteSubscriptions()
        }
    }

    private suspend fun syncQuoteSubscriptions() = quoteSyncLock.withLock {
        val plant = ticker ?: return@withLock
        val tapeRequests = tape.requested()
        val primary = lock.withLock {
            val fromAccounts = positions.values.filter { it.net != 0L }.map { it.symbol } + orders.values.filter { it.active }.map { it.symbol }
            val fromWatch = (quoteWatchSymbols + watched.map { it.first } + listOfNotNull(requestedOrderFlow)).mapNotNull { executionSymbol(it) }
            (fromAccounts + fromWatch).filter { it in specs }.toSet()
        }
        val wanted = primary + tapeRequests.keys
        val (remove, add) = lock.withLock { (subscribedQuotes - wanted).toList() to (wanted - subscribedQuotes).toList() }
        var failure: Exception? = null
        for (symbol in remove) {
            val spec = lock.withLock { specs[symbol] } ?: continue
            runCatching { plant.request(Rt.REQUEST_MARKET_DATA_UPDATE) { marketData(symbol, spec.exchange, RithmicEnums.REQUEST_UNSUBSCRIBE) } }
            lock.withLock {
                subscribedQuotes.remove(symbol); intraday.remove(symbol)
                quoteSides.remove(symbol); quoteTrades.remove(symbol); quotes = quotes - symbol
            }
        }
        for (symbol in add) {
            val spec = lock.withLock { specs[symbol] } ?: continue
            try {
                plant.request(Rt.REQUEST_MARKET_DATA_UPDATE) { marketData(symbol, spec.exchange, RithmicEnums.REQUEST_SUBSCRIBE) }
                lock.withLock {
                    if (marketReady && ticker === plant) {
                        subscribedQuotes.add(symbol)
                        intraday[symbol] = RithmicIntraday(now())
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { if (symbol in primary && failure == null) failure = error }
        }
        lock.withLock {
            if (ticker === plant) {
                tapeJoins.keys.removeAll { tape.current(it.contract.instrument.symbol) !== it }
                for ((symbol, stream) in tapeRequests) {
                    if (tape.current(symbol) !== stream) continue
                    val join = tapeJoins.getOrPut(stream) { TapeJoin(stream.contract.tradingDay) }
                    if (join.started) continue
                    if (symbol !in subscribedQuotes) {
                        stream.unavailable()
                        continue
                    }
                    val history = historyPlant
                    val spec = specs[symbol]
                    if (history == null || spec == null) {
                        stream.offer { TradePacket(incomplete = true) }
                        stream.finishHistory(TapeReplayStatus.FAILED)
                        continue
                    }
                    val cut = now()
                    join.started = true
                    stream.expectHistory()
                    stream.offer { TradePacket() }
                    scope.launch {
                        replayTapeDay(history, stream, join, spec, cut) {
                            !stopped && historyPlant === history && tape.current(symbol) === stream
                        }
                    }
                }
            }
        }
        failure?.let { lock.withLock { problem = "部分行情订阅失败：${safeRithmicMessage(it.message ?: "请检查行情权限")}"; publish() } }
        Unit
    }

    private fun ProtoWriter.marketData(symbol: String, exchange: String, request: Int) {
        string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange); int32(Rf.REQUEST, request)
        uint32(Rf.UPDATE_BITS, (RithmicEnums.UPDATE_LAST_TRADE or RithmicEnums.UPDATE_BBO).toLong())
    }

    // ───────────────────────────── live order flow ─────────────────────────────

    override fun watchOrderFlow(symbol: String?) {
        if (stopped || requestedOrderFlow == symbol) return
        requestedOrderFlow = symbol
        requestedFlowRevision++
        scope.launch { syncOrderFlow() }
    }

    /** All callers hold [lock]. Disconnects invalidate both the book and the contiguous tape window. */
    private fun resetOrderFlow(message: String) {
        tape.disconnected()
        tapeJoins.clear()
        subscribedDepth = null; orderFlowExecution = null; activeFlowRevision = -1L
        flowWindow.reset(null, message)
        publishOrderFlow(immediate = true)
    }

    private fun collectingOrderFlow(symbol: String): Boolean =
        marketReady && activeFlowRevision == requestedFlowRevision && symbol == orderFlowExecution && requestedOrderFlow?.let(::executionSymbol) == symbol

    private fun publishOrderFlow(immediate: Boolean = false) {
        if (immediate) {
            flowPublishJob?.cancel(); flowPublishJob = null
            mutableOrderFlow.value = flowWindow.snapshot(marketReady && orderFlowExecution != null)
        } else if (flowPublishJob?.isActive != true) {
            flowPublishJob = scope.launch {
                delay(100)
                lock.withLock {
                    mutableOrderFlow.value = flowWindow.snapshot(marketReady && orderFlowExecution != null)
                }
            }
        }
    }

    /** Depth is an independent bits=4 subscription: a permission error never disables BBO or trading. */
    private suspend fun syncOrderFlow() = orderFlowSyncLock.withLock syncFlow@ {
        val requested = requestedOrderFlow
        val revision = requestedFlowRevision
        val plant = ticker
        val target = lock.withLock {
            requested?.let(::executionSymbol)?.takeIf { marketReady && it in specs }
        }
        val oldDepth = lock.withLock {
            if (requested != requestedOrderFlow || revision != requestedFlowRevision) return@syncFlow
            if (plant !== ticker || target != null && !marketReady) return@syncFlow
            if (target != null && orderFlowExecution == target && flowWindow.symbol == target && activeFlowRevision == revision) return@syncFlow
            val previous = subscribedDepth
            subscribedDepth = null; orderFlowExecution = target; activeFlowRevision = revision
            flowWindow.reset(target, when {
                requested == null -> "未订阅订单流"
                target == null -> "等待连接或主力合约确认"
                else -> "正在订阅实时逐笔，等待 L2 深度"
            })
            if (target != null) quoteSides[target]?.takeIf { it.bid == null || it.ask == null || it.ask >= it.bid }
                ?.let { flowWindow.bbo(it.bid, it.bidSize, it.ask, it.askSize) }
            publishOrderFlow(immediate = true)
            previous
        }
        if (oldDepth != null && plant != null) {
            val spec = lock.withLock { specs[oldDepth] }
            if (spec != null) try {
                plant.request(Rt.REQUEST_MARKET_DATA_UPDATE, 5_000) {
                    string(Rf.SYMBOL, oldDepth); string(Rf.EXCHANGE, spec.exchange)
                    int32(Rf.REQUEST, RithmicEnums.REQUEST_UNSUBSCRIBE); uint32(Rf.UPDATE_BITS, RithmicEnums.UPDATE_ORDER_BOOK.toLong())
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* A stale depth subscription is ignored by collectingOrderFlow. */ }
        }
        if (plant == null || plant !== ticker || requested != requestedOrderFlow || revision != requestedFlowRevision || target == null) {
            if (marketReady && plant != null) syncQuoteSubscriptions()
            return@syncFlow
        }
        try { syncQuoteSubscriptions() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Existing quote errors already appear on the main connection. */ }
        if (plant !== ticker || requested != requestedOrderFlow || revision != requestedFlowRevision) return@syncFlow
        val spec = lock.withLock { specs[target] } ?: return@syncFlow
        lock.withLock {
            if (plant !== ticker || !marketReady || revision != requestedFlowRevision) return@syncFlow
            subscribedDepth = target
        }
        try {
            val reply = plant.request(Rt.REQUEST_MARKET_DATA_UPDATE, 10_000) {
                string(Rf.SYMBOL, target); string(Rf.EXCHANGE, spec.exchange)
                int32(Rf.REQUEST, RithmicEnums.REQUEST_SUBSCRIBE); uint32(Rf.UPDATE_BITS, RithmicEnums.UPDATE_ORDER_BOOK.toLong())
            }
            if (reply.lastOrNull()?.rpCode()?.firstOrNull() == "7") lock.withLock {
                if (plant === ticker && requested == requestedOrderFlow && revision == activeFlowRevision && target == orderFlowExecution) {
                    flowWindow.unavailable("服务器未提供 L2 深度；逐笔仍可使用")
                    publishOrderFlow(immediate = true)
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { lock.withLock {
            if (plant === ticker && requested == requestedOrderFlow && revision == activeFlowRevision && target == orderFlowExecution) {
                flowWindow.unavailable("L2 深度不可用：${safeRithmicMessage(error.message ?: "请检查行情权限")}；逐笔仍可使用")
                publishOrderFlow(immediate = true)
            }
        } }
    }

    // ───────────────────────────── history ─────────────────────────────

    override fun history(symbol: String, timeframe: Timeframe): List<Candle> {
        val key = symbol to timeframe
        if (key !in electronicSources) {
            if (timeframe == Timeframe.W1) return aggregateTradingWeeks(history(symbol, Timeframe.D1))
            if (localTradingDateChart(symbol, timeframe)) {
                val hours = history[symbol to Timeframe.H1].orEmpty()
                return rithmicTradingDays(symbol, hours, dailyCoverageStart(hours), CmeTradingCalendars.snapshots.value)
            }
        }
        return if (key in electronicSources) electronicHistory[key].orEmpty() else history[key].orEmpty()
    }

    // A full rolling buffer may have dropped the opening hours of its oldest date.
    private fun dailyCoverageStart(hours: List<Candle>): Long =
        if (hours.size >= chartCacheBars) hours.first().timeMs else 0L

    /** Only rebuild the affected display buckets for native corrections and live trades. */
    private fun updateTimeHistory(series: Pair<String, Timeframe>, bars: List<Candle>, changedAt: Long? = null,
        snapshot: CmeSnapshot = CmeTradingCalendars.snapshots.value) {
        history = history + (series to bars)
        for ((display, source) in electronicSources) {
            if (source != series) continue
            val old = electronicHistory[display].orEmpty()
            val unchanged = calendarRevisions[display] == snapshot.revision
            val changed = changedAt?.takeIf { old.isNotEmpty() && unchanged }
            val projected = when {
                display.second == RITHMIC_HALF_DAY && series.second == Timeframe.H1 -> {
                    val start = bars.firstOrNull()?.timeMs ?: 0L
                    val rebuild = changed?.let { snapshot.session(display.first, it)?.bucketStart(it, RITHMIC_HALF_DAY) }
                    rithmicHalfDays(display.first, bars, start, snapshot, old, rebuild)
                }
                display.second == Timeframe.D1 && series.second == Timeframe.H1 ->
                    rithmicTradingDays(display.first, bars, dailyCoverageStart(bars), snapshot, old, changed)
                display.second == Timeframe.W1 -> aggregateTradingWeeks(
                    if (series.second == Timeframe.H1) electronicHistory[display.first to Timeframe.D1].orEmpty() else bars)
                else -> {
                    val rebuildFrom = changed?.let { snapshot.session(display.first, it)?.bucketStart(it, display.second) }
                    aggregateCmeElectronicBars(bars, display.second, bars.firstOrNull()?.timeMs ?: 0L,
                        old, rebuildFrom, display.first, snapshot)
                }
            }
            calendarRevisions[display] = snapshot.revision
            electronicHistory = electronicHistory + (display to projected)
        }
    }

    private suspend fun checkedSnapshot(series: ReviewKey, at: Long): CachedCandleHistory {
        if (!audited(series)) return candleCache.history(series, at)
        val rows = checks.inspect(series, at).rows
        return CachedCandleHistory(rows, certifiedCoverage(series, rows))
    }

    private suspend fun regularRange(symbol: String, frame: Timeframe, from: Long, until: Long): HistoricalRangeResult {
        if (frame != Timeframe.M1 || candleCacheStore == null) return historicalRange(symbol, frame, from, until)
        val (reviews, generation) = lock.withLock { checks to marketGeneration }
        val ticket = cacheRevision()
        val result = historicalRange(symbol, frame, from, until)
        if (result.cacheable) lock.withLock {
            if (reviews === checks && !cacheResetting && generation == marketGeneration && marketReady)
                recordMinutes(symbol, result.candles, ticket, show = false)
        }
        return result
    }

    /** Only identical, full M1/M5 buckets can reuse an ETH check in RTH. */
    private suspend fun regularCheckedHistory(series: ReviewKey): CachedCandleHistory {
        val rows = checkedSnapshot(series, now()).candles.filter {
            regularChartBucket(series.first, series.second, it.timeMs) == it.timeMs &&
                regularBucketEnd(it.timeMs, series.second) == it.timeMs + series.second.millis
        }
        return CachedCandleHistory(rows, certifiedCoverage(series, rows))
    }

    private suspend fun savedRows(series: ReviewKey, at: Long) =
        if (audited(series)) checks.inspect(series, at).rows else candleCache.read(series, at)

    private suspend fun restoreChecks(series: ReviewKey) {
        if (!audited(series)) return
        val journal = lock.withLock {
            val name = series.first
            (continuousRoutes[name]?.exchange ?: specs[name]?.exchange)?.let { checks.pages.bind(name, it) }
            checks.takeUnless { cacheResetting || it.restored(series) }
        } ?: return
        val result = journal.inspect(series, now())
        lock.withLock { if (checks === journal && !cacheResetting) journal.restore(series, result) }
    }

    override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean): CachedCandleHistory =
        withContext(Dispatchers.Default) {
            if (regular) this@RithmicBroker.regular.cached(symbol to timeframe)
            else if (localTradingDateChart(symbol, timeframe)) {
                val at = now()
                val pages = dayPages
                val days = cachedRithmicDays(symbol, checkedSnapshot(symbol to Timeframe.H1, at),
                    pages.history(symbol to Timeframe.D1, at), at, CmeTradingCalendars.snapshots.value)
                if (timeframe == Timeframe.D1) days
                else cachedTradingWeeks(days, pages.history(symbol to timeframe, at), at, symbol)
            } else if (timeframe == Timeframe.W1) {
                val at = now()
                val disk = candleCache
                cachedTradingWeeks(disk.history(symbol to Timeframe.D1, at), disk.history(symbol to timeframe, at), at, symbol)
            }
            else if (timeframe.millis > Timeframe.H1.millis && !timeframe.isDaily)
                dayPages.history(symbol to timeframe, now())
            else checkedSnapshot(symbol to timeframe, now())
        }

    override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
        candles: List<Candle>, regular: Boolean) {
        if (candleCacheStore == null) return
        val at = now()
        // The visible part of a long CME chart uses H1. Older, explicitly requested pages
        // have already been aggregated by historicalRange, including the short final bucket.
        val electronic = !regular && electronicBarSource(symbol, timeframe) != timeframe
        fun end(bar: Candle): Long = when {
            timeframe == Timeframe.W1 -> if (tradingWeekStart(bar.timeMs) == bar.timeMs)
                bar.timeMs + timeframe.millis else Long.MAX_VALUE
            regular -> regularBucketEnd(bar.timeMs, timeframe)
            timeframe == Timeframe.D1 -> bar.timeMs + timeframe.millis
            electronic -> cmeElectronicSessionAt(bar.timeMs)
                ?.takeIf { it.bucketStart(bar.timeMs, timeframe) == bar.timeMs }
                ?.bucketEnd(bar.timeMs, timeframe) ?: Long.MAX_VALUE
            else -> bar.timeMs + timeframe.millis
        }
        val closed = candles.filter { bar ->
            bar.timeMs in span.start until span.end && when {
                timeframe == Timeframe.W1 -> end(bar) <= minOf(at, span.end)
                !regular && timeframe == Timeframe.D1 && electronic -> dayClosed(symbol, bar.timeMs, at)
                else -> end(bar) <= at
            }
        }
        val end = minOf(span.end, closed.lastOrNull()?.let(::end) ?: return)
        if (end <= span.start) return
        val safeSpan = CandleHistorySpan(span.start, end)
        if (regular) this.regular.saveRange(symbol to timeframe, closed, safeSpan)
        else if (localTradingDateChart(symbol, timeframe) || timeframe.millis > Timeframe.H1.millis && !timeframe.isDaily)
            dayPages.save(symbol to timeframe, closed, at)
        else {
            val key = symbol to timeframe
            if (!audited(key)) cacheWrites.withLock { candleCache.saveRange(key, closed, safeSpan, at) }
            else queueRangeAudit(key, closed)
        }
    }

    /** Range imports do not carry independent evidence. Schedule the same audit as a live close. */
    private suspend fun queueRangeAudit(key: ReviewKey, closed: List<Candle>) {
        val session = checks
        restoreChecks(key)
        lock.withLock {
            if (session !== checks || cacheResetting) return
            val step = key.second.millis
            val through = closedThrough(key.first, key.second, now())
            val missing = closed.filterNot {
                key.second == Timeframe.M1 && checks.proof(key, it.timeMs)?.native == it
            }
            checks.enqueue(key, missing.map { it.timeMs }.filter { it % step == 0L && it <= through })
            if (!checks.hasWork(key)) return
            runReviews(key)
        }
        saveCandleCache(key)
    }

    override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
        if (currentCoroutineContext()[HistoryRequestContext] == null) return withContext(
            HistoryRequestContext { historyPriority(symbol to timeframe, false) }
        ) { historicalRange(symbol, timeframe, startMs, endMs) }
        return readTimeRange(symbol, timeframe, startMs, endMs, exactCloses = false)
    }

    private fun checkHistoryIdentity(reply: List<ProtoMessage>, source: String, execution: String?,
                                     exchange: String, timeframe: Timeframe) {
        for (row in reply) if (row.has(Rf.BAR_MARKER)) {
            check(row.templateId == Rt.RESPONSE_TIME_BAR_REPLAY &&
                row.str(Rf.SYMBOL)?.trim()?.let { it != source && it != execution } != true &&
                row.str(Rf.EXCHANGE)?.trim()?.let { it != exchange } != true &&
                row.int(Rf.BAR_TYPE)?.let { it != barType(timeframe) } != true &&
                parseTicks(row, Rf.BAR_PERIOD)?.let {
                    it != barPeriod(timeframe).toLong() && it != timeframe.seconds.toLong()
                } != true) {
                "历史 K 线的合约或周期不匹配"
            }
        }
    }

    private suspend fun readTimeRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long,
        exactCloses: Boolean): HistoricalRangeResult {
        require(startMs >= 0 && startMs < endMs) { "历史数据日期范围无效" }
        require(timeframe.isDaily || endMs <= Int.MAX_VALUE.toLong() * 1_000 - timeframe.millis) { "所选日期超出券商历史接口范围" }
        val input = electronicBarSource(symbol, timeframe)
        if (timeframe == Timeframe.W1) {
            val first = tradingWeekStart(startMs)
            val from = if (first < startMs) first + timeframe.millis else first
            if (from >= endMs) return HistoricalRangeResult(emptyList(), cacheable = true)
            val days = historicalRange(symbol, Timeframe.D1, from, endMs)
            return days.copy(candles = aggregateTradingWeeks(days.candles, from))
        }
        if (timeframe == Timeframe.D1 && input == Timeframe.H1) {
            val snapshot = CmeTradingCalendars.snapshots.value
            val asOf = now()
            val range = tradingDayRange(symbol, startMs, endMs, asOf, snapshot)
                ?: return HistoricalRangeResult(emptyList(), cacheable = true)
            val hours = historicalRange(symbol, input, range.start, range.end)
            val closed = completedBars(symbol to input, hours.candles, asOf)
            val daily = rithmicTradingDays(symbol, closed, range.start, snapshot)
            return hours.copy(candles = daily.filter { it.timeMs in startMs until endMs })
        }
        if (input != timeframe) {
            val asOf = now()
            val from = (startMs - input.millis).coerceAtLeast(0L)
            val until = minOf(endMs + timeframe.millis, asOf, Int.MAX_VALUE.toLong() * 1_000 - input.millis)
            if (until <= from) return HistoricalRangeResult(emptyList())
            val native = historicalRange(symbol, input, from, until)
            // A replay page may end mid-bucket. Fetch through its close, then select by its open.
            val snapshot = CmeTradingCalendars.snapshots.value
            val rows = completedBars(symbol to input, native.candles, asOf)
            val buckets = if (timeframe == RITHMIC_HALF_DAY) rithmicHalfDays(symbol, rows, from, snapshot)
                else aggregateCmeElectronicBars(rows, timeframe, from, symbol = symbol, snapshot = snapshot)
            val candles = buckets.filter { it.timeMs in startMs until endMs &&
                snapshot.session(symbol, it.timeMs)?.bucketEnd(it.timeMs, timeframe)?.let { end -> end <= asOf } == true }
            return native.copy(candles = candles)
        }
        val (plant, generation) = lock.withLock {
            check(marketReady && !stopped) { "券商行情尚未连接" }
            checkNotNull(historyPlant) { "券商历史行情尚未连接" } to marketGeneration
        }
        if (symbol.startsWith("@") && lock.withLock { continuousRoutes[symbol]?.tradeSymbol == null }) refreshContinuous(symbol)
        val execution = lock.withLock { executionSymbol(symbol) } ?: error("合约尚未解析，请稍后重试")
        val route = lock.withLock { continuousRoutes[symbol] }
        if (lock.withLock { execution !in specs }) hydrateSpecs(listOf(execution to ""), quiet = true)
        val spec = lock.withLock { specs[execution] } ?: error("合约规格尚未加载")
        val source = route?.productCode ?: spec.instrument.symbol
        val exchange = route?.exchange ?: spec.exchange
        val bars = mutableListOf<Candle>()
        var requests = 0
        var largestReply = 0
        var from = startMs
        val asOf = now()
        // A bounded wall-clock window stays below the server's reply cap even in a continuously trading market.
        val window = timeframe.millis.coerceAtMost(Long.MAX_VALUE / 899) * 899
        while (from < endMs) {
            val until = if (endMs - from <= window) endMs else from + window
            val reply = plant.request(Rt.REQUEST_TIME_BAR_REPLAY, 60_000) {
                string(Rf.SYMBOL, source); string(Rf.EXCHANGE, exchange)
                int32(Rf.BAR_TYPE, barType(timeframe)); int32(Rf.BAR_PERIOD, barPeriod(timeframe))
                if (timeframe.isDaily) { int32(Rf.START_INDEX, yyyymmdd(from)); int32(Rf.FINISH_INDEX, yyyymmdd(until - 1)) }
                else if (exactCloses) {
                    int32(Rf.START_INDEX, (from / 1_000 + 1).toInt())
                    int32(Rf.FINISH_INDEX, (until / 1_000).toInt())
                }
                // Intraday markers are bar close times. Overlap by a bar so no boundary candle is omitted.
                else {
                    int32(Rf.START_INDEX, (from / 1_000).toInt())
                    val finish = minOf(until + timeframe.millis, maxOf(until, asOf))
                    int32(Rf.FINISH_INDEX, (finish / 1_000).toInt())
                }
                int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
            }
            check(lock.withLock { historySessionIsCurrent(plant, generation) }) { "行情连接已变化，历史数据需要重新补取" }
            if ((timeframe == ONE_SECOND || timeframe == Timeframe.M1 || timeframe.composedFromMinutes()) &&
                (route == null || exactCloses || timeframe == Timeframe.M1)) {
                checkHistoryIdentity(reply, source, execution.takeIf { route != null }, exchange, timeframe)
            }
            val received = if (timeframe == Timeframe.D1) {
                val rows = dailyPage(reply, spec, plant, source, exchange, CandleHistorySpan(from, until),
                    closedThrough(symbol, timeframe, asOf), kotlin.coroutines.EmptyCoroutineContext) { requests++ }
                check(lock.withLock { historySessionIsCurrent(plant, generation) }) { "行情连接已变化，历史数据需要重新补取" }
                rows
            } else timeBarReplay(reply, spec, timeframe)
            requests++
            largestReply = maxOf(largestReply, received.size)
            bars.addAll(received.filter { it.timeMs in startMs until endMs })
            from = until
        }
        if (timeframe == Timeframe.M1 || timeframe.composedFromMinutes()) {
            check(lock.withLock {
                historySessionIsCurrent(plant, generation) && executionSymbol(symbol) == execution &&
                    continuousRoutes[symbol]?.productCode == route?.productCode &&
                    continuousRoutes[symbol]?.exchange == route?.exchange
            }) { "历史行情合约已切换，请重新补取" }
        }
        if (exactCloses || timeframe == Timeframe.M1) {
            check(bars.groupBy { it.timeMs }.values.none { group -> group.any { it != group.first() } }) {
                "历史 K 线存在同一时间的冲突记录"
            }
        }
        return HistoricalRangeResult(bars.associateBy { it.timeMs }.values.sortedBy { it.timeMs },
            if (symbol.startsWith("@") && route == null) "券商未提供连续合约路由，历史只包含当前合约" else null,
            cacheable = !symbol.startsWith("@") || route != null,
            requestStatistics = HistoricalRequestStatistics(requests, largestReply))
    }

    override fun watch(symbol: String, timeframe: Timeframe) = watchAll(listOf(symbol to timeframe))

    override fun focusHistory(symbol: String, timeframe: Timeframe?, range: RangeSeries?) {
        foregroundHistory.value = true
        focusedHistory.value = HistoryFocus(symbol, timeframe, range)
        scope.launch { historyScheduler.reconsider() }
    }

    override fun blurHistory() {
        foregroundHistory.value = false
        scope.launch { historyScheduler.reconsider() }
    }

    private fun historyPriority(series: Pair<String, Timeframe>, background: Boolean): Int {
        if (background) return 2
        if (!foregroundHistory.value) return 1
        val focus = focusedHistory.value
        return when {
            focus != null && focus.symbol == series.first && focus.timeframe?.let { electronicBarSource(focus.symbol, it) } == series.second -> 0
            focus == null && watched.firstOrNull() == series -> 0
            series in watched -> 1
            else -> 2
        }
    }

    private fun rangePriority(series: RangeSeries): Int {
        if (!foregroundHistory.value) return 1
        val focus = focusedHistory.value
        return if (focus?.range == series || focus == null && rangeTargets.value.firstOrNull() == series) 0 else 1
    }

    override fun chartSymbols(): Set<String> =
        watched.mapTo(mutableSetOf()) { it.first } + rangeTargets.value.map { it.symbol } + regular.symbols()

    override suspend fun relatedChartSymbols(symbols: Set<String>): Set<String> = lock.withLock {
        val result = symbols.toMutableSet()
        continuousRoutes.forEach { (alias, route) ->
            route.tradeSymbol?.let { contract -> if (alias in symbols || contract in symbols) { result.add(alias); result.add(contract) } }
        }
        result
    }

    override suspend fun clearChartHistory(symbols: Set<String>?) {
        fun selected(symbol: String) = symbols == null || symbol in symbols
        val freshStore = candleCacheStore?.newSession()
        val (jobs, ranges) = lock.withLock {
            cacheResetting = true
            marketGeneration++
            val allJobs = watchJobs.values.toList() + joiningJobs.values.toList() + closedReplayJobs.values.toList() + reviewJobs.values.toList() +
                preloadRunning.values.toList() + cacheSaveJobs.values.toList() + listOfNotNull(preloadJob)
            allJobs.forEach { it.cancel() }
            val unaffected = history.filterKeys { !selected(it.first) && audited(it) }
            resetChartStreams()
            // A selective reset invalidates worker generations, not other panes' provisional displays.
            history = history + unaffected
            for (contract in subscribedQuotes) if (selected(contract) || symbols?.any { executionSymbol(it) == contract } == true)
                intraday[contract] = RithmicIntraday(now())
            history = history.filterKeys { !selected(it.first) }
            electronicHistory = electronicHistory.filterKeys { !selected(it.first) }
            confirmedHistory.keys.removeAll { selected(it.first) }
            trustedChartCache.keys.removeAll { selected(it.first) }
            singleContractSeries.removeAll { selected(it.first) }
            preloadRetryAt.keys.removeAll { selected(it.first) }
            preloadDeepRetryAt.keys.removeAll { selected(it.first) }
            preloadFailures.keys.removeAll { selected(it.first) }
            preloadDeepPending.removeAll { selected(it.first) }
            val retired = rangeSubscriptions.filterKeys { selected(it.symbol) }.values.toList()
            retired.forEach { it.replayJob?.cancel() }
            rangeSubscriptions.keys.removeAll { selected(it.symbol) }
            mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { !selected(it.symbol) }
            candleCache = CandleCache(freshStore, "rithmic-v4-$cacheIdentity", chartCacheCapacity)
            dayPages = RithmicDerivedPages(freshStore, cacheIdentity, chartCacheCapacity)
            liveReviewStatus.value = emptyList()
            checks = RithmicCloseChecks(freshStore, cacheIdentity, chartCacheCapacity, liveReviewStatus)
            basis = RithmicBasisCache(freshStore, cacheIdentity, chartCacheCapacity, candleCache, checks)
            auditGeneration.clear()
            lastAudit.clear()
            minuteSweep.clear()
            deepSweep.clear()
            sweepSession.clear()
            interrupted.clear()
            rangeCache = freshStore?.let { RangeHistoryCache(it, "rithmic-$cacheIdentity", chartCacheCapacity) }
            publish()
            allJobs to retired
        }
        jobs.joinAll()
        historyPlant?.forgetReplayKeys()
        regular.clearHistory(symbols, freshStore)
        rangeChartLock.withLock {
            val plant = historyPlant
            if (plant != null && marketReady && !stopped) ranges.forEach { unsubscribeRange(plant, it) }
        }
        lock.withLock {
            // An already-running reader may have reached its final lock while cancellation was pending.
            history = history.filterKeys { !selected(it.first) }
            electronicHistory = electronicHistory.filterKeys { !selected(it.first) }
            confirmedHistory.keys.removeAll { selected(it.first) }
            trustedChartCache.keys.removeAll { selected(it.first) }
            cacheResetting = false
            preloadJob = null
            publish()
        }
        watched.forEach { startWatch(it, restart = true) }
        reconcileRangeCharts()
        preloadHistory(preloadTargets.value)
        wakePreload()
    }

    override fun watchRangeCharts(series: Set<RangeSeries>) {
        if (!stopped && rangeTargets.value != series) {
            rangeTargets.value = series.toSet()
            reconcileRangeCharts()
        }
    }

    override fun retryRangeChart(series: RangeSeries) {
        if (!stopped && series in rangeTargets.value) reconcileRangeCharts(retry = series)
    }

    override suspend fun rangeDay(series: RangeSeries, boundary: List<RangeCandle>,
        day: CmeElectronicSession): List<RangeCandle>? =
        withContext(HistoryRequestContext { rangePriority(series) }) {
            val channel = historyPlant ?: return@withContext null
            val stream = lock.withLock { rangeSubscriptions[series] } ?: return@withContext null
            suspend fun current() = lock.withLock {
                marketReady && historyPlant === channel && rangeSubscriptions[series] === stream && series in rangeTargets.value
            }
            val result = readRangeTradingDay(boundary, day, RANGE_HISTORY_BARS) page@ { start, end ->
                if (!current()) return@page null
                val from = (start / 1_000L).toInt()
                val to = (end / 1_000L).toInt()
                if (from <= 0 || to < from) return@page null
                val parts = channel.request(Rt.REQUEST_TICK_BAR_REPLAY, 45_000) {
                    stream.request.replay(this, from, to, RANGE_HISTORY_BARS)
                }
                if (parts.lastOrNull()?.templateId != Rt.RESPONSE_TICK_BAR_REPLAY) return@page null
                // Rithmic selects whole seconds. Do not lose the overlap key
                // or mistake a truncated page for a confirmed short page.
                stream.replayRows(parts)
            }
            result?.takeIf { current() }
        }

    override suspend fun olderRange(series: RangeSeries, boundary: List<RangeCandle>): List<RangeCandle> =
        withContext(HistoryRequestContext { rangePriority(series) }) {
                val edge = boundary.firstOrNull() ?: return@withContext emptyList()
                val plant = historyPlant ?: return@withContext emptyList()
                val stream = lock.withLock { rangeSubscriptions[series] } ?: return@withContext emptyList()
                val end = ((boundary.getOrNull(1)?.timeMs ?: edge.timeMs) / 1_000 + 1).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                val start = (edge.timeMs / 1_000 - 30 * 86_400L).coerceAtLeast(1).toInt()
                val parts = plant.request(Rt.REQUEST_TICK_BAR_REPLAY, 45_000) {
                    stream.request.replay(this, start, end, RANGE_HISTORY_BARS)
                }
                val rows = stream.replayRows(parts) ?: return@withContext emptyList()
                val byKey = rows.associateBy { it.key }
                if (!rangeReplayKeysSafe(rows) || byKey[edge.key] != edge ||
                    boundary.any { byKey[it.key]?.let { row -> row != it } == true } ||
                    !lock.withLock { historyPlant === plant && rangeSubscriptions[series] === stream && series in rangeTargets.value })
                    return@withContext emptyList()
                val saved = rangeCache?.read(series, now()).orEmpty()
                val last = saved.lastOrNull()
                val previous = saved.getOrNull(saved.lastIndex - 1)
                if (last != null && byKey[last.key] == last &&
                    (!rangeHasFallbackKeys(saved) || previous != null && byKey[previous.key] == previous))
                    mergeRangeCandles(saved, rows, Int.MAX_VALUE) else rows
        }

    /** Chart subscriptions are reconciled serially. Each replay runs independently on the history plant. */
    private fun reconcileRangeCharts(retry: RangeSeries? = null) {
        if (cacheResetting) return
        if (rangeTargets.value.isEmpty() && mutableRangeCharts.value.isEmpty()) return
        scope.launch {
            rangeChartLock.withLock watchLock@ {
                val plant = historyPlant
                val desired = rangeTargets.value
                val retired = lock.withLock {
                    val changes = rangeSubscriptionChange(rangeSubscriptions.keys, desired)
                    val keys = changes.unsubscribe + listOfNotNull(retry)
                    mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { it in desired && it != retry }
                    keys.mapNotNull(rangeSubscriptions::remove)
                }
                for (stream in retired) {
                    stream.replayJob?.cancel()
                    if (plant != null && marketReady && historyPlant === plant) unsubscribeRange(plant, stream)
                }
                if (plant == null || !marketReady || stopped) return@watchLock
                for (series in desired) {
                    if (cacheResetting || series !in rangeTargets.value || !marketReady || historyPlant !== plant || stopped) continue
                    val cached = rangeCache?.read(series, now()).orEmpty()
                    val stream = lock.withLock streamLock@ {
                        if (cacheResetting || series in rangeSubscriptions || mutableRangeCharts.value[series]?.issue == RangeChartIssue.REQUEST_FAILED) return@streamLock null
                        val spec = specs[series.symbol] ?: return@streamLock null
                        RithmicRangeStream(RithmicRangeRequest(series, spec), now(), cached, chartCacheCapacity).also {
                            rangeSubscriptions[series] = it
                            publishRange(it)
                        }
                    } ?: continue
                    try {
                        plant.request(Rt.REQUEST_TICK_BAR_UPDATE, 8_000) { stream.request.subscribe(this, true) }
                            .requireRangeSuccess(Rt.RESPONSE_TICK_BAR_UPDATE)
                        lock.withLock {
                            if (rangeSubscriptions[series] === stream && historyPlant === plant && marketReady && series in rangeTargets.value) {
                                stream.subscribed()
                                publishRange(stream)
                                stream.replayJob = scope.launch(HistoryRequestContext { rangePriority(series) }) {
                                    loadRangeHistory(plant, stream)
                                    var liveRevision = lock.withLock { stream.snapshot.liveUpdates }
                                    while (isActive && !stopped) {
                                        delay(5 * 60_000L)
                                        val next = lock.withLock { stream.snapshot.liveUpdates }
                                        if (next != liveRevision) { loadRangeHistory(plant, stream); liveRevision = next }
                                    }
                                }
                            }
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        if (historyPlant === plant && marketReady) unsubscribeRange(plant, stream)
                        lock.withLock {
                            if (rangeSubscriptions[series] === stream) {
                                rangeSubscriptions.remove(series)
                                setRangeSnapshot(series, stream.snapshot.copy(issue = RangeChartIssue.REQUEST_FAILED, serverCode = rangeCode(error)))
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun unsubscribeRange(plant: RithmicPlant, stream: RithmicRangeStream) {
        try {
            plant.request(Rt.REQUEST_TICK_BAR_UPDATE, 5_000) { stream.request.subscribe(this, false) }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* A dead plant releases all of its subscriptions. */ }
    }

    private suspend fun loadRangeHistory(plant: RithmicPlant, stream: RithmicRangeStream) {
        val series = stream.request.series
        val cache = rangeCache
        try {
            val currentEnd = (now() / 1_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            val anchor = stream.cached.lastOrNull()
            val fallback = rangeHasFallbackKeys(stream.cached)
            val previousAnchor = if (fallback) stream.cached.getOrNull(stream.cached.lastIndex - 1) else null
            val lowerAnchor = previousAnchor ?: anchor
            val start = lowerAnchor?.let { (it.timeMs / 1_000).coerceAtLeast(1).toInt() } ?: (currentEnd - 7 * 86_400).coerceAtLeast(1)
            var end = currentEnd
            var replay = emptyList<RangeCandle>()
            var joined = anchor == null
            var emptyRange = false
            var pages = 0
            val automaticLimit = minOf(chartCacheCapacity, automaticHistoryLimit)
            while (pages++ < minOf(chartCacheCapacity + 3, 1_000)) {
                val count = minOf(RANGE_HISTORY_BARS, (automaticLimit - replay.size + 1).coerceAtLeast(1))
                val parts = plant.request(Rt.REQUEST_TICK_BAR_REPLAY, 45_000) {
                    stream.request.replay(this, start, end, count)
                }
                check(parts.lastOrNull()?.templateId == Rt.RESPONSE_TICK_BAR_REPLAY)
                val rows = stream.replayRows(parts) ?: error("Range 历史格式不完整")
                val active = lock.withLock {
                    (historyPlant === plant && marketReady && rangeSubscriptions[series] === stream && series in rangeTargets.value).also {
                        if (it) { stream.completeHistory(parts); publishRange(stream) }
                    }
                }
                if (!active) return
                if (rows.isEmpty()) {
                    // An empty first range can be an early close; no new bars are needed.
                    if (replay.isEmpty()) {
                        emptyRange = true
                        lock.withLock { if (rangeSubscriptions[series] === stream) { stream.markJoined(); publishRange(stream) } }
                    }
                    break
                }
                val replayByKey = replay.associateBy { it.key }
                val overlap = rows.filter { it.key in replayByKey }
                if (!rangeReplayKeysSafe(rows) || replay.isNotEmpty() &&
                    (overlap.isEmpty() || overlap.any { replayByKey[it.key] != it })) break
                replay = mergeRangeCandles(rows, replay, chartCacheCapacity)
                val byKey = replay.associateBy { it.key }
                val cacheMatches = stream.cached.all { cached -> byKey[cached.key]?.let { it == cached } ?: true }
                if (anchor == null || cacheMatches && byKey[anchor.key] == anchor &&
                    (!fallback || previousAnchor != null && byKey[previousAnchor.key] == previousAnchor)) {
                    joined = true; break
                }
                if (replay.size >= automaticLimit || count == 1) break
                val next = (rows.minOf { it.timeMs } / 1_000 + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (next >= end || next <= start) break // Same-second boundary cannot prove progress.
                end = next
            }
            if (joined) lock.withLock { if (rangeSubscriptions[series] === stream) { stream.markJoined(); publishRange(stream) } }
            val replayValid = lock.withLock { rangeSubscriptions[series] === stream && stream.snapshot.issue == null }
            if (cache != null && joined && replayValid && replay.isNotEmpty() && rangeReplayKeysSafe(replay)) {
                // The newest bar may be forming. With fallback IDs the first boundary may also be truncated.
                val completed = if (rangeHasFallbackKeys(replay)) replay.drop(1).dropLast(1) else replay.dropLast(1)
                val verified = mergeRangeCandles(stream.cached, completed, chartCacheCapacity)
                if (verified.isNotEmpty() && lock.withLock { historyPlant === plant && rangeSubscriptions[series] === stream }) {
                    cache.writeVerified(series, verified, now())
                    lock.withLock { if (rangeSubscriptions[series] === stream) stream.cachedThrough(verified) }
                }
            } else if (anchor != null && !joined && !emptyRange && replay.size < automaticLimit) {
                lock.withLock {
                    if (rangeSubscriptions[series] === stream) { stream.reject(RangeChartIssue.AMBIGUOUS_UPDATE); publishRange(stream) }
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            lock.withLock {
                if (historyPlant === plant && marketReady && rangeSubscriptions[series] === stream) {
                    stream.historyFailed(rangeCode(error))
                    publishRange(stream)
                }
            }
        }
    }

    /** All stream and snapshot mutations occur under the broker lock. */
    private fun publishRange(stream: RithmicRangeStream) = setRangeSnapshot(stream.request.series, stream.snapshot)

    private fun setRangeSnapshot(series: RangeSeries, snapshot: RangeChartSnapshot) {
        if (series in rangeTargets.value) mutableRangeCharts.value = mutableRangeCharts.value + (series to snapshot)
    }

    private fun resetRangeCharts() {
        rangeSubscriptions.values.forEach { it.replayJob?.cancel() }
        rangeSubscriptions.clear()
        mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { it in rangeTargets.value }.mapValues { (_, snapshot) ->
            snapshot.copy(subscribed = false, issue = RangeChartIssue.DISCONNECTED)
        }
    }

    override fun watchAll(series: List<Pair<String, Timeframe>>) {
        if (stopped) return
        val previous = watched
        val requested = series.distinct().associateWith { (symbol, frame) -> symbol to electronicBarSource(symbol, frame) }
        // Supply the daily view first even when only W is visible. It must use the
        // same replacement of the current 12h bucket as a simultaneous D panel.
        val projected = buildMap {
            for ((display, source) in requested) {
                if (display == source) continue
                if (display.second == Timeframe.W1 && source.second == Timeframe.H1)
                    put(display.first to Timeframe.D1, source)
                put(display, source)
            }
        }
        val newlyProjected = projected.filter { (display, source) -> electronicSources[display] != source }
        electronicSources = projected
        val next = requested.values.distinct()
        watched = next
        (previous - next.toSet()).forEach(::stopWatch)
        scope.launch {
            lock.withLock {
                if (electronicSources == projected) {
                    electronicHistory = electronicHistory.filterKeys { it in projected }
                    calendarRevisions.keys.retainAll(projected.keys)
                    // Existing charts may already have the same native series subscribed.
                    for (source in newlyProjected.values.distinct()) {
                        val bars = history[source] ?: continue
                        updateTimeHistory(source, bars)
                        publish()
                    }
                }
                next.filter { it in watched }.mapNotNull { preloadRunning[it] }
            }.forEach { it.cancel() }
        }
        // The focused chart can retry a failed load; watches with completed replay already have their history.
        next.forEachIndexed { index, one -> if (index == 0 || one !in previous) startWatch(one) }
    }

    /** A replay requested at [asOf] cannot certify a bar that had not closed by then. */
    private fun completedBars(series: Pair<String, Timeframe>, bars: List<Candle>, asOf: Long): List<Candle> {
        val through = closedThrough(series.first, series.second, asOf)
        return bars.filter { it.timeMs <= through }
    }

    /** Caller holds the broker lock. These bars came from a completed replay or a native close. */
    private fun confirmHistory(series: Pair<String, Timeframe>, bars: List<Candle>) {
        // For composed minutes the journal is the sole authority. No history path may promote a preview.
        if (bars.isEmpty() || audited(series)) return
        val existing = confirmedHistory[series].orEmpty()
        if (existing.isNotEmpty()) {
            val times = existing.mapTo(mutableSetOf()) { it.timeMs }
            val adjacent = bars.first().timeMs <= existing.last().timeMs + series.second.millis &&
                existing.first().timeMs <= bars.last().timeMs + series.second.millis
            // A separately replayed closed bar does not prove that the intervening history arrived.
            if (!adjacent && bars.none { it.timeMs in times }) return
        }
        confirmedHistory[series] = mergeConfirmedBars(existing, bars)
    }

    /** Only broker replay or a previously verified disk snapshot can anchor a recovery. */
    private fun trustedHistory(series: Pair<String, Timeframe>): List<Candle> {
        if (audited(series)) return checks.trusted(series)
        val disk = trustedChartCache[series].orEmpty()
        val confirmed = confirmedHistory[series].orEmpty()
        if (disk.isEmpty()) return confirmed
        if (confirmed.isEmpty()) return disk
        val span = series.second.millis
        val connected = disk.first().timeMs <= confirmed.last().timeMs + span &&
            confirmed.first().timeMs <= disk.last().timeMs + span
        return if (connected) mergeConfirmedBars(disk, confirmed)
        else if (disk.last().timeMs >= confirmed.last().timeMs) disk else confirmed
    }

    /** Caller holds the broker lock. */
    private fun historySessionIsCurrent(plant: RithmicPlant, generation: Long) =
        !stopped && marketReady && historyPlant === plant && marketGeneration == generation

    /** Caller holds the lock. Keep this out of both market snapshots and chart history. */
    private fun previewMinute(series: Pair<String, Timeframe>, candle: Candle?) {
        if (series.second != Timeframe.M1) return
        val symbol = series.first
        val old = mutableMinutePreviews.value
        val next = candle?.takeIf { it.timeMs == joiningBars[series]?.fast?.start }
        if (old[symbol] != next) mutableMinutePreviews.value =
            if (next == null) old - symbol else old + (symbol to next)
    }

    private fun finishJoin(series: Pair<String, Timeframe>) {
        joiningBars.remove(series)
        previewMinute(series, null)
    }

    /** Caller holds the broker lock. Live coverage ends on a disconnect or unsubscribe. */
    private fun invalidateChartStream(series: Pair<String, Timeframe>) {
        chartIssues.value -= series
        completedChartReplays.remove(series)
        joiningJobs.remove(series)?.cancel()
        finishJoin(series)
        verifiedStreams.remove(series)
        closedReplayJobs.remove(series)?.cancel()
        reviewJobs.remove(series)?.cancel()
        checks.forgetOffered(series)
        auditTimers.remove(series)?.cancel()
        if (audited(series) && !marketReady && !stopped && series in watched)
            interrupted[series] = history[series].orEmpty().filter { it.timeMs <= closedThrough(series.first, series.second, now()) }
                .takeLast(if (series.second == Timeframe.M1) 5 else 2).map { it.timeMs }
        nativeClosedStarts.remove(series)
        // Elapsed wall time does not prove that a live-built candle received all its trades.
        if (series in history) updateTimeHistory(series, trustedHistory(series).takeLast(chartCacheBars))
        regular.sourceChanged(series, emptyList(), allowForming = false)
    }

    private fun resetChartStreams() {
        if (!marketReady) intraday.clear()
        chartIssues.value = emptyMap()
        (barSubscriptions + joiningBars.keys + verifiedStreams).toSet().forEach(::invalidateChartStream)
    }

    /** Called under lock. Empty, fully observed intervals need no fictitious flat candle. */
    private fun attachLocal(series: Pair<String, Timeframe>, source: RithmicIntraday, at: Long,
                            from: Long = barStart(at, series.second)): Boolean {
        val bars = source.tail(series.second, from, at, chartCacheBars) ?: return false
        val closed = nativeClosedStarts[series].orEmpty()
        val active = bars.filterNot { it.timeMs in closed }
        val base = history[series].orEmpty().filter { it.timeMs < from || it.timeMs in closed }
        updateTimeHistory(series, mergeBars(base, active))
        finishJoin(series)
        joiningJobs.remove(series)
        verifiedStreams.add(series)
        regular.sourceChanged(series, history[series].orEmpty())
        publish()
        return true
    }

    private fun reuseHistory(series: Pair<String, Timeframe>, source: RithmicIntraday): Boolean {
        val frame = series.second
        val last = trustedHistory(series).lastOrNull() ?: return false
        val at = now()
        val from = last.timeMs + frame.millis
        if (from > at || from % frame.millis != 0L) return false
        return attachLocal(series, source, at, from)
    }

    /** Native pushes can paint immediately. Only an uninterrupted, independently
     * accumulated tape with matching OHLCV may skip the historical request. */
    private fun acceptMinute(contract: String, minute: Candle) {
        val source = intraday[contract] ?: return
        val key = contract to Timeframe.M1
        val t = minute.timeMs
        if (!audited(key)) {
            paintMinute(contract, source, minute)
            return
        }
        val through = t + Timeframe.M1.millis
        val old = checks.proof(key, t)
        if (old?.native == minute) return
        if (!minute.sane() || old != null) {
            RithmicCacheDiagnostics.trace(key, t, ReviewEvent.CONFLICT, old?.native, minute)
            // A delayed push is evidence to recheck, never permission to revert history.
            checks.enqueue(key, listOf(t))
            scheduleCandleCacheSave(key)
            runReviews(key)
            return
        }
        val witness = source.observedMinute(t)
        val matches = witness == minute
        val started = cacheRevision()
        val generation = marketGeneration
        val journal = checks
        checks.enqueue(key, listOf(t))
        paintMinute(contract, source, minute)
        scheduleCandleCacheSave(key)
        if (!matches) {
            RithmicCacheDiagnostics.trace(key, t, ReviewEvent.WAITING, witness, minute)
            runReviews(key)
            return
        }
        scope.launch {
            delay((through + 3_000 - now()).coerceAtLeast(0L))
            lock.withLock {
                if (journal !== checks || cacheResetting || generation != marketGeneration ||
                    intraday[contract] !== source || !marketReady || stopped || !journal.requested(key, t)) return@withLock
                if (source.officialMinute(t) == minute && source.observedMinute(t) == minute && now() >= through + 3_000)
                    recordMinutes(contract, listOf(minute), started, CloseSource.TAPE_AND_CLOSE)
                else runReviews(key)
            }
        }
    }

    /** Called under the broker lock. Only actual reply rows are admitted here.
     * Never restamp a merged chart, a visible preview, or an old disk checkpoint. */
    private fun recordMinutes(symbol: String, rows: List<Candle>, revision: Long,
                              evidence: CloseSource = CloseSource.HISTORY, show: Boolean = true) {
        val key = symbol to Timeframe.M1
        if (!audited(key) || rows.isEmpty() || key in singleContractSeries) return
        val at = now()
        val schedule = CmeTradingCalendars.schedule(symbol)
        val proofs = rows.mapNotNull { row ->
            val t = row.timeMs
            if (t < 0 || t % 60_000 != 0L || t > at - 60_000 || !row.sane() ||
                schedule?.closed(t) == true) return@mapNotNull null
            val proof = CheckedClose(row, row, at, evidence, revision)
            proof.takeIf { it.supersedes(checks.proof(key, t)) }
        }
        if (proofs.isEmpty()) return
        val local = intraday[symbol]
        val changed = proofs.mapNotNull { p ->
            val t = p.native.timeMs
            val before = checks.proof(key, t)?.native ?: local?.officialMinute(t)
            if (before != null && before != p.native) t else null
        }
        checks.accept(key, proofs)
        val valid = proofs.map { it.native }
        if (local != null) valid.forEach { local.close(it) }
        if (evidence == CloseSource.HISTORY) regular.verifiedCloses(key, valid)
        if (show && (key in watched || key in history) || changed.isNotEmpty() && key in history) {
            updateTimeHistory(key, mergeBars(history[key].orEmpty(), valid))
            regular.sourceChanged(key, history[key].orEmpty(), allowForming = key in verifiedStreams)
        }
        if (changed.isNotEmpty()) invalidateMinutes(symbol, changed)
        scheduleCandleCacheSave(key)
        if (show || changed.isNotEmpty()) publish()
    }

    /** Clear all dependent OHLCV together, including the old high/low and volume.
     * A projection can be shown while verification is pending but cannot anchor replay. */
    private fun invalidateMinutes(symbol: String, changed: List<Long>) {
        val minutes = symbol to Timeframe.M1
        val known = checks.trusted(minutes).associateBy { it.timeMs }
        regular.minutesChanged(symbol, changed, known)
        for (key in checks.tracked() + history.keys) {
            val frame = key.second
            if (key.first != symbol || !frame.composedFromMinutes()) continue
            val current = history[key].orEmpty()
            val affected = changed.map { barStart(it, frame) }.distinct().filter {
                checks.proof(key, it) != null || current.binarySearchBy(it) { c -> c.timeMs } >= 0
            }
            if (affected.isEmpty()) continue
            val closed = affected.filter { it <= closedThrough(symbol, frame, now()) }
            checks.forgetOffered(key, affected)
            checks.reject(key, closed)
            nativeClosedStarts[key]?.removeAll(affected.toSet())
            if (current.isNotEmpty()) {
                val replacements = affected.mapNotNull { start ->
                    val end = key.closeAt(start)
                    if (end > now()) return@mapNotNull intraday[symbol]?.bucket(frame, start, now())?.candle
                    aggregateComplete(start, end, known)
                }
                updateTimeHistory(key, mergeBars(current.filterNot { it.timeMs in affected }, replacements))
            }
            if (closed.isNotEmpty()) {
                scheduleCandleCacheSave(key)
                if (key in watched) runReviews(key)
            }
        }
    }

    private fun paintMinute(contract: String, source: RithmicIntraday, minute: Candle) {
        source.close(minute)
        val at = maxOf(now(), minute.timeMs + 59_999L)
        for (series in barSubscriptions) {
            val frame = series.second
            if (series !in watched || frame.isSeconds || !frame.localIntraday() ||
                barSubscriptionContracts[series] != contract || executionSymbol(series.first) != contract) continue
            val start = barStart(minute.timeMs, frame)
            if (frame != Timeframe.M1) {
                if (start in nativeClosedStarts[series].orEmpty() ||
                    confirmedHistory[series].orEmpty().binarySearch { it.timeMs.compareTo(start) } >= 0) continue
                // The last minute may arrive before the next trade, even at the session close.
                val end = minute.timeMs + Timeframe.M1.millis
                if (end == start + frame.millis || frame == Timeframe.H1 &&
                    CmeTradingCalendars.schedule(series.first)?.at(minute.timeMs)?.closeMs == end)
                    refreshClosedBar(series, start)
            }
            val result = source.bucket(frame, start, at) ?: continue
            val bar = result.candle ?: continue
            val current = history[series].orEmpty()
            if (frame == Timeframe.M1 && result.confirmed) {
                if (series.first != contract && audited(series) && series !in singleContractSeries) {
                    // An alias can paint the current contract but requires its own history
                    // route before persistence. Include it in the next batched sweep.
                    checks.enqueue(series, listOf(start))
                    scheduleCandleCacheSave(series)
                    if (checks.proof(series, start) != null) continue
                }
                if (joiningBars[series]?.fast?.start == start) previewMinute(series, null)
                val closed = nativeClosedStarts.getOrPut(series) { mutableSetOf() }
                closed.add(start)
                closed.removeAll { it < (current.firstOrNull()?.timeMs ?: start) }
                confirmHistory(series, listOf(bar))
                scheduleCandleCacheSave(series)
            } else if (!result.confirmed && series !in verifiedStreams) continue
            updateTimeHistory(series, mergeBars(current, listOf(bar)), start)
            regular.sourceChanged(series, history[series].orEmpty(), allowForming = series in verifiedStreams)
        }
        publish()
    }

    /** Serialize prefix reads per actual contract. Check the live session again after every
     * suspension. One successful repair satisfies all waiting frames, including the dated alias. */
    private suspend fun joinLocal(series: Pair<String, Timeframe>, contract: String, bootstrap: FormingBarBootstrap) {
        val (source, disk) = lock.withLock { (intraday[contract] ?: return) to basis }
        val start = bootstrap.fast.start
        val cutoff = source.liveFrom
        val opening = barStart(cutoff - 1, Timeframe.M1)
        fun active() = marketReady && series in watched && joiningBars[series] === bootstrap &&
            intraday[contract] === source && executionSymbol(series.first) == contract

        val attemptedReads = mutableSetOf<Timeframe>()
        var attemptedTicks = false
        suspend fun read(frame: Timeframe, from: Long, end: Long): List<Candle> =
            withContext(HistoryRequestContext { historyPriority(series, false) } +
                RithmicRead(ApiSource.GAP, retry = !attemptedReads.add(frame))) {
                historicalRange(contract, frame, from, end).also { check(it.cacheable) }.candles
            }

        suspend fun prefix(frame: Timeframe, from: Long, end: Long): List<Candle> {
            if (candleCacheStore == null) return emptyList()
            return verifiedPrefix(disk.read(contract to frame, now()), from, end, frame.millis)
        }

        suspend fun recoverSeconds() {
            val cached = prefix(ONE_SECOND, opening, cutoff)
            val from = opening + cached.size * 1_000L
            val dense = try {
                if (from == cutoff) cached
                else withTimeoutOrNull(2_500L) { cached + read(ONE_SECOND, from, cutoff) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            val rows = if (dense != null && dense.size.toLong() == (cutoff - opening) / 1_000L &&
                dense.indices.all { dense[it].timeMs == opening + it * 1_000L }) dense
            else {
                val (plant, spec) = lock.withLock {
                    if (!active()) return
                    (historyPlant ?: return) to (specs[contract] ?: return)
                }
                if (series.second == Timeframe.M1 && !source.firstLive.isCompleted)
                    withTimeoutOrNull(300L) { source.firstLive.await() }
                val overlap = lock.withLock {
                    if (!active()) return
                    source.recent(now()).filter { it.timeMs >= cutoff }
                }
                val witness = overlap.firstOrNull() ?: return
                val parts = withContext(HistoryRequestContext { historyPriority(series, false) } +
                    RithmicRead(ApiSource.GAP, retry = attemptedTicks)) {
                    attemptedTicks = true
                    plant.request(Rt.REQUEST_TICK_BAR_REPLAY, 15_000L) {
                        tickPrefix(spec, opening, cutoff, witness.timeMs)
                    }
                }
                tickSeconds(parts, spec, opening, cutoff, overlap) ?: return
            }
            lock.withLock {
                if (!active()) return
                source.seedSeconds(opening, cutoff, rows)
            }
            if (candleCacheStore != null && rows !== cached) disk.remember(contract, ONE_SECOND, rows, now())
        }

        suspend fun recover(fast: Boolean): Boolean = source.replay.withLock {
            val at = now()
            val split = barStart(at, Timeframe.M1)
            val missing = lock.withLock {
                if (!active() || attachLocal(series, source, at, start)) return true
                !series.second.isSeconds && source.minutesMissing(start, split)
            }
            if (missing) {
                val saved = prefix(Timeframe.M1, start, split)
                val from = start + saved.size * Timeframe.M1.millis
                val ticket = cacheRevision()
                val fresh = if (from < split && source.requestPrefix(from, at)) {
                    var covered = false
                    try {
                        read(Timeframe.M1, from, split).also { rows ->
                            covered = rows.firstOrNull()?.let { it.timeMs == from && it.sane() } == true
                        }
                    } finally { source.prefixResult(from, now(), covered) }
                } else emptyList()
                lock.withLock {
                    if (!active()) return true
                    for (minute in saved) source.close(minute, replace = false)
                    if (candleCacheStore != null) recordMinutes(contract, fresh, ticket)
                    else for (minute in fresh) source.close(minute, replace = false)
                }
            }
            val repair = lock.withLock {
                if (!active() || attachLocal(series, source, now(), start)) return true
                val needed = fast && at >= source.retrySecondsAt &&
                    (series.second.isSeconds || source.needsSeconds(at))
                if (needed) source.retrySecondsAt = at + 1_000L
                needed
            }
            if (repair) recoverSeconds()
            lock.withLock { !active() || attachLocal(series, source, now(), start) }
        }

        // A silent seconds request must not consume the remaining minute's recovery budget.
        // For M1 the subscription second is closed at cutoff. Start its replay immediately.
        val firstRead = if (series.second == Timeframe.M1) cutoff else cutoff + 1_000L
        delay((firstRead - now()).coerceAtLeast(0L))
        for (attempt in 0..3) {
            if (attempt == 3) {
                val fallbackAt = bootstrap.fallback.boundary + 1_000L
                // A busy history plant can trail all three fast reads. Give it one bounded
                // catch-up read if there is a live overlap and enough time left in this minute.
                if (series.second == Timeframe.M1 && source.firstLive.isCompleted && now() + 10_000L < fallbackAt) {
                    delay(5_000L)
                    try { if (withTimeoutOrNull(5_000L) { recover(true) } == true) return }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Keep the close fallback. */ }
                }
                // A quiet contract may first trade long after the fast attempts finished. Retry
                // once on that evidence instead of polling seconds until the next minute.
                if (!source.firstLive.isCompleted && now() < fallbackAt &&
                    withTimeoutOrNull(fallbackAt - now()) { source.firstLive.await() } != null) {
                    delay(1_000L)
                    try { if (withTimeoutOrNull(5_000L) { recover(true) } == true) return }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Fall back to completed minutes below. */ }
                }
                delay((fallbackAt - now()).coerceAtLeast(0L))
                lock.withLock { if (active()) previewMinute(series, null) }
            }
            val done = try {
                withTimeoutOrNull(5_000L) { recover(attempt < 3) } == true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { false }
            if (done || now() >= start + series.second.millis) return
            if (attempt < 2) delay(1_000L)
        }
        while (currentCoroutineContext().isActive && now() < start + series.second.millis) {
            delay(5_000L)
            try { if (recover(false)) return }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Never promote an incomplete prefix. */ }
        }
    }

    /**
     * Start collecting after a fine-bar boundary, then replay the preceding completed minutes (or
     * seconds) from this bar's start. Until the two ranges join, no partial candle is published.
     */
    private suspend fun joinCurrentBar(series: Pair<String, Timeframe>, execution: String, bootstrap: FormingBarBootstrap) {
        if (series.second.localIntraday()) {
            joinLocal(series, execution, bootstrap)
            return
        }
        suspend fun read(frame: Timeframe, start: Long, end: Long): List<Candle> {
            if (start >= end) return emptyList()
            val optionalSeconds = frame.isSeconds && !series.second.isSeconds
            val result = withContext(HistoryRequestContext { historyPriority(series, optionalSeconds) } + RithmicRead(ApiSource.GAP)) {
                historicalRange(execution, frame, start, end)
            }
            check(result.cacheable) { result.warning ?: "历史范围未确认" }
            return result.candles
        }
        suspend fun attempt(join: FormingBarJoin, fast: Boolean): Boolean {
            var expectedLast = join.boundary - join.sourceFrame.millis
            val prefix = if (fast && !series.second.isSeconds) {
                val split = maxOf(join.start, barStart(join.boundary, Timeframe.M1))
                val minutes = read(Timeframe.M1, join.start, split)
                val seconds = read(Timeframe.ofSeconds(1), split, join.boundary)
                // Some systems do not provide second history. Never treat an unsupported or
                // truncated tail as a complete minute; use the minute-boundary fallback instead.
                if (join.start < split && (minutes.firstOrNull()?.timeMs != join.start || minutes.lastOrNull()?.timeMs != split - 60_000L ||
                        minutes.zipWithNext().any { (a, b) -> b.timeMs - a.timeMs != 60_000L })) return false
                if (split < join.boundary) {
                    if (seconds.firstOrNull()?.timeMs != split || seconds.lastOrNull()?.timeMs != join.boundary - 1_000L ||
                        seconds.zipWithNext().any { (a, b) -> b.timeMs - a.timeMs != 1_000L }) return false
                    expectedLast = join.boundary - 1_000L
                }
                minutes + seconds
            } else {
                val bars = read(join.sourceFrame, join.start, join.boundary)
                if (bars.zipWithNext().any { (a, b) -> b.timeMs - a.timeMs != join.sourceFrame.millis }) return false
                bars
            }
            return lock.withLock {
                if (!marketReady || series !in watched || joiningBars[series] !== bootstrap || executionSymbol(series.first) != execution) return@withLock true
                val bars = join.finish(prefix, expectedLast) ?: return@withLock false
                val joined = bars.filterNot { it.timeMs in nativeClosedStarts[series].orEmpty() }
                updateTimeHistory(series, mergeBars(history[series].orEmpty(), joined))
                finishJoin(series)
                joiningJobs.remove(series)
                verifiedStreams.add(series)
                regular.sourceChanged(series, history[series].orEmpty())
                scheduleCandleCacheSave(series)
                publish()
                true
            }
        }
        for ((join, fast) in listOf(bootstrap.fast to true, bootstrap.fallback to false)) {
            delay((join.boundary - now()).coerceAtLeast(0L) + 1_000L)
            var attempts = 0
            while (currentCoroutineContext().isActive) {
                try {
                    val done = if (fast) withTimeoutOrNull(5_000L) { attempt(join, true) } ?: false
                        else attempt(join, false)
                    if (done) return
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* Keep the forming bar hidden and retry; never cache an unverified prefix. */ }
                if (fast && ++attempts >= 3) break
                // The next bucket can start from its first live trade without replaying this prefix.
                if (join.overflow || now() - join.start >= series.second.millis) {
                    lock.withLock {
                        if (joiningBars[series] === bootstrap) joiningJobs.remove(series)
                    }
                    return
                }
                delay(if (fast) 1_000L else 5_000L)
            }
        }
    }

    /** Ends the live bars of a series no window shows any more. */
    private fun stopWatch(series: Pair<String, Timeframe>) {
        watchJobs.remove(series)?.cancel()
        scope.launch {
            chartLock.withLock {
                // Asked for again while this waited: the new watch owns the subscription.
                if (stopped || series in watched) return@launch
                val plant = historyPlant ?: return@launch
                withContext(NonCancellable) { dropBarSubscription(plant, series) }
            }
            if (marketReady && !stopped) syncQuoteSubscriptions()
        }
    }

    private data class Seed(val rows: List<Candle>, val projectedFrom: Pair<String, Timeframe>? = null,
        val trusted: List<Candle> = rows)

    /** Disk I/O and bulk projection never hold the quote/order lock. Only an unbroken suffix
     * of confirmed basis bars can advance a checkpoint. Deep history stays at native resolution. */
    private suspend fun chartSeed(series: Pair<String, Timeframe>): Seed {
        if (candleCacheStore == null) return Seed(emptyList())
        val (symbol, frame) = series
        val at = now()
        val (charts, disk, reviews) = lock.withLock { Triple(candleCache, basis, checks) }
        restoreChecks(series)
        if (frame.composedFromMinutes()) restoreChecks(symbol to Timeframe.M1)
        val chart = if (audited(series)) lock.withLock { reviews.trusted(series) }
            else completedBars(series, charts.read(series, at), at)
        if (!frame.localIntraday()) return Seed(chart)
        val key = symbol to if (frame.isSeconds) ONE_SECOND else Timeframe.M1
        val rows = if (audited(key)) {
            if (key == series) chart else lock.withLock { reviews.trusted(key) }
        } else {
            val base = disk.read(key, at, chart.takeIf { key == series })
            val memory = lock.withLock { confirmedHistory[key].orEmpty() }
            mergeCandleHistory(base, memory, chartCacheCapacity)
        }
        val tail = projectedTail(rows, frame, at, chartCacheBars)
        val joined = joinVerifiedTail(chart, tail, frame, chartCacheCapacity)
        val trusted = if (frame.composedFromMinutes()) chart else joined
        return Seed(joined, key.takeIf { it != series && joined !== chart }, trusted)
    }

    override fun chartHistoryIssue(symbol: String, timeframe: Timeframe): ChartHistoryIssue? =
        chartIssues.value[symbol to electronicBarSource(symbol, timeframe)]

    override fun retryChartHistory(symbol: String, timeframe: Timeframe) {
        val series = symbol to electronicBarSource(symbol, timeframe)
        // Reuse the visible series and the existing replay scheduler. No change to focus or subscriptions elsewhere.
        if (!stopped && series in watched && series in chartIssues.value) startWatch(series, restart = true)
    }

    /** Called under chartLock. Only a verified subscription may start a forming candle. */
    private suspend fun subscribeLiveChart(plant: RithmicPlant, series: Pair<String, Timeframe>,
        execution: String, spec: RithmicSpec) {
        val timeframe = series.second
        syncQuoteSubscriptions()
        val joining = lock.withLock {
            if (timeframe.isDaily || series in verifiedStreams) null
            else if (series in joiningBars) joiningBars[series]
            else {
                check(execution in subscribedQuotes) { "实时成交订阅尚未就绪" }
                val at = now()
                val local = intraday[execution]?.takeIf { timeframe.localIntraday() }
                if (local != null && attachLocal(series, local, at)) null
                else FormingBarBootstrap(timeframe, at).also { bootstrap ->
                    updateTimeHistory(series, completedBars(series, history[series].orEmpty(), at))
                    joiningBars[series] = bootstrap
                    if (timeframe == Timeframe.M1 && local != null) {
                        // The first print can be the only one. Release it even if the history
                        // socket stalls and there is no further tick to trigger a repaint.
                        if (at >= local.previewAfter) previewMinute(series, local.previewAt(at))
                        else scope.launch {
                            delay((local.previewAfter - now()).coerceAtLeast(0L))
                            lock.withLock {
                                if (joiningBars[series] === bootstrap && intraday[execution] === local && marketReady)
                                    previewMinute(series, local.previewAt(now()))
                            }
                        }
                    }
                    publish()
                }
            }
        }
        withContext(NonCancellable) { addBarSubscription(plant, series, spec) }
        if (joining != null) {
            val job = lock.withLock {
                if (joiningBars[series] !== joining || joiningJobs[series]?.let { !it.isCompleted } == true) null
                else scope.launch(start = CoroutineStart.LAZY) { joinCurrentBar(series, execution, joining) }
                    .also { joiningJobs[series] = it }
            }
            job?.start()
        }
    }

    private data class ChartLoad(val cached: List<Candle>, val execution: String,
        val route: ContinuousRoute?, val spec: RithmicSpec, val plant: RithmicPlant, val generation: Long)

    private fun startWatch(series: Pair<String, Timeframe>, restart: Boolean = false) {
        if (cacheResetting) return
        val (symbol, timeframe) = series
        if (!restart && watchJobs[series]?.isActive == true) return
        watchJobs[series]?.cancel()
        watchJobs[series] = scope.launch(HistoryRequestContext { historyPriority(series, false) }) {
            var subscribed = false
            val startedGeneration = lock.withLock { marketGeneration }
            try {
                // Serialize subscription changes, not the potentially very long historical backfill.
                val target = chartLock.withLock {
                    val ready = lock.withLock {
                        if (restart) completedChartReplays.remove(series)
                        if (series in chartIssues.value) {
                            chartIssues.value -= series
                            publish()
                        }
                        val contract = barSubscriptionContracts[series]
                        marketReady && series in completedChartReplays && contract != null && contract == executionSymbol(symbol)
                    }
                    if (ready) return@launch
                    val seed = chartSeed(series)
                    val cached = lock.withLock {
                        if (cacheResetting || series !in watched || startedGeneration != marketGeneration) return@launch
                        if (!audited(series) && seed.trusted.isNotEmpty()) trustedChartCache[series] = seed.trusted
                        val verified = trustedHistory(series)
                        if (candleCacheStore != null)
                            ApiRequestLog.journal?.rithmicChartLookup(verified.isNotEmpty(), seed.projectedFrom != null)
                        // Prefer a native close over both the projected seed and a provisional in-memory bar.
                        val visible = mergeBars(seed.rows, history[series].orEmpty())
                        mergeBars(visible, verified).also { bars ->
                            if (history[series] != bars) { updateTimeHistory(series, bars); publish() }
                        }
                        if (candleCacheStore != null) verified else emptyList()
                    }
                    if (!marketReady) return@launch
                    if (symbol.startsWith("@") && lock.withLock { continuousRoutes[symbol]?.tradeSymbol == null }) {
                        if (continuousJobs[symbol]?.isActive != true) continuousJobs[symbol] = scope.launch {
                            // A previously restored dated contract may make the catalog non-empty even
                            // though this continuous product has never been searched in this login.
                            if (lock.withLock { symbol !in continuousRoutes }) searchInstruments(symbol, backgroundSpecs = true)
                            else refreshContinuous(symbol)
                        }
                        return@launch
                    }
                    val execution = lock.withLock { executionSymbol(symbol) } ?: return@launch
                    val route = lock.withLock { continuousRoutes[symbol] }
                    if (lock.withLock { execution !in specs }) hydrateSpecs(listOf(execution to ""))
                    val spec = lock.withLock { specs[execution] } ?: error("合约规格尚未加载，暂无法订阅 $symbol")
                    val plant = historyPlant ?: error("券商历史行情尚未连接")
                    if (lock.withLock { barSubscriptionContracts[series]?.let { it != execution } == true })
                        withContext(NonCancellable) { dropBarSubscription(plant, series) }
                    try {
                        subscribeLiveChart(plant, series, execution, spec)
                        subscribed = true
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        // Live quotes/updates and historical replay are distinct requests. Do not give
                        // up a working replay channel or manufacture a live prefix when updates fail.
                        lock.withLock {
                            if (!historySessionIsCurrent(plant, startedGeneration) || series !in watched ||
                                executionSymbol(symbol) != execution) return@launch
                            invalidateChartStream(series)
                            problem = "$symbol 实时 K 线订阅失败：${safeRithmicMessage(error.message.orEmpty())}"
                            publish()
                        }
                    }
                    lock.withLock {
                        if (audited(series) && series in watched && historySessionIsCurrent(plant, startedGeneration))
                            startAudits(series, startedGeneration)
                    }
                    if (subscribed && !restart) lock.withLock {
                        if (!historySessionIsCurrent(plant, startedGeneration) || series !in watched ||
                            executionSymbol(symbol) != execution) return@launch
                        val local = intraday[execution]
                        // A hot switch can display the projected viewport immediately. Verify its
                        // recent closes in the background without another deep history load.
                        if (local != null && seed.projectedFrom?.let { it in local.loaded } == true &&
                            seed.rows.size >= chartCacheBars && seed.rows.last().timeMs + timeframe.millis == barStart(now(), timeframe)) {
                            if (!timeframe.composedFromMinutes()) confirmHistory(series, cached)
                            completedChartReplays += series
                            local.loaded += series
                            scheduleCandleCacheSave(series)
                            if (timeframe.composedFromMinutes()) refreshClosedBar(series, seed.rows.last().timeMs, checkTail = true)
                            return@launch
                        }
                        if (local != null && series in local.loaded && series in verifiedStreams &&
                            reuseHistory(series, local)) {
                            completedChartReplays += series
                            if (timeframe.composedFromMinutes())
                                refreshClosedBar(series, barStart(now(), timeframe) - timeframe.millis, checkTail = true)
                            return@launch
                        }
                    }
                    ChartLoad(cached, execution, route, spec, plant, startedGeneration)
                }
                val (cached, execution, route, spec, plant, generation) = target
                if (series !in watched || !lock.withLock { historySessionIsCurrent(plant, generation) }) return@launch
                val replayStarted = now()
                val firstPage: suspend (List<Candle>, Boolean) -> Unit = { page, joined ->
                    if (series in watched) lock.withLock {
                        if (!historySessionIsCurrent(plant, generation) || executionSymbol(symbol) != execution) return@withLock
                        val current = history[series].orEmpty()
                        // An active daily bar is a broker snapshot, never a local projection.
                        // It may be displayed now, but it is not a disk checkpoint yet.
                        val closed = if (timeframe == Timeframe.D1) page else completedBars(series, page, replayStarted)
                        val through = closedThrough(symbol, timeframe, replayStarted)
                        val live = current.filter { it.timeMs > through || it.timeMs in nativeClosedStarts[series].orEmpty() }
                        val base = if (joined) mergeBars(cached, closed) else closed
                        // Keep disconnected old cache out of the visible sequence until the gap joins.
                        updateTimeHistory(series, mergeBars(base, live))
                        regular.sourceChanged(series, history[series].orEmpty(), allowForming = series in verifiedStreams)
                        publish()
                    }
                }
                val onJoined: suspend (List<Candle>) -> Unit = { page ->
                    val accepted = lock.withLock {
                        if (series !in watched || !historySessionIsCurrent(plant, generation) || executionSymbol(symbol) != execution) false
                        else {
                            val closed = completedBars(series, page, replayStarted)
                            confirmHistory(series, verifiedReplay(cached, closed).filterNot { it.timeMs in nativeClosedStarts[series].orEmpty() })
                            true
                        }
                    }
                    if (accepted) saveCandleCache(series)
                }
                val bars = if (route == null) loadBars(plant, spec.instrument.symbol, spec.exchange, spec, timeframe, cached, firstPage, cached, onJoined)
                    else continuousBars(plant, series, route, spec, cached, firstPage, cached, onJoined, generation, replayStarted)
                if (series !in watched) return@launch
                val accepted = lock.withLock {
                    if (!historySessionIsCurrent(plant, generation) || executionSymbol(symbol) != execution) return@withLock false
                    val closed = completedBars(series, bars, replayStarted)
                    val verified = verifiedReplay(cached, closed).filterNot { it.timeMs in nativeClosedStarts[series].orEmpty() }
                    confirmHistory(series, verified)
                    updateTimeHistory(series, mergeBars(history[series].orEmpty(), verified))
                    val issue = when {
                        history[series].isNullOrEmpty() && bars.isEmpty() -> ChartHistoryIssue.EMPTY
                        !subscribed -> ChartHistoryIssue.LIVE_UNAVAILABLE
                        else -> null
                    }
                    if (issue != null) chartIssues.value += series to issue
                    else if (history[series]?.isNotEmpty() == true) completedChartReplays += series
                    if (subscribed && timeframe.localIntraday() && verified.isNotEmpty() && series !in singleContractSeries) {
                        intraday[execution]?.let { local ->
                            local.loaded += series
                            if (timeframe == Timeframe.M1 && route == null)
                                verified.takeLast(60).forEach { local.close(it, replace = false) }
                        }
                    }
                    regular.sourceChanged(series, history[series].orEmpty(), allowForming = series in verifiedStreams)
                    if (checks.hasWork(series)) runReviews(series)
                    publish()
                    true
                }
                if (accepted) saveCandleCache(series)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lock.withLock {
                    if (!marketReady || marketGeneration != startedGeneration || series !in watched) return@withLock
                    if (!subscribed) invalidateChartStream(series)
                    val issue = when {
                        error is TimeoutCancellationException || (error as? RithmicRemoteException)?.code == "timeout" ->
                            ChartHistoryIssue.TIMEOUT
                        error is RithmicRemoteException && error.code == "14" -> ChartHistoryIssue.UNAVAILABLE
                        error is RithmicRemoteException && error.code == "13" -> ChartHistoryIssue.REJECTED
                        else -> ChartHistoryIssue.FAILED
                    }
                    chartIssues.value += series to issue
                    // Keep a replay error scoped to this series. Retrying it must not leave
                    // a stale error in the account status or replace another chart's notice.
                    publish()
                }
            }
        }
    }

    override fun preloadHistory(series: List<Pair<String, Timeframe>>) {
        if (stopped || candleCacheStore == null) return
        val previous = preloadTargets.value
        // Production prefetch only warms a small number of disk snapshots. Network history
        // belongs to visible charts. Explicit bulk preload remains available to other callers.
        val native = series.map { (symbol, frame) ->
            symbol to if (frame == Timeframe.D1 || frame == Timeframe.W1 || frame == RITHMIC_HALF_DAY)
                electronicBarSource(symbol, frame) else frame
        }.distinct()
        preloadTargets.value = if (onDemandHistory) native.take(4) else native
        if (onDemandHistory) {
            val targets = preloadTargets.value
            scope.launch {
                lock.withLock {
                    if (stopped || cacheResetting || targets != preloadTargets.value) return@withLock
                    preloadJob?.cancel()
                    val disk = candleCache
                    preloadJob = scope.launch {
                        for (key in targets) {
                            if (lock.withLock { key in watched || key in history }) continue
                            val rows = savedRows(key, now()).takeLast(chartCacheBars)
                            if (rows.isEmpty()) continue
                            lock.withLock {
                                if (disk === candleCache && !cacheResetting && key in preloadTargets.value &&
                                    key !in watched && key !in history) updateTimeHistory(key, rows)
                            }
                        }
                    }
                }
            }
            return
        }
        scope.launch {
            lock.withLock {
                preloadRunning.filterKeys { it !in preloadTargets.value }.values.forEach { it.cancel() }
                if (preloadTargets.value.any { it !in previous }) preloadDeepRunning.mapNotNull { preloadRunning[it] }.forEach { it.cancel() }
                if (!stopped && !cacheResetting && preloadTargets.value.isNotEmpty() && preloadJob?.isActive != true) preloadJob = scope.launch { preloadLoop() }
            }
            wakePreload()
        }
    }

    /** Two bounded background readers. Foreground chart subscriptions remain independent. */
    private suspend fun preloadLoop() = coroutineScope {
        repeat(2) { launch { preloadWorker() } }
    }

    private suspend fun preloadWorker() = supervisorScope {
        while (!stopped) {
            val targets = preloadTargets.value
            for (series in targets) {
                if (lock.withLock { series in history }) continue
                val bars = savedRows(series, now())
                lock.withLock { if (series !in history) updateTimeHistory(series, bars) }
            }
            val work = lock.withLock {
                val time = now()
                if (!marketReady) null
                else {
                    val primary = targets.firstOrNull { series ->
                        val bars = history[series]
                        series !in watched && series !in preloadRunning && bars != null &&
                            (bars.isEmpty() || bars.last().timeMs <= time - 2 * series.second.millis) && (preloadRetryAt[series] ?: 0) <= time
                    }
                    val primaryRunning = preloadRunning.keys.any { it in targets && it !in preloadDeepRunning }
                    val deep = if (primary == null && !primaryRunning) targets.firstOrNull { series ->
                        val bars = history[series].orEmpty()
                        series !in watched && series !in preloadRunning && bars.isNotEmpty() && bars.size < chartCacheBars &&
                            (series in preloadDeepPending || bars.size >= RITHMIC_RECENT_BARS) &&
                            (preloadDeepRetryAt[series] ?: 0) <= time
                    } else null
                    primary?.let { it to false } ?: deep?.let { it to true }
                }
            }
            if (work == null) {
                withTimeoutOrNull(PRELOAD_IDLE_MS) { preloadWake.receive() }
                continue
            }
            val (next, deep) = work
            val reader = async(HistoryRequestContext { historyPriority(next, true) } + RithmicRead(ApiSource.PRELOAD), start = CoroutineStart.LAZY) {
                try { preloadSeries(next, deep) }
                catch (_: TimeoutCancellationException) { null }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
            val claimed = lock.withLock {
                if (next in watched || next in preloadRunning || next !in preloadTargets.value) false
                else { preloadRunning[next] = reader; if (deep) preloadDeepRunning.add(next); true }
            }
            if (!claimed) { reader.cancel(); continue }
            try {
                reader.start()
                val wait = try { reader.await() }
                    catch (cancel: CancellationException) { if (!currentCoroutineContext().isActive) throw cancel else 0L }
                lock.withLock {
                    if (deep) preloadDeepRetryAt[next] = now() + when (wait) { null -> PRELOAD_RETRY_MS; 0L -> PRELOAD_IDLE_MS; else -> wait }
                    else when (wait) {
                        0L -> { preloadFailures.remove(next); preloadRetryAt[next] = now() + PRELOAD_IDLE_MS }
                        // A failed series lets the others go first, and waits longer each time it fails.
                        null -> {
                            val failures = (preloadFailures[next] ?: 0) + 1
                            preloadFailures[next] = failures
                            preloadRetryAt[next] = now() + PRELOAD_RETRY_MS * minOf(failures, 6)
                        }
                        else -> preloadRetryAt[next] = now() + wait
                    }
                }
            } finally {
                withContext(NonCancellable) { lock.withLock {
                    if (preloadRunning[next] === reader) preloadRunning.remove(next)
                    preloadDeepRunning.remove(next)
                } }
                wakePreload()
            }
        }
    }

    /** Reads [series] whole and caches it. Returns how long to wait before asking again; 0 once it is stored or the chart has taken it over. */
    private suspend fun preloadSeries(series: Pair<String, Timeframe>, deep: Boolean): Long {
        val (symbol, timeframe) = series
        val plant = historyPlant ?: return PRELOAD_ROUTE_RETRY_MS
        val generation = lock.withLock {
            if (!marketReady || historyPlant !== plant || stopped) return PRELOAD_ROUTE_RETRY_MS
            marketGeneration
        }
        // A continuous series waits for the front month, which the watch list resolves.
        val execution = lock.withLock { executionSymbol(symbol) } ?: return PRELOAD_ROUTE_RETRY_MS
        val route = lock.withLock { continuousRoutes[symbol] }
        if (lock.withLock { execution !in specs }) hydrateSpecs(listOf(execution to ""), quiet = true)
        val spec = lock.withLock { specs[execution] } ?: throw RithmicRemoteException("spec", "合约规格尚未加载")
        // Only the alias holds a continuous series across rolls; the dated contract alone is not cached, here as on the chart.
        restoreChecks(series)
        val disk = savedRows(series, now())
        val (cached, baseline) = lock.withLock {
            // Background periods need no retained second copy of a large disk snapshot.
            disk.ifEmpty { confirmedHistory[series].orEmpty() } to history[series].orEmpty()
        }
        val replayStarted = now()
        val onJoined: suspend (List<Candle>) -> Unit = { page ->
            val accepted = lock.withLock {
                if (series in watched || !historySessionIsCurrent(plant, generation) || history[series].orEmpty() != baseline) false
                else { confirmHistory(series, verifiedReplay(cached, completedBars(series, page, replayStarted))); true }
            }
            if (accepted) saveCandleCache(series)
        }
        val target = if (deep) chartCacheBars else minOf(chartCacheBars, RITHMIC_RECENT_BARS)
        val bars = if (route == null) loadBars(plant, spec.instrument.symbol, spec.exchange, spec, timeframe, cached, trustedCache = cached, onJoined = onJoined, targetBars = target, chart = series)
            else loadBars(plant, route.productCode, route.exchange, spec, timeframe, cached, trustedCache = cached, onJoined = onJoined, targetBars = target, chart = series)
        if (bars.isEmpty()) return PRELOAD_EMPTY_RETRY_MS
        // Opened or changed meanwhile: the foreground chart owns its own load.
        var count = 0
        val stored = lock.withLock {
            (series !in watched && historySessionIsCurrent(plant, generation) && history[series].orEmpty() == baseline).also { accepted ->
                if (accepted) {
                    val closed = completedBars(series, bars, replayStarted)
                    val verified = verifiedReplay(cached, closed)
                    confirmHistory(series, verified)
                    val merged = mergeBars(cached, verified)
                    count = merged.size
                    updateTimeHistory(series, merged)
                    if (!deep && count >= target && count < chartCacheBars) preloadDeepPending.add(series)
                    if (deep && count >= chartCacheBars) preloadDeepPending.remove(series)
                }
            }
        }
        if (stored) {
            lock.withLock { if (audited(series)) runReviews(series) }
            saveCandleCache(series)
        }
        return when {
            !stored -> 0
            count < chartCacheBars || bars.lastOrNull()?.timeMs == cached.lastOrNull()?.timeMs -> PRELOAD_EMPTY_RETRY_MS
            else -> maxOf(60_000L, timeframe.millis)
        }
    }

    /** chartLock serializes physical subscriptions. Logical owners may include aliases and multiple periods. */
    private suspend fun addBarSubscription(plant: RithmicPlant, series: Pair<String, Timeframe>, spec: RithmicSpec) {
        lock.withLock { barSubscriptions.filter { it !in watched } }.forEach { dropBarSubscription(plant, it) }
        val feed = spec.instrument.symbol to series.second.closeSource()
        val subscribe = lock.withLock {
            barSubscriptions.add(series)
            barSubscriptionContracts[series] = feed.first
            nativeFeeds.add(feed)
        }
        if (!subscribe) return
        try { plant.request(Rt.REQUEST_TIME_BAR_UPDATE) { timeBar(spec, feed.second, RithmicEnums.REQUEST_SUBSCRIBE) } }
        catch (error: Exception) {
            lock.withLock {
                nativeFeeds.remove(feed)
                barSubscriptions.remove(series)
                barSubscriptionContracts.remove(series)
            }
            throw error
        }
    }

    private suspend fun dropBarSubscription(plant: RithmicPlant, series: Pair<String, Timeframe>) {
        val frame = series.second.closeSource()
        val old = lock.withLock {
            invalidateChartStream(series)
            if (!barSubscriptions.remove(series)) return@withLock null
            val contract = barSubscriptionContracts.remove(series) ?: return@withLock null
            if (watched.any { it.second.closeSource() == frame && executionSymbol(it.first) == contract } ||
                !nativeFeeds.remove(contract to frame)) return@withLock null
            specs[contract]
        } ?: return
        runCatching { withTimeoutOrNull(5_000) { plant.request(Rt.REQUEST_TIME_BAR_UPDATE) { timeBar(old, frame, RithmicEnums.REQUEST_UNSUBSCRIBE) } } }
    }

    private fun ProtoWriter.timeBar(spec: RithmicSpec, timeframe: Timeframe, request: Int) {
        string(Rf.SYMBOL, spec.instrument.symbol); string(Rf.EXCHANGE, spec.exchange); int32(Rf.REQUEST, request)
        int32(Rf.BAR_TYPE, barType(timeframe)); int32(Rf.BAR_PERIOD, barPeriod(timeframe))
    }

    /**
     * The server keeps no bars for expired months, so only the bare product code, its front-month alias, has history across rolls.
     * Without an alias (Rithmic Test has none) the chart falls back to the dated contract and says so.
     */
    private suspend fun continuousBars(plant: RithmicPlant, series: Pair<String, Timeframe>, route: ContinuousRoute, spec: RithmicSpec, cached: List<Candle>,
        onFirstPage: suspend (List<Candle>, Boolean) -> Unit, trustedCache: List<Candle>,
        onJoined: suspend (List<Candle>) -> Unit, generation: Long, asOf: Long): List<Candle> {
        if (lock.withLock { series !in singleContractSeries }) {
            val stitched = loadBars(plant, route.productCode, route.exchange, spec, series.second, cached, onFirstPage, trustedCache, onJoined, chart = series)
            if (stitched.isNotEmpty() || cached.isNotEmpty()) return stitched
        }
        // An empty/unavailable alias does not prove that the month has data. Mark it only
        // when displaying its first closed bar, before any dated history can be checkpointed.
        val datedPage: suspend (List<Candle>, Boolean) -> Unit = { page, joined ->
            val through = closedThrough(series.first, series.second, asOf)
            if (page.any { it.timeMs <= through }) lock.withLock {
                if (series in watched && historySessionIsCurrent(plant, generation) &&
                    executionSymbol(series.first) == spec.instrument.symbol && singleContractSeries.add(series)) {
                    problem = "服务器没有 ${series.first} 的连续历史，图表只显示 ${spec.instrument.symbol}"
                }
            }
            onFirstPage(page, joined)
        }
        return loadBars(plant, spec.instrument.symbol, spec.exchange, spec, series.second, cached, datedPage, trustedCache, onJoined, chart = null)
    }

    /** Read bounded windows newest first on every platform, showing the first verified page early. */
    private suspend fun loadBars(plant: RithmicPlant, symbol: String, exchange: String, spec: RithmicSpec,
        timeframe: Timeframe, cached: List<Candle>, onFirstPage: suspend (List<Candle>, Boolean) -> Unit = { _, _ -> },
        trustedCache: List<Candle> = emptyList(), onJoined: suspend (List<Candle>) -> Unit = {},
        targetBars: Int = chartCacheBars, chart: Pair<String, Timeframe>? = symbol to timeframe): List<Candle> {
        val generation = lock.withLock {
            check(marketReady && historyPlant === plant && !stopped) { "券商历史行情尚未连接" }
            marketGeneration
        }
        val span = timeframe.millis
        val asOf = now()
        // In a published break, start the first intraday window at the most recent actual
        // segment close. The break may split a single trading date. Never skip a newer cache
        // anchor, or infer a closure from a missing calendar or a silent quote.
        val calendar = CmeTradingCalendars.schedule(spec.instrument.symbol)
        val through = closedThrough(spec.instrument.symbol, timeframe, asOf)
        val end = if (timeframe == Timeframe.D1) calendar.dailyReplayEnd(asOf)
        else calendar?.takeIf { !timeframe.isDaily && it.closed(asOf) == true }?.dayAtOrBefore(asOf)?.intervals
            ?.lastOrNull { it.closeMs <= asOf }?.closeMs
            ?.takeIf { it > (cached.lastOrNull()?.timeMs ?: 0L) } ?: asOf
        val defaultFloor = (end - span * (chartCacheBars * 4L - 1)).coerceAtLeast(0L)
        // A stale cache can be older than four chart-widths, especially across a holiday.
        val floor = cached.lastOrNull()?.timeMs?.let { minOf(defaultFloor, it) } ?: defaultFloor
        val window = span * 899
        val projected = timeframe.composedFromMinutes()
        val (checked, outstanding) = if (projected && chart != null && cached.isNotEmpty())
            lock.withLock {
                val verified = checks.matching(chart, cached)
                val good = verified.mapTo(mutableSetOf()) { it.timeMs }
                // A scheduled revalidation does not need a second overlapping foreground request.
                verified to checks.pending(chart).filterNot { it in good }
            } else emptyList<Candle>() to emptyList<Long>()
        val earliestHole = outstanding.firstOrNull()
        var until = end
        val bars = mutableListOf<Candle>()
        val receivedTimes = mutableSetOf<Long>()
        val completedTimes = mutableSetOf<Long>()
        var pages = 0
        var delivered = false
        var overlapsCache = cached.isEmpty()
        val cachedTimes = cached.mapTo(mutableSetOf()) { it.timeMs }
        val trustedTimes = trustedCache.mapTo(mutableSetOf()) { it.timeMs }
        var skippedTrustedCache = false
        var previousWindowWasEmpty = false
        val maxPages = (((end - floor) / window + 3).coerceAtMost(1_000L)).toInt()
        var holdsBackfill = false
        try {
            while (until > floor && pages++ < maxPages) {
                val recentMissing = RITHMIC_RECENT_BARS - completedTimes.size
                val needsOlderHistory = recentMissing <= 0 || cached.isNotEmpty() && overlapsCache
                if (needsOlderHistory && !holdsBackfill) {
                    chartBackfillLock.lock()
                    holdsBackfill = true
                }
                val requestedPageBars = when {
                    pages == 1 -> RITHMIC_FIRST_PAGE_BARS
                    !overlapsCache && recentMissing > 0 || cached.isEmpty() && recentMissing > 0 ->
                        if (previousWindowWasEmpty) 899 else minOf(899, recentMissing)
                    else -> 899
                }
                val remaining = (automaticHistoryLimit - completedTimes.size).coerceAtLeast(1)
                val pageBars = minOf(requestedPageBars, remaining)
                val cutoff = (until - minOf(window, span * pageBars)).coerceAtLeast(floor)
                val requestedFrom = if (timeframe == Timeframe.H1 && pages == 1 && chart != null &&
                    electronicSources[chart.first to Timeframe.D1] == chart)
                    calendarPageStart(calendar, cutoff, until).coerceAtLeast(maxOf(floor, until - minOf(window, span * remaining)))
                else cutoff
                val cacheAnchor = trustedCache.lastOrNull()?.timeMs ?: cached.lastOrNull()?.timeMs
                // An older client may already have cached a partial projection just before the
                // latest candle. Recheck up to one hour in the same incremental request.
                val from = if (!overlapsCache && cacheAnchor != null) {
                    val overlap = if (timeframe.composedFromMinutes() || timeframe == Timeframe.M1 && candleCacheStore != null)
                        minOf(earliestHole ?: Long.MAX_VALUE, maxOf(cached.first().timeMs, cacheAnchor - Timeframe.H1.millis + span)) else cacheAnchor
                    maxOf(requestedFrom, overlap)
                } else requestedFrom
                if (from >= until) break
                val requestContext = if (!overlapsCache && currentCoroutineContext()[RithmicRead] == null)
                    RithmicRead(ApiSource.GAP) else kotlin.coroutines.EmptyCoroutineContext
                // Checked closes are already part of the connected cache. Do not ask the server
                // for them again, even if there are unchecked rows on both sides.
                val known = checked.filter { it.timeMs in from until until }
                val windows = if (known.isEmpty()) listOf(CandleHistorySpan(from, until))
                    else uncheckedWindows(from, minOf(until, barStart(asOf, timeframe)), timeframe, known, outstanding)
                val ticket = cacheRevision()
                val received = known.toMutableList()
                var missingSymbol = false
                for (part in windows) {
                    val reply = withContext(requestContext) { plant.request(Rt.REQUEST_TIME_BAR_REPLAY, 60_000) {
                        string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange)
                        int32(Rf.BAR_TYPE, barType(timeframe)); int32(Rf.BAR_PERIOD, barPeriod(timeframe))
                        if (timeframe.isDaily) {
                            int32(Rf.START_INDEX, yyyymmdd(part.start)); int32(Rf.FINISH_INDEX, yyyymmdd(part.end - 1))
                        } else if (known.isNotEmpty()) {
                            // Rithmic uses inclusive close markers in seconds.
                            int32(Rf.START_INDEX, (part.start / 1_000 + 1).toInt())
                            val finish = minOf(barStart(asOf, timeframe), ((part.end + span - 1) / span) * span)
                            int32(Rf.FINISH_INDEX, (finish / 1_000).toInt())
                        } else {
                            int32(Rf.START_INDEX, (part.start / 1_000).toInt())
                            val finish = if (end < asOf) minOf(part.end + span, asOf) else part.end + span
                            int32(Rf.FINISH_INDEX, (finish / 1_000).toInt())
                        }
                        int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
                    } }
                    if (chart != null && audited(chart))
                        checkHistoryIdentity(reply, symbol, spec.instrument.symbol, exchange, timeframe)
                    val page = if (timeframe == Timeframe.D1) {
                        dailyPage(reply, spec, plant, symbol, exchange, part, through, requestContext)
                    } else timeBarReplay(reply, spec, timeframe)
                    val rows = page.filter { it.timeMs in part.start until part.end }
                    check(rows.groupBy { it.timeMs }.values.none { group -> group.any { it != group.first() } }) {
                        "历史 K 线存在同一时间的冲突记录"
                    }
                    received.addAll(rows.distinctBy { it.timeMs })
                    missingSymbol = reply.lastOrNull()?.let {
                        it.rpCode().firstOrNull() == "7" && it.failureMessage().contains("reference data not available", ignoreCase = true)
                    } == true
                    if (missingSymbol) break
                }
                lock.withLock {
                    check(historySessionIsCurrent(plant, generation)) { "行情连接已变化，历史数据需要重新补取" }
                    if (chart != null && audited(chart)) {
                        check(executionSymbol(chart.first) == spec.instrument.symbol) { "历史行情合约已切换，请重新补取" }
                    }
                    if (chart != null && audited(chart) && timeframe == Timeframe.M1) {
                        checks.pages.bind(chart.first, exchange)
                        recordMinutes(chart.first, received.filter { it.timeMs <= through }, ticket, show = false)
                    }
                    if (projected && chart != null && audited(chart)) {
                        val candidates = received.drop(known.size).filter { it.timeMs <= through && it.timeMs % span == 0L }
                        // The last network page can overshoot the requested automatic chart depth.
                        // A disconnected gap must still be checked all the way to its older anchor.
                        val fresh = if (overlapsCache) {
                            val room = (targetBars - (cachedTimes + completedTimes).size).coerceAtLeast(0)
                            candidates.sortedBy { it.timeMs }.takeLast(room)
                        } else candidates
                        // Hold completed history in RAM only until its independent one-minute request.
                        // The last two closes always get a fresh replay after the broker settlement delay.
                        checks.offer(chart, fresh.filter { it.timeMs <= through - span * 2 }, generation)
                        checks.enqueue(chart, fresh.map { it.timeMs })
                        if (chart in watched) runReviews(chart)
                        scheduleCandleCacheSave(chart)
                    }
                }
                val previousCount = completedTimes.size
                bars.addAll(received)
                previousWindowWasEmpty = received.isEmpty()
                received.forEach { bar ->
                    receivedTimes.add(bar.timeMs)
                    if (bar.timeMs <= through) completedTimes.add(bar.timeMs)
                }
                // Rithmic explicitly reports an unavailable symbol this way (unlike a normal
                // empty time window). Stop probing it so continuous charts can try their dated month.
                if (received.isEmpty() && missingSymbol) break
                val joinedBefore = overlapsCache
                if (!overlapsCache && received.any { it.timeMs in cachedTimes }) overlapsCache = true
                if (!overlapsCache && trustedCache.isNotEmpty() && from <= trustedCache.last().timeMs) {
                    // Every bounded window between this trusted bar and now has completed, even if the
                    // last window is empty because the market closed early. Reuse the verified anchor.
                    val anchor = trustedCache.last()
                    bars.add(anchor)
                    receivedTimes.add(anchor.timeMs)
                    overlapsCache = true
                }
                // Show recent completed pages immediately, even when a long gap has not yet reached the cache.
                // A later page publishes the joined history, but no partial replay becomes a checkpoint.
                if ((received.isNotEmpty() || !joinedBefore && overlapsCache) &&
                    (!delivered || previousCount < RITHMIC_RECENT_BARS || !joinedBefore && overlapsCache)) {
                    delivered = true
                    val ordered = bars.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                    val visible = if (!overlapsCache || cached.isEmpty())
                        ordered.filter { it.timeMs <= through }.takeLast(RITHMIC_RECENT_BARS) + ordered.filter { it.timeMs > through }
                    else ordered
                    onFirstPage(visible, overlapsCache)
                }
                if (!joinedBefore && overlapsCache && trustedCache.isNotEmpty() && receivedTimes.any { it in trustedTimes }) {
                    // The recent gap is fully covered. Commit it now; unrelated older backfill can continue.
                    onJoined(bars.associateBy { it.timeMs }.values.sortedBy { it.timeMs })
                }
                val freshCount = receivedTimes.size
                if (overlapsCache && (completedTimes.size >= targetBars || (cachedTimes + completedTimes).size >= targetBars)) break
                if (!overlapsCache && completedTimes.size >= automaticHistoryLimit) {
                    val visible = bars.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs).takeLast(automaticHistoryLimit + 1)
                    onFirstPage(visible, false)
                    break
                }
                check(overlapsCache || freshCount < chartCacheCapacity) { "历史缺口超过当前缓存容量，请增大缓存后重试" }
                // Disk cache is one verified contiguous span. Once the replay touches it, jump
                // straight to its older edge instead of downloading that entire span again.
                val touchesTrusted = !skippedTrustedCache && received.any { it.timeMs in trustedTimes }
                if (touchesTrusted) skippedTrustedCache = true
                until = if (touchesTrusted) minOf(from, trustedCache.first().timeMs) else from
            }
        } finally {
            if (holdsBackfill) chartBackfillLock.unlock()
        }
        val result = bars.associateBy { it.timeMs }.values.sortedBy { it.timeMs }
            .takeLast(if (cached.isEmpty()) targetBars + 1 else chartCacheCapacity)
        check(overlapsCache) { "历史未与已有缓存接续，请稍后重试" }
        return result
    }

    /** One incomplete daily record must not cost the whole chart. An active day can
     * wait for its own live update. For a damaged close, ask for that exact marker
     * once. Neither a rejection nor an unresolved hole is a valid cache checkpoint. */
    private suspend fun dailyPage(reply: List<ProtoMessage>, spec: RithmicSpec, plant: RithmicPlant,
        symbol: String, exchange: String, part: CandleHistorySpan, through: Long,
        context: kotlin.coroutines.CoroutineContext, onRepair: () -> Unit = {}): List<Candle> {
        val invalid = mutableSetOf<Long>()
        val rows = timeBarReplay(reply, spec, Timeframe.D1, invalid)
        if (invalid.isEmpty()) return rows
        val missing = invalid.filter { it in part.start until part.end && it <= through } - rows.map { it.timeMs }.toSet()
        if (missing.isEmpty()) return rows
        val day = checkNotNull(missing.singleOrNull()) { "券商返回不完整的历史 K 线，请稍后重试" }
        val marker = yyyymmdd(day)
        onRepair()
        val repair = withContext(context + RithmicRead(ApiSource.GAP, retry = true)) {
            plant.request(Rt.REQUEST_TIME_BAR_REPLAY, 5_000) {
                string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange)
                int32(Rf.BAR_TYPE, RithmicEnums.BAR_DAILY); int32(Rf.BAR_PERIOD, 1)
                int32(Rf.START_INDEX, marker); int32(Rf.FINISH_INDEX, marker)
                int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
            }
        }
        val corrected = timeBarReplay(repair, spec, Timeframe.D1).lastOrNull { it.timeMs == day }
        return rows + checkNotNull(corrected) { "券商返回不完整的历史 K 线，请稍后重试" }
    }

    /** A malformed historical row is not evidence of an empty trading interval. */
    private fun timeBarReplay(reply: List<ProtoMessage>, spec: RithmicSpec, timeframe: Timeframe,
        invalidDays: MutableSet<Long>? = null): List<Candle> =
        reply.mapNotNull { message ->
            val hasBar = message.long(Rf.BAR_MARKER) != null ||
                listOf(Rf.OPEN_PRICE, Rf.HIGH_PRICE, Rf.LOW_PRICE, Rf.CLOSE_PRICE).any { message.double(it) != null }
            if (!hasBar) return@mapNotNull null
            candleFrom(message, spec, timeframe)?.let { return@mapNotNull it }
            if (timeframe == Timeframe.D1) {
                val marker = message.long(Rf.BAR_MARKER)?.let { barOpenTimeMs(it, timeframe) }
                if (marker != null) {
                    if ((message.long(Rf.BAR_VOLUME) ?: 0L) == 0L &&
                        listOf(Rf.OPEN_PRICE, Rf.HIGH_PRICE, Rf.LOW_PRICE, Rf.CLOSE_PRICE).all { (message.double(it) ?: 0.0) == 0.0 } &&
                        CmeTradingCalendars.schedule(spec.instrument.symbol).noTradeDate(marker)) return@mapNotNull null
                    if (invalidDays != null) {
                        invalidDays.add(marker)
                        return@mapNotNull null
                    }
                }
            }
            error("券商返回不完整的历史 K 线，请稍后重试")
        }

    private fun candleFrom(bar: ProtoMessage, spec: RithmicSpec, timeframe: Timeframe): Candle? {
        val marker = bar.long(Rf.BAR_MARKER) ?: return null
        val open = barOpenTimeMs(marker, timeframe) ?: return null
        // An early close may carry the actual closing second instead of the nominal
        // close of the hour. Keep the same H1 key as the live minutes it replaces.
        val time = if (timeframe == Timeframe.H1 && open % timeframe.millis != 0L &&
            CmeTradingCalendars.schedule(spec.instrument.symbol)?.at(marker * 1_000L - 1)?.closeMs == marker * 1_000L)
            barStart(marker * 1_000L - 1, timeframe) else open
        val o = bar.double(Rf.OPEN_PRICE)?.let(spec.scale::units) ?: return null
        val h = bar.double(Rf.HIGH_PRICE)?.let(spec.scale::units) ?: return null
        val l = bar.double(Rf.LOW_PRICE)?.let(spec.scale::units) ?: return null
        val c = bar.double(Rf.CLOSE_PRICE)?.let(spec.scale::units) ?: return null
        if (l <= 0 || h < maxOf(o, c) || l > minOf(o, c)) return null
        return Candle(time, o, h, l, c, bar.long(Rf.BAR_VOLUME)?.takeIf { it >= 0 })
    }

    private fun mergeBars(previous: List<Candle>, incoming: List<Candle>): List<Candle> =
        (previous + incoming).associateBy(Candle::timeMs).values.sortedBy(Candle::timeMs).takeLast(chartCacheBars)

    private fun mergeConfirmedBars(previous: List<Candle>, incoming: List<Candle>): List<Candle> =
        (previous + incoming).associateBy(Candle::timeMs).values.sortedBy(Candle::timeMs).takeLast(chartCacheCapacity)

    private fun verifiedReplay(trusted: List<Candle>, closed: List<Candle>): List<Candle> {
        val times = trusted.mapTo(mutableSetOf()) { it.timeMs }
        val merged = if (closed.any { it.timeMs in times }) mergeConfirmedBars(trusted, closed) else closed
        val anchor = trusted.lastOrNull()?.timeMs
        val largeGap = anchor != null && closed.count { it.timeMs > anchor } > chartCacheBars
        // Corrections older than the visible chart must survive the save as well.
        val deepRepair = merged.size > chartCacheBars && closed.isNotEmpty() && trusted.isNotEmpty() &&
            closed.first().timeMs < merged[merged.size - chartCacheBars].timeMs && trusted.size >= chartCacheBars
        return if (largeGap || deepRepair) merged else merged.takeLast(chartCacheBars)
    }

    /** Caller holds the lock. Trades extend the forming bar until the server's own bar replaces it. */
    private fun applyTrade(series: Pair<String, Timeframe>, trade: MarketTrade, local: RithmicIntraday?): Boolean {
        val frame = series.second
        val start = barStart(trade.timeMs, frame)
        if (start in nativeClosedStarts[series].orEmpty()) return false
        val bootstrap = joiningBars[series]
        if (bootstrap != null) {
            if (start < bootstrap.fast.boundary) {
                if (frame == Timeframe.M1) previewMinute(series, local?.previewAt(now()))
                if (!frame.localIntraday()) bootstrap.trade(trade.timeMs, trade.price, trade.size)
                return false
            }
            // This bucket was subscribed from the start, even if recovery of the previous one failed.
            finishJoin(series)
            joiningJobs.remove(series)?.cancel()
            verifiedStreams.add(series)
        }
        val bars = history[series].orEmpty()
        val last = bars.lastOrNull()
        if (last != null && last.timeMs > start) return false
        val bar = if (frame.localIntraday()) {
            if (local == null || !frame.isSeconds && local.isClosed(barStart(trade.timeMs, Timeframe.M1))) return false
            local.forming(frame, trade.timeMs) ?: return false
        } else {
            val p = trade.price
            val print = Candle(start, p, p, p, p, trade.size)
            if (last?.timeMs == start) last.addLater(print) else print
        }
        val next = if (last?.timeMs == start) bars.dropLast(1) + bar else bars + bar
        updateTimeHistory(series, next.takeLast(chartCacheBars), start)
        val previousStart = start - frame.millis
        if (last?.timeMs != start && (last?.timeMs == previousStart || bootstrap?.fast?.start == previousStart))
            refreshClosedBar(series, previousStart)
        regular.sourceChanged(series, history[series].orEmpty())
        return true
    }

    private val cacheSaveJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val closedReplayJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    /** Verify a live close, or the recently projected part of a chart after a period switch. */
    private fun refreshClosedBar(series: Pair<String, Timeframe>, start: Long, checkTail: Boolean = false) {
        if (cacheResetting || !checkTail && start in nativeClosedStarts[series].orEmpty()) return
        val frame = series.second
        if (frame == Timeframe.M1 && audited(series) && series !in singleContractSeries) {
            if (checks.proof(series, start) != null) return
            checks.enqueue(series, listOf(start))
            scheduleCandleCacheSave(series)
            runReviews(series)
            return
        }
        if (frame.composedFromMinutes()) {
            val current = history[series].orEmpty()
            val known = checks.matching(series, current).mapTo(mutableSetOf()) { it.timeMs }
            val expected = if (checkTail) current.map { it.timeMs }.filter { it <= start } else listOf(start)
            checks.enqueue(series, expected.filterNot { it in known || it in nativeClosedStarts[series].orEmpty() })
            if (checks.hasWork(series)) scheduleCandleCacheSave(series)
            runReviews(series)
            return
        }
        val previous = closedReplayJobs[series]
        if (frame.isSeconds && previous?.isActive == true) return
        val contract = executionSymbol(series.first) ?: return
        val plant = historyPlant ?: return
        val generation = marketGeneration
        val from = if (frame.isSeconds) start else (start - frame.millis).coerceAtLeast(0L)
        fun pending() = series in watched && historySessionIsCurrent(plant, generation) &&
            executionSymbol(series.first) == contract && start !in nativeClosedStarts[series].orEmpty()
        previous?.cancel()
        closedReplayJobs[series] = scope.launch {
            val delays = if (frame.isSeconds) CLOSED_MINUTE_RETRY_DELAYS_MS.take(1) else CLOSED_MINUTE_RETRY_DELAYS_MS
            for ((attempt, wait) in delays.withIndex()) {
                delay(wait)
                if (!lock.withLock { pending() }) return@launch
                val ticket = cacheRevision()
                val target = if (frame == Timeframe.M1 && audited(series) && series !in singleContractSeries) series.first else contract
                val result = readReview(series, target, CandleHistorySpan(from, start + frame.millis), false, attempt) ?: continue
                val bar = result.singleOrNull { it.timeMs == start } ?: continue
                lock.withLock {
                    if (!pending() || start > closedThrough(series.first, frame, now())) return@launch
                    if (frame == Timeframe.M1 && audited(series)) recordMinutes(target, listOf(bar), ticket)
                    else if (frame == Timeframe.M1) acceptMinute(contract, bar)
                    else installReviews(series, listOf(bar))
                }
                saveCandleCache(series)
                return@launch
            }
        }
    }

    /** Manual review bypasses matching proofs, without resetting other periods or the active stream. */
    fun reviewChart(symbol: String, frame: Timeframe, from: Long, until: Long) {
        if (frame != Timeframe.M1 && !frame.composedFromMinutes()) return
        val series = symbol to frame
        scope.launch {
            lock.withLock {
                if (!marketReady || cacheResetting || series !in watched) return@withLock
                val through = closedThrough(symbol, frame, now())
                val times = history[series].orEmpty().map { it.timeMs }.filter { it in from until until && it <= through }
                checks.forgetOffered(series, times)
                checks.enqueue(series, times)
                runReviews(series)
            }
            saveCandleCache(series)
        }
    }

    private val minuteBatch = RithmicMinuteBatch()

    private suspend fun minuteReview(source: String, span: CandleHistorySpan, attempt: Int,
                                     generation: Long, reviews: RithmicCloseChecks): MinuteReply? =
        minuteBatch.read(source, generation, reviews, attempt, span) { window ->
            if (!lock.withLock { generation == marketGeneration && checks === reviews && !cacheResetting }) null
            else readReview(source to Timeframe.M1, source, window, true, attempt)
        }

    private suspend fun readReview(series: Pair<String, Timeframe>, source: String, span: CandleHistorySpan,
                                   exact: Boolean, attempt: Int): List<Candle>? = try {
        withTimeoutOrNull(5_000L) {
            withContext(HistoryRequestContext { historyPriority(series, false) } +
                RithmicRead(ApiSource.GAP, retry = attempt > 0)) {
                val result = readTimeRange(source, series.second, span.start, span.end, exact)
                result.candles.takeIf { result.cacheable }
            }
        }
    } catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { null }

    /** Caller holds lock. Install the whole OHLCV tuple. Never replace a newer live bucket. */
    private fun installReviews(series: Pair<String, Timeframe>, rows: List<Candle>) {
        val current = history[series].orEmpty()
        if (series.second.composedFromMinutes()) {
            val starts = nativeClosedStarts.getOrPut(series) { mutableSetOf() }
            starts.addAll(rows.map { it.timeMs })
            starts.removeAll { it < (current.firstOrNull()?.timeMs ?: rows.first().timeMs) }
        }
        val updated = mergeBars(current, rows)
        // Include earlier successful replies after the missing middle is repaired.
        // Only the exact confirmed values can enter the durable checkpoint.
        confirmHistory(series, rows)
        updateTimeHistory(series, updated, rows.singleOrNull()?.timeMs)
        regular.sourceChanged(series, history[series].orEmpty(), allowForming = series in verifiedStreams)
        publish()
    }

    private val minuteSweep = mutableMapOf<String, Long>()
    private val deepSweep = mutableMapOf<String, Long>()
    private val sweepSession = mutableMapOf<String, Long>()

    /** Only visible symbols drive periodic work. Check recent M1 in one request
     * across charts. On a break or after 30 minutes, also revisit older holes. */
    private fun sweepMinutes(symbol: String, at: Long) {
        if (at - (minuteSweep[symbol] ?: 0L) < 300_000L) return
        minuteSweep[symbol] = at
        val key = symbol to Timeframe.M1
        val calendar = CmeTradingCalendars.schedule(symbol)
        val end = barStart(at - 3_000, Timeframe.M1)
        val day = calendar?.dayAtOrBefore(at)
        val inBreak = calendar?.closed(at) == true
        val lastClose = day?.intervals?.lastOrNull { it.closeMs <= at }?.closeMs
        val closing = inBreak && lastClose != null && sweepSession[symbol] != lastClose
        if (closing) sweepSession[symbol] = lastClose
        val deep = closing || at - (deepSweep[symbol] ?: at) >= 1_800_000L
        if (deep) deepSweep[symbol] = at
        if (inBreak && !closing && !deep) return
        val until = if (closing) lastClose else end
        val lower = if (closing) day.start else until - 60 * 60_000L
        val known = checks.trusted(key).filter { it.timeMs in lower until until }
        if (known.isNotEmpty()) {
            val times = mutableSetOf<Long>()
            if (!inBreak || closing) times.addAll(known.takeLast(10).map { it.timeMs })
            if (deep) {
                val present = known.mapTo(mutableSetOf()) { it.timeMs }
                for (t in known.first().timeMs until until step 60_000L) {
                    if (t !in present && calendar?.closed(t) != true) times.add(t)
                }
            }
            checks.enqueue(key, times)
        }
        if (checks.hasWork(key)) runReviews(key)
    }

    /** A reconnect also verifies the overlap before the interrupted segment. */
    private fun startAudits(series: ReviewKey, generation: Long) {
        val (symbol, frame) = series
        val first = auditGeneration.put(series, generation) != generation
        val previous = interrupted.remove(series).orEmpty()
        if (previous.isNotEmpty()) checks.enqueue(series, previous)
        fun enqueueTail(count: Int) {
            val t = now()
            val through = closedThrough(symbol, frame, t)
            val rows = history[series].orEmpty().filter { it.timeMs <= through }
            checks.enqueue(series, rows.takeLast(count).map { it.timeMs })
            lastAudit[series] = t
            if (checks.hasWork(series)) {
                scheduleCandleCacheSave(series)
                runReviews(series)
            }
        }
        deepSweep.getOrPut(symbol) { now() }
        if (first || previous.isNotEmpty() || now() - (lastAudit[series] ?: 0L) >= 15_000L)
            enqueueTail(if (frame == Timeframe.M1) { if (first) 60 else 5 } else if (first) 12 else 3)
        else if (checks.hasWork(series)) runReviews(series)
        if (auditTimers[series]?.isActive == true) return
        auditTimers[series] = scope.launch {
            var cycles = 0
            while (isActive) {
                delay(5 * 60_000L)
                lock.withLock {
                    if (generation != marketGeneration || series !in watched || stopped || !marketReady || cacheResetting)
                        return@launch
                    sweepMinutes(symbol, now())
                    if (++cycles % 3 == 0 && frame != Timeframe.M1) enqueueTail(3)
                }
            }
        }
    }

    /** A one-minute stream from the concrete contract cannot certify an alias spanning a roll.
     * Pair two history requests with identical symbol routing, session and cutoff. */
    private suspend fun auditWindow(
        series: ReviewKey, source: String, span: CandleHistorySpan, attempt: Int,
        reviews: RithmicCloseChecks, generation: Long,
    ): Pair<List<CheckedClose>, List<Long>>? {
        val at = now()
        val frame = series.second
        val through = closedThrough(series.first, frame, at)
        val ticket = cacheRevision()
        val initial = lock.withLock {
            if (reviews !== checks || marketGeneration != generation) return null
            reviews.takeOffered(series, span, generation)
        }
        val native = (initial ?: readReview(series, source, span, true, attempt))?.filter {
            it.timeMs <= through && it.timeMs in span.start until span.end && it.timeMs % frame.millis == 0L
        } ?: return null
        if (native.isEmpty()) return null
        val finish = minOf(span.end, at)
        if (finish <= span.start) return null
        // Reuse only complete official minute closes for the very latest dated contract.
        // Older history, retries, aliases, startup and manual rechecks need an independent fresh page.
        val recent = if (attempt == 0 && !source.startsWith("@") && span.end - span.start == frame.millis &&
            at - span.end in 0..15_000L) lock.withLock {
            val local = intraday[source] ?: return@withLock null
            val minutes = (span.start until finish step 60_000L).mapNotNull { t ->
                local.officialMinute(t)?.takeIf { reviews.proof(source to Timeframe.M1, t)?.native == it }
            }
            minutes.takeIf { it.size * 60_000L == finish - span.start }
        } else null
        val reply = if (recent == null) minuteReview(source,
            CandleHistorySpan(span.start, finish), attempt, generation, reviews) ?: return null else null
        val dependency = reply?.revision ?: ticket
        val minutes = (recent ?: reply!!.rows).associateBy { it.timeMs }
        val good = mutableListOf<CheckedClose>()
        val bad = mutableListOf<Long>()
        for (bar in native) {
            val proof = verifyClose(series, bar, minutes, at)
            if (proof != null) good.add(proof.copy(revision = ticket, dependencyRevision = dependency))
            else {
                val aggregate = aggregateComplete(bar.timeMs, series.closeAt(bar.timeMs), minutes)
                RithmicCacheDiagnostics.trace(series, bar.timeMs,
                    if (aggregate == null) ReviewEvent.GAP else ReviewEvent.CONFLICT, bar, aggregate)
                bad.add(bar.timeMs)
            }
        }
        if (reply != null && series.first == source) lock.withLock {
            if (reviews !== checks || marketGeneration != generation || !marketReady || cacheResetting) return null
            // A partial or conflicting M1 page is not a repair for another timeframe.
            val matching = good.mapTo(mutableSetOf()) { it.native.timeMs }
            recordMinutes(source, reply.rows.filter { barStart(it.timeMs, frame) in matching }, dependency)
        }
        return good to bad
    }

    /** Only a full, independently matching tuple removes an audit task. Process the
     * newest windows first, releasing the history scheduler between bounded batches. */
    private val reviewJobs = mutableMapOf<ReviewKey, Job>()
    private fun runReviews(series: ReviewKey) {
        if (!checks.hasWork(series) || reviewJobs[series]?.isActive == true || cacheResetting) return
        val (symbol, frame) = series
        val contract = executionSymbol(symbol) ?: return
        val plant = historyPlant ?: return
        val generation = marketGeneration
        val reviews = checks
        val source = if (series in singleContractSeries) contract else symbol
        val audit = audited(series) && frame.composedFromMinutes()
        val wasWatched = series in watched
        fun current() = !cacheResetting && reviews === checks && (!wasWatched || series in watched) &&
            historySessionIsCurrent(plant, generation) && executionSymbol(symbol) == contract &&
            (if (series in singleContractSeries) contract else symbol) == source
        val waits = if (audited(series)) AUDIT_DELAYS_MS else CLOSED_MINUTE_RETRY_DELAYS_MS
        reviewJobs[series] = scope.launch {
            val self = currentCoroutineContext().job
            var lastBatch = emptySet<Long>()
            try {
                for ((attempt, wait) in waits.withIndex()) {
                    delay(wait)
                    val times = lock.withLock {
                        if (!current()) return@launch
                        reviews.pending(series)
                    }
                    if (times.isEmpty()) return@launch
                    lastBatch = times.toSet()
                    val limit = if (audit) (899 / (frame.seconds / 60)).coerceAtLeast(1) else 899
                    // Review the newest closes first. A long migration must not delay the live tail.
                    val windows = reviewWindows(times, frame.millis, limit)
                    for ((n, span) in windows.asReversed().withIndex()) {
                        if (n > 0) delay(125)
                        if (!lock.withLock { current() }) return@launch
                        if (audit) {
                            val (accepted, rejected) = auditWindow(series, source, span, attempt, reviews, generation) ?: continue
                            lock.withLock {
                                if (!current()) return@launch
                                val conflicts = rejected.filter { reviews.requested(series, it) }
                                val proofs = accepted.filter { proof ->
                                    val t = proof.native.timeMs
                                    reviews.requested(series, t) && proof.supersedes(reviews.proof(series, t)) &&
                                        (t until series.closeAt(t) step 60_000L).none { m ->
                                            val minute = reviews.proof(symbol to Timeframe.M1, m)
                                            minute != null && minute.revision > proof.dependencyRevision
                                        }
                                }
                                if (conflicts.isNotEmpty()) {
                                    reviews.reject(series, conflicts)
                                    nativeClosedStarts[series]?.removeAll(conflicts.toSet())
                                }
                                if (proofs.isNotEmpty()) {
                                    reviews.accept(series, proofs)
                                    val corrected = proofs.map { it.native }
                                    if (series in watched || series in history) installReviews(series, corrected)
                                    if (frame == Timeframe.M5) regular.verifiedCloses(series, corrected)
                                }
                            }
                        } else {
                            val lead = lock.withLock {
                                span.end - span.start == frame.millis && history[series].orEmpty().none { it.timeMs <= span.start }
                            }
                            val request = if (lead) span.copy(start = (span.start - frame.millis).coerceAtLeast(0L)) else span
                            val ticket = cacheRevision()
                            val shared = if (!lead && frame == Timeframe.M1 && audited(series))
                                minuteReview(source, request, attempt, generation, reviews) ?: continue else null
                            val rows = shared?.rows ?: readReview(series, source, request, !lead, attempt) ?: continue
                            lock.withLock {
                                if (!current()) return@launch
                                val through = closedThrough(symbol, frame, now())
                                val remaining = reviews.pending(series).toSet()
                                val accepted = rows.filter { it.timeMs in remaining && it.timeMs <= through &&
                                    it.timeMs in span.start until span.end && it.timeMs % frame.millis == 0L }
                                if (accepted.isNotEmpty()) {
                                    if (frame == Timeframe.M1 && audited(series)) recordMinutes(source, accepted, shared?.revision ?: ticket)
                                    else {
                                        if (frame == Timeframe.M1) accepted.forEach { acceptMinute(contract, it) }
                                        else installReviews(series, accepted)
                                        reviews.done(series, accepted.map { it.timeMs })
                                    }
                                }
                            }
                        }
                        if (n % 8 == 0) saveCandleCache(series)
                    }
                    saveCandleCache(series)
                    if (!lock.withLock { current() && reviews.hasWork(series) }) return@launch
                }
            } finally {
                withContext(NonCancellable) {
                    lock.withLock {
                        if (reviewJobs[series] === self) {
                            reviewJobs.remove(series)
                            if (current() && reviews.pending(series).any { it !in lastBatch }) runReviews(series)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleCandleCacheSave(series: Pair<String, Timeframe>) {
        if (cacheResetting || candleCacheStore == null) return
        if (cacheSaveJobs[series]?.isActive == true) return
        cacheSaveJobs[series] = scope.launch { delay(2_000); saveCandleCache(series) }
    }
    // Serialize snapshot capture with persistence. A delayed save must not regress a later repair.
    private val cacheWrites = Mutex()
    private suspend fun saveCandleCache(series: Pair<String, Timeframe>? = null) {
        if (candleCacheStore == null) return
        cacheWrites.withLock {
            val (keys, cache, reviews) = lock.withLock {
                val targets = if (series == null) confirmedHistory.keys + checks.tracked()
                    else if (audited(series)) linkedSetOf(series.first to Timeframe.M1, series) else setOf(series)
                Triple(targets - singleContractSeries, candleCache, checks)
            }
            val failedMinutes = mutableSetOf<String>()
            for (key in keys.sortedBy { it.second != Timeframe.M1 }) {
                if (key.first in failedMinutes && key.second.composedFromMinutes()) continue
                val at = now()
                if (audited(key)) {
                    val change = lock.withLock {
                        if (reviews !== checks || cacheResetting) return@withLock null
                        reviews.capture(key)
                    } ?: continue
                    try { reviews.save(key, change) }
                    catch (cancel: CancellationException) {
                        withContext(NonCancellable) { lock.withLock { reviews.retry(key, change) } }
                        throw cancel
                    } catch (_: Exception) {
                        if (key.second == Timeframe.M1) failedMinutes.add(key.first)
                        RithmicCacheDiagnostics.trace(key, change.times.firstOrNull() ?: 0L, ReviewEvent.DISK_RETRY)
                        lock.withLock { reviews.retry(key, change) }
                    }
                    continue
                }
                val rows = lock.withLock snapshot@{
                    if (reviews !== checks || cacheResetting) return@snapshot null
                    confirmedHistory[key].orEmpty()
                } ?: continue
                try {
                    val closed = completedBars(key, rows, at)
                    if (closed.isNotEmpty()) cache.saveChart(key, closed, at)
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { /* A missing or mismatched proof forces a new replay on restore. */ }
            }
        }
    }

    // ───────────────────────────── snapshot ─────────────────────────────

    /** Caller holds the lock. */
    private fun rebuild() {
        val nextFlows = accountFlows.toMutableMap()
        val activeOrders = orders.values.filter { it.active }
        for (account in accountInfos) {
            val aid = account.id
            val old = accountFlows[aid]?.value
            val accountOrders = activeOrders.filter { it.accountId == aid }
            val rawPositions = positions.values.filter { it.accountId == aid && it.net != 0L }
            val protectionByOrder = mutableMapOf<String, String>()
            val singledOut = mutableSetOf<String>()
            /** A stop and a target of one position that the server does not cancel against each other. */
            val unlinked = mutableSetOf<String>()
            /** Legs the position's own protection edit moves; any other leg moves on its own. */
            val movable = mutableSetOf<String>()
            val mappedPositions = rawPositions.mapNotNull { p ->
                val spec = specs[p.symbol] ?: return@mapNotNull null
                val entry = p.avgPrice?.let(spec.scale::units)?.takeIf { it > 0 } ?: return@mapNotNull null
                val side = if (p.net > 0) Side.BUY else Side.SELL
                val children = accountOrders.filter { it.symbol == p.symbol && it.isProtectionLeg && it.side != null && it.side != side }
                val stops = children.filter { it.priceType == RithmicEnums.PRICE_STOP_MARKET || it.priceType == RithmicEnums.PRICE_STOP_LIMIT }
                val targets = children.filter { it.priceType == RithmicEnums.PRICE_LIMIT }
                val stop = stops.singleOrNull(); val target = targets.singleOrNull()
                // A stop and a target from different families are two orders the server does not cancel against each other.
                val unpaired = stop != null && target != null && stop.protectionFamily != target.protectionFamily
                val mismatch = children.any { it.quantity - it.filled != abs(p.net) }
                val editable = stops.size <= 1 && targets.size <= 1 && !unpaired && !mismatch
                (stops + targets).forEach { protectionByOrder[it.basketId] = "$aid:${p.symbol}" }
                listOfNotNull(stop, target).mapTo(if (unpaired) unlinked else singledOut) { it.basketId }
                if (editable) listOfNotNull(stop, target).mapTo(movable) { it.basketId }
                val id = "$aid:${p.symbol}"
                val prior = old?.positions?.firstOrNull { it.id == id }
                // Every PnL update carries a new time; taking it as the opening time would bump the version and invalidate any open edit.
                val opened = prior?.takeIf { it.side == side }?.openedAtMs ?: p.timeMs
                val candidate = Position(id, p.symbol, side, checkedMultiply(abs(p.net), 100), entry, opened, stop?.triggerPrice?.let(spec.scale::units),
                    target?.price?.let(spec.scale::units), 0, version = 1, protectionEditable = editable, feesKnown = false,
                    stopLossOrderId = stop?.basketId, takeProfitOrderId = target?.basketId,
                    protectionRevision = listOf(stop?.basketId, stop?.triggerPrice, target?.basketId, target?.price).joinToString("/"),
                    protectionNote = when { editable -> null; unpaired -> UNPAIRED_PROTECTION
                        mismatch && stops.size <= 1 && targets.size <= 1 -> "保护单剩余数量与当前净仓不一致，请核对"
                        else -> "该合约有多个保护单，请在 R | Trader 核对后再修改" })
                candidate.copy(version = if (prior?.copy(version = 1) == candidate) prior.version else (prior?.version ?: 0) + 1)
            }
            val pending = accountOrders.mapNotNull { order ->
                val spec = specs[order.symbol] ?: return@mapNotNull null
                val side = order.side ?: return@mapNotNull null
                val kind = when (order.priceType) {
                    RithmicEnums.PRICE_LIMIT -> OrderKind.LIMIT
                    RithmicEnums.PRICE_STOP_MARKET, RithmicEnums.PRICE_STOP_LIMIT -> OrderKind.STOP
                    RithmicEnums.PRICE_MARKET -> OrderKind.MARKET
                    else -> return@mapNotNull null
                }
                val price = (if (kind == OrderKind.LIMIT) order.price else order.triggerPrice ?: order.price)?.let(spec.scale::units)
                if (kind != OrderKind.MARKET && (price == null || price <= 0)) return@mapNotNull null
                val role = when {
                    !order.isProtectionLeg -> OrderRole.ENTRY
                    kind == OrderKind.STOP -> OrderRole.STOP_LOSS
                    kind == OrderKind.LIMIT -> OrderRole.TAKE_PROFIT
                    else -> OrderRole.UNRESOLVED
                }
                val positionId = protectionByOrder[order.basketId]
                val levels = brackets[order.basketId]
                val entryPrice = price?.takeIf { it > 0 }
                val stopLoss = if (role == OrderRole.ENTRY && entryPrice != null) levels?.stopTicks?.takeIf { it > 0 }?.let { ticks ->
                    if (side == Side.BUY) entryPrice - ticks * spec.instrument.tickSize else entryPrice + ticks * spec.instrument.tickSize } else null
                val takeProfit = if (role == OrderRole.ENTRY && entryPrice != null) levels?.targetTicks?.takeIf { it > 0 }?.let { ticks ->
                    if (side == Side.BUY) entryPrice + ticks * spec.instrument.tickSize else entryPrice - ticks * spec.instrument.tickSize } else null
                val working = !order.commandInFlight
                val editable = when (role) {
                    OrderRole.ENTRY -> working && kind != OrderKind.MARKET && order.filled == 0L
                    OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT -> order.basketId in singledOut && working
                    else -> false
                }
                // A bracket leg that cannot move with its position still moves on its own, by its basket id. A stop-limit is left
                // alone: the modify request would turn it into a stop-market.
                val standalone = role != OrderRole.ENTRY && order.basketId !in movable && working && order.quantity > order.filled &&
                    order.priceType in setOf(RithmicEnums.PRICE_LIMIT, RithmicEnums.PRICE_STOP_MARKET)
                val note = when {
                    role == OrderRole.ENTRY && !editable -> if (order.filled > 0) "订单已部分成交，暂不可改价" else "订单状态为“${order.status}”，暂不可改价"
                    role != OrderRole.ENTRY && order.basketId in unlinked ->
                        if (standalone) "止损和止盈互不关联，只能单独修改这张单的价格" else "止损和止盈互不关联，仅显示"
                    role != OrderRole.ENTRY && order.basketId !in singledOut ->
                        if (standalone) "保护单尚未唯一关联到当前净仓，只能单独修改这张单的价格" else "保护单尚未唯一关联到当前净仓，仅显示"
                    role == OrderRole.UNRESOLVED -> "无法识别的括号订单类型"
                    else -> null
                }
                val request = OrderRequest(order.symbol, side, kind, checkedMultiply(order.quantity, 100), entryPrice, stopLoss, takeProfit)
                val prior = old?.orders?.firstOrNull { it.id == order.basketId }
                // The legs of one bracket name its entry's basket: when one of them fills, the server cancels or cuts the others.
                val candidate = PendingOrder(order.basketId, request, order.timeMs, 1, role, positionId, editable, note,
                    checkedMultiply(order.filled, 100), protectionEditable = role == OrderRole.ENTRY && editable && entryPrice != null && kind != OrderKind.MARKET,
                    standaloneEditable = standalone, ocoGroup = order.originalBasketId.takeIf { role == OrderRole.STOP_LOSS || role == OrderRole.TAKE_PROFIT })
                candidate.copy(version = if (prior?.copy(version = 1) == candidate) prior.version else (prior?.version ?: 0) + 1)
            }
            val executions = fills.values.filter { it.accountId == aid }.mapNotNull { fill ->
                val spec = specs[fill.symbol] ?: return@mapNotNull null
                val price = spec.scale.units(fill.price)?.takeIf { it > 0 } ?: return@mapNotNull null
                Execution(fill.id, fill.symbol, fill.side, checkedMultiply(fill.quantity, 100), price, fill.timeMs, fill.basketId)
            }.sortedBy { it.timeMs }
            val money = financials[aid]
            // account_balance carries realized P&L and fees through the day; cash_on_hand stays at the session's opening value.
            val value = money?.let { runCatching { accountValueMicros(it) }.getOrNull() }
            val balance = value?.first
            val equity = value?.second
            val closedTrades = fills.values.filter { it.accountId == aid }.groupBy { it.symbol }.flatMap { (symbol, group) ->
                val spec = specs[symbol] ?: return@flatMap emptyList()
                val commission = rmsBooks.value[aid]?.products?.get(rmsRoot(spec.productCode, symbol))?.commissionMicros
                runCatching { pairFills(group, orders, spec, commission, "$aid:$symbol", positions[aid to symbol]?.net ?: 0) }.getOrDefault(emptyList())
            }.sortedBy { it.closedAtMs }
            val margin = money?.usedBuyingPowerMicros
            val dailyPnl = money?.let { m ->
                val total = m.dayPnlMicros ?: if (m.dayOpenPnlMicros != null && m.dayClosedPnlMicros != null) runCatching { checkedAdd(m.dayOpenPnlMicros, m.dayClosedPnlMicros) }.getOrNull() else null
                total?.let { DailyPnl(it, m.dayClosedPnlMicros, m.dayOpenPnlMicros, null, m.timeMs) }
            }
            val snapshot = AccountSnapshot(aid, balance ?: 0, equity ?: balance ?: 0, margin ?: 0, mappedPositions, pending, trades = closedTrades,
                events = localEvents[aid] ?: emptyList(), executions = executions,
                balanceKnown = balance != null, equityKnown = equity != null, marginKnown = margin != null, equityEstimated = false, dailyPnl = dailyPnl,
                drawdown = accountDrawdown(rithmicDrawdownRule(risks[aid], money), rithmicAccountValue(money, rawPositions)),
                orderCapacityRevision = rmsBooks.value[aid]?.revision?.toString(),
                holdingsComplete = mappedPositions.size == rawPositions.size && pending.size == accountOrders.size,
                balanceConfirmed = money?.balanceMicros != null)
            if (old?.holdingsComplete != snapshot.holdingsComplete && pf?.get(aid) != null) pf.changed()
            nextFlows.getOrPut(aid) { MutableStateFlow(snapshot) }.value = snapshot
        }
        accountFlows = nextFlows.toMap()
        val list = specs.values.map { it.instrument } + continuousRoutes.mapNotNull { (symbol, route) -> continuousInstrument(symbol, route) }
        mutableCatalog.value = BrokerCatalog(list.distinctBy { it.symbol }.sortedBy { it.symbol }, accountInfos)
        publish()
    }

    @kotlin.concurrent.Volatile
    override var copyReadiness = CopyReadiness()
        private set

    // Mirror only pending ownership and verified resize receipts. Keep the manual
    // connection-wide barrier intact and never infer success from elapsed time.
    private fun copyAccess(): CopyReadiness {
        if (!connected || !marketReady || connecting || synchronizing || stopped || unknownCommands.any { it !in awaiting })
            return CopyReadiness.BLOCKED
        if (awaiting.isEmpty()) return CopyReadiness.READY
        return CopyReadiness(true, buildList {
            for ((key, wait) in awaiting) {
                val resize = if (wait.kind == "resize" && wait.resizeAccepted && key !in unknownCommands)
                    wait.entity?.toString() else null
                add(CopyReadiness.Wait(key, wait.account, resize))
            }
        })
    }

    override fun previewCopy(account: String, request: OrderRequest) = estimate(account, request, copying = true)

    override suspend fun shrinkCopyProtection(account: String, position: Position, fence: CopyWriteFence) =
        lock.withLock {
            protectionResizer.shrinkCopy(account, position, fence) { copyAccess().allows(account) }
        }

    private fun publish() {
        copyReadiness = copyAccess()
        val unresolved = unknownCommands.isNotEmpty()
        val pending = awaiting.isNotEmpty()
        val replayIssue = if (connected && marketReady && !synchronizing) {
            watching?.let { chartIssues.value[it] }?.takeUnless {
                it == ChartHistoryIssue.EMPTY || it == ChartHistoryIssue.LIVE_UNAVAILABLE
            }
        } else null
        val message = when {
            unresolved -> "有交易指令尚待核对，已暂停发送后续指令。请同步账户或在 R | Trader 核对"
            pending -> "指令已受理，等待服务器订单/仓位更新"
            replayIssue != null -> replayIssue.message
            watching?.let { focused -> joiningBars.keys.any { it.first == focused.first } } == true -> "$problem · 当前K线正在补齐"
            else -> problem
        }
        alertQuotes.connected(connected && marketReady)
        val ready = connected && marketReady && !connecting && !synchronizing && !unresolved && !pending
        if (ready != mutableMarket.value.tradingReady) pf?.changed()
        mutableMarket.value = MarketSnapshot(quotes, now(), mutableMarket.value.revision + 1, connected, statusMessage = message,
            tradingReady = ready)
    }

    private fun fresh(quote: Quote?): Boolean = quote != null && now() - quote.timeMs in -5_000..QUOTE_FRESH_MS

    // ───────────────────────────── trading ─────────────────────────────

    /** Local observation only. Does not create a second quote subscription. */
    suspend fun copyQuoteReady(symbol: String): Boolean = lock.withLock {
        symbol in subscribedQuotes && fresh(quotes[symbol])
    }

    /** Copy only. The caller has already matched this protective leg to the position.
     * An absent row or a fill is never permission to remove another account's protection. */
    suspend fun copyProtectionCancelled(accountId: String, symbol: String, orderId: String): Boolean = lock.withLock {
        val row = orders[orderId] ?: return@withLock false
        row.accountId == accountId && row.symbol == symbol && row.isProtectionLeg && !row.active &&
            row.filled == 0L && (row.status.trim().lowercase() in setOf("cancelled", "canceled") ||
                row.status.trim().lowercase() in setOf("complete", "completed") &&
                row.completionReason?.trim()?.lowercase() in setOf("cancel", "cancelled", "canceled")) &&
            fills.values.none { it.accountId == accountId && it.symbol == symbol && it.basketId == orderId }
    }

    suspend fun orderCancellationConfirmed(accountId: String, symbol: String, orderId: String): Boolean = lock.withLock {
        val row = orders[orderId] ?: return@withLock false
        val status = row.status.trim().lowercase()
        row.accountId == accountId && row.symbol == symbol && !row.active &&
            (status in setOf("cancelled", "canceled") || status in setOf("complete", "completed") &&
                row.completionReason?.trim()?.lowercase() in setOf("cancel", "cancelled", "canceled"))
    }

    /** A missing working row alone is not an acknowledgement of cancellation. */
    suspend fun copyTerminalLots(accountId: String, symbol: String, orderId: String): Long? = lock.withLock {
        val row = orders[orderId] ?: return@withLock null
        if (orderId !in confirmedCopyTotals || row.quantity <= 0L ||
            row.accountId != accountId || row.symbol != symbol || row.active || row.filled !in 0..row.quantity ||
            row.status.trim().lowercase() !in setOf("cancelled", "canceled", "rejected", "expired", "complete", "completed", "filled"))
            return@withLock null
        if (row.filled < row.quantity && listOf(row.status, row.completionReason.orEmpty()).none {
            it.trim().lowercase() in setOf("cancelled", "canceled", "rejected", "expired", "cancel", "reject")
        }) return@withLock null
        val actual = fills.values.filter { it.accountId == accountId && it.symbol == symbol && it.basketId == orderId }
            .sumOf { it.quantity }
        if (actual != row.filled || actual > Long.MAX_VALUE / 100) return@withLock null
        actual * 100L
    }

    override fun openSession(accountId: String): AccountSession {
        val info = accounts.firstOrNull { it.id == accountId } ?: error("当前登录中没有该账户")
        val flow = accountFlows.getValue(accountId)
        return object : AccountSession {
            override val account = info
            override val state: StateFlow<AccountSnapshot> = flow.asStateFlow()
            override fun preview(request: OrderRequest) = estimate(accountId, request)
            override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity = lock.withLock {
                if (!market.value.tradingReady) return@withLock OrderCapacity(message = "账户或行情尚未就绪，无法确认可下单数量")
                ticketCapacity(accountId, request)
            }
            override suspend fun refreshOrderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity {
                val plant = lock.withLock { orderPlant?.takeIf { market.value.tradingReady } }
                    ?: return OrderCapacity(message = "账户或行情尚未就绪，无法确认可下单数量")
                reloadRms(plant, accountId, explicit = true)
                return orderCapacity(request, null)
            }
            override fun previewOrderModification(orderId: String, entryPrice: Long): OrderPreview {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: return OrderPreview(null, errors = listOf("挂单已结束或不属于当前账户"))
                if (order.role != OrderRole.ENTRY || !order.editable) return OrderPreview(null, errors = listOf("该单不是可编辑入场单；括号保护单请通过仓位止损/止盈修改"))
                return estimate(accountId, order.request.copy(entryPrice = entryPrice), modifying = true)
            }
            override fun previewOrderProtection(orderId: String, stopLoss: Long?, takeProfit: Long?): OrderPreview {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: return OrderPreview(null, errors = listOf("挂单已结束或不属于当前账户"))
                if (order.role != OrderRole.ENTRY || !order.editable || !order.protectionEditable) return OrderPreview(null, errors = listOf("该挂单的括号保护尚未确认或正在处理，暂不可修改"))
                return estimate(accountId, order.request.copy(stopLoss = stopLoss, takeProfit = takeProfit), modifying = true)
            }
            override fun previewOrderChange(orderId: String, price: Long, lotsHundredths: Long): OrderPreview {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: return OrderPreview(null, errors = listOf("挂单已结束或不属于当前账户"))
                return changeEstimate(accountId, order, price, lotsHundredths)
            }
            override suspend fun changeOrder(requestId: String, orderId: String, expectedVersion: Long, price: Long, lotsHundredths: Long) =
                command(accountId, requestId, "change:$orderId:$expectedVersion:$price:$lotsHundredths") {
                    val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已成交、撤销或不属于当前账户")
                    require(order.version == expectedVersion) { "挂单版本已变化，请重新选择" }
                    val estimate = changeEstimate(accountId, order, price, lotsHundredths)
                    require(estimate.valid) { estimate.errors.joinToString("；") }
                    val (spec, raw) = lock.withLock { specs[order.request.symbol] to orders[orderId] }
                    require(spec != null && raw != null && raw.active) { "订单正在处理，暂不可修改" }
                    val entrySize = if (order.editableEntrySize) lotsHundredths / 100 else null
                    if (entrySize != null) require(raw.filled == 0L && !raw.commandInFlight && raw.accountId == accountId &&
                        raw.quantity == order.request.lotsHundredths / 100 && raw.symbol == order.request.symbol &&
                        raw.priceType in setOf(RithmicEnums.PRICE_LIMIT, RithmicEnums.PRICE_STOP_MARKET)) { "挂单已变化，请重新选择" }
                    sendWrite(accountId, requestId, "modify", orderId, Rt.REQUEST_MODIFY_ORDER, order.request.symbol, price,
                        raw.sequence, entrySize = entrySize) { placement ->
                        modifyBody(placement, accountId, orderId, spec, entrySize ?: raw.quantity, order.request.kind, price)
                    }
                }
            override suspend fun placeOrder(requestId: String, request: OrderRequest) = command(accountId, requestId, "place:$request") {
                request.sourceSymbol?.let { source -> if (lock.withLock { continuousRoutes[source]?.tradeSymbol } != request.symbol) errorArgument("主力合约已换月，请重新确认订单") }
                val estimate = estimate(accountId, request, copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val spec = lock.withLock { specs[request.symbol] } ?: errorArgument("合约规格尚未加载")
                val route = lock.withLock { tradeRoutes[spec.exchange] } ?: errorArgument("${spec.exchange} 没有可用的交易路由，请在 R | Trader 核对账户权限")
                val entry = requireNotNull(estimate.entryPrice)
                val tick = spec.instrument.tickSize
                val stopTicks = request.stopLoss?.let { abs(entry - it) / tick }
                val targetTicks = request.takeProfit?.let { abs(it - entry) / tick }
                require((stopTicks ?: 1) in 1..1_000_000 && (targetTicks ?: 1) in 1..1_000_000) { "止损/止盈距离入场价至少一个最小变动单位" }
                val bracket = stopTicks != null || targetTicks != null
                val quantity = request.lotsHundredths / 100
                val template = if (bracket) Rt.REQUEST_BRACKET_ORDER else Rt.REQUEST_NEW_ORDER
                lock.withLock {
                    val net = positions[accountId to request.symbol]?.net ?: 0L
                    val closing = if (net > 0 && request.side == Side.SELL || net < 0 && request.side == Side.BUY) abs(net) else 0L
                    soundIntents[tag(requestId)] = SoundIntent(accountId, request.symbol, request.side, closing)
                    if (soundIntents.size > 1024) soundIntents.remove(soundIntents.keys.first())
                }
                sendWrite(accountId, requestId, "place", null, template, request.symbol, null,
                    entry = request) { placement ->
                    string(Rf.USER_TAG, tag(requestId))
                    string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId)
                    string(Rf.SYMBOL, request.symbol); string(Rf.EXCHANGE, spec.exchange)
                    // Dev kit 0.90 deprecated the 4-byte quantity for quantity_64; both carry the same value.
                    int32(Rf.QUANTITY, quantity.toInt()); int64(Rf.QUANTITY_64, quantity)
                    when (request.kind) {
                        OrderKind.LIMIT -> { int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_LIMIT); double(Rf.PRICE, spec.scale.price(entry)) }
                        OrderKind.STOP -> { int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_STOP_MARKET); double(Rf.TRIGGER_PRICE, spec.scale.price(entry)) }
                        OrderKind.MARKET -> int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_MARKET)
                    }
                    int32(Rf.TRANSACTION_TYPE, if (request.side == Side.BUY) RithmicEnums.BUY else RithmicEnums.SELL)
                    int32(Rf.DURATION, RithmicEnums.DURATION_DAY)
                    string(Rf.TRADE_ROUTE, route)
                    int32(Rf.MANUAL_OR_AUTO, placement)
                    if (bracket) {
                        int32(Rf.USER_TYPE, userType)
                        // Static brackets measure from the order price; a market entry has none, so Rithmic measures from the fill.
                        val static = request.kind != OrderKind.MARKET
                        int32(Rf.BRACKET_TYPE, when {
                            stopTicks != null && targetTicks != null -> if (static) RithmicEnums.BRACKET_TARGET_AND_STOP_STATIC else 3
                            stopTicks != null -> if (static) RithmicEnums.BRACKET_STOP_ONLY_STATIC else 1
                            else -> if (static) RithmicEnums.BRACKET_TARGET_ONLY_STATIC else 2
                        })
                        stopTicks?.let { int32(Rf.STOP_TICKS, it.toInt()); int32(Rf.STOP_QUANTITY, quantity.toInt()); int64(Rf.STOP_QUANTITY_64, quantity) }
                        targetTicks?.let { int32(Rf.TARGET_TICKS, it.toInt()); int32(Rf.TARGET_QUANTITY, quantity.toInt()); int64(Rf.TARGET_QUANTITY_64, quantity) }
                    }
                }
            }
            override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = command(accountId, requestId, "modify:$orderId:$expectedVersion:$entryPrice") {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已成交、撤销或不属于当前账户")
                require(order.version == expectedVersion) { "挂单版本已变化，请重新选择" }
                require(order.role == OrderRole.ENTRY && order.editable) { "括号保护单或处理中的订单不能按入场单改价" }
                val request = order.request.copy(entryPrice = entryPrice)
                val estimate = estimate(accountId, request, modifying = true)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val (spec, raw) = lock.withLock { specs[request.symbol] to orders[orderId] }
                require(spec != null && raw != null && raw.active) { "挂单正在处理，暂不可修改" }
                sendWrite(accountId, requestId, "modify", orderId, Rt.REQUEST_MODIFY_ORDER, request.symbol, entryPrice, raw.sequence) { placement ->
                    modifyBody(placement, accountId, orderId, spec, raw.quantity, request.kind, entryPrice)
                }
            }
            override suspend fun modifyOrderProtection(requestId: String, orderId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) =
                command(accountId, requestId, "protect-order:$orderId:$expectedVersion:$stopLoss:$takeProfit") {
                    val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已成交、撤销或不属于当前账户")
                    require(order.version == expectedVersion) { "挂单版本已变化，请重新选择" }
                    require(order.role == OrderRole.ENTRY && order.editable && order.protectionEditable) { "该挂单的括号保护尚未确认或正在处理，暂不可修改" }
                    val changes = listOf(order.request.stopLoss != stopLoss, order.request.takeProfit != takeProfit).count { it }
                    require(changes == 1) { "每次只能修改一条保护线，服务器不支持将两次修改作为一个操作执行" }
                    val stop = order.request.stopLoss != stopLoss
                    val price = if (stop) stopLoss else takeProfit
                    require(price != null && (if (stop) order.request.stopLoss else order.request.takeProfit) != null) { "这里只能修改已有括号保护，添加或删除保护请在 R | Trader 操作" }
                    val estimate = estimate(accountId, order.request.copy(stopLoss = stopLoss, takeProfit = takeProfit), modifying = true)
                    require(estimate.valid) { estimate.errors.joinToString("；") }
                    val spec = lock.withLock { specs[order.request.symbol] } ?: errorArgument("合约规格尚未加载")
                    val entry = requireNotNull(order.request.entryPrice)
                    val current = lock.withLock { brackets[orderId] }?.let { if (stop) it.stopTicks else it.targetTicks } ?: errorArgument("括号保护的当前档位未知，请先同步账户")
                    val ticks = abs(price - entry) / spec.instrument.tickSize
                    require(ticks in 1..1_000_000) { "止损/止盈距离入场价至少一个最小变动单位" }
                    // The level acknowledgement is the confirmation for this request type; the bracket update frame only echoes it.
                    sendWrite(accountId, requestId, if (stop) "bracket-stop" else "bracket-target", orderId,
                        if (stop) Rt.REQUEST_UPDATE_STOP_LEVEL else Rt.REQUEST_UPDATE_TARGET_LEVEL, order.request.symbol, ticks) { placement ->
                        string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId); string(Rf.BASKET_ID, orderId)
                        if (placement == RithmicEnums.PLACEMENT_AUTO) int32(Rf.MANUAL_OR_AUTO, placement)
                        int32(Rf.LEVEL, current.toInt()); int32(if (stop) Rf.STOP_TICKS else Rf.TARGET_TICKS, ticks.toInt())
                    }.also { result -> if (result.accepted) lock.withLock {
                        val levels = brackets[orderId] ?: BracketLevels()
                        brackets[orderId] = if (stop) levels.copy(stopTicks = ticks) else levels.copy(targetTicks = ticks)
                        reconcile(); rebuild()
                    } }
                }
            override suspend fun cancelOrder(requestId: String, orderId: String) = command(accountId, requestId, "cancel:$orderId") {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已结束或不属于当前账户")
                sendWrite(accountId, requestId, "cancel", orderId, Rt.REQUEST_CANCEL_ORDER, order.request.symbol, null) { placement ->
                    string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId); string(Rf.BASKET_ID, orderId)
                    int32(Rf.MANUAL_OR_AUTO, placement)
                }
            }
            override suspend fun closePosition(requestId: String, positionId: String) = command(accountId, requestId, "close:$positionId") {
                val p = state.value.positions.firstOrNull { it.id == positionId } ?: errorArgument("仓位已结束或不属于当前账户")
                val spec = lock.withLock { specs[p.symbol] } ?: errorArgument("合约规格尚未加载")
                sendWrite(accountId, requestId, "close", p.symbol, Rt.REQUEST_EXIT_POSITION, p.symbol, null) { placement ->
                    string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId)
                    string(Rf.SYMBOL, p.symbol); string(Rf.EXCHANGE, spec.exchange); int32(Rf.MANUAL_OR_AUTO, placement)
                }
            }
            override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) = command(accountId, requestId, "protect:$positionId:$expectedVersion:$stopLoss:$takeProfit") {
                val p = state.value.positions.firstOrNull { it.id == positionId } ?: errorArgument("仓位已结束或不属于当前账户")
                require(p.version == expectedVersion && p.protectionEditable) { "仓位或保护订单关系已变化，请在 R | Trader 核对" }
                val stop = p.stopLoss != stopLoss
                require(stop || p.takeProfit != takeProfit) { "止损/止盈尚未改变" }
                require(!(stop && stopLoss == null) && !(p.takeProfit != takeProfit && takeProfit == null)) { REMOVE_BY_CANCEL }
                val spec = lock.withLock { specs[p.symbol] } ?: errorArgument("合约规格尚未加载")
                require(fresh(quotes[p.symbol])) { "止损/止盈修改需要有效的实时报价" }
                positionProtectionError(spec.instrument, p, quotes[p.symbol], stopLoss, takeProfit)?.let { errorArgument(it) }
                if (p.stopLoss == null && stopLoss != null || p.takeProfit == null && takeProfit != null) {
                    return@command addProtection(accountId, requestId, p, spec, stopLoss, takeProfit)
                }
                require(stop != (p.takeProfit != takeProfit)) { "每次只能修改一条保护线，服务器不支持将两次修改作为一个操作执行" }
                val price = requireNotNull(if (stop) stopLoss else takeProfit)
                val id = requireNotNull(if (stop) p.stopLossOrderId else p.takeProfitOrderId) { "没有唯一可修改的保护订单" }
                val raw = lock.withLock { orders[id] }
                require(raw != null && raw.active && raw.side != null) { "保护订单已被替换或不再有效" }
                sendWrite(accountId, requestId, "modify", id, Rt.REQUEST_MODIFY_ORDER, p.symbol, price, raw.sequence) { placement ->
                    modifyBody(placement, accountId, id, spec, raw.quantity, if (stop) OrderKind.STOP else OrderKind.LIMIT, price)
                }
            }
        }
    }

    /**
     * Adds a stop loss and/or take profit to [p] as plain exit orders sized to the position and tagged as the app's protection.
     * With neither line in place, one line is a single order (312) and two are an OCO pair (328). With one in place, adding
     * the other cancels it, waits for the server to show it cancelled and not filled, and places both as an OCO pair; the
     * position goes without that line in between. Runs inside [command].
     */
    private suspend fun addProtection(accountId: String, requestId: String, p: Position, spec: RithmicSpec, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val route = lock.withLock { tradeRoutes[spec.exchange] } ?: errorArgument("${spec.exchange} 没有可用的交易路由，请在 R | Trader 核对账户权限")
        val existing = listOfNotNull(p.stopLossOrderId, p.takeProfitOrderId)
        val pair = stopLoss != null && takeProfit != null
        fun placed(result: TradeResult, what: String) = if (result.accepted) result.copy(message = "$what 已提交：${result.message}") else result
        if (existing.isEmpty()) return placed(placeProtection(accountId, requestId, p, spec, route, stopLoss, takeProfit),
            if (pair) "止损+止盈 OCO" else if (stopLoss != null) "止损单" else "止盈单")
        val oldId = existing.single()
        val old = if (p.stopLossOrderId == oldId) "止损" else "止盈"
        val raw = lock.withLock { orders[oldId] }
        require(raw != null && raw.active && !raw.commandInFlight) { "原${old}单正在处理或已结束，请刷新后重试" }
        val cancelId = "$requestId-c"
        val cancel = sendWrite(accountId, cancelId, "cancel", oldId, Rt.REQUEST_CANCEL_ORDER, p.symbol, null) { placement ->
            string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId); string(Rf.BASKET_ID, oldId)
            int32(Rf.MANUAL_OR_AUTO, placement)
        }
        if (!cancel.accepted) return cancel.copy(message = "撤销原${old}${if (cancel.outcome == CommandOutcome.UNKNOWN) "的结果未知" else "未成功"}，未下 OCO：${cancel.message}")
        val settled = withTimeoutOrNull(REPLACE_WAIT_MS) { while (lock.withLock { "$accountId/$cancelId" in awaiting }) delay(50); true } == true
        if (!settled) return TradeResult(false, "已请求撤销原$old，服务器 ${REPLACE_WAIT_MS / 1_000} 秒内未确认，未下 OCO；请同步账户后核对", outcome = CommandOutcome.UNKNOWN)
        val problem = lock.withLock {
            val ended = orders[oldId]
            val current = accountFlows[accountId]?.value?.positions?.firstOrNull { it.id == p.id }
            when {
                ended != null && ended.filled > 0 -> "原${old}在撤销前已成交，未再下 OCO；请核对仓位"
                current == null || current.side != p.side || current.lotsHundredths != p.lotsHundredths ->
                    "原${old}已撤销，但仓位已变化，未下 OCO；请核对仓位与保护"
                current.stopLoss != null || current.takeProfit != null || !current.protectionEditable ->
                    "原${old}已撤销，但仓位上又出现了其他保护单，未下 OCO；请核对"
                !connected || synchronizing || unknownCommands.isNotEmpty() -> "原${old}已撤销，但连接状态已变化，未下 OCO；仓位当前没有$old，请立即处理"
                !fresh(quotes[p.symbol]) -> "原${old}已撤销，但实时报价已失效，未下 OCO；仓位当前没有$old，请立即处理"
                else -> positionProtectionError(spec.instrument, current, quotes[p.symbol], stopLoss, takeProfit)
                    ?.let { "原${old}已撤销，但$it，未下 OCO；仓位当前没有$old，请立即处理" }
            }
        }
        if (problem != null) return TradeResult(false, problem)
        val result = placeProtection(accountId, requestId, p, spec, route, stopLoss, takeProfit)
        return when {
            result.accepted -> result.copy(message = "已撤销原$old，止损+止盈已作为 OCO 重新提交：${result.message}")
            result.outcome == CommandOutcome.UNKNOWN -> result.copy(message = "原${old}已撤销；${result.message}")
            else -> result.copy(message = "原${old}已撤销，但 OCO 被拒：${result.message}；仓位当前没有$old，请立即处理")
        }
    }

    /**
     * Exit orders for [p], each carrying the protection tag: one plain stop or limit (312), or with both prices an OCO pair
     * (328, stop first) whose order fields repeat once per leg.
     */
    private suspend fun placeProtection(accountId: String, requestId: String, p: Position, spec: RithmicSpec, route: String, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val legs = listOfNotNull(stopLoss?.let { true to it }, takeProfit?.let { false to it })
        val quantity = p.lotsHundredths / 100
        val exit = if (p.side == Side.BUY) RithmicEnums.SELL else RithmicEnums.BUY
        val label = PROTECTION_TAG_PREFIX + requestId
        val pair = legs.size == 2
        return sendWrite(accountId, requestId, "protect", null, if (pair) Rt.REQUEST_OCO_ORDER else Rt.REQUEST_NEW_ORDER, p.symbol, null, label = label) { placement ->
            string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId)
            for ((stop, price) in legs) {
                string(Rf.USER_TAG, label)
                string(Rf.SYMBOL, p.symbol); string(Rf.EXCHANGE, spec.exchange)
                int32(Rf.QUANTITY, quantity.toInt())
                // The new-order request takes quantity_64 too; the OCO request is sent as rithmic-rs sends it, without.
                if (!pair) int64(Rf.QUANTITY_64, quantity)
                // A leg's slot in a repeated field is its index, so the unused price of each leg is sent as 0.
                if (!stop || pair) double(Rf.PRICE, if (stop) 0.0 else spec.scale.price(price))
                if (stop || pair) double(Rf.TRIGGER_PRICE, if (stop) spec.scale.price(price) else 0.0)
                int32(Rf.TRANSACTION_TYPE, exit)
                int32(Rf.DURATION, RithmicEnums.DURATION_DAY)
                int32(Rf.PRICE_TYPE, if (stop) RithmicEnums.PRICE_STOP_MARKET else RithmicEnums.PRICE_LIMIT)
                string(Rf.TRADE_ROUTE, route)
                int32(Rf.MANUAL_OR_AUTO, placement)
            }
        }
    }

    private fun ticketCapacity(accountId: String, request: OrderRequest, modifying: Boolean = false): OrderCapacity {
        val snapshot = accountFlows[accountId]?.value ?: return OrderCapacity(message = "账户资料尚未就绪")
        val book = rmsBooks.value[accountId] ?: return OrderCapacity(message = "等待风控资料")
        return book.capacity(snapshot, request, { symbol -> rmsRoot(specs[symbol]?.productCode, symbol) }, modifying)
    }

    private fun ProtoWriter.modifyBody(placement: Int, accountId: String, basketId: String, spec: RithmicSpec, quantity: Long, kind: OrderKind, price: Long) {
        string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, accountId); string(Rf.BASKET_ID, basketId)
        string(Rf.SYMBOL, spec.instrument.symbol); string(Rf.EXCHANGE, spec.exchange)
        int32(Rf.QUANTITY, quantity.toInt()); int64(Rf.QUANTITY_64, quantity)
        if (kind == OrderKind.LIMIT) { int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_LIMIT); double(Rf.PRICE, spec.scale.price(price)) }
        else { int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_STOP_MARKET); double(Rf.TRIGGER_PRICE, spec.scale.price(price)) }
        int32(Rf.MANUAL_OR_AUTO, placement)
    }

    /**
     * Only a plain unfilled entry can change size. A stand-alone bracket edit keeps its original quantity.
     */
    private fun changeEstimate(accountId: String, order: PendingOrder, price: Long, lotsHundredths: Long): OrderPreview {
        fun refused(message: String) = OrderPreview(null, errors = listOf(message), marginKnown = false, feesKnown = false)
        if (order.editableEntrySize && lotsHundredths != order.request.lotsHundredths) {
            if (lotsHundredths <= 0L || lotsHundredths % 100 != 0L) return refused("期货数量必须为正整数张")
            return estimate(accountId, order.request.copy(entryPrice = price, lotsHundredths = lotsHundredths),
                modifying = true, restingOnly = true)
        }
        if (!order.standaloneEditable) return refused("这张订单不能单独修改，请刷新后重试")
        if (lotsHundredths != order.request.lotsHundredths) return refused("Rithmic 这里只能单独改价格，数量请在 R | Trader 修改")
        return estimate(accountId, order.request.copy(entryPrice = price, stopLoss = null, takeProfit = null),
            modifying = true, restingOnly = true)
    }

    private fun estimate(accountId: String, request: OrderRequest, modifying: Boolean = false, restingOnly: Boolean = false, copying: Boolean = false): OrderPreview = try {
        require(!request.symbol.startsWith("@")) { "连续合约不能直接下单，请等待主力合约解析" }
        request.sourceSymbol?.let { source ->
            val route = continuousRoutes[source] ?: errorArgument("连续合约映射尚未加载")
            require(route.tradeSymbol == request.symbol) { "主力合约已换月，请检查新合约并重新确认订单" }
        }
        require(if (copying) copyReady(accountId) else market.value.tradingReady) { market.value.statusMessage.ifBlank { "交易连接未就绪" } }
        require(accounts.any { it.id == accountId }) { "账户不在当前登录中" }
        val spec = specs[request.symbol] ?: errorArgument("合约规格尚未加载")
        require(request.lotsHundredths in spec.instrument.minLotsHundredths..spec.instrument.maxLotsHundredths && request.lotsHundredths % 100 == 0L) { "期货数量必须为正整数张" }
        val capacity = ticketCapacity(accountId, request, modifying)
        val limit = capacity.maximumLotsHundredths
        require(limit == null || request.lotsHundredths <= limit) { "数量超过当前可下单上限 ${limit?.div(100)} 张 · ${capacity.message}" }
        val quote = quotes[request.symbol]
        require(request.symbol in subscribedQuotes && fresh(quote)) { "无可用实时 Bid/Ask 或报价超过 15 秒" }
        quote!!
        val tick = spec.instrument.tickSize
        val entry = if (request.kind == OrderKind.MARKET) if (request.side == Side.BUY) quote.ask else quote.bid else requireNotNull(request.entryPrice)
        require(entry > 0 && entry % tick == 0L) { "入场价不符合最小变动单位" }
        val marketableLimit = request.isMarketableLimit(quote)
        if (request.kind == OrderKind.STOP) {
            require(if (request.side == Side.BUY) entry > quote.ask else entry < quote.bid) {
                if (restingOnly) CROSSED_ORDER_PRICE else "突破入场方向或距离无效"
            }
        }
        // Standalone protection edits must not turn a resting exit into an immediate fill.
        require(!restingOnly || !marketableLimit) { CROSSED_ORDER_PRICE }
        entryProtectionError(spec.instrument, request, quote)?.let { errorArgument(it) }
        if (!modifying && (request.stopLoss != null || request.takeProfit != null)) require(accountFlows[accountId]?.value?.positions?.none { it.symbol == request.symbol } != false) { "该合约已有净仓，不能再叠加括号保护" }
        val warnings = mutableListOf("盈亏按合约价值估算，未扣手续费。手续费、保证金和最终成交以 Rithmic / FCM 为准")
        if (marketableLimit) warnings.add(MARKETABLE_LIMIT_WARNING)
        if (request.kind == OrderKind.MARKET && (request.stopLoss != null || request.takeProfit != null)) warnings.add("市价单的括号保护按实际成交价加减相同 tick 数生成，实际 SL/TP 价位可能与输入不同")
        // The rate is per fill, so one lot in and out pays it twice.
        val commission = rmsBooks.value[accountId]?.products?.get(rmsRoot(spec.productCode, request.symbol))?.commissionMicros
        OrderPreview(entry, feesMicros = commission?.let { checkedMultiply(checkedMultiply(it, 2), request.lotsHundredths / 100) } ?: 0,
            stopLossPnlMicros = request.stopLoss?.let { grossPnl(spec.instrument, request.side, request.lotsHundredths, entry, it) },
            takeProfitPnlMicros = request.takeProfit?.let { grossPnl(spec.instrument, request.side, request.lotsHundredths, entry, it) },
            quoteRevision = market.value.revision, marginKnown = false, feesKnown = commission != null, warnings = warnings)
    } catch (e: IllegalArgumentException) { OrderPreview(null, errors = listOf(safeRithmicMessage(e.message ?: "订单无效")), marginKnown = false, feesKnown = false) }

    /**
     * Only the desktop follower calls this after comparing its own fills and net position.
     * Rithmic position and execution streams can arrive in either order. Never infer a copied
     * increase from PnL alone. A true result schedules verification, not an acknowledgement.
     */
    suspend fun confirmCopiedGrowth(accountId: String, before: AccountSnapshot, symbol: String, orderId: String,
                                    fence: CopyWriteFence? = null): Boolean = lock.withLock {
        if (fence?.allowsSend() == false) return@withLock false
        val key = accountId to orderId
        val confirmed = copiedBaskets[key] ?: return@withLock false
        val after = accountFlows[accountId]?.value ?: return@withLock false
        if (!canResize(accountId, copying = true) || before.accountId != accountId || !before.holdingsComplete || !after.holdingsComplete)
            return@withLock false
        val old = before.positions.singleOrNull { it.symbol == symbol } ?: return@withLock false
        val position = after.positions.singleOrNull { it.symbol == symbol } ?: return@withLock false
        if (position.id != old.id || position.side != old.side || position.lotsHundredths <= old.lotsHundredths ||
            !old.protectionEditable || (old.stopLossOrderId == null && old.takeProfitOrderId == null)) return@withLock false
        val previous = before.executions.filter { it.symbol == symbol }.associateBy { it.id }
        val current = after.executions.filter { it.symbol == symbol }.associateBy { it.id }
        if (previous.any { (id, fill) -> current[id] != fill }) return@withLock false
        val added = current.filterKeys { it !in previous }.values
        if (added.isEmpty() || added.any { !it.sideKnown || it.orderId != orderId || it.side != position.side || it.lotsHundredths <= 0 } ||
            added.sumOf { it.lotsHundredths } != position.lotsHundredths - old.lotsHundredths) return@withLock false
        val cumulative = current.values.filter { it.orderId == orderId }.sumOf { it.lotsHundredths }
        if (cumulative <= confirmed) return@withLock false
        copiedBaskets[key] = cumulative
        protectionResizer.changed(before, after, position.id, followGrowth = true, fence = fence,
            priorCoverage = (old.lotsHundredths + confirmed).takeIf { confirmed > 0L },
            copyReady = { copyAccess().allows(accountId) })
        true
    }

    private fun canResize(account: String, copying: Boolean = false) = connected && !connecting && !synchronizing && !stopped &&
        accountInfos.any { it.id == account && !it.readOnly } &&
        (unknownCommands.isEmpty() || copying && unknownCommands.all { it in awaiting && awaiting[it]?.account != account })

    private val protectionResizer: ProtectionResizer = ProtectionResizer(scope, lock,
        { accountFlows[it]?.value }, { canResize(it) && awaiting.isEmpty() },
        linked = { account, legs ->
            val family = orders[legs.first().id]?.protectionFamily
            family != null && legs.all { leg ->
                val raw = orders[leg.id]
                raw != null && raw.accountId == account && raw.active && !raw.commandInFlight &&
                    raw.protectionFamily == family && raw.quantity == leg.request.lotsHundredths / 100 &&
                    raw.filled == leg.filledLotsHundredths / 100 &&
                    when (raw.priceType) {
                        RithmicEnums.PRICE_STOP_MARKET -> raw.triggerPrice != null
                        RithmicEnums.PRICE_STOP_LIMIT -> raw.triggerPrice != null && raw.price != null
                        RithmicEnums.PRICE_LIMIT -> !raw.isStop && raw.price != null
                        else -> false
                    }
            }
        }, modify = ::resizeProtection, warn = { account, note ->
            val detail = marketAdds.onResizeWarning(accountFlows[account]?.value, note)
            localEvents[account] = (localEvents[account].orEmpty() + ActivityEvent(now(), detail)).takeLast(200)
            rebuild()
        })

    private suspend fun resizeProtection(change: ProtectionShrink): TradeResult =
        command(change.account,change.requestId,"resize:${change.order.id}:${change.total}") {
            val copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null
            val raw = lock.withLock {
                require(protectionResizer.valid(change) && (if (copying) copyAccess().allows(change.account) else canResize(change.account))) { "保护单或仓位已变化" }
                orders.getValue(change.order.id)
            }
            sendWrite(change.account,change.requestId,"resize",raw.basketId,Rt.REQUEST_MODIFY_ORDER,
                raw.symbol,null,raw.sequence, resize = change, original = raw) { placement ->
                string(Rf.FCM_ID, fcmId); string(Rf.IB_ID, ibId); string(Rf.ACCOUNT_ID, raw.accountId)
                string(Rf.BASKET_ID, raw.basketId); string(Rf.SYMBOL, raw.symbol); string(Rf.EXCHANGE, raw.exchange)
                int32(Rf.QUANTITY, change.total.toInt()); int64(Rf.QUANTITY_64, change.total)
                int32(Rf.PRICE_TYPE, raw.priceType)
                if (raw.priceType != RithmicEnums.PRICE_LIMIT) double(Rf.TRIGGER_PRICE, requireNotNull(raw.triggerPrice))
                if (raw.priceType != RithmicEnums.PRICE_STOP_MARKET) double(Rf.PRICE, requireNotNull(raw.price))
                int32(Rf.MANUAL_OR_AUTO, placement)
            }
        }

    private suspend fun command(accountId: String, requestId: String, signature: String, action: suspend () -> TradeResult): TradeResult = commandLock.withLock {
        val key = "$accountId/$requestId"
        results[key]?.let { return@withLock if (it.first == signature) it.second else TradeResult(false, "同一请求 ID 不可用于不同指令") }
        val result = try {
            require(requestId.length in 1..50 && requestId.all { it.isLetterOrDigit() || it == '-' }) { "请求 ID 无效" }
            val context = currentCoroutineContext()
            val copying = context[CopyOrderOrigin.Key] != null
            val exit = context[CopyLiquidation]?.takeIf { signature.startsWith("close:") || signature.startsWith("cancel:") }
            require(if (copying) copyReady(accountId, exit)
                else connected && !connecting && !synchronizing && unknownCommands.isEmpty() && awaiting.isEmpty()) { market.value.statusMessage }
            require(accounts.any { it.id == accountId }) { "账户不在当前登录中" }
            action()
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: IllegalArgumentException) { TradeResult(false, safeRithmicMessage(e.message ?: "请求无效")) }
        catch (_: Exception) { TradeResult(false, "操作未完成，请刷新账户状态后核对") }
        results[key] = signature to result
        lock.withLock {
            localEvents[accountId] = ((localEvents[accountId] ?: emptyList()) + ActivityEvent(now(), result.message)).takeLast(200)
            rebuild()
        }
        result
    }

    /** [label] is the user tag the request's orders carry, by which their notifications settle it. */
    private suspend fun sendWrite(account: String, requestId: String, kind: String, entity: String?, template: Int, symbol: String, expectedPrice: Long?,
        baselineSequence: String? = null, label: String = tag(requestId), resize: ProtectionShrink? = null,
        original: RithmicOrder? = null, entry: OrderRequest? = null, entrySize: Long? = null, encode: ProtoWriter.(placement: Int) -> Unit): TradeResult {
        // Capture the origin before handing encoding to the plant. OCO has one placement field per leg.
        val copied = currentCoroutineContext()[CopyOrderOrigin.Key] != null
        val exit = currentCoroutineContext()[CopyLiquidation]?.takeIf { copied && (kind == "close" || kind == "cancel") }
        val placement = if (resize != null || copied)
            RithmicEnums.PLACEMENT_AUTO else RithmicEnums.PLACEMENT_MANUAL
        val build: ProtoWriter.() -> Unit = { encode(placement) }
        val plant = orderPlant ?: return TradeResult(false, "订单连接不可用")
        val key = "$account/$requestId"
        var add = lock.withLock {
            pf?.touch(account)
            awaiting[key] = Awaiting(account, kind, entity, label, now(), expectedPrice, baselineSequence, symbol, resize?.total ?: entrySize)
            publish()
            if (!copied && template == Rt.REQUEST_NEW_ORDER && entry?.kind == OrderKind.MARKET)
                accountFlows[account]?.value?.let { marketAdds.begin(it, entry) }
            else null
        }
        val copyFence = currentCoroutineContext()[CopyWriteFence]
        var blockedBeforeSend = false
        return try {
            val reply = if (copyFence != null || copied && resize == null) plant.checkedRequest(template, 20_000, {
                lock.withLock {
                    val ready = if (copied) copyAccess().allows(account, exit, key) &&
                        accountInfos.any { it.id == account && !it.readOnly } else canResize(account)
                    val allowed = orderPlant === plant && ready && marketReady && key in awaiting && copyFence?.allowsSend(kind) != false
                    blockedBeforeSend = !allowed
                    allowed
                }
            }, build)
            else if (resize == null) plant.request(template, 20_000, build)
            else plant.checkedRequest(template, 20_000, {
                lock.withLock {
                    val allowed = orderPlant === plant && key in awaiting &&
                        (if (copied) copyAccess().allows(account, registering = key) else canResize(account)) &&
                        orders[resize.order.id] == original && protectionResizer.valid(resize)
                    if (allowed) protectionResizer.dispatched(resize)
                    allowed
                }
            },build)
            if (reply.isEmpty()) throw RithmicRemoteException("empty", "缺少服务器回执")
            // The server sends the basket id on a part ahead of the terminal one.
            val basket = reply.firstNotNullOfOrNull { part -> part.str(Rf.BASKET_ID)?.trim()?.takeIf { it.isNotEmpty() } }
            lock.withLock {
                if (resize != null) awaiting[key]?.let { awaiting[key] = it.copy(resizeAccepted = true) }
                if (kind == "place" || kind == "protect") {
                    // The order notification can beat this reply and settle the wait by its client tag already.
                    if (basket == null && key in awaiting) throw RithmicRemoteException("basket", "缺少订单回执 ID，无法确认结果")
                    awaiting[key]?.let { awaiting[key] = it.copy(entity = basket) }
                    add?.let { book ->
                        val id = basket ?: orders.values.singleOrNull { it.accountId == account &&
                            it.symbol == symbol && it.userTag == label && !it.isProtectionLeg }?.basketId
                        if (id != null && orderPlant === plant && !synchronizing) {
                            marketAdds.receipt(book, id, requireNotNull(entry).lotsHundredths)
                            add = null
                            accountFlows[account]?.value?.let { marketAdds.check(it, symbol, protectionResizer) }
                        }
                    }
                    if (copied && kind == "place" && basket != null && orderPlant === plant && !synchronizing) {
                        copiedBaskets[account to basket] = 0L
                        if (copiedBaskets.size > 1024) copiedBaskets.remove(copiedBaskets.keys.first())
                    }
                }
                reconcile(); publish()
            }
            TradeResult(true, "Rithmic 已受理，最终结果以服务器订单/仓位更新为准", basket ?: entity)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { lock.withLock { if (key in awaiting) unknownCommands.add(key); publish() } }
            throw cancel
        } catch (error: RithmicRemoteException) {
            if (blockedBeforeSend) {
                lock.withLock {
                    awaiting.remove(key)
                    soundIntents.remove(label)
                    publish()
                }
                return TradeResult(false, "跟单状态已变化，指令未发送", outcome = CommandOutcome.NOT_SENT)
            }
            val certainRejection = error.code !in setOf("closed", "empty", "basket", "timeout")
            val confirmed = lock.withLock {
                if (certainRejection && kind == "place") pf?.invalidate(account)
                if (certainRejection) awaiting.remove(key) else if (key in awaiting) unknownCommands.add(key)
                publish()
                !certainRejection && key !in awaiting
            }
            when {
                certainRejection -> TradeResult(false, "Rithmic 拒绝：${safeRithmicMessage(error.message ?: "请求被拒绝")}")
                confirmed -> TradeResult(true, "服务器已确认该指令；未重发", entity)
                else -> TradeResult(false, "交易结果未知，未自动重试。请在 R | Trader 核对，当前会话已暂停发送交易指令。", outcome = CommandOutcome.UNKNOWN)
            }
        } catch (_: Exception) {
            lock.withLock { if (key in awaiting) unknownCommands.add(key); publish() }
            TradeResult(false, "交易结果未知，未自动重试。请在 R | Trader 核对，当前会话已暂停发送交易指令。", outcome = CommandOutcome.UNKNOWN)
        } finally {
            add?.let { pending ->
                withContext(NonCancellable) {
                    lock.withLock {
                        marketAdds.receipt(pending, null, 0L)
                        accountFlows[account]?.value?.let { marketAdds.check(it, symbol, protectionResizer) }
                    }
                }
            }
        }
    }

    /** Caller holds the lock. */
    private fun reconcile(fullSnapshot: Boolean = false) {
        val completed = awaiting.filter { (_, wait) ->
            when (wait.kind) {
                "place", "protect" -> orders.values.any { it.accountId == wait.account && (wait.entity != null && it.basketId == wait.entity || it.userTag == wait.tag) }
                "resize" -> orders[wait.entity]?.let { order ->
                    !order.active || (!order.commandInFlight && order.accountId == wait.account && order.quantity == wait.resizeTotal)
                } ?: fullSnapshot
                "modify" -> orders[wait.entity]?.let { order ->
                    val price = order.price ?: order.triggerPrice
                    if (wait.resizeTotal != null) !order.active || (!order.commandInFlight && order.accountId == wait.account &&
                        order.quantity == wait.resizeTotal && price != null && specs[order.symbol]?.scale?.units(price) == wait.expectedPrice)
                    else !order.active || (order.sequence != null && order.sequence != wait.baselineSequence) ||
                        (wait.expectedPrice != null && price != null && specs[order.symbol]?.scale?.units(price) == wait.expectedPrice)
                } ?: fullSnapshot
                "bracket-stop" -> fullSnapshot || orders[wait.entity]?.active == false || brackets[wait.entity]?.stopTicks == wait.expectedPrice
                "bracket-target" -> fullSnapshot || orders[wait.entity]?.active == false || brackets[wait.entity]?.targetTicks == wait.expectedPrice
                "cancel" -> orders[wait.entity]?.let { !it.active } ?: fullSnapshot
                "close" -> positions[wait.account to wait.entity]?.let { it.net == 0L } ?: fullSnapshot
                else -> false
            }
        }.keys
        completed.forEach { key ->
            val wait = awaiting.remove(key)!!
            unknownCommands.remove(key)
            attemptedRecovery.remove(key)
            results[key]?.let { (signature, result) ->
                if (result.outcome == CommandOutcome.UNKNOWN) results[key] = signature to TradeResult(true, "服务器状态已确认；未重发指令", wait.entity)
            }
        }
        // Nothing is left to confirm for a command the server has already settled.
        unknownCommands.retainAll(awaiting.keys)
    }

    private fun tag(id: String) = "UT-$id"
    private fun errorArgument(message: String): Nothing = throw IllegalArgumentException(message)
}
