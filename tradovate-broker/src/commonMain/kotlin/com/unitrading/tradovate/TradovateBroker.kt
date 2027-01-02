package com.unitrading.tradovate

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.time.Clock

/** Initial history depth and cache window: twice the largest indicator period (1000). */
const val CHART_BARS = 2500

private const val SWITCH_SETTLE_MS = 32L
private const val FEE_BURST_MS = 35L
private const val PENDING_BRACKETS_LOCKED = "该挂单的止损/止盈关联未确认、属于 ATM 或正在处理，暂不可修改"
private const val REMOVE_BY_CANCEL = "这里不能移除止损/止盈；要去掉一条，请撤销它的挂单"
/** How long adding the second protection line waits for the server to show the first one cancelled before giving up. */
private const val REPLACE_WAIT_MS = 10_000L

/** Server-authoritative adapter. No remote order is executed by the local demo engine. */
class TradovateBroker(
    private var credentials: TradovateSession,
    private val wire: TradovateWire = KtorTradovateWire(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val onSessionRenewed: suspend (TradovateSession) -> Unit = {},
    private val candleCacheStore: CandleCacheStore? = null,
    private val chartCacheBars: Int = CHART_BARS,
    private val chartCacheCapacity: Int = chartCacheBars,
    private val automaticHistoryLimit: Int = Int.MAX_VALUE,
    private val sharedHistoryScheduler: HistoryReplayScheduler? = null,
    // Legacy opt-in for this environment's default API only. It cannot enable items on an organization host.
    private val verifiedFillFeeItemsHost: String? = null,
    private val budgets: TradovateRequestBudgets = TradovateRequestBudgets.shared,
    private val budgetStore: ApiBudgetStore? = null,
    copyExecutionReports: Boolean = false,
    fundedNextStore: FundedNextStore? = null,
) : BrokerPlugin, CopyTradingAccess, RegularChartHistory, SessionRangeChartFeed, ContinuousContractBinding, AnalyticsHistoryProvider {
    override val descriptor = BrokerDescriptor("tradovate-${credentials.environment.wire}-${credentials.userId}",
        "Tradovate ${credentials.environment.wire.replaceFirstChar(Char::uppercaseChar)}", "服务器行情与净额期货账户", credentials.environment == TradovateEnvironment.DEMO,
        if (credentials.environment == TradovateEnvironment.DEMO) BrokerEnvironment.REMOTE_DEMO else BrokerEnvironment.LIVE)
    override val capabilities = BrokerCapabilities(hedging = false, resynchronize = true,
        addProtection = false, removeProtection = false, atomicProtectionEdit = false, modifyOrderQuantity = true, ocoProtection = true,
        tradingDayPnl = true, secondHistory = true, allowLocalPnlRules = false)
    private val mutableCatalog = MutableStateFlow(BrokerCatalog(emptyList(), emptyList()))
    override val catalog: StateFlow<BrokerCatalog> = mutableCatalog.asStateFlow()
    override val instruments get() = catalog.value.instruments
    override val accounts get() = catalog.value.accounts
    override val continuousContractBinding: ContinuousContractBinding get() = this
    private val mutableMarket = MutableStateFlow(MarketSnapshot(connected = false, tradingReady = false, statusMessage = "尚未连接"))
    override val market: StateFlow<MarketSnapshot> = mutableMarket.asStateFlow()
    private val alertQuotes = QuoteEvents()
    override val quoteEvents = alertQuotes.events
    override val quoteConnection = alertQuotes.connection
    private val tradeEvents = MutableSharedFlow<TradeFill>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val tradeFills = tradeEvents.asSharedFlow()
    private val mutableOrderFlow = MutableStateFlow(OrderFlowSnapshot())
    override val orderFlow: StateFlow<OrderFlowSnapshot> = mutableOrderFlow.asStateFlow()
    private val tape: SharedTradeFeed = SharedTradeFeed(MarketProvider.TRADOVATE, scope, catalog, now,
        hours = { symbol -> market.value.sessionCalendar?.byContract?.get(symbol).orEmpty() }) {
        scope.launch { syncTradeCharts() }
    }
    override val marketData: MarketDataSource get() = tape
    private val tapeSyncLock = Mutex()
    private val tapeChannels = mutableMapOf<String, TradovateTape>()
    private val tapePages = mutableMapOf<String, TradovateTapePage>()
    private val tapeCharts = mutableMapOf<TradeStream, List<JsonPrimitive>>()
    private val domSyncLock = Mutex()
    private var requestedDom: String? = null
    private var domRevision = 0L
    private var activeDom: String? = null
    private var subscribedDom: String? = null
    private var domTimeMs: Long? = null
    private val tradeFillTracker = TradeFillTracker()
    private var accountFlows = emptyMap<String, MutableStateFlow<AccountSnapshot>>()
    private var incompleteAccounts = emptySet<String>()
    private val book = EntityBook()
    private val copyCancels = if (copyExecutionReports) CopyCancellationBook() else null
    private var authorizedAccounts = emptySet<Long>()
    private val lock = Mutex()
    private val metadataEntityLocks = mutableMapOf<Pair<String, Long>, Mutex>()
    private val metadataContractLocks = mutableMapOf<Long, Mutex>()
    private data class InstrumentSearch(val fetchedAt: Long, val ids: List<Long>)
    private val instrumentSearchLocks = mutableMapOf<String, Mutex>()
    private val instrumentSearches = mutableMapOf<String, InstrumentSearch>()
    private val commandLock = Mutex()
    private val synchronizationLock = Mutex()
    private val restQueue = TradovateRestQueue(budgets.timeSource)
    internal val apiBudget = budgets.acquire(credentials)
    private val capacityLock = apiBudget.capacityLock
    private val released = MutableStateFlow(false)
    val apiUsage: StateFlow<ApiUsage> = apiBudget.state
    private val unresolvedWrite = MutableStateFlow(false)
    val tradeResultUnknown: StateFlow<Boolean> = unresolvedWrite.asStateFlow()

    /** Preserve the first queue boundary across account, broker and REST locks. */
    suspend fun tradeQueueContext(): CoroutineContext =
        currentCoroutineContext()[TradeQueueStamp]?.takeIf { it.owner === apiBudget } ?: apiBudget.tradeStamp()
    private var deferredFees = false
    private var deferredEntities = false
    private data class FinancialSnapshot(val values: JsonObject, val dailyPnl: DailyPnl?, val received: Long)
    private val financials = mutableMapOf<Long, FinancialSnapshot>()
    private val balanceSlots = Semaphore(4)
    private var financialGeneration = 0L
    private val financialVersions = mutableMapOf<Long, BalanceVersion>()
    private val pendingBalanceAccounts = linkedSetOf<Long>()
    private var balanceSleeping = false
    private var balanceInFlight = 0
    private var balanceGroups = 0
    private var balanceWaiters = 0
    private val balancePause = BalancePause()
    private val fillFees = mutableMapOf<Long, Long?>()
    private var historyDetailsJob: Job? = null
    private var historyDetailsRevision = 0L
    private val feeReads = FeeReadPolicy()
    private val feeLedger = FeeLedger(fillFees, book)
    private var historyGeneration = 0L
    private var historyHydrationPending = false
    private var feePublicationPending = false
    private var feeFlight: FeeBatch? = null
    private val contractSpecs = mutableMapOf<Long, Instrument>()
    private data class ContinuousRoute(val productId: Long, val spec: Instrument, val checkedAt: Long? = null, val validUntil: Long = 0)
    private var continuousRoutes = emptyMap<String, ContinuousRoute>()
        set(value) {
            field = value
            capacityChanged()
        }
    private val continuousLocks = mutableMapOf<String, Mutex>()
    private data class MatchingMonth(val id: Long, val maturityId: Long, val symbol: String, val expiry: Long)
    /** One login/manual check per alias, with bounded recovery of interrupted reads. */
    private val matchAttempts = mutableMapOf<String, MatchAttempt>()
    private val manualMatches = MatchFlights<String, Unit>()
    private val calendarReads = MatchFlights<Pair<TradovateSocket, List<Long>>, List<JsonObject>>()
    private val dailyReads = MatchFlights<DailyReadKey, DailyFingerprint>()
    private val dailyCache = DailyMatchCache()
    private val quoteIssues = mutableMapOf<String, String>()
    private val pendingMarket = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val marketRecovery = pendingMarket.asStateFlow()

    // Only local symbol names and normalized paths are published, never server text.
    private fun publishMarketWaits() {
        val rows = mutableMapOf<String, MutableSet<String>>()
        for ((symbol, state) in matchAttempts) if (state.route != null && state.retryAt != null)
            rows.getOrPut(state.route) { mutableSetOf() }.add(symbol)
        if (deferredChartStarts.isNotEmpty())
            rows.getOrPut("md/getChart") { mutableSetOf() }.addAll(deferredChartStarts.map { it.first })
        deferredQuoteRoute?.let { rows.getOrPut(it) { mutableSetOf() } }
        pendingMarket.value = rows
    }
    // Missing demand only, never a queue of old WS frames, orders or ticket values.
    private val deferredChartStarts = mutableSetOf<Pair<String, Timeframe>>()
    private var deferredQuoteRoute: String? = null
    private val recoveringQuoteNames = mutableSetOf<String>()
    private val dailyMatchRoutes = setOf("md/getChart", "tradingSession/ldeps", "contractMaturity/deps", "contract/ldeps")
    private fun needsMatchRoute(symbol: String, path: String): Boolean =
        path in dailyMatchRoutes && (path != "tradingSession/ldeps" || CmeTradingCalendars.schedule(symbol)?.covers(now()) != true)

    // Cancellable per-symbol reviews keep the currently usable route while evidence is fetched.
    private val dailyMatchGenerations = mutableMapOf<String, Long>()
    private val realTimeQuoteSymbols = mutableSetOf<String>()
    private val continuousResolutionSlots = Semaphore(2)
    // Independent price-based products progress concurrently; global REST pacing still applies.
    private val priceResolutionSlots = PrioritySlots(4)
    private val priceQuoteSlots = Semaphore(4)
    private val volumeSlots = PrioritySlots(HistoryReplayScheduler.DAILY_MATCH_LIMIT)
    // History reads can overlap; a cleanup must never cancel another read's pending IDs twice.
    private val chartCancelLock = Mutex()
    private val continuousEvidenceSaveLock = Mutex()
    private var continuousJob: Job? = null
    private val volumeCharts = mutableMapOf<String, DailyVolumeHistory>()
    private val continuousEvidence = ContinuousEvidence(candleCacheStore, "continuous-v1-${credentials.environment.wire}-${credentials.userId}")
    private val discardedCharts = mutableSetOf<String>()
    private val localEvents = mutableMapOf<String, List<ActivityEvent>>()
    private var quotes = emptyMap<String, Quote>()
    private var displaySessions = emptyMap<String, List<CmeElectronicSession>>()
    private data class QuoteSides(val bid: Long?, val ask: Long?, val time: Long, val bidTime: Long?, val askTime: Long?, val lastTrade: Long?, val settlement: Long?)
    private val quoteSides = mutableMapOf<String, QuoteSides>()
    private var history = emptyMap<Pair<String, Timeframe>, List<Candle>>()
    private var weeklyViews = emptyMap<String, Lazy<List<Candle>>>()
    // v2: older entries stopped at the first page, about a month of intraday bars, and a cached series only ever grows at its end.
    private var candleCache = CandleCache(candleCacheStore, "v2-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
    private val cachedHistory = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    private val dirtyHistory = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    private var regularCache = CandleCache(candleCacheStore, "rth-chi0830-1515-v1-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
    private data class RegularTargets(val visible: List<Pair<String, Timeframe>> = emptyList(),
        val prefetch: List<Pair<String, Timeframe>> = emptyList()) {
        val all = (visible + prefetch).distinct()
    }
    private val regularTargets = MutableStateFlow(RegularTargets())
    private val regularSeries = mutableMapOf<Pair<String, Timeframe>, RegularSeries>()
    private val regularRetryAt = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val minuteRecoveryJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val regularDirty = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    private val mutableRegularHistory = MutableStateFlow<Map<Pair<String, Timeframe>, List<Candle>>>(emptyMap())
    override val regularHistory = mutableRegularHistory.asStateFlow()
    private var cacheSaveJob: Job? = null
    private var cacheRevision = 0L
    private val chartWatchLock = Mutex()
    // Also protected by chartWatchLock. Never park an unfinished backfill, an extended
    // series, or a symbol for which chart removal would change quote demand.
    private val retiringCharts = linkedMapOf<Pair<String, Timeframe>, Job>()
    private val historyScheduler = sharedHistoryScheduler ?: HistoryReplayScheduler()
    private val historyLeases = mutableMapOf<String, Pair<TradovateSocket, List<HistoryReplayScheduler.Lease>>>()
    // Only bounded, history-only reads may share a result. Never share a live subscription,
    // a different socket generation, or a daily fingerprint with these reads.
    private data class HistoryKey(val socket: TradovateSocket, val symbol: String, val frame: Timeframe,
        val start: Long, val end: Long)
    private class HistoryDemand(val origin: ApiSource, val rank: () -> Int)
    private class HistoryRead(val pine: Boolean) {
        lateinit var task: Deferred<Result<HistoricalRangeResult>>
        // Written by the sole reader before its Deferred completes. Retiring an unacknowledged
        // subscription cancels that Deferred too, so a live caller needs the original failure.
        var ackTimedOut = false
        val callers = MutableStateFlow<List<HistoryDemand>>(emptyList())
        fun rank() = callers.value.minOfOrNull { it.rank() } ?: 2
        fun source() = callers.value.filterNot { it.origin == ApiSource.PRELOAD }.minByOrNull { it.rank() }?.origin
            ?: ApiSource.PRELOAD
    }
    private val historyReads = mutableMapOf<HistoryKey, HistoryRead>()
    private data class HistoryFocus(val symbol: String, val timeframe: Timeframe?, val range: RangeSeries?)
    private val focusedHistory = MutableStateFlow<HistoryFocus?>(null)
    private val foregroundHistory = MutableStateFlow(true)
    override fun focusHistory(symbol: String, timeframe: Timeframe?, range: RangeSeries?) {
        foregroundHistory.value = true
        focusedHistory.value = HistoryFocus(symbol, timeframe?.tradovateChartSource(), range)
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
        return if (focus == null && watched.firstOrNull() == series || focus != null && focus.range == null &&
            focus.symbol == series.first && focus.timeframe == series.second) 0 else 1
    }
    private fun rangePriority(series: RangeSeries): Int = if (foregroundHistory.value && focusedHistory.value?.range == series) 0 else 1
    /** Called under lock. A completed history does not terminate its separate live subscription. */
    private fun retireHistoryLease(key: String?) {
        if (key == null) return
        historyLeases.remove(key)?.second?.let { leases -> scope.launch { leases.forEach { it.release() } } }
    }
    private suspend fun retireHistorySocket(socket: TradovateSocket) {
        val leases = lock.withLock {
            rangeReads.filterKeys { it.socket === socket }.values.forEach { it.task.cancel() }
            historyReads.filterKeys { it.socket === socket }.values.forEach { it.task.cancel() }
            val matching = historyLeases.filterValues { it.first === socket }
            matching.keys.forEach(historyLeases::remove)
            matching.values.flatMap { it.second }
        }
        leases.forEach { it.release() }
    }
    private val cancelledChartIds = mutableSetOf<String>()
    private val pendingChartCancellations = mutableMapOf<String, JsonPrimitive>()
    private var chartCancellationRetry: Job? = null
    private fun retryChartCancellations(socket: TradovateSocket) {
        if (chartCancellationRetry?.isActive == true) return
        chartCancellationRetry = scope.launch {
            while (!stopped && marketReady && marketSocket === socket) {
                delay(3_000)
                val ids = lock.withLock { pendingChartCancellations.values.toList() }
                if (ids.isEmpty()) return@launch
                cancelExtraCharts(socket, ids, retry = true)
            }
        }
    }
    private val chartBackfillJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private class ChartPage(val series: Pair<String, Timeframe>, var load: ChartLoad, val startedAt: Long,
        val liveOnly: Boolean, val historyOnly: Boolean, var ended: Boolean = false,
        val sourceSymbol: String = series.first) {
        var lastHistoryAt = startedAt
        var lastLiveAt: Long? = null
        var nextRepairAt = 0L
        var repairCount = 0
        var nativeTail: NativeChartTail? = null
        var snapshotRetired = false
        var confirmedColdStart: Long? = null
        fun regularMinutes(): List<Candle> {
            if (series.second.isSeconds && load.detachedWindow) return load.visibleCandles()
            if (load.failed || load.extended) return emptyList()
            if (load.complete) return load.candles
            val first = confirmedColdStart ?: return emptyList()
            val minutes = load.candles
            val at = minutes.binarySearchBy(first) { it.timeMs }
            return minutes.subList(if (at < 0) -at - 1 else at, minutes.size)
        }
    }
    private data class ChartChannel(val wireId: JsonPrimitive, val page: ChartPage, val historical: Boolean, val shared: Boolean)
    private val charts = mutableMapOf<String, ChartChannel>()
    private val rangeTargets = MutableStateFlow(emptySet<RangeSeries>())
    private val mutableRangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
    override val rangeCharts = mutableRangeCharts.asStateFlow()
    // Stream identity is the live generation. Day (including session bounds) and the
    // exact immutable boundary describe every page and its overlap/revision checks.
    private data class RangeKey(
        val socket: TradovateSocket, val login: TradovateSocket?, val accounts: Set<Long>,
        val stream: TradovateRangeStream, val instrument: Instrument?,
        val day: CmeElectronicSession?, val boundary: List<RangeCandle>
    )
    private class RangeRead(val task: Deferred<List<RangeCandle>?>, var callers: Int = 0)
    private val rangeReads = mutableMapOf<RangeKey, RangeRead>()
    private val rangeSubscriptions = mutableMapOf<RangeSeries, TradovateRangeStream>()
    private val rangeChannels = mutableMapOf<String, TradovateRangeStream>()
    private val rangePageChannels = mutableMapOf<String, TradovateRangeStream>()
    private var rangeCache = RangeHistoryCache(candleCacheStore, "tradovate-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
    // Arrival times, not candle timestamps: the latter stay fixed throughout the bar.
    private val continuousChartProgress = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val continuousChartLiveBar = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val continuousChartRetryAfter = mutableMapOf<Pair<String, Timeframe>, Long>()
    /** Series read whole in the background so that their charts open from the cache, most wanted first. */
    private val preloadTargets = MutableStateFlow<List<Pair<String, Timeframe>>>(emptyList())
    private val preloadWake = Channel<Unit>(2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private fun wakePreload() { repeat(2) { preloadWake.trySend(Unit) } }
    private var preloadJob: Job? = null
    /** Work is keyed by series and session type; at most two background readers run per connection. */
    private val preloadRunning = mutableMapOf<Pair<Pair<String, Timeframe>, Boolean>, Job>()
    private val preloadDeepRunning = mutableSetOf<Pair<String, Timeframe>>()
    private val preloadDeepPending = mutableSetOf<Pair<String, Timeframe>>()
    private val preloadDeepRetryAt = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val preloadRetryAt = mutableMapOf<Pair<String, Timeframe>, Long>()
    private val preloadFailures = mutableMapOf<Pair<String, Timeframe>, Int>()
    private var preloadFailureStreak = 0
    private var preloadPausedUntil = 0L
    private class PreloadPage(val load: ChartLoad, val historyOnly: Boolean, val strictHistory: Boolean) {
        val ended = CompletableDeferred<Unit>()
        var historicalKey: String? = null
        var shared = false
    }
    private val preloadCharts = mutableMapOf<String, PreloadPage>()
    private val earlyCharts = mutableListOf<JsonObject>()
    private var earlyChartOverflow = 0L
    private val subscribedQuotes = mutableSetOf<String>()
    private var accountSocket: TradovateSocket? = null
    private var marketSocket: TradovateSocket? = null
    private var connected = false
    private var marketReady = false
    private data class CacheResetState(val active: Boolean = false, val symbols: Set<String>? = emptySet())
    private val cacheResetState = MutableStateFlow(CacheResetState())
    private val cacheResetting get() = cacheResetState.value.active
    private fun isResetting(symbol: String): Boolean {
        val state = cacheResetState.value
        return state.active && (state.symbols == null || symbol in state.symbols)
    }
    private var synchronizing = true
    private var connecting = false
    private var stopped = false
    private var problem = "正在连接 Tradovate"
    private val queuedEvents = mutableListOf<JsonObject>()
    private var budgetClock: Job? = null
    private var maintenance: Job? = null
    private val watchJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private var reconnectJob: Job? = null
    private var metadataJob: Job? = null
    private var balanceJob: Job? = null
    private var recoveryJob: Job? = null
    /** Every chart series kept live. The first is the chart the user works on: it is served first and owns the leader check. */
    private var watched: List<Pair<String, Timeframe>> = emptyList()
    private var pineSeries = emptySet<Pair<String, Timeframe>>()
    private val watching: Pair<String, Timeframe>? get() = watched.firstOrNull()
    private var quoteWatchSymbols = emptySet<String>()
    private var quoteWatchJob: Job? = null
    private val quoteWatchJobs = mutableMapOf<String, Job>()
    private val quoteDiscoverySlots = PrioritySlots(3)
    private val results = mutableMapOf<String, Pair<String, TradeResult>>()
    private val unknownCommands = mutableSetOf<String>()
    // commandLock serializes writes. A queued write keeps the UI busy but has no
    // server outcome to reconcile and cannot trigger the 30 s recovery timer.
    private var queuedWrite: String? = null
    private val awaiting = mutableMapOf<String, Awaiting>()
    private val attemptedRecovery = mutableSetOf<String>()
    private data class Awaiting(val account: String, val kind: String, val entity: Long?, val tag: String, val started: Long,
        val baselineVersion: Long = 0, val priceKey: String? = null, val expectedPrice: Long? = null,
        val baselinePositionId: Long? = null, val resizeTotal: Long? = null, val resizeAccepted: Boolean = false)

    suspend fun connect(onProgress: (String) -> Unit = {}) = withContext(scope.coroutineContext.minusKey(Job)) {
        check(!stopped)
        apiBudget.restore(budgetStore)
        apiBudget.tick()
        apiBudget.checkRoute("account/list")
        lock.withLock { connecting = true; publish() }
        continuousEvidence.load(now())
        if (credentials.expiresAtMs?.let { it - now() < 120_000 } == true) renewSession(followHosts = true)
        connected = false
        marketReady = false
        continuousRoutes = continuousRoutes.mapValues { (symbol, route) ->
            if (usesContinuousPriceMatching(symbol) && (route.spec.tradeSymbol != null ||
                route.spec.tradeSymbolStatus?.startsWith("收盘价匹配") == true) && now() < route.validUntil) route
            else route.copy(checkedAt = null, validUntil = 0)
        }
        problem = "登录会话已交接，正在读取 ${credentials.environment.wire} 授权账户列表"
        onProgress(problem)
        publish()
        val discovery = discoverAccounts() as? JsonArray
            ?: throw TradovateRemoteException(0, "服务器账户列表格式无效")
        val discoveredIds = discovery.map { row ->
            (row as? JsonObject)?.long("id")?.takeIf { it > 0 }
                ?: throw TradovateRemoteException(0, "服务器账户标识无效")
        }.toSet()
        lock.withLock {
            minuteTails.clear()
            previewSymbols().forEach(::discardPreviews)
            // No index from a previous authorization may be used on the replacement connection.
            historyGeneration++
            feeLedger.clear()
            (authorizedAccounts - discoveredIds).forEach(::retireBalance)
            quotaProfiles.keys.removeAll { it.account !in discoveredIds || it != owner(it.account) }
            authorizedAccounts = discoveredIds
            // Once per authenticated Demo session. This optional read competes only as
            // background work and neither connect nor order dispatch awaits it.
            if (discoveredIds.isNotEmpty()) fundedNext?.start(identify = {
                val me = rest("GET", "auth/me", source = ApiSource.RISK_CONFIG,
                    eligible = { !stopped && apiBudget.pressure == ApiPressure.NORMAL }) as? JsonObject
                me != null && fundedNextIdentity(me, credentials.userId)
            }, onVerified = { if (!synchronizing && connected) balanceAccounts().forEach(::bindFundedNext) })
        }
        onProgress("服务器已返回 ${discoveredIds.size} 个授权账户，正在连接账户流…")
        apiBudget.checkRoute("authorize")
        lateinit var account: TradovateSocket
        account = TradovateSocket(wire.socket(credentials.hosts.socketUrl), scope, { frame -> accountEvent(frame, account) }) { message ->
            if (accountSocket === account) {
                connected = false
                problem = message
                publish()
                scheduleReconnect()
            }
        }
        account.standardHost = standardLimitHost(credentials.hosts.api)
        account.budget = apiBudget
        account.budgetStore = budgetStore
        accountSocket = account
        onProgress("正在验证账户访问令牌…")
        account.authorize(credentials.accessToken)
        onProgress("账户授权成功，正在读取完整账户快照…")
        val balances = synchronizeAccount(account, ApiSource.CONNECT)
        onProgress("已同步 ${accounts.size} 个账户，正在并行加载合约规格、资金快照和行情…")
        val metadataLoaded = coroutineScope {
            val metadata = async {
                val loaded = withTimeoutOrNull(30_000) { hydrateContracts(); true } == true
                if (instruments.isEmpty()) withTimeoutOrNull(15_000) { searchInstruments("MES") }
                loaded
            }
            launch { withTimeoutOrNull(20_000) { refreshBalances(balances) } }
            launch { connectMarket() }
            metadata.await()
        }
        val status = lock.withLock {
            if (!metadataLoaded && marketReady) problem = "账户已连接，部分合约规格加载超时；缺失规格的品种不可交易"
            if (accounts.isEmpty()) problem = "当前会话没有可访问的交易账户"
            connecting = false
            // Network maintenance ends on failed reconnect or session renewal. Keep one
            // local expiry clock for the lifetime of this broker, including offline time.
            if (!stopped && budgetClock == null) {
                budgetClock = scope.launch {
                    while (isActive && !stopped) {
                        delay(1_000)
                        apiBudget.tick()
                    }
                }
            }
            riskReader.ready(balanceAccounts())
            publish()
            problem
        }
        onProgress(status)
        watched.forEach { startWatch(it) }
        reconcileRangeCharts()
        refreshQuoteWatch()
        startPreload()
        maintenance?.cancel()
        maintenance = scope.launch {
            while (isActive && !stopped) {
                delay(1_000)
                apiBudget.save(budgetStore)
                lock.withLock {
                    if (connected && !synchronizing && !apiBudget.paused()) {
                        val resumeEntities = deferredEntities && apiBudget.permits(BudgetWork.HISTORY_DETAILS)
                        val resumeFees = deferredFees && apiBudget.permits(BudgetWork.FEE)
                        if (resumeEntities || resumeFees) {
                            if (resumeEntities) deferredEntities = false
                            if (resumeFees) deferredFees = false
                            scheduleHistoryDetails(hydrate = resumeEntities)
                        }
                    }
                    if (domTimeMs?.let { now() - it !in -5_000..15_000 } == true) {
                        domTimeMs = null
                        mutableOrderFlow.value = OrderFlowSnapshot(symbol = activeDom, connected = marketReady,
                            statusMessage = "盘口数据已过期，等待更新")
                    }
                    expireContinuousMatches()
                }
                if (apiBudget.paused()) {
                    if (mutableMarket.value.statusMessage != "429 · $BROKER_LIMIT_MESSAGE") lock.withLock { publish() }
                    continue
                }
                resumeMarketReads()
                if (quoteWatchJob?.isActive != true && lock.withLock { quoteWatchSymbols.any { symbol ->
                    quoteWatchJobs[symbol]?.isActive != true && continuousRoutes[symbol]?.spec?.tradeSymbol == null &&
                        needsContinuousCheck(symbol, force = false)
                } }) refreshQuoteWatch()
                val selected = watching
                if (selected != null && continuousJob?.isActive != true &&
                    lock.withLock { needsContinuousCheck(selected.first, force = false) }) {
                    continuousJob = scope.launch {
                        val before = continuousRoutes[selected.first]?.spec?.tradeSymbol
                        refreshContinuous(selected.first)
                        if (!usesContinuousPriceMatching(selected.first) && watching == selected && before != continuousRoutes[selected.first]?.spec?.tradeSymbol) startWatch(selected)
                    }
                }
                val recover = lock.withLock {
                    val expired = awaiting.filter { (key, wait) -> now() - wait.started >= 30_000 && key !in attemptedRecovery }.keys
                    attemptedRecovery.addAll(expired)
                    unknownCommands.addAll(expired)
                    publish()
                    expired.isNotEmpty()
                }
                if (recover && recoveryJob?.isActive != true) recoveryJob = scope.launch {
                    try { resynchronize() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { lock.withLock { problem = "重新同步失败，未重发交易指令；请重试同步或在官网核对"; publish() } }
                }
                val expiry = credentials.expiresAtMs
                if (expiry != null && expiry - now() < 120_000) {
                    try { renewSession() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        if (apiBudget.paused() || (failure as? TradovateRemoteException)?.status == PENALTY_STATUS) {
                            lock.withLock { publish() }
                            continue
                        }
                        connected = false; marketReady = false; problem = "登录会话已失效，请重新打开官方登录页"; publish(); return@launch
                    }
                }
            }
        }
    }

    override suspend fun resynchronize() = commandLock.withLock {
        check(!stopped && connected) { "账户连接已断开，请先恢复连接" }
        apiBudget.checkRoute("user/syncrequest")
        val socket = checkNotNull(accountSocket)
        problem = "正在重新读取账户状态；不会重发交易指令"
        publish()
        val balances = synchronizeAccount(socket, ApiSource.RESYNC)
        hydrateContracts()
        watching?.takeIf { it.first in continuousRoutes }?.let { if (!usesContinuousPriceMatching(it.first)) refreshContinuous(it.first, force = true); startWatch(it) }
        refreshBalances(balances)
        problem = "账户状态已重新同步"
        publish()
    }

    private suspend fun synchronizeAccount(account: TradovateSocket, source: ApiSource): List<BalanceRead> = synchronizationLock.withLock {
        lock.withLock {
            check(accountSocket === account && !stopped)
            synchronizing = true
            protectionResizer.reset()
            osoReceipts.clear()
            ocoReceipts.clear()
            riskReader.beginSync(source == ApiSource.CONNECT)
            retireCapacity(null)
            financialGeneration++
            historyGeneration++
            queuedEvents.clear()
            publish()
        }
        try {
        var snapshot = account.request("user/syncrequest", buildJsonObject {
            put("splitResponses", false)
            putJsonArray("entityTypes") {
                listOf("currency", "account", "cashBalance", "order", "orderVersion", "position", "fill", "fillPair", "fillFee", "contract", "orderStrategy", "orderStrategyLink", "accountRiskStatus", "userAccountAutoLiq").forEach { add(it) }
                if (copyCancels != null || fundedNext?.verified == true) add("executionReport")
            }
        })
        if (listOf("accounts", "orders", "orderVersions", "positions", "fills").any { snapshot[it] !is JsonArray }) {
            throw TradovateRemoteException(0, "账户快照不完整，未将缺失的订单或仓位当作空账户；请重新同步")
        }
        if (authorizedAccounts.isNotEmpty() && snapshot.array("accounts").none { it.long("id") in authorizedAccounts }) {
            throw TradovateRemoteException(0, "已发现授权账户，但账户流未返回对应记录；未将缺失状态当作空仓")
        }
        if (snapshot["fillPairs"] !is JsonArray) {
            // Keep queuing incremental events until REST fallback and snapshot can be applied together.
            try {
                val pairs = rest("GET", "fillPair/list") as? JsonArray
                if (pairs != null) snapshot = JsonObject(snapshot + ("fillPairs" to pairs))
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem = "成交配对暂时无法读取，可重试同步" }
        }
        lock.withLock {
            val snapshotFees = if (queuedEvents.any { it.str("entityType") in setOf("fill", "fillPair", "order", "account", "currency") })
                emptyList() else snapshot.array("fillFees")
            check(accountSocket === account && !stopped)
            book.snapshot(snapshot)
            copyCancels?.reset(book, snapshot)
            exposureChanges.reset()
            resetFinancials(source)
            queuedEvents.forEach { event ->
                val type = event.str("entityType")
                if (type == "executionReport") {
                    copyCancels?.event(event)
                    fundedNextRejection(event)
                    return@forEach
                }
                val id = (event["entity"] as? JsonObject)?.long("id")
                val old = if (type != null && id != null) book.item(type, id) else null
                val previousVersion = if (type == "orderVersion")
                    ((event["entity"] as? JsonObject)?.long("orderId") ?: old?.long("orderId"))?.let(book::orderVersion) else null
                book.event(event)
                val next = if (type != null && id != null) book.item(type, id) else null
                if (type == "order") copyCancels?.orderChanged(old, next)
                exposureChanges.record(book, type, old, next, previousVersion)
                if (fundedNext != null && (type == LIMITS || type == PARAMETERS))
                    riskChanged(type, old, next, id)
            }
            val feeChanges = queuedEvents.filter { it.str("entityType") == "fillFee" }
            queuedEvents.clear()
            tradeFillTracker.baseline(book, authorizedAccounts, now())
            synchronizing = false
            connected = true
            reconcile(fullSnapshot = true)
            // Never publish a replacement snapshot paired with fees from the previous revision.
            resetFees(snapshotFees)
            feeChanges.forEach { feeEvent(it) }
            accountFlows.keys.mapNotNull { it.toLongOrNull() }.filterNot(::eligibleBalance).forEach(::retireBalance)
            rebuild()
            scheduleHistoryDetails()
            if (fundedNext?.verified == true) balanceAccounts().forEach(::bindFundedNext)
            if (source == ApiSource.RESYNC) riskReader.ready(balanceAccounts())
            balanceCount(BalanceMetric.FullRefresh, source)
            balancePlan(balanceAccounts(), source)
        }
        } finally {
            withContext(NonCancellable) { lock.withLock {
                if (synchronizing) {
                    // A failed sync can still have queued corrections. Do not expose old fees with new fills.
                    val historyChanged = queuedEvents.any {
                        when (it.str("entityType")) {
                            "fillFee", "fill", "fillPair", "order", "account", "currency" -> true
                            else -> false
                        }
                    }
                    copyCancels?.clear()
                    if (accountSocket === account && !stopped) queuedEvents.forEach {
                        when (it.str("entityType")) {
                            "executionReport" -> fundedNextRejection(it)
                            LIMITS, PARAMETERS -> {
                                if (fundedNext != null) authorizedAccounts.forEach(fundedNext::invalidate)
                                book.event(it)
                            }
                            else -> book.event(it)
                        }
                    }
                    exposureChanges.unverified()
                    queuedEvents.clear()
                    tradeFillTracker.baseline(book, authorizedAccounts, now())
                    synchronizing = false
                    reconcile()
                    if (historyChanged) resetFees()
                    // We cannot prove which rows a failed replacement omitted. Retire the
                    // previous generation and schedule one full reconciliation, never a loop.
                    resetFinancials(source)
                    accountFlows.keys.mapNotNull { it.toLongOrNull() }.filterNot(::eligibleBalance).forEach(::retireBalance)
                    if (connected && !stopped && accountSocket === account) {
                        balanceAccounts().forEach(::queueBalance)
                        balanceCount(BalanceMetric.FullRefresh, source)
                        balanceStatus()
                        startBalanceWorker()
                    }
                    rebuild()
                    if (historyChanged || feeLedger.missing > 0) scheduleHistoryDetails()
                }
            } }
        }
    }

    /**
     * A login saved before its organisation moved gets a redirect here. Only the authenticated reply from the fixed
     * authentication host may route the session; a redirect's target never does.
     */
    private suspend fun discoverAccounts(): JsonElement = try { rest("GET", "account/list") }
    catch (moved: TradovateRemoteException) {
        if (moved.status !in 300..399) throw moved
        val previous = credentials.hosts
        try { renewSession(followHosts = true) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw moved }
        if (credentials.hosts == previous) throw moved
        rest("GET", "account/list", retry = true)
    }

    /** [followHosts] only before a connection starts: a running session stays on the hosts its sockets use. */
    private suspend fun renewSession(followHosts: Boolean = false) {
        val renewed = rest("GET", "auth/renewaccesstoken").jsonObject
        val token = renewed.str("accessToken") ?: error("renewal denied")
        val expiry = renewed.str("expirationTime")?.let(::timestamp)
            ?: jwtClaims(token)?.long("exp")?.takeIf { it in 1..253_402_300_799L }?.times(1_000)
        check(expiry != null && expiry > now()) { "renewal expiry missing or invalid" }
        credentials = TradovateSession(credentials.environment, token, renewed.str("mdAccessToken") ?: credentials.mdAccessToken,
            credentials.userId, credentials.userName, expiry, credentials.marketUrl, if (followHosts) renewalHosts(renewed) else credentials.hosts)
        if (!followHosts) lock.withLock {
            retireCapacity(null)
            riskReader.beginSync(true)
            if (!synchronizing && connected && !stopped) riskReader.ready(balanceAccounts())
        }
        onSessionRenewed(credentials)
    }

    /** A renewal that names no usable hosts keeps the session's own, and its new token. */
    private fun renewalHosts(reply: JsonObject): TradovateHosts {
        val named = reply["apiHosts"] as? JsonObject
        if (named.isNullOrEmpty()) return credentials.hosts
        return try { selectTradovateHosts(credentials.environment, named) } catch (_: TradovateRemoteException) { credentials.hosts }
    }

    private suspend fun connectMarket() {
        // Web sessions use their account token on the selected market-data gateway too.
        val token = credentials.accessToken
        lock.withLock {
            minuteRecoveryJobs.values.forEach { it.cancel() }; minuteRecoveryJobs.clear()
            regularRetryAt.clear(); regularSeries.values.forEach { it.restart() }
            quoteSides.clear(); quotes = emptyMap(); realTimeQuoteSymbols.clear()
            displaySessions = emptyMap()
            tape.disconnected()
            tapeChannels.clear()
            tapePages.values.forEach { it.abort() }
            tapePages.clear()
            tapeCharts.clear()
            activeDom = null; subscribedDom = null; domTimeMs = null
            mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情重连，等待深度订阅")
        }
        try {
            apiBudget.checkRoute("authorize")
            lateinit var socket: TradovateSocket
            socket = TradovateSocket(wire.socket(credentials.hosts.marketUrl), scope, { frame -> marketEvent(frame, socket) }) {
                if (socket !== marketSocket) return@TradovateSocket
                marketReady = false; problem = "行情已断开，交易已暂停"; publish()
                mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情已断开，深度已清空")
                scope.launch { retireHistorySocket(socket); lock.withLock { if (!marketReady) resetRangeCharts() } }
                scheduleReconnect()
            }
            socket.standardHost = standardLimitHost(credentials.hosts.market)
            socket.budget = apiBudget
            socket.budgetStore = budgetStore
            marketSocket = socket
            socket.authorize(token)
            lock.withLock { marketReady = true; tape.connected(); problem = "已连接 · 服务器行情 · 净额持仓"; publish() }
            if (requestedDom != null) scope.launch { syncDom() }
        } catch (_: TimeoutCancellationException) { lock.withLock { marketReady = false; problem = "账户已连接；行情授权超时，账户登录状态仍保留"; publish() } }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { lock.withLock { marketReady = false; problem = "账户已连接；行情授权/连接失败：${safeMessage(e.message ?: "请检查行情订阅")}"; publish() } }
    }

    private fun scheduleReconnect() {
        if (stopped || reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            for (attempt in 1..3) {
                delay(attempt * 3_000L)
                // No connections, authentication, sync or recovery probes while throttled.
                while (!stopped && apiBudget.paused()) {
                    delay(minOf(1000L,apiBudget.waitMs()))
                    apiBudget.tick()
                }
                if (stopped) return@launch
                try {
                    marketReady = false
                    maintenance?.cancelAndJoin()
                    quoteWatchJob?.cancelAndJoin()
                    val pendingQuotes = lock.withLock { quoteWatchJobs.values.toList().also { quoteWatchJobs.clear() } }
                    pendingQuotes.forEach { it.cancel() }
                    pendingQuotes.joinAll()
                    continuousJob?.cancelAndJoin()
                    (watchJobs.values + chartBackfillJobs.values).toList().forEach { it.cancelAndJoin() }
                    lock.withLock { preloadJob }?.cancelAndJoin()
                    cancelledChartIds.clear()
                    pendingChartCancellations.clear()
                    accountSocket?.close(); marketSocket?.let { it.close(); retireHistorySocket(it) }; marketReady = false
                    lock.withLock {
                        deferredChartStarts.clear()
                        deferredQuoteRoute = null
                        quoteIssues.clear()
                        recoveringQuoteNames.clear()
                        dailyCache.clear()
                        // A disconnected read has no authority on the new socket. Retain
                        // confirmed bindings and deterministic refusals, not stranded jobs.
                        matchAttempts.entries.removeAll { (symbol, state) ->
                            continuousRoutes[symbol]?.spec?.tradeSymbol == null &&
                                state.phase in setOf(MatchPhase.RUNNING, MatchPhase.NEW, MatchPhase.NETWORK)
                        }
                        publishMarketWaits()
                    }
                    charts.clear(); continuousChartProgress.clear(); continuousChartLiveBar.clear(); continuousChartRetryAfter.clear(); preloadCharts.clear(); subscribedQuotes.clear(); discardedCharts.clear(); earlyCharts.clear()
                    lock.withLock { resetRangeCharts() }
                    volumeCharts.values.forEach { it.result.completeExceptionally(IllegalStateException("行情已重连")) }; volumeCharts.clear()
                    connect()
                    return@launch
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { problem = "连接恢复失败，请重新登录；未重放任何交易指令"; publish() }
            }
        }
    }

    override fun disconnect() {
        if (!released.compareAndSet(false,true)) return
        stopped = true
        budgetClock?.cancel()
        budgets.release(credentials, apiBudget)
        riskReader.stop()
        connected = false; marketReady = false; problem = "已断开"
        ApiDiagnostics.meter?.feeGauge(diagnosticIdentity, null)
        ApiDiagnostics.meter?.balanceGauge(diagnosticIdentity, null)
        mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情已断开，深度已清空")
        publish()
        maintenance?.cancel(); quoteWatchJob?.cancel(); continuousJob?.cancel(); reconnectJob?.cancel(); watchJobs.values.toList().forEach { it.cancel() }; metadataJob?.cancel(); balanceJob?.cancel(); recoveryJob?.cancel(); historyDetailsJob?.cancel()
        scope.launch {
            lock.withLock {
                tapeChannels.clear()
                tapePages.values.forEach { it.abort() }
                tapePages.clear()
                tapeCharts.clear()
                riskReader.beginSync(true)
                fundedNext?.close()
                capacityFlights.values.forEach { it.task.cancel() }
                capacityFlights.clear()
                singleFlights.values.forEach { it.task.cancel() }
                singleFlights.clear()
                attempted.clear()
                firstAccountSearch.clear()
                quotaProfiles.clear()
                quotaUsage.clear()
                retireCapacity(null)
            }
            lock.withLock { resetFinancials(ApiSource.CONNECT); feeLedger.clear(); feeFlight = null; resetRangeCharts() }
            val pendingQuotes = lock.withLock { quoteWatchJobs.values.toList().also { quoteWatchJobs.clear() } }
            pendingQuotes.forEach { it.cancel() }
            pendingQuotes.joinAll()
            watchJobs.values.toList().joinAll()
            chartBackfillJobs.values.toList().forEach { it.cancelAndJoin() }
            lock.withLock { preloadJob }?.cancelAndJoin()
            runCatching { accountSocket?.close() }; marketSocket?.let { runCatching { it.close() }; retireHistorySocket(it) }
            cacheSaveJob?.cancelAndJoin()
            saveCandleCache()
            withContext(NonCancellable) { apiBudget.save(budgetStore,force = true) }
            wire.close()
            fundedNext?.drain()
            scope.cancel()
        }
    }

    override suspend fun searchInstruments(query: String) {
        if (!connected || query.trim().length !in 1..32) return
        val text = query.trim().uppercase().removePrefix("@").removeSuffix("1!")
        if (text.isBlank()) return
        // Discovery must not wait for daily-volume ranking. Aliases become visible as soon
        // as their product metadata is hydrated; watch/chart selection resolves execution.
        val searchLock = lock.withLock { instrumentSearchLocks.getOrPut(text) { Mutex() } }
        val ids = searchLock.withLock {
            lock.withLock { instrumentSearches[text]?.takeIf { now() - it.fetchedAt in 0 until 30_000 } }
                ?.let { return@withLock it.ids }
            val data = rest("GET", "contract/suggest?t=${text.encodeURLParameter()}&l=100") as? JsonArray
                ?: error("合约搜索返回无效")
            val contracts = data.map { it as? JsonObject ?: error("合约搜索返回无效") }
            require(contracts.all { (it.long("id") ?: 0) > 0 && (it.long("contractMaturityId") ?: 0) > 0 && !it.str("name").isNullOrBlank() }) {
                "合约搜索返回无效"
            }
            val found = contracts.map { requireNotNull(it.long("id")) }.distinct()
            lock.withLock {
                contracts.forEach { book.apply("contract", it) }
                instrumentSearches[text] = InstrumentSearch(now(), found)
            }
            found
        }
        // Cached discovery still retries any specification that failed to hydrate.
        hydrateContracts(ids)
    }

    override fun watchQuotes(symbols: Set<String>) {
        if (stopped || quoteWatchSymbols == symbols) return
        quoteWatchSymbols = symbols.toSet()
        refreshQuoteWatch()
    }

    // Keep the alias on child requests. A dated candidate belongs to the same
    // comparison even when the user changes tabs while its request is queued.
    private class Matching(val symbol: String, val generation: Long? = null) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Matching>
    }

    private fun isFocused(symbol: String) = foregroundHistory.value &&
        symbol == (focusedHistory.value?.symbol ?: watching?.first)

    private fun focusedFirst(symbols: Collection<String>): List<String> {
        val focus = if (foregroundHistory.value) focusedHistory.value?.symbol ?: watching?.first else null
        return symbols.sortedByDescending { it == focus }
    }

    override suspend fun refreshContinuousQuotes(symbols: Set<String>) {
        val targets = symbols.filter { it.startsWith("@") && continuousRoutes.containsKey(it) }.distinct()
        coroutineScope { focusedFirst(targets).map { symbol -> async {
            manualMatches.read(symbol) {
                // Supersede an automatic attempt by generation. Do not cancel a
                // sibling's live WS handshake or start a second manual read.
                refreshContinuous(symbol, force = true)
                if (usesContinuousPriceMatching(symbol)) watched.filter { it.first == symbol }
                    .forEach { startWatch(it, forceRefresh = true) }
            }
        } }.awaitAll() }
        syncWatchQuotes()
    }

    // Existing maintenance tick only. Recompute current ownership and restore at
    // most one missing visible chart per tick. Closed tabs cannot be replayed.
    private suspend fun resumeMarketReads() {
        if (!marketReady || synchronizing || stopped) return
        val holds = apiUsage.value.routeWaitMs
        var quotes = false
        val chart = lock.withLock {
            val ended = matchAttempts.filterValues { it.phase == MatchPhase.COOLDOWN &&
                it.retryAt == null && it.route !in holds }.keys
            for (alias in ended) {
                matchAttempts[alias] = MatchAttempt(MatchPhase.MANUAL)
                continuousRoutes[alias]?.let { previous ->
                    val state = if (previous.spec.tradeSymbol == null) "月份待确认，请手动更新" else "日线核对未完成，保留当前月份"
                    continuousRoutes = continuousRoutes + (alias to previous.copy(spec = previous.spec.copy(tradeSymbolStatus = state)))
                }
            }
            if (ended.isNotEmpty()) rebuild()
            if (matchAttempts.values.any { it.retryAt != null }) {
                val desired = watched.map { it.first } + quoteWatchSymbols
                // Give every visible alias its first recovery before retrying a blocked one.
                val selected = focusedFirst(desired.distinct()).sortedBy { matchAttempts[it]?.recoveries ?: 0 }
                    .firstOrNull { alias ->
                    val state = matchAttempts[alias] ?: return@firstOrNull false
                    val at = state.retryAt ?: return@firstOrNull false
                    apiBudget.elapsedMs() >= at && state.route !in holds &&
                        holds.keys.none { needsMatchRoute(alias, it) } && continuousRoutes[alias]?.spec?.tradeSymbol == null
                }
                // Release one current symbol per maintenance tick. The usual
                // symbol mutex and foreground-aware daily slots own the work.
                if (selected != null) {
                    matchAttempts[selected] = MatchAttempt(recoveries = matchAttempts.getValue(selected).recoveries + 1)
                    if (selected !in quoteWatchSymbols && selected != watching?.first)
                        scope.launch { refreshContinuous(selected) }
                }
            }
            if (deferredQuoteRoute?.let { it !in holds } == true) {
                deferredQuoteRoute = null
                quotes = true
            }
            val time = now()
            expireSecondsPage(time)
            deferredChartStarts.removeAll { it !in watched }
            val next = if ("md/getChart" in holds || deferredChartStarts.isEmpty()) null else
                watched.firstOrNull { key ->
                    key in deferredChartStarts && watchJobs[key]?.isActive != true &&
                        (!key.second.isSeconds || chartBackfillJobs[key]?.isActive != true &&
                            charts.values.none { it.page.series == key && !it.page.historyOnly && it.page.nextRepairAt > time })
                }
                    ?.also { deferredChartStarts.remove(it) }
            if (pendingMarket.value.isNotEmpty()) publishMarketWaits()
            next
        }
        if (quotes) scope.launch { syncWatchQuotes() }
        if (chart != null && chart in watched) startWatch(chart, recovery = true)
    }

    private fun refreshQuoteWatch() {
        quoteWatchJob?.cancel()
        quoteWatchJob = scope.launch {
            // Reconcile ownership, keeping retained symbols' in-flight discovery/ranking.
            // Adding or reordering a row must not throw away the other rows' progress.
            lock.withLock {
                (quoteWatchJobs.keys - quoteWatchSymbols).forEach { quoteWatchJobs.remove(it)?.cancel() }
            }
            if (!marketReady) return@launch
            lock.withLock {
                if (!marketReady || stopped) return@launch
                for (symbol in focusedFirst(quoteWatchSymbols)) if (quoteWatchJobs[symbol]?.isActive != true) {
                    // Each row advances as soon as its own metadata is ready. Slow searches
                    // do not prevent already-loaded symbols from confirming their leader.
                    quoteWatchJobs[symbol] = scope.launch {
                        if (instruments.none { it.symbol == symbol }) {
                            try {
                                quoteDiscoverySlots.withPermit({ isFocused(symbol) }) {
                                    withContext(Matching(symbol)) { withTimeout(20_000) { searchInstruments(symbol) } }
                                }
                            } catch (_: TimeoutCancellationException) { /* Keep the saved entry available for retry. */ }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { /* Other rows still load and subscribe independently. */ }
                        }
                        syncWatchQuotes()
                        if (symbol in continuousRoutes) refreshContinuous(symbol)
                        syncWatchQuotes()
                        wakePreload()
                    }
                }
            }
            syncWatchQuotes()
        }
    }

    private suspend fun syncWatchQuotes() {
        try { chartWatchLock.withLock { marketSocket?.let { syncQuoteSubscriptions(it) } } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { lock.withLock { problem = "部分自选行情订阅失败，请检查行情权限"; publish() } }
    }

    /** Called under chartWatchLock; chart and watch-list subscriptions share one owner. */
    private suspend fun syncQuoteSubscriptions(socket: TradovateSocket) {
        try {
            reconcileQuotes(socket)
        } catch (failure: TradovateRemoteException) {
            if (failure.limitedRoute == "md/subscribequote" || failure.status == 429) return
            val route = failure.unsentRoute ?: throw failure
            // A local quote hold must not prevent an independent chart subscription.
            lock.withLock { if (marketSocket === socket) {
                deferredQuoteRoute = route
                publishMarketWaits()
            } }
        }
    }

    private suspend fun reconcileQuotes(socket: TradovateSocket) {
        val (wanted, already) = lock.withLock {
            val requested = quoteWatchSymbols + watched.map { it.first }
            val loaded = instruments.filterNot { it.isContinuous }.mapTo(HashSet()) { it.symbol }
            val names = (accountFlows.values.flatMap { flow ->
                flow.value.positions.map(Position::symbol) + flow.value.orders.map { it.request.symbol }
            } + instruments.filter { it.symbol in requested }.mapNotNull { it.priceSymbol }.filter { it in loaded }).toSet()
            quoteIssues.keys.retainAll(names)
            recoveringQuoteNames.retainAll(names)
            names to (subscribedQuotes + quoteIssues.keys)
        }
        for (old in already - wanted) {
            socket.request("md/unsubscribequote", buildJsonObject { put("symbol", old) })
            lock.withLock { subscribedQuotes.remove(old); realTimeQuoteSymbols.remove(old) }
        }
        // Multiple symbols can wait for acknowledgements at once; writes to the socket itself
        // remain serialized, and one refused subscription cannot cancel the other symbols.
        val failures = coroutineScope { (wanted - already).map { name -> async { priceQuoteSlots.withPermit {
            try {
                val response = socket.request("md/subscribequote", buildJsonObject { put("symbol", name) })
                val mode = response.str("mode")
                if (mode != null && mode != "RealTime") throw TradovateRemoteException(403, "行情模式 $mode，不允许使用延迟报价下单")
                lock.withLock {
                    recoveringQuoteNames.remove(name)
                    subscribedQuotes.add(name)
                    if (mode == "RealTime") realTimeQuoteSymbols.add(name)
                }
                null
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (error is TradovateRemoteException && error.unsentRoute == null) lock.withLock {
                    if (marketSocket === socket) {
                        val path = error.limitedRoute ?: if (error.status == 429) "login" else null
                        if (path != null && recoveringQuoteNames.add(name)) {
                            deferredQuoteRoute = path
                            publishMarketWaits()
                        } else {
                            quoteIssues[name] = if (error.status == 403) "实时行情权限不足" else "报价订阅失败，请手动更新"
                            rebuild()
                        }
                    }
                }
                error
            }
        } } }.awaitAll() }
        failures.firstNotNullOfOrNull { (it as? TradovateRemoteException)?.takeIf { e ->
            e.unsentRoute != null || e.limitedRoute != null
        } }?.let { throw it }
        failures.firstOrNull { it != null }?.let { throw it }
    }

    /** Initial and explicit resolution share the completed-day fingerprint. */
    suspend fun refreshContinuous(symbol: String, force: Boolean = false) {
        if (usesContinuousPriceMatching(symbol)) {
            if (force) {
                // A new request invalidates late responses from a previous login/manual check.
                val generation = lock.withLock {
                    if (!needsContinuousCheck(symbol, force = true)) return
                    continuousRoutes[symbol]?.spec?.quoteSymbol?.let {
                        quoteIssues.remove(it)
                        recoveringQuoteNames.remove(it)
                    }
                    if (matchAttempts[symbol]?.phase == MatchPhase.BOUND) return
                    matchAttempts[symbol] = MatchAttempt(MatchPhase.RUNNING)
                    publishMarketWaits()
                    val next = (dailyMatchGenerations[symbol] ?: 0L) + 1L
                    dailyMatchGenerations[symbol] = next
                    next
                }
                try {
                    matchDaily(symbol, generation)
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) { lock.withLock {
                        if (dailyMatchGenerations[symbol] == generation && matchAttempts[symbol]?.phase == MatchPhase.RUNNING)
                            matchAttempts[symbol] = MatchAttempt(MatchPhase.MANUAL)
                    } }
                    throw cancel
                }
                return
            }
            if (!lock.withLock { needsContinuousCheck(symbol, force = false) }) return
        }
        val resolutionLock = lock.withLock { continuousLocks.getOrPut(symbol) { Mutex() } }
        resolutionLock.withLock {
            // Capture ownership before waiting for a chart slot. A manual binding can win while queued.
            val generation = lock.withLock {
                if (!needsContinuousCheck(symbol, force)) return
                if (usesContinuousPriceMatching(symbol)) {
                    val wait = apiUsage.value.routeWaitMs.keys.firstOrNull { needsMatchRoute(symbol, it) }
                    if (wait != null || apiBudget.paused()) {
                        val route = continuousRoutes[symbol] ?: return
                        recordMatchPause(symbol, route, wait ?: "login")
                        return
                    }
                    matchAttempts[symbol] = (matchAttempts[symbol] ?: MatchAttempt()).copy(phase = MatchPhase.RUNNING)
                }
                dailyMatchGenerations[symbol] ?: 0L
            }
            try {
                if (usesContinuousPriceMatching(symbol)) matchDaily(symbol, generation)
                else continuousResolutionSlots.withPermit { resolveContinuous(symbol, force) }
            } catch (cancel: CancellationException) {
                if (!force) withContext(NonCancellable) { lock.withLock {
                    if (continuousRoutes[symbol]?.spec?.tradeSymbol == null && matchAttempts[symbol]?.phase == MatchPhase.RUNNING &&
                        (dailyMatchGenerations[symbol] ?: 0L) == generation) matchAttempts.remove(symbol)
                } }
                throw cancel
            }
        }
    }

    private suspend fun matchDaily(symbol: String, generation: Long) {
        priceResolutionSlots.withPermit({ isFocused(symbol) }) {
            withContext(Matching(symbol, generation)) { resolveDailyFingerprintMatch(symbol, generation) }
        }
    }

    private fun needsContinuousCheck(symbol: String, force: Boolean): Boolean {
        if (!connected || !marketReady || stopped) return false
        val route = continuousRoutes[symbol] ?: return false
        if (force) return true
        if (usesContinuousPriceMatching(symbol)) {
            // A local hold is not a completed login check. Do not consume the single
            // attempt or fetch metadata while a required route cannot be sent.
            val attempt = matchAttempts[symbol] ?: return true
            return attempt.phase == MatchPhase.NEW || (attempt.phase == MatchPhase.INCOMPLETE &&
                attempt.retryOnPublication && route.spec.tradeSymbol == null &&
                CmeTradingCalendars.schedule(symbol)?.covers(now()) == true)
        }
        val time = now()
        if (time < route.validUntil && route.checkedAt?.let { time >= it } == true) return false
        return route.checkedAt?.let { time - it !in 0 until 60_000 } ?: true
    }

    /** Automatic matching selects three months. The manual picker offers the full active listing. */
    private suspend fun listedMonths(symbol: String, productId: Long, all: Boolean = false): List<MatchingMonth> {
        val maturities = (rest("GET", "contractMaturity/deps?masterid=$productId") as? JsonArray ?: error("月份列表不可用"))
            .map { it.jsonObject }
        val time = now()
        val active = if (all) unexpiredMaturities(maturities, productId, time) else nearestThreeMaturities(maturities, productId, time)
        require(active.size <= 200) { "可用月份超出查询上限" }
        val expires = active.associate { requireNotNull(it.long("id")) to requireNotNull(timestamp(it.str("expirationDate")!!)) }
        // An exchange maturity list is always read first. Only reuse a unique,
        // hydrated contract for each returned active ID, with the same product,
        // expiry and full dated symbol. The manual picker still fetches every row.
        val known = if (all) null else lock.withLock {
            val listed = book.list("contract").filter { it.long("contractMaturityId") in expires }
            listed.takeIf { items ->
                items.size == expires.size && items.map { it.long("contractMaturityId") }.toSet() == expires.keys &&
                    items.all { item ->
                        val id = item.long("contractMaturityId") ?: return@all false
                        val old = book.item("contractMaturity", id)
                        val name = item.str("name") ?: return@all false
                        old?.long("productId") == productId && old.str("expirationDate")?.let(::timestamp) == expires[id] &&
                            contractSpecs[item.long("id")]?.symbol == name && datedContractPattern(symbol).matches(name)
                    }
            }
        }
        val rows = known ?: expires.keys.chunked(50).flatMap { ids ->
            (rest("GET", "contract/ldeps?masterids=${ids.joinToString(",")}") as? JsonArray
                ?: error("月份合约不可用")).map { it.jsonObject }
        }
        val pattern = datedContractPattern(symbol)
        val contracts = rows.filter {
            it.long("contractMaturityId") in expires && it.str("name")?.matches(pattern) == true && (it.long("id") ?: 0) > 0
        }
        require(contracts.isNotEmpty() &&
            (all || contracts.size == rows.size && contracts.map { it.long("contractMaturityId") }.toSet() == expires.keys) &&
            contracts.map { it.long("contractMaturityId") }.distinct().size == contracts.size &&
            contracts.map { it.str("name") }.distinct().size == contracts.size &&
            contracts.map { it.long("id") }.distinct().size == contracts.size) { "月份合约不完整或品种不一致" }
        lock.withLock {
            active.forEach { book.apply("contractMaturity", it) }
            contracts.forEach { book.apply("contract", it) }
        }
        return contracts.map {
            val id = requireNotNull(it.long("id"))
            val maturityId = requireNotNull(it.long("contractMaturityId"))
            MatchingMonth(id, maturityId, requireNotNull(it.str("name")), expires.getValue(maturityId))
        }.sortedBy { it.expiry }
    }

    private fun datedContractPattern(symbol: String) = Regex(Regex.escape(symbol.removePrefix("@")) + "[FGHJKMNQUVXZ][0-9]{1,4}")

    private suspend fun matchingMonths(symbol: String, productId: Long): List<MatchingMonth> {
        val months = listedMonths(symbol, productId)
        hydrateContracts(months.map { it.id })
        lock.withLock { require(months.all { contractSpecs[it.id]?.symbol == it.symbol }) { "候选合约规格不完整" } }
        return months
    }

    override suspend fun continuousContractOptions(symbol: String): List<ContinuousContractOption> {
        val productId = lock.withLock {
            check(connected && marketReady && !stopped) { "行情连接不可用" }
            requireNotNull(continuousRoutes[symbol]) { "连续合约尚未加载" }.productId
        }
        val months = listedMonths(symbol, productId, all = true)
        val time = now()
        return months.filter { it.expiry > time }.map { ContinuousContractOption(it.symbol, it.expiry) }
    }

    override suspend fun bindContinuousContract(symbol: String, contract: String) {
        require(datedContractPattern(symbol).matches(contract)) { "请选择同品种的到期合约" }
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        fun selectedMonth(route: ContinuousRoute): MatchingMonth {
            val row = requireNotNull(book.list("contract").singleOrNull { it.str("name") == contract }) { "合约已不可用，请重新选择" }
            val id = requireNotNull(row.long("id"))
            val maturityId = requireNotNull(row.long("contractMaturityId"))
            val maturity = requireNotNull(book.item("contractMaturity", maturityId)) { "合约月份信息缺失" }
            require(maturity.long("productId") == route.productId) { "请选择同品种的到期合约" }
            val expiry = requireNotNull(maturity.str("expirationDate")?.let(::timestamp)) { "合约到期时间缺失" }
            require(expiry > now()) { "合约已到期，请重新选择" }
            return MatchingMonth(id, maturityId, contract, expiry)
        }
        val month = lock.withLock {
            check(connected && marketReady && !stopped && marketSocket === socket) { "行情连接不可用" }
            selectedMonth(requireNotNull(continuousRoutes[symbol]) { "连续合约尚未加载" })
        }
        hydrateContracts(listOf(month.id))
        commandLock.withLock {
            lock.withLock {
                check(connected && marketReady && !stopped && marketSocket === socket) { "行情连接已变化，请重新选择" }
                val route = requireNotNull(continuousRoutes[symbol]) { "连续合约尚未加载" }
                check(selectedMonth(route) == month) { "合约月份信息已变化，请重新选择" }
                val spec = requireNotNull(contractSpecs[month.id]?.takeIf { it.symbol == contract }) { "合约规格不可用" }
                dailyMatchGenerations[symbol] = (dailyMatchGenerations[symbol] ?: 0L) + 1L
                bindContinuousRoute(symbol, route, month, spec, now(), "手动绑定")
            }
        }
        syncWatchQuotes()
    }

    /** Called with the state lock held. */
    private fun bindContinuousRoute(symbol: String, route: ContinuousRoute, month: MatchingMonth, spec: Instrument,
        checkedAt: Long, status: String) {
        matchAttempts[symbol] = MatchAttempt(if (status == "手动绑定") MatchPhase.BOUND else MatchPhase.MATCHED)
        publishMarketWaits()
        continuousRoutes = continuousRoutes + (symbol to route.copy(spec = spec.copy(
            symbol = symbol, category = "连续合约", isContinuous = true, tradeSymbol = month.symbol,
            quoteSymbol = month.symbol, tradeSymbolStatus = status), checkedAt = checkedAt, validUntil = month.expiry))
        rebuild()
    }

    private suspend fun <T> readCandidate(read: suspend () -> T): T? = try { read() }
    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
    catch (cancel: CancellationException) { throw cancel }
    catch (failure: TradovateRemoteException) {
        if (failure.unsentRoute != null || failure.limitedRoute != null || failure.status in listOf(0, 401, 403, 429)) throw failure
        null
    }
    catch (error: MissingEntitlement) { throw error }
    catch (_: Exception) { null }

    /** Compare the latest completed exchange-day close and volume. */
    private suspend fun resolveDailyFingerprintMatch(symbol: String, generation: Long) {
        val socket = marketSocket ?: return
        val route = lock.withLock { continuousRoutes[symbol] } ?: return
        CmeTradingCalendars.awaitInitialCalendar(symbol, now())
        lock.withLock {
            if (marketSocket !== socket || !marketReady || stopped) return
            val current = continuousRoutes[symbol] ?: return
            if ((dailyMatchGenerations[symbol] ?: 0L) != generation || current.productId != route.productId) return
            // Another product can receive a ticket while this one waits for a resolution slot.
            val limited = apiUsage.value.routeWaitMs.keys.firstOrNull { needsMatchRoute(symbol, it) }
            if (limited != null || apiBudget.paused()) {
                recordMatchPause(symbol, current, limited ?: "login")
                return
            }
            continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(
                tradeSymbolStatus = "正在比较上一交易日收盘价与成交量")))
            rebuild()
        }
        var published: List<CompletedSession>? = null
        var attemptedCalendar = false
        var readingDaily = false
        try {
            val (matched, validUntil, hours) = withTimeoutOrNull(120_000) {
                val months = matchingMonths(symbol, route.productId)
                if ("md/getChart" in apiUsage.value.routeWaitMs)
                    throw TradovateRemoteException(PENALTY_STATUS, "日线接口冷却中").also { it.unsentRoute = "md/getChart" }
                val ids = months.map(MatchingMonth::maturityId)
                attemptedCalendar = true
                published = publishedCompletedSessions(symbol, now())
                // The publication covers the entire product. Do not ask the broker for
                // three independent holiday calendars, or use them to fill a known break.
                val rows = if (published != null) emptyList() else calendarReads.read(socket to ids.sorted()) {
                    (rest("GET", "tradingSession/ldeps?masterids=${ids.joinToString(",")}") as? JsonArray
                        ?: error("交易时段不可用")).map { it.jsonObject }
                }
                val checkedAt = now()
                if (published == null) published = publishedCompletedSessions(symbol, checkedAt)
                val sessions = published?.let { listOf(it) } ?: ids.map { completedSessions(rows, it, checkedAt) }
                val first = sessions.firstOrNull().orEmpty()
                require(first.isNotEmpty()) { "缺少上一完整交易日" }
                require(sessions.all { it.firstOrNull()?.day == first.first().day }) { "候选月份的完整交易日不一致" }
                val dates = first.mapIndexed { index, session ->
                    val onDay = sessions.mapNotNull { it.getOrNull(index) }
                    session.copy(validUntil = onDay.minOf { it.validUntil },
                        refreshCompletedVolume = onDay.any { it.refreshCompletedVolume })
                }
                suspend fun read(date: CompletedSession, names: Set<String>, breakingTie: Boolean = false) = supervisorScope {
                    // A failed reference must not interrupt sibling subscription handshakes.
                    // Wait for every sibling to settle even if one receives a ticket.
                    // No other in-progress chart is cancelled on an endpoint refusal.
                    val cached = mutableSetOf<String>()
                    suspend fun fingerprint(name: String): DailyFingerprint {
                        val key = DailyReadKey(socket, name, date, generation)
                        val hit = lock.withLock {
                            dailyCache.get(key, now(), apiBudget.elapsedMs())?.also { cached.add(name) }
                        }
                        return hit ?: dailyReads.read(key) {
                            val fresh = completedDailyData(name, date, requireClose = true)
                            lock.withLock { if (marketSocket === socket) dailyCache.put(key, apiBudget.elapsedMs(), fresh) }
                            fresh
                        }
                    }
                    val reference = async { runCatching { fingerprint(symbol) } }
                    val reads = names.map { name -> async {
                        name to runCatching { readCandidate { fingerprint(name) } }
                    } }.awaitAll()
                    currentCoroutineContext().ensureActive()
                    val official = reference.await().getOrThrow()
                    val series = reads.associate { (name, value) -> name to value.getOrThrow() }.toMutableMap()
                    // A cached candidate cannot authorize a month. Revalidate any
                    // cache hit before comparing, including possible ties.
                    for (name in cached) {
                        val fresh = dailyReads.read(DailyReadKey(socket, name, date, generation)) {
                            completedDailyData(name, date, requireClose = true)
                        }
                        if (fresh != series[name]) lock.withLock { dailyCache.clear() }
                        series[name] = fresh
                    }
                    require(!breakingTie || series.values.none { it == null }) { "无法用前一交易日区分候选月份" }
                    matchingDailyFingerprints(official, series)
                }
                readingDaily = true
                var names = read(dates.first(), months.mapTo(linkedSetOf(), MatchingMonth::symbol))
                if (names.isEmpty()) throw NoUniqueMonth()
                if (names.size > 1) {
                    require(dates.size > 1 && sessions.all { it.getOrNull(1)?.day == dates[1].day }) { "无法用前一交易日区分候选月份" }
                    names = read(dates[1], names, breakingTie = true)
                }
                val name = names.singleOrNull() ?: throw NoUniqueMonth()
                readingDaily = false
                check(marketSocket === socket && marketReady && now() < dates.first().validUntil) { "核对期间交易时段或行情连接已变化" }
                val matched = months.single { it.symbol == name }
                // Only retain actual fallback rows. CME is read from the shared snapshot
                // so changing its revision cannot leave stale display hours on a route.
                val hours = if (published != null) emptyList() else rows.asSequence().filter { it.long("contractMaturityId") == matched.maturityId }
                    .mapNotNull { row ->
                        val start = row.str("startTime")?.let(::timestamp) ?: return@mapNotNull null
                        val end = row.str("endTime")?.let(::timestamp) ?: return@mapNotNull null
                        if (end < checkedAt - 7 * 86_400_000L || start > checkedAt + 14 * 86_400_000L ||
                            end > matched.expiry) null else CmeElectronicSession(start, end)
                    }.sortedBy { it.openMs }.toList()
                Triple(matched, dates.first().validUntil, hours)
            } ?: return dailyMatchFailed(symbol, generation, socket, route.productId, MatchPhase.NETWORK)
            commandLock.withLock {
                lock.withLock {
                    val current = continuousRoutes[symbol] ?: return
                    if (marketSocket !== socket || !marketReady || stopped || current.productId != route.productId ||
                        (dailyMatchGenerations[symbol] ?: 0L) != generation) return
                    val target = requireNotNull(contractSpecs[matched.id]?.takeIf { it.symbol == matched.symbol }) { "匹配月份的合约规格已变化" }
                    val checkedAt = now()
                    check(checkedAt < validUntil && publishedCompletedSessions(symbol, checkedAt) == published) {
                        "核对期间交易时段已变化"
                    }
                    require(checkedAt < matched.expiry) { "匹配月份已到期" }
                    displaySessions = displaySessions.filter { (name, list) ->
                        name != matched.symbol && list.isNotEmpty() && list.last().closeMs >= checkedAt - 7 * 86_400_000L
                    }
                    if (hours.isNotEmpty()) displaySessions = displaySessions + (matched.symbol to hours)
                    bindContinuousRoute(symbol, current, matched, target, checkedAt,
                        if (published == null) "昨日收盘价与成交量匹配（非券商确认）" else "CME 交易日收盘价与成交量匹配（非券商确认）")
                }
            }
            syncWatchQuotes()
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            dailyMatchFailed(symbol, generation, socket, route.productId, MatchPhase.NETWORK)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            val remote = error as? TradovateRemoteException
            val path = remote?.unsentRoute ?: remote?.limitedRoute ?: if (remote?.status == 429 && apiBudget.paused()) "login" else null
            val offline = error is IllegalStateException && error.message == "offline"
            val phase = when {
                path != null -> MatchPhase.COOLDOWN
                remote?.status in listOf(401, 403) || error is MissingEntitlement -> MatchPhase.PERMISSION
                offline || remote?.status == 0 || remote?.status in 500..599 -> MatchPhase.NETWORK
                error is NoUniqueMonth -> MatchPhase.AMBIGUOUS
                else -> MatchPhase.INCOMPLETE
            }
            dailyMatchFailed(symbol, generation, socket, route.productId, phase, path, offline,
                refused = remote?.limitedRoute != null || remote?.status == 429,
                retryOnPublication = attemptedCalendar && (published == null || published != publishedCompletedSessions(symbol, now())),
                cmeDaily = readingDaily && published != null)
        }
    }

    private class NoUniqueMonth : Exception()
    private class MissingEntitlement : Exception()

    // Under the broker lock. Only re-evaluate current demand; never replay a ticket or a command.
    // The maintenance loop also checks the live login and endpoint holds before releasing one alias.
    private fun recordMatchPause(symbol: String, current: ContinuousRoute, path: String, refused: Boolean = false) {
        val rounds = matchAttempts[symbol]?.recoveries ?: 0
        val usage = apiUsage.value
        val challenge = usage.routeCauses[path]?.signal in setOf("p-captcha", "p-ticket (p-time ?)")
        val backoff = when {
            rounds == 0 -> 0L // Preserve the original first recovery, including long protective holds.
            challenge || (path !in dailyMatchRoutes && path != "login") -> null
            rounds == 1 -> 5_000L
            rounds == 2 -> 15_000L
            else -> null
        }
        val resume = current.spec.tradeSymbol == null && backoff != null
        val retryAt = if (resume) apiBudget.elapsedMs() + checkNotNull(backoff) else null
        matchAttempts[symbol] = MatchAttempt(MatchPhase.COOLDOWN, path, retryAt, rounds,
            refusedRecovery = refused && rounds > 0 && resume)
        // Repeated refusals across products indicate a shared outage. Do not multiply
        // additional retries by the watchlist size. Unsent holds never count as refusals.
        if (refused && rounds > 0) {
            val blocked = matchAttempts.filterValues { it.route == path && it.refusedRecovery }
            if (blocked.size >= 3) for ((alias, attempt) in blocked)
                matchAttempts[alias] = attempt.copy(retryAt = null, refusedRecovery = false)
        }
        val status = when {
            current.spec.tradeSymbol != null -> "日线核对未完成，保留当前月份"
            matchAttempts.getValue(symbol).retryAt != null -> "月份待确认"
            else -> "月份待确认，请手动更新"
        }
        continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(tradeSymbolStatus = status)))
        publishMarketWaits()
        rebuild()
    }

    private suspend fun dailyMatchFailed(symbol: String, generation: Long, socket: TradovateSocket, productId: Long,
        phase: MatchPhase, path: String? = null, offline: Boolean = false, refused: Boolean = false,
        retryOnPublication: Boolean = false, cmeDaily: Boolean = false) {
        lock.withLock {
            val current = continuousRoutes[symbol] ?: return
            if (marketSocket !== socket || !marketReady || stopped || current.productId != productId ||
                (dailyMatchGenerations[symbol] ?: 0L) != generation) return
            if (path != null) {
                recordMatchPause(symbol, current, path, refused)
                return
            }
            val recover = phase == MatchPhase.NETWORK && (matchAttempts[symbol]?.recoveries ?: 0) == 0 &&
                current.spec.tradeSymbol == null
            val reason = when (phase) {
                MatchPhase.NETWORK -> if (offline) "offline" else if (recover) "网络暂时失败，稍后重试一次" else "网络失败，请手动更新"
                MatchPhase.PERMISSION -> "行情权限不足，请核对订阅权限"
                MatchPhase.AMBIGUOUS -> "收盘价和成交量无法唯一匹配，请手动确认月份"
                else -> if (cmeDaily) "已使用 CME 日历，TDV 日线核对未完成，请手动更新"
                    else "缺少完整交易日历或日线数据，请手动更新"
            }
            matchAttempts[symbol] = MatchAttempt(phase, retryAt = if (recover) apiBudget.elapsedMs() + 3000 else null,
                retryOnPublication = retryOnPublication && current.spec.tradeSymbol == null)
            val status = if (current.spec.tradeSymbol != null && now() < current.validUntil) "日线核对未完成，保留当前月份：$reason"
                else "月份待确认：$reason"
            continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(tradeSymbolStatus = status)))
            publishMarketWaits()
            rebuild()
        }
    }

    /** Keep the login/manual match until the contract expires or the user refreshes. */
    private fun expireContinuousMatches() {
        val time = now()
        var changed = false
        for ((symbol, route) in continuousRoutes) {
            if (!usesContinuousPriceMatching(symbol) ||
                (route.spec.tradeSymbol == null && route.spec.tradeSymbolStatus?.startsWith("收盘价匹配") != true)) continue
            if (time < route.validUntil) continue
            matchAttempts[symbol] = MatchAttempt(MatchPhase.MANUAL)
            continuousRoutes = continuousRoutes + (symbol to route.copy(spec = route.spec.copy(
                tradeSymbol = null, quoteSymbol = null,
                tradeSymbolStatus = "已到期，请点击行情更新"),
                checkedAt = null, validUntil = route.validUntil))
            changed = true
        }
        if (changed) {
            rebuild()
            scope.launch { syncWatchQuotes() }
        }
    }

    /** Only callers for the same symbol wait on each other; daily chart capacity is shared globally. */
    private suspend fun resolveContinuous(symbol: String, force: Boolean) {
        if (!needsContinuousCheck(symbol, force)) return
        val resolutionSocket = marketSocket ?: return
        val route = continuousRoutes[symbol] ?: return
        // The last confirmed contract keeps its quotes on screen; orders still wait for this check.
        val shown = route.spec.tradeSymbol ?: route.spec.quoteSymbol
        suspend fun checking(status: String) = lock.withLock {
            check(marketReady && marketSocket === resolutionSocket) { "行情连接已变化，请重新核实" }
            continuousRoutes = continuousRoutes + (symbol to route.copy(spec = route.spec.copy(tradeSymbol = null, quoteSymbol = shown, tradeSymbolStatus = status)))
            rebuild()
        }
        var target: Instrument? = null
        var validUntil = 0L
        var reason = ""
        try {
            checking("正在核实主力")
            val leader = withTimeout(180_000) { rankContinuous(route.productId, symbol) { done, total -> checking("正在核实主力 $done/$total") } }
            require(now() < leader.session.validUntil) { "查询期间交易日已切换，请重新查询" }
            lock.withLock { book.apply("contractMaturity", leader.maturity); book.apply("contract", leader.contract) }
            val id = requireNotNull(leader.contract.long("id"))
            hydrateContracts(listOf(id))
            target = lock.withLock { contractSpecs[id] }
            require(target != null) { "主力合约规格尚未加载" }
            validUntil = if (leader.session.refreshCompletedVolume) minOf(leader.session.validUntil, now() + CALENDAR_TAIL_REFRESH_MS)
                else leader.session.validUntil
        } catch (_: TimeoutCancellationException) { reason = "日成交量查询超时" }
        catch (cancel: CancellationException) {
            // Nothing was learned: keep the previous mapping and validity instead of a stuck "checking" state.
            withContext(NonCancellable) { lock.withLock {
                if (marketSocket === resolutionSocket) { continuousRoutes = continuousRoutes + (symbol to route); rebuild() }
            } }
            throw cancel
        }
        catch (e: Exception) { reason = safeMessage(e.message ?: "日成交量不可用") }
        lock.withLock {
            if (stopped || !marketReady || marketSocket !== resolutionSocket) return
            if (target != null && now() >= validUntil) {
                target = null; validUntil = 0
                reason = "查询期间交易日已切换，请重新查询"
            }
            val confirmed = target?.symbol
            val spec = (target ?: route.spec).copy(symbol = symbol, category = "连续合约", isContinuous = true, tradeSymbol = confirmed,
                tradeSymbolStatus = if (confirmed == null) "主力无法确认：$reason" else null, quoteSymbol = confirmed ?: shown)
            continuousRoutes = continuousRoutes + (symbol to route.copy(spec = spec, checkedAt = now(), validUntil = validUntil))
            if (confirmed == null) problem = "$symbol 主力无法确认：$reason；连续合约下单已暂停"
            else {
                if (problem.startsWith("$symbol 主力无法确认")) problem = "$symbol 成交量主力已确认：$confirmed"
                continuousEvidence.lead(symbol, confirmed)
            }
            rebuild()
        }
        // Concurrent symbols must not persist an older snapshot over a newer result.
        continuousEvidenceSaveLock.withLock { continuousEvidence.save(lock.withLock { continuousEvidence.snapshot() }) }
    }

    /**
     * Queries only months without a cached volume for the trade date. Cached values cannot show a
     * volume correction, so a calendar tail freshly rechecks the leader on that same completed date.
     */
    private suspend fun rankContinuous(productId: Long, symbol: String, progress: suspend (Int, Int) -> Unit): VolumeLeader {
        val root = symbol.removePrefix("@")
        val completedChecked = mutableSetOf<String>()
        suspend fun rank(cached: Boolean) = selectVolumeLeader(productId, root, now(),
            read = { path -> rest("GET", path) as? JsonArray ?: error("合约或交易时段返回无效") },
            volume = { name, session ->
                (if (cached) lock.withLock { continuousEvidence.volume(name, session.day) } else null)
                    ?: completedDailyVolume(name, session).also { count -> lock.withLock {
                        continuousEvidence.remember(name, session.day, count)
                        if (session.refreshCompletedVolume) completedChecked.add(name)
                    } }
            }, progress = progress)
        val leader = rank(cached = true)
        val name = requireNotNull(leader.contract.str("name"))
        if (!leader.session.refreshCompletedVolume || lock.withLock { name in completedChecked }) return leader
        if (completedDailyVolume(name, leader.session) == leader.volume) return leader
        // A corrected completed volume makes this product's cached values for the date suspect.
        lock.withLock { continuousEvidence.forget(root, leader.session.day) }
        return rank(cached = false)
    }

    /** One trade date per request, always cancelled afterwards: rankings never hold server chart slots. */
    private suspend fun completedDailyVolume(symbol: String, session: CompletedSession): Long =
        completedDailyData(symbol, session, requireClose = false).volume

    private suspend fun completedDailyData(symbol: String, session: CompletedSession, requireClose: Boolean): DailyFingerprint {
        val alias = currentCoroutineContext()[Matching]?.symbol ?: symbol
        val focused = { isFocused(alias) }
        // Hold the local slot through unsubscribe, even if EOH already released the shared history lease.
        return volumeSlots.withPermit(focused) { readDailyData(symbol, session, requireClose, focused) }
    }

    private suspend fun readDailyData(symbol: String, session: CompletedSession, requireClose: Boolean,
        focused: () -> Boolean): DailyFingerprint {
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        check(marketReady) { "行情尚未就绪" }
        val overflow = lock.withLock { earlyChartOverflow }
        val body = buildJsonObject {
            put("symbol", symbol)
            put("chartDescription", chartDescription(Timeframe.D1))
            put("timeRange", dailyVolumeRange(session))
        }
        val response = requestMarketChart(socket, body, preacquiredHistoryLease = historyScheduler.acquireDailyMatch(focused), origin = ApiSource.MATCH)
        val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
        try {
            if (response.str("mode") != null && response.str("mode") != "RealTime") throw MissingEntitlement()
            require(!session.refreshCompletedVolume || response.str("mode") == "RealTime") { "核实交易日历末尾需要实时日线权限" }
            val collector = DailyVolumeHistory(session.day, allowEmpty = !requireClose && response.str("mode") == "RealTime", requireClose = requireClose)
            val key = requireNotNull(chartSubscriptionKey(response["historicalId"])) { "日成交量历史通道缺失" }
            lock.withLock {
                require(overflow == earlyChartOverflow) { "日成交量历史包丢失，请重试" }
                // Background reads retire many subscriptions; an identifier the server hands out again is a new one.
                ids.mapNotNull(::chartSubscriptionKey).forEach { discardedCharts.remove(it); cancelledChartIds.remove(it); pendingChartCancellations.remove(it) }
                volumeCharts[key] = collector
                // Also observe target-date corrections before cancellation; newer dates do not enter the ranking.
                chartSubscriptionKey(response["realtimeId"])?.takeIf { it != key }?.let {
                    if (session.refreshCompletedVolume) volumeCharts[it] = collector else discardedCharts.add(it)
                }
                if (session.refreshCompletedVolume) requireNotNull(chartSubscriptionKey(response["realtimeId"])) { "核实交易日历末尾需要实时日线通道" }
                drainEarlyCharts()
            }
            val count = withTimeout(15_000) { collector.result.await() }
            require(!collector.invalidated) { "日线交易日或成交量已更新，请重新查询" }
            return DailyFingerprint(collector.confirmedClose ?: 0L, count)
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    ids.mapNotNull(::chartSubscriptionKey).forEach { volumeCharts.remove(it); discardedCharts.add(it) }
                    if (discardedCharts.size > 1024) discardedCharts.clear()
                }
                for (id in ids) withTimeoutOrNull(2_000) { runCatching {
                    socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) },
                        if (ApiDiagnostics.enabled || ApiRequestLog.enabled) apiTag(true, "md/cancelChart", ApiSource.MATCH) else null)
                    lock.withLock { retireHistoryLease(chartSubscriptionKey(id)) }
                } }
            }
        }
    }

    private fun validateContinuous(request: OrderRequest) {
        require(!request.symbol.startsWith("@")) { "连续合约不能直接下单，请等待主力合约解析" }
        val source = request.sourceSymbol ?: return
        val route = continuousRoutes[source] ?: errorArgument("连续合约映射尚未加载")
        if (usesContinuousPriceMatching(source)) {
            val selected = route.spec.tradeSymbol
            require(selected != null && route.checkedAt?.let { it in 0..now() } == true &&
                now() < route.validUntil) { "连续合约月份未匹配或已到期，请点击行情更新" }
            require(selected in subscribedQuotes) { "匹配月份的行情订阅尚未确认，请刷新行情" }
            require(selected in realTimeQuoteSymbols) { "匹配月份的实时行情权限未确认，请刷新行情" }
            val quote = requireNotNull(quotes[selected]) { "正在等待匹配月份的双边报价" }
            require(fresh(quote)) {
                if (quote.timeMs > now()) "报价时间领先本机超过 5 秒，请同步系统时间"
                else "买价或卖价超过 15 秒未更新，请检查行情连接和系统时间"
            }
        }
        require(route.spec.tradeSymbol != null && (usesContinuousPriceMatching(source) || route.checkedAt?.let { now() >= it && now() < route.validUntil } == true)) { "连续合约月份依据已过期或无法确认，请重新选择连续合约" }
        require(route.spec.tradeSymbol == request.symbol) { "主力合约已换月，请检查新合约并重新确认订单" }
    }

    private suspend fun hydrateContracts(priority: List<Long>? = null) {
        val ids = lock.withLock {
            (priority ?: (book.list("position").filter { (it.long("netPos") ?: 0) != 0L }.mapNotNull { it.long("contractId") } +
                book.list("order").filter(::activeOrder).mapNotNull { it.long("contractId") } +
                book.list("contract").mapNotNull { it.long("id") })).distinct().filter { it !in contractSpecs }.take(100)
        }
        // A root search returns many dated contracts. Fetch their missing maturities
        // in batches instead of spending one paced REST round trip on each month.
        val missingMaturities = lock.withLock {
            ids.mapNotNull { book.item("contract", it)?.long("contractMaturityId") }
                .distinct().filter { book.item("contractMaturity", it) == null }
        }
        if (missingMaturities.size > 1) for (chunk in missingMaturities.chunked(50)) {
            try {
                // Batch and single-item requests share locks, including across concurrent searches.
                // Consistent acquisition order prevents overlapping batches from deadlocking.
                val batchLocks = lock.withLock { chunk.sorted().map { metadataEntityLocks.getOrPut("contractMaturity" to it) { Mutex() } } }
                suspend fun loadBatch(index: Int) {
                    if (index < batchLocks.size) return batchLocks[index].withLock { loadBatch(index + 1) }
                    val missing = lock.withLock { chunk.filter { book.item("contractMaturity", it) == null } }
                    if (missing.isEmpty()) return
                    val rows = (rest("GET", "contractMaturity/items?ids=${missing.joinToString(",")}") as? JsonArray)
                        ?.map { it.jsonObject } ?: error("合约月份批量查询返回无效")
                    require(rows.all { it.long("id") in missing && (it.long("productId") ?: 0) > 0 } &&
                        rows.map { it.long("id") }.distinct().size == rows.size) { "合约月份批量查询不匹配" }
                    lock.withLock { rows.forEach { book.apply("contractMaturity", it) } }
                }
                loadBatch(0)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Missing rows still use the validated per-item path below. */ }
        }
        // Different contracts can share maturity/product/currency rows. Serialize only those
        // cache misses, never the entire network load, so each shared row is fetched once.
        suspend fun entity(type: String, entityId: Long): JsonObject {
            val entityLock = lock.withLock { metadataEntityLocks.getOrPut(type to entityId) { Mutex() } }
            return entityLock.withLock {
                lock.withLock { book.item(type, entityId) }?.let { return it }
                val item = rest("GET", "$type/item?id=$entityId").jsonObject
                require(item.long("id") == entityId) { "合约元数据标识不匹配" }
                lock.withLock { book.apply(type, item) }
                item
            }
        }
        val slots = Semaphore(4)
        coroutineScope { ids.map { id -> launch {
            val contractLock = lock.withLock { metadataContractLocks.getOrPut(id) { Mutex() } }
            contractLock.withLock {
                if (lock.withLock { id in contractSpecs }) return@withLock
                slots.withPermit {
                    try {
                        val contract = entity("contract", id)
                        val maturity = entity("contractMaturity", contract.long("contractMaturityId") ?: return@withPermit)
                        val product = entity("product", maturity.long("productId") ?: return@withPermit)
                        val currency = entity("currency", product.long("currencyId") ?: return@withPermit).str("name") ?: return@withPermit
                        val spec = mapInstrument(contract, maturity, product, currency) ?: return@withPermit
                        lock.withLock {
                            contractSpecs[id] = spec
                            capacityChanged()
                            val root = product.str("name")
                            if (root != null && Regex("[A-Z0-9]{1,16}").matches(root)) {
                                val symbol = "@$root"
                                // A remembered leader the server still lists shows quotes before this session's check.
                                val remembered = continuousEvidence.leader(symbol)?.takeIf { name -> !usesContinuousPriceMatching(symbol) && book.list("contract").any { it.str("name") == name } }
                                if (symbol !in continuousRoutes) continuousRoutes = continuousRoutes + (symbol to ContinuousRoute(
                                    requireNotNull(product.long("id")), spec.copy(symbol = symbol, category = "连续合约", isContinuous = true, quoteSymbol = remembered)))
                            }
                            rebuild()
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { lock.withLock { problem = "部分合约规格无法加载，缺失规格的品种不可交易" } }
                }
            }
        } }.joinAll() }
        lock.withLock { rebuild() }
    }

    private fun eligibleBalance(id: Long): Boolean {
        if (id !in authorizedAccounts) return false
        val entity = book.item("account", id) ?: return false
        return entity.bool("closed") != true
    }

    private fun balanceAccounts() = authorizedAccounts.filter(::eligibleBalance)

    private fun balanceStatus() {
        ApiDiagnostics.meter?.balanceGauge(diagnosticIdentity,
            if (stopped) null else BalanceGauge(pendingBalanceAccounts.size, balanceInFlight, balanceGroups, balanceWaiters))
    }

    // Caller holds lock. Never cancel a network request or another broker job here.
    private fun resetFinancials(source: ApiSource) {
        retireCapacity(null)
        financialGeneration++
        financialVersions.values.forEach { it.event?.retired?.complete(Unit) }
        financialVersions.clear()
        pendingBalanceAccounts.clear()
        if (balanceSleeping) {
            balanceJob?.cancel()
            balanceJob = null
            balanceSleeping = false
        }
        balanceCount(BalanceMetric.InvalidatedAccounts, source, financials.size)
        financials.clear()
        balanceStatus()
    }

    private fun retireBalance(id: Long) {
        financialVersions.remove(id)?.event?.retired?.complete(Unit)
        pendingBalanceAccounts.remove(id)
        if (financials.remove(id) != null) balanceCount(BalanceMetric.InvalidatedAccounts)
        // A view may still hold the old session after it disappears from the catalog.
        accountFlows[id.toString()]?.let { flow ->
            flow.value = flow.value.copy(balanceKnown = false, balanceConfirmed = false, equityKnown = false, marginKnown = false,
                equityEstimated = false, dailyPnl = null, drawdown = null)
        }
        balanceStatus()
    }

    private fun queueBalance(id: Long) {
        if (pendingBalanceAccounts.add(id)) balanceCount(BalanceMetric.LogicalRequests)
    }

    // Called under lock after applying the prop. An equal *merged* entity alone
    // can also mean a rejected out-of-order packet or a sparse patch.
    private fun coveredBalanceEcho(type: String, data: JsonObject, raw: JsonObject?, old: JsonObject?,
        next: JsonObject?, owners: Set<Long>?): Boolean {
        val owner = owners?.singleOrNull() ?: return false
        if (raw == null || raw != old || old != next || data.str("eventType") != "Updated" ||
            data.size != 3 || !eligibleBalance(owner) || raw.str("timestamp")?.let(::timestamp) == null) return false
        val complete = when (type) {
            "fill" -> raw.bool("active") != null && raw.long("contractId") != null &&
                raw.long("qty") != null && raw.priceValue("price") != null && raw.str("action") in listOf("Buy", "Sell")
            "position" -> raw.long("contractId") != null && raw.long("netPos") != null &&
                (raw.long("netPos") == 0L || raw.priceValue("netPrice") != null)
            "cashBalance" -> raw.long("currencyId") != null && raw.moneyValue("amount") != null &&
                raw["tradeDate"] is JsonObject
            else -> false
        }
        if (!complete) return false
        if (owner in pendingBalanceAccounts) return true
        val event = financialVersions[owner]?.event
        if (event != null && !event.finished && !event.abandoned && !event.covered && currentBalance(event)) return true
        // Failed/partial reads and a change of session must remain eligible for repair.
        val snapshot = financials[owner] ?: return false
        val session = cmeElectronicSessionAt(now()) ?: return false
        return session.contains(snapshot.received) &&
            listOf("totalCashValue", "netLiq", "initialMargin").all { snapshot.values.moneyValue(it) != null }
    }

    private fun invalidateBalances(owners: Set<Long>?) {
        if (owners == null) balanceCount(BalanceMetric.UnknownOwner)
        val targets = owners?.filter(::eligibleBalance) ?: balanceAccounts()
        if (targets.isNotEmpty()) {
            if (owners == null) balanceCount(BalanceMetric.FullRefresh)
            else balanceCount(BalanceMetric.TargetedRefresh)
        }
        for (id in targets) {
            val prior = financialVersions.remove(id)
            prior?.event?.retired?.complete(Unit)
            if (prior != null && (prior.independent || prior.sending > 0 || prior.event != null || prior.risk != null))
                financialVersions[id] = BalanceVersion(independent = true)
            if (financials.remove(id) != null) balanceCount(BalanceMetric.InvalidatedAccounts)
            queueBalance(id)
        }
        balanceStatus()
        startBalanceWorker()
    }

    /** Start and detach under lock. A late event either joins this worker or creates its successor. */
    private fun startBalanceWorker() {
        if (stopped || !connected || synchronizing || pendingBalanceAccounts.isEmpty() || balanceJob != null) return
        val worker = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext().job
            try {
                while (true) {
                    lock.withLock {
                        if (balanceJob !== self || stopped || !connected || synchronizing || pendingBalanceAccounts.isEmpty()) {
                            if (balanceJob === self) balanceJob = null
                            return@launch
                        }
                        balanceSleeping = true
                    }
                    delay(2_000)
                    val reads = lock.withLock {
                        if (balanceJob !== self) return@launch
                        balanceSleeping = false
                        val batch = balancePlan(pendingBalanceAccounts, ApiSource.ACCOUNT_EVENT)
                        pendingBalanceAccounts.clear()
                        balanceStatus()
                        batch
                    }
                    refreshBalances(reads)
                }
            } finally {
                withContext(NonCancellable) {
                    lock.withLock {
                        if (balanceJob === self) {
                            balanceSleeping = false
                            balanceJob = null
                            if (scope.isActive) startBalanceWorker()
                        }
                    }
                }
            }
        }
        balanceJob = worker
        worker.start()
    }

    private fun balancePlan(ids: Collection<Long>, source: ApiSource): List<BalanceRead> {
        val socket = accountSocket ?: return emptyList()
        if (stopped || !connected || synchronizing) return emptyList()
        return ids.filter(::eligibleBalance).map { id ->
            val version = financialVersions.getOrPut(id) { BalanceVersion() }
            val read = BalanceRead(id, source, financialGeneration, version, socket, credentials.hosts.api)
            if (source == ApiSource.ACCOUNT_EVENT) version.event = read
            if (source == ApiSource.RESYNC || source == ApiSource.CONNECT) balanceCount(BalanceMetric.LogicalRequests, source)
            read
        }
    }

    private fun currentBalance(read: BalanceRead) = !stopped && connected && !synchronizing &&
        read.generation == financialGeneration && read.socket === accountSocket && read.host == credentials.hosts.api &&
        read.version === financialVersions[read.id] && eligibleBalance(read.id) &&
        (!read.sent || read.version.latest == read.serial)

    private fun canSendBalance(read: BalanceRead) =
        !read.abandoned && !read.covered && currentBalance(read) && !balancePause.blocked(now())

    // Under lock at each queue boundary. An event can yield its place once, never its
    // obligation to obtain complete data. RISK never waits for the event worker.
    private fun readyBalance(read: BalanceRead): Boolean {
        if (!canSendBalance(read)) return false
        if (read.source == ApiSource.ACCOUNT_EVENT && !read.yielded) {
            val risk = read.version.risk
            if (risk != null && risk.waiters > 0 && !risk.task.isCompleted && canSendBalance(risk.read)) {
                read.retired = CompletableDeferred()
                read.yieldTo = risk.task
                return false
            }
        }
        return true
    }

    private suspend fun refreshBalance(read: BalanceRead) {
        try {
            sendBalance(read)
            val risk = read.yieldTo ?: return
            // Outside the account lock, both semaphores and REST pacing. A changed
            // version releases the worker even if the old transport has not returned.
            select<Unit> {
                risk.onJoin { }
                checkNotNull(read.retired).onAwait { }
            }
            read.yielded = true
            read.yieldTo = null
            if (lock.withLock { canSendBalance(read) }) sendBalance(read)
        } finally {
            if (!read.sent) balanceCount(BalanceMetric.Unsent, read.source)
            if (read.source == ApiSource.ACCOUNT_EVENT) withContext(NonCancellable) {
                lock.withLock { if (read.version.event === read) read.version.event = null }
            }
        }
    }

    private suspend fun sendBalance(read: BalanceRead) {
        try {
            if (!lock.withLock { readyBalance(read) }) return
            balanceSlots.withPermit {
                balanceCount(BalanceMetric.Admitted, read.source)
                if (!lock.withLock { readyBalance(read) }) return@withPermit
                var issue: BalanceMetric? = null
                var scopedWait: Long? = null
                var reply: JsonObject? = null
                try {
                    reply = withContext(read) {
                        rest("POST", BALANCE_PATH, buildJsonObject { put("accountId", read.id) }, source = read.source)
                    } as? JsonObject
                    issue = balanceProblem(reply, read.id)
                } catch (cancel: CancellationException) {
                    if (cancel is TimeoutCancellationException) issue = BalanceMetric.Timeout
                    if (issue == null || !currentCoroutineContext().isActive) throw cancel
                } catch (error: Exception) {
                    scopedWait = (error as? TradovateRemoteException)?.scopedWaitMs
                    if ((error as? TradovateRemoteException)?.status != NOT_SENT) issue = balanceFailure(error)
                } finally {
                    // Publish a penalty before returning the slot. Only bookkeeping runs non-cancellably.
                    if (read.sent) withContext(NonCancellable) {
                        lock.withLock { finishBalance(read, reply, issue, scopedWait) }
                    }
                }
            }
        } catch (cancel: CancellationException) {
            if (cancel !is TimeoutCancellationException) balanceCount(BalanceMetric.Cancelled, read.source)
            throw cancel
        }
    }

    // Called only after committing the current serial. A substantive change retires this version.
    private fun coverBalanceEvent(read: BalanceRead) {
        val planned = read.version.event
        if (pendingBalanceAccounts.remove(read.id)) {
            // Keep the original window for other changes arriving before its deadline.
            balanceStatus()
        } else if (planned != null && !planned.sent && !planned.covered) {
            planned.covered = true
            planned.retired?.complete(Unit)
        } else return
        balanceCount(BalanceMetric.CoalescedByRisk)
    }

    private fun finishBalance(read: BalanceRead, snapshot: JsonObject?, issue: BalanceMetric?, scopedWait: Long?) {
        read.finished = true
        // Keep the event reference across transport hand-off so an exact echo
        // can see the current read. Never clear a replacement version's request.
        if (read.version.event === read) read.version.event = null
        balanceInFlight--
        read.version.sending--
        balanceStatus()
        if (issue != null) {
            balanceCount(BalanceMetric.RefreshFailed, read.source)
            if (read.shared) balanceCount(BalanceMetric.SharedRequestFailed, read.source)
            balanceCount(issue, read.source)
            if (snapshot != null && "p-time" in snapshot && issue != BalanceMetric.Wait)
                balanceCount(BalanceMetric.Wait, read.source)
            if (snapshot != null && "p-ticket" in snapshot && issue != BalanceMetric.Ticket)
                balanceCount(BalanceMetric.Ticket, read.source)
            // Even an obsolete response can carry a real restriction on the route.
            if (balancePause.record(issue, snapshot, now(), scopedWait)) {
                resetFinancials(read.source)
                if (connected && !stopped) rebuild()
                return
            }
        }
        if (read.abandoned || !currentBalance(read)) {
            // Cancelling the last waiter withdraws its snapshot immediately. A
            // timeout with no response is a failure, not a second, stale reply.
            if (snapshot != null || (!read.abandoned && issue != null))
                balanceCount(BalanceMetric.StaleResponses, read.source)
            return
        }
        val priorFunds = funds(read.id)
        if (issue != null || snapshot == null) {
            if (financials.remove(read.id) != null) balanceCount(BalanceMetric.InvalidatedAccounts, read.source)
        } else {
            val pnl = mapDailyPnl(snapshot, latestUsdCashBalance(read.id), now())
            financials[read.id] = FinancialSnapshot(snapshot, pnl, now())
            if (read.source == ApiSource.RISK && completeEventBalance(snapshot, pnl?.tradingDay))
                coverBalanceEvent(read)
        }
        val updatedFunds = funds(read.id)
        if (priorFunds.zip(updatedFunds).any { (old, new) -> old != null && old != new }) retireCapacity(read.id)
        else if (priorFunds != updatedFunds) clearEvidence(read.id)
        rebuild()
    }

    /** At most four consumers per batch. A risk caller never queues behind a semaphore waiter per child. */
    private suspend fun refreshBalances(reads: List<BalanceRead>) = coroutineScope {
        if (reads.isEmpty()) return@coroutineScope
        val origin = reads.first().source
        ApiDiagnostics.meter?.intent(Intent.ACCOUNT_REFRESH)
        balanceCount(BalanceMetric.RefreshRounds, origin)
        val remaining = ArrayDeque(reads)
        repeat(minOf(4, reads.size)) {
            launch {
                while (true) {
                    val next = lock.withLock { remaining.removeFirstOrNull() } ?: break
                    refreshBalance(next)
                }
            }
        }
    }

    override suspend fun refreshDailyPnl(accountId: String) {
        balanceCount(BalanceMetric.LogicalRequests, ApiSource.RISK)
        if (!market.value.connected || !market.value.tradingReady) return
        val id = accountId.toLongOrNull() ?: return
        currentCoroutineContext().ensureActive()
        val flight = lock.withLock {
            val read = balancePlan(listOf(id), ApiSource.RISK).singleOrNull() ?: return
            if (!canSendBalance(read)) {
                balanceCount(BalanceMetric.Unsent, ApiSource.RISK)
                return
            }
            val prior = read.version.risk
            val group = if (prior != null && !prior.read.sent && !prior.task.isCompleted &&
                !prior.task.isCancelled && canSendBalance(prior.read)) {
                balanceCount(BalanceMetric.CoalescedBeforeSend, ApiSource.RISK)
                prior.read.shared = true
                prior
            } else {
                if (read.version.sending > 0) balanceCount(BalanceMetric.SeparateRiskReads, ApiSource.RISK)
                BalanceFlight(read).also {
                    it.task = scope.async(start = CoroutineStart.LAZY) { refreshBalance(read) }
                    read.version.risk = it
                    balanceGroups++
                }
            }
            group.waiters++
            balanceWaiters++
            balanceStatus()
            group
        }
        var cancellation: CancellationException? = null
        try {
            flight.task.await()
        } catch (cancel: CancellationException) {
            cancellation = cancel
            if (!currentCoroutineContext().isActive) balanceCount(BalanceMetric.WaiterCancelled, ApiSource.RISK)
            throw cancel
        } finally {
            withContext(NonCancellable) {
                val last = lock.withLock {
                    balanceWaiters--
                    if (--flight.waiters == 0) {
                        balanceGroups--
                        val read = flight.read
                        if (read.version.risk === flight) read.version.risk = null
                        if (!read.finished) {
                            read.abandoned = true
                            // A cancelled last reader cannot vouch for this snapshot. A
                            // newer serial, if any, remains the sole owner of its result.
                            if (read.sent && currentBalance(read) && financials.remove(id) != null) {
                                retireCapacity(id)
                                balanceCount(BalanceMetric.InvalidatedAccounts, ApiSource.RISK)
                                rebuild()
                            }
                        }
                    }
                    balanceStatus()
                    flight.waiters == 0
                }
                if (last && !flight.task.isCompleted) {
                    // A slow transport's cancellation cleanup must not extend the
                    // caller's own risk deadline. The broker scope still owns the job.
                    flight.task.cancel(cancellation)
                    if (cancellation !is TimeoutCancellationException) flight.task.join()
                }
            }
        }
    }

    // Optional analytics reads never call synchronizeAccount, publish to account flows, or
    // write into the live entity book. Each queue hand-off rechecks this login's generation.
    private val analyticsReadLock = Mutex()
    private val analyticsFeePolicy = FeeReadPolicy()

    override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch {
        fun empty(gap: HistoryGap) = HistoryBatch(fromMs, untilMs, gap = gap)
        val owner = accountId.toLongOrNull()?.takeIf { it > 0 && it.toString() == accountId }
            ?: return empty(HistoryGap.NO_PERMISSION)
        if (untilMs <= fromMs || symbol?.isBlank() == true) return empty(HistoryGap.UNAVAILABLE)
        if (!analyticsReadLock.tryLock()) return empty(HistoryGap.PARTIAL)
        try {
            // Prefer the existing hydration worker's result over duplicate items/fee requests.
            lock.withLock {
                if (!connected || stopped || synchronizing) return empty(HistoryGap.UNAVAILABLE)
                if (!authorizedFeeOwner(owner)) return empty(HistoryGap.NO_PERMISSION)
                historyDetailsJob
            }?.join()
            val source = lock.withLock {
                if (!connected || stopped || synchronizing) return empty(HistoryGap.UNAVAILABLE)
                if (!authorizedFeeOwner(owner)) return empty(HistoryGap.NO_PERMISSION)
                if (apiBudget.paused() || !apiBudget.permits(BudgetWork.HISTORY_DETAILS)) return empty(HistoryGap.RATE_LIMIT)
                TdvHistorySource(historyGeneration, historyDetailsRevision, credentials.hosts.api, feeEndpoint(),
                    book, contractSpecs.toMap(), fillFees.toMap())
            }
            fun current() = connected && !stopped && !synchronizing && source.generation == historyGeneration &&
                source.revision == historyDetailsRevision && source.host == credentials.hosts.api && authorizedFeeOwner(owner)
            val batch = source.read(owner, symbol, fromMs, untilMs, analyticsFeePolicy, now) { path ->
                if (apiBudget.pressure >= ApiPressure.YELLOW) delay(1_000)
                val fee = path.startsWith("fillFee/")
                rest("GET", path, source = ApiSource.TRADE_HISTORY, eligible = {
                    current() && !apiBudget.paused() &&
                        apiBudget.permits(if (fee) BudgetWork.FEE else BudgetWork.HISTORY_DETAILS) &&
                        (!fee || (feeReads.allowed(source.endpoint, now()) && feeFlight == null))
                })
            }
            return lock.withLock { if (current()) batch else empty(HistoryGap.PARTIAL) }
        } finally {
            analyticsReadLock.unlock()
        }
    }

    private fun feeEndpoint() = releaseFeeCapabilities.endpoint(credentials.environment, credentials.hosts, verifiedFillFeeItemsHost)

    private fun feeStatus() {
        val meter = ApiDiagnostics.meter ?: return
        val flying = feeFlight
        val pending = feeLedger.missing - (flying?.targets?.count(feeLedger::current) ?: 0)
        meter.feeGauge(diagnosticIdentity, if (stopped) null else feeReads.gauge(feeEndpoint(), now(), pending,
            flying?.targets?.size ?: 0, feeLedger.conflict))
    }

    private fun resetFees(rows: List<JsonObject> = emptyList()) {
        historyGeneration++
        feeCount(FeeMetric.FullRefresh)
        feeLedger.clear()
        feeLedger.reconcile(feeTargets())
        feeLedger.snapshot(rows, feeEndpoint())
        feeStatus()
    }

    /** Immediately retire superseded numbers, even while the worker is suspended on another batch.
     * Only pairedTrades builds new totals and applies partial-close allocation. */
    private fun hideFee(account: Long, pairs: Set<String>) {
        val flow = accountFlows[account.toString()] ?: return
        val before = flow.value
        if (before.trades.any { it.id in pairs && it.feesMicros != null }) {
            flow.value = before.copy(trades = before.trades.map {
                if (it.id in pairs) it.copy(feesMicros = null, netPnlMicros = null) else it
            })
        }
    }

    private fun publishFees() {
        for ((account, flow) in accountFlows) {
            val owner = account.toLongOrNull() ?: continue
            if (authorizedFeeOwner(owner)) {
                flow.value = flow.value.copy(trades = pairedTrades(book, owner, contractSpecs, fillFees))
            }
        }
        feePublicationPending = false
    }

    private fun feeEvent(data: JsonObject, firstRecord: Boolean = false) {
        if (!connected || stopped) return
        when (feeLedger.event(feeEndpoint(), data, feeFlight, firstRecord, ::hideFee)) {
            FeeLedger.Change.NONE -> return
            FeeLedger.Change.UNKNOWN -> {
                // No reliable masterid. Do not let an old association survive the fallback.
                feeCount(FeeMetric.InvalidMapping)
                if (fillFees.isNotEmpty() || feeFlight?.revision == historyGeneration) {
                    resetFees()
                    publishFees()
                }
            }
            FeeLedger.Change.APPLIED -> feePublicationPending = true
            FeeLedger.Change.REFRESH -> feeCount(FeeMetric.IncrementalRefresh)
        }
        feeStatus()
        scheduleHistoryDetails(hydrate = false)
    }

    /** Caller holds lock. Only a sync/ambiguous reset changes the generation. Changes noticed
     * while reading are picked up on the next pass, without discarding unrelated results. */
    private fun scheduleHistoryDetails(hydrate: Boolean = true) {
        historyDetailsRevision++
        if (hydrate) historyHydrationPending = true
        if (historyDetailsJob?.isActive == true) return
        historyDetailsJob = scope.launch {
            while (true) {
                val (needsEntities, generation) = lock.withLock {
                    val work = historyHydrationPending to historyGeneration
                    historyHydrationPending = false
                    work
                }
                if (needsEntities) hydrateTradeEntities(generation)
                // A split fill may produce several pair events a few ms apart. Give a short batch
                // one fixed window, outside the broker lock. New events never restart the clock.
                val collectFees = lock.withLock {
                    val endpoint = feeEndpoint()
                    feeReads.allowed(endpoint, now()) &&
                        (!needsEntities || (endpoint == FeeEndpoint.ITEMS && feeLedger.missing in 1 until endpoint.size))
                }
                if (collectFees) delay(FEE_BURST_MS)
                val revision = lock.withLock {
                    if (!stopped && connected && !synchronizing) {
                        if (needsEntities) feeLedger.reconcile(feeTargets())
                        if (feePublicationPending) publishFees()
                    }
                    // Account for all fee deltas already folded into this pass.
                    historyDetailsRevision
                }
                readFillFees()
                lock.withLock {
                    if (revision == historyDetailsRevision && !historyHydrationPending) {
                        historyDetailsJob = null
                        return@launch
                    }
                }
            }
        }
    }

    private fun currentHistory(revision: Long) =
        !stopped && connected && !synchronizing && !historyHydrationPending && revision == historyGeneration

    private fun authorizedFeeOwner(account: Long): Boolean {
        if (account !in authorizedAccounts) return false
        val entity = book.item("account", account) ?: return false
        return entity.bool("closed") != true
    }

    private fun feeTargets(): List<FeeTarget> {
        val paired = book.list("fillPair").filter { it.bool("active") == true }
            .flatMap { listOfNotNull(it.long("buyFillId"), it.long("sellFillId")) }.toSet()
        return book.list("fill").asSequence()
            .filter { it.bool("active") == true && it.long("id") in paired }
            .sortedByDescending { it.str("timestamp") }
            .mapNotNull { fill ->
                val id = fill.long("id")?.takeIf { it > 0 } ?: return@mapNotNull null
                val order = fill.long("orderId") ?: return@mapNotNull null
                val owner = book.item("order", order)?.long("accountId") ?: return@mapNotNull null
                if (!authorizedFeeOwner(owner)) return@mapNotNull null
                FeeTarget(id, order, owner)
            }.distinctBy { it.id }.toList()
    }

    private fun currentTarget(target: FeeTarget) = feeLedger.current(target) && authorizedFeeOwner(target.account) &&
        book.item("order", target.order)?.long("accountId") == target.account &&
        book.item("fill", target.id)?.let { it.long("orderId") == target.order && it.bool("active") == true } == true

    private fun currentContext(batch: FeeBatch) = !stopped && connected && !synchronizing &&
        batch.revision == historyGeneration && credentials.hosts.api == batch.host && batch.endpoint == feeEndpoint()

    private fun currentBatch(batch: FeeBatch) = currentContext(batch) && batch.targets.all(::currentTarget)

    private data class FeePlan(val generation: Long, val host: String, val endpoint: FeeEndpoint, val ids: List<Long>)

    private suspend fun readFillFees() {
        val plan = lock.withLock {
            if (stopped || !connected || synchronizing) return
            val endpoint = feeEndpoint()
            feeStatus()
            if (!feeReads.allowed(endpoint, now())) {
                if (feeLedger.missing > 0) feeCount(FeeMetric.SkippedDuringCooldown)
                return
            }
            if (apiBudget.paused() || !apiBudget.permits(BudgetWork.FEE)) {
                if (!deferredFees && feeLedger.missing > 0) apiBudget.defer()
                deferredFees = feeLedger.missing > 0
                return
            }
            deferredFees = false
            val pending = feeLedger.pending()
            if (ApiDiagnostics.enabled) feeCount(FeeMetric.CacheHit, fillFees.values.count { it != null })
            feeCount(FeeMetric.CacheMiss, pending.size)
            FeePlan(historyGeneration, credentials.hosts.api, endpoint, pending)
        }
        val endpoint = plan.endpoint
        for (ids in plan.ids.asSequence().chunked(endpoint.size)) {
            currentCoroutineContext().ensureActive()
            if (apiBudget.pressure == ApiPressure.YELLOW) delay(1_000)
            val batch = lock.withLock {
                if (!apiBudget.permits(BudgetWork.FEE)) {
                    deferredFees = true
                    return
                }
                if (plan.generation != historyGeneration || plan.host != credentials.hosts.api ||
                    stopped || !connected || synchronizing) return
                // Pin the latest per-fill tokens only when this group reaches the head of the plan.
                val group = ids.mapNotNull(feeLedger::pendingTarget).filter(::currentTarget)
                if (group.isEmpty()) null else FeeBatch(plan.generation, plan.host, endpoint, group)
            } ?: continue
            val reply = try {
                withContext(batch) { rest("GET", batch.path, source = ApiSource.TRADE_HISTORY) }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                val status = (error as? TradovateRemoteException)?.status ?: 0
                lock.withLock {
                    feeFlight = null
                    // A stale limit still governs the next revision.
                    if (error is TimeoutCancellationException || error.isRequestTimeout()) feeReads.stop(endpoint, FeeIssue.TIMEOUT, now())
                    else if (status != NOT_SENT) feeReads.failure(endpoint, status, now(), (error as? TradovateRemoteException)?.scopedWaitMs)
                    feeStatus()
                }
                return
            }
            lock.withLock {
                feeFlight = null
                val rows = feeReads.decode(batch, reply, now())
                if (rows == null) { feeStatus(); return }
                if (!currentContext(batch)) {
                    feeCount(FeeMetric.StaleResponses, batch.targets.size)
                    feeStatus()
                    return
                }
                var submitted = false
                for (target in batch.targets) {
                    if (!currentTarget(target)) {
                        feeCount(FeeMetric.StaleResponses)
                        continue
                    }
                    feeLedger.commit(target, endpoint, rows[target.id])
                    submitted = true
                }
                if (submitted || feePublicationPending) publishFees()
                feeStatus()
            }
        }
    }

    private suspend fun hydrateTradeEntities(revision: Long) {
        // Only historical hydration is optional. Live metadata shares the same cache.
        if (lock.withLock {
            val pause = apiBudget.paused() || !apiBudget.permits(BudgetWork.HISTORY_DETAILS)
            if (!deferredEntities && pause) apiBudget.defer()
            deferredEntities = pause
            deferredEntities
        }) return
        for (type in listOf("fill", "order")) {
            val missing = lock.withLock {
                val paired = book.list("fillPair").filter { it.bool("active") == true }
                    .flatMap { listOfNotNull(it.long("buyFillId"), it.long("sellFillId")) }.distinct()
                val ids = if (type == "fill") paired else paired.mapNotNull { book.item("fill", it)?.long("orderId") }.distinct()
                ids.filter { it > 0 && book.item(type, it) == null }
            }
            for (ids in missing.chunked(50)) {
                if (apiBudget.pressure >= ApiPressure.YELLOW) delay(1_000)
                if (lock.withLock { !currentHistory(revision) }) return
                val rows = try { rest("GET", "$type/items?ids=${ids.joinToString(",")}", source = ApiSource.TRADE_HISTORY) as? JsonArray }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (e: TradovateRemoteException) { if (e.status in setOf(NOT_SENT, 429, PENALTY_STATUS)) return else null }
                    catch (_: Exception) { null }
                lock.withLock {
                    if (currentHistory(revision)) rows?.filterIsInstance<JsonObject>()?.filter { it.long("id") in ids && book.item(type, it.long("id") ?: 0) == null }
                        ?.filter { type != "order" || it.long("accountId") in authorizedAccounts }?.forEach { book.apply(type, it) }
                }
            }
        }
        val contracts = lock.withLock {
            val ownOrders = book.list("order").filter { it.long("accountId") in authorizedAccounts }.mapNotNull { it.long("id") }.toSet()
            book.list("fill").filter { it.long("orderId") in ownOrders }.mapNotNull { it.long("contractId") }.distinct()
        }
        if (lock.withLock { currentHistory(revision) }) withContext(BudgetContext { BudgetWork.HISTORY_DETAILS }) { hydrateContracts(contracts) }
    }

    private suspend fun accountEvent(frame: JsonObject, sourceSocket: TradovateSocket) {
        if (frame.str("e") != "props") return
        val data = frame["d"] as? JsonObject ?: return
        lock.withLock {
            if (sourceSocket !== accountSocket || stopped || (!connected && !synchronizing && !connecting)) return
            if (data.str("entityType") in financialEntities) balanceCount(BalanceMetric.EventReceived)
            if (synchronizing) {
                if (queuedEvents.size >= 10_000) throw TradovateRemoteException(0, "账户同步事件过多")
                queuedEvents.add(data)
            } else {
                val type = data.str("entityType")
                if (type == "executionReport") {
                    // No rebuild, balance invalidation or metadata requests.
                    copyCancels?.event(data)
                    fundedNextRejection(data)
                    return
                }
                val entityId = (data["entity"] as? JsonObject)?.long("id")
                val old = if (type != null && entityId != null) book.item(type, entityId) else null
                val previousVersion = if (type == "orderVersion")
                    ((data["entity"] as? JsonObject)?.long("orderId") ?: old?.long("orderId"))?.let(book::orderVersion) else null
                book.event(data)
                if (type == "fillFee") {
                    // A fee cannot confirm an order, change exposure, or supply contract metadata.
                    // Keep its ledger update, but skip the account-wide order scan under this lock.
                    feeEvent(data, firstRecord = old == null)
                    return
                }
                val next = if (type != null && entityId != null) book.item(type, entityId) else null
                if (type == "order") copyCancels?.orderChanged(old, next)
                exposureChanges.record(book, type, old, next, previousVersion)
                riskChanged(type, old, next, entityId)
                if (type in setOf("orderStrategy", "orderStrategyLink", "contractMaturity", "product", "contract", "currency", "exchange") &&
                    old != next) capacityChanged()
                // Display data: it moves the drawdown figures and nothing about orders or positions.
                if (data.str("entityType") in DRAWDOWN_ENTITY_TYPES) { rebuild(); return }
                val ownershipChanged = when (type) {
                    "order" -> old?.long("accountId") != next?.long("accountId") &&
                        book.list("fill").any { it.long("orderId") == entityId }
                    "account" -> old?.bool("closed") != next?.bool("closed") || (old == null) != (next == null)
                    else -> false
                }
                if (type == "currency" && old?.str("name") != next?.str("name")) {
                    resetFees()
                    scheduleHistoryDetails(hydrate = false)
                } else if (ownershipChanged || type == "fill" || type == "fillPair") {
                    if (type == "fill" && old != next && entityId != null) feeLedger.changedFill(entityId)
                    feeLedger.reconcile(feeTargets())
                    scheduleHistoryDetails()
                }
                when {
                    type != null && type in financialEntities -> {
                        val raw = data["entity"] as? JsonObject
                        val owners = book.balanceOwners(type, raw, old, next)
                        if (!coveredBalanceEcho(type, data, raw, old, next, owners)) invalidateBalances(owners)
                    }
                    type == "account" && entityId != null && ownershipChanged -> {
                        if (eligibleBalance(entityId)) invalidateBalances(setOf(entityId)) else retireBalance(entityId)
                    }
                    type == "order" && ownershipChanged && old != null -> {
                        val before = old.long("accountId")
                        val after = next?.long("accountId")
                        invalidateBalances(if (before != null && after != null) setOf(before, after) else null)
                    }
                }
                val deletedId = if (data.str("eventType").equals("Deleted", true)) (data["entity"] as? JsonObject)?.long("id") else null
                reconcile(deletedPositionId = deletedId.takeIf { data.str("entityType") == "position" },
                    deletedOrderId = deletedId.takeIf { data.str("entityType") == "order" })
                val owner = old?.takeIf { type == "position" }?.long("accountId")?.toString()
                val prior = owner?.let { accountFlows[it]?.value }
                rebuild()
                if (prior != null && connected && !connecting && !stopped) {
                    val contract = old.long("contractId")
                    val after = accountFlows[prior.accountId]?.value
                    if (after != null && contract != null) {
                        protectionResizer.changed(prior, after, "${prior.accountId}:$contract", followGrowth = true)
                    }
                }
                if (!stopped) tradeFillTracker.event(book, authorizedAccounts, data).forEach { tradeEvents.tryEmit(it) }
            }
        }
        if (metadataJob?.isActive != true) metadataJob = scope.launch {
            // Positions and working orders require their own specs even under pressure.
            // Extra, unrelated book rows need not start metadata reads on every WS event.
            if (apiBudget.pressure == ApiPressure.NORMAL) hydrateContracts()
            else {
                val required = lock.withLock {
                    book.list("position").filter { (it.long("netPos") ?: 0) != 0L }.mapNotNull { it.long("contractId") } +
                        book.list("order").filter(::activeOrder).mapNotNull { it.long("contractId") }
                }
                hydrateContracts(required)
            }
        }
    }

    private fun chartCacheKey(series: Pair<String, Timeframe>, source: String): Pair<String, Timeframe> = source to series.second

    // A chart and its weekly view consume one immutable D1 snapshot. Replacing a day (including
    // a correction to an earlier high) invalidates the view; quote-only updates do no folding.
    private fun installChartBars(series: IntradayKey, rows: List<Candle>) {
        if (series.second == Timeframe.D1 && history[series] !== rows) {
            weeklyViews = weeklyViews + (series.first to lazy { aggregateTradingWeeks(rows) })
        }
        history = history + (series to rows)
    }

    override fun history(symbol: String, timeframe: Timeframe): List<Candle> =
        if (timeframe == Timeframe.W1) weeklyViews[symbol]?.value.orEmpty() else history[symbol to timeframe].orEmpty()

    override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean): CachedCandleHistory =
        withContext(Dispatchers.Default) {
            val disk = if (regular) regularCache else candleCache
            val at = now()
            val saved = disk.history(symbol to timeframe, at)
            val result = if (timeframe == Timeframe.W1 && !regular)
                cachedTradingWeeks(disk.history(symbol to Timeframe.D1, at), saved, at, symbol)
            else saved
            ApiDiagnostics.cache(HistoryLookup.DISK, result.candles.isNotEmpty())
            result
        }

    override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
        candles: List<Candle>, regular: Boolean) {
        val disk = if (regular) regularCache else candleCache
        val at = now()
        if (timeframe == Timeframe.W1 && !regular) {
            val start = firstWeeklyOpen(span.start)
            val end = tradingWeekStart(minOf(span.end, at))
            if (end > start) disk.saveRange(symbol to timeframe, candles.filter { it.timeMs in start until end },
                CandleHistorySpan(start, end), at)
        } else disk.saveRange(symbol to timeframe, candles, span, at)
    }

    private fun firstWeeklyOpen(start: Long): Long =
        tradingWeekStart(start).let { if (it < start) it + Timeframe.W1.millis else it }

    override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult =
        historyFrom(symbol, timeframe, startMs, endMs, ApiSource.HISTORY)

    internal suspend fun historyFrom(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long,
        origin: ApiSource): HistoricalRangeResult =
        historyFrom(symbol, timeframe, startMs, endMs, origin, pine = false)

    /** Live indicator warm-up only. Replay, manual pans and matching keep their original policies. */
    suspend fun pineHistory(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult =
        historyFrom(symbol, timeframe, startMs, endMs, ApiSource.INDICATOR, pine = true)

    private suspend fun historyFrom(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long,
        origin: ApiSource, pine: Boolean): HistoricalRangeResult {
        if (timeframe != Timeframe.W1) ApiDiagnostics.meter?.intent(Intent.HISTORY_RANGE)
        require(startMs >= 0 && startMs < endMs) { "历史数据日期范围无效" }
        check(marketReady && !stopped) { "券商行情尚未连接" }
        if (timeframe == Timeframe.W1) {
            val from = firstWeeklyOpen(startMs)
            if (from >= endMs) return HistoricalRangeResult(emptyList(), cacheable = true,
                requestStatistics = HistoricalRequestStatistics(0, 0))
            // Complete the shared D1 pager before folding. A page boundary can split a week.
            val daily = historyFrom(symbol, Timeframe.D1, from, endMs, origin, pine)
            return daily.copy(candles = aggregateTradingWeeks(daily.candles, from))
        }
        val inherited = currentCoroutineContext()[HistoryRequestContext]?.priority
        val series = symbol to timeframe
        val demand = HistoryDemand(origin) {
            when {
                origin == ApiSource.USER && foregroundHistory.value -> 0
                inherited != null -> inherited()
                else -> historyPriority(series, origin == ApiSource.PRELOAD)
            }
        }
        val (key, read) = lock.withLock {
            check(!isResetting(symbol) && marketReady && !stopped) { "历史行情正在切换" }
            val exact = HistoryKey(checkNotNull(marketSocket), symbol, timeframe, startMs, endMs)
            // Indicators can also join an in-flight native seconds history read for
            // a fully closed subrange. Never broaden or delay a user-initiated read.
            val closedSeconds = pine && timeframe.isSeconds && endMs <= now() - timeframe.millis
            val key = if (!pine || exact in historyReads) exact else historyReads.entries.firstOrNull { (k, r) ->
                (r.pine || closedSeconds && r.source() == ApiSource.HISTORY) &&
                    !r.task.isCompleted && !r.task.isCancelled && k.socket === exact.socket &&
                    k.symbol == symbol && k.frame == timeframe && k.start <= startMs && k.end >= endMs
            }?.key ?: exact
            val read = historyReads[key]?.takeUnless { it.task.isCompleted || it.task.isCancelled } ?: HistoryRead(pine).also { flight ->
                val trace = if (ApiDiagnostics.enabled) HistoryTrace(symbol, timeframe.seconds, startMs, endMs) else null
                val context = HistoryRequestContext(flight::rank)
                flight.task = scope.async(if (trace == null) context else context + trace, start = CoroutineStart.LAZY) {
                    runCatching { loadHistoryRange(key, flight) }.also { trace?.finish(it.exceptionOrNull()) }
                }
                historyReads[key] = flight
            }
            read.callers.value += demand
            key to read
        }
        try {
            if (read.callers.value.size > 1) historyScheduler.reconsider()
            val result = try {
                read.task.await().getOrThrow()
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (read.ackTimedOut) throw HistoryPageFailure(PageIssue.ACK_TIMEOUT)
                throw cancel
            }
            lock.withLock { check(marketSocket === key.socket && marketReady && !stopped && !isResetting(symbol)) }
            if (key.start != startMs || key.end != endMs)
                return result.copy(candles = result.candles.filter { it.timeMs in startMs until endMs })
            return result
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    read.callers.value -= demand
                    if (read.callers.value.isEmpty() && historyReads[key] === read) {
                        historyReads.remove(key)
                        read.task.cancel()
                    }
                }
            }
        }
    }

    private suspend fun loadHistoryRange(key: HistoryKey, read: HistoryRead): HistoricalRangeResult {
        val (socket, symbol, timeframe, startMs, endMs) = key
        val warning = if (symbol.startsWith("@")) "券商连续历史的拼接或复权规则未确认" else null
        val time = now()
        if (read.pine && candleCacheStore != null) {
            val writer = lock.withLock { candleCache }
            return readPineHistory(writer, symbol to timeframe, startMs, endMs, time, warning, current = {
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    check(marketSocket === socket && marketReady && !stopped && !isResetting(symbol) && writer === candleCache)
                }
            }) { start, end -> fetchHistoryRange(key.copy(start = start, end = end), read, warning) }
        }
        // Do not infer coverage across a gap or reuse the still-forming end of the series.
        if (candleCacheStore != null && endMs <= time - timeframe.millis) {
            val snapshot = candleCache.history(symbol to timeframe, time)
            val covered = snapshot.coverage.any { it.start <= startMs && it.end >= endMs }
            val cached = if (covered) snapshot.candles.filter { it.timeMs in startMs until endMs } else emptyList()
            ApiDiagnostics.cache(HistoryLookup.DISK, cached.isNotEmpty())
            if (cached.isNotEmpty()) return HistoricalRangeResult(cached, warning, cacheable = true,
                requestStatistics = HistoricalRequestStatistics(0, 0))
        }
        return fetchHistoryRange(key, read, warning)
    }

    private suspend fun fetchHistoryRange(key: HistoryKey, read: HistoryRead, warning: String?): HistoricalRangeResult {
        val (socket, symbol, timeframe, startMs, endMs) = key
        val load = ChartLoad(emptyList(), startMs, extended = true, maxFreshPages = Int.MAX_VALUE, requireRangeCoverage = true)
        var before = endMs - 1
        var requests = 0
        var largestReply = 0
        while (true) {
            lock.withLock {
                check(socket === marketSocket && marketReady && !stopped)
                load.beginPage()
            }
            preloadPage(symbol to timeframe, load, chartBackfillRange(startMs, before), historyOnly = true,
                origin = read.source(), socket = socket, demand = read, closest = before)
            val next = lock.withLock {
                if (load.failed) throw HistoryPageFailure(
                    if (load.invalidPacket) PageIssue.INVALID_PACKET else PageIssue.REPEATED_PAGE)
                requests++
                largestReply = maxOf(largestReply, load.pageBarCount)
                if (load.complete) null else load.nextPageBefore ?: throw HistoryPageFailure(PageIssue.NO_PROGRESS)
            } ?: break
            if (next > before || next <= startMs) throw HistoryPageFailure(PageIssue.NO_PROGRESS)
            before = next - 1
        }
        val bars = lock.withLock { load.candles.filter { it.timeMs in startMs until endMs } }
        return HistoricalRangeResult(bars, warning, cacheable = true,
            requestStatistics = HistoricalRequestStatistics(requests, largestReply))
    }
    override fun watch(symbol: String, timeframe: Timeframe) = watchAll(listOf(symbol to timeframe))

    override fun chartSymbols(): Set<String> = watched.mapTo(mutableSetOf()) { it.first } +
        rangeTargets.value.map { it.symbol } + regularTargets.value.visible.map { it.first }

    override suspend fun relatedChartSymbols(symbols: Set<String>): Set<String> = lock.withLock {
        val result = symbols.toMutableSet()
        continuousRoutes.forEach { (alias, route) ->
            route.spec.tradeSymbol?.let { contract -> if (alias in symbols || contract in symbols) { result.add(alias); result.add(contract) } }
        }
        result
    }

    override suspend fun clearChartHistory(symbols: Set<String>?) {
        fun selected(symbol: String) = symbols == null || symbol in symbols
        val freshStore = candleCacheStore?.newSession()
        val (jobs, oldIds) = lock.withLock {
            dailyCache.clear()
            cacheResetState.value = CacheResetState(true, symbols)
            minuteTails.keys.removeAll { selected(it.first) }
            dirtyTails.keys.removeAll { selected(it.first) }
            dirtyPreviews.keys.removeAll { selected(it.first) }
            previewSymbols()
                .filter(::selected).forEach(::discardPreviews)
            tailStore = freshStore
            val streams = rangeSubscriptions.filterKeys { selected(it.symbol) }.values.toList()
            val allJobs = historyReads.filterKeys { selected(it.symbol) }.values.map { it.task } +
                rangeReads.filterKeys { selected(it.stream.series.symbol) }.values.map { it.task } +
                watchJobs.filterKeys { selected(it.first) }.values.toList() +
                chartBackfillJobs.filterKeys { selected(it.first) }.values.toList() +
                minuteRecoveryJobs.filterKeys { selected(it.first) }.values.toList() +
                preloadRunning.values.toList() + listOfNotNull(preloadJob, cacheSaveJob) +
                streams.flatMap { listOfNotNull(it.gapJob, it.historyTimeout) }
            allJobs.forEach { it.cancel() }
            val retired = charts.filterValues { selected(it.page.series.first) }
            val ids = retired.values.map { it.wireId } + streams.flatMap { it.cancelIds }
            cancelledChartIds.addAll(retired.keys)
            retired.keys.forEach(charts::remove)
            for (stream in streams) {
                listOfNotNull(stream.historicalId, stream.realtimeId).forEach { id ->
                    cancelledChartIds.add(id); rangeChannels.remove(id)
                }
            }
            rangeSubscriptions.keys.removeAll { selected(it.symbol) }
            mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { !selected(it.symbol) }
            history = history.filterKeys { !selected(it.first) }
            weeklyViews = weeklyViews.filterKeys { !selected(it) }
            cachedHistory.keys.removeAll { selected(it.first) }
            dirtyHistory.keys.removeAll { selected(it.first) }
            regularSeries.keys.removeAll { selected(it.first) }
            regularDirty.keys.removeAll { selected(it.first) }
            regularRetryAt.keys.removeAll { selected(it.first) }
            mutableRegularHistory.value = mutableRegularHistory.value.filterKeys { !selected(it.first) }
            preloadRetryAt.keys.removeAll { selected(it.first) }
            preloadDeepRetryAt.keys.removeAll { selected(it.first) }
            preloadFailures.keys.removeAll { selected(it.first) }
            preloadDeepPending.removeAll { selected(it.first) }
            continuousChartProgress.keys.removeAll { selected(it.first) }
            continuousChartLiveBar.keys.removeAll { selected(it.first) }
            continuousChartRetryAfter.keys.removeAll { selected(it.first) }
            candleCache = CandleCache(freshStore, "v2-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
            regularCache = CandleCache(freshStore, "rth-chi0830-1515-v1-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
            rangeCache = RangeHistoryCache(freshStore, "tradovate-${credentials.environment.wire}-${credentials.userId}", chartCacheCapacity)
            publish()
            allJobs to ids
        }
        jobs.joinAll()
        chartWatchLock.withLock {
            // Any non-cancellable chart acknowledgement has now finished binding its IDs.
            val late = lock.withLock {
                val retired = charts.filterValues { selected(it.page.series.first) }
                cancelledChartIds.addAll(retired.keys)
                retired.keys.forEach(charts::remove)
                history = history.filterKeys { !selected(it.first) }
                weeklyViews = weeklyViews.filterKeys { !selected(it) }
                cachedHistory.keys.removeAll { selected(it.first) }
                dirtyHistory.keys.removeAll { selected(it.first) }
                regularSeries.keys.removeAll { selected(it.first) }
                regularDirty.keys.removeAll { selected(it.first) }
                mutableRegularHistory.value = mutableRegularHistory.value.filterKeys { !selected(it.first) }
                retired.values.map { it.wireId }
            }
            val socket = marketSocket
            if (socket != null && marketReady && !stopped && (oldIds.isNotEmpty() || late.isNotEmpty()))
                cancelExtraCharts(socket, (oldIds + late).distinct())
        }
        lock.withLock {
            cacheResetState.value = CacheResetState()
            preloadJob = null
            cacheSaveJob = null
            if (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty() || dirtyTails.isNotEmpty() || dirtyPreviews.isNotEmpty()) scheduleCandleCacheSave()
            publish()
        }
        watched.filter { selected(it.first) }.forEach { startWatch(it, forceRefresh = true) }
        reconcileRangeCharts()
        startPreload()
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
        day: CmeElectronicSession): List<RangeCandle>? = sharedRangeRead(series, boundary, day)

    override suspend fun olderRange(series: RangeSeries, boundary: List<RangeCandle>): List<RangeCandle> =
        sharedRangeRead(series, boundary, null).orEmpty()

    private fun rangeInstrument(series: RangeSeries) = contractSpecs.values.firstOrNull { it.symbol == series.symbol }

    // Under lock. No cache of finished results. Never join a live subscription or gap repair.
    private fun currentRange(key: RangeKey): Boolean {
        val series = key.stream.series
        return !stopped && marketReady && !isResetting(series.symbol) && marketSocket === key.socket &&
            accountSocket === key.login && authorizedAccounts == key.accounts && series in rangeTargets.value &&
            rangeSubscriptions[series] === key.stream && rangeInstrument(series) == key.instrument
    }

    private suspend fun sharedRangeRead(series: RangeSeries, boundary: List<RangeCandle>,
        day: CmeElectronicSession?): List<RangeCandle>? {
        val anchor = boundary.toList()
        val (key, read) = lock.withLock {
            val key = RangeKey(marketSocket ?: return null, accountSocket, authorizedAccounts,
                rangeSubscriptions[series] ?: return null, rangeInstrument(series), day, anchor)
            if (!currentRange(key)) return null
            val read = rangeReads[key]?.takeUnless { it.task.isCancelled || it.task.isCompleted } ?:
                RangeRead(scope.async(HistoryRequestContext { rangePriority(series) }, start = CoroutineStart.LAZY) {
                    loadRangeRead(key)
                }).also { rangeReads[key] = it }
            read.callers++
            key to read
        }
        try {
            val bars = read.task.await()
            return bars?.takeIf { lock.withLock { currentRange(key) } }
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (lock.withLock { currentRange(key) }) throw cancel
            return null
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--read.callers == 0 && rangeReads[key] === read) {
                        rangeReads.remove(key)
                        read.task.cancel()
                    }
                }
            }
        }
    }

    private suspend fun loadRangeRead(key: RangeKey): List<RangeCandle>? {
        val series = key.stream.series
        val boundary = key.boundary
        suspend fun page(start: Long, end: Long): List<RangeCandle>? {
            if (!lock.withLock { currentRange(key) }) return null
            return readRangePage(key.socket, series, start, end)
        }
        if (key.day != null) return readRangeTradingDay(boundary, key.day, RANGE_HISTORY_BARS, ::page)
        val edge = boundary.firstOrNull() ?: return null
        val start = (edge.timeMs - 30L * 86_400_000L).coerceAtLeast(0L)
        val end = (boundary.getOrNull(1)?.timeMs ?: edge.timeMs) + 1_000L
        val rows = page(start, end) ?: return null
        val byKey = rows.associateBy { it.key }
        if (!rangeReplayKeysSafe(rows) || byKey[edge.key] != edge ||
            boundary.any { byKey[it.key]?.let { row -> row != it } == true } ||
            !lock.withLock { currentRange(key) }) return null
        val saved = rangeCache.read(series, now())
        val last = saved.lastOrNull()
        val previous = saved.getOrNull(saved.lastIndex - 1)
        return if (last != null && byKey[last.key] == last &&
            (!rangeHasFallbackKeys(saved) || previous != null && byKey[previous.key] == previous))
            mergeRangeCandles(saved, rows, Int.MAX_VALUE) else rows
    }

    private fun reconcileRangeCharts(retry: RangeSeries? = null) {
        if (cacheResetting) return
        if (rangeTargets.value.isEmpty() && mutableRangeCharts.value.isEmpty()) return
        scope.launch {
            chartWatchLock.withLock watchLock@ {
                val socket = marketSocket
                val desired = rangeTargets.value
                val ids = lock.withLock {
                    val changes = rangeSubscriptionChange(rangeSubscriptions.keys, desired)
                    mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { it in desired && it != retry }
                    (changes.unsubscribe + listOfNotNull(retry)).flatMap { series ->
                        val stream = rangeSubscriptions.remove(series) ?: return@flatMap emptyList()
                        rangeReads.filterKeys { it.stream === stream }.values.forEach { it.task.cancel() }
                        stream.historyTimeout?.cancel()
                        stream.gapJob?.cancel()
                        for (id in listOfNotNull(stream.historicalId, stream.realtimeId)) {
                            cancelledChartIds.add(id)
                            rangeChannels.remove(id)
                        }
                        stream.cancelIds
                    }
                }
                if (socket == null || !marketReady || stopped) return@watchLock
                if (ids.isNotEmpty()) cancelExtraCharts(socket, ids)
                for (series in desired) {
                    if (cacheResetting || series !in rangeTargets.value || !marketReady || marketSocket !== socket || stopped) continue
                    val cached = rangeCache.read(series, now()).also { ApiDiagnostics.cache(HistoryLookup.RANGE, it.isNotEmpty()) }
                    val stream = lock.withLock {
                        if (cacheResetting || series in rangeSubscriptions || mutableRangeCharts.value[series]?.issue == RangeChartIssue.REQUEST_FAILED) null
                        else TradovateRangeStream(series, now(), cached, chartCacheCapacity).also {
                            rangeSubscriptions[series] = it
                            setRangeSnapshot(series, it.snapshot)
                        }
                    } ?: continue
                    // Queue the initial page without holding chartWatchLock while another Range chart loads.
                    val job = scope.launch(HistoryRequestContext { rangePriority(series) }, start = CoroutineStart.LAZY) { startRangeStream(socket, stream, cached) }
                    lock.withLock { stream.gapJob = job }
                    job.start()
                }
            }
        }
    }

    private suspend fun startRangeStream(socket: TradovateSocket, stream: TradovateRangeStream, cached: List<RangeCandle>) {
        val series = stream.series
        val owner = currentCoroutineContext().job
        try {
            val rangeLease = historyScheduler.acquire(range = true) { rangePriority(series) }
            var transferred = false
            val started = try {
                val active = chartWatchLock.withLock {
                    if (!marketReady || marketSocket !== socket || series !in rangeTargets.value ||
                        lock.withLock { rangeSubscriptions[series] !== stream }) return@withLock false
                    val overflow = lock.withLock { earlyChartOverflow }
                    val lower = if (rangeHasFallbackKeys(cached)) cached.getOrNull(cached.lastIndex - 1) else cached.lastOrNull()
                    val firstRange = lower?.let { chartBackfillRange(it.timeMs, now()) }
                    // A cancelled request can still receive an acknowledgement; retire IDs if the chart closed meanwhile.
                    withContext(NonCancellable) {
                        val response = requestMarketChart(socket, rangeChartRequest(series, RANGE_HISTORY_BARS, firstRange),
                            owner = owner, preacquiredHistoryLease = rangeLease, origin = ApiSource.MARKET,
                            purpose = ChartPurpose.LIVE_HISTORY)
                        transferred = true
                        val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
                        val bound = lock.withLock {
                            if (marketSocket !== socket || rangeSubscriptions[series] !== stream || series !in rangeTargets.value) false
                            else {
                                stream.bind(response)
                                for (id in listOfNotNull(stream.historicalId, stream.realtimeId)) {
                                    cancelledChartIds.remove(id); pendingChartCancellations.remove(id); rangeChannels[id] = stream
                                }
                                drainEarlyCharts()
                                if (overflow != earlyChartOverflow) stream.historyFailed()
                                setRangeSnapshot(series, stream.snapshot)
                                if (stream.snapshot.historyBars == null) stream.historyTimeout = scope.launch {
                                    delay(30_000)
                                    lock.withLock {
                                        if (rangeSubscriptions[series] === stream && marketReady) {
                                            stream.historyFailed(); setRangeSnapshot(series, stream.snapshot)
                                        }
                                    }
                                }
                                true
                            }
                        }
                        if (!bound && ids.isNotEmpty()) cancelExtraCharts(socket, ids)
                        bound
                    }
                }
                if (active) withTimeout(PRELOAD_PAGE_TIMEOUT_MS + 1_000) { stream.historyEnded.await() }
                active
            } finally { if (!transferred) rangeLease.release() }
            if (!started) return
            fillRangeGap(socket, stream)
            var liveRevision = lock.withLock { stream.snapshot.liveUpdates }
            while (currentCoroutineContext().isActive && !stopped) {
                delay(5 * 60_000L)
                val next = lock.withLock { stream.snapshot.liveUpdates }
                if (next != liveRevision) {
                    val cachedNow = lock.withLock { stream.cached }
                    val lower = if (rangeHasFallbackKeys(cachedNow)) cachedNow.getOrNull(cachedNow.lastIndex - 1) else cachedNow.lastOrNull()
                    if (lower != null) try {
                        val page = readRangePage(socket, series, lower.timeMs, now(), gap = true)
                        if (page != null) fillRangeGap(socket, stream, page)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Keep the last verified cache for the next retry. */ }
                    liveRevision = next
                }
            }
        } catch (_: TimeoutCancellationException) {
            resetChartConnection(socket)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            val code = (error as? TradovateRemoteException)?.status
            if (code == 0) resetChartConnection(socket)
            lock.withLock {
                if (rangeSubscriptions[series] === stream) {
                    rangeSubscriptions.remove(series)
                    setRangeSnapshot(series, stream.snapshot.copy(issue = RangeChartIssue.REQUEST_FAILED, serverCode = code))
                }
            }
        }
    }

    /** Read older native Range pages until the latest history joins a verified cached bar. */
    private suspend fun fillRangeGap(socket: TradovateSocket, stream: TradovateRangeStream, refreshed: List<RangeCandle>? = null) {
        val series = stream.series
        val cache = rangeCache
        try {
            if (refreshed == null) stream.historyEnded.await()
            var replay = refreshed ?: stream.verifiedHistory ?: return
            if (replay.isEmpty()) {
                // The exchange may have closed early; keep the cache unchanged and visible.
                lock.withLock { if (rangeSubscriptions[series] === stream) { stream.markJoined(); setRangeSnapshot(series, stream.snapshot) } }
                return
            }
            if (!rangeReplayKeysSafe(replay)) {
                if (stream.cached.isNotEmpty()) lock.withLock { if (rangeSubscriptions[series] === stream) { stream.gapFailed(); setRangeSnapshot(series, stream.snapshot) } }
                return
            }
            val anchor = stream.cached.lastOrNull()
            val fallback = rangeHasFallbackKeys(stream.cached)
            val previousAnchor = if (fallback) stream.cached.getOrNull(stream.cached.lastIndex - 1) else null
            val lowerAnchor = previousAnchor ?: anchor
            fun joined(byKey: Map<String, RangeCandle>) = anchor == null ||
                stream.cached.all { cached -> byKey[cached.key]?.let { it == cached } ?: true } &&
                byKey[anchor.key] == anchor && (!fallback || previousAnchor != null && byKey[previousAnchor.key] == previousAnchor)
            var joined = joined(replay.associateBy { it.key })
            var before = replay.first().timeMs
            var pages = 0
            val automaticLimit = minOf(chartCacheCapacity, automaticHistoryLimit)
            while (!joined && pages++ < minOf(chartCacheCapacity + 3, 1_000) && replay.size < chartCacheCapacity &&
                (automaticHistoryLimit == Int.MAX_VALUE || replay.size <= automaticLimit - RANGE_HISTORY_BARS)) {
                if (anchor == null || lowerAnchor == null || before < lowerAnchor.timeMs) break
                val rows = readRangePage(socket, series, lowerAnchor.timeMs, before, gap = true) ?: break
                if (rows.isEmpty()) {
                    // A completed empty interval strictly between the cached and returned bars is a market gap.
                    joined = !fallback && before > anchor.timeMs
                    break
                }
                val replayByKey = replay.associateBy { it.key }
                val overlap = rows.filter { it.key in replayByKey }
                if (!rangeReplayKeysSafe(rows) || overlap.isEmpty() || overlap.any { replayByKey[it.key] != it }) break
                val merged = mergeRangeCandles(rows, replay, chartCacheCapacity)
                joined = joined(merged.associateBy { it.key })
                lock.withLock {
                    if (marketSocket === socket && rangeSubscriptions[series] === stream && series in rangeTargets.value) {
                        stream.prependHistory(rows)
                        setRangeSnapshot(series, stream.snapshot)
                    }
                }
                val next = rows.first().timeMs
                replay = merged
                if (!joined && next >= before) break // Same-time boundary cannot be paged safely.
                before = next
            }
            if (joined) {
                lock.withLock { if (rangeSubscriptions[series] === stream) { stream.markJoined(); setRangeSnapshot(series, stream.snapshot) } }
                // The latest replay bar may still be forming. Keep only completed broker bars.
                val completed = if (rangeHasFallbackKeys(replay)) replay.drop(1).dropLast(1) else replay.dropLast(1)
                val verified = mergeRangeCandles(stream.cached, completed, chartCacheCapacity)
                if (verified.isNotEmpty() && lock.withLock { marketSocket === socket && rangeSubscriptions[series] === stream && stream.snapshot.issue == null }) {
                    cache.writeVerified(series, verified, now())
                    lock.withLock { if (rangeSubscriptions[series] === stream) stream.cachedThrough(verified) }
                }
            } else if (automaticHistoryLimit == Int.MAX_VALUE || replay.size <= automaticLimit - RANGE_HISTORY_BARS) lock.withLock {
                if (rangeSubscriptions[series] === stream) { stream.gapFailed(); setRangeSnapshot(series, stream.snapshot) }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            lock.withLock { if (rangeSubscriptions[series] === stream) { stream.gapFailed(); setRangeSnapshot(series, stream.snapshot) } }
        }
    }

    /** One history-only page; the extra chart IDs are retired after its terminal packet. */
    private suspend fun readRangePage(socket: TradovateSocket, series: RangeSeries, start: Long, end: Long, gap: Boolean = false): List<RangeCandle>? {
        val owner = currentCoroutineContext().job
        val page = TradovateRangeStream(series, now(), capacity = chartCacheCapacity)
        var ids = emptyList<JsonPrimitive>()
        try {
            withContext(NonCancellable) {
                check(marketReady && marketSocket === socket && series in rangeTargets.value)
                val overflow = lock.withLock { earlyChartOverflow }
                val response = try { requestMarketChart(socket, rangeChartRequest(series, RANGE_HISTORY_BARS, chartBackfillRange(start, end)), owner = owner,
                    origin = if (gap) ApiSource.GAP else ApiSource.HISTORY,
                    purpose = if (gap) ChartPurpose.GAP else ChartPurpose.HISTORY) }
                    catch (error: Exception) {
                        if (error is TimeoutCancellationException || error is TradovateRemoteException && error.status == 0) resetChartConnection(socket)
                        throw error
                    }
                ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
                lock.withLock {
                    page.bind(response)
                    ids.mapNotNull(::chartSubscriptionKey).forEach { key ->
                        rangePageChannels[key] = page
                        cancelledChartIds.remove(key)
                        pendingChartCancellations.remove(key)
                    }
                    drainEarlyCharts()
                    if (overflow != earlyChartOverflow) page.historyFailed()
                }
            }
            withTimeout(PRELOAD_PAGE_TIMEOUT_MS) { page.historyEnded.await() }
            return page.verifiedHistory
        } finally {
            withContext(NonCancellable) {
                lock.withLock { ids.mapNotNull(::chartSubscriptionKey).forEach { key ->
                    if (rangePageChannels[key] === page) { rangePageChannels.remove(key); cancelledChartIds.add(key) }
                } }
                if (ids.isNotEmpty()) cancelExtraCharts(socket, ids)
            }
        }
    }

    /** Protected by the broker lock; market state and time-bar caches never carry range data. */
    private fun setRangeSnapshot(series: RangeSeries, snapshot: RangeChartSnapshot) {
        if (series in rangeTargets.value) mutableRangeCharts.value = mutableRangeCharts.value + (series to snapshot)
    }

    private fun resetRangeCharts() {
        rangeReads.values.forEach { it.task.cancel() }
        rangeSubscriptions.values.forEach { it.historyTimeout?.cancel(); it.gapJob?.cancel() }
        rangeSubscriptions.clear()
        rangeChannels.clear()
        rangePageChannels.clear()
        mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { it in rangeTargets.value }.mapValues { (_, snapshot) ->
            snapshot.copy(subscribed = false, issue = RangeChartIssue.DISCONNECTED)
        }
    }

    // Only merge consumers on the same broker, source symbol, session and live feed.
    // Keep alert-only and indicator-only symbols native unless an ordinary chart already needs M1.
    private var localPreload = false
    fun preferLocalIntradayPreload() { localPreload = true }

    private fun speculativeNetwork(key: IntradayKey): Boolean =
        !localPreload || key.second.isSeconds || key.second.seconds > Timeframe.HOUR

    // A short, closed display tail is isolated from replay, Pine history and native gap anchors.
    // Retain the original account/contract scope even where native history is device-shared.
    // Separate from the native and verified-tail stores, including on disk.
    private val dirtyPreviews = mutableMapOf<IntradayKey, TailWrite>()
    private val previews = MutableStateFlow<Map<String, MinutePreview>>(emptyMap())
    private val previewJobs = mutableMapOf<String, Job>()
    private val reseedPreview = mutableSetOf<String>()
    private val restoredPreviews = MutableStateFlow<Map<IntradayKey, TailWrite>>(emptyMap())

    /** Read-only paint input while a first native request is pending. */
    fun intradayPreview(symbol: String, frame: Timeframe): List<Candle> {
        val key = symbol to frame
        if (!marketReady || stopped || frame !in MinutePreview.frames || isResetting(symbol) ||
            (symbol to Timeframe.M1) !in minuteDemand.sources || !history[key].isNullOrEmpty()) return emptyList()
        val contract = delivery(symbol) ?: return emptyList()
        val time = now()
        val ready = previews.value[symbol]
        if (ready != null) {
            if (ready.contract != contract || time - ready.end !in -5_000L until 60_000L) return emptyList()
            return ready.series[frame].orEmpty()
        }
        val disk = restoredPreviews.value[key] ?: return emptyList()
        return disk.bars.takeIf { disk.delivery == contract && it.last().timeMs + frame.millis == time - time % frame.millis }
            .orEmpty()
    }

    private fun previewSymbols() = previewJobs.keys + previews.value.keys + restoredPreviews.value.keys.map { it.first }

    private fun discardPreviews(symbol: String) {
        previewJobs.remove(symbol)?.cancel()
        previews.value = previews.value - symbol
        restoredPreviews.value = restoredPreviews.value.filterKeys { it.first != symbol }
        reseedPreview.remove(symbol)
    }

    private fun readPreview(key: IntradayKey) {
        if (key.second !in MinutePreview.frames) return
        val contract = delivery(key.first) ?: return
        val store = tailStore ?: return
        val socket = marketSocket
        if (key.first in previews.value || !history[key].isNullOrEmpty()) return
        scope.launch {
            val bars = tailCache(store, contract, preview = true).read(key, now())
            if (bars.isEmpty() || bars.any { it.timeMs % key.second.millis != 0L || it.volume == null } ||
                !bars.zipWithNext().all { it.second.timeMs - it.first.timeMs == key.second.millis }) return@launch
            lock.withLock {
                if (!stopped && marketReady && marketSocket === socket && tailStore === store &&
                    contract == delivery(key.first) && !isResetting(key.first) && key in minuteDemand.targets &&
                    key.first !in previews.value && history[key].isNullOrEmpty()) {
                    restoredPreviews.value = restoredPreviews.value + (key to TailWrite(contract, bars))
                    if (intradayPreview(key.first, key.second).isNotEmpty()) publish()
                }
            }
        }
    }

    // Only the ordinary, completed M1 load seeds the cache. Coalesce updates by symbol.
    private fun queuePreview(page: ChartPage, changes: List<Candle>, reset: Boolean) {
        val symbol = page.series.first
        if (page.series !in minuteDemand.sources || page.series !in watched || page.load.extended || !marketReady || stopped) return
        val source = page.load
        val contract = delivery(symbol) ?: return discardPreviews(symbol)
        if (source.failed || !source.complete || source.candles.isEmpty()) {
            discardPreviews(symbol)
            return
        }
        if (reset || changes.any { it.timeMs != source.candles.last().timeMs }) reseedPreview.add(symbol)
        if (previewJobs[symbol]?.isActive == true) return
        val socket = marketSocket
        previewJobs[symbol] = scope.launch {
            val owner = currentCoroutineContext().job
            fun valid() = previewJobs[symbol] === owner && marketSocket === socket && !stopped && marketReady &&
                contract == delivery(symbol) && page.series in minuteDemand.sources && page.series in watched && !isResetting(symbol) &&
                source.complete && !source.failed && charts.values.any { it.page.load === source && !it.historical }
            try {
                while (isActive) {
                    val (minutes, latestOnly) = lock.withLock {
                        if (!valid()) return@launch
                        source.candles to !reseedPreview.remove(symbol)
                    }
                    val old = previews.value[symbol]
                    val next = MinutePreview.build(contract, minutes, minOf(chartCacheCapacity, 65), old, latestOnly)
                    lock.withLock {
                        if (!valid()) return@launch
                        if (source.candles === minutes) {
                            previews.value = previews.value + (symbol to next)
                            if (restoredPreviews.value.isNotEmpty())
                                restoredPreviews.value = restoredPreviews.value.filterKeys { it.first != symbol }
                            if (tailStore != null && (!latestOnly || old?.end != next.end || old.contract != contract)) {
                                for ((frame, bars) in next.series) {
                                    val closed = bars.dropLast(1)
                                    if (old?.contract == contract && old.series[frame]?.dropLast(1) == closed) continue
                                    dirtyPreviews[symbol to frame] = TailWrite(contract, closed)
                                    cacheRevision++
                                }
                                if (dirtyPreviews.isNotEmpty()) scheduleCandleCacheSave()
                            }
                            previewJobs.remove(symbol)
                            if (old == null && minuteDemand.targets.any { it.first == symbol && history[it].isNullOrEmpty() }) publish()
                            return@launch
                        }
                        if (!latestOnly) reseedPreview.add(symbol)
                    }
                    yield()
                }
            } finally {
                withContext(NonCancellable) { lock.withLock { if (previewJobs[symbol] === owner) previewJobs.remove(symbol) } }
            }
        }
    }

    private var tailStore = candleCacheStore
    private data class TailWrite(val delivery: String, val bars: List<Candle>)
    private val dirtyTails = mutableMapOf<IntradayKey, TailWrite>()
    private fun tailCache(store: CandleCacheStore?, delivery: String, preview: Boolean = false) = CandleCache(store,
        "tradovate-${if (preview) "preview" else "projection"}-v1-${credentials.environment.wire}-u${credentials.userId}-${delivery.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }}",
        minOf(chartCacheCapacity, 64))
    private fun delivery(symbol: String): String? =
        if (symbol.startsWith("@")) continuousRoutes[symbol]?.spec?.tradeSymbol else symbol

    internal suspend fun projectedHistory(key: IntradayKey): List<Candle> {
        val contract = delivery(key.first) ?: return emptyList()
        return tailCache(tailStore, contract).read(key, now())
    }

    // Only use a preview beyond an identical closed overlap. Never advertise it as a native checkpoint.
    private fun previewTail(key: IntradayKey, native: List<Candle>) {
        if (native.size < 2 || !key.second.canProjectMinutes() || !localPreload || tailStore == null) return
        val contract = delivery(key.first) ?: return
        val store = tailStore
        scope.launch {
            val tail = tailCache(store, contract).read(key, now())
            val preview = joinedPreview(native, tail, key.second, now(), chartCacheBars) ?: return@launch
            lock.withLock {
                if (!stopped && tailStore === store && contract == delivery(key.first) && !isResetting(key.first) &&
                    history[key] === native && key !in minuteTails && key !in minuteDemand.reserved) {
                    history = history + (key to preview)
                    publish()
                }
            }
        }
    }

    private data class MinuteDemand(
        val targets: Set<IntradayKey> = emptySet(),
        val reserved: Set<IntradayKey> = emptySet(),
        val sources: Set<IntradayKey> = emptySet(),
    )
    private var minuteDemand = MinuteDemand()
    private var switchingDuringRead: Job? = null
    private class LocalTail(val source: ChartLoad, val bars: IntradayProjection, val delivery: String?)
    private val minuteTails = mutableMapOf<IntradayKey, LocalTail>()

    fun watchIntraday(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>,
        indicators: Set<Pair<String, Timeframe>>, alerts: Set<Pair<String, Timeframe>>) {
        preferLocalIntradayPreload()
        val consumers = indicators + alerts
        val sources = series.filter { it !in consumers && (it.second == Timeframe.M1 || it.second.canProjectMinutes()) }
            .mapTo(mutableSetOf()) { it.first to Timeframe.M1 } - extended
        val targets = series.filterTo(mutableSetOf()) { key ->
            key.second.canProjectMinutes() && key !in extended && (key.first to Timeframe.M1) in sources
        }
        val needed = series + sources
        applyWatch(needed, extended, indicators - sources, MinuteDemand(targets, extended + (consumers - targets), sources),
            singleChart = consumers.isEmpty() && extended.isEmpty() && series.size == 1 && sources.size == 1)
    }

    // Called with lock held. Do not keep any extra network subscriptions for hidden frames.
    private fun validTail(key: IntradayKey, tail: LocalTail): Boolean {
        val source = key.first to Timeframe.M1
        return marketReady && !stopped && source in watched && key !in minuteDemand.reserved &&
            (key !in watched || key in minuteDemand.targets) &&
            tail.delivery == continuousRoutes[key.first]?.spec?.tradeSymbol &&
            charts.values.any { it.page.series == source && !it.page.historyOnly && it.page.load === tail.source &&
                !it.historical && it.page.load.complete && !it.page.load.failed }
    }

    private fun resumeNative(key: IntradayKey) {
        if (minuteTails.remove(key) == null || key !in watched || stopped || !marketReady) return
        scope.launch {
            if (lock.withLock { key in watched && key !in minuteTails && !isResetting(key.first) })
                startWatch(key, forceRefresh = true)
        }
    }

    private fun saveProjected(key: IntradayKey, bars: List<Candle>) {
        val contract = delivery(key.first) ?: return
        val end = bars.lastIndex
        if (end <= 0) return
        val closed = bars.subList(maxOf(0, end - 64), end).toList()
        dirtyTails[key] = TailWrite(contract, closed)
        cacheRevision++
        scheduleCandleCacheSave()
    }

    /** Called after the native join. A gap, correction outside retained minutes, or a new source
     * hands the chart back to the normal native join. No new polling or unbounded replay. */
    private fun updateMinuteTails(page: ChartPage, incoming: List<Candle>) {
        val symbol = page.series.first
        val sourceKey = symbol to Timeframe.M1
        if (page.series == sourceKey) {
            for (key in minuteTails.keys.filter { it.first == symbol }) {
                val tail = minuteTails.getValue(key)
                if (!validTail(key, tail) || tail.source !== page.load ||
                    page.load.candles.lastOrNull()?.let { now() - it.timeMs in -5_000L..120_000L } != true ||
                    !tail.bars.update(page.load.candles, incoming)) {
                    resumeNative(key)
                    continue
                }
                if (history[key] !== tail.bars.bars) history = history + (key to tail.bars.bars)
                if (tail.bars.changedClosed) saveProjected(key, tail.bars.bars)
            }
        }
        if (sourceKey !in watched || !marketReady || stopped || !page.load.complete || page.load.failed) return
        val socket = marketSocket ?: return
        for (key in minuteDemand.targets) {
            if (key.first != symbol || key in minuteTails || key !in watched ||
                (page.series != sourceKey && page.series != key)) continue
            val source = charts.values.firstOrNull { it.page.series == sourceKey && !it.page.historyOnly && !it.historical }?.page ?: continue
            val native = charts.values.firstOrNull { it.page.series == key && !it.page.historyOnly && !it.historical }?.page ?: continue
            if (source.sourceSymbol != native.sourceSymbol || source.load.extended || native.load.extended ||
                !source.load.complete || !native.load.complete || source.load.failed || native.load.failed) continue
            if (delivery(symbol) == null || source.load.candles.lastOrNull()?.let { now() - it.timeMs in -5_000L..120_000L } != true) continue
            val projection = IntradayProjection.attach(key.second, native.load.candles, source.load.candles, chartCacheBars, key.first) ?: continue
            val tail = LocalTail(source.load, projection, continuousRoutes[symbol]?.spec?.tradeSymbol)
            minuteTails[key] = tail
            history = history + (key to projection.bars)
            // The existing native history remains authoritative on disk. Publish only verified
            // closed local revisions after a boundary, never the initial partial bucket.
            scope.launch {
                chartWatchLock.withLock {
                    if (lock.withLock { marketSocket === socket && minuteTails[key] === tail && validTail(key, tail) })
                        withContext(NonCancellable) { cancelCharts(socket, page = native) }
                }
            }
        }
    }

    private var extendedHistory = emptySet<Pair<String, Timeframe>>()
    override fun watchAll(series: List<Pair<String, Timeframe>>) = watchAllWithExtendedHistory(series, emptySet())

    override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) =
        watchWithPine(series, extended, emptySet())

    fun watchWithPine(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>,
        indicators: Set<Pair<String, Timeframe>>) = applyWatch(series, extended, indicators, MinuteDemand())

    private fun chartSource(key: IntradayKey): IntradayKey =
        if (key.second == Timeframe.W1) key.first to Timeframe.D1 else key

    private fun applyWatch(series: List<IntradayKey>, extended: Set<IntradayKey>, indicators: Set<IntradayKey>, demand: MinuteDemand,
        singleChart: Boolean = false) {
        if (stopped) return
        val lost = minuteDemand.targets - demand.targets
        minuteDemand = demand
        val next = series.map(::chartSource).distinct()
        val nextSeries = next.toSet()
        pineSeries = indicators.mapTo(mutableSetOf(), ::chartSource).intersect(nextSeries)
        val previous = watched
        // Only conflate unsent cold intervals when the user has switched again
        // during an outstanding read on the same symbol. Never delay the first selection.
        val burst = singleChart && previous.isNotEmpty() && previous.first().first == next.first().first &&
            previous.first() != next.first() && (chartWatchLock.isLocked || switchingDuringRead?.isActive == true)
        val nextExtended = extended.mapTo(mutableSetOf(), ::chartSource).intersect(nextSeries)
        val changedDepth = (extendedHistory - nextExtended) + (nextExtended - extendedHistory)
        extendedHistory = nextExtended
        if (previous.firstOrNull()?.first != next.firstOrNull()?.first) { continuousJob?.cancel(); continuousJob = null }
        watched = next
        scope.launch {
            lock.withLock {
                previewSymbols()
                    .filter { (it to Timeframe.M1) !in minuteDemand.sources }.forEach(::discardPreviews)
                minuteTails.keys.removeAll { key ->
                    (key.first to Timeframe.M1) !in watched || key in minuteDemand.reserved ||
                        (if (key in watched) key !in minuteDemand.targets else key.second !in MinutePreview.frames)
                }
                // The allowlist above bounds hidden tails to seven per active 1m source.
                // A second FIFO cap would freeze an earlier calibrated period on rollover.
            }
        }
        val removed = previous - nextSeries
        for (key in removed) {
            watchJobs.remove(key)?.cancel()
            chartBackfillJobs.remove(key)?.cancel()
        }
        switchingDuringRead?.cancel()
        // A ready preview lets an ordinary single chart skip short-lived swipe targets.
        val previewReady = singleChart && previous.firstOrNull() != next.first() &&
            next.first() in demand.targets && intradayPreview(next.first().first, next.first().second).isNotEmpty()
        switchingDuringRead = if (burst || previewReady) scope.launch { delay(SWITCH_SETTLE_MS) } else null
        if (removed.isNotEmpty() || nextSeries.size > previous.size) {
            scope.launch { chartWatchLock.withLock { reconcileRetiring(removed) } }
        }
        // Focusing a tab can retry a missing stream. Existing streams and backfills stay attached to their series.
        next.forEachIndexed { index, one ->
            if (index == 0 || one !in previous || one in changedDepth || one in lost) {
                startWatch(one, forceRefresh = one in changedDepth,
                    settle = switchingDuringRead?.takeIf { index == 0 && one in demand.targets && history[one].isNullOrEmpty() })
            }
        }
    }

    private suspend fun releaseChart(socket: TradovateSocket, series: Pair<String, Timeframe>) {
        if (series in watched || stopped || socket !== marketSocket) return
        lock.withLock {
            continuousChartProgress.remove(series)
            continuousChartLiveBar.remove(series)
            continuousChartRetryAfter.remove(series)
        }
        withContext(NonCancellable) { cancelCharts(socket, series = series) }
    }

    // A layout can detach a panel just before attaching it elsewhere. Let a *complete*
    // live chart bridge that gap, without delaying the start of any new chart. The
    // incoming bars continue through the original channel throughout this short lease.
    private suspend fun reconcileRetiring(removed: List<Pair<String, Timeframe>>) {
        val socket = marketSocket ?: return
        for (key in watched) retiringCharts.remove(key)?.cancel()
        val spare = if (watched.isEmpty()) 0 else (8 - watched.size).coerceIn(0, 6)
        while (retiringCharts.size > spare) {
            val key = retiringCharts.keys.first()
            retiringCharts.remove(key)?.cancel()
            releaseChart(socket, key)
        }
        for (key in removed) {
            if (stopped || socket !== marketSocket) return
            if (key in watched || key in retiringCharts) continue
            val retain = retiringCharts.size < spare && key.first in quoteWatchSymbols && marketReady &&
                !isResetting(key.first) && lock.withLock {
                    charts.values.any { channel ->
                        val page = channel.page
                        page.series == key && page.sourceSymbol == key.first && !page.historyOnly &&
                            (!channel.historical || channel.shared) && !page.load.extended &&
                            (page.load.complete && !page.load.failed ||
                                key.second.isSeconds && page.load.detachedWindow)
                    }
                }
            if (!retain) {
                releaseChart(socket, key)
                continue
            }
            retiringCharts[key] = scope.launch {
                delay(650)
                val lease = currentCoroutineContext().job
                chartWatchLock.withLock {
                    if (retiringCharts[key] !== lease) return@withLock
                    retiringCharts.remove(key)
                    releaseChart(socket, key)
                }
            }
        }
    }

    private fun startWatch(series: Pair<String, Timeframe>, forceRefresh: Boolean = false, recovery: Boolean = false,
        settle: Job? = null) {
        if (isResetting(series.first)) return
        val (symbol, timeframe) = series
        if (!forceRefresh && watchJobs[series]?.isActive == true) return
        watchJobs[series]?.cancel()
        watchJobs[series] = scope.launch(HistoryRequestContext { historyPriority(series, false) }) {
            val owner = currentCoroutineContext().job
            // Removed consumers cancel this job. Never hold the socket lock while settling.
            settle?.join()
            chartWatchLock.withLock watchLock@ {
                if (stopped || series !in watched || isResetting(symbol)) return@launch
                retiringCharts.remove(series)?.cancel()
                lock.withLock {
                    val tail = minuteTails[series]
                    if (tail != null && !forceRefresh && validTail(series, tail)) return@launch
                    minuteTails.remove(series)
                    if (forceRefresh && timeframe == Timeframe.M1)
                        minuteTails.keys.filter { it.first == symbol }.forEach(::resumeNative)
                }
                // The chart reads the series it shows itself; the background read of it would repeat every request.
                lock.withLock { preloadRunning[series to false]?.cancel() }
                wakePreload()
                val socket = marketSocket ?: return@launch
                if (!marketReady) return@launch
                val source = symbol
                if (series in minuteDemand.targets) readPreview(series)
                val cacheSeries = chartCacheKey(series, source)
                val deep = series in extendedHistory
                val cached = if (deep) emptyList() else lock.withLock {
                    cachedHistory[cacheSeries]?.takeUnless { it.isEmpty() && series in pineSeries }
                } ?: candleCache.read(cacheSeries, now()).also { bars ->
                    lock.withLock { cachedHistory[cacheSeries] = bars }
                }
                if (!deep) ApiDiagnostics.cache(HistoryLookup.CHART, cached.isNotEmpty())
                lock.withLock { if (series !in history) installChartBars(series, cached); publish() }
                if (series in minuteDemand.targets && history[series] === cached) previewTail(series, cached)
                try {
                    // The leader of the chart being worked on is checked here; the other charts' symbols are checked with the watch list.
                    if (series == watching && symbol in continuousRoutes && continuousJob?.isActive != true) continuousJob = scope.launch {
                        val before = continuousRoutes[symbol]?.spec?.tradeSymbol
                        refreshContinuous(symbol)
                        if (!usesContinuousPriceMatching(symbol) && watching == series && before != continuousRoutes[symbol]?.spec?.tradeSymbol) startWatch(series)
                    }
                    syncQuoteSubscriptions(socket)
                    if (timeframe.isSeconds && !deep && (!forceRefresh || recovery) &&
                        keepLiveSeconds(socket, series, owner, forceRefresh)) return@launch
                    if (!forceRefresh && lock.withLock { charts.values.any { it.page.let { page -> page.series == series && page.sourceSymbol == source &&
                            !page.historyOnly && page.load.extended == deep && !page.load.failed && (page.load.complete || now() - page.startedAt < 30_000) } } }) return@launch
                    // Serialize both cancellation and binding so rapid switches cannot orphan IDs.
                    withContext(NonCancellable) {
                        // This series' own stale charts, and those of series that no chart shows any more.
                        cancelCharts(socket, keep = (watched + retiringCharts.keys).filter { it != series })
                        if (series !in watched || stopped || !marketReady) return@withContext
                        val load = ChartLoad(cached, if (deep) 0L else chartHistoryFloor(timeframe, now(), chartCacheBars), extended = deep,
                            maxFreshPages = if (deep || chartCacheBars > CHART_BARS) 240 else MAX_FRESH_HISTORY_PAGES,
                            targetBars = chartCacheBars, gapCapacity = minOf(chartCacheCapacity, automaticHistoryLimit))
                        // Request the existing M1 target once for the whole chart group. Smaller
                        // broker responses still use the standard history pager and completeness checks.
                        val initialBars = when {
                            deep -> chartCacheBars
                            series in minuteDemand.sources && !recovery ->
                                chartCacheBars.coerceIn(INITIAL_VISIBLE_BARS, 10_000)
                            else -> INITIAL_VISIBLE_BARS
                        }
                        val live = ChartPage(series, load, now(), liveOnly = cached.isNotEmpty(), historyOnly = false, sourceSymbol = source)
                        // A short seconds gap can ride on the existing live request. Keep the
                        // original one-bar Pine check on other frames. Never skip expansion.
                        val tail = load.anchor?.takeIf { cached.size >= chartCacheBars && load.floor == it }?.let { anchor ->
                            val age = live.startedAt - anchor
                            val limit = when {
                                timeframe.isSeconds -> minOf(INITIAL_VISIBLE_BARS, chartCacheBars)
                                series in pineSeries -> 1
                                else -> 0
                            }
                            if (age in 0 until timeframe.millis * limit)
                                NativeChartTail(anchor, timeframe.millis, (age / timeframe.millis).toInt() + 1)
                            else null
                        }
                        live.nativeTail = tail
                        val range = if (tail == null) chartTimeRange(cached, initialBars)
                            else chartTimeRange(emptyList(), tail.count)
                        requestChart(socket, live, range, owner, recovery)
                        if (cached.isNotEmpty() && series in watched && !stopped) {
                            if (tail == null) requestCachedGap(socket, live, owner)
                            else verifyNativeChartTail(socket, live, tail, recovery)
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    problem = "账户已连接；行情/历史订阅请求超时，可重新选择品种或周期重试"
                    publish()
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    val failure = error as? TradovateRemoteException
                    if (failure?.unsentRoute == "md/getChart" || (!recovery &&
                        (failure?.limitedRoute == "md/getChart" || failure?.status == 429 && apiBudget.paused()))) lock.withLock {
                        if (series in watched && marketSocket === socket) {
                            deferredChartStarts.add(series)
                            publishMarketWaits()
                        }
                    } else {
                        problem = safeMessage(error.message ?: "行情/历史订阅失败")
                        publish()
                    }
                }
            }
        }
    }

    /** Maintenance under the broker lock. Only retire a separate, stalled history
     * subscription. An initial chart sharing a live ID never enters this path. */
    private fun expireSecondsPage(time: Long) {
        val page = charts.values.firstOrNull { channel ->
            val p = channel.page
            p.historyOnly && p.series.second.isSeconds && !p.load.extended && !p.ended &&
                p.series in watched && !isResetting(p.series.first) && time - p.lastHistoryAt >= PRELOAD_PAGE_TIMEOUT_MS &&
                chartBackfillJobs[p.series]?.isActive != true && watchJobs[p.series]?.isActive != true
        }?.page ?: return
        page.ended = true
        page.load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false)
        continueChartHistory(page) // Retire both IDs and release the history slot before retry.
        // A silent market is not proof of a failed live ID. Do not create a
        // resubscription loop when the venue has stopped publishing seconds bars.
        if (charts.values.any { it.page.load === page.load && !it.page.historyOnly &&
                it.page.lastLiveAt?.let { tick -> time - tick in 0L..30_000L } == true }) {
            deferredChartStarts.add(page.series)
            publishMarketWaits()
        }
    }

    /** Called under chartWatchLock. A failed historical join is independent of the
     * real-time ID. Allow a new subscription time to receive its first native tick.
     * Forced stall recovery still requires evidence of a current live stream. */
    private suspend fun keepLiveSeconds(socket: TradovateSocket, series: IntradayKey, owner: Job, forced: Boolean): Boolean {
        val (live, retired) = lock.withLock {
            val time = now()
            val current = charts.values.firstOrNull { channel ->
                val page = channel.page
                (!channel.historical || channel.shared) && page.series == series &&
                    page.sourceSymbol == series.first && !page.historyOnly && !page.load.extended &&
                    (page.lastLiveAt?.let { time - it in 0L..30_000L } == true ||
                        !forced && (page.load.detachedWindow || time - page.lastHistoryAt in 0L until PRELOAD_PAGE_TIMEOUT_MS))
            }?.page ?: return false
            if (current.load.detachedWindow || !current.load.failed) {
                // A panel may detach and return before its release job acquired the
                // chart lock. Reattach the cancelled EOH waiter to the same live ID.
                if (!forced && !current.load.complete && chartBackfillJobs[series]?.isActive != true)
                    current.nativeTail?.let { verifyNativeChartTail(socket, current, it, recovery = false) }
                return !forced
            }
            if ("md/getChart" in apiUsage.value.routeWaitMs) {
                deferredChartStarts.add(series)
                publishMarketWaits()
                return true
            }
            if (time < current.nextRepairAt || chartBackfillJobs[series]?.isActive == true) return true
            if (current.load.floor == null) return false
            current to charts.values.map { it.page }.filter { it.historyOnly && it.load === current.load }.distinct()
        }
        withContext(NonCancellable) {
            for (page in retired) cancelCharts(socket, page)
            val repair = lock.withLock {
                if (stopped || !marketReady || marketSocket !== socket || series !in watched ||
                    charts.values.none { it.page === live } || !live.load.failed || !owner.isActive) return@withLock null
                val end = now()
                val before = live.load.resumeRejectedPage()
                val load = if (before != null) live.load else live.load.retryHistory()
                val from = if (before != null) checkNotNull(load.floor)
                    else load.anchor?.let { recentGapStart(series.second, it, end) } ?: checkNotNull(load.floor)
                live.load = load
                live.nativeTail = null
                live.snapshotRetired = true
                live.confirmedColdStart = null
                live.nextRepairAt = end + (PRELOAD_PAUSE_MS shl minOf(3, live.repairCount++))
                load.beginPage(from)
                // Resuming an older page must not age the original forming bar into a closed checkpoint.
                val asOf = if (before != null) live.startedAt else end
                ChartPage(series, load, asOf, liveOnly = false, historyOnly = true) to chartBackfillRange(from, before ?: end)
            } ?: return@withContext
            requestChart(socket, repair.first, repair.second, owner)
        }
        return true
    }

    private suspend fun requestCachedGap(socket: TradovateSocket, live: ChartPage, owner: Job) {
        val end = now()
        val start = recentGapStart(live.series.second, checkNotNull(live.load.anchor), end)
        lock.withLock { live.load.beginPage(start) }
        requestChart(socket, ChartPage(live.series, live.load, end, liveOnly = false, historyOnly = true,
            sourceSymbol = live.sourceSymbol), chartBackfillRange(start, end), owner)
    }

    /** Never hold the chart dispatch lock while waiting for a native historical snapshot.
     * Only this subscription can finish the join. On missing EOH use the original bounded gap read. */
    private fun verifyNativeChartTail(socket: TradovateSocket, live: ChartPage, tail: NativeChartTail, recovery: Boolean) {
        val series = live.series
        chartBackfillJobs[series] = scope.launch(HistoryRequestContext { historyPriority(series, false) }) {
            val owner = currentCoroutineContext().job
            withTimeoutOrNull(CHART_JOIN_HOLD_MS) { tail.ready.await() }
            chartWatchLock.withLock {
                val needsGap = lock.withLock {
                    live.nativeTail = null
                    live.snapshotRetired = true
                    !live.load.complete && !live.load.failed && marketReady && marketSocket === socket &&
                        series in watched && !stopped && !isResetting(series.first) && charts.values.any { it.page === live }
                }
                if (!needsGap) return@withLock
                try {
                    withContext(NonCancellable) { requestCachedGap(socket, live, owner) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    lock.withLock {
                        if (marketSocket === socket && series in watched && !stopped) {
                            val error = failure as? TradovateRemoteException
                            if (error?.unsentRoute == "md/getChart" || (!recovery &&
                                (error?.limitedRoute == "md/getChart" || error?.status == 429 && apiBudget.paused()))) {
                                deferredChartStarts.add(series)
                                publishMarketWaits()
                            } else problem = safeMessage(failure.message ?: "行情/历史订阅失败")
                            publish()
                        }
                    }
                }
            }
        }
    }

    /** Both continuous history and volume history share the server's chart request budget. */
    private suspend fun requestMarketChart(socket: TradovateSocket, body: JsonObject, historical: Boolean = true,
        priority: (() -> Int)? = null, owner: Job? = null, preacquiredHistoryLease: HistoryReplayScheduler.Lease? = null,
        origin: ApiSource = ApiSource.HISTORY, purpose: ChartPurpose = ChartPurpose.HISTORY, recovery: Boolean = false,
        demand: HistoryRead? = null, optionalTape: TradeStream? = null): JsonObject {
        val diagnosticMeter = ApiDiagnostics.meter
        val label = if (diagnosticMeter != null || ApiRequestLog.enabled)
            apiTag(true, "md/getChart", origin, chart = body, purpose = purpose).also { diagnosticMeter?.start(it, true) }
        else null
        var attempts = if (recovery) 1 else 0
        fun nextTag() = label?.copy(retry = attempts++ > 0)
        val rank = priority ?: currentCoroutineContext()[HistoryRequestContext]?.priority ?: { 1 }
        val isRange = (body["chartDescription"] as? JsonObject)?.str("elementSizeUnit") == "Range"
        val lease = try {
            if (!historical) null else preacquiredHistoryLease ?: if (owner != null)
                withContext(owner) { historyScheduler.acquire(range = isRange, priority = rank) }
                else historyScheduler.acquire(range = isRange, priority = rank)
        } catch (cancel: CancellationException) {
            if (label != null) diagnosticMeter?.queued(label)
            throw cancel
        }
        val leases = listOfNotNull(lease)
        var registered = false
        var sent = false
        var rejected = false
        var penaltyWithoutSubscription = false
        try {
        owner?.ensureActive()
        val matching = currentCoroutineContext()[Matching]
        val dailyMatch = origin == ApiSource.MATCH
        val preferred = { matching?.let { isFocused(it.symbol) } ?: (rank() == 0) }
        suspend fun send(value: JsonObject, retry: Boolean): JsonObject {
            owner?.ensureActive()
            return apiBudget.chartStart(retry, dailyMatch, preferred, owner) {
                owner?.ensureActive()
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    if (marketSocket !== socket || !marketReady || stopped ||
                        optionalTape != null && tape.current(optionalTape.contract.instrument.symbol) !== optionalTape ||
                        matching?.generation != null && (dailyMatchGenerations[matching.symbol] ?: 0L) != matching.generation)
                        throw TradovateRemoteException(NOT_SENT, "图表请求已失效，未发送")
                }
                // Re-evaluate a shared read at admission. A manual caller may have
                // joined or left while the page was queued behind another chart.
                val activeSource = demand?.source() ?: origin
                val work = if (activeSource == ApiSource.PRELOAD) BudgetWork.PRELOAD else BudgetWork.REQUIRED
                sent = true
                socket.request("md/getChart", value, nextTag(), work, owner).also { reply ->
                    if (!reply.hasTicket() && (chartSubscriptionKey(reply["historicalId"]) != null ||
                        chartSubscriptionKey(reply["realtimeId"]) != null)) apiBudget.chartOpened()
                }
            }
        }
        suspend fun request(): JsonObject {
            // Simultaneous-chart capacity is a separate explicit refusal, never a ticket retry.
            for (wait in listOf(2_000L, 4_000L)) {
                try { return send(body, false) }
                catch (error: TradovateRemoteException) {
                    if (error.status == 429 || error.limitedRoute != null ||
                        error.message?.contains("simultaneous chart", ignoreCase = true) != true) throw error
                    sent = false
                }
                if (owner == null) delay(wait) else withContext(owner) { delay(wait) }
            }
            return send(body, false)
        }
        fun held(): Nothing = throw TradovateRemoteException(PENALTY_STATUS, "历史行情查询未完成")
            .also { it.limitedRoute = "md/getChart" }
        var response = request()
        if (response.ticket() != null) {
            // A fresh penalty response may carry the same opaque ticket. Only a
            // competing daily match can proceed again, after a positive server
            // wait and an acknowledged chart. Never spin on a refusal or challenge.
            var retries = 0
            var progress = apiBudget.chartProgress
            while (true) {
                val ticket = response.ticket() ?: break
                penaltyWithoutSubscription = true
                val wait = response.waitSeconds() ?: held()
                if (response.bool("p-captcha") == true || retries >= HistoryReplayScheduler.DAILY_MATCH_LIMIT) held()
                if (retries > 0 && (!dailyMatch || wait == 0.0 || apiBudget.chartProgress == progress)) held()
                retries++
                progress = apiBudget.chartProgress
                sent = false
                penaltyWithoutSubscription = false
                response = send(JsonObject(body + ("p-ticket" to JsonPrimitive(ticket))), true)
            }
        }
        require(chartSubscriptionKey(response["historicalId"]) != null || chartSubscriptionKey(response["realtimeId"]) != null) { "历史行情通道缺失" }
        if (leases.isNotEmpty()) {
            val key = chartSubscriptionKey(response["historicalId"]) ?: chartSubscriptionKey(response["realtimeId"])
            lock.withLock {
                check(marketSocket === socket && marketReady) { "行情连接已变化" }
                check(key != null && key !in historyLeases) { "历史订阅标识重复" }
                historyLeases[key] = socket to leases
                registered = true
            }
        }
        return response
        } catch (error: Throwable) {
            if (!sent && error is CancellationException && label != null) diagnosticMeter?.queued(label)
            // An explicit server rejection creates no chart. Only an unknown outcome requires
            // closing the socket to ensure the unacknowledged subscription cannot outlive its slot.
            if (error is TradovateRemoteException && error.status != 0) rejected = true
            throw error
        } finally {
            if (leases.isNotEmpty() && !registered) withContext(NonCancellable) {
                // The request may have reached the server even if its acknowledgement did not.
                // An optional tape may fail, but must never force the active trading session to reconnect.
                if (optionalTape == null && sent && !rejected && !penaltyWithoutSubscription && marketSocket === socket) { runCatching { socket.close() }; retireHistorySocket(socket); scheduleReconnect() }
                leases.forEach { it.release() }
            }
        }
    }

    /** Called under chartWatchLock and NonCancellable, including response-to-ID registration. */
    private suspend fun requestChart(socket: TradovateSocket, page: ChartPage, range: JsonObject, owner: Job? = null, recovery: Boolean = false) {
        val overflow = lock.withLock { earlyChartOverflow }
        val response = try {
            requestMarketChart(socket, buildJsonObject {
                put("symbol", page.sourceSymbol)
                put("chartDescription", chartDescription(page.series.second))
                put("timeRange", range)
            }, historical = !page.liveOnly, owner = owner, recovery = recovery,
                origin = if (!page.historyOnly) ApiSource.MARKET else if (page.load.anchor != null) ApiSource.GAP else ApiSource.HISTORY,
                purpose = when {
                    page.liveOnly -> ChartPurpose.LIVE
                    !page.historyOnly -> ChartPurpose.LIVE_HISTORY
                    page.load.anchor != null -> ChartPurpose.GAP
                    else -> ChartPurpose.HISTORY
                })
        } catch (error: Exception) {
            lock.withLock {
                if (page.historyOnly && page.series.second.isSeconds && error is TradovateRemoteException &&
                    error.status != 0 && !page.load.extended) page.load.rejectUnopenedPage()
                else page.load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false)
            }
            // An ACK arriving after request timeout cannot be correlated. Closing the socket
            // releases every server subscription, including IDs that never reached this client.
            if (error is TimeoutCancellationException || (error is TradovateRemoteException && error.status == 0)) resetChartConnection(socket)
            throw error
        }
        lock.withLock {
            page.lastHistoryAt = now()
            if (!page.historyOnly && page.series.first in continuousRoutes) {
                continuousChartProgress[page.series] = now()
                continuousChartLiveBar.remove(page.series)
            }
            if (overflow != earlyChartOverflow) page.load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false)
            for (field in listOf("historicalId", "realtimeId")) {
                val id = response[field] as? JsonPrimitive ?: continue
                val key = chartSubscriptionKey(id) ?: continue
                charts[key] = ChartChannel(id, page, field == "historicalId",
                    chartSubscriptionKey(response["historicalId"]) == chartSubscriptionKey(response["realtimeId"]))
                cancelledChartIds.remove(key)
                pendingChartCancellations.remove(key)
            }
            val pending = earlyCharts.toList()
            earlyCharts.clear()
            pending.forEach(::chartEvent)
            publish()
        }
    }

    /**
     * Cancels chart subscriptions: those of [page] alone, those of [series] alone, or otherwise every one whose series is not
     * in [keep].
     */
    private suspend fun cancelCharts(socket: TradovateSocket, page: ChartPage? = null, series: Pair<String, Timeframe>? = null, keep: List<Pair<String, Timeframe>> = emptyList()) = chartCancelLock.withLock {
        val pending = lock.withLock {
            val retired = charts.filterValues { when {
                page != null -> it.page === page
                series != null -> it.page.series == series
                else -> it.page.series !in keep
            } }
            retired.values.filter { !it.historical && it.page.series.second == Timeframe.M1 && !it.page.historyOnly }
                .forEach { discardPreviews(it.page.series.first) }
            cancelledChartIds.addAll(retired.keys)
            retired.forEach { (key, channel) -> pendingChartCancellations[key] = channel.wireId; charts.remove(key) }
            earlyCharts.removeAll { chartSubscriptionKey(it["id"]) in cancelledChartIds }
            pendingChartCancellations.toMap()
        }
        try {
            withTimeout(5_000) {
                for ((key, id) in pending) {
                    try {
                        socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) },
                            if (ApiDiagnostics.enabled || ApiRequestLog.enabled) apiTag(true, "md/cancelChart", ApiSource.CHART_RETIRE) else null)
                        lock.withLock { pendingChartCancellations.remove(key); retireHistoryLease(key) }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Keep failed IDs for the next cleanup; attempt the other IDs too. */ }
                }
            }
        } catch (_: TimeoutCancellationException) {
            // Bound the whole cleanup, rather than waiting 15 seconds for each old ID.
            resetChartConnection(socket)
        }
        if (lock.withLock { pendingChartCancellations.isNotEmpty() } && marketReady) retryChartCancellations(socket)
    }

    private suspend fun resetChartConnection(socket: TradovateSocket) {
        if (marketSocket !== socket) return
        lock.withLock { marketReady = false; resetRangeCharts(); problem = "历史订阅超时，正在重建行情连接"; publish() }
        runCatching { socket.close() }
        retireHistorySocket(socket)
        scheduleReconnect()
    }

    private fun continueChartHistory(page: ChartPage) {
        chartBackfillJobs[page.series] = scope.launch(HistoryRequestContext { historyPriority(page.series, false) }) {
            val owner = currentCoroutineContext().job
            chartWatchLock.withLock {
                val socket = marketSocket ?: return@launch
                if (stopped || !marketReady || page.series !in watched || lock.withLock { charts.values.none { it.page === page } }) return@launch
                withContext(NonCancellable) {
                    // A fresh chart's first page also carries the live stream.
                    if (page.historyOnly) cancelCharts(socket, page)
                    if (!marketReady) return@withContext
                    val before = lock.withLock { page.load.nextPageBefore }
                    if (before != null && !page.load.failed && page.series in watched && !stopped) {
                        val from = requireNotNull(page.load.floor)
                        lock.withLock { page.load.beginPage(from) }
                        try {
                            requestChart(socket, ChartPage(page.series, page.load, page.startedAt, liveOnly = false, historyOnly = true, sourceSymbol = page.sourceSymbol),
                                chartBackfillRange(from, before), owner)
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) {
                            lock.withLock {
                                // requestChart has already classified the failure. Do not throw
                                // away completed pages on an explicit refusal before the ACK.
                                if (marketSocket === socket && !stopped && page.series in watched &&
                                    page.series.second.isSeconds && failure is TradovateRemoteException &&
                                    (failure.unsentRoute == "md/getChart" || failure.limitedRoute == "md/getChart" ||
                                        failure.status == 429 && apiBudget.paused())) {
                                    deferredChartStarts.add(page.series)
                                    publishMarketWaits()
                                }
                                retryRegularSource(page)
                                problem = if (page.load.anchor != null) "历史补取失败，已保留原缓存；可重新选择品种或周期重试" else "更早的历史读取失败，可重新选择品种或周期重试"
                                publish()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) {
        if (stopped) return
        fun supported(values: List<Pair<String, Timeframe>>) =
            values.distinct().filter { (symbol, frame) -> supportsRegularHistory(symbol, frame) }
        val next = RegularTargets(supported(visible), supported(prefetch))
        val previous = regularTargets.value
        if (next == previous) return
        regularTargets.value = next
        scope.launch {
            lock.withLock {
                if (regularTargets.value != next) return@launch
                regularSeries.keys.retainAll(next.all.toSet())
                regularRetryAt.keys.retainAll(next.all.toSet())
                mutableRegularHistory.value = mutableRegularHistory.value.filterKeys { it in next.visible }
                (previous.visible - next.visible.toSet()).forEach { regularSeries[it]?.restart() }
                for (key in next.visible - previous.visible.toSet()) {
                    regularRetryAt.remove(key)
                    regularSeries[key]?.let { it.restart(); seedRegular(key, it) }
                }
                // A new regular-session chart takes priority over speculative preloading.
                val foregroundChanged = next.visible.any { it !in previous.visible }
                preloadRunning.forEach { (work, job) ->
                    val (series, isRegular) = work
                    if (foregroundChanged && (!isRegular || series !in next.visible) || isRegular && series !in next.all) job.cancel()
                }
                wakePreload()
            }
            // An unrelated historical range can still be in flight in the one network reader.
            for (key in next.visible) loadRegularDisk(key)
            startPreload()
        }
    }

    /** Disk reads happen before market/leader checks, so a saved chart can be shown immediately. */
    private suspend fun loadRegularDisk(key: Pair<String, Timeframe>) {
        if (isResetting(key.first)) return
        if (lock.withLock { key in regularSeries }) return
        val bars = lock.withLock { regularDirty[key] } ?: regularCache.read(key, now()).also { ApiDiagnostics.cache(HistoryLookup.REGULAR, it.isNotEmpty()) }
        lock.withLock {
            if (key !in regularTargets.value.all || key in regularSeries) return
            val series = RegularSeries(key.first, key.second, bars, chartCacheBars)
            regularSeries[key] = series
            if (key in regularTargets.value.visible) seedRegular(key, series)
        }
    }

    /** A warm M1 chart may already be running before this RTH period opens. */
    private fun seedRegular(key: Pair<String, Timeframe>, series: RegularSeries) {
        val minutes = charts.values.asSequence().map { it.page }
            .filter { it.series == (key.first to if (key.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1) && !it.historyOnly }
            .map { it.regularMinutes() }.firstOrNull { it.isNotEmpty() }
        if (minutes != null) series.update(minutes, emptyList(), reseed = true)
        publishRegular(key, series)
    }

    private fun publishRegular(key: Pair<String, Timeframe>, series: RegularSeries) {
        if (key in regularTargets.value.visible && mutableRegularHistory.value[key] !== series.display)
            mutableRegularHistory.value = mutableRegularHistory.value + (key to series.display)
    }

    private fun saveRegular(key: Pair<String, Timeframe>, bars: List<Candle>) {
        regularDirty[key] = bars
        cacheRevision++
        scheduleCandleCacheSave()
    }

    private suspend fun fillRegular(key: Pair<String, Timeframe>) {
        val series = lock.withLock { regularSeries[key]?.also { it.beginBackfill() } ?: return }
        val at = now()
        val socket = marketSocket ?: return
        var confirmed = false
        val full = try {
            val cached = lock.withLock { series.closed }
            readRegularHistory(key.first, key.second, at, cached, readRange = { start, end ->
                check(marketSocket === socket && marketReady && !stopped)
                val sourceFrame = if (key.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
                val result = historyFrom(key.first, sourceFrame, start, end,
                    if (key in regularTargets.value.visible) ApiSource.HISTORY else ApiSource.PRELOAD)
                check(result.cacheable)
                result.candles
            }, targetBars = chartCacheBars, publishUnjoined = { bars ->
                lock.withLock {
                    if (marketSocket === socket && marketReady && regularSeries[key] === series && key in regularTargets.value.all) {
                        series.showUnjoined(bars)
                        publishRegular(key, series)
                    }
                }
            }, publish = { bars, _ ->
                lock.withLock {
                    if (marketSocket === socket && marketReady && regularSeries[key] === series && key in regularTargets.value.all) {
                        confirmed = true
                        series.backfill(bars)
                        publishRegular(key, series)
                        saveRegular(key, series.closed)
                    }
                }
            })
        } catch (_: TimeoutCancellationException) {
            null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            if (e is TradovateRemoteException && e.status == NOT_SENT) return
            null
        }
        lock.withLock {
            if (marketSocket !== socket || regularSeries[key] !== series || key !in regularTargets.value.all) return
            if (full != null && confirmed) {
                val previous = series.closed
                series.caughtUp()
                if (series.closed !== previous) saveRegular(key, series.closed)
            }
            regularRetryAt[key] = when (full) {
                true -> Long.MAX_VALUE
                false -> now() + PRELOAD_EMPTY_RETRY_MS
                null -> now() + PRELOAD_RETRY_MS
            }
            if (full == null) preloadPausedUntil = maxOf(preloadPausedUntil, now() + PRELOAD_PAUSE_MS)
        }
    }

    /** Called with the chart lock held, with a coherent M1 snapshot and a received replacement/append. */
    private fun retryRegularSource(page: ChartPage) {
        val key = page.series
        if (key.second.isSeconds && page.load.detachedWindow) return
        if (key.second != Timeframe.M1 && key.second != Timeframe.ofSeconds(1) ||
            regularTargets.value.visible.none { it.first == key.first && (if (it.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1) == key.second } ||
            minuteRecoveryJobs[key]?.isActive == true) return
        val socket = marketSocket
        minuteRecoveryJobs[key] = scope.launch {
            delay(PRELOAD_PAUSE_MS)
            val retry = lock.withLock {
                minuteRecoveryJobs.remove(key)
                !stopped && marketReady && marketSocket === socket && key in watched &&
                    regularTargets.value.visible.any { it.first == key.first && (if (it.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1) == key.second } &&
                    charts.values.any { it.page.load === page.load && page.load.failed }
            }
            if (retry) startWatch(key, forceRefresh = true, recovery = true)
        }
    }

    private fun updateRegular(source: String, sourceFrame: Timeframe, minutes: List<Candle>, incoming: List<Candle>, reseed: Boolean) {
        for (key in regularTargets.value.visible) {
            if (key.first != source || (if (key.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1) != sourceFrame) continue
            val series = regularSeries[key] ?: continue
            val closed = series.closed
            series.update(minutes, incoming, reseed)
            publishRegular(key, series)
            if (closed !== series.closed) saveRegular(key, series.closed)
        }
    }

    override fun preloadHistory(series: List<Pair<String, Timeframe>>) {
        if (stopped) return
        val previous = preloadTargets.value
        preloadTargets.value = series.map(::chartSource).distinct()
        scope.launch {
            lock.withLock {
                preloadRunning.filterKeys { (work, regular) -> !regular && work !in preloadTargets.value }.values.forEach { it.cancel() }
                if (preloadTargets.value.any { it !in previous }) preloadDeepRunning.mapNotNull { preloadRunning[it to false] }.forEach { it.cancel() }
            }
            startPreload()
        }
    }

    /** One reader per connection: a reconnect ends the old one before the new connection starts its own. */
    private fun startPreload() {
        if (stopped || cacheResetting || preloadTargets.value.isEmpty() && regularTargets.value.all.isEmpty()) return
        scope.launch {
            lock.withLock { if (!stopped && !cacheResetting && preloadJob?.isActive != true) preloadJob = scope.launch { preloadLoop() } }
            wakePreload()
        }
    }

    /** Two bounded background readers share work without disturbing live subscriptions. */
    private suspend fun preloadLoop() = coroutineScope {
        repeat(2) { launch { preloadWorker() } }
    }

    private suspend fun preloadWorker() = supervisorScope {
        while (!stopped) {
            val targets = preloadTargets.value
            val regular = regularTargets.value
            for (key in regular.all) loadRegularDisk(key)
            for (series in targets) {
                if (lock.withLock { cachedHistory[series] } != null) continue
                val bars = candleCache.read(series, now()).also { ApiDiagnostics.cache(HistoryLookup.PRELOAD, it.isNotEmpty()) }
                lock.withLock {
                    if (cachedHistory[series] == null) {
                        cachedHistory[series] = bars
                        if (bars.isNotEmpty() && series !in history) {
                            installChartBars(series, bars)
                            previewTail(series, bars)
                        }
                    }
                }
            }
            val work = lock.withLock {
                val time = now()
                if (apiBudget.paused() || !marketReady || marketSocket == null || time < preloadPausedUntil || regular != regularTargets.value) null
                else {
                    val verifying = quoteWatchJobs.values.any { it.isActive } || continuousJob?.isActive == true
                    val foreground = regular.visible.firstOrNull { (it to true) !in preloadRunning && (regularRetryAt[it] ?: 0) <= time }
                    val eth = targets.firstOrNull { series ->
                        val bars = cachedHistory[series]
                        speculativeNetwork(series) && series !in watched && series !in minuteTails && (series to false) !in preloadRunning && bars != null &&
                            (bars.isEmpty() || bars.last().timeMs <= time - 2 * series.second.millis) &&
                            (preloadRetryAt[series] ?: 0) <= time
                    }
                    val rth = regular.prefetch.firstOrNull { speculativeNetwork(it) && (it to true) !in preloadRunning && (regularRetryAt[it] ?: 0) <= time }
                    val primaryRunning = preloadRunning.keys.any { (series, isRegular) -> !isRegular && series in targets && series !in preloadDeepRunning }
                    val deep = if (eth == null && !primaryRunning) targets.firstOrNull { series ->
                        val bars = cachedHistory[series].orEmpty()
                        speculativeNetwork(series) && series !in watched && series !in minuteTails && (series to false) !in preloadRunning &&
                            (series in preloadDeepPending || bars.size >= RECENT_GAP_BARS) &&
                            bars.isNotEmpty() && bars.size < chartCacheBars && (preloadDeepRetryAt[series] ?: 0) <= time
                    } else null
                    when {
                        foreground != null -> Triple(foreground, true, false)
                        verifying || !apiBudget.permits(BudgetWork.PRELOAD) -> null
                        eth != null -> Triple(eth, false, false)
                        rth != null -> Triple(rth, true, false)
                        deep != null && apiBudget.pressure == ApiPressure.NORMAL -> Triple(deep, false, true)
                        else -> null
                    }
                }
            }
            if (work == null) {
                withTimeoutOrNull(PRELOAD_IDLE_MS) { preloadWake.receive() }
                continue
            }
            val (next, isRegular, deep) = work
            val reader = launch(HistoryRequestContext { historyPriority(next, !isRegular || next !in regularTargets.value.visible) },
                start = CoroutineStart.LAZY) { if (isRegular) fillRegular(next) else preloadSeries(next, deep) }
            val owned = lock.withLock {
                val eligible = (next to isRegular) !in preloadRunning &&
                    if (isRegular) regularTargets.value == regular && next in regular.all && (next in regular.visible || speculativeNetwork(next))
                    else speculativeNetwork(next) && next !in watched && next !in minuteTails && next in preloadTargets.value
                if (eligible) { preloadRunning[next to isRegular] = reader; if (deep) preloadDeepRunning.add(next) }
                eligible
            }
            if (!owned) { reader.cancel(); continue }
            try { reader.start(); reader.join() }
            finally {
                withContext(NonCancellable) { lock.withLock {
                    if (preloadRunning[next to isRegular] === reader) preloadRunning.remove(next to isRegular)
                    if (deep) preloadDeepRunning.remove(next)
                } }
                wakePreload()
            }
        }
    }

    private suspend fun preloadSeries(series: Pair<String, Timeframe>, deep: Boolean) {
        ApiDiagnostics.meter?.intent(Intent.PRELOAD_SERIES)
        val replayStarted = now()
        val before = lock.withLock { cachedHistory[series].orEmpty() }
        val depth = if (deep) chartCacheBars else minOf(chartCacheBars, RECENT_GAP_BARS)
        val bars = try { readSeries(series, before, replayStarted, depth) }
            catch (_: TimeoutCancellationException) { null }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                if (e is TradovateRemoteException && e.status == NOT_SENT) return
                null
            }
        lock.withLock {
            val time = now()
            when {
                bars == null -> {
                    // The other series go first. What refused this one (a rate limit, a lost connection) would refuse
                    // them too, so the whole reader also waits, longer after each failure in a row.
                    val failures = (preloadFailures[series] ?: 0) + 1
                    preloadFailures[series] = failures
                    preloadRetryAt[series] = time + PRELOAD_RETRY_MS * minOf(failures, 6)
                    if (deep) preloadDeepRetryAt[series] = time + PRELOAD_RETRY_MS * minOf(failures, 6)
                    preloadPausedUntil = maxOf(preloadPausedUntil, time + minOf(PRELOAD_PAUSE_MS shl minOf(preloadFailureStreak++, 5), 2 * PRELOAD_RETRY_MS))
                    preloadRunning.forEach { (work, job) -> if (!work.second && work.first != series) job.cancel() }
                }
                // The server has no bars for it; asking again at once would never end.
                bars.isEmpty() -> { preloadFailureStreak = 0; preloadRetryAt[series] = time + PRELOAD_EMPTY_RETRY_MS; if (deep) preloadDeepRetryAt[series] = time + PRELOAD_EMPTY_RETRY_MS }
                else -> {
                    preloadFailureStreak = 0
                    preloadFailures.remove(series)
                    preloadRetryAt[series] = time + if (bars.lastOrNull()?.timeMs == before.lastOrNull()?.timeMs)
                        PRELOAD_EMPTY_RETRY_MS else maxOf(60_000L, series.second.millis)
                    // Opened meanwhile: the chart has its own load of this series, and shows that.
                    if (series in watched || series in minuteTails) return
                    val closed = bars.filter { it.timeMs <= replayStarted - series.second.millis }
                        .let { if (before.isEmpty() || deep && before.size <= chartCacheBars) it.takeLast(depth) else it }
                    cachedHistory[series] = closed
                    installChartBars(series, bars.takeLast(chartCacheBars))
                    if (!deep && before.isEmpty() && closed.size >= depth && depth < chartCacheBars) preloadDeepPending.add(series)
                    if (deep) {
                        if (closed.size >= chartCacheBars) preloadDeepPending.remove(series)
                        else preloadDeepRetryAt[series] = time + PRELOAD_EMPTY_RETRY_MS
                    }
                    if (closed.isNotEmpty()) {
                        dirtyHistory[series] = closed
                        cacheRevision++
                        scheduleCandleCacheSave()
                    }
                }
            }
        }
    }

    /** Backfill a saved series from its verified end, never checkpointing an unjoined or forming candle. */
    private suspend fun readSeries(series: Pair<String, Timeframe>, previous: List<Candle>, startedAt: Long, depth: Int): List<Candle>? {
        val cached = previous.filter { it.timeMs <= startedAt - series.second.millis }
        // Request one extra, since the newest returned candle may still be forming.
        val target = depth + 1
        val load = ChartLoad(cached, chartHistoryFloor(series.second, startedAt, depth),
            maxFreshPages = if (chartCacheBars > CHART_BARS) 240 else MAX_FRESH_HISTORY_PAGES,
            targetBars = target, gapCapacity = if (cached.isEmpty()) target else minOf(chartCacheCapacity, automaticHistoryLimit))
        var from: Long? = cached.lastOrNull()?.let { recentGapStart(series.second, it.timeMs, startedAt) }
        var range = from?.let { chartBackfillRange(it, startedAt) } ?: chartTimeRange(emptyList())
        var historyOnly = from != null
        while (true) {
            lock.withLock { load.beginPage(from) }
            preloadPage(series, load, range, historyOnly)
            val before = lock.withLock {
                if (load.failed) return null
                load.takeJoinedCheckpoint(series.second, startedAt)?.let { checkpoint ->
                    if (series !in watched && series !in minuteTails) {
                        cachedHistory[series] = checkpoint
                        dirtyHistory[series] = checkpoint
                        cacheRevision++
                        scheduleCandleCacheSave()
                    }
                }
                if (load.complete) return load.candles
                load.nextPageBefore ?: return null
            }
            from = requireNotNull(load.floor)
            range = chartBackfillRange(from, before)
            historyOnly = true
        }
    }

    /** One page of a background read. Whatever ends the page, its subscription does not outlive it. */
    private suspend fun preloadPage(series: Pair<String, Timeframe>, load: ChartLoad, range: JsonObject, historyOnly: Boolean,
        strictHistory: Boolean = false, origin: ApiSource = ApiSource.PRELOAD,
        socket: TradovateSocket = checkNotNull(marketSocket) { "行情连接不可用" }, demand: HistoryRead? = null,
        closest: Long? = null) {
        val owner = currentCoroutineContext().job
        if (origin == ApiSource.PRELOAD) {
            if (apiBudget.pressure == ApiPressure.YELLOW) delay(1_000)
            if (!apiBudget.permits(BudgetWork.PRELOAD))
                throw TradovateRemoteException(NOT_SENT, "后台预加载已暂停")
        }
        val page = PreloadPage(load, historyOnly, strictHistory)
        var ids = emptyList<JsonPrimitive>()
        var retired = true
        try {
            // An acknowledgement arriving after a cancellation would leave a subscription this client never learns of.
            withContext(NonCancellable) {
                check(marketReady && !stopped) { "行情尚未就绪" }
                val overflow = lock.withLock { earlyChartOverflow }
                val response = try {
                    requestMarketChart(socket, buildJsonObject {
                        put("symbol", series.first)
                        put("chartDescription", chartDescription(series.second))
                        put("timeRange", range)
                    }, owner = owner, origin = origin, demand = demand,
                        purpose = if (origin == ApiSource.PRELOAD) ChartPurpose.PRELOAD else ChartPurpose.HISTORY)
                } catch (error: Exception) {
                    // As for a chart: only closing the socket releases a subscription whose identifiers never arrived.
                    // The quotes and orders use that connection too, so the reader then stays away from it for a while.
                    if (error is TimeoutCancellationException) lock.withLock { preloadPausedUntil = now() + PRELOAD_RESET_PAUSE_MS }
                    if (error is TimeoutCancellationException || (error is TradovateRemoteException && error.status == 0)) resetChartConnection(socket)
                    if (demand != null && error is TimeoutCancellationException) {
                        demand.ackTimedOut = true
                        throw HistoryPageFailure(PageIssue.ACK_TIMEOUT)
                    }
                    throw error
                }
                ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
                if (strictHistory) {
                    check(chartSubscriptionKey(response["historicalId"]) != null) { "已收盘 K 线历史通道缺失" }
                    check(response.str("mode").let { it == null || it == "RealTime" }) { "历史行情处于延迟模式" }
                }
                lock.withLock {
                    page.historicalKey = chartSubscriptionKey(response["historicalId"])
                    page.shared = page.historicalKey == chartSubscriptionKey(response["realtimeId"])
                    for (key in ids.mapNotNull(::chartSubscriptionKey)) {
                        preloadCharts[key] = page
                        cancelledChartIds.remove(key); pendingChartCancellations.remove(key); discardedCharts.remove(key)
                    }
                    if (overflow != earlyChartOverflow) load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false)
                    drainEarlyCharts()
                }
            }
            if (lock.withLock { !load.failed }) {
                // Only translate our EOH timer. A caller/parent deadline must still cancel the read.
                if (demand == null) withTimeout(PRELOAD_PAGE_TIMEOUT_MS) { page.ended.await() }
                else withTimeoutOrNull(PRELOAD_PAGE_TIMEOUT_MS) { page.ended.await() }
                    ?: throw HistoryPageFailure(PageIssue.EOH_TIMEOUT)
            }
        } finally {
            withContext(NonCancellable) {
                retired = cancelExtraCharts(socket, ids)
                if (closest != null) currentCoroutineContext()[HistoryTrace]?.page(closest, load, retired)
            }
        }
        // Reading on would open one more subscription for each one the server keeps.
        if (!retired && demand != null) throw HistoryPageFailure(PageIssue.CANCEL_FAILED)
        check(retired) { "历史订阅未能取消" }
    }

    /**
     * Retires subscriptions outside the time-bar watch and says whether the server confirmed it. What it did not confirm
     * stays pending for the next cleanup, here or the chart's; the connection the quotes use is not reset for it.
     */
    private suspend fun cancelExtraCharts(socket: TradovateSocket, ids: List<JsonPrimitive>, retry: Boolean = false): Boolean = chartCancelLock.withLock {
        val pending = lock.withLock {
            for (id in ids) {
                val key = chartSubscriptionKey(id) ?: continue
                preloadCharts.remove(key)
                cancelledChartIds.add(key)
                pendingChartCancellations[key] = id
            }
            earlyCharts.removeAll { chartSubscriptionKey(it["id"]) in cancelledChartIds }
            pendingChartCancellations.toMap()
        }
        withTimeoutOrNull(5_000) {
            for ((key, id) in pending) {
                try {
                    socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) },
                        if (ApiDiagnostics.enabled || ApiRequestLog.enabled) apiTag(true, "md/cancelChart", ApiSource.CHART_CLEANUP, retry) else null)
                    lock.withLock { pendingChartCancellations.remove(key); retireHistoryLease(key) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* Stays pending. */ }
            }
        }
        val retired = lock.withLock { ids.none { chartSubscriptionKey(it) in pendingChartCancellations } }
        if (!retired && marketReady) retryChartCancellations(socket)
        retired
    }

    /** Coalesce streaming updates; failed writes stay dirty for the next update or disconnect. */
    private fun scheduleCandleCacheSave() {
        if (cacheResetting || cacheSaveJob?.isActive == true) return
        cacheSaveJob = scope.launch {
            delay(1_000)
            val revision = lock.withLock { cacheRevision }
            saveCandleCache()
            lock.withLock {
                cacheSaveJob = null
                if (revision != cacheRevision && (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty() || dirtyTails.isNotEmpty() || dirtyPreviews.isNotEmpty())) scheduleCandleCacheSave()
            }
        }
    }

    private suspend fun saveCandleCache() {
        val (regular, pending, writers) = lock.withLock { Triple(regularDirty.toMap(), dirtyHistory.toMap(), regularCache to candleCache) }
        val (regularWriter, writer) = writers
        val (pendingTails, pendingPreviews, store) = lock.withLock {
            Triple(dirtyTails.toMap(), dirtyPreviews.toMap(), tailStore)
        }
        for ((key, snapshot) in pendingTails) {
            try {
                tailCache(store, snapshot.delivery).write(key, snapshot.bars)
                lock.withLock { if (dirtyTails[key] === snapshot) dirtyTails.remove(key) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* The native cache and live data remain usable. */ }
        }
        for ((series, bars) in regular) {
            try {
                regularWriter.saveChart(series, bars, now())
                lock.withLock { if (regularDirty[series] === bars) regularDirty.remove(series) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Keep failed snapshots for the next save. */ }
        }
        for ((series, bars) in pending) {
            try {
                writer.saveChart(series, bars, now())
                lock.withLock { if (dirtyHistory[series] === bars) dirtyHistory.remove(series) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Disposable cache failure must not interrupt market data. */ }
        }
        for ((key, snapshot) in pendingPreviews) {
            try {
                tailCache(store, snapshot.delivery, preview = true).write(key, snapshot.bars)
                lock.withLock { if (dirtyPreviews[key] === snapshot) dirtyPreviews.remove(key) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* A failed preview write must never block native recovery. */ }
        }
    }

    private fun freeTapeIds(ids: List<JsonPrimitive>) = ids.filter {
        val key = chartSubscriptionKey(it)
        key !in charts && key !in volumeCharts && key !in preloadCharts && key !in rangeChannels &&
            key !in rangePageChannels && key !in tapeChannels && key !in pendingChartCancellations
    }

    private fun registerTapeIds(ids: List<JsonPrimitive>, leg: TradovateTape) {
        for (key in ids.mapNotNull(::chartSubscriptionKey)) {
            discardedCharts.remove(key)
            cancelledChartIds.remove(key)
            tapeChannels[key] = leg
        }
    }

    private suspend fun readTapePage(id: String, page: TradovateTapePage): TapeReplayStatus {
        try {
            return page.await()
        } finally {
            lock.withLock {
                if (tapePages[id] === page) {
                    tapePages.remove(id)
                    retireHistoryLease(id)
                }
            }
        }
    }

    /** A historical-only query has separate IDs and never takes ownership of the live channel.
     * Reuse the ordinary scheduler, budget, stale-request check, and chart cleanup. */
    private suspend fun earlierTape(socket: TradovateSocket, leg: TradovateTape, from: Long, before: Long): TradovateTapePage? {
        val stream = leg.stream
        val overflow = lock.withLock { earlyChartOverflow }
        val response = requestMarketChart(socket,
            tradeChartRequest(stream.contract.instrument.symbol, from, before),
            priority = { 2 }, optionalTape = stream)
        val key = chartSubscriptionKey(response["historicalId"])
        val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive)
            .filter { chartSubscriptionKey(it) != null }.distinctBy(::chartSubscriptionKey)
        var owned = emptyList<JsonPrimitive>()
        try {
            val page = lock.withLock {
                if (marketSocket !== socket) return null
                owned = freeTapeIds(ids)
                if (key == null || owned.size != ids.size || tapeChannels[leg.liveId] !== leg ||
                    tape.current(stream.contract.instrument.symbol) !== stream) {
                    retireHistoryLease(key ?: chartSubscriptionKey(response["realtimeId"]))
                    return null
                }
                registerTapeIds(owned, leg)
                val next = TradovateTapePage(leg, before, earlyChartOverflow != overflow, from)
                tapePages[key] = next
                drainEarlyCharts()
                next
            }
            val status = readTapePage(checkNotNull(key), page)
            if (status != TapeReplayStatus.FINISHED) throw TapePageFailure(status)
            return page
        } finally {
            if (marketSocket === socket && owned.isNotEmpty()) {
                lock.withLock {
                    for (id in owned.mapNotNull(::chartSubscriptionKey)) {
                        if (tapeChannels[id] === leg) tapeChannels.remove(id)
                        cancelledChartIds.add(id)
                    }
                }
                if (marketSocket === socket) cancelExtraCharts(socket, owned)
            }
        }
    }

    private class TapePageFailure(val status: TapeReplayStatus) : Exception()

    /** EOH ends one response, not necessarily the trading day. A page must move the cursor
     * backwards. Leave the live leg running after a refusal, timeout or empty recovery. */
    private suspend fun backfillTape(socket: TradovateSocket, leg: TradovateTape, initialId: String?,
        initial: TradovateTapePage?, cutoff: Long) {
        val stream = leg.stream
        val symbol = stream.contract.instrument.symbol
        fun current() = !stopped && marketSocket === socket && tape.current(symbol) === stream
        val gaps = ArrayDeque(stream.missingHistory(stream.historyFromMs, cutoff))
        var total = 0L
        var retryAvailable = true
        fun accept(page: TradovateTapePage, range: LongRange) {
            val oldest = page.trades.minOf { it.timeMs }
            check(oldest in range)
            leg.history(page.trades, oldest, range.last + 1)
            total += page.trades.size
            stream.reportHistory(oldest, total)
            // As in the normal day replay, a nonempty page need not have a print
            // exactly on the lower boundary. Never skip a gap without a response.
            if (oldest - range.first >= 60_000L) gaps.addFirst(range.first until oldest)
        }
        if (initial != null && initialId != null && readTapePage(initialId, initial) == TapeReplayStatus.FINISHED &&
            gaps.lastOrNull()?.last == cutoff - 1) accept(initial, gaps.removeLast())
        while (current()) {
            var pages = 0
            val outcome = try {
                // Leave a failed cursor in the queue. An empty live tail cannot
                // block restoration of older history between cached intervals.
                while (current() && gaps.isNotEmpty()) {
                    if (++pages > 48) throw TapePageFailure(TapeReplayStatus.FAILED)
                    val range = gaps.first()
                    val page = earlierTape(socket, leg, range.first, range.last + 1)
                        ?: throw TapePageFailure(TapeReplayStatus.FAILED)
                    if (!current()) return
                    accept(page, gaps.removeFirst())
                }
                TapeReplayStatus.FINISHED
            } catch (error: TapePageFailure) { error.status }
            catch (_: TimeoutCancellationException) { TapeReplayStatus.TIMEOUT }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: TradovateRemoteException) { TapeReplayStatus.REJECTED }
            catch (_: Exception) { TapeReplayStatus.FAILED }
            if (!current()) return
            // Never retry permission denials, bad data, empty replies or a rate limit.
            // A transient timeout gets a single delayed retry of the same missing page.
            fun canRetry() = current() && apiBudget.pressure == ApiPressure.NORMAL &&
                !apiBudget.paused() && apiBudget.permits(BudgetWork.PRELOAD) &&
                "md/getChart" !in apiUsage.value.routeWaitMs
            if (outcome == TapeReplayStatus.TIMEOUT && retryAvailable && canRetry()) {
                retryAvailable = false
                stream.historyState(TapeReplayStatus.RETRYING)
                delay(2_000)
                if (!current()) return
                if (canRetry()) {
                    stream.noteAutomaticRetry(outcome)
                    stream.expectHistory()
                    continue
                }
            }
            stream.finishHistory(outcome)
            if (outcome == TapeReplayStatus.FINISHED || !stream.awaitReplayRetry() || !current()) return
            stream.expectHistory()
        }
    }

    /** Keep tick IDs separate from time/range/history channels. A refusal is local to this reader. */
    private suspend fun syncTradeCharts() = tapeSyncLock.withLock sync@ {
        val socket = marketSocket ?: return@sync
        if (stopped || !marketReady) return@sync
        val wanted = tape.requested()
        val oldIds = lock.withLock {
            val retired = tapeCharts.keys.filter { wanted[it.contract.instrument.symbol] !== it }
            val ids = retired.flatMap { tapeCharts.remove(it).orEmpty() }
            tapePages.values.filter { it.tape.stream in retired }.forEach { it.abort() }
            for (key in ids.mapNotNull(::chartSubscriptionKey)) {
                tapeChannels.remove(key)
                tapePages.remove(key)
                cancelledChartIds.add(key)
            }
            ids
        }
        if (oldIds.isNotEmpty() && socket === marketSocket) cancelExtraCharts(socket, oldIds)
        for ((symbol, stream) in wanted) {
            val overflow = lock.withLock {
                if (marketSocket !== socket || stopped || !marketReady) return@sync
                if (stream in tapeCharts || tape.current(symbol) !== stream) null else {
                    // Remember denials until a new reader/session, avoiding retries on unrelated changes.
                    tapeCharts[stream] = emptyList()
                    earlyChartOverflow
                }
            } ?: continue
            val liveFrom = stream.recoveredRanges.lastOrNull()?.let { minOf(now(), it.last + 1) } ?: stream.historyFromMs
            val response = try {
                requestMarketChart(socket, tradeChartRequest(symbol, liveFrom), origin = ApiSource.MARKET,
                    purpose = ChartPurpose.LIVE_HISTORY, optionalTape = stream)
            } catch (_: TimeoutCancellationException) {
                stream.unavailable()
                continue
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                stream.unavailable()
                continue
            }
            val history = chartSubscriptionKey(response["historicalId"])
            val live = chartSubscriptionKey(response["realtimeId"])
            val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive)
                .filter { chartSubscriptionKey(it) != null }.distinctBy(::chartSubscriptionKey)
            val unused = lock.withLock {
                if (marketSocket !== socket || stopped || !marketReady) return@sync
                val safe = freeTapeIds(ids)
                val mode = response.str("mode")
                if (tape.current(symbol) !== stream || live == null || safe.size != ids.size ||
                    mode != null && mode != "RealTime") {
                    stream.unavailable()
                    safe
                } else {
                    tapeCharts[stream] = ids
                    val leg = TradovateTape(stream, live)
                    registerTapeIds(ids, leg)
                    val lost = earlyChartOverflow != overflow
                    val before = minOf(stream.contract.tradingDay.closeMs, now() + 1)
                    stream.expectHistory()
                    val initial = history?.let {
                        val start = stream.recoveredRanges.lastOrNull()?.let { range -> range.last + 1 } ?: liveFrom
                        TradovateTapePage(leg, before, lost, start)
                    }
                    if (initial == null) retireHistoryLease(live) else tapePages[history] = initial
                    stream.offer { TradePacket(incomplete = lost) }
                    drainEarlyCharts()
                    scope.launch { backfillTape(socket, leg, history, initial, before) }
                    emptyList()
                }
            }
            if (unused.isNotEmpty() && socket === marketSocket) cancelExtraCharts(socket, unused)
        }
    }

    override fun watchOrderFlow(symbol: String?) {
        if (stopped) return
        if (requestedDom != symbol) { requestedDom = symbol; domRevision++ }
        scope.launch { syncDom() }
    }

    /** DOM is read-only and independently subscribed. A denied depth request must not suspend trading. */
    private suspend fun syncDom() = domSyncLock.withLock {
        val request = requestedDom
        val revision = domRevision
        val socket = marketSocket
        val target = lock.withLock {
            if (!marketReady || socket == null) null
            else request?.let { name -> instruments.firstOrNull { it.symbol == name }?.executionSymbol }
                ?.takeIf { symbol -> contractSpecs.values.any { it.symbol == symbol } }
        }
        if (socket != marketSocket || request != requestedDom || revision != domRevision) return@withLock
        if (target != null && target == subscribedDom && activeDom == target) return@withLock
        val old = lock.withLock {
            val previous = subscribedDom
            activeDom = null; subscribedDom = null; domTimeMs = null
            mutableOrderFlow.value = OrderFlowSnapshot(symbol = target, connected = marketReady && target != null,
                statusMessage = when { request == null -> "未订阅盘口"; target == null -> "等待连接或交易合约确认"; else -> "正在订阅实时盘口" })
            previous
        }
        if (old != null && socket != null) try {
            socket.request("md/unsubscribeDOM", buildJsonObject { put("symbol", old) })
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Old-symbol events are ignored after activeDom is cleared. */ }
        if (target == null || socket == null || socket != marketSocket || revision != domRevision || !marketReady) return@withLock
        lock.withLock { activeDom = target }
        try {
            val result = socket.request("md/subscribeDOM", buildJsonObject { put("symbol", target) })
            val mode = result.str("mode")
            require(mode == null || mode == "RealTime") { "行情模式不可用" }
            lock.withLock { if (socket == marketSocket && activeDom == target) subscribedDom = target }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { lock.withLock {
            if (socket == marketSocket && activeDom == target) {
                activeDom = null; domTimeMs = null
                mutableOrderFlow.value = OrderFlowSnapshot(symbol = target, depthStatus = DepthStatus.UNAVAILABLE,
                    statusMessage = "无法订阅深度，请检查券商 Level 2 行情权限")
            }
        } }
    }

    private suspend fun marketEvent(frame: JsonObject, source: TradovateSocket) = lock.withLock {
        if (source !== marketSocket) return@withLock
        val data = frame["d"] as? JsonObject ?: return@withLock
        if (frame.str("e") == "md") {
            for (q in data.array("quotes")) {
                val spec = contractSpecs[q.long("contractId")] ?: continue
                val entries = q["entries"] as? JsonObject ?: continue
                val incomingBid = (entries["Bid"] as? JsonObject)?.priceValue("price")
                val incomingAsk = (entries["Offer"] as? JsonObject)?.priceValue("price")
                val incomingTrade = (entries["Trade"] as? JsonObject)?.priceValue("price")?.takeIf { it > 0 && it % spec.tickSize == 0L }
                val incomingSettlement = (entries["SettlementPrice"] as? JsonObject)?.priceValue("price")?.takeIf { it > 0 }
                if (incomingBid == null && incomingAsk == null && incomingTrade == null && incomingSettlement == null) continue
                val time = q.str("timestamp")?.let(::timestamp) ?: continue
                val previous = quoteSides[spec.symbol]
                if (previous != null && previous.time > time) continue
                if (listOfNotNull(incomingBid, incomingAsk).any { it <= 0 || it % spec.tickSize != 0L }) continue
                // A trade or settlement update must not make old bid/ask prices appear fresh for order checks.
                val bidTime = if (incomingBid != null) time else previous?.bidTime
                val askTime = if (incomingAsk != null) time else previous?.askTime
                val next = QuoteSides(incomingBid ?: previous?.bid, incomingAsk ?: previous?.ask, time, bidTime, askTime,
                    incomingTrade ?: previous?.lastTrade, incomingSettlement ?: previous?.settlement)
                quoteSides[spec.symbol] = next
                // A fresh trade on the verified execution contract is evidence of market activity, not a replacement
                // for a continuous candle. Recover only a stalled subscription; never synthesize bars from quotes.
                if (incomingTrade != null && now() - time in -5_000..5_000) {
                    recoverStalledContinuousCharts(spec.symbol, time)
                    recoverDatedMinutes(spec.symbol, time)
                }
                val bid = next.bid ?: continue
                val ask = next.ask ?: continue
                if (ask < bid) continue
                val quoteTime = minOf(bidTime ?: continue, askTime ?: continue)
                val nextQuote = Quote(bid, ask, quoteTime, next.lastTrade, next.settlement)
                quotes = quotes + (spec.symbol to nextQuote)
                if (incomingTrade != null || incomingBid != null || incomingAsk != null)
                    alertQuotes.publish(spec.symbol, nextQuote, time, trade = incomingTrade != null,
                        book = incomingBid != null || incomingAsk != null)
            }
        }
        if (frame.str("e") == "md") for (dom in data.array("doms")) {
            val spec = contractSpecs[dom.long("contractId")] ?: continue
            val requestedExecution = requestedDom?.let { name -> instruments.firstOrNull { it.symbol == name }?.executionSymbol }
            if (!marketReady || spec.symbol != activeDom || spec.symbol != requestedExecution) continue
            val packetTime = dom.str("timestamp")?.let(::timestamp)
            if (packetTime != null && domTimeMs?.let { packetTime < it } == true) continue
            val book = parseTradovateDom(dom, spec)
            if (book == null || now() - book.timeMs !in -5_000..15_000) {
                domTimeMs = null
                mutableOrderFlow.value = OrderFlowSnapshot(symbol = spec.symbol, connected = true,
                    statusMessage = "盘口数据不完整或已过期，等待新快照")
                continue
            }
            if (domTimeMs?.let { book.timeMs < it } == true) continue
            domTimeMs = book.timeMs
            mutableOrderFlow.value = OrderFlowSnapshot(symbol = spec.symbol, bids = book.bids, asks = book.asks,
                bestBid = book.bids.firstOrNull(), bestAsk = book.asks.firstOrNull(), depthStatus = DepthStatus.AVAILABLE,
                connected = true, statusMessage = "实时盘口 · 只读")
        }
        if (frame.str("e") == "chart") {
            val packets = data.array("charts")
            val independent = packets.isNotEmpty() && packets.all {
                val key = chartSubscriptionKey(it["id"])
                key in rangeChannels || key in rangePageChannels || key in tapeChannels || "tks" in it
            }
            packets.forEach(::chartEvent)
            // Range and tape streams publish independently of accounts and time charts.
            if (independent) return@withLock
        }
        rebuild()
    }

    private fun chartEvent(chart: JsonObject) {
        val subscription = chartSubscriptionKey(chart["id"])
        if (chart.bool("eoh") == true) retireHistoryLease(subscription)
        if (subscription in cancelledChartIds) return
        tapeChannels[subscription]?.let { leg ->
            val page = tapePages[subscription]
            if (page != null && !page.ended && (chart.str("s") != "s" || chart.bool("eoh") == true)) page.receive(chart)
            else if (subscription == leg.liveId && chart.str("s") != "db") leg.live(chart)
            return
        }
        val rangePage = subscription?.let(rangePageChannels::get)
        if (rangePage != null) {
            rangePage.accept(subscription, chart, now())
            return
        }
        val rangeStream = subscription?.let(rangeChannels::get)
        if (rangeStream != null) {
            if (marketReady && rangeStream.series in rangeTargets.value) {
                rangeStream.accept(subscription, chart, now())
                setRangeSnapshot(rangeStream.series, rangeStream.snapshot)
            }
            return
        }
        volumeCharts[subscription]?.let { collector ->
            collector.accept(chart)
            return
        }
        preloadCharts[subscription]?.let { page ->
            // Nothing of a background read reaches the chart or the cache before its last page has ended.
            if (page.ended.isCompleted) return
            if (page.strictHistory && (subscription != page.historicalKey || chart.str("s") == "s")) return
            val incoming = chartBars(chart)
            val endOfHistory = chart.bool("eoh") == true
            val historical = page.historyOnly || endOfHistory ||
                if (page.shared) chart.str("s") !in listOf("", "s") else subscription == page.historicalKey
            // array() silently drops non-object rows. They must not turn a corrupt range into an empty EOH.
            val rows = chart["bars"]
            val valid = if (page.load.requireRangeCoverage)
                rows == null || rows is JsonArray && incoming.size == rows.size
            else incoming.size == chart.array("bars").size
            page.load.accept(incoming, historical, endOfHistory, valid)
            if (endOfHistory || page.load.failed) page.ended.complete(Unit)
            return
        }
        if (subscription in discardedCharts) return
        val channel = subscription?.let { charts[it] }
        if (channel == null) {
            if (earlyCharts.size < 256) earlyCharts.add(chart) else earlyChartOverflow++
            return
        }
        val page = channel.page
        if (isResetting(page.series.first)) return
        if (page.historyOnly && page.ended) return
        val key = page.series
        // Already handed off: a late native packet must not overwrite a newer M1 revision.
        if (!page.historyOnly && key in minuteTails && key in minuteDemand.targets) return
        val incoming = chartBars(chart)
        val eoh = !page.ended && chart.bool("eoh") == true
        val historical = page.historyOnly || (!page.liveOnly && eoh) ||
            if (channel.shared) chart.str("s") == "db" || (chart.str("s") !in listOf("", "s") && !page.ended) else channel.historical
        // Once the original gap path takes over, a late initial snapshot must not undo its corrections.
        if (page.snapshotRetired && historical) return
        val rows = chart["bars"]
        val validRows = rows == null || rows is JsonArray && incoming.size == rows.size
        val joined = page.nativeTail?.let { tail ->
            // A shared subscription ID alone cannot prove an ambiguous seconds
            // packet was historical. Require the database marker for those bars.
            val identified = !key.second.isSeconds || !channel.shared || !historical ||
                incoming.isEmpty() || chart.str("s") == "db"
            tail.record(incoming, validRows && identified, historical, eoh && (channel.historical || channel.shared))
        }
        val endOfHistory = (!page.liveOnly && eoh) || joined != null
        if (key.second.isSeconds && !historical && chart.str("s") != "db" && incoming.isNotEmpty() &&
            rows is JsonArray && rows.size == incoming.size) {
            val time = now()
            val step = key.second.millis
            if (time - incoming.maxOf { it.timeMs } in -step..maxOf(30_000L, 2 * step)) page.lastLiveAt = time
        }
        if (!historical && chart.str("s") != "db" && incoming.isNotEmpty() && incoming.size == chart.array("bars").size && key.first in continuousRoutes) {
            continuousChartProgress[key] = now()
            incoming.maxOfOrNull(Candle::timeMs)?.let { newest -> continuousChartLiveBar[key] = maxOf(continuousChartLiveBar[key] ?: newest, newest) }
        }
        if (page.historyOnly && key.second.isSeconds && incoming.isNotEmpty()) page.lastHistoryAt = now()
        val valid = if (key.second.isSeconds) validRows
            else incoming.size == chart.array("bars").size
        // Never merge an unproven multi-bar snapshot into the fallback window.
        if (page.nativeTail == null || !historical)
            page.load.accept(incoming, historical, endOfHistory && joined == null, valid, countForBackfill = !page.liveOnly)
        if (joined != null) page.load.accept(joined, historical = true, endOfHistory = true, validPacket = true)
        val bars = page.load.candles
        if (endOfHistory && !page.load.failed && !page.load.extended) {
            page.load.takeJoinedCheckpoint(key.second, page.startedAt)?.let { checkpoint ->
                val cacheKey = chartCacheKey(key, page.sourceSymbol)
                cachedHistory[cacheKey] = checkpoint
                dirtyHistory[cacheKey] = checkpoint
                cacheRevision++
                scheduleCandleCacheSave()
            }
        }
        if (page.load.failed) retryRegularSource(page)
        if ((key.second == Timeframe.M1 || key.second == Timeframe.ofSeconds(1)) &&
            (!page.load.failed || page.load.detachedWindow) && !page.load.extended) {
            if (endOfHistory && !page.historyOnly && page.load.anchor == null) page.confirmedColdStart = bars.firstOrNull()?.timeMs
            if (endOfHistory || !historical) {
                val minutes = page.regularMinutes()
                if (minutes.isNotEmpty()) updateRegular(key.first, key.second, minutes, incoming, reseed = endOfHistory)
            }
        }
        // A cached chart still reading the bars it lacks would draw the live bar right after its stale last one.
        val joining = page.load.anchor != null && !page.load.complete && !page.load.failed && !endOfHistory && now() - page.startedAt < CHART_JOIN_HOLD_MS
        // The server replays a page newest day first; shown packet by packet, a chart would fill from right to left.
        if (!joining && (chart.str("s") != "db" || chart.bool("eoh") == true)) installChartBars(key, page.load.visibleCandles())
        if (page.load.complete && bars.isNotEmpty() && !page.load.extended) {
            val cacheKey = chartCacheKey(key, page.sourceSymbol)
            val confirmed = if (key in minuteDemand.targets) bars.dropLastWhile { it.timeMs + key.second.millis > now() } else bars
            cachedHistory[cacheKey] = confirmed
            dirtyHistory[cacheKey] = confirmed
            cacheRevision++
            scheduleCandleCacheSave()
        }
        if (key.second == Timeframe.M1 || key in minuteDemand.targets) {
            if (key.second == Timeframe.M1 && rows != null && (rows !is JsonArray || rows.size != incoming.size)) {
                minuteTails.keys.filter { it.first == key.first }.forEach(::resumeNative)
                discardPreviews(key.first)
            } else {
                updateMinuteTails(page, incoming)
                if (key.second == Timeframe.M1 && (endOfHistory || !historical))
                    queuePreview(page, incoming, endOfHistory)
            }
        }
        if (!page.ended && chart.bool("eoh") == true) {
            page.ended = true
            if (page.load.failed) problem = if (key.second.isSeconds && page.load.detachedWindow)
                "秒线已达自动回补上限，仅显示近期行情，未接入旧缓存"
                else "历史补取未接上缓存，已保留原缓存；可重新选择品种或周期重试"
            if (page.historyOnly || !page.liveOnly && page.load.nextPageBefore != null) continueChartHistory(page)
        }
    }

    /** An M1 channel cannot report its own silence. A fresh trade on this exact
     * dated contract can reveal a gap. Never manufacture bars from quotes.
     * Continuous aliases require the existing verified route below. Called under lock. */
    private fun recoverDatedMinutes(contract: String, tradeTime: Long) {
        if (minuteTails.isEmpty() || !marketReady || stopped || apiBudget.paused() || isResetting(contract)) return
        val series = contract to Timeframe.M1
        if (series !in watched || contract.startsWith("@") || contract in continuousRoutes) return
        val current = now()
        if (current < (continuousChartRetryAfter[series] ?: 0L) ||
            watchJobs[series]?.isActive == true || chartBackfillJobs[series]?.isActive == true) return
        val active = minuteTails.entries.firstOrNull { (key, tail) ->
            key.first == contract && key in minuteDemand.targets && validTail(key, tail)
        } ?: return
        val latest = active.value.source.candles.lastOrNull()?.timeMs ?: return
        if (tradeTime - latest < 2 * Timeframe.M1.millis) return
        continuousChartRetryAfter[series] = current + 60_000L
        startWatch(series, forceRefresh = true, recovery = true)
    }

    /** Called under [lock] when the confirmed dated contract has a fresh trade. */
    private fun recoverStalledContinuousCharts(contract: String, tradeTime: Long) {
        val current = now()
        watched.forEach { series ->
            val route = continuousRoutes[series.first] ?: return@forEach
            if (route.spec.tradeSymbol != contract || route.checkedAt == null || current !in route.checkedAt until route.validUntil) return@forEach
            if (charts.values.none { it.page.series == series && !it.page.historyOnly }) return@forEach
            val last = continuousChartProgress[series] ?: return@forEach
            // Bar timestamps name the beginning of an interval, not the receipt time. Allow two full intervals and
            // at least 30 seconds; daily sessions use exchange calendars and are deliberately excluded from this test.
            val behind = !series.second.isDaily && continuousChartLiveBar[series]?.let { bar ->
                tradeTime - bar >= maxOf(30_000L, series.second.millis * 2)
            } == true
            if ((current - last < 30_000 && !behind) || current < (continuousChartRetryAfter[series] ?: 0L)) return@forEach
            if (watchJobs[series]?.isActive == true || chartBackfillJobs[series]?.isActive == true) return@forEach
            continuousChartRetryAfter[series] = current + 60_000
            continuousChartProgress[series] = current
            startWatch(series, forceRefresh = true, recovery = true)
        }
    }

    private fun chartBars(chart: JsonObject): List<Candle> = chart.array("bars").mapNotNull { bar ->
        val time = bar.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null
        val o = bar.priceValue("open") ?: return@mapNotNull null
        val h = bar.priceValue("high") ?: return@mapNotNull null
        val l = bar.priceValue("low") ?: return@mapNotNull null
        val c = bar.priceValue("close") ?: return@mapNotNull null
        if (l <= 0 || h < maxOf(o, c) || l > minOf(o, c)) return@mapNotNull null
        val volume = listOfNotNull(bar.long("upVolume"), bar.long("downVolume")).takeIf { it.isNotEmpty() }?.sum()?.takeIf { it >= 0 }
        Candle(time, o, h, l, c, volume)
    }

    private fun drainEarlyCharts() {
        val pending = earlyCharts.toList()
        earlyCharts.clear()
        pending.forEach(::chartEvent)
    }

    private fun rebuild() {
        val mappedAccounts = book.list("account").mapNotNull { a ->
            val id = a.long("id") ?: return@mapNotNull null
            if (id !in authorizedAccounts || a.bool("closed") == true) return@mapNotNull null
            AccountInfo(id.toString(), a.str("name") ?: id.toString(), readOnly = a.bool("readonly") == true || a.bool("restricted") == true || a.bool("futuresDisabled") == true)
        }
        val nextFlows = accountFlows.toMutableMap()
        val incomplete = mutableSetOf<String>()
        for (account in mappedAccounts) {
            val aid = account.id.toLong()
            val orders = book.list("order").filter { it.long("accountId") == aid }
            val active = orders.filter(::activeOrder)
            val classifier = ProtectionClassifier(book, aid)
            val protectionByContract = mutableMapOf<Long, PositionProtection>()
            val old = accountFlows[account.id]?.value
            val rawPositions = book.list("position").filter { it.long("accountId") == aid && (it.long("netPos") ?: 0) != 0L }
            val positions = rawPositions.mapNotNull { p ->
                val cid = p.long("contractId") ?: return@mapNotNull null
                val spec = contractSpecs[cid] ?: return@mapNotNull null
                val net = p.long("netPos") ?: return@mapNotNull null
                val entry = p.priceValue("netPrice") ?: return@mapNotNull null
                if (entry <= 0) return@mapNotNull null
                val side = if (net > 0) Side.BUY else Side.SELL
                val protection = classifier.forPosition(cid, side, abs(net))
                protectionByContract[cid] = protection
                val sl = protection.stopId?.let { book.orderVersion(it)?.priceValue("stopPrice") }
                val tp = protection.targetId?.let { book.orderVersion(it)?.priceValue("price") }
                val id = "$aid:$cid"
                val candidate = Position(id, spec.symbol, side, checkedMultiply(abs(net), 100), entry, p.str("timestamp")?.let(::timestamp) ?: now(),
                    sl, tp, 0, version = 1, protectionEditable = protection.editable, feesKnown = false,
                    stopLossOrderId = protection.stopId?.toString(), takeProfitOrderId = protection.targetId?.toString(),
                    protectionRevision = protection.revision, protectionNote = protection.note)
                val prior = old?.positions?.firstOrNull { it.id == id }
                candidate.copy(version = if (prior?.copy(version = 1) == candidate) prior.version else (prior?.version ?: 0) + 1)
            }
            if (positions.size != rawPositions.size) incomplete.add(account.id)
            val pending = active.mapNotNull { order ->
                val id = order.long("id") ?: return@mapNotNull null
                val version = book.orderVersion(id) ?: return@mapNotNull null
                val spec = contractSpecs[order.long("contractId")] ?: return@mapNotNull null
                val kind = when (version.str("orderType")) { "Limit" -> OrderKind.LIMIT; "Stop" -> OrderKind.STOP; else -> return@mapNotNull null }
                val side = if (order.str("action") == "Buy") Side.BUY else Side.SELL
                val price = version.priceValue(if (kind == OrderKind.LIMIT) "price" else "stopPrice") ?: return@mapNotNull null
                val relation = classifier.relation(id)
                val stop = classifier.children(id, OrderRole.STOP_LOSS).singleOrNull()
                val target = classifier.children(id, OrderRole.TAKE_PROFIT).singleOrNull()
                val contract = order.long("contractId")!!
                val protection = protectionByContract[contract]
                val associated = relation.role == OrderRole.STOP_LOSS && protection?.stopId == id ||
                    relation.role == OrderRole.TAKE_PROFIT && protection?.targetId == id
                val editable = if (relation.role == OrderRole.ENTRY) classifier.entryEditable(id) else associated && protection?.editable == true
                // A stop or target that cannot move with its position still moves on its own: modifyorder changes it by its id. A
                // suspended one waits for its entry to fill and moves with that entry's brackets, or with the strategy that prices it.
                val standalone = relation.role != OrderRole.ENTRY && !editable && order.str("ordStatus") == "Working" &&
                    (classifier.remainingQuantity(id) ?: 0) > 0
                val note = relation.note ?: when {
                    relation.role == OrderRole.ENTRY && !editable -> "订单正在处理或已部分成交，暂不可改价"
                    relation.role in setOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT) && !editable ->
                        protection?.note ?: if (standalone) "保护关联尚未匹配当前净仓，只能单独修改这张单" else "保护关联尚未匹配当前净仓，仅显示"
                    else -> null
                }
                PendingOrder(id.toString(), OrderRequest(spec.symbol, side, kind, (version.long("orderQty") ?: return@mapNotNull null) * 100, price,
                    stop?.let { book.orderVersion(it)?.priceValue("stopPrice") }, target?.let { book.orderVersion(it)?.priceValue("price") }),
                    order.str("timestamp")?.let(::timestamp) ?: 0, version.long("id") ?: 1,
                    role = relation.role, positionId = if (protection != null && id in protection.confirmed) "$aid:$contract" else null, editable = editable, note = note,
                    filledLotsHundredths = checkedMultiply(classifier.filledQuantity(id), 100),
                    stopLossOrderId = stop?.toString(), takeProfitOrderId = target?.toString(),
                    protectionEditable = relation.role == OrderRole.ENTRY && classifier.pendingBracketsEditable(id), standaloneEditable = standalone,
                    ocoGroup = classifier.ocoGroup(id))
            }
            val fills = book.list("fill").filter { f -> f.bool("active") != false && orders.any { it.long("id") == f.long("orderId") } }.mapNotNull { f ->
                val spec = contractSpecs[f.long("contractId")] ?: return@mapNotNull null
                Execution(f.long("id")?.toString() ?: return@mapNotNull null, spec.symbol, if (f.str("action") == "Buy") Side.BUY else Side.SELL,
                    (f.long("qty") ?: return@mapNotNull null) * 100, f.priceValue("price") ?: return@mapNotNull null,
                    f.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null, f.long("orderId").toString(),
                    sideKnown = f.str("action") == "Buy" || f.str("action") == "Sell", tradingDay = f.fillTradeDate())
            }.sortedBy { it.timeMs }
            val finance = financials[aid]?.values
            val cash = latestUsdCashBalance(aid)
            val confirmedBalance = finance?.moneyValue("totalCashValue")
            val balance = confirmedBalance ?: cash?.moneyValue("amount")
            val pnlKnown = positions.size == rawPositions.size && positions.all { fresh(quotes[it.symbol]) }
            val floating = if (pnlKnown) runCatching { positions.sumOf { p -> positionPnl(contractSpecs.values.first { it.symbol == p.symbol }, p, quotes.getValue(p.symbol)) } }.getOrNull() else null
            val estimatedEquity = if (balance != null && floating != null) checkedAdd(balance, floating) else null
            val equity = estimatedEquity ?: finance?.moneyValue("netLiq")
            val margin = finance?.moneyValue("initialMargin")
            val drawdown = accountDrawdown(tradovateDrawdownRule(book.item("accountRiskStatus", aid), book.item("userAccountAutoLiq", aid)),
                tradovateAccountValue(estimatedEquity, finance?.moneyValue("netLiq"), positions.isEmpty()))
            val snapshot = AccountSnapshot(account.id, balance ?: 0, equity ?: 0, margin ?: 0, positions, pending,
                trades = pairedTrades(book, aid, contractSpecs, fillFees), events = localEvents[account.id] ?: emptyList(), executions = fills,
                balanceKnown = balance != null, equityKnown = equity != null, marginKnown = margin != null, equityEstimated = estimatedEquity != null && positions.isNotEmpty(),
                dailyPnl = financials[aid]?.dailyPnl, drawdown = drawdown,
                holdingsComplete = positions.size == rawPositions.size && pending.size == active.size,
                balanceConfirmed = confirmedBalance != null)
            nextFlows.getOrPut(account.id) { MutableStateFlow(snapshot) }.value = snapshot
        }
        incompleteAccounts = incomplete.toSet()
        accountFlows = nextFlows.toMap()
        val aliases = continuousRoutes.values.map { route ->
            val issue = quoteIssues[route.spec.quoteSymbol]
            if (issue == null) route.spec else route.spec.copy(tradeSymbolStatus = "月份已匹配 · $issue")
        }
        mutableCatalog.value = BrokerCatalog((contractSpecs.values + aliases).distinctBy { it.symbol }.sortedBy { it.symbol }, mappedAccounts)
        publish()
    }

    /**
     * The account state a quantity limit depends on. A limit found while this changes is thrown away; book.revision would
     * not do, as it also moves for every contract lookup and history row, which voided nearly every search of a dozen seconds.
     */
    private fun capacityBasis(accountId: Long): List<Any?> = listOf(
        book.list("position").filter { it.long("accountId") == accountId }.map { it.long("contractId") to it.long("netPos") },
        book.list("order").filter { it.long("accountId") == accountId && activeOrder(it) }.map { order ->
            listOf(order.long("id"),order.long("contractId"),order.str("action"),order.str("ordStatus"),
                order.long("id")?.let { book.orderVersion(it) }?.long("orderQty"))
        },
        book.list("cashBalance").filter { it.long("accountId") == accountId }.map { it.long("id") to it["amount"] },
        accountFlows[accountId.toString()]?.value?.orders?.map { order ->
            listOf(order.id, order.request.lotsHundredths - order.filledLotsHundredths, order.role, order.reduceOnly)
        },
    )

    private fun latestUsdCashBalance(accountId: Long): JsonObject? = book.list("cashBalance")
        .filter { it.long("accountId") == accountId && book.item("currency", it.long("currencyId") ?: 0)?.str("name") == "USD" }
        .maxByOrNull { it.str("timestamp") ?: "" }

    @kotlin.concurrent.Volatile
    override var copyReadiness = CopyReadiness()
        private set

    // Mirror only pending ownership and verified resize receipts. Keep the manual
    // connection-wide barrier intact and never infer success from elapsed time.
    private fun copyAccess(): CopyReadiness {
        if (!connected || !marketReady || connecting || synchronizing || stopped || unknownCommands.any { it !in awaiting })
            return CopyReadiness.BLOCKED
        if (awaiting.isEmpty() && queuedWrite == null) return CopyReadiness.READY
        return CopyReadiness(true, buildList {
            for ((key, wait) in awaiting) {
                val resize = if (wait.kind == "resize" && wait.resizeAccepted && key !in unknownCommands)
                    wait.entity?.toString() else null
                add(CopyReadiness.Wait(key, wait.account, resize))
            }
            queuedWrite?.let { add(CopyReadiness.Wait(it, it.substringBefore('/'))) }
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
        unresolvedWrite.value = unresolved
        val pending = queuedWrite != null || awaiting.isNotEmpty()
        val message = when {
            unresolved -> "有交易指令尚待核对，已暂停发送后续指令。请同步账户或到 Tradovate 官网核对"
            queuedWrite != null -> "指令排队中，尚未发送"
            pending -> "指令已发送，等待服务端订单/仓位更新"
            apiBudget.paused() -> "429 · $BROKER_LIMIT_MESSAGE"
            else -> balancePause.warning(now()) ?: problem
        }
        if (!marketReady) tape.disconnected()
        alertQuotes.connected(connected && marketReady)
        val wasReady = mutableMarket.value.tradingReady
        mutableMarket.value = MarketSnapshot(quotes, now(), mutableMarket.value.revision + 1, connected,
            sessionCalendar = MarketSessionCalendar(marketReady, displaySessions),
            statusMessage = message, tradingReady = connected && marketReady && !connecting && !synchronizing && !unresolved && !pending)
        if (wasReady != mutableMarket.value.tradingReady) capacityChanged()
    }
    private fun fresh(quote: Quote?): Boolean = quote != null && now() - quote.timeMs in -5_000..15_000
    // Explicit manual flattening additionally pauses optional work across commands. It takes the
    // ordinary account command mutex and every write goes through command() and sendWrite().
    suspend fun <T> confirmedFlatten(account: String, authorized: () -> Boolean,
        block: suspend (FlattenExecution) -> T): T {
        val execution = FlattenExecution(this, account, authorized)
        return restQueue.duringFlatten { withContext(execution) { block(execution) } }
    }

    private val diagnosticIdentity = Any()
    private class BudgetContext(val work: () -> BudgetWork) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<BudgetContext>
    }

    private suspend fun rest(method: String, path: String, body: JsonObject? = null, retry: Boolean = false,
        source: ApiSource? = null, trace: CapacityTrace? = null, eligible: (() -> Boolean)? = null,
        onSend: (() -> Unit)? = null): JsonElement {
        val meter = ApiDiagnostics.meter
        val tag = meter?.let { apiTag(false, path, source, retry) }
        if (tag != null && !retry) meter.start(tag, true)
        val alias = currentCoroutineContext()[Matching]?.symbol
        val emergency = currentCoroutineContext()[FlattenExecution]?.takeIf {
            it.broker === this && it.validate != null && (path == "order/liquidateposition" || path == "order/cancelorder")
        }
        val fee = currentCoroutineContext()[FeeBatch]
        val balance = currentCoroutineContext()[BalanceRead]
        val feeRead = path.startsWith("fillFee/deps?") || path.startsWith("fillFee/items?")
        val optional = source == ApiSource.RISK_CONFIG || balance?.source == ApiSource.ACCOUNT_EVENT || feeRead || (source == ApiSource.TRADE_HISTORY &&
            (path.startsWith("order/items?") || path.startsWith("fill/items?")))
        val budgetContext = currentCoroutineContext()[BudgetContext]
        val route = safeRoute(path)
        val trade = if (onSend != null && path != "order/dryrun")
            checkNotNull(currentCoroutineContext()[TradeQueueStamp]) else null
        suspend fun verifyReadLocked() {
            if (eligible != null && !eligible()) {
                if (tag != null) meter.queued(tag)
                throw TradovateRemoteException(NOT_SENT, if (currentCoroutineContext()[ReviewedCapacity] != null &&
                    path in setOf("order/placeorder", "order/placeoso")) "数量确认已失效，指令未发送，请重新确认" else "读取上下文已变化")
            }
        }
        var dispatched = false
        var sequence: Long? = null
        return try {
            val epoch = apiBudget.checkRoute(route, trade)
            fun lowPriority() = feeRead || source == ApiSource.TRADE_HISTORY ||
                budgetContext?.work?.invoke()?.let { it != BudgetWork.REQUIRED } == true
            restQueue.request({
                (alias == null || isFocused(alias)) && (apiBudget.pressure == ApiPressure.NORMAL || !lowPriority())
            }, urgent = trade != null || emergency != null, background = optional || lowPriority() || path == "order/dryrun",
                metadata = route in marketMetadataRoutes, beforeStart = {
                if (eligible != null) lock.withLock { verifyReadLocked() }
                if (fee != null && !lock.withLock {
                    currentBatch(fee).also { valid -> if (valid) { feeFlight = fee; feeStatus() } }
                }) {
                    if (tag != null) meter.queued(tag)
                    throw TradovateRemoteException(NOT_SENT, "成交历史已更新")
                }
                if (balance != null && !lock.withLock { readyBalance(balance) }) {
                    if (tag != null) meter.queued(tag)
                    throw TradovateRemoteException(NOT_SENT, "账户余额读取已失效")
                }
                apiBudget.checkRoute(route, trade)
                if (emergency != null && !lock.withLock { emergency.authorized() && emergency.validate?.invoke() == true })
                    throw TradovateRemoteException(NOT_SENT, "账户或持仓已变化，未发送指令")
            }) {
                if (balance != null) lock.withLock {
                    if (!readyBalance(balance)) {
                        if (tag != null) meter.queued(tag)
                        throw TradovateRemoteException(NOT_SENT, "账户余额读取已失效")
                    }
                    sequence = apiBudget.admit(false, route, BudgetWork.REQUIRED, isRisk = source == ApiSource.RISK, queuedEpoch = epoch)
                    balance.serial = ++balance.version.latest
                    balance.version.sending++
                    if (balance.version.independent) {
                        balanceCount(BalanceMetric.IndependentVersionReads, balance.source)
                        balance.version.independent = false
                    }
                    if (balance.shared) balanceCount(BalanceMetric.SharedInFlight, balance.source)
                    balanceInFlight++
                    balanceCount(BalanceMetric.Sent, balance.source)
                    balanceStatus()
                }
                if (balance == null) {
                    // Order the short locks account -> budget only. No account mutex during I/O.
                    // A queued proof or emergency order must still be valid at admission.
                    sequence = if (trade != null || eligible != null || emergency != null) lock.withLock {
                        verifyReadLocked()
                        if (emergency != null && !(emergency.authorized() && emergency.validate?.invoke() == true))
                            throw TradovateRemoteException(NOT_SENT, "账户或持仓已变化，未发送指令")
                        currentCoroutineContext().ensureActive()
                        apiBudget.admit(false, route, budgetContext?.work?.invoke() ?: BudgetWork.REQUIRED,
                            emergency != null, queuedEpoch = epoch, trade = trade)?.also {
                            // Register only admitted writes, under the same account lock as WS reconciliation.
                            if (trade != null) onSend?.invoke()
                        }
                    } else {
                        val work = when {
                            feeRead -> BudgetWork.FEE
                            source == ApiSource.TRADE_HISTORY -> BudgetWork.HISTORY_DETAILS
                            else -> budgetContext?.work?.invoke() ?: BudgetWork.REQUIRED
                        }
                        apiBudget.admit(false, route, work, queuedEpoch = epoch)
                    }
                    if (sequence == null) {
                        lock.withLock {
                            if (feeRead) deferredFees = true
                            else if (path != "order/dryrun") deferredEntities = true
                        }
                        throw TradovateRemoteException(NOT_SENT, "后台请求已暂停")
                    }
                }
                dispatched = true
                if (trade == null) onSend?.invoke()
                if (trace != null) trace.sent++
                if (fee != null) feeCount(if (fee.endpoint == FeeEndpoint.ITEMS) FeeMetric.BatchRequests else FeeMetric.SingleRequests)
                wire.dispatchRest(credentials.hosts, credentials.accessToken, method, path, body,
                    meter, tag ?: if (ApiRequestLog.enabled) apiTag(false, path, source, retry) else null,
                    diagnosticIdentity, apiBudget, sequence)
            }
        } catch (cancel: CancellationException) {
            if (!dispatched && tag != null) meter.queued(tag)
            throw cancel
        } finally {
            if (dispatched && budgetStore != null && apiBudget.needsCheckpoint)
                scope.launch { apiBudget.save(budgetStore, force = true, protectionOnly = true) }
        }
    }

    // The owner and account socket are scoped to this broker. Full synchronization retires all versions.
    private val capacityRevisions = mutableMapOf<Long, Long>()
    private var capacitySerial = 0L
    private val capacityFlights = mutableMapOf<CapacityContext, CapacityFlight<OrderCapacity>>()
    private val singleFlights = mutableMapOf<CapacityContext, CapacityFlight<QuantityCheckResult>>()
    private data class SingleEvidence(val result: QuantityCheckResult, val at: Long, val route: Any?)
    private val singleEvidence = MutableStateFlow<Map<Pair<Long, OrderRequest>, SingleEvidence>>(emptyMap())
    private data class FirstUse(val owner: RuleOwner, val contract: Long)
    // Session scoped. Full resync, a new price, a different window and a new rule version
    // must not start another search. A new login has its own broker.
    private val attempted = mutableSetOf<FirstUse>()
    // Owned by this authorized broker, accessed only under lock. No global symbol/result cache.
    private val firstAccountSearch = mutableSetOf<RuleOwner>()
    private val quotaProfiles = mutableMapOf<RuleOwner,QuotaProfile>()
    private val defaultQuotaProfile = QuotaProfile()
    private class UsageCache(val signal: Long, val revision: Long, val usage: AccountUsage?)
    private val quotaUsage = mutableMapOf<Long,UsageCache>()

    /**
     * Session-scoped display settings for a documented special account. A ratio is
     * (numerator, denominator) in base contracts. An empty call clears the override.
     * Native constraints and actual order validation are never replaced.
     */
    suspend fun configureQuotaReference(accountId: String, maximum: Long? = null,
        weights: Map<String,Pair<Long,Long>> = emptyMap()) {
        val id = accountId.toLong()
        require(maximum == null || maximum in 0..Int.MAX_VALUE.toLong())
        val values = weights.mapValues { (code,ratio) ->
            require(code in quotaProducts && ratio.first > 0 && ratio.second > 0)
            QuotaUnits.of(ratio.first,ratio.second)
        }
        lock.withLock {
            require(authorizedForCapacity(id))
            if (maximum == null && values.isEmpty()) quotaProfiles.remove(owner(id))
            else quotaProfiles[owner(id)] = QuotaProfile(maximum,values)
            capacityChanged()
        }
    }

    // Project only into the ticket's read-only reference flow. The proof and check paths
    // require their original exact order, account version, financial state and expiry.
    private fun accountReference(config: RiskConfiguration, rules: List<PositionRule>, contract: Long,
        product: Long, order: OrderRequest, snapshot: AccountSnapshot?, usable: Boolean,
        local: CapacityReference): CapacityReference {
        val id = config.owner.account
        val profile = quotaProfiles[config.owner] ?: defaultQuotaProfile
        val official = config.overall()
        val manual = profile.maximum?.takeIf { config.state in setOf(RuleState.EMPTY,RuleState.DENIED) }
        val limit = official ?: manual
        if (limit == null && !local.explicitDenial) return local
        fun waiting() = CapacityReference("UNVERIFIED","账户额度待核实 · 请手动校验")
        if (config.historical || !usable || snapshot == null || !snapshot.holdingsComplete ||
            !exposureChanges.accountSettled(id,snapshot.orders)) return if (limit == null) local else waiting()
        if (snapshot.positions.any { it.symbol == order.symbol && it.side != order.side })
            return CapacityReference("REDUCTION","减仓或反手请单独确认，不套用开仓额度")
        val current = book.quotaProduct(contract,contractSpecs[contract]) ?: return if (limit == null) local else waiting()
        val weight = profile.weight(current)
        if (limit == null) {
            // A flat-account observation may reflect margin, price or a product limit.
            // Show only its historical equivalent, never a new available balance or a maximum.
            if (config.state != RuleState.DENIED || snapshot.positions.isNotEmpty() || snapshot.orders.isNotEmpty()) return local
            val record = evidence.value.values.filter { it.context.owner == config.owner && it.fallback &&
                it.outcome == CapacityOutcome.CONFIRMED && it.context.input.kind == OrderKind.MARKET }
                .maxByOrNull { it.at } ?: return local
            val c = record.context
            if (!currentCapacity(c) || c.funds != funds(id) || c.funds.take(3).any { it == null }) return local
            val from = book.quotaProduct(c.contractId,contractSpecs[c.contractId]) ?: return local
            val lots = record.result.maximumLotsHundredths ?: return local
            val estimate = (profile.weight(from) * (lots/100)).contracts(weight)
            return local.copy(message="历史空仓试算折合约 ${estimate}张 · 当前上限未知")
        }
        val cap = config.openingCap(rules,contract,product,weight) ?: return local.copy(explicitDenial = false)
        val specific = rules.filter { it.totalBy == "Contract" }
        val native = if (specific.isEmpty()) Long.MAX_VALUE else
            ruleSpace(config,specific,contract,order,snapshot,true,book).remainingNative ?: return local
        val signal = capacityChanges.value
        val cached = quotaUsage[id]
        val usage = if (cached != null && cached.signal == signal && cached.revision == book.revision) cached.usage
            else accountUsage(id,snapshot,book) { cid ->
                book.quotaProduct(cid,contractSpecs[cid])?.let(profile::weight)
            }.also { quotaUsage[id] = UsageCache(signal,book.revision,it) }
        if (usage == null) return waiting()
        val left = usage.available(QuotaUnits.of(limit))
        val quantity = minOf(left.contracts(weight),cap,native,Int.MAX_VALUE.toLong())
        val source = when {
            official == null -> "自定义参考"
            rules.any { it.fungibleExposedLimit != null } -> "账户共享额度"
            else -> "假设共享，规则原值"
        }
        return CapacityReference("POOL_REFERENCE",
            "$source $limit · 持仓 ${usage.held} · 挂单 ${usage.working} · 余 $left · 折算参考 ${quantity}张（非可下单上限）",
            quantity)
    }

    private val capacityChanges = MutableStateFlow(0L)
    private fun capacityChanged() { capacityChanges.update { it + 1 } }
    private val fundedNext = fundedNextStore?.takeIf { credentials.environment == TradovateEnvironment.DEMO }
        ?.let { FundedNextLimits(scope, lock, it, ::capacityChanged) }
    private val exposureChanges = ExposureChanges()
    private val capacityHints = CapacityHints()
    private val evidence = MutableStateFlow<Map<Pair<Long, OrderRequest>, CapacityEvidence>>(emptyMap())
    private fun owner(id: Long) = RuleOwner(credentials.environment, credentials.hosts.api, credentials.userId, id)
    private fun authorizedForCapacity(id: Long) = !stopped && connected && !synchronizing && eligibleBalance(id) &&
        credentials.expiresAtMs?.let { it <= now() } != true &&
        book.item("account",id)?.let { it.bool("readonly") != true && it.bool("restricted") != true && it.bool("futuresDisabled") != true } == true

    private val riskReader = RiskReader(scope, lock, now, ::authorizedForCapacity, ::owner, ::capacityChanged) { path, current ->
        rest("GET", path, source = ApiSource.RISK_CONFIG, eligible = current)
    }

    internal suspend fun riskConfiguration(id: Long) = lock.withLock { riskReader.snapshot(id) }
    internal suspend fun previousRiskConfiguration(id: Long) = lock.withLock { riskReader.historical(id) }
    internal suspend fun capacityEvidence(id: Long, request: OrderRequest) = lock.withLock {
        evidence.value[id to request.capacityInput()]?.takeIf { currentCapacity(it.context) }
    }

    private fun clearEvidence(id: Long) {
        capacityChanged()
        if (singleEvidence.value.keys.any { it.first == id }) singleEvidence.value = singleEvidence.value.filterKeys { it.first != id }
        if (evidence.value.keys.any { it.first == id }) evidence.value = evidence.value.filterKeys { it.first != id }
    }

    private fun retireCapacity(id: Long?) {
        if (id == null) {
            capacityHints.clear()
            quotaUsage.clear()
            capacityRevisions.clear()
            singleEvidence.value = emptyMap()
            capacityChanged()
            evidence.value = emptyMap()
        } else if (id in authorizedAccounts) {
            capacityRevisions[id] = ++capacitySerial
            clearEvidence(id)
        }
    }

    private fun riskChanged(type: String?, old: JsonObject?, next: JsonObject?, id: Long?) {
        if (type == "account" && old != next && id != null) {
            retireCapacity(id)
            val newPlan = fundedNext != null && fundedNext.verified != false && accountIdentity(old, null) != accountIdentity(next, null)
            if (newPlan) {
                fundedNext.invalidate(id)
                bindFundedNext(id)
            }
            if (!authorizedForCapacity(id)) quotaProfiles.remove(owner(id))
            if (newPlan || listOf("closed","readonly","restricted","futuresDisabled","userId").any { old?.get(it) != next?.get(it) } ||
                (old == null) != (next == null)) riskReader.invalidate(id, authorizationChanged = true)
        }
        if (type == LIMITS || type == PARAMETERS) {
            if (old != null && old == next) return
            val subjects = listOfNotNull(old, next).map {
                if (type == LIMITS) it.long("accountId") else riskReader.ownerOf(it.long("userAccountPositionLimitId"))
            }.toMutableSet()
            val cachedOwner = if (type == LIMITS) riskReader.ownerOf(id) else riskReader.parameterOwner(id)
            if (cachedOwner != null) subjects.add(cachedOwner)
            if (subjects.isEmpty() || null in subjects) {
                authorizedAccounts.forEach { retireCapacity(it); fundedNext?.invalidate(it) }
                riskReader.invalidate(null)
            } else subjects.filterNotNull().forEach { retireCapacity(it); fundedNext?.invalidate(it); riskReader.invalidate(it) }
        }
        if (type in DRAWDOWN_ENTITY_TYPES && old != next) {
            if (id != null) retireCapacity(id)
            if (type == "accountRiskStatus" && old?.get("riskCategoryId") != next?.get("riskCategoryId")) {
                if (id != null) {
                    fundedNext?.invalidate(id)
                    bindFundedNext(id)
                }
                riskReader.invalidate(id)
            }
        }
        if (old == next || type !in setOf("order","orderVersion","position","fill","cashBalance")) return
        // An early sync may predate the optional organization lookup. A rejection in the
        // ordinary order stream must still retire stale local data even without report access.
        if (fundedNext != null && type == "order" && next?.str("ordStatus") == "Rejected" &&
            old?.str("ordStatus") != "Rejected") next.long("accountId")?.let(fundedNext::invalidate)
        val ids = listOfNotNull(old, next).map {
            it.long("accountId") ?: it.long("orderId")?.let { order -> book.item("order",order)?.long("accountId") }
        }
        if (ids.any { it == null }) authorizedAccounts.forEach { retireCapacity(it) }
        else ids.filterNotNull().distinct().forEach { retireCapacity(it) }
    }

    private fun bindFundedNext(id: Long) {
        if (fundedNext?.verified == true && authorizedForCapacity(id)) fundedNext.bind(owner(id),
            accountIdentity(book.item("account", id), book.item("accountRiskStatus", id)))
    }

    private fun fundedNextRejection(event: JsonObject) {
        if (fundedNext == null || fundedNext.verified == false) return
        val report = event["entity"] as? JsonObject ?: return
        if (!positionRefusal(report.str("rejectReason")) && report.str("rejectReason") != "MaxOrderQtyLimitReached") return
        val id = report.long("accountId") ?: report.long("orderId")?.let { book.item("order", it)?.long("accountId") }
        if (id == null) authorizedAccounts.forEach { fundedNext.invalidate(it); retireCapacity(it) }
        else if (id in authorizedAccounts) { fundedNext.invalidate(id); retireCapacity(id) }
    }

    // Pending orders already hold the manual trading barrier until WS reconciliation. Do
    // not show free capacity during that interval or deduct a reservation a second time.
    private fun settledFundedNext(id: Long): AccountSnapshot? {
        if (!market.value.tradingReady || queuedWrite != null || awaiting.isNotEmpty() ||
            unknownCommands.isNotEmpty() || id.toString() in incompleteAccounts) return null
        return accountFlows[id.toString()]?.value?.takeIf {
            it.holdingsComplete && exposureChanges.accountSettled(id, it.orders)
        }
    }

    private fun flatFundedNext(c: CapacityContext): FundedNextLimits.Slot? {
        val id = c.owner.account
        val slot = fundedNext?.slot(id)?.takeUnless { it.loading } ?: return null
        val snapshot = settledFundedNext(id) ?: return null
        val config = riskReader.snapshot(id) ?: return null
        if (!FundedNextRules.usable(config)) return null
        if (FundedNextRules.groupFor(c.contractId, book, contractSpecs) == null) return null
        return slot.takeIf { FundedNextRules.flat(id, snapshot, book) }
    }

    // No synthetic OrderCapacity, timestamp or reviewed permission can come from disk.
    private fun fundedNextReference(config: RiskConfiguration, contract: Long, product: Long,
        order: OrderRequest): CapacityReference? {
        val limits = fundedNext ?: return null
        fun waiting() = CapacityReference("FUNDEDNEXT_PENDING", "FundedNext · 额度等待账户同步")
        if (limits.verified == null) return CapacityReference("FUNDEDNEXT_PENDING", "正在核对账户组织")
        if (limits.verified != true) return null
        val id = config.owner.account
        val slot = limits.slot(id)
        if (slot == null || slot.loading || config.state == RuleState.LOADING) return waiting()
        val snapshot = settledFundedNext(id) ?: return waiting()
        if (snapshot.positions.any { it.symbol == order.symbol && it.side != order.side })
            return CapacityReference("FUNDEDNEXT_PENDING", "减仓或反手请单独确认，不套用开仓额度")
        val root = book.quotaProduct(contract, contractSpecs[contract])?.code ?: return null
        val group = FundedNextRules.group(root) ?: return null
        if (root !in slot.values && group !in slot.values) return null
        val quantity = slot.projection(capacityChanges.value, book.revision, contract, order.side) {
            FundedNextRules.room(config, contract, product, order, snapshot, book, contractSpecs, slot.values)
        } ?: return CapacityReference("FUNDEDNEXT_PENDING", "FundedNext · 当前持仓或规则无法换算，请手动校验")
        val warning = if (slot.writeFailed) " · 未写入硬盘" else ""
        return CapacityReference("FUNDEDNEXT_LOCAL", "FundedNext · 本地额度仅供参考$warning", quantity)
    }

    private fun invalidateIfExceeded(c: CapacityContext, rejected: Long) {
        val config = riskReader.snapshot(c.owner.account) ?: return
        val product = productOf(c.contractId) ?: return
        val room = fundedNextReference(config, c.contractId, product, c.input)?.remainingNative ?: return
        if (rejected in 1..room) fundedNext?.invalidate(c.owner.account)
    }

    private fun skipFundedNextSearch(c: CapacityContext): Boolean {
        if (fundedNext == null || fundedNext.verified == false) return false
        val config = riskReader.snapshot(c.owner.account) ?: return true
        val product = productOf(c.contractId) ?: return true
        return fundedNextReference(config, c.contractId, product, c.input) != null
    }

    private fun productOf(contract: Long) = book.item("contract",contract)?.long("contractMaturityId")
        ?.let { book.item("contractMaturity",it)?.long("productId") }

    private fun funds(id: Long): List<Long?> {
        val f = financials[id]?.values
        return listOf(f?.moneyValue("totalCashValue") ?: latestUsdCashBalance(id)?.moneyValue("amount"),
            f?.moneyValue("netLiq"), f?.moneyValue("initialMargin"), f?.moneyValue("totalPnL"))
    }

    private fun capacityReady(id: Long, copying: Boolean) =
        if (copying) copyReady(id.toString()) else market.value.tradingReady

    private fun currentCapacity(c: CapacityContext, placing: Boolean = false, copying: Boolean = false): Boolean {
        val id = c.owner.account
        if (!authorizedForCapacity(id) || (!placing && !capacityReady(id, copying)) || id.toString() in incompleteAccounts ||
            owner(id) != c.owner || financialGeneration != c.generation || capacityRevisions[id] != c.revision ||
            riskReader.version(id) != c.ruleVersion || contractSpecs[c.contractId]?.symbol != c.input.symbol ||
            capacityBasis(id) != c.basis || c.input.sourceSymbol?.let { continuousRoutes[it] } !== c.route) return false
        // A new field can arrive with the first balance snapshot after a push. Never ignore a changed known value.
        if (c.funds.zip(funds(id)).any { (old, fresh) -> old != null && old != fresh }) return false
        return try { validateContinuous(c.input); true } catch (_: IllegalArgumentException) { false }
    }

    private fun confirmed(id: Long, request: OrderRequest, result: OrderCapacity): Boolean {
        val record = evidence.value[id to request.capacityInput()] ?: return false
        if (stopped || !market.value.tradingReady || record.result !== result || !record.fresh(now()) ||
            credentials.expiresAtMs?.let { it <= now() } == true) return false
        val alias = request.sourceSymbol ?: return true
        val route = record.context.route as? ContinuousRoute ?: return false
        // The UI reads published data only. The actual order path repeats its complete route/quote checks.
        return continuousRoutes[alias] === route && now() < route.validUntil &&
            catalog.value.instruments.any { it.symbol == alias && it.tradeSymbol == request.symbol }
    }

    // Under the broker lock. The original timestamp and result identity never change on a cache hit.
    private fun matchingMaximum(c: CapacityContext, copying: Boolean = false): CapacityEvidence? {
        val prior = evidence.value[c.owner.account to c.input] ?: return null
        if (prior.context != c || prior.context.route !== c.route || now() < prior.at ||
            (prior.outcome != CapacityOutcome.CONFIRMED && prior.outcome != CapacityOutcome.REJECTED) ||
            "order/dryrun" in apiUsage.value.routeWaitMs || !currentCapacity(prior.context, copying = copying)) return null
        return prior
    }

    private suspend fun requestCapacity(id: Long, request: OrderRequest, hint: Long?, automatic: Boolean = false, deniedOnly: Boolean = false): OrderCapacity? {
        if (automatic && (apiBudget.paused() || !apiBudget.permits(BudgetWork.AUTO_SEARCH))) {
            apiBudget.defer()
            return null
        }
        val input = request.capacityInput()
        // The asynchronous search runs in broker scope. Retain the initiating
        // command's account gate, and validate each waiter with its own origin.
        val copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null
        val flight = lock.withLock {
            val c = try { capacityContext(id, input, copying) }
            catch (e: IllegalArgumentException) {
                if (automatic) return null
                traceFor(id, input)
                return OrderCapacity(message = e.message)
            }
            val existing = capacityFlights[c]?.takeIf { it.usable(c) }
            if (automatic && !copying && existing == null && skipFundedNextSearch(c)) return null
            val key = FirstUse(c.owner, c.contractId)
            if (automatic && (accountFlows[id.toString()]?.value?.positions?.any {
                    it.symbol == input.symbol && it.side != input.side && it.lotsHundredths > 0
                } != false)) return null
            if (deniedOnly && (!riskReader.explicitlyDenied(id, c.contractId, productOf(c.contractId)) ||
                    (existing == null && (key in attempted || c.owner in firstAccountSearch ||
                        quotaProfiles[c.owner]?.maximum != null && riskReader.snapshot(id)?.state == RuleState.DENIED)))) return null
            // Reuse only an automatic, exact, still-live positive result. A manual
            // refresh, an explicit single check and every final write still revalidate.
            if (automatic && !deniedOnly && existing == null) {
                val prior = matchingMaximum(c, copying)
                if (prior != null && prior.outcome == CapacityOutcome.CONFIRMED && prior.fresh(now())) return prior.result
            }
            // The first-denial fallback is once per login, independent of ticket edits. Concurrent identical
            // tickets may still join their exact flight. Never share a proof by this key.
            if (automatic || riskReader.explicitlyDenied(id,c.contractId,productOf(c.contractId)))
                firstAccountSearch += c.owner
            attempted += key
            val trace = traceFor(id, input)
            if (existing != null) {
                if (!automatic) existing.automatic?.value = false
                existing.waiters++
                trace?.event(Measure.CAPACITY_SHARED)
                existing
            } else {
                evidence.value = evidence.value - (id to input)
                capacityChanged()
                val background = MutableStateFlow(automatic)
                CapacityFlight(c, scope.async(start = CoroutineStart.LAZY) {
                    val context = BudgetContext { if (background.value) BudgetWork.AUTO_SEARCH else BudgetWork.REQUIRED }
                    withContext(context) { observeCapacity(trace) { searchCapacity(c, hint, trace, copying) } }
                }, automatic = background).also { capacityFlights[c] = it }
            }
        }
        return awaitCapacity(flight, capacityFlights, copying, ::changedCapacity)
    }

    private fun traceFor(id: Long, input: OrderRequest) = ApiDiagnostics.meter?.let {
        val key = (diagnosticIdentity.hashCode().toLong() * 1000003 + id.toString().hashCode()) * 1000003 + input.hashCode()
        CapacityTrace(it, apiBudget.diagnosticOwner, key)
    }

    private fun capacityContext(id: Long, input: OrderRequest, copying: Boolean = false): CapacityContext {
        validateContinuous(input)
        require(capacityReady(id, copying) && authorizedForCapacity(id) && id.toString() !in incompleteAccounts) {
            "账户或行情尚未就绪，无法确认可下单数量"
        }
        val spec = requireNotNull(contractSpecs.entries.singleOrNull { it.value.symbol == input.symbol }) { "合约规格尚未加载" }
        require(input.kind == OrderKind.MARKET || input.entryPrice?.let { it > 0 && it % spec.value.tickSize == 0L } == true) {
            "请先输入有效的订单价格"
        }
        return CapacityContext(owner(id), financialGeneration, capacityRevisions.getOrPut(id) { ++capacitySerial },
            riskReader.version(id), spec.key, input, capacityBasis(id), funds(id), input.sourceSymbol?.let { continuousRoutes[it] })
    }

    private fun CapacityFlight<*>.usable(c: CapacityContext) =
        context.route === c.route && !task.isCompleted && !task.isCancelled

    private suspend fun <T> awaitCapacity(flight: CapacityFlight<T>, flights: MutableMap<CapacityContext, CapacityFlight<T>>,
        copying: Boolean = false, stale: () -> T): T {
        val context = flight.context
        try {
            val result = flight.task.await()
            return lock.withLock { if (currentCapacity(context, copying = copying)) result else stale() }
        } finally {
            withContext(NonCancellable) {
                val last = lock.withLock {
                    flight.waiters--
                    if (flight.waiters == 0 && flights[context] === flight) flights.remove(context)
                    flight.waiters == 0
                }
                if (last && !flight.task.isCompleted) flight.task.cancel()
            }
        }
    }

    private fun changedCapacity() = OrderCapacity(message = "账户状态已变化，请刷新数量上限")

    /** Both modes enter here only under capacityLock, with the same ledger and dispatch clock. */
    private suspend fun sendDryrun(c: CapacityContext, quantity: Long, trace: CapacityTrace?,
        activeRead: () -> Boolean, onDispatch: () -> Unit): JsonObject {
        restQueue.yieldBackground()
        val wait = apiBudget.dryDelay(trace)
        trace?.pacing = true
        delay(wait)
        trace?.pacing = false
        check(lock.withLock { activeRead() }) { "账户状态已变化" }
        currentCoroutineContext().ensureActive()
        if (currentCoroutineContext()[BudgetContext]?.work?.invoke() == BudgetWork.AUTO_SEARCH && !apiBudget.permits(BudgetWork.AUTO_SEARCH))
            throw TradovateRemoteException(NOT_SENT, "自动试算已暂停")
        apiBudget.reserve(trace)
        return rest("POST", "order/dryrun", capacityBody(c.owner.account, c.contractId, c.input, quantity), trace = trace,
            eligible = { activeRead() }, onSend = onDispatch).jsonObject
    }

    private suspend fun searchCapacity(c: CapacityContext, hint: Long?, trace: CapacityTrace?, copying: Boolean): OrderCapacity = capacityLock.withLock search@ {
        trace?.waitingForLock = false
        val id = c.owner.account
        // A cancelled last waiter removes this identity before cancelling its task.
        // A new group with equal input must not receive the old group's dispatch or commit.
        fun activeRead() = capacityFlights[c]?.context === c && currentCapacity(c, copying = copying)
        var original: FundedNextLimits.Slot? = null
        val (fallback, start) = lock.withLock {
            if (!activeRead()) return@search changedCapacity()
            // A second screen may have been queued for ES while the first was learning NQ.
            if (!copying && capacityFlights[c]?.automatic?.value == true && skipFundedNextSearch(c))
                return@search OrderCapacity(message = "可用本地额度，未重复试算")
            if (!copying) original = flatFundedNext(c)
            riskReader.refused(id, c.contractId, productOf(c.contractId)) to
                if (copying) null else capacityHints.start(c, accountFlows[id.toString()]?.value)
        }
        if (fallback) trace?.event(Measure.CONFIG_FALLBACK)
        var sent = 0
        var locked = false
        var boundary = 0L
        var reason: String? = null
        var clean = true
        trace?.begin()
        val result = try {
            discoverOrderCapacity(hint, trace, start) { quantity ->
                sendDryrun(c, quantity, trace, ::activeRead) { sent++ }.also {
                    reason = it.str("rejectReason")
                    locked = reason in blockedRejections
                    boundary = quantity
                    if (original != null && !it.flatRiskObservation()) clean = false
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            OrderCapacity(message = "数量试算超时，请刷新确认")
        }
        lock.withLock {
            if (!activeRead()) changedCapacity()
            else {
                val outcome = when {
                    sent == 0 -> CapacityOutcome.NOT_SENT
                    result.maximumLotsHundredths == null -> CapacityOutcome.UNKNOWN
                    locked -> CapacityOutcome.LOCKED
                    result.maximumLotsHundredths == 0L -> CapacityOutcome.REJECTED
                    else -> CapacityOutcome.CONFIRMED
                }
                val key = id to c.input
                val records = evidence.value.toMutableMap()
                if (records.size >= 128 && key !in records) records.remove(records.keys.first())
                records[key] = CapacityEvidence(c, now(), result, outcome, fallback, sent)
                if (!copying && outcome == CapacityOutcome.CONFIRMED) {
                    val maximum = checkNotNull(result.maximumLotsHundredths)
                    // An open-account search is valid only for its exact, short-lived review.
                    // Never retain a reduced result as a search hint or a flat baseline.
                    if (fundedNext == null || fundedNext.verified == false || original != null && clean)
                        capacityHints.remember(c, accountFlows[id.toString()]?.value, maximum)
                    val slot = original
                    if (slot != null && clean && boundary == maximum / 100 + 1 && positionRefusal(reason) &&
                        flatFundedNext(c) === slot) {
                        val root = book.quotaProduct(c.contractId, contractSpecs[c.contractId])?.code
                        if (root != null) fundedNext?.learn(id, slot, root, maximum / 100, reason)
                    }
                }
                // A tighter order-only boundary cannot become a shared position limit.
                // Remove contradictory *flat* observations, never save a held-account result.
                if (original != null && clean && (outcome == CapacityOutcome.REJECTED ||
                        outcome == CapacityOutcome.CONFIRMED && reason == "MaxOrderQtyLimitReached") &&
                    (positionRefusal(reason) || reason == "MaxOrderQtyLimitReached") &&
                    boundary == (result.maximumLotsHundredths ?: -100) / 100 + 1) {
                    invalidateIfExceeded(c, boundary)
                }
                evidence.value = records
                capacityChanged()
                result
            }
        }
    }

    private inner class TicketChecks(private val id: Long, private val readOnly: Boolean) : QuantityChecks {
        override fun reference(order: OrderRequest): Flow<CapacityReference> = flow {
            var declared: Triple<Long, Long, Long>? = null
            capacityChanges.collect { signal ->
                val value = lock.withLock {
                    if (readOnly || !authorizedForCapacity(id))
                        return@withLock CapacityReference("UNAVAILABLE", "账户未就绪或交易权限受限")
                    val contract = contractSpecs.entries.singleOrNull { it.value.symbol == order.symbol }?.key
                    val product = contract?.let(::productOf)
                    val config = riskReader.snapshot(id)
                    if (contract == null || product == null || config == null)
                        return@withLock CapacityReference("METADATA", "等待合约和账户资料")
                    if (contractSpecs[contract]?.let { it.minLotsHundredths == 100L && it.lotStepHundredths == 100L } != true ||
                        book.item("product", product)?.str("productType") != "Futures")
                        return@withLock CapacityReference("UNSUPPORTED", "交易单位尚未核实")
                    val route = order.sourceSymbol?.let { continuousRoutes[it] }
                    if (order.sourceSymbol != null && (route == null || route.spec.tradeSymbol != order.symbol || now() >= route.validUntil))
                        return@withLock CapacityReference("ROUTE", "合约映射待确认")
                    val key = Triple(contract, product, config.version)
                    if (key != declared) {
                        declared = key
                        riskReader.demand(id, contract, product)
                    }
                    fundedNextReference(config,contract,product,order)?.let { return@withLock it.copy(revision = signal) }
                    val snapshot = accountFlows[accountKey]?.value
                    val relevant = config.rules.filter { riskReader.relevant(it, contract, product) }
                    val canUse = market.value.tradingReady && accountKey !in incompleteAccounts &&
                        exposureChanges.settled(id, contract) && !exposureChanges.awaitingChange(
                            snapshot?.orders.orEmpty().filter { it.request.symbol == order.symbol })
                    val local = ruleSpace(config, relevant, contract, order, snapshot, canUse, book)
                    if (riskReader.paused() && (local.status == "LOADING" || local.explicitDenial))
                        CapacityReference("COOLDOWN", "配置读取暂停，稍后请手动确认", revision = signal)
                    else try {
                        val ref = accountReference(config,relevant,contract,product,order,snapshot,canUse,local)
                        if (fundedNext?.verified == true && ref.status !in setOf("LOADING","COOLDOWN","THROTTLED",
                                "PENALTY","CAPTCHA","LOCKED","UNAUTHORIZED","UNAVAILABLE"))
                            ref.copy(status = "FUNDEDNEXT_COLD", revision = signal)
                        else ref.copy(revision = signal)
                    } catch (_: IllegalArgumentException) {
                        CapacityReference("UNVERIFIED","额度换算超出范围，请手动校验",revision = signal)
                    }
                }
                emit(value)
            }
        }.distinctUntilChanged()

        private val accountKey = id.toString()

        override suspend fun firstDeniedCheck(order: OrderRequest, hint: Long?) =
            if (readOnly) null else requestCapacity(id, order, hint, automatic = true, deniedOnly = true)

        override suspend fun cachedMaximum(order: OrderRequest): OrderCapacity? = lock.withLock {
            if (readOnly || apiBudget.paused()) return@withLock null
            val input = order.capacityInput()
            if ((id to input) !in evidence.value) return@withLock null
            val c = try { capacityContext(id, input) } catch (_: IllegalArgumentException) { return@withLock null }
            if (capacityFlights[c]?.usable(c) == true) return@withLock null
            val prior = matchingMaximum(c) ?: return@withLock null
            if (fundedNext?.verified == true && !prior.fresh(now())) return@withLock null
            prior.result
        }

        override suspend fun preflight(order: OrderRequest, hint: Long?) =
            if (readOnly) null else requestCapacity(id, order, hint, automatic = true)

        override suspend fun check(check: QuantityCheck): QuantityCheckResult {
            val input = check.order
            if (readOnly) return notSent(input, "账户只读")
            return checkQuantity(id, input)
        }

        override fun remainingMs(order: OrderRequest, proof: OrderCapacity): Long {
            if (!confirmed(id, order, proof)) return 0
            val record = evidence.value[id to order.capacityInput()] ?: return 0
            return if (record.result === proof) remaining(record.at) else 0
        }

        override fun remainingMs(order: OrderRequest, result: QuantityCheckResult): Long {
            val record = singleEvidence.value[id to order] ?: return 0
            if (record.result !== result || !market.value.tradingReady || stopped ||
                credentials.expiresAtMs?.let { it <= now() } == true) return 0
            order.sourceSymbol?.let {
                val route = continuousRoutes[it] ?: return 0
                if (route !== record.route || route.spec.tradeSymbol != order.symbol || now() >= route.validUntil) return 0
            }
            return remaining(record.at)
        }
        private fun remaining(at: Long): Long = (now() - at).let { age ->
            if (age in 0 until CAPACITY_FRESH_MS) CAPACITY_FRESH_MS - age else 0L
        }
    }

    private fun notSent(input: OrderRequest, message: String) =
        QuantityCheckResult(QuantityDecision.NOT_SENT, input.lotsHundredths, message)

    private suspend fun checkQuantity(id: Long, input: OrderRequest): QuantityCheckResult {
        val flight = lock.withLock {
            val c = try { capacityContext(id, input) }
            catch (e: IllegalArgumentException) { return notSent(input, e.message ?: "订单参数无效") }
            val spec = contractSpecs.getValue(c.contractId)
            val qty = input.lotsHundredths
            if (qty !in spec.minLotsHundredths..spec.maxLotsHundredths || qty % 100 != 0L ||
                qty % spec.lotStepHundredths != 0L || (input.kind == OrderKind.MARKET && input.entryPrice != null))
                return notSent(input, "请检查数量、订单类型和价格")
            attempted += FirstUse(c.owner, c.contractId)
            val trace = traceFor(id, input)
            val old = singleFlights[c]
            if (old != null && old.usable(c)) {
                trace?.event(Measure.SINGLE_SHARED)
                old.waiters++
                old
            } else {
                singleEvidence.value = singleEvidence.value - (id to input)
                capacityChanged()
                CapacityFlight(c, scope.async(start = CoroutineStart.LAZY) {
                    observeCapacity(trace) { probeQuantity(c, trace) }
                }).also { singleFlights[c] = it }
            }
        }
        return awaitCapacity(flight, singleFlights) {
            QuantityCheckResult(QuantityDecision.UNKNOWN, input.lotsHundredths, "账户状态已变化，校验已失效")
        }
    }

    private suspend fun probeQuantity(c: CapacityContext, trace: CapacityTrace?): QuantityCheckResult = capacityLock.withLock {
        trace?.waitingForLock = false
        fun active() = singleFlights[c]?.context === c && currentCapacity(c)
        val input = c.input
        val qty = input.lotsHundredths
        if (!lock.withLock { active() }) return@withLock notSent(input, "账户状态已变化，未发送")
        trace?.event(Measure.SINGLE_CHECK)
        var sent = false
        var rejectedLimit = false
        fun failed(text: String) = if (!sent) notSent(input, text) else QuantityCheckResult(QuantityDecision.UNKNOWN, qty, text)
        val result = try {
            val reply = sendDryrun(c, qty / 100, trace, ::active) { sent = true }
            val reason = reply.str("rejectReason")
            rejectedLimit = positionRefusal(reason) || reason == "MaxOrderQtyLimitReached"
            when {
                !reply.str("errorText").isNullOrBlank() || "errorCode" in reply ||
                    reply.str("failureReason")?.let { it != "Success" } == true -> failed("券商未确认该数量")
                reason in blockedRejections -> QuantityCheckResult(QuantityDecision.LOCKED, qty, "账户或交易时段受限")
                quantityRefusal(reason) -> QuantityCheckResult(QuantityDecision.REJECTED, qty, "券商拒绝该数量")
                reason == "Success" || (reason == null && reply.hasRiskEvaluation()) ->
                    QuantityCheckResult(QuantityDecision.ACCEPTED, qty, "该入场数量试算通过，不代表最大值或实际成交")
                else -> failed("试算结果未知")
            }
        } catch (e: DryrunHourlyLimitReached) {
            notSent(input, dryrunHourlyLimitResult.message.orEmpty()).copy(quota = e.quota)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            failed("数量校验超时，结果未知")
        } catch (e: CancellationException) {
            throw e
        } catch (e: TradovateRemoteException) {
            failed(when (e.status) {
                429, 423 -> "券商返回 HTTP ${e.status}，请暂停请求"
                PENALTY_STATUS -> "数量校验受到时间惩罚，请稍后再试"
                else -> "暂时无法确认该数量"
            })
        } catch (_: Exception) { failed("暂时无法确认该数量") }
        lock.withLock {
            if (!active()) failed("账户状态已变化，校验已失效")
            else {
                if (result.decision == QuantityDecision.REJECTED && rejectedLimit && fundedNext?.verified == true) {
                    invalidateIfExceeded(c, qty / 100)
                }
                if (result.decision !in setOf(QuantityDecision.NOT_SENT, QuantityDecision.UNKNOWN)) {
                    val next = singleEvidence.value.toMutableMap()
                    if (next.size >= 128) next.remove(next.keys.first())
                    next[c.owner.account to input] = SingleEvidence(result, now(), c.route)
                    singleEvidence.value = next
                    capacityChanged()
                }
                result
            }
        }
    }

    /** Local observation only. Does not create a second quote subscription. */
    suspend fun copyQuoteReady(symbol: String): Boolean = lock.withLock {
        symbol in subscribedQuotes && fresh(quotes[symbol])
    }

    /** Copy only. The caller has already matched this protective leg to the position.
     * An absent row or a fill is never permission to remove another account's protection. */
    suspend fun copyProtectionCancelled(accountId: String, symbol: String, orderId: String): Boolean = lock.withLock {
        val id = orderId.toLongOrNull() ?: return@withLock false
        val row = book.item("order", id) ?: return@withLock false
        val contract = row.long("contractId") ?: return@withLock false
        row.long("accountId")?.toString() == accountId && contractSpecs[contract]?.symbol == symbol &&
            row.str("ordStatus") in setOf("Canceled", "Cancelled") && (row.long("cumQty") ?: 0L) == 0L &&
            book.list("fill").none { it.long("orderId") == id && it.bool("active") != false }
    }

    suspend fun orderCancellationConfirmed(accountId: String, symbol: String, orderId: String): Boolean = lock.withLock {
        val id = orderId.toLongOrNull() ?: return@withLock false
        val row = book.item("order", id) ?: return@withLock false
        val contract = row.long("contractId") ?: return@withLock false
        row.long("accountId")?.toString() == accountId && contractSpecs[contract]?.symbol == symbol &&
            row.str("ordStatus") in setOf("Canceled", "Cancelled")
    }

    /** A missing working row alone is not an acknowledgement of cancellation. */
    suspend fun copyTerminalLots(accountId: String, symbol: String, orderId: String): Long? = lock.withLock {
        if (!connected || synchronizing || stopped || connecting) return@withLock null
        val id = orderId.toLongOrNull() ?: return@withLock null
        val row = book.item("order", id) ?: return@withLock null
        val contract = row.long("contractId") ?: return@withLock null
        if (row.long("accountId")?.toString() != accountId || contractSpecs[contract]?.symbol != symbol ||
            row.str("ordStatus") !in setOf("Canceled", "Cancelled", "Rejected", "Expired", "Filled", "Completed"))
            return@withLock null
        val qty = book.orderVersion(id)?.long("orderQty")?.takeIf { it > 0L } ?: return@withLock null
        var actual = 0L
        for (fill in book.list("fill")) {
            if (fill.long("orderId") != id || fill.bool("active") == false) continue
            if (fill.long("contractId") != contract || fill.long("accountId")?.toString()?.let { it != accountId } == true ||
                fill.str("action")?.let { it != row.str("action") } == true) return@withLock null
            val lots = fill.long("qty") ?: return@withLock null
            if (lots <= 0L || lots > qty - actual) return@withLock null
            actual += lots
        }
        // A missing cumulative field on a cancellation can precede a late fill.
        // Do not infer zero from the disappearance of a working order.
        if (row["cumQty"] != null && row["cumQty"] != JsonNull && row.long("cumQty") != actual)
            return@withLock null
        if (copyCancels != null && row.str("ordStatus") in setOf("Canceled", "Cancelled")) {
            if (!exposureChanges.settled(accountId.toLong(), contract) || !copyCancels.confirms(row, actual))
                return@withLock null
        } else if ((row.long("cumQty") ?: qty) != actual) return@withLock null
        if (actual > Long.MAX_VALUE / 100 ||
            (actual < qty && row.str("ordStatus") in setOf("Completed", "Filled"))) return@withLock null
        actual * 100L
    }

    override fun openSession(accountId: String): AccountSession {
        val info = accounts.firstOrNull { it.id == accountId } ?: error("当前授权中没有该账户")
        val flow = accountFlows.getValue(accountId)
        return object : AccountSession {
            override val account = info
            override val quantityChecks = TicketChecks(accountId.toLong(), info.readOnly)
            override val state: StateFlow<AccountSnapshot> = flow.asStateFlow()
            override fun preview(request: OrderRequest) = estimate(accountId, request)
            override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity =
                if (account.readOnly) OrderCapacity(message = "当前账户只读") else checkNotNull(requestCapacity(accountId.toLong(), request, lastKnown))
            override fun capacityCurrent(request: OrderRequest, result: OrderCapacity) = confirmed(accountId.toLong(), request, result)
            override fun previewOrderModification(orderId: String, entryPrice: Long): OrderPreview {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: return OrderPreview(null, errors = listOf("挂单已结束或不属于当前账户"))
                if (order.role != OrderRole.ENTRY || !order.editable) return OrderPreview(null, errors = listOf("该单不是可编辑入场单；保护单请使用仓位止损/止盈入口，关联待确认的订单不可改价"))
                return estimate(accountId, order.request.copy(entryPrice = entryPrice), modifying = true)
            }
            override fun previewOrderProtection(orderId: String, stopLoss: Long?, takeProfit: Long?): OrderPreview {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: return OrderPreview(null, errors = listOf("挂单已结束或不属于当前账户"))
                if (order.role != OrderRole.ENTRY || !order.editable || !order.protectionEditable) return OrderPreview(null, errors = listOf(PENDING_BRACKETS_LOCKED))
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
                    val spec = instruments.first { it.symbol == order.request.symbol }
                    val entrySize = if (order.editableEntrySize) lotsHundredths / 100 else null
                    val raw = lock.withLock {
                        val row = book.item("order", orderId.toLong())
                        if (entrySize != null) require(row?.long("accountId")?.toString() == accountId &&
                            (row.long("cumQty") ?: 0) == 0L &&
                            book.orderVersion(orderId.toLong())?.long("orderQty") == order.request.lotsHundredths / 100 &&
                            book.list("fill").none { it.long("orderId")?.toString() == orderId && it.bool("active") != false }
                        ) { "挂单已变化，请重新选择" }
                        row
                    }
                    require(raw?.str("ordStatus") == "Working") { "订单正在处理，暂不可修改" }
                    val limit = order.request.kind == OrderKind.LIMIT
                    sendWrite(accountId, requestId, "modify", orderId.toLong(), "order/modifyorder", buildJsonObject {
                        put("orderId", orderId.toLong()); put("orderQty", lotsHundredths / 100); put("orderType", if (limit) "Limit" else "Stop")
                        put(if (limit) "price" else "stopPrice", jsonNumber(price, spec.priceDecimals)); put("clOrdId", tag(requestId)); put("isAutomated", false)
                    }, entrySize = entrySize)
                }
            override suspend fun placeOrder(requestId: String, request: OrderRequest) = command(accountId, requestId, "place:$request") {
                currentCoroutineContext()[ReviewedCapacity]?.let { reviewed ->
                    require(request.capacityInput() == reviewed.order.capacityInput() &&
                        request.lotsHundredths in 1..reviewed.order.lotsHundredths &&
                        confirmed(accountId.toLong(), request, reviewed.proof)) { "请重新确认可下单数量" }
                }
                val hasProtection = request.stopLoss != null || request.takeProfit != null
                val route = if (hasProtection) "order/placeoso" else "order/placeorder"
                // Do not start a continuous-contract lookup on behalf of a stale command.
                request.sourceSymbol?.takeUnless(::usesContinuousPriceMatching)?.let {
                    blockedWrite(route)?.let { refusal -> return@command refusal }
                    refreshContinuous(it)
                }
                val estimate = estimate(accountId, request, copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val spec = instruments.first { it.symbol == request.symbol }
                val existingNet = lock.withLock { book.list("position").any { p -> p.long("accountId")?.toString() == accountId &&
                    contractSpecs[p.long("contractId")]?.symbol == request.symbol && (p.long("netPos") ?: 0) != 0L } }
                require(!hasProtection || !existingNet) { "已有净仓时不能再添加括号单，请先在官网核对保护关系" }
                val body = orderBody(accountId, requestId, request, spec)
                sendWrite(accountId, requestId, "place", null, route, body)
            }
            override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = command(accountId, requestId, "modify:$orderId:$expectedVersion:$entryPrice") {
                val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已成交、撤销或不属于当前账户")
                require(order.version == expectedVersion) { "挂单版本已变化，请重新选择" }
                require(order.role == OrderRole.ENTRY && order.editable) { "保护单或关联待确认订单不能按入场单改价" }
                val request = order.request.copy(entryPrice = entryPrice)
                val estimate = estimate(accountId, request, modifying = true)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val spec = instruments.first { it.symbol == request.symbol }
                val raw = lock.withLock { book.item("order", orderId.toLong()) }
                require(raw?.str("ordStatus") in setOf("Working", "Suspended")) { "挂单正在处理，暂不可修改" }
                sendWrite(accountId, requestId, "modify", orderId.toLong(), "order/modifyorder", buildJsonObject {
                    put("orderId", orderId.toLong()); put("orderQty", request.lotsHundredths / 100)
                    put("orderType", if (request.kind == OrderKind.LIMIT) "Limit" else "Stop")
                    put(if (request.kind == OrderKind.LIMIT) "price" else "stopPrice", jsonNumber(entryPrice, spec.priceDecimals))
                    put("clOrdId", tag(requestId)); put("isAutomated", false)
                })
            }
            override suspend fun modifyOrderProtection(requestId: String, orderId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) =
                command(accountId, requestId, "protect-order:$orderId:$expectedVersion:$stopLoss:$takeProfit") {
                    val order = state.value.orders.firstOrNull { it.id == orderId } ?: errorArgument("挂单已成交、撤销或不属于当前账户")
                    require(order.version == expectedVersion) { "挂单版本已变化，请重新选择" }
                    require(order.role == OrderRole.ENTRY && order.editable && order.protectionEditable) { PENDING_BRACKETS_LOCKED }
                    val changes = listOf(order.request.stopLoss != stopLoss, order.request.takeProfit != takeProfit).count { it }
                    require(changes == 1) { "每次只能修改一条保护线，服务器不支持将两次修改作为一个操作执行" }
                    val stop = order.request.stopLoss != stopLoss
                    val price = if (stop) stopLoss else takeProfit
                    require(price != null && (if (stop) order.request.stopLoss else order.request.takeProfit) != null) { "这里只能修改已有止损/止盈，添加或删除保护请到官网操作" }
                    val estimate = estimate(accountId, order.request.copy(stopLoss = stopLoss, takeProfit = takeProfit), modifying = true)
                    require(estimate.valid) { estimate.errors.joinToString("；") }
                    val spec = instruments.first { it.symbol == order.request.symbol }
                    val binding = lock.withLock {
                        val classifier = ProtectionClassifier(book, accountId.toLong())
                        require(classifier.pendingBracketsEditable(orderId.toLong())) { PENDING_BRACKETS_LOCKED }
                        val id = requireNotNull(classifier.children(orderId.toLong(), if (stop) OrderRole.STOP_LOSS else OrderRole.TAKE_PROFIT).singleOrNull()) { "没有唯一可修改的保护订单" }
                        require(id.toString() == if (stop) order.stopLossOrderId else order.takeProfitOrderId) { "保护订单已被替换" }
                        id to requireNotNull(book.orderVersion(id)?.long("orderQty"))
                    }
                    sendWrite(accountId, requestId, "modify", binding.first, "order/modifyorder", buildJsonObject {
                        put("orderId", binding.first); put("orderQty", binding.second); put("orderType", if (stop) "Stop" else "Limit")
                        put(if (stop) "stopPrice" else "price", jsonNumber(price, spec.priceDecimals)); put("clOrdId", tag(requestId)); put("isAutomated", false)
                    })
                }
            override suspend fun cancelOrder(requestId: String, orderId: String) = command(accountId, requestId, "cancel:$orderId") {
                require(state.value.orders.any { it.id == orderId }) { "挂单已结束或不属于当前账户" }
                sendWrite(accountId, requestId, "cancel", orderId.toLong(), "order/cancelorder", buildJsonObject { put("orderId", orderId.toLong()); put("clOrdId", tag(requestId)); put("isAutomated", false) })
            }
            override suspend fun closePosition(requestId: String, positionId: String) = command(accountId, requestId, "close:$positionId") {
                val p = state.value.positions.firstOrNull { it.id == positionId } ?: errorArgument("仓位已结束或不属于当前账户")
                val cid = positionId.substringAfter(':').toLong()
                sendWrite(accountId, requestId, "close", cid, "order/liquidateposition", buildJsonObject { put("accountId", accountId.toLong()); put("contractId", cid); put("admin", false); put("isAutomated", false) })
            }
            override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) = command(accountId, requestId, "protect:$positionId:$expectedVersion:$stopLoss:$takeProfit") {
                val p = state.value.positions.firstOrNull { it.id == positionId } ?: errorArgument("仓位已结束或不属于当前账户")
                require(p.version == expectedVersion && p.protectionEditable) { "仓位或保护订单关系已变化，请在官网核对" }
                val stop = p.stopLoss != stopLoss
                require(stop || p.takeProfit != takeProfit) { "止损/止盈尚未改变" }
                require(!(stop && stopLoss == null) && !(p.takeProfit != takeProfit && takeProfit == null)) { REMOVE_BY_CANCEL }
                val spec = instruments.first { it.symbol == p.symbol }
                require(fresh(quotes[p.symbol])) { "止损/止盈修改需要有效的实时报价" }
                positionProtectionError(spec, p, quotes[p.symbol], stopLoss, takeProfit)?.let { errorArgument(it) }
                if (p.stopLoss == null && stopLoss != null || p.takeProfit == null && takeProfit != null) {
                    return@command addProtection(accountId, requestId, p, spec, stopLoss, takeProfit)
                }
                require(stop != (p.takeProfit != takeProfit)) { "每次只能修改一条保护线，服务器不支持将两次修改作为一个操作执行" }
                val price = requireNotNull(if (stop) stopLoss else takeProfit)
                val binding = lock.withLock {
                    val resolution = ProtectionClassifier(book, accountId.toLong()).forPosition(positionId.substringAfter(':').toLong(), p.side, p.lotsHundredths / 100)
                    require(resolution.editable && resolution.revision == p.protectionRevision) { "保护订单关联或版本已变化，请重新选择" }
                    val id = requireNotNull(if (stop) resolution.stopId else resolution.targetId) { "没有唯一可修改的保护订单" }
                    require(id.toString() == if (stop) p.stopLossOrderId else p.takeProfitOrderId) { "保护订单已被替换" }
                    val quantity = requireNotNull(book.orderVersion(id)?.long("orderQty"))
                    id to quantity
                }
                val id = binding.first
                sendWrite(accountId, requestId, "modify", id, "order/modifyorder", buildJsonObject {
                    put("orderId", id); put("orderQty", binding.second); put("orderType", if (stop) "Stop" else "Limit")
                    put(if (stop) "stopPrice" else "price", jsonNumber(price, spec.priceDecimals)); put("clOrdId", tag(requestId)); put("isAutomated", false)
                })
            }
        }
    }

    /**
     * Adds a stop loss and/or take profit to [p] as plain exit orders sized to the position and tagged as the app's protection.
     * With neither line in place, one line is a single order and two are an OCO pair. With one in place, adding the other
     * cancels it, waits for the server to show it cancelled and not filled, and places both as an OCO pair: Tradovate cannot
     * link a new order to a working one, and the position goes without that line in between. Runs inside [command].
     */
    private suspend fun addProtection(accountId: String, requestId: String, p: Position, spec: Instrument, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val contract = p.id.substringAfter(':').toLong()
        val existing = lock.withLock {
            val resolution = ProtectionClassifier(book, accountId.toLong()).forPosition(contract, p.side, p.lotsHundredths / 100)
            require(resolution.editable && resolution.revision == p.protectionRevision) { "保护订单关联或版本已变化，请重新选择" }
            require(resolution.stopId?.toString() == p.stopLossOrderId && resolution.targetId?.toString() == p.takeProfitOrderId) { "保护订单已被替换" }
            listOfNotNull(resolution.stopId, resolution.targetId)
        }
        val pair = stopLoss != null && takeProfit != null
        fun placed(result: TradeResult, what: String) =
            if (result.accepted) result.copy(message = "$what 已提交：${result.message}") else result
        if (existing.isEmpty()) return placed(sendWrite(accountId, requestId, "protect", null, if (pair) "order/placeoco" else "order/placeorder",
            protectionBody(accountId, requestId, p, spec, stopLoss, takeProfit)), if (pair) "止损+止盈 OCO" else if (stopLoss != null) "止损单" else "止盈单")
        val oldId = existing.single()
        val old = if (p.stopLossOrderId == oldId.toString()) "止损" else "止盈"
        val cancelId = "$requestId-c"
        // Only this cancel needs a second route. Keep the original stamp for
        // placeoco even when a short penalty expires while waiting for WS confirmation.
        val original = requireNotNull(currentCoroutineContext()[TradeQueueStamp])
        val cancel = withContext(original.forReplacementCancel()) {
            sendWrite(accountId, cancelId, "cancel", oldId, "order/cancelorder",
                buildJsonObject { put("orderId", oldId); put("clOrdId", tag(cancelId)); put("isAutomated", false) })
        }
        if (cancel.outcome == CommandOutcome.NOT_SENT) return cancel
        if (!cancel.accepted) return cancel.copy(message = "撤销原${old}${if (cancel.outcome == CommandOutcome.UNKNOWN) "的结果未知" else "未成功"}，未下 OCO：${cancel.message}")
        val settled = withTimeoutOrNull(REPLACE_WAIT_MS) { while (lock.withLock { "$accountId/$cancelId" in awaiting }) delay(50); true } == true
        if (!settled) return TradeResult(false, "已请求撤销原$old，服务器 ${REPLACE_WAIT_MS / 1_000} 秒内未确认，未下 OCO；请同步账户后核对", outcome = CommandOutcome.UNKNOWN)
        val problem = lock.withLock {
            val filled = ProtectionClassifier(book, accountId.toLong(), includeInactive = true).filledQuantity(oldId) > 0 ||
                book.item("order", oldId)?.str("ordStatus") in setOf("Filled", "Completed")
            val current = accountFlows[accountId]?.value?.positions?.firstOrNull { it.id == p.id }
            when {
                filled -> "原${old}在撤销前已成交，未再下 OCO；请核对仓位"
                current == null || current.side != p.side || current.lotsHundredths != p.lotsHundredths ->
                    "原${old}已撤销，但仓位已变化，未下 OCO；请核对仓位与保护"
                current.stopLoss != null || current.takeProfit != null || !current.protectionEditable ->
                    "原${old}已撤销，但仓位上又出现了其他保护单，未下 OCO；请核对"
                !connected || synchronizing || unknownCommands.isNotEmpty() -> "原${old}已撤销，但连接状态已变化，未下 OCO；仓位当前没有$old，请立即处理"
                !fresh(quotes[p.symbol]) -> "原${old}已撤销，但实时报价已失效，未下 OCO；仓位当前没有$old，请立即处理"
                else -> positionProtectionError(spec, current, quotes[p.symbol], stopLoss, takeProfit)
                    ?.let { "原${old}已撤销，但$it，未下 OCO；仓位当前没有$old，请立即处理" }
            }
        }
        if (problem != null) return TradeResult(false, problem, outcome = CommandOutcome.NOT_SENT)
        val result = sendWrite(accountId, requestId, "protect", null, "order/placeoco", protectionBody(accountId, requestId, p, spec, stopLoss, takeProfit))
        return when {
            result.accepted -> result.copy(message = "已撤销原$old，止损+止盈已作为 OCO 重新提交：${result.message}")
            result.outcome == CommandOutcome.UNKNOWN -> result.copy(message = "原${old}已撤销，新 OCO 状态未知，请立即通过券商官方平台核对保护。${result.message}")
            result.outcome == CommandOutcome.NOT_SENT -> result.copy(message = "原${old}已撤销，新 OCO 未发送，新保护未建立，仓位当前没有$old，请立即处理。${result.message}")
            else -> result.copy(message = "原${old}已撤销，新保护未建立，OCO 被拒：${result.message}。仓位当前没有$old，请立即处理")
        }
    }

    /** Exit orders for [p]: one plain stop or limit, or with both prices an OCO pair (stop first), each carrying the protection tag. */
    private fun protectionBody(accountId: String, requestId: String, p: Position, spec: Instrument, stopLoss: Long?, takeProfit: Long?): JsonObject {
        val legs = listOfNotNull(stopLoss?.let { true to it }, takeProfit?.let { false to it })
        fun leg(stop: Boolean, price: Long) = buildJsonObject {
            put("action", if (p.side == Side.BUY) "Sell" else "Buy"); put("orderType", if (stop) "Stop" else "Limit")
            put(if (stop) "stopPrice" else "price", jsonNumber(price, spec.priceDecimals)); put("timeInForce", "Day")
            put("text", PROTECTION_TAG_PREFIX + requestId)
        }
        return buildJsonObject {
            put("accountId", accountId.toLong()); put("symbol", spec.symbol); put("orderQty", p.lotsHundredths / 100)
            leg(legs[0].first, legs[0].second).forEach { (key, value) -> put(key, value) }
            put("clOrdId", tag(requestId)); put("isAutomated", false)
            legs.getOrNull(1)?.let { (stop, price) -> put("other", leg(stop, price)) }
        }
    }

    /**
     * [order] changed on its own to [price] and [lotsHundredths]: the checks of an entry at that price, said of an order that
     * may close a position, and a warning when it would close more than the position holds.
     */
    private fun changeEstimate(accountId: String, order: PendingOrder, price: Long, lotsHundredths: Long): OrderPreview {
        fun refused(message: String) = OrderPreview(null, errors = listOf(message), marginKnown = false, feesKnown = false)
        if (order.editableEntrySize && lotsHundredths != order.request.lotsHundredths) {
            if (lotsHundredths <= 0L || lotsHundredths % 100 != 0L) return refused("期货数量必须为正整数张")
            return estimate(accountId, order.request.copy(entryPrice = price, lotsHundredths = lotsHundredths),
                modifying = true, restingOnly = true)
        }
        if (!order.standaloneEditable) return refused("这张订单不能单独修改，请刷新后重试")
        if (lotsHundredths <= order.filledLotsHundredths) return refused("数量须大于已成交的 ${order.filledLotsHundredths / 100} 张")
        val estimate = estimate(accountId, order.request.copy(entryPrice = price, lotsHundredths = lotsHundredths, stopLoss = null, takeProfit = null),
            modifying = true, restingOnly = true)
        val position = accountFlows[accountId]?.value?.positions?.firstOrNull { it.symbol == order.request.symbol }
        val reverses = position != null && position.side != order.request.side && lotsHundredths > position.lotsHundredths
        return estimate.copy(warnings = estimate.warnings + listOfNotNull(position?.takeIf { reverses }?.let { "数量大于当前净仓 ${it.lotsHundredths / 100} 张，全部成交后会反向持仓" }))
    }

    private fun estimate(accountId: String, request: OrderRequest, modifying: Boolean = false, restingOnly: Boolean = false, copying: Boolean = false): OrderPreview = try {
        validateContinuous(request)
        require(if (copying) copyReady(accountId) else market.value.tradingReady) { market.value.statusMessage.ifBlank { "交易连接未就绪" } }
        require(accounts.first { it.id == accountId }.readOnly.not()) { "该账户只有读取权限" }
        require(accountId !in incompleteAccounts) { "该账户仍有未加载规格或均价的净仓，暂不允许新订单" }
        val spec = instruments.firstOrNull { it.symbol == request.symbol } ?: errorArgument("合约规格尚未加载")
        require(request.lotsHundredths in spec.minLotsHundredths..spec.maxLotsHundredths && request.lotsHundredths % 100 == 0L) { "期货数量必须为正整数张" }
        val quote = quotes[request.symbol]
        require(request.symbol in subscribedQuotes && fresh(quote)) { "无可用实时 Bid/Ask 或报价超过 15 秒" }
        quote!!
        val entry = if (request.kind == OrderKind.MARKET) if (request.side == Side.BUY) quote.ask else quote.bid else requireNotNull(request.entryPrice)
        require(entry > 0 && entry % spec.tickSize == 0L) { "入场价不符合最小变动单位" }
        val marketableLimit = request.isMarketableLimit(quote)
        if (request.kind == OrderKind.STOP) {
            require(if (request.side == Side.BUY) entry > quote.ask else entry < quote.bid) {
                if (restingOnly) CROSSED_ORDER_PRICE else "突破入场方向或距离无效"
            }
        }
        // Standalone protection edits must not turn a resting exit into an immediate fill.
        require(!restingOnly || !marketableLimit) { CROSSED_ORDER_PRICE }
        entryProtectionError(spec, request, quote)?.let { errorArgument(it) }
        if (!modifying && (request.stopLoss != null || request.takeProfit != null)) require(accountFlows.getValue(accountId).value.positions.none { it.symbol == request.symbol }) { "该合约已有净仓，不能再叠加括号保护" }
        OrderPreview(entry, stopLossPnlMicros = request.stopLoss?.let { grossPnl(spec, request.side, request.lotsHundredths, entry, it) },
            takeProfitPnlMicros = request.takeProfit?.let { grossPnl(spec, request.side, request.lotsHundredths, entry, it) },
            quoteRevision = market.value.revision, marginKnown = false, feesKnown = false,
            warnings = listOfNotNull("盈亏按合约价值估算，未扣手续费。手续费、保证金和最终成交以 Tradovate 为准",
                MARKETABLE_LIMIT_WARNING.takeIf { marketableLimit }))
    } catch (e: IllegalArgumentException) { OrderPreview(null, errors = listOf(safeMessage(e.message ?: "订单无效")), marginKnown = false, feesKnown = false) }

    private fun orderBody(accountId: String, requestId: String, request: OrderRequest, spec: Instrument): JsonObject = buildJsonObject {
        put("accountId", accountId.toLong()); put("action", if (request.side == Side.BUY) "Buy" else "Sell")
        put("symbol", spec.symbol); put("orderQty", request.lotsHundredths / 100)
        put("orderType", when (request.kind) { OrderKind.MARKET -> "Market"; OrderKind.LIMIT -> "Limit"; OrderKind.STOP -> "Stop" })
        if (request.kind != OrderKind.MARKET) put(if (request.kind == OrderKind.LIMIT) "price" else "stopPrice", jsonNumber(request.entryPrice!!, spec.priceDecimals))
        put("clOrdId", tag(requestId)); put("timeInForce", "Day"); put("isAutomated", false)
        val protections = listOfNotNull(request.stopLoss?.let { true to it }, request.takeProfit?.let { false to it })
        protections.forEachIndexed { index, (stop, price) ->
            putJsonObject("bracket${index + 1}") {
                put("action", if (request.side == Side.BUY) "Sell" else "Buy"); put("orderType", if (stop) "Stop" else "Limit")
                put(if (stop) "stopPrice" else "price", jsonNumber(price, spec.priceDecimals)); put("timeInForce", "Day")
            }
        }
    }

    private fun canResize(account: String) = connected && !connecting && !synchronizing && !stopped &&
        account.toLongOrNull() in authorizedAccounts && accounts.any { it.id == account && !it.readOnly } &&
        unknownCommands.isEmpty() && awaiting.isEmpty()

    // Scope this fallback to one acknowledged two-child OSO in this connection. The
    // receipt is only evidence for resizing these IDs, never for inferring mutual
    // cancellation, editing prices, or assigning a role to an unknown order.
    private data class OsoReceipt(val symbol: String, val action: String, val children: Set<Long>)
    private val osoReceipts = linkedMapOf<Pair<String, Long>, OsoReceipt>()

    private fun rememberOso(account: String, body: JsonObject, response: JsonObject) {
        if (body["bracket1"] !is JsonObject || body["bracket2"] !is JsonObject) return
        val parent = response.long("orderId") ?: return
        val first = response.long("oso1Id") ?: return
        val second = response.long("oso2Id") ?: return
        if (minOf(parent, first, second) <= 0 || setOf(parent, first, second).size != 3) return
        osoReceipts[account to parent] = OsoReceipt(body.str("symbol") ?: return,
            body.str("action") ?: return, setOf(first, second))
        if (osoReceipts.size > 256) osoReceipts.remove(osoReceipts.keys.first())
    }

    // A pair added after entry has no parent. Require the exact two IDs returned by
    // placeoco AND matching protection tags, even if both ocoId fields arrive late.
    private data class OcoReceipt(val symbol: String, val action: String, val tag: String)
    private val ocoReceipts = linkedMapOf<Pair<String, Set<Long>>, OcoReceipt>()

    private fun rememberOco(account: String, body: JsonObject, response: JsonObject) {
        val other = body["other"] as? JsonObject ?: return
        val text = body.str("text") ?: return
        if (!text.startsWith(PROTECTION_TAG_PREFIX) || text != other.str("text")) return
        val ids = setOf(response.long("orderId") ?: return, response.long("ocoId") ?: return)
        if (ids.size != 2 || ids.any { it <= 0 }) return
        ocoReceipts[account to ids] = OcoReceipt(body.str("symbol") ?: return, body.str("action") ?: return, text)
        if (ocoReceipts.size > 256) ocoReceipts.remove(ocoReceipts.keys.first())
    }

    private fun singleResizeCandidate(account: String, leg: PendingOrder): Boolean {
        val id = leg.id.toLong()
        val parent = book.item("order", id)?.long("parentId")
        // A partially delivered pair must not be treated as a single-leg bracket.
        if (parent != null && (account to parent) in osoReceipts) return false
        return ocoReceipts.keys.none { it.first == account && id in it.second }
    }

    private fun confirmedAddedPair(account: String, legs: List<PendingOrder>): Boolean {
        if (legs.size != 2 || legs.any { it.ocoGroup != null }) return false
        val ids = legs.map { it.id.toLong() }.toSet()
        val receipt = ocoReceipts[account to ids] ?: return false
        val contract = legs.first().positionId?.substringAfter(':')?.toLongOrNull() ?: return false
        if (legs.any { it.request.symbol != receipt.symbol }) return false
        val exits = book.list("order").filter { it.long("accountId")?.toString() == account &&
            it.long("contractId") == contract && it.str("action") == receipt.action && activeOrder(it) }
        if (exits.map { it.long("id") }.toSet() != ids ||
            exits.any { (it.long("parentId") ?: 0) > 0 || (it.long("ocoId") ?: 0) > 0 }) return false
        if (book.list("orderStrategyLink").any { it.long("orderId") in ids }) return false
        return book.list("orderVersion").filter { it.str("text") == receipt.tag }
            .mapNotNull { it.long("orderId") }.toSet() == ids
    }

    private fun confirmedOsoPair(account: String, legs: List<PendingOrder>): Boolean {
        if (legs.size != 2 || legs.any { it.ocoGroup != null } ||
            legs.map { it.role }.toSet() != setOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT)) return false
        val ids = legs.map { it.id.toLong() }.toSet()
        val children = ids.map { book.item("order", it) ?: return false }
        val parentId = children.first().long("parentId") ?: return false
        val receipt = osoReceipts[account to parentId] ?: return false
        if (receipt.children != ids || legs.any { it.request.symbol != receipt.symbol }) return false
        val parent = book.item("order", parentId) ?: return false
        val contract = parent.long("contractId") ?: return false
        if (parent.long("accountId")?.toString() != account || parent.str("action") != receipt.action ||
            parent.str("ordStatus") !in setOf("Filled", "Completed")) return false
        if (children.any { it.long("parentId") != parentId || it.long("contractId") != contract ||
                (it.long("ocoId") ?: 0) != 0L || it.str("action") != (if (receipt.action == "Buy") "Sell" else "Buy") }) return false
        if (book.list("orderStrategyLink").any { it.long("orderId") in ids }) return false
        return book.list("order").none { activeOrder(it) && it.long("accountId")?.toString() == account &&
            it.long("contractId") == contract && it.str("action") != receipt.action && it.long("id") !in ids }
    }

    private val protectionResizer: ProtectionResizer = ProtectionResizer(scope, lock,
        { accountFlows[it]?.value }, { canResize(it) && queuedWrite == null },
        linked = { account, legs ->
            val group = legs.first().ocoGroup
            (if (legs.size == 1) singleResizeCandidate(account, legs.single())
            else group?.startsWith("oco:") == true && legs.all { it.ocoGroup == group } ||
                confirmedOsoPair(account, legs) || confirmedAddedPair(account, legs)) &&
                legs.all { leg ->
                    val id = leg.id.toLong()
                    val raw = book.item("order", id)
                    val version = book.orderVersion(id)
                    leg.ocoGroup?.startsWith("atm:") != true && raw?.long("accountId")?.toString() == account &&
                        raw.str("ordStatus") == "Working" && version?.long("id") == leg.version &&
                        version.long("orderQty") == leg.request.lotsHundredths / 100
                }
        }, modify = ::resizeProtection, allowLateExitFills = true, warn = { account, note ->
            localEvents[account] = (localEvents[account].orEmpty() + ActivityEvent(now(),note)).takeLast(200)
            rebuild()
        })

    private suspend fun resizeProtection(change: ProtectionShrink): TradeResult =
        command(change.account, change.requestId, "resize:${change.order.id}:${change.total}") {
            val leg = change.order
            val id = leg.id.toLong()
            val copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null
            val spec = lock.withLock {
                require(protectionResizer.valid(change) && (if (copying) copyAccess().allows(change.account) else canResize(change.account))) { "保护单或仓位已变化" }
                requireNotNull(contractSpecs[change.position.id.substringAfter(':').toLong()])
            }
            val stop = leg.role == OrderRole.STOP_LOSS
            val price = requireNotNull(leg.request.entryPrice)
            sendWrite(change.account, change.requestId, "resize", id, "order/modifyorder", buildJsonObject {
                put("orderId",id); put("orderQty",change.total); put("orderType",if (stop) "Stop" else "Limit")
                put(if (stop) "stopPrice" else "price",jsonNumber(price,spec.priceDecimals))
                put("clOrdId",tag(change.requestId)); put("isAutomated",true)
            }, change)
        }

    private suspend fun command(accountId: String, requestId: String, signature: String, action: suspend () -> TradeResult): TradeResult =
        withContext(tradeQueueContext()) { lockedCommand(accountId, requestId, signature, action) }

    private suspend fun lockedCommand(accountId: String, requestId: String, signature: String, action: suspend () -> TradeResult): TradeResult = commandLock.withLock {
        ApiDiagnostics.meter?.intent(Intent.TRADE_COMMAND)
        val key = "$accountId/$requestId"
        results[key]?.let { return@withLock if (it.first == signature) it.second else TradeResult(false, "同一请求 ID 不可用于不同指令", outcome = CommandOutcome.NOT_SENT) }
        val result = try {
            require(requestId.length in 1..50 && requestId.all { it.isLetterOrDigit() || it == '-' }) { "请求 ID 无效" }
            val context = currentCoroutineContext()
            val copying = context[CopyOrderOrigin.Key] != null
            val exit = context[CopyLiquidation]?.takeIf { signature.startsWith("close:") || signature.startsWith("cancel:") }
            require(if (copying) copyReady(accountId, exit)
                else connected && !connecting && !synchronizing && unknownCommands.isEmpty() && awaiting.isEmpty()) { market.value.statusMessage }
            require(accounts.first { it.id == accountId }.readOnly.not()) { "账户为只读" }
            restQueue.duringExecution { action() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: IllegalArgumentException) { TradeResult(false, safeMessage(e.message ?: "请求无效"), outcome = CommandOutcome.NOT_SENT) }
        catch (_: Exception) { TradeResult(false, "操作未完成，请刷新账户状态后核对", outcome = CommandOutcome.UNKNOWN) }
        results[key] = signature to result
        lock.withLock {
            localEvents[accountId] = ((localEvents[accountId] ?: emptyList()) + ActivityEvent(now(), result.message)).takeLast(200)
            rebuild()
        }
        result
    }

    private suspend fun blockedWrite(route: String, execution: FlattenExecution? = null): TradeResult? {
        // Verify the exact route after resolving the order and before registering
        // an awaiting write or an entry intent. rest() checks again at actual admission.
        try {
            apiBudget.checkRoute(route, currentCoroutineContext()[TradeQueueStamp])
        } catch (e: TradovateRemoteException) {
            execution?.issue = if (e.status == PENALTY_STATUS) FlattenIssue.PENALTY else FlattenIssue.HTTP_429
            return TradeResult(false, e.message ?: STALE_TRADE, outcome = CommandOutcome.NOT_SENT)
        }
        return null
    }

    private suspend fun sendWrite(account: String, requestId: String, kind: String, entity: Long?, route: String, body: JsonObject, resize: ProtectionShrink? = null, entrySize: Long? = null): TradeResult {
        val key = "$account/$requestId"
        val execution = currentCoroutineContext()[FlattenExecution]?.takeIf {
            it.broker === this && it.account == account && (kind == "close" || kind == "cancel")
        }
        blockedWrite(route, execution)?.let { return it }
        var wait = lock.withLock { Awaiting(account, kind, entity, tag(requestId), now(),
            entity?.let { book.orderVersion(it)?.long("id") } ?: 0,
            if (body["stopPrice"] != null) "stopPrice" else if (body["price"] != null) "price" else null,
            body.priceValue("stopPrice") ?: body.priceValue("price"),
            if (kind == "close") book.list("position").firstOrNull { it.long("accountId")?.toString() == account && it.long("contractId") == entity }?.long("id") else null, resize?.total ?: entrySize) }
        var handedOff = false
        fun registerWrite() {
            handedOff = true
            queuedWrite = null
            wait = wait.copy(started = now())
            awaiting[key] = wait
            if (resize != null) protectionResizer.dispatched(resize)
            if (kind == "place") {
                val contract = contractSpecs.entries.firstOrNull { it.value.symbol == body.str("symbol") }?.key
                if (contract != null) tradeFillTracker.prepareEntry(book, account.toLong(), contract,
                    body.str("action") ?: "", body.long("orderQty") ?: 0, wait.tag)
            }
            publish()
        }
        // A late definite rejection may follow the maintenance timeout. Retire only this key.
        fun discardUnaccepted() {
            if (queuedWrite == key) queuedWrite = null
            awaiting.remove(key)
            unknownCommands.remove(key)
            attemptedRecovery.remove(key)
            if (kind == "place") tradeFillTracker.rejectEntry(account.toLong(), wait.tag)
        }
        return try {
            lock.withLock {
                queuedWrite = key
                publish()
            }
            if (execution != null) {
                execution.issue = null
                val held = if (kind == "close") lock.withLock {
                    accountFlows[account]?.value?.positions?.firstOrNull { it.id.substringAfter(':').toLongOrNull() == entity }
                } else null
                execution.validate = {
                    val state = accountFlows[account]?.value
                    !stopped && connected && marketReady && !connecting && !synchronizing &&
                        account.toLong() in authorizedAccounts && accounts.any { it.id == account && !it.readOnly } &&
                        unknownCommands.isEmpty() && awaiting.isEmpty() && queuedWrite == key &&
                        state != null && state.holdingsComplete && if (kind == "cancel")
                            state.orders.any { it.id == entity.toString() }
                        else held != null && held.side == execution.expectedSide &&
                            state.positions.any { it.id == held.id && it.side == held.side } &&
                            book.list("position").any { it.long("accountId")?.toString() == account &&
                                it.long("contractId") == entity && it.long("id") == wait.baselinePositionId }
                }
            }
            // publish() marks the market busy for this very command. Require it
            // to be the only pending write and revalidate inside both REST gates.
            val review = currentCoroutineContext()[ReviewedCapacity]?.takeIf { kind == "place" }
            val copying = currentCoroutineContext()[CopyOrderOrigin.Key] != null
            val exit = currentCoroutineContext()[CopyLiquidation]?.takeIf { copying && (kind == "close" || kind == "cancel") }
            fun admitted() = if (copying) copyAccess().allows(account, exit, key) &&
                account.toLongOrNull() in authorizedAccounts && accounts.any { it.id == account && !it.readOnly }
                else canResize(account) && marketReady
            val brokerGate: (() -> Boolean)? = if (resize != null) ({
                queuedWrite == key && (if (copying) admitted() else canResize(account)) && protectionResizer.valid(resize)
            }) else review?.let { checked ->
                {
                    val record = evidence.value[account.toLong() to checked.order.capacityInput()]
                    record != null && record.result === checked.proof && record.fresh(now()) &&
                        checked.order.lotsHundredths in 1..(checked.proof.maximumLotsHundredths ?: 0L) &&
                        marketReady && !connecting && unknownCommands.isEmpty() && awaiting.isEmpty() &&
                        queuedWrite == key && currentCapacity(record.context, placing = true)
                }
            }
            val copyFence = currentCoroutineContext()[CopyWriteFence]
            val gate = if (copyFence == null && !copying) brokerGate else ({
                admitted() && queuedWrite == key && brokerGate?.invoke() != false && copyFence?.allowsSend(kind) != false
            })
            // Mark every follower write here, including the cancel and replacement of an OCO.
            // Leave manual requests and native automatic resizing untouched.
            val outgoing = if (currentCoroutineContext()[CopyOrderOrigin.Key] == null) body
                else JsonObject(body + ("isAutomated" to JsonPrimitive(true)))
            val response = rest("POST", route, outgoing, eligible = gate, onSend = ::registerWrite).jsonObject
            // dispatchRest has already rejected tickets on every write route.
            // Malformed or contradictory acknowledgements must keep the duplicate guard.
            val malformed = listOf("errorCode", "errorText", "failureReason", "failureText").any {
                it in response && response[it] != JsonNull && response[it] !is JsonPrimitive
            }
            val error = response.str("errorCode") != null || !response.str("errorText").isNullOrBlank()
            val reason = response.str("failureReason")
            val hasId = (response.long("orderId") ?: 0) > 0 || (response.long("commandId") ?: 0) > 0
            if (malformed || reason == "UnknownReason" || reason?.isBlank() == true ||
                (error && (execution != null || hasId || reason == "Success")) ||
                (!response.str("failureText").isNullOrBlank() && (reason == null || reason == "Success") && !error))
                throw TradovateRemoteException(0, "无法确认交易回执")
            if (error) throw TradovateRemoteException(400, "券商拒绝指令")
            if (execution != null) execution.acknowledged = (response.long("orderId") ?: 0) > 0
            if (reason != null && reason != "Success") {
                execution?.issue = FlattenIssue.REJECTED
                lock.withLock {
                    discardUnaccepted()
                    if (kind == "place" && fundedNext?.verified == true &&
                        (positionRefusal(reason) || reason == "MaxOrderQtyLimitReached")) {
                        fundedNext.invalidate(account.toLong())
                        retireCapacity(account.toLong())
                    }
                }
                if (execution != null) TradeResult(false, "券商拒绝指令")
                else TradeResult(false, "Tradovate 拒绝：${safeMessage(response.str("failureText") ?: reason)}")
            } else {
                val placing = kind == "place" || kind == "protect"
                if (placing && (response.long("orderId") ?: 0) <= 0)
                    throw TradovateRemoteException(0, "缺少订单回执 ID，无法确认结果")
                // Emergency flattening has its own mandatory WS confirmation, including blank replies.
                if (!placing && execution == null && !hasId && reason != "Success")
                    throw TradovateRemoteException(0, "未取得明确交易回执")
                // placeOCO answers with the second order's id as ocoId; without it the other leg is not confirmed.
                if (route == "order/placeoco" && (response.long("ocoId") ?: 0) <= 0) throw TradovateRemoteException(0, "缺少 OCO 另一条订单的回执 ID，无法确认结果")
                lock.withLock {
                    if (route == "order/placeoso") rememberOso(account, body, response)
                    if (route == "order/placeoco") rememberOco(account, body, response)
                    if (placing) awaiting[key] = wait.copy(entity = response.long("orderId"))
                    if (resize != null) awaiting[key]?.let { awaiting[key] = it.copy(resizeAccepted = true) }
                    if (kind == "place") {
                        tradeFillTracker.acceptEntry(account.toLong(), wait.tag, response.long("orderId")!!)
                        tradeFillTracker.drain(book, authorizedAccounts).forEach { tradeEvents.tryEmit(it) }
                    }
                    reconcile(); publish()
                }
                TradeResult(true, "Tradovate 已受理，最终结果以服务器订单/成交更新为准", response.long("orderId")?.toString() ?: entity?.toString())
            }
        } catch (cancel: CancellationException) {
            execution?.issue = if (handedOff) FlattenIssue.UNKNOWN else FlattenIssue.STATE_CHANGED
            withContext(NonCancellable) { lock.withLock {
                if (!handedOff) {
                    discardUnaccepted()
                } else if (key in awaiting) unknownCommands.add(key)
                publish()
            } }
            throw cancel
        } catch (error: Exception) {
            val status = (error as? TradovateRemoteException)?.status
            execution?.issue = when (status) {
                429 -> FlattenIssue.HTTP_429
                423 -> FlattenIssue.HTTP_423
                PENALTY_STATUS -> FlattenIssue.PENALTY
                NOT_SENT -> if (apiBudget.paused()) FlattenIssue.HTTP_429 else FlattenIssue.STATE_CHANGED
                in 400..599 -> FlattenIssue.HTTP_ERROR
                else -> FlattenIssue.UNKNOWN
            }
            val certainRejection = status in 400..499 || status == PENALTY_STATUS || status == NOT_SENT
            lock.withLock {
                if (!handedOff || certainRejection) {
                    discardUnaccepted()
                } else if (key in awaiting) unknownCommands.add(key)
                publish()
            }
            if (!handedOff) TradeResult(false, safeMessage(error.message ?: "交易指令未发送"), outcome = CommandOutcome.NOT_SENT)
            else if (status == 429) TradeResult(false, "HTTP 429 · $BROKER_LIMIT_MESSAGE")
            else if (certainRejection) TradeResult(false, safeMessage(error.message ?: "请求被拒绝"))
            else TradeResult(false, "交易结果未知，未自动重试。请到 Tradovate 官网核对，当前会话已暂停发送交易指令。", outcome = CommandOutcome.UNKNOWN)
        } finally {
            execution?.validate = null
        }
    }

    private fun reconcile(fullSnapshot: Boolean = false, deletedPositionId: Long? = null, deletedOrderId: Long? = null) {
        val completed = awaiting.filter { (_, wait) ->
            if (wait.account.toLongOrNull() !in authorizedAccounts) return@filter false
            val completeAccount = fullSnapshot && book.list("account").any { it.long("id")?.toString() == wait.account }
            when (wait.kind) {
                "place", "protect" -> book.list("order").any { it.long("accountId")?.toString() == wait.account &&
                    (wait.entity != null && it.long("id") == wait.entity || it.str("clOrdId") == wait.tag) }
                "resize" -> book.item("order", wait.entity ?: 0)?.let { order ->
                    val version = book.orderVersion(wait.entity ?: 0)
                    !activeOrder(order) || (order.str("ordStatus") == "Working" && version != null &&
                        (version.long("id") ?: 0) > wait.baselineVersion && version.long("orderQty") == wait.resizeTotal)
                } ?: (wait.entity != null && (deletedOrderId == wait.entity || completeAccount))
                "modify" -> book.item("order", wait.entity ?: 0)?.let { order ->
                    val version = book.orderVersion(wait.entity ?: 0)
                    if (wait.resizeTotal != null) !activeOrder(order) || version != null &&
                        (version.long("id") ?: 0) > wait.baselineVersion && version.long("orderQty") == wait.resizeTotal &&
                        wait.priceKey != null && version.priceValue(wait.priceKey) == wait.expectedPrice
                    else !activeOrder(order) || order.str("clOrdId") == wait.tag || version != null &&
                        (version.long("id") ?: 0) > wait.baselineVersion && wait.priceKey != null && version.priceValue(wait.priceKey) == wait.expectedPrice
                } == true
                "cancel" -> book.item("order", wait.entity ?: 0)?.let { !activeOrder(it) }
                    ?: (wait.entity != null && (deletedOrderId == wait.entity || completeAccount))
                "close" -> {
                    val rows = book.list("position").filter { it.long("accountId")?.toString() == wait.account && it.long("contractId") == wait.entity }
                    rows.any { it.long("netPos") == 0L } || rows.isEmpty() && wait.baselinePositionId != null &&
                        (wait.baselinePositionId == deletedPositionId || completeAccount)
                }
                else -> false
            }
        }.keys
        completed.forEach { key ->
            val wait = awaiting.remove(key)!!
            unknownCommands.remove(key)
            attemptedRecovery.remove(key)
            results[key]?.let { (signature, result) ->
                if (result.outcome == CommandOutcome.UNKNOWN) results[key] = signature to TradeResult(true, "服务器状态已确认；未重发指令", wait.entity?.toString())
            }
        }
    }
    private fun tag(id: String) = "UT-$id"
    private fun errorArgument(message: String): Nothing = throw IllegalArgumentException(message)
}
