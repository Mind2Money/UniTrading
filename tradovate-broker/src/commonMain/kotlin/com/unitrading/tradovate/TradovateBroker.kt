package com.unitrading.tradovate

import com.unitrading.broker.*
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.TimeSource

/** Initial history depth and cache window: twice the largest indicator period (1000). */
const val CHART_BARS = 2500
private const val LATENCY_INTERVAL_MS = 30_000L
private const val LATENCY_VALID_MS = 90_000L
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
) : BrokerPlugin, RegularChartHistory, RangeChartFeed, ContinuousContractBinding {
    override val descriptor = BrokerDescriptor("tradovate-${credentials.environment.wire}-${credentials.userId}",
        "Tradovate ${credentials.environment.wire.replaceFirstChar(Char::uppercaseChar)}", "服务器行情与净额期货账户", credentials.environment == TradovateEnvironment.DEMO,
        if (credentials.environment == TradovateEnvironment.DEMO) BrokerEnvironment.REMOTE_DEMO else BrokerEnvironment.LIVE)
    override val capabilities = BrokerCapabilities(hedging = false, resynchronize = true,
        addProtection = false, removeProtection = false, atomicProtectionEdit = false, modifyOrderQuantity = true, ocoProtection = true,
        tradingDayPnl = true, secondHistory = true)
    private val mutableCatalog = MutableStateFlow(BrokerCatalog(emptyList(), emptyList()))
    override val catalog: StateFlow<BrokerCatalog> = mutableCatalog.asStateFlow()
    override val instruments get() = catalog.value.instruments
    override val accounts get() = catalog.value.accounts
    override val continuousContractBinding: ContinuousContractBinding get() = this
    private val mutableMarket = MutableStateFlow(MarketSnapshot(connected = false, tradingReady = false, statusMessage = "尚未连接"))
    override val market: StateFlow<MarketSnapshot> = mutableMarket.asStateFlow()
    private val tradeEvents = MutableSharedFlow<TradeFill>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val tradeFills = tradeEvents.asSharedFlow()
    private val mutableOrderFlow = MutableStateFlow(OrderFlowSnapshot())
    override val orderFlow: StateFlow<OrderFlowSnapshot> = mutableOrderFlow.asStateFlow()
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
    private var authorizedAccounts = emptySet<Long>()
    private val lock = Mutex()
    private val metadataEntityLocks = mutableMapOf<Pair<String, Long>, Mutex>()
    private val metadataContractLocks = mutableMapOf<Long, Mutex>()
    private data class InstrumentSearch(val fetchedAt: Long, val ids: List<Long>)
    private val instrumentSearchLocks = mutableMapOf<String, Mutex>()
    private val instrumentSearches = mutableMapOf<String, InstrumentSearch>()
    private val commandLock = Mutex()
    private val capacityLock = Mutex()
    private val capacityChecks = mutableListOf<Long>()
    private val synchronizationLock = Mutex()
    private val requestPace = Mutex()
    private val requestSlots = Semaphore(4)
    private var lastRequestMs: Long? = null
    private data class FinancialSnapshot(val values: JsonObject, val dailyPnl: DailyPnl?)
    private val financials = mutableMapOf<Long, FinancialSnapshot>()
    private val balanceSlots = Semaphore(4)
    private var financialRevision = 0L
    private val fillFees = mutableMapOf<Long, Long?>()
    private var historyDetailsJob: Job? = null
    private var historyDetailsRevision = 0L
    private val contractSpecs = mutableMapOf<Long, Instrument>()
    private data class ContinuousRoute(val productId: Long, val spec: Instrument, val checkedAt: Long? = null, val validUntil: Long = 0)
    private var continuousRoutes = emptyMap<String, ContinuousRoute>()
    private val continuousLocks = mutableMapOf<String, Mutex>()
    private data class MatchingMonth(val id: Long, val maturityId: Long, val symbol: String, val expiry: Long)
    /** Each alias receives at most one automatic daily-history match per signed-in broker instance. */
    private val loginContinuousAttempts = mutableSetOf<String>()
    // Cancellable per-symbol reviews keep the currently usable route while evidence is fetched.
    private val closeReviewJobs = mutableMapOf<String, Job>()
    private val closeReviewGenerations = mutableMapOf<String, Long>()
    private val realTimeQuoteSymbols = mutableSetOf<String>()
    private val continuousResolutionSlots = Semaphore(2)
    // Independent price-based products progress concurrently; global REST pacing still applies.
    private val priceResolutionSlots = Semaphore(4)
    private val priceQuoteSlots = Semaphore(4)
    private val volumeSlots = Semaphore(3)
    // History reads can overlap; a cleanup must never cancel another read's pending IDs twice.
    private val chartCancelLock = Mutex()
    private val continuousEvidenceSaveLock = Mutex()
    private var continuousJob: Job? = null
    private val volumeCharts = mutableMapOf<String, DailyVolumeHistory>()
    private val continuousEvidence = ContinuousEvidence(candleCacheStore, "continuous-v1-${credentials.environment.wire}-${credentials.userId}")
    private val discardedCharts = mutableSetOf<String>()
    private val localEvents = mutableMapOf<String, List<ActivityEvent>>()
    private var quotes = emptyMap<String, Quote>()
    private data class QuoteSides(val bid: Long?, val ask: Long?, val time: Long, val bidTime: Long?, val askTime: Long?, val lastTrade: Long?, val settlement: Long?)
    private val quoteSides = mutableMapOf<String, QuoteSides>()
    private var history = emptyMap<Pair<String, Timeframe>, List<Candle>>()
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
    private val historyScheduler = sharedHistoryScheduler ?: HistoryReplayScheduler()
    private val historyLeases = mutableMapOf<String, Pair<TradovateSocket, List<HistoryReplayScheduler.Lease>>>()
    private data class HistoryFocus(val symbol: String, val timeframe: Timeframe?, val range: RangeSeries?)
    private val focusedHistory = MutableStateFlow<HistoryFocus?>(null)
    private val foregroundHistory = MutableStateFlow(true)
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
                cancelExtraCharts(socket, ids)
            }
        }
    }
    private val chartBackfillJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private class ChartPage(val series: Pair<String, Timeframe>, val load: ChartLoad, val startedAt: Long,
        val liveOnly: Boolean, val historyOnly: Boolean, var ended: Boolean = false,
        val sourceSymbol: String = series.first, val basis: Long? = null) {
        var confirmedColdStart: Long? = null
        fun regularMinutes(): List<Candle> {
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
    private class PreloadPage(val load: ChartLoad, val historyOnly: Boolean, val strictHistory: Boolean, val daily: Boolean, val display: Boolean) {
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
    private var maintenance: Job? = null
    private var latencyJob: Job? = null
    private val latencyProbeSuppressed = MutableStateFlow(false)
    private var latencyMs: Long? = null
    private var latencySampleAtMs: Long? = null
    private val watchJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private var reconnectJob: Job? = null
    private var metadataJob: Job? = null
    private var balanceJob: Job? = null
    private var recoveryJob: Job? = null
    /** Every chart series kept live. The first is the chart the user works on: it is served first and owns the leader check. */
    private var watched: List<Pair<String, Timeframe>> = emptyList()
    private val watching: Pair<String, Timeframe>? get() = watched.firstOrNull()
    private var quoteWatchSymbols = emptySet<String>()
    private var quoteWatchJob: Job? = null
    private val quoteWatchJobs = mutableMapOf<String, Job>()
    private val quoteDiscoverySlots = Semaphore(3)
    private val results = mutableMapOf<String, Pair<String, TradeResult>>()
    private val unknownCommands = mutableSetOf<String>()
    private val awaiting = mutableMapOf<String, Awaiting>()
    private val attemptedRecovery = mutableSetOf<String>()
    private data class Awaiting(val account: String, val kind: String, val entity: Long?, val tag: String, val started: Long,
        val baselineVersion: Long = 0, val priceKey: String? = null, val expectedPrice: Long? = null,
        val baselinePositionId: Long? = null)

    suspend fun connect(onProgress: (String) -> Unit = {}) = withContext(scope.coroutineContext.minusKey(Job)) {
        check(!stopped)
        latencyJob?.cancel()
        latencyMs = null
        latencySampleAtMs = null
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
        authorizedAccounts = discoveredIds
        onProgress("服务器已返回 ${discoveredIds.size} 个授权账户，正在连接账户流…")
        val account = TradovateSocket(wire.socket(credentials.hosts.socketUrl), scope, ::accountEvent) { message ->
            connected = false
            problem = message
            publish()
            scheduleReconnect()
        }
        accountSocket = account
        onProgress("正在验证账户访问令牌…")
        account.authorize(credentials.accessToken)
        onProgress("账户授权成功，正在读取完整账户快照…")
        synchronizeAccount(account)
        onProgress("已同步 ${accounts.size} 个账户，正在并行加载合约规格、资金快照和行情…")
        val metadataLoaded = coroutineScope {
            val metadata = async {
                val loaded = withTimeoutOrNull(30_000) { hydrateContracts(); true } == true
                if (instruments.isEmpty()) withTimeoutOrNull(15_000) { searchInstruments("MES") }
                loaded
            }
            launch { withTimeoutOrNull(20_000) { refreshBalances() } }
            launch { connectMarket() }
            metadata.await()
        }
        val status = lock.withLock {
            if (!metadataLoaded && marketReady) problem = "账户已连接，部分合约规格加载超时；缺失规格的品种不可交易"
            if (accounts.isEmpty()) problem = "当前会话没有可访问的交易账户"
            connecting = false
            publish()
            problem
        }
        onProgress(status)
        startLatencyProbe(account)
        watched.forEach { startWatch(it) }
        reconcileRangeCharts()
        refreshQuoteWatch()
        startPreload()
        maintenance?.cancel()
        maintenance = scope.launch {
            while (isActive && !stopped) {
                delay(1_000)
                lock.withLock {
                    if (domTimeMs?.let { now() - it !in -5_000..15_000 } == true) {
                        domTimeMs = null
                        mutableOrderFlow.value = OrderFlowSnapshot(symbol = activeDom, connected = marketReady,
                            statusMessage = "盘口数据已过期，等待更新")
                    }
                    expireContinuousMatches()
                    val sampleTime = latencySampleAtMs
                    if (sampleTime != null && now() - sampleTime !in 0..LATENCY_VALID_MS) {
                        latencyMs = null
                        latencySampleAtMs = null
                        publish()
                    }
                }
                if (quoteWatchJob?.isActive != true && lock.withLock { quoteWatchSymbols.any { symbol ->
                    quoteWatchJobs[symbol]?.isActive != true && (symbol.isUnified() || continuousRoutes[symbol]?.spec?.tradeSymbol == null) &&
                        needsContinuousCheck(symbol, force = false)
                } }) refreshQuoteWatch()
                watched.map { it.first }.distinct().filter { it.isUnified() && needsContinuousCheck(it, false) }.forEach { alias ->
                    if (quoteWatchJobs[alias]?.isActive != true) quoteWatchJobs[alias] = scope.launch {
                        refreshContinuous(alias)
                        syncWatchQuotes()
                    }
                }
                val selected = watching
                if (selected != null && !selected.first.isUnified() && continuousJob?.isActive != true &&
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
                    catch (_: Exception) {
                        connected = false; marketReady = false; problem = "登录会话已失效，请重新打开官方登录页"; publish(); return@launch
                    }
                }
            }
        }
    }

    /** A small read-only request on the account socket; never measures order execution. */
    private fun startLatencyProbe(socket: TradovateSocket) {
        latencyJob?.cancel()
        if (latencyProbeSuppressed.value) return
        latencyJob = scope.launch {
            var delayMs = LATENCY_INTERVAL_MS
            while (isActive && !stopped && accountSocket === socket && connected) {
                val started = TimeSource.Monotonic.markNow()
                var rateLimited = false
                val measured = try {
                    withTimeout(5_000) { socket.probeUser(credentials.userId) }
                    started.elapsedNow().inWholeMilliseconds.coerceAtLeast(0)
                } catch (_: TimeoutCancellationException) {
                    null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    rateLimited = error is TradovateRemoteException && error.status in setOf(423, 429)
                    null
                }
                if (rateLimited) latencyProbeSuppressed.value = true
                lock.withLock {
                    if (accountSocket === socket && connected && !stopped) {
                        latencyMs = measured
                        latencySampleAtMs = measured?.let { now() }
                        publish()
                    }
                }
                if (rateLimited) return@launch
                delayMs = if (measured != null) LATENCY_INTERVAL_MS else (delayMs * 2).coerceAtMost(300_000L)
                delay(delayMs)
            }
        }
    }

    override suspend fun resynchronize() = commandLock.withLock {
        check(!stopped && connected) { "账户连接已断开，请先恢复连接" }
        val socket = checkNotNull(accountSocket)
        problem = "正在重新读取账户状态；不会重发交易指令"
        publish()
        synchronizeAccount(socket)
        hydrateContracts()
        watching?.takeIf { it.first in continuousRoutes }?.let { if (!usesContinuousPriceMatching(it.first)) refreshContinuous(it.first, force = true); startWatch(it) }
        refreshBalances()
        problem = "账户状态已重新同步"
        publish()
    }

    private suspend fun synchronizeAccount(account: TradovateSocket) = synchronizationLock.withLock {
        lock.withLock { synchronizing = true; queuedEvents.clear() }
        try {
        var snapshot = account.request("user/syncrequest", buildJsonObject {
            put("splitResponses", false)
            putJsonArray("entityTypes") {
                listOf("currency", "account", "cashBalance", "order", "orderVersion", "position", "fill", "fillPair", "fillFee", "contract", "orderStrategy", "orderStrategyLink", "accountRiskStatus", "userAccountAutoLiq").forEach { add(it) }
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
            book.snapshot(snapshot)
            financials.clear()
            financialRevision++
            queuedEvents.forEach(book::event)
            queuedEvents.clear()
            tradeFillTracker.baseline(book, authorizedAccounts, now())
            synchronizing = false
            connected = true
            reconcile(fullSnapshot = true)
            rebuild()
        }
        lock.withLock { scheduleHistoryDetails(invalidate = true) }
        } finally {
            withContext(NonCancellable) { lock.withLock {
                if (synchronizing) {
                    queuedEvents.forEach(book::event)
                    queuedEvents.clear()
                    tradeFillTracker.baseline(book, authorizedAccounts, now())
                    synchronizing = false
                    reconcile()
                    rebuild()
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
        rest("GET", "account/list")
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
            activeDom = null; subscribedDom = null; domTimeMs = null
            mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情重连，等待深度订阅")
        }
        try {
            lateinit var socket: TradovateSocket
            socket = TradovateSocket(wire.socket(credentials.hosts.marketUrl), scope, ::marketEvent) {
                marketReady = false; problem = "行情已断开，交易已暂停"; publish()
                mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情已断开，深度已清空")
                scope.launch { retireHistorySocket(socket); lock.withLock { if (!marketReady) resetRangeCharts() } }
                scheduleReconnect()
            }
            marketSocket = socket
            socket.authorize(token)
            lock.withLock { marketReady = true; problem = "已连接 · 服务器行情 · 净额持仓"; publish() }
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
        stopped = true
        connected = false; marketReady = false; problem = "已断开"
        mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情已断开，深度已清空")
        publish()
        latencyJob?.cancel(); maintenance?.cancel(); quoteWatchJob?.cancel(); continuousJob?.cancel(); reconnectJob?.cancel(); watchJobs.values.toList().forEach { it.cancel() }; metadataJob?.cancel(); balanceJob?.cancel(); recoveryJob?.cancel(); historyDetailsJob?.cancel()
        scope.launch {
            lock.withLock { resetRangeCharts() }
            val pendingReviews = lock.withLock { closeReviewJobs.values.toList().also { closeReviewJobs.clear() } }
            pendingReviews.forEach { it.cancel() }
            val pendingQuotes = lock.withLock { quoteWatchJobs.values.toList().also { quoteWatchJobs.clear() } }
            pendingQuotes.forEach { it.cancel() }
            pendingQuotes.joinAll()
            watchJobs.values.toList().joinAll()
            chartBackfillJobs.values.toList().forEach { it.cancelAndJoin() }
            lock.withLock { preloadJob }?.cancelAndJoin()
            runCatching { accountSocket?.close() }; marketSocket?.let { runCatching { it.close() }; retireHistorySocket(it) }
            cacheSaveJob?.cancelAndJoin()
            historyWrites.flush()
            saveCandleCache()
            wire.close(); scope.cancel()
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

    override suspend fun refreshContinuousQuotes(symbols: Set<String>) {
        val targets = symbols.filter { (it.startsWith("@") || it.isUnified()) && continuousRoutes.containsKey(it) }.distinct()
        val previousJobs = lock.withLock { targets.mapNotNull { quoteWatchJobs.remove(it) } }
        previousJobs.forEach { it.cancel() }; previousJobs.joinAll()
        if (watching?.first in targets) { continuousJob?.cancelAndJoin(); continuousJob = null }
        coroutineScope { targets.map { symbol -> async {
            refreshContinuous(symbol, force = true)
            // Each product can restart its own displayed chart without waiting for other products.
            if (usesContinuousPriceMatching(symbol) || symbol.isUnified()) watched.filter { it.first == symbol }.forEach { startWatch(it, forceRefresh = true) }
        } }.awaitAll() }
        syncWatchQuotes()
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
                for (symbol in quoteWatchSymbols) if (quoteWatchJobs[symbol]?.isActive != true) {
                    // Each row advances as soon as its own metadata is ready. Slow searches
                    // do not prevent already-loaded symbols from confirming their leader.
                    quoteWatchJobs[symbol] = scope.launch(HistoryRequestContext {
                        if (watching?.first == symbol) 0 else 2
                    }) {
                        if (instruments.none { it.symbol == symbol }) {
                            try { quoteDiscoverySlots.withPermit { withTimeout(20_000) { searchInstruments(symbol) } } }
                            catch (_: TimeoutCancellationException) { /* Keep the saved entry available for retry. */ }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { /* Other rows still load and subscribe independently. */ }
                        }
                        syncWatchQuotes()
                        if (symbol in continuousRoutes) {
                            if (symbol.isUnified() && watching?.first != symbol)
                                continuousResolutionSlots.withPermit { refreshContinuous(symbol) }
                            else refreshContinuous(symbol)
                        }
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
        val (wanted, already) = lock.withLock {
            val requested = quoteWatchSymbols + watched.map { it.first }
            val loaded = instruments.filterNot { it.isContinuous }.mapTo(HashSet()) { it.symbol }
            val names = (accountFlows.values.flatMap { flow ->
                flow.value.positions.map(Position::symbol) + flow.value.orders.map { it.request.symbol }
            } + instruments.filter { it.symbol in requested }.mapNotNull { it.priceSymbol }.filter { it in loaded }).toSet()
            names to subscribedQuotes.toSet()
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
                    subscribedQuotes.add(name)
                    if (mode == "RealTime") realTimeQuoteSymbols.add(name)
                }
                null
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { error }
        } } }.awaitAll() }
        failures.firstOrNull { it != null }?.let { throw it }
    }

    /** Initial and explicit resolution share the completed-day fingerprint. */
    suspend fun refreshContinuous(symbol: String, force: Boolean = false) {
        if (symbol.isUnified()) {
            val before = seriesVersion(symbol)
            val route = continuousRoutes[symbol]
            refreshUnified(symbol, force)
            val updated = continuousRoutes[symbol]
            val changed = before != seriesVersion(symbol) || route?.spec?.tradeSymbol != updated?.spec?.tradeSymbol ||
                (route?.validUntil == 0L && updated?.validUntil != 0L)
            if (changed) watched.filter { it.first == symbol }.forEach { startWatch(it, forceRefresh = before > 0) }
            return
        }
        if (usesContinuousPriceMatching(symbol)) {
            if (force) {
                val (generation, previousJob) = lock.withLock {
                    if (!needsContinuousCheck(symbol, force = true)) return
                    loginContinuousAttempts.add(symbol)
                    val next = (closeReviewGenerations[symbol] ?: 0L) + 1L
                    closeReviewGenerations[symbol] = next
                    next to closeReviewJobs.remove(symbol)
                }
                previousJob?.cancelAndJoin()
                val expired = lock.withLock { (continuousRoutes[symbol]?.validUntil ?: 0L) in 1..now() }
                if (expired) runCloseReview(symbol, generation, attempts = 1, manual = true)
                else priceResolutionSlots.withPermit { resolveDailyFingerprintMatch(symbol, generation) }
                return
            }
            // Order submission must not wait for an unrelated background review.
            if (!lock.withLock { needsContinuousCheck(symbol, force = false) }) return
        }
        val resolutionLock = lock.withLock { continuousLocks.getOrPut(symbol) { Mutex() } }
        resolutionLock.withLock {
            val permitted = lock.withLock {
                if (!needsContinuousCheck(symbol, force)) false else {
                    if (usesContinuousPriceMatching(symbol)) loginContinuousAttempts.add(symbol)
                    true
                }
            }
            if (!permitted) return@withLock
            try {
                (if (usesContinuousPriceMatching(symbol)) priceResolutionSlots else continuousResolutionSlots).withPermit {
                    if (usesContinuousPriceMatching(symbol)) {
                        val generation = lock.withLock { closeReviewGenerations[symbol] ?: 0L }
                        resolveDailyFingerprintMatch(symbol, generation)
                    } else resolveContinuous(symbol, force)
                }
            } catch (cancel: CancellationException) {
                if (!force) withContext(NonCancellable) { lock.withLock {
                    if (continuousRoutes[symbol]?.spec?.tradeSymbol == null) loginContinuousAttempts.remove(symbol)
                } }
                throw cancel
            }
        }
    }

    private fun needsContinuousCheck(symbol: String, force: Boolean): Boolean {
        if (!connected || !marketReady || stopped) return false
        val route = continuousRoutes[symbol] ?: return false
        if (force) return true
        if (symbol.isUnified() && route.validUntil > 0) return now() >= route.validUntil || now() < (route.checkedAt ?: 0)
        if (usesContinuousPriceMatching(symbol)) return symbol !in loginContinuousAttempts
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
        val rows = expires.keys.chunked(50).flatMap { ids ->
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
        require(!symbol.isUnified()) { "自动主力不允许手动绑定" }
        val productId = lock.withLock {
            check(connected && marketReady && !stopped) { "行情连接不可用" }
            requireNotNull(continuousRoutes[symbol]) { "连续合约尚未加载" }.productId
        }
        val months = listedMonths(symbol, productId, all = true)
        val time = now()
        return months.filter { it.expiry > time }.map { ContinuousContractOption(it.symbol, it.expiry) }
    }

    override suspend fun bindContinuousContract(symbol: String, contract: String) {
        require(!symbol.isUnified()) { "自动主力不允许手动绑定" }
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
        val previousJob = commandLock.withLock {
            lock.withLock {
                check(connected && marketReady && !stopped && marketSocket === socket) { "行情连接已变化，请重新选择" }
                val route = requireNotNull(continuousRoutes[symbol]) { "连续合约尚未加载" }
                check(selectedMonth(route) == month) { "合约月份信息已变化，请重新选择" }
                val spec = requireNotNull(contractSpecs[month.id]?.takeIf { it.symbol == contract }) { "合约规格不可用" }
                loginContinuousAttempts.add(symbol)
                closeReviewGenerations[symbol] = (closeReviewGenerations[symbol] ?: 0L) + 1L
                bindContinuousRoute(symbol, route, month, spec, now(), "手动绑定")
                closeReviewJobs.remove(symbol)
            }
        }
        previousJob?.cancelAndJoin()
        syncWatchQuotes()
    }

    /** Called with the state lock held. */
    private fun bindContinuousRoute(symbol: String, route: ContinuousRoute, month: MatchingMonth, spec: Instrument,
        checkedAt: Long, status: String) {
        continuousRoutes = continuousRoutes + (symbol to route.copy(spec = spec.copy(
            symbol = symbol, category = "连续合约", isContinuous = true, tradeSymbol = month.symbol,
            quoteSymbol = month.symbol, tradeSymbolStatus = status), checkedAt = checkedAt, validUntil = month.expiry))
        rebuild()
    }

    private suspend fun <T> readCandidate(read: suspend () -> T): T? = try { read() }
    catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }

    /** Compare the latest completed exchange-day close and volume. */
    private suspend fun resolveDailyFingerprintMatch(symbol: String, generation: Long) {
        val socket = marketSocket ?: return
        val route = lock.withLock { continuousRoutes[symbol] } ?: return
        lock.withLock {
            val current = continuousRoutes[symbol] ?: return
            if ((closeReviewGenerations[symbol] ?: 0L) != generation || current.productId != route.productId) return
            continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(
                tradeSymbolStatus = "正在比较上一交易日收盘价与成交量")))
            rebuild()
        }
        try {
            val (matched, months, validUntil) = withTimeoutOrNull(120_000) {
                val months = matchingMonths(symbol, route.productId)
                val ids = months.map(MatchingMonth::maturityId)
                val rows = (rest("GET", "tradingSession/ldeps?masterids=${ids.joinToString(",")}") as? JsonArray
                    ?: error("交易时段不可用")).map { it.jsonObject }
                val checkedAt = now()
                val sessions = ids.map { completedSessions(rows, it, checkedAt) }
                val first = sessions.firstOrNull().orEmpty()
                require(first.isNotEmpty() && sessions.all { it.firstOrNull()?.day == first.first().day }) { "候选月份的完整交易日不一致" }
                val dates = first.mapIndexed { index, session ->
                    val onDay = sessions.mapNotNull { it.getOrNull(index) }
                    session.copy(validUntil = onDay.minOf { it.validUntil },
                        refreshCompletedVolume = onDay.any { it.refreshCompletedVolume })
                }
                suspend fun read(date: CompletedSession, names: Set<String>, breakingTie: Boolean = false): Set<String> {
                    val reference = completedDailyData(symbol, date, requireClose = true)
                    val series = coroutineScope {
                        names.map { name -> async { name to readCandidate { completedDailyData(name, date, requireClose = true) } } }
                            .awaitAll().toMap()
                    }
                    require(!breakingTie || series.values.none { it == null }) { "无法用前一交易日区分候选月份" }
                    return matchingDailyFingerprints(reference, series)
                }
                var names = read(dates.first(), months.mapTo(linkedSetOf(), MatchingMonth::symbol))
                require(names.isNotEmpty()) { "上一交易日收盘价和成交量没有唯一候选" }
                if (names.size > 1) {
                    require(dates.size > 1 && sessions.all { it.getOrNull(1)?.day == dates[1].day }) { "无法用前一交易日区分候选月份" }
                    names = read(dates[1], names, breakingTie = true)
                }
                val name = requireNotNull(names.singleOrNull()) { "多个月份数据相同，无法唯一确定" }
                check(marketSocket === socket && marketReady && now() < dates.first().validUntil) { "核对期间交易时段或行情连接已变化" }
                Triple(months.single { it.symbol == name }, months, dates.first().validUntil)
            } ?: error("上一交易日日线查询超时")
            if (route.spec.tradeSymbol?.let { it != matched.symbol } == true) {
                val evidence = withTimeoutOrNull(45_000) { readClosedPriceEvidence(symbol, months, forceRollover = true) }
                requireNotNull(evidence) { "换月复核需要最近五根已收盘的 5 分钟 K 线中至少三根吻合" }
                applyClosedPriceEvidence(symbol, generation, evidence)
                return
            }
            commandLock.withLock {
                lock.withLock {
                    val current = continuousRoutes[symbol] ?: return
                    if (marketSocket !== socket || !marketReady || stopped || current.productId != route.productId ||
                        (closeReviewGenerations[symbol] ?: 0L) != generation) return
                    val target = requireNotNull(contractSpecs[matched.id]?.takeIf { it.symbol == matched.symbol }) { "匹配月份的合约规格已变化" }
                    val checkedAt = now()
                    check(checkedAt < validUntil) { "核对期间交易时段已变化" }
                    require(checkedAt < matched.expiry) { "匹配月份已到期" }
                    bindContinuousRoute(symbol, current, matched, target, checkedAt, "昨日收盘价与成交量匹配（非券商确认）")
                }
            }
            syncWatchQuotes()
            scheduleCloseReview(symbol, generation, months)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            dailyMatchFailed(symbol, generation, socket, route.productId, "上一交易日日线查询超时")
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            dailyMatchFailed(symbol, generation, socket, route.productId, safeMessage(error.message ?: "上一交易日日线不可用"))
        }
    }

    private suspend fun dailyMatchFailed(symbol: String, generation: Long, socket: TradovateSocket, productId: Long, reason: String) {
        lock.withLock {
            val current = continuousRoutes[symbol] ?: return
            if (marketSocket !== socket || !marketReady || stopped || current.productId != productId ||
                (closeReviewGenerations[symbol] ?: 0L) != generation) return
            val status = if (current.spec.tradeSymbol != null && now() < current.validUntil) "日线核对未完成，保留当前月份：$reason"
                else "月份待确认：$reason"
            continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(tradeSymbolStatus = status)))
            rebuild()
        }
    }

    private suspend fun readMatchingCloses(socket: TradovateSocket, symbol: String, window: ContinuousCloseWindow): List<Candle> {
        require(marketReady && marketSocket === socket && window.start >= 0) { "行情连接或核对时段已变化" }
        val load = ChartLoad(emptyList())
        preloadPage(symbol to window.frame, load, chartBackfillRange(window.start, window.end - 1),
            historyOnly = true, strictHistory = true)
        return lock.withLock {
            check(marketSocket === socket && marketReady && !load.failed && load.complete) { "已收盘 K 线响应不完整" }
            load.candles.filter { it.timeMs in window.start until window.end }
        }
    }

    private data class ClosedPriceEvidence(
        val socket: TradovateSocket,
        val productId: Long,
        val previous: String?,
        val month: MatchingMonth,
        val window: ContinuousCloseWindow,
    )

    /** One 1.8.6 comparison; never clears or modifies the currently bound route. */
    private suspend fun readClosedPriceEvidence(symbol: String, initialMonths: List<MatchingMonth>,
        forceRollover: Boolean = false): ClosedPriceEvidence? {
        val socket = marketSocket ?: return null
        val route = lock.withLock { continuousRoutes[symbol] } ?: return null
        check(marketReady && !stopped) { "行情连接不可用" }
        val previous = route.spec.tradeSymbol ?: route.spec.quoteSymbol
        val months = initialMonths.takeIf { it.isNotEmpty() && it.all { month -> now() < month.expiry } }
            ?: matchingMonths(symbol, route.productId)
        var window = continuousCloseWindow(now(), forceRollover || route.validUntil in 1..now())
        suspend fun evidence(): ContinuousCloseMatch {
            if (window.start < latestWeeklyOpen(now())) return ContinuousCloseMatch(null, false)
            val reference = readMatchingCloses(socket, symbol, window)
            val available = window.times.count { at -> reference.any { it.timeMs == at && it.close > 0 } }
            if (available < window.requiredCloses) return ContinuousCloseMatch(null, false)
            val dated = coroutineScope {
                months.map { month -> async {
                    val bars = if (window.rollover) readCandidate { readMatchingCloses(socket, month.symbol, window) }.orEmpty()
                        else readMatchingCloses(socket, month.symbol, window)
                    month.symbol to bars
                } }
                    .awaitAll().toMap()
            }
            check(continuousCloseWindow(now(), window.rollover) == window) { "核对期间出现新的已收盘 K 线" }
            return matchContinuousCloses(window, reference, dated, previous)
        }
        var result = evidence()
        if (!window.rollover && result.rollover) {
            window = continuousCloseWindow(now(), rollover = true)
            result = evidence()
        }
        val month = months.singleOrNull { it.symbol == result.month } ?: return null
        return ClosedPriceEvidence(socket, route.productId, previous, month, window)
    }

    /** Apply a review atomically against order submission and discard stale or superseded evidence. */
    private suspend fun applyClosedPriceEvidence(symbol: String, generation: Long, evidence: ClosedPriceEvidence): Boolean {
        val changed = commandLock.withLock {
            lock.withLock {
                val current = continuousRoutes[symbol] ?: return@withLock false
                val previous = current.spec.tradeSymbol ?: current.spec.quoteSymbol
                if (closeReviewGenerations[symbol] != generation || marketSocket !== evidence.socket || !marketReady || stopped ||
                    current.productId != evidence.productId || previous != evidence.previous) return@withLock false
                val checkedAt = now()
                if (checkedAt >= evidence.month.expiry || evidence.window.start < latestWeeklyOpen(checkedAt) ||
                    continuousCloseWindow(checkedAt, evidence.window.rollover) != evidence.window) return@withLock false
                val spec = contractSpecs[evidence.month.id]?.takeIf { it.symbol == evidence.month.symbol } ?: return@withLock false
                val label = if (evidence.window.rollover) "5m 换月复核" else "5m 收盘价匹配"
                bindContinuousRoute(symbol, current, evidence.month, spec, checkedAt, "$label（非券商确认）")
                true
            }
        }
        if (changed) {
            syncWatchQuotes()
        }
        return changed
    }

    /** Review a bound route at most five times; a failed review cannot remove the usable binding. */
    private suspend fun runCloseReview(symbol: String, generation: Long, attempts: Int, manual: Boolean,
        initialMonths: List<MatchingMonth> = emptyList()) {
        for (attempt in 1..attempts) {
            val active = lock.withLock {
                val current = continuousRoutes[symbol]
                if (closeReviewGenerations[symbol] != generation || current == null || stopped ||
                    (!manual && current.spec.tradeSymbol == null)) false else {
                    val status = if (current.spec.tradeSymbol == null) "正在按 1.8.6 已收盘 K 线核对"
                        else if (manual) "手动核对中，保留当前月份"
                        else "昨日数据已匹配，后台复核 $attempt/$attempts"
                    continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(tradeSymbolStatus = status)))
                    rebuild()
                    true
                }
            }
            if (!active) return
            val evidence = try {
                withTimeoutOrNull(45_000) {
                    priceResolutionSlots.withPermit {
                        withContext(HistoryRequestContext { if (manual || watching?.first == symbol) 1 else 2 }) {
                            readClosedPriceEvidence(symbol, initialMonths)
                        }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            if (evidence != null && applyClosedPriceEvidence(symbol, generation, evidence)) return
            if (attempt < attempts) delay(attempt * 5_000L)
        }
        lock.withLock {
            val current = continuousRoutes[symbol]
            if (closeReviewGenerations[symbol] == generation && current != null && !stopped) {
                val status = if (current.spec.tradeSymbol == null) "已收盘 K 线未能匹配，请手动刷新"
                    else if (manual) "手动核对未匹配，保留当前月份"
                    else "后台复核未匹配，保留昨日数据匹配月份"
                continuousRoutes = continuousRoutes + (symbol to current.copy(spec = current.spec.copy(tradeSymbolStatus = status)))
                rebuild()
            }
        }
    }

    private suspend fun scheduleCloseReview(symbol: String, expectedGeneration: Long, months: List<MatchingMonth>) {
        val job = lock.withLock {
            if ((closeReviewGenerations[symbol] ?: 0L) != expectedGeneration ||
                continuousRoutes[symbol]?.spec?.tradeSymbol == null || stopped) return
            val next = expectedGeneration + 1L
            closeReviewGenerations[symbol] = next
            closeReviewJobs.remove(symbol)?.cancel()
            scope.launch(start = CoroutineStart.LAZY) {
                try { runCloseReview(symbol, next, attempts = 5, manual = false, initialMonths = months) }
                finally {
                    withContext(NonCancellable) { lock.withLock {
                        if (closeReviewGenerations[symbol] == next) closeReviewJobs.remove(symbol)
                    } }
                }
            }.also { closeReviewJobs[symbol] = it }
        }
        job.start()
    }

    /** Keep the login/manual match until the contract expires or the user refreshes. */
    private fun expireContinuousMatches() {
        val time = now()
        var changed = false
        for ((symbol, route) in continuousRoutes) {
            if (!usesContinuousPriceMatching(symbol) ||
                (route.spec.tradeSymbol == null && route.spec.tradeSymbolStatus?.startsWith("收盘价匹配") != true)) continue
            if (time < route.validUntil) continue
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

    private suspend fun completedDailyData(symbol: String, session: CompletedSession, requireClose: Boolean,
        allowEmpty: Boolean = !requireClose): DailyFingerprint = volumeSlots.withPermit {
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        check(marketReady) { "行情尚未就绪" }
        val overflow = lock.withLock { earlyChartOverflow }
        val body = buildJsonObject {
            put("symbol", symbol)
            put("chartDescription", chartDescription(Timeframe.D1))
            put("timeRange", dailyVolumeRange(session))
        }
        val response = requestMarketChart(socket, body, priority = currentCoroutineContext()[HistoryRequestContext]?.priority ?: { 2 })
        val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
        try {
            require(response.str("mode") == null || response.str("mode") == "RealTime") { "日成交量行情权限或模式不可用" }
            require(!session.refreshCompletedVolume || response.str("mode") == "RealTime") { "核实交易日历末尾需要实时日线权限" }
            val collector = DailyVolumeHistory(session.day, allowEmpty = allowEmpty && response.str("mode") == "RealTime", requireClose = requireClose)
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
            return@withPermit DailyFingerprint(collector.confirmedClose ?: 0L, count)
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    ids.mapNotNull(::chartSubscriptionKey).forEach { volumeCharts.remove(it); discardedCharts.add(it) }
                    if (discardedCharts.size > 1024) discardedCharts.clear()
                }
                for (id in ids) withTimeoutOrNull(2_000) { runCatching {
                    socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) })
                    lock.withLock { retireHistoryLease(chartSubscriptionKey(id)) }
                } }
            }
        }
    }

    // Each product has one immutable decision, regardless of the number of chart tabs.
    private val plans = MutableStateFlow<Map<String, ContinuousConfig>>(emptyMap())
    private val recentReads = MutableStateFlow<Map<String, List<JsonObject>>>(emptyMap())
    private val rawEnvironment get() = credentials.environment.wire + "-" + credentials.hosts.market.replace('.', '_')
    private val historyWrites = HistoryWrites(scope)
    private var rawSources = SourceCandles(candleCacheStore, rawEnvironment, now, chartCacheCapacity,
        historyWrites, ::displayRange, ::limitedRange)
    private val directIds = MutableStateFlow<Map<String, RawIdentity>>(emptyMap())
    private val planKeyPrefix get() = "unified-v1-$rawEnvironment-"
    private fun rawId(symbol: String): RawIdentity? {
        val id = directIds.value[symbol] ?: return null
        if (id.contract != 0L) return id
        val plan = plans.value[symbol.drop(1) + "1!"]
        return id.copy(version = plan?.officialVersion ?: 1L)
    }

    override fun seriesVersion(symbol: String) = plans.value[symbol]?.version ?: 0L

    private val frameDetails = MutableStateFlow<Map<Pair<String,Timeframe>,JsonObject>>(emptyMap())
    private fun detail(symbol: String, frame: Timeframe, add: JsonObjectBuilder.() -> Unit) {
        val key = symbol to frame
        val values = buildJsonObject(add)
        frameDetails.update { all ->
            val kept = if (key !in all && all.size >= 48) all - all.keys.first() else all
            kept + (key to JsonObject(kept[key].orEmpty() + values))
        }
    }

    override fun historyPageState(symbol: String, frame: Timeframe, regular: Boolean, attempted: Long?,
        awaiting: Boolean, earliest: Long?, count: Int, limited: Boolean, stop: String, next: Long?, hits: Int) {
        if (!symbol.isUnified()) return
        detail(symbol,frame) {
            put("session",if (regular) "RTH" else "ETH"); put("attempted",attempted)
            put("awaitingBoundary",awaiting); put("viewportLimited",limited)
            put("displayEarliest",earliest); put("displayCount",count); put("nextBefore",next)
            put("pageStatus",stop); put("pageCacheHits",hits)
        }
    }

    override fun continuousDiagnostics(symbol: String): String? {
        if (!symbol.isUnified()) return null
        val plan = plans.value[symbol]
        return buildJsonObject {
            put("symbol", symbol)
            putJsonArray("frames") {
                for ((key,info) in frameDetails.value.filterKeys { it.first == symbol }) {
                    val bars = history[key].orEmpty()
                    addJsonObject {
                        put("frame",key.second.id); put("session","ETH")
                        put("earliest",bars.firstOrNull()?.timeMs); put("latest",bars.lastOrNull()?.timeMs)
                        put("residentBars",bars.size); put("lastDiskWriteMs",historyWrites.lastWriteMs)
                        info.forEach { (name,value) -> put(name,value) }
                    }
                }
            }
            val route = continuousRoutes[symbol]
            put("status", route?.spec?.tradeSymbolStatus)
            put("nextCheckAt", route?.let { if (it.validUntil > 0) it.validUntil else it.checkedAt?.plus(60_000) })
            put("executionAuthorized", plan != null && plan.live(now()) && market.value.tradingReady &&
                route?.spec?.tradeSymbol == plan.main.symbol && route.productId == plan.product.id &&
                now() < route.validUntil && contractSpecs[plan.main.id]?.symbol == plan.main.symbol &&
                plan.main.symbol in subscribedQuotes && plan.main.symbol in realTimeQuoteSymbols && fresh(quotes[plan.main.symbol]))
            if (plan != null) {
                put("lastCompletedDay", plan.verification.day)
                put("calendarLastDay", plan.calendarLastDay)
                put("publishedSessionCount", plan.publishedSessions)
                put("nextSessionPublished", plan.publishedSessions == 3)
                put("nextSessionConsistent", plan.effective != null)
                put("calendarTail", plan.calendarTail)
                put("mainVerified", plan.current(now()) && (route?.validUntil ?: 0) > now())
                put("boundaryState", when {
                    plan.boundary == null -> "UNVERIFIED"
                    !plan.ready -> "OFFSET_PENDING"
                    else -> "READY"
                })
                plan.boundaryCheck?.let { put("historyCalendar", Json.encodeToJsonElement(BoundaryCheck.serializer(), it)) }
                put("official", plan.product.official)
                put("config", Json.encodeToJsonElement(ContinuousConfig.serializer(), plan))
                put("priceScale", 1_000_000)
                put("reads", JsonArray(recentReads.value[symbol].orEmpty()))
                putJsonArray("bars") {
                    history.filterKeys { it.first == symbol }.forEach { (key, bars) ->
                        val cut = plan.cut(key.second)
                        bars.forEach { bar ->
                            val historical = bar.timeMs < cut
                            val mixed = historical && key.second.isDaily && key.second != Timeframe.D1 &&
                                dailyBucket(cut, key.second) == bar.timeMs
                            val original = if (historical && !mixed) plan.offset?.let { bar.translate(-it) } else bar
                            addJsonObject {
                                put("frame", key.second.id)
                                put("source", if (mixed) "D1:${plan.product.official}+${plan.main.symbol}"
                                    else if (historical) plan.product.official else plan.main.symbol)
                                if (!mixed && original != null) put("raw", Json.encodeToJsonElement(Candle.serializer(), original))
                                put("display", Json.encodeToJsonElement(Candle.serializer(), bar))
                            }
                        }
                    }
                }
            }
        }.toString()
    }

    private suspend fun savePlan(value: ContinuousConfig) {
        try { candleCacheStore?.write(planKeyPrefix + value.product.id, Json.encodeToString(ContinuousConfig.serializer(), value)) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* cache is optional */ }
    }

    private suspend fun restorePlan(id: Long, alias: String): ContinuousConfig? = try {
        candleCacheStore?.read(planKeyPrefix + id)?.let { Json.decodeFromString(ContinuousConfig.serializer(), it) }?.takeIf {
            it.environment == rawEnvironment && it.product.id == id && it.product.symbol == alias &&
                it.main in it.candidates && it.candidates.size == 3 && it.volumes.size == 3 &&
                it.volumes.all { n -> n >= 0 } && it.volumes.max() > 0 && it.volumes.count { n -> n == it.volumes.max() } == 1 &&
                it.volumes[it.candidates.indexOf(it.main)] == it.volumes.max() && it.validUntil <= it.main.safeUntil &&
                it.validCalendar() && it.main.id > 0 && it.candidates.map { c -> c.id }.distinct().size == 3 &&
                it.main.symbol != it.product.official && it.boundary?.let { d -> d.close <= it.verification.close } != false &&
                (it.offset == null || it.ready && it.reference!! < it.boundary!!.day &&
                    checkedAdd(it.officialClose!!, it.offset) == it.mainClose)
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

    private suspend fun unifiedLock(alias: String) = lock.withLock { continuousLocks.getOrPut(alias) { Mutex() } }

    private fun ContinuousConfig.routeStatus(): String = when {
        calendarTail -> if (publishedSessions == 3) "时段不一致 · 只读" else "时段待核实 · 只读"
        !live(now()) -> "休市 · 只读"
        else -> issue ?: "上一完整交易日成交量确认"
    }

    // An event wakes the existing watch loop. It can never grant trading permissions.
    private fun calendarChanged(alias: String) {
        val route = continuousRoutes[alias] ?: return
        if (route.validUntil <= 0) return
        continuousRoutes = continuousRoutes + (alias to route.copy(checkedAt = null, validUntil = 0,
            spec = route.spec.copy(tradeSymbol = null, tradeSymbolStatus = "交易时段复核中 · 只读")))
        rebuild()
    }

    private fun dailyEvidence(raw: SourceCandles): DailyRead = { name, start, end ->
        val bars = limitedRange(name, Timeframe.D1, start, end).candles
        rawId(name)?.let { raw.save(it, Timeframe.D1, bars, CandleHistorySpan(start, end)) }
        bars
    }

    // Called under lock. Never discard the dated or official source history.
    private fun invalidateDerived(alias: String) {
        history = history.filterKeys { it.first != alias }
        recentReads.update { it - alias }
        frameDetails.update { all -> all.filterKeys { it.first != alias } }
        regularSeries.keys.removeAll { it.first == alias }
        regularDirty.keys.removeAll { it.first == alias }
        regularRetryAt.keys.removeAll { it.first == alias }
        mutableRegularHistory.value = mutableRegularHistory.value.filterKeys { it.first != alias }
        wakePreload()
    }

    private suspend fun refreshUnified(alias: String, force: Boolean) {
        val socket = marketSocket ?: return
        unifiedLock(alias).withLock {
            val route = continuousRoutes[alias] ?: return
            if (!needsContinuousCheck(alias, force) && route.checkedAt != null) return
            val id = route.productId
            val previous = plans.value[alias] ?: restorePlan(id, alias)
            try {
                val product = lock.withLock { requireNotNull(book.item("product", id)) }
                val exchangeId = requireNotNull(product.long("exchangeId")) { "缺少交易所身份" }
                val exchange = previous?.product?.takeIf { it.exchangeId == exchangeId }?.exchange ?: run {
                    val mutex = lock.withLock { metadataEntityLocks.getOrPut("exchange" to exchangeId) { Mutex() } }
                    mutex.withLock {
                        val row = lock.withLock { book.item("exchange",exchangeId) }
                            ?: rest("GET", "exchange/item?id=$exchangeId").jsonObject
                        require(row.long("id") == exchangeId)
                        val name = requireNotNull(row.str("name"))
                        lock.withLock { book.apply("exchange",row) }
                        name
                    }
                }
                val spec = FuturesProductSpecRegistry.resolve(product, exchange)
                require(spec.symbol == alias)
                val raw = rawSources
                val next = if (previous != null && previous.current(now()) && previous.product == spec &&
                    !previous.calendarTail && previous.boundary != null &&
                    (route.validUntil > now() || (route.checkedAt == null && plans.value[alias] == null))) previous else withTimeout(65_000) {
                    // Reuse hydrated contract identities only for a complete, unambiguous batch.
                    MainContractResolver({ path ->
                        val known = if (path.startsWith("contract/ldeps?masterids=")) lock.withLock {
                            val ids = path.substringAfter('=').split(',').map { it.toLong() }
                            val rows = book.list("contract").filter { it.long("contractMaturityId") in ids }
                            if (ids.all { key -> rows.count { it.long("contractMaturityId") == key } == 1 })
                                JsonArray(rows) else null
                        } else null
                        known ?: rest("GET",path)
                    }, { name, session ->
                        completedDailyData(name, session, requireClose = false, allowEmpty = false).volume
                    }, raw, dailyEvidence(raw)).resolve(spec, rawEnvironment, now(), previous)
                }
                hydrateContracts(listOf(next.main.id))
                val confirmed = if (previous != null && previous.main.id != next.main.id && previous.ready) {
                    // An inconclusive comparison isolates old official data. Never probe years of expired months.
                    val compatible = try {
                        withTimeoutOrNull(8_000) {
                            val end = previous.boundary!!.stamp
                            val start = end - 15 * DAY_MS_FUTURES
                            val prior = raw.snapshot(previous.officialKey(), Timeframe.D1).candles.filter { it.timeMs in start until end }
                            prior.size >= 3 && compatibleOfficial(prior,
                                limitedRange(spec.official, Timeframe.D1, start, end).candles)
                        } == true
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                    if (compatible) next.copy(officialVersion = previous.officialVersion) else next
                } else if (force && next.boundary != null && previous?.main == next.main && previous.boundary != null) {
                    try { verifyCloses(next, raw, recheck = true) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { next.copy(issue = "历史价格基准复核失败，保留上次有效行情") }
                } else next
                lock.withLock {
                    if (marketSocket !== socket || stopped || !marketReady || rawSources !== raw) return
                    val main = confirmed.main
                    val actual = requireNotNull(contractSpecs[main.id])
                    val contract = requireNotNull(book.item("contract", main.id))
                    val maturity = requireNotNull(book.item("contractMaturity", main.maturityId))
                    require(confirmed.current(now()) && actual.symbol == main.symbol &&
                        actual.tickSize == spec.tick && actual.futures?.productCode == spec.root &&
                        contract.str("name") == main.symbol && contract.long("contractMaturityId") == main.maturityId &&
                        maturity.long("productId") == id && maturity.long("expirationMonth") == main.ym.toLong() &&
                        maturity.str("expirationDate")?.let(::timestamp) == main.expiry &&
                        contractSpecs.filterValues { it.symbol == main.symbol }.keys.singleOrNull() == main.id) { "主力交易身份未核实" }
                    val before = plans.value[alias] ?: previous
                    if (before != null && before.officialVersion != confirmed.officialVersion) {
                        history = history.filterKeys { it.first != spec.official }
                        cachedHistory.keys.removeAll { it.first == spec.official }
                        dirtyHistory.keys.removeAll { it.first == spec.official }
                        watched.filter { it.first == spec.official }.forEach { startWatch(it, forceRefresh = true) }
                    }
                    if (before != null && before.version != confirmed.version) {
                        invalidateDerived(alias)
                    }
                    plans.update { it + (alias to confirmed) }
                    val shown = actual.copy(symbol = alias, category = "连续期货", isContinuous = true,
                        tradeSymbol = main.symbol.takeIf { confirmed.live(now()) },
                        quoteSymbol = main.symbol, tradeSymbolStatus = confirmed.routeStatus())
                    continuousRoutes = continuousRoutes + (alias to ContinuousRoute(id, shown, now(), confirmed.refreshAt))
                    if (problem.startsWith("$alias · ")) problem = ""
                    rebuild()
                }
                if (previous != confirmed) savePlan(confirmed)
            } catch (cancel: CancellationException) {
                if (cancel !is TimeoutCancellationException) throw cancel
                denyUnified(alias, previous, "日行情核实超时，请重试")
            } catch (error: Exception) {
                val reason = error.message?.takeIf { message -> message.length < 54 && message.all { it in '一'..'龥' || it.isDigit() || it == '，' } }
                denyUnified(alias, previous, reason ?: "产品、月份、交易日历或日行情未核实")
            }
        }
    }

    private suspend fun denyUnified(alias: String, previous: ContinuousConfig?, message: String) = lock.withLock {
        val route = continuousRoutes[alias] ?: return@withLock
        val last = previous?.takeIf { it.product.id == route.productId && it.environment == rawEnvironment &&
            it.product.symbol == alias && it.product.tick == route.spec.tickSize && it.checkedAt <= now() }
        if (last != null) plans.update { it + (alias to last) }
        val quote = last?.main?.takeIf { contractSpecs[it.id]?.symbol == it.symbol }?.symbol
        continuousRoutes = continuousRoutes + (alias to route.copy(checkedAt = now(), validUntil = 0,
            spec = route.spec.copy(tradeSymbol = null, quoteSymbol = quote,
                tradeSymbolStatus = if (quote == null) message else "主力未核实 · 只读 · $message")))
        problem = "$alias · $message"
        rebuild()
    }

    private suspend fun verifyCloses(plan: ContinuousConfig, raw: SourceCandles, recheck: Boolean): ContinuousConfig {
        val end = requireNotNull(plan.boundary).stamp
        val from = end - 15 * DAY_MS_FUTURES
        val (actual,official) = coroutineScope {
            val dated = async { raw.read(plan.datedKey(),Timeframe.D1,from,end,refresh = recheck).candles }
            val reference = if (recheck) limitedRange(plan.product.official,Timeframe.D1,from,end).candles
                else raw.read(plan.officialKey(),Timeframe.D1,from,end).candles
            dated.await() to reference
        }
        require(official.isNotEmpty()) { "官方连续历史不可用" }
        val adjusted = plan.withCloses(official, actual)
        if (!recheck) return adjusted
        val old = raw.snapshot(plan.officialKey(), Timeframe.D1).candles.filter { it.timeMs in from until end }
        val compatible = compatibleOfficial(old, official)
        val changed = !compatible || plan.offset != adjusted.offset || plan.reference != adjusted.reference
        val result = adjusted.copy(officialVersion = plan.officialVersion + if (compatible) 0 else 1,
            version = plan.version + if (changed) 1 else 0)
        raw.save(result.officialKey(), Timeframe.D1, official, CandleHistorySpan(from, end))
        return result
    }

    private val retryAfter = mutableMapOf<String, Long>()

    /** Retry only the historical pair. This cannot refresh or extend a live trading decision. */
    private suspend fun retryBoundary(symbol: String, expected: ContinuousConfig) {
        val socket = marketSocket ?: return
        val raw = rawSources
        unifiedLock(symbol).withLock {
            if (plans.value[symbol] != expected || !expected.current(now()) || expected.ready) return
            val allowed = lock.withLock {
                val time = now()
                if (time < (retryAfter[symbol] ?: 0) || time >= (continuousRoutes[symbol]?.validUntil ?: 0)) false
                else { retryAfter[symbol] = time + 30_000; true }
            }
            if (!allowed) return
            val updated = withTimeoutOrNull(45_000) {
                val c = if (expected.boundary != null) expected else {
                    val ids = expected.candidates.joinToString(",") { it.maturityId.toString() }
                    val sessions = try {
                        val rows = rest("GET", "tradingSession/ldeps?masterids=$ids").jsonArray.map { it.jsonObject }
                        expected.candidates.map { tradingDays(rows, it.maturityId) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { expected.candidates.map { emptyList() } }
                    LatestRollBoundary({ rest("GET", it) }, dailyEvidence(raw), raw).resolve(expected, sessions, now())
                }
                if (c.boundary == null || c.ready) c else try {
                    verifyCloses(c, raw, recheck = expected.boundary != null)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { c.copy(issue = "共同交易日收盘价差未核实") }
            } ?: return
            val next = if (updated.ready) updated.copy(version = expected.version + 1) else updated
            lock.withLock {
                val route = continuousRoutes[symbol] ?: return
                if (marketSocket !== socket || stopped || !marketReady || raw !== rawSources ||
                    plans.value[symbol] != expected || !expected.current(now()) || now() >= route.validUntil) return
                if (next.ready) {
                    invalidateDerived(symbol)
                    retryAfter.remove(symbol)
                    if (problem.startsWith("$symbol · ")) problem = ""
                }
                plans.update { it + (symbol to next) }
                continuousRoutes = continuousRoutes + (symbol to route.copy(spec = route.spec.copy(tradeSymbolStatus = next.routeStatus())))
                rebuild()
            }
            savePlan(next)
            if (next.ready) watched.filter { it.first == symbol }.forEach { startWatch(it, forceRefresh = true) }
        }
    }

    override suspend fun retryHistoricalEvidence(symbol: String) {
        val c = plans.value[symbol] ?: return
        if (!c.ready && c.current(now())) {
            lock.withLock { retryAfter.remove(symbol) }
            retryBoundary(symbol,c)
        }
    }

    private suspend fun planFor(symbol: String, frame: Timeframe, from: Long): ContinuousConfig {
        refreshUnified(symbol, false)
        return unifiedLock(symbol).withLock {
            val c = requireNotNull(plans.value[symbol]?.takeIf { it.current(now()) && continuousRoutes[symbol]?.productId == it.product.id &&
                (continuousRoutes[symbol]?.validUntil ?: 0) > now() }) { "当前主力未核实" }
            if (c.ready || c.boundary == null || from >= c.cut(frame)) return@withLock c
            val raw = rawSources
            val result = try { verifyCloses(c, raw, false) }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                c.copy(issue = if (error.message == "官方连续历史不可用") "官方连续历史不可用" else "共同交易日收盘价差未核实")
            }
            lock.withLock {
                check(raw === rawSources && plans.value[symbol] == c && c.current(now()))
                plans.update { it + (symbol to result) }
                val route = continuousRoutes.getValue(symbol)
                continuousRoutes = continuousRoutes + (symbol to route.copy(spec = route.spec.copy(
                    tradeSymbolStatus = result.routeStatus())))
                rebuild()
            }
            if (result.ready) savePlan(result)
            result
        }
    }

    private suspend fun unifiedHistory(symbol: String, frame: Timeframe, start: Long, end: Long): HistoricalRangeResult {
        if (symbol !in continuousRoutes) searchInstruments(symbol)
        val c = planFor(symbol, frame, start)
        if (c.boundary == null && end <= c.cut(frame)) {
            if (c.previous?.referenceDate?.let { it <= c.verification.day } == true) retryBoundary(symbol, c)
            detail(symbol,frame) { put("stop","BOUNDARY_PENDING"); put("awaitingBoundary",true) }
            return HistoricalRangeResult(emptyList(), c.issue ?: "历史分界未核实", cacheable = false, awaitingBoundary = true,
                stopReason = "BOUNDARY_PENDING")
        }
        val raw = rawSources
        detail(symbol,frame) {
            put("stage","READ_SOURCES"); put("from",start); put("until",end)
            put("main",c.main.symbol); put("official",c.product.official)
            put("boundary",c.boundary?.day); put("offset",c.offset)
        }
        val trace = PageTrace()
        val result = try { withContext(trace) { ContinuousSeriesComposer(raw).compose(c, frame, start, end) } }
        catch (e: Exception) {
            recentReads.update { it + (symbol to (it[symbol].orEmpty() + buildJsonObject {
                put("from", start); put("until", end); put("frame", frame.id)
                put("failure", when (e) {
                    is TimeoutCancellationException -> "TIMEOUT"
                    is CancellationException -> "CANCELLED"
                    is TradovateRemoteException -> "BROKER_${e.status}"
                    else -> "INCOMPLETE"
                })
            }).takeLast(48)) }
            throw e
        }
        currentCoroutineContext().ensureActive()
        check(raw === rawSources && plans.value[symbol]?.version == c.version && c.current(now())) { "合约或历史价格基准已更新" }
        recentReads.update { it + (symbol to (it[symbol].orEmpty() + result.traces + buildJsonObject {
            put("from", start); put("until", end); put("frame", frame.id)
            put("warning", result.warning); put("shownBars", result.rows.size)
        }).takeLast(48)) }
        detail(symbol,frame) {
            put("stage","MERGED"); put("from",start); put("until",end); put("cacheHits",result.hits)
            put("outcome",if (result.reason != null && result.rows.isNotEmpty()) "PARTIAL" else result.reason ?: "WINDOW_COMPLETE")
            put("sourceFrame",if (frame.isDaily) Timeframe.D1.id else frame.id)
            put("parameters",chartDescription(if (frame.isDaily) Timeframe.D1 else frame))
            put("batches",JsonArray(trace.batches)); put("sources",JsonArray(result.traces))
            put("accepted",result.rows.size); put("nextBefore",result.next ?: start)
            put("stop",result.reason ?: "WINDOW_COMPLETE"); put("budgetExhausted",result.reason == "BUDGET_EXHAUSTED")
        }
        return HistoricalRangeResult(result.rows,result.warning,result.reason == null,result.stats,
            awaitingBoundary = result.reason == "BOUNDARY_PENDING", stopReason = result.reason ?: "WINDOW_COMPLETE",
            nextBefore = result.next,cacheHits = result.hits)
    }

    private fun derivedCache(c: ContinuousConfig, regular: Boolean) = CandleCache(candleCacheStore,
        "tradovate-derived-$rawEnvironment-${c.product.id}-${c.main.id}-${c.version}-${c.officialVersion}-${c.offset}-$regular",
        chartCacheCapacity.coerceIn(6_000, 50_000), allowSigned = true)

    private suspend fun startUnified(series: Pair<String, Timeframe>, owner: Job, forceRefresh: Boolean) {
        val (symbol, frame) = series
        val socket = marketSocket ?: return
        val started = TimeSource.Monotonic.markNow()
        var shown = false
        fun published() {
            if (shown) return
            shown = true
            detail(symbol,frame) { put("stage","PUBLISHED"); put("firstPublishMs",started.elapsedNow().inWholeMilliseconds) }
        }
        detail(symbol,frame) { put("stage","DISCOVERY"); put("firstPublishMs",null as Long?) }
        if (symbol !in continuousRoutes) searchInstruments(symbol)
        val key = series
        val product = continuousRoutes[symbol]?.productId ?: run {
            detail(symbol,frame) { put("stop","PRODUCT_UNRESOLVED") }
            return
        }
        val warm = (plans.value[symbol] ?: restorePlan(product,symbol))?.takeIf {
            it.product.id == product && it.current(now()) && it.ready && it.environment == rawEnvironment
        }
        // A cached display never installs an execution route or changes live authorization.
        if (warm != null) {
            val bars = history[key]?.takeIf { it.isNotEmpty() } ?: derivedCache(warm,false).read(key,now())
            lock.withLock {
                if (bars.isNotEmpty() && !stopped && marketSocket === socket && owner.isActive && series in watched &&
                    warm.current(now()) && plans.value[symbol]?.let { it == warm } != false) {
                    if (history[key].isNullOrEmpty()) history = history + (key to bars)
                    detail(symbol,frame) { put("warmBars",bars.size); put("cacheReadMs",started.elapsedNow().inWholeMilliseconds) }
                    publish()
                    published()
                }
            }
        }
        detail(symbol,frame) { put("stage","VERIFY_MAIN") }
        refreshUnified(symbol, false)
        val c = plans.value[symbol]?.takeIf { continuousRoutes[symbol]?.productId == it.product.id }
        if (c == null) {
            detail(symbol,frame) { put("stop","MAIN_UNVERIFIED") }
            return
        }
        val version = c.version
        val capacity = chartCacheCapacity.coerceIn(6_000, 50_000)
        val sourceFrame = if (frame.isDaily) Timeframe.D1 else frame
        fun valid() = !stopped && marketSocket === socket && series in watched && owner.isActive &&
            plans.value[symbol]?.version == version
        val cached = history[key]?.takeIf { it.isNotEmpty() } ?: derivedCache(c, false).read(key, now())
        lock.withLock {
            if (!valid()) return
            if (!forceRefresh && c.live(now()) && charts.values.any { it.page.series == series && it.page.basis == version && !it.page.load.failed }) return
            if (cached.isNotEmpty()) { history = history + (key to cached); publish(); published() }
            val inactive = history.keys.filter { it.first.isUnified() && it !in watched }
            if (inactive.size > 16) history = history - inactive.dropLast(16).toSet()
        }
        val live = c.live(now()) && continuousRoutes[symbol]?.spec?.tradeSymbol == c.main.symbol
        scope.launch { syncWatchQuotes() }
        if (live || lock.withLock { charts.values.any { it.page.series == series } }) chartWatchLock.withLock {
            if (!valid()) return
            withContext(NonCancellable) {
                cancelCharts(socket, series = series)
                if (live && valid()) try {
                    requestChart(socket, ChartPage(series,ChartLoad(emptyList()),now(),liveOnly = true,
                        historyOnly = false,sourceSymbol = c.main.symbol,basis = version),
                        buildJsonObject { put("asMuchAsElements",1) },owner)
                } catch (e: TradovateRemoteException) {
                    if (e.status == 0) throw e
                    detail(symbol,frame) { put("liveError",historyFailure(e)) }
                }
            }
        }
        if (!c.current(now()) || (continuousRoutes[symbol]?.validUntil ?: 0) <= now()) return
        // A weekend can exceed the entire first intraday window.
        var before = if (live) now() else minOf(now(), if (frame.isDaily) c.verification.stamp + DAY_MS_FUTURES else c.verification.close)
        var first = cached.isEmpty()
        var count = cached.size
        val floor = chartHistoryFloor(frame, before, CHART_BARS)
        val gap = cached.lastOrNull()?.timeMs
        val cap = if (cached.size >= CHART_BARS) capacity else CHART_BARS
        val progress = HistoryProgress { rows ->
            lock.withLock {
                if (valid() && rows.isNotEmpty()) {
                    val old = history[key].orEmpty()
                    val joined = mergeCandleHistory(rows,old,maxOf(cap,old.size))
                    if (joined.size > old.size) {
                        history = history + (key to joined)
                        publish()
                        published()
                    }
                }
            }
        }
        for (page in 0 until MAX_FRESH_HISTORY_PAGES) {
            if (!valid()) return
            val need = if (first) INITIAL_VISIBLE_BARS else (CHART_BARS - count).coerceAtLeast(1)
            val span = minOf(180 * DAY_MS_FUTURES, frame.millis * need * if (page <= 1) 1L else 2L)
            var start = if (page == 0 && gap != null) maxOf(floor, gap) else maxOf(floor, before - span)
            if (c.boundary == null || first && before > c.cut(sourceFrame)) start = maxOf(start, c.cut(sourceFrame))
            if (frame.isDaily && frame != Timeframe.D1) start = dailyBucket(start / DAY_MS_FUTURES * DAY_MS_FUTURES, frame)
            else if (start != gap && start != c.cut(sourceFrame)) start -= start % frame.millis
            if (start >= before) break
            detail(symbol,frame) { put("stage","REQUEST"); put("from",start); put("until",before) }
            val response = withContext(progress) { unifiedHistory(symbol, frame, start, before) }
            val merged = lock.withLock {
                if (!valid()) return
                val old = history[key].orEmpty()
                val joined = mergeCandleHistory(response.candles, old, if (cached.size >= CHART_BARS) capacity else maxOf(CHART_BARS, old.size))
                history = history + (key to joined)
                if (frame == Timeframe.M1 || frame == Timeframe.ofSeconds(1))
                    updateRegular(symbol, frame, joined, joined, reseed = true)
                if (response.warning != null) problem = "$symbol · ${response.warning}"
                publish()
                joined
            }
            count = merged.size
            if (count > 0) published()
            detail(symbol,frame) {
                put("stage",if (count > 0) "PUBLISHED" else "EMPTY")
                put("chartBars",count)
                put("initialStop",when {
                    !response.cacheable -> response.stopReason
                    count >= CHART_BARS -> "TARGET_REACHED"
                    c.boundary == null && start <= c.cut(sourceFrame) -> "BOUNDARY_PENDING"
                    page+1 == MAX_FRESH_HISTORY_PAGES -> "BUDGET_EXHAUSTED"
                    else -> "WINDOW_COMPLETE"
                })
            }
            if (response.cacheable && response.candles.isNotEmpty())
                plans.value[symbol]?.takeIf { it.version == version }?.let { snapshot ->
                    historyWrites.save("${snapshot.version}-${snapshot.offset}-false",derivedCache(snapshot,false),
                        key,CandleHistorySpan(start,before),response.candles,now())
                }
            if (!response.cacheable || count >= CHART_BARS || start <= floor ||
                (c.boundary == null && start <= c.cut(sourceFrame)) || (page >= 2 && response.candles.isEmpty())) break
            first = false
            before = if (page == 0 && gap != null) cached.first().timeMs else start
        }
        // One deferred retry per visible demand, never a calendar polling loop.
        val pending = plans.value[symbol] ?: return
        if (valid() && !pending.ready && pending.issue != null &&
            pending.previous?.referenceDate?.let { it <= pending.verification.day } == true) {
            delay(2_000)
            if (valid()) retryBoundary(symbol, pending)
        }
    }


    private fun validateContinuous(request: OrderRequest) {
        require(!request.symbol.isUnified()) { "连续合约不能直接下单" }
        require(!request.symbol.startsWith("@")) { "连续合约不能直接下单，请等待主力合约解析" }
        val source = request.sourceSymbol ?: return
        val route = continuousRoutes[source] ?: errorArgument("连续合约映射尚未加载")
        if (source.isUnified()) {
            val plan = requireNotNull(plans.value[source]) { "尚未核实真实主力" }
            val id = plan.executionId(request.symbol, now())
            require(plan.product.id == route.productId && contractSpecs[id]?.symbol == request.symbol &&
                contractSpecs.filterValues { it.symbol == request.symbol }.keys.singleOrNull() == id &&
                request.symbol in realTimeQuoteSymbols && fresh(quotes[request.symbol])) { "主力合约编号或实时行情未核实" }
        }
        if (usesContinuousPriceMatching(source)) {
            val selected = route.spec.tradeSymbol
            require(selected != null && route.checkedAt?.let { it in 0..now() } == true &&
                now() < route.validUntil) { "连续合约月份未匹配或已到期，请点击行情更新" }
            require(selected in subscribedQuotes && selected in realTimeQuoteSymbols && fresh(quotes[selected])) { "匹配月份的实时 Bid/Ask 不可用或已过期" }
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
                            val root = product.str("name")
                            if (root != null && Regex("[A-Z0-9]{1,16}").matches(root)) {
                                val symbol = "@$root"
                                val productId = requireNotNull(product.long("id"))
                                if (product.long("exchangeId") != null && !spec.symbol.startsWith("@")) {
                                    val alias = "${root}1!"
                                    val known = continuousRoutes[alias]
                                    if (known == null) continuousRoutes = continuousRoutes + (alias to ContinuousRoute(
                                        productId, spec.copy(symbol = alias, category = "连续期货", isContinuous = true,
                                            tradeSymbolStatus = "等待主力成交量核实")))
                                    if (known != null && known.productId != productId) {
                                        continuousRoutes = continuousRoutes + (alias to ContinuousRoute(-1,
                                            known.spec.copy(tradeSymbol = null, quoteSymbol = null, tradeSymbolStatus = "产品身份冲突")))
                                    } else directIds.update { it + (spec.symbol to RawIdentity(spec.symbol, productId, id)) +
                                        (symbol to RawIdentity(symbol, productId, 0, 1)) }
                                }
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

    private suspend fun refreshBalance(accountId: Long) = balanceSlots.withPermit {
        try {
            val revision = lock.withLock {
                if (stopped || accountId !in authorizedAccounts) return@withPermit
                financialRevision
            }
            val snapshot = rest("POST", "cashBalance/getcashbalancesnapshot", buildJsonObject { put("accountId", accountId) }).jsonObject
            lock.withLock {
                if (!stopped && revision == financialRevision && accountId in authorizedAccounts) {
                    financials[accountId] = FinancialSnapshot(snapshot, mapDailyPnl(snapshot, latestUsdCashBalance(accountId), now()))
                    rebuild()
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Missing values stay unknown instead of becoming zero. */ }
    }

    private suspend fun refreshBalances() = coroutineScope {
        accounts.mapNotNull { account -> account.id.toLongOrNull()?.let { id -> launch { refreshBalance(id) } } }.joinAll()
    }

    override suspend fun refreshDailyPnl(accountId: String) {
        if (!market.value.connected || !market.value.tradingReady) return
        accountId.toLongOrNull()?.let { refreshBalance(it) }
    }

    /** Caller holds lock; one worker coalesces entity updates and preserves known fees for unchanged fills. */
    private fun scheduleHistoryDetails(invalidate: Boolean = false) {
        historyDetailsRevision++
        if (invalidate) { fillFees.clear(); rebuild() }
        if (historyDetailsJob?.isActive == true) return
        historyDetailsJob = scope.launch {
            var again = true
            while (again) {
                val revision = lock.withLock { historyDetailsRevision }
                hydrateTradeEntities(revision)
                val ids = lock.withLock {
                    val accountOrders = book.list("order").filter { it.long("accountId") in authorizedAccounts }.mapNotNull { it.long("id") }.toSet()
                    val paired = book.list("fillPair").filter { it.bool("active") == true }.flatMap { listOfNotNull(it.long("buyFillId"), it.long("sellFillId")) }.toSet()
                    book.list("fill").filter { it.long("id") in paired && it.long("orderId") in accountOrders && it.bool("active") == true }
                        .sortedByDescending { it.str("timestamp") }.mapNotNull { it.long("id") }.filter { it !in fillFees }
                }
                for (id in ids) {
                    ensureActive()
                    val response = try { rest("GET", "fillFee/deps?masterid=$id") as? JsonArray }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { null }
                    lock.withLock {
                        if (revision == historyDetailsRevision) {
                            fillFees[id] = response?.filterIsInstance<JsonObject>()?.let { usdFillFees(it, book) }
                            rebuild()
                        }
                    }
                    if (lock.withLock { revision != historyDetailsRevision }) break
                }
                again = lock.withLock {
                    if (revision == historyDetailsRevision) { historyDetailsJob = null; false } else true
                }
            }
        }
    }

    private suspend fun hydrateTradeEntities(revision: Long) {
        for (type in listOf("fill", "order")) {
            val missing = lock.withLock {
                val paired = book.list("fillPair").filter { it.bool("active") == true }
                    .flatMap { listOfNotNull(it.long("buyFillId"), it.long("sellFillId")) }.distinct()
                val ids = if (type == "fill") paired else paired.mapNotNull { book.item("fill", it)?.long("orderId") }.distinct()
                ids.filter { it > 0 && book.item(type, it) == null }
            }
            for (ids in missing.chunked(50)) {
                if (lock.withLock { revision != historyDetailsRevision }) return
                val rows = try { rest("GET", "$type/items?ids=${ids.joinToString(",")}") as? JsonArray }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                lock.withLock {
                    if (revision == historyDetailsRevision) rows?.filterIsInstance<JsonObject>()?.filter { it.long("id") in ids }
                        ?.filter { type != "order" || it.long("accountId") in authorizedAccounts }?.forEach { book.apply(type, it) }
                }
            }
        }
        val contracts = lock.withLock {
            val ownOrders = book.list("order").filter { it.long("accountId") in authorizedAccounts }.mapNotNull { it.long("id") }.toSet()
            book.list("fill").filter { it.long("orderId") in ownOrders }.mapNotNull { it.long("contractId") }.distinct()
        }
        if (lock.withLock { revision == historyDetailsRevision }) hydrateContracts(contracts)
    }

    private suspend fun accountEvent(frame: JsonObject) {
        if (frame.str("e") != "props") return
        val data = frame["d"] as? JsonObject ?: return
        lock.withLock {
            if (data.str("entityType") == "tradingSession") {
                val maturity = (data["entity"] as? JsonObject)?.long("contractMaturityId") ?: return
                plans.value.forEach { (alias, c) -> if (c.candidates.any { it.maturityId == maturity }) calendarChanged(alias) }
                return
            }
            if (synchronizing) {
                if (queuedEvents.size >= 10_000) throw TradovateRemoteException(0, "账户同步事件过多")
                queuedEvents.add(data)
            } else {
                book.event(data)
                // Display data: it moves the drawdown figures and nothing about orders or positions.
                if (data.str("entityType") in DRAWDOWN_ENTITY_TYPES) { rebuild(); return }
                if (data.str("entityType") in setOf("fill", "fillPair", "fillFee")) {
                    if (data.str("entityType") == "fill") (data["entity"] as? JsonObject)?.long("id")?.let(fillFees::remove)
                    scheduleHistoryDetails(invalidate = data.str("entityType") == "fillFee")
                }
                if (data.str("entityType") in setOf("position", "cashBalance", "fill")) {
                    financials.clear()
                    financialRevision++
                    if (balanceJob?.isActive != true) balanceJob = scope.launch {
                        do {
                            delay(2_000)
                            val revision = lock.withLock { financialRevision }
                            refreshBalances()
                            val changed = lock.withLock { revision != financialRevision }
                        } while (changed && !stopped)
                    }
                }
                val deletedId = if (data.str("eventType").equals("Deleted", true)) (data["entity"] as? JsonObject)?.long("id") else null
                reconcile(deletedPositionId = deletedId.takeIf { data.str("entityType") == "position" },
                    deletedOrderId = deletedId.takeIf { data.str("entityType") == "order" })
                rebuild()
                if (!stopped) tradeFillTracker.event(book, authorizedAccounts, data).forEach { tradeEvents.tryEmit(it) }
            }
        }
        if (metadataJob?.isActive != true) metadataJob = scope.launch { hydrateContracts() }
    }

    private fun chartCacheKey(series: Pair<String, Timeframe>, source: String): Pair<String, Timeframe> = source to series.second

    override fun history(symbol: String, timeframe: Timeframe): List<Candle> = history[symbol to timeframe] ?: emptyList()
    override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean): CachedCandleHistory =
        withContext(Dispatchers.Default) {
            if (symbol.isUnified()) {
                val plan = plans.value[symbol]?.takeIf { it.product.id == continuousRoutes[symbol]?.productId } ?: return@withContext CachedCandleHistory()
                return@withContext derivedCache(plan, regular).history(symbol to timeframe, now())
            }
            if (!regular) rawId(symbol)?.let { key ->
                val source = rawSources.snapshot(key, timeframe)
                if (source.candles.isNotEmpty() || key.version > 1) return@withContext source
            }
            (if (regular) regularCache else candleCache).history(symbol to timeframe, now())
        }

    override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
        candles: List<Candle>, regular: Boolean) {
        if (symbol.isUnified()) {
            val plan = plans.value[symbol] ?: return
            historyWrites.save("${plan.version}-${plan.offset}-$regular",derivedCache(plan,regular),
                symbol to timeframe,span,candles,now())
            if (!regular) lock.withLock {
                if (plans.value[symbol]?.version != plan.version) return@withLock
                val key = symbol to timeframe
                history = history + (key to mergeCandleHistory(candles, history[key].orEmpty(), chartCacheCapacity.coerceIn(6000, 50000)))
            }
            return
        }
        if (!regular) rawId(symbol)?.let { rawSources.save(it, timeframe, candles, span) }
        (if (regular) regularCache else candleCache).saveRange(symbol to timeframe, candles, span, now())
    }

    override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
        require(startMs >= 0 && startMs < endMs) { "历史数据日期范围无效" }
        check(marketReady && !stopped) { "券商行情尚未连接" }
        if (symbol.isUnified()) {
            val consumer = currentCoroutineContext()[HistoryProgress]
            val basis = seriesVersion(symbol)
            var verified = emptyList<Candle>()
            val progress = HistoryProgress { suffix ->
                if (seriesVersion(symbol) == basis) {
                    verified = suffix
                    consumer?.accept?.invoke(suffix)
                }
            }
            val result = withTimeoutOrNull(90_000) {
                try { withContext(progress) { unifiedHistory(symbol,timeframe,startMs,endMs) } }
                catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
            }
            if (result != null) return result
            if (seriesVersion(symbol) != basis) verified = emptyList()
            detail(symbol,timeframe) { put("stop","TIMEOUT"); put("accepted",verified.size) }
            return HistoricalRangeResult(verified,historyWarning("TIMEOUT"),stopReason = "TIMEOUT",
                nextBefore = verified.firstOrNull()?.timeMs)
        }
        val id = rawId(symbol)
        if (id != null) {
            val result = rawSources.read(id, timeframe, startMs, endMs, chart = true)
            return HistoricalRangeResult(result.candles, result.reason?.let(::historyWarning)
                ?: if (symbol.startsWith("@")) "券商连续历史的拼接或复权规则未确认" else null,
                result.reason == null, HistoricalRequestStatistics(result.requests, result.largest),
                stopReason = result.reason ?: "WINDOW_COMPLETE", nextBefore = result.next, cacheHits = result.hits)
        }
        return wireRange(symbol, timeframe, startMs, endMs, evidence = false)
    }

    private suspend fun limitedRange(symbol: String, frame: Timeframe, start: Long, end: Long): HistoricalRangeResult {
        val result = wireRange(symbol, frame, start, end, evidence = true)
        check(result.cacheable) { result.warning ?: "核实日线不完整" }
        return result
    }

    private suspend fun displayRange(symbol: String, frame: Timeframe, start: Long, end: Long, accept: OnPage) =
        wireRange(symbol, frame, start, end, evidence = false, accept = accept)

    private suspend fun wireRange(source: String, timeframe: Timeframe, startMs: Long, endMs: Long,
        evidence: Boolean, accept: OnPage? = null): HistoricalRangeResult {
        // Only an ended, parsed and retired subscription may advance the exclusive cursor.
        val trace = currentCoroutineContext()[PageTrace]
        val chunks = ArrayDeque<List<Candle>>()
        var before = endMs
        var requests = 0
        var largest = 0
        var size = 0
        var failure: String? = null
        val finished = withTimeoutOrNull(65_000) {
            while (before > startMs && requests < 128 && size < 180_000) {
                val load = ChartLoad(emptyList(),startMs,extended = true,requireRangeCoverage = true)
                val end = before
                val range = chartBackfillRange(startMs,end-1)
                val timer = TimeSource.Monotonic.markNow()
                var accepted = 0
                var waitMs: Long? = null
                requests++
                try {
                    preloadPage(source to timeframe,load,range,historyOnly = true,
                        strictHistory = evidence,display = !evidence && accept != null)
                    waitMs = timer.elapsedNow().inWholeMilliseconds
                    if (load.failed) { failure = "PARSE_ERROR"; break }
                    val rows = load.candles.filter { it.timeMs in startMs until end }
                    largest = maxOf(largest,load.pageBarCount)
                    if (rows.isEmpty()) {
                        if (load.candles.any { it.timeMs >= end }) failure = "NO_PROGRESS"
                        else before = startMs // Empty response ends this window only.
                        break
                    }
                    if (rows.size + size > 180_000) { failure = "BUDGET_EXHAUSTED"; break }
                    before = rows.first().timeMs
                    accepted = rows.size
                    chunks.addFirst(rows)
                    size += rows.size
                    accept?.invoke(rows,before,end)
                } catch (e: Exception) {
                    failure = historyFailure(e)
                    currentCoroutineContext().ensureActive()
                    break
                } finally {
                    trace?.record(buildJsonObject {
                        put("source",source); put("frame",timeframe.id); put("from",startMs); put("before",end)
                        put("returned",load.pageBarCount + load.filtered); put("accepted",accepted)
                        put("filtered",load.filtered + load.pageBarCount - accepted)
                        put("filterReason",failure ?: if (load.pageBarCount > accepted) "DUPLICATE_OR_OUT_OF_RANGE" else null)
                        put("earliest",load.candles.firstOrNull()?.timeMs); put("latest",load.candles.lastOrNull()?.timeMs)
                        put("nextBefore",before); put("networkMs",waitMs ?: timer.elapsedNow().inWholeMilliseconds)
                    })
                }
            }
            true
        }
        val reason = if (finished == null) "TIMEOUT" else failure ?: if (before > startMs) "BUDGET_EXHAUSTED" else null
        val warning = reason?.let(::historyWarning) ?: if (source.startsWith("@")) "券商连续历史的拼接或复权规则未确认" else null
        return HistoricalRangeResult(chunks.flatten(),warning,reason == null,HistoricalRequestStatistics(requests,largest),
            stopReason = reason ?: "WINDOW_COMPLETE",nextBefore = before.takeIf { it < endMs })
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
        rawSources = SourceCandles(freshStore, rawEnvironment, now, chartCacheCapacity, historyWrites, ::displayRange, ::limitedRange)
        val (jobs, oldIds) = lock.withLock {
            cacheResetState.value = CacheResetState(true, symbols)
            val streams = rangeSubscriptions.filterKeys { selected(it.symbol) }.values.toList()
            val allJobs = watchJobs.filterKeys { selected(it.first) }.values.toList() +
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
            if (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty()) scheduleCandleCacheSave()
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

    override suspend fun olderRange(series: RangeSeries, boundary: List<RangeCandle>): List<RangeCandle> =
        withContext(HistoryRequestContext { rangePriority(series) }) {
            val edge = boundary.firstOrNull() ?: return@withContext emptyList()
            val socket = marketSocket ?: return@withContext emptyList()
            val stream = lock.withLock { rangeSubscriptions[series] } ?: return@withContext emptyList()
            val start = (edge.timeMs - 30L * 86_400_000L).coerceAtLeast(0L)
            val end = (boundary.getOrNull(1)?.timeMs ?: edge.timeMs) + 1_000L
            val rows = readRangePage(socket, series, start, end) ?: return@withContext emptyList()
            val byKey = rows.associateBy { it.key }
            if (!rangeReplayKeysSafe(rows) || byKey[edge.key] != edge ||
                boundary.any { byKey[it.key]?.let { row -> row != it } == true } ||
                !lock.withLock { marketSocket === socket && rangeSubscriptions[series] === stream && series in rangeTargets.value })
                return@withContext emptyList()
            val saved = rangeCache.read(series, now())
            val last = saved.lastOrNull()
            val previous = saved.getOrNull(saved.lastIndex - 1)
            if (last != null && byKey[last.key] == last &&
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
                    val cached = rangeCache.read(series, now())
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
                            owner = owner, preacquiredHistoryLease = rangeLease)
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
                        val page = readRangePage(socket, series, lower.timeMs, now())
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
                val rows = readRangePage(socket, series, lowerAnchor.timeMs, before) ?: break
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
    private suspend fun readRangePage(socket: TradovateSocket, series: RangeSeries, start: Long, end: Long): List<RangeCandle>? {
        val owner = currentCoroutineContext().job
        val page = TradovateRangeStream(series, now(), capacity = chartCacheCapacity)
        var ids = emptyList<JsonPrimitive>()
        try {
            withContext(NonCancellable) {
                check(marketReady && marketSocket === socket && series in rangeTargets.value)
                val overflow = lock.withLock { earlyChartOverflow }
                val response = try { requestMarketChart(socket, rangeChartRequest(series, RANGE_HISTORY_BARS, chartBackfillRange(start, end)), owner = owner) }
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
        rangeSubscriptions.values.forEach { it.historyTimeout?.cancel(); it.gapJob?.cancel() }
        rangeSubscriptions.clear()
        rangeChannels.clear()
        rangePageChannels.clear()
        mutableRangeCharts.value = mutableRangeCharts.value.filterKeys { it in rangeTargets.value }.mapValues { (_, snapshot) ->
            snapshot.copy(subscribed = false, issue = RangeChartIssue.DISCONNECTED)
        }
    }

    private var extendedHistory = emptySet<Pair<String, Timeframe>>()
    override fun watchAll(series: List<Pair<String, Timeframe>>) = watchAllWithExtendedHistory(series, emptySet())

    override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) {
        if (stopped) return
        val next = series.distinct()
        val nextSeries = next.toSet()
        val previous = watched
        val nextExtended = extended.intersect(nextSeries)
        val changedDepth = (extendedHistory - nextExtended) + (nextExtended - extendedHistory)
        extendedHistory = nextExtended
        if (previous.firstOrNull()?.first != next.firstOrNull()?.first) { continuousJob?.cancel(); continuousJob = null }
        watched = next
        (previous - nextSeries).forEach(::stopWatch)
        // Focusing a tab can retry a missing stream. Existing streams and backfills stay attached to their series.
        next.forEachIndexed { index, one ->
            if (index == 0 || one !in previous || one in changedDepth) startWatch(one, forceRefresh = one in changedDepth)
        }
    }

    /** Ends the live chart of a series no window shows any more. */
    private fun stopWatch(series: Pair<String, Timeframe>) {
        watchJobs.remove(series)?.cancel()
        chartBackfillJobs.remove(series)?.cancel()
        scope.launch {
            chartWatchLock.withLock {
                // Asked for again while this waited: the new watch owns the series' charts.
                if (stopped || series in watched) return@launch
                lock.withLock { continuousChartProgress.remove(series); continuousChartLiveBar.remove(series); continuousChartRetryAfter.remove(series) }
                val socket = marketSocket ?: return@launch
                withContext(NonCancellable) { cancelCharts(socket, series = series) }
            }
        }
    }

    private fun startWatch(series: Pair<String, Timeframe>, forceRefresh: Boolean = false) {
        if (isResetting(series.first)) return
        val (symbol, timeframe) = series
        if (!forceRefresh && watchJobs[series]?.isActive == true) return
        watchJobs[series]?.cancel()
        watchJobs[series] = scope.launch(HistoryRequestContext { historyPriority(series, false) }) {
            val owner = currentCoroutineContext().job
            if (symbol.isUnified()) {
                try { withTimeout(90_000) { startUnified(series, owner, forceRefresh) } }
                catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    detail(symbol,timeframe) { put("stop","TIMEOUT") }
                    lock.withLock { problem = "$symbol 历史读取超时，已保留有效行情"; publish() }
                } catch (e: Exception) {
                    detail(symbol,timeframe) { put("stop",historyFailure(e)) }
                    lock.withLock { problem = "$symbol · ${historyWarning(historyFailure(e))}"; publish() }
                }
                return@launch
            }
            chartWatchLock.withLock watchLock@ {
                // The chart reads the series it shows itself; the background read of it would repeat every request.
                lock.withLock { preloadRunning[series to false]?.cancel() }
                wakePreload()
                val socket = marketSocket ?: return@launch
                if (!marketReady) return@launch
                val source = symbol
                val cacheSeries = chartCacheKey(series, source)
                val deep = series in extendedHistory
                val identity = rawId(symbol)
                val shared = if (!deep && identity != null) rawSources.snapshot(identity, timeframe) else null
                val tail = shared?.candles?.lastOrNull()?.timeMs
                val span = if (tail == null) null else shared.coverage.lastOrNull { tail in it.start until it.end }
                val cached = if (deep) emptyList() else if (span != null) requireNotNull(shared).candles.filter { it.timeMs >= span.start }
                else if ((identity?.version ?: 0) > 1) emptyList()
                else lock.withLock { cachedHistory[cacheSeries] } ?: candleCache.read(cacheSeries, now()).also { bars ->
                    lock.withLock { cachedHistory[cacheSeries] = bars }
                }
                lock.withLock { if (series !in history) history = history + (series to cached); publish() }
                try {
                    // The leader of the chart being worked on is checked here; the other charts' symbols are checked with the watch list.
                    if (series == watching && symbol in continuousRoutes && continuousJob?.isActive != true) continuousJob = scope.launch {
                        val before = continuousRoutes[symbol]?.spec?.tradeSymbol
                        refreshContinuous(symbol)
                        if (!usesContinuousPriceMatching(symbol) && watching == series && before != continuousRoutes[symbol]?.spec?.tradeSymbol) startWatch(series)
                    }
                    syncQuoteSubscriptions(socket)
                    if (!forceRefresh && lock.withLock { charts.values.any { it.page.let { page -> page.series == series && page.sourceSymbol == source &&
                            !page.load.failed && (page.load.complete || now() - page.startedAt < 30_000) } } }) return@launch
                    // Serialize both cancellation and binding so rapid switches cannot orphan IDs.
                    withContext(NonCancellable) {
                        // This series' own stale charts, and those of series that no chart shows any more.
                        cancelCharts(socket, keep = watched.filter { it != series })
                        if (series !in watched || stopped || !marketReady) return@withContext
                        val load = ChartLoad(cached, if (deep) 0L else chartHistoryFloor(timeframe, now(), chartCacheBars), extended = deep,
                            maxFreshPages = if (deep || chartCacheBars > CHART_BARS) 240 else MAX_FRESH_HISTORY_PAGES,
                            targetBars = chartCacheBars, gapCapacity = minOf(chartCacheCapacity, automaticHistoryLimit))
                        val firstRange = chartTimeRange(cached, if (deep) chartCacheBars else INITIAL_VISIBLE_BARS)
                        requestChart(socket, ChartPage(series, load, now(), liveOnly = cached.isNotEmpty(), historyOnly = false, sourceSymbol = source), firstRange, owner)
                        if (cached.isNotEmpty() && series in watched && !stopped) {
                            val end = now()
                            val start = recentGapStart(timeframe, cached.last().timeMs, end)
                            lock.withLock { load.beginPage(start) }
                            requestChart(socket, ChartPage(series, load, end, liveOnly = false, historyOnly = true, sourceSymbol = source),
                                chartBackfillRange(start, end), owner)
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    problem = "账户已连接；行情/历史订阅请求超时，可重新选择品种或周期重试"
                    publish()
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { problem = safeMessage(error.message ?: "行情/历史订阅失败"); publish() }
            }
        }
    }

    /** Both continuous history and volume history share the server's chart request budget. */
    private suspend fun requestMarketChart(socket: TradovateSocket, body: JsonObject, historical: Boolean = true,
        priority: (() -> Int)? = null, owner: Job? = null, preacquiredHistoryLease: HistoryReplayScheduler.Lease? = null): JsonObject {
        val rank = priority ?: currentCoroutineContext()[HistoryRequestContext]?.priority ?: { 1 }
        val isRange = (body["chartDescription"] as? JsonObject)?.str("elementSizeUnit") == "Range"
        val lease = if (!historical) null else preacquiredHistoryLease ?: if (owner != null)
            withContext(owner) { historyScheduler.acquire(range = isRange, priority = rank) }
            else historyScheduler.acquire(range = isRange, priority = rank)
        val leases = listOfNotNull(lease)
        var registered = false
        var sent = false
        var rejected = false
        var penaltyWithoutSubscription = false
        try {
        owner?.ensureActive()
        suspend fun request(value: JsonObject): JsonObject {
            // A rejected request creates no subscription; slots free up as other charts are cancelled.
            for (wait in listOf(2_000L, 4_000L)) {
                try { sent = true; return socket.request("md/getChart", value) }
                catch (error: TradovateRemoteException) {
                    if (error.message?.contains("simultaneous chart", ignoreCase = true) != true) throw error
                }
                delay(wait)
            }
            sent = true
            return socket.request("md/getChart", value)
        }
        var response = request(body)
        response.str("p-ticket")?.let { ticket ->
            penaltyWithoutSubscription = true
            require(response.bool("p-captcha") != true) { "历史行情查询限流，需要稍后在官方应用重试" }
            val seconds = requireNotNull(response.long("p-time")?.takeIf { it in 0..30 }) { "历史行情查询限流，等待服务端恢复" }
            delay(seconds * 1_000)
            penaltyWithoutSubscription = false
            response = request(JsonObject(body + ("p-ticket" to JsonPrimitive(ticket))))
            penaltyWithoutSubscription = response.str("p-ticket") != null
        }
        require(response.str("p-ticket") == null) { "历史行情查询仍受限，请稍后重试" }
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
            // An explicit server rejection creates no chart. Only an unknown outcome requires
            // closing the socket to ensure the unacknowledged subscription cannot outlive its slot.
            if (error is TradovateRemoteException && error.status != 0) rejected = true
            throw error
        } finally {
            if (leases.isNotEmpty() && !registered) withContext(NonCancellable) {
                // The request may have reached the server even if its acknowledgement did not.
                if (sent && !rejected && !penaltyWithoutSubscription && marketSocket === socket) { runCatching { socket.close() }; retireHistorySocket(socket); scheduleReconnect() }
                leases.forEach { it.release() }
            }
        }
    }

    /** Called under chartWatchLock and NonCancellable, including response-to-ID registration. */
    private suspend fun requestChart(socket: TradovateSocket, page: ChartPage, range: JsonObject, owner: Job? = null) {
        val overflow = lock.withLock { earlyChartOverflow }
        val response = try {
            requestMarketChart(socket, buildJsonObject {
                put("symbol", page.sourceSymbol)
                put("chartDescription", chartDescription(if (page.basis != null && page.series.second.isDaily) Timeframe.D1 else page.series.second))
                put("timeRange", range)
            }, historical = !page.liveOnly, owner = owner)
        } catch (error: Exception) {
            lock.withLock { page.load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false) }
            // An ACK arriving after request timeout cannot be correlated. Closing the socket
            // releases every server subscription, including IDs that never reached this client.
            if (error is TimeoutCancellationException || (error is TradovateRemoteException && error.status == 0)) resetChartConnection(socket)
            throw error
        }
        lock.withLock {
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
            cancelledChartIds.addAll(retired.keys)
            retired.forEach { (key, channel) -> pendingChartCancellations[key] = channel.wireId; charts.remove(key) }
            earlyCharts.removeAll { chartSubscriptionKey(it["id"]) in cancelledChartIds }
            pendingChartCancellations.toMap()
        }
        try {
            withTimeout(5_000) {
                for ((key, id) in pending) {
                    try {
                        socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) })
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
                        catch (_: Exception) {
                            lock.withLock {
                                page.load.accept(emptyList(), historical = true, endOfHistory = false, validPacket = false)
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
        val next = RegularTargets(supported(visible), supported(prefetch).filterNot { it.first.isUnified() })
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
        val basis = seriesVersion(key.first)
        val bars = lock.withLock { regularDirty[key] } ?: if (key.first.isUnified())
            plans.value[key.first]?.let { derivedCache(it, true).read(key, now()) }.orEmpty() else regularCache.read(key, now())
        lock.withLock {
            if (key !in regularTargets.value.all || key in regularSeries || seriesVersion(key.first) != basis) return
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
                val result = historicalRange(key.first, sourceFrame, start, end)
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
        } catch (_: Exception) {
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
            if (retry) startWatch(key, forceRefresh = true)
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
        preloadTargets.value = series.distinct().filterNot { it.first.isUnified() }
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
                val bars = candleCache.read(series, now())
                lock.withLock {
                    if (cachedHistory[series] == null) {
                        cachedHistory[series] = bars
                        if (bars.isNotEmpty() && series !in history) history = history + (series to bars)
                    }
                }
            }
            val work = lock.withLock {
                val time = now()
                if (!marketReady || marketSocket == null || time < preloadPausedUntil || regular != regularTargets.value) null
                else {
                    val verifying = quoteWatchJobs.values.any { it.isActive } || continuousJob?.isActive == true
                    val foreground = regular.visible.firstOrNull { (it to true) !in preloadRunning && (regularRetryAt[it] ?: 0) <= time }
                    val eth = targets.firstOrNull { series ->
                        val bars = cachedHistory[series]
                        series !in watched && (series to false) !in preloadRunning && bars != null &&
                            (bars.isEmpty() || bars.last().timeMs <= time - 2 * series.second.millis) &&
                            (preloadRetryAt[series] ?: 0) <= time
                    }
                    val rth = regular.prefetch.firstOrNull { (it to true) !in preloadRunning && (regularRetryAt[it] ?: 0) <= time }
                    val primaryRunning = preloadRunning.keys.any { (series, isRegular) -> !isRegular && series in targets && series !in preloadDeepRunning }
                    val deep = if (eth == null && !primaryRunning) targets.firstOrNull { series ->
                        val bars = cachedHistory[series].orEmpty()
                        series !in watched && (series to false) !in preloadRunning &&
                            (series in preloadDeepPending || bars.size >= RECENT_GAP_BARS) &&
                            bars.isNotEmpty() && bars.size < chartCacheBars && (preloadDeepRetryAt[series] ?: 0) <= time
                    } else null
                    when {
                        foreground != null -> Triple(foreground, true, false)
                        verifying -> null
                        eth != null -> Triple(eth, false, false)
                        rth != null -> Triple(rth, true, false)
                        deep != null -> Triple(deep, false, true)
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
                    if (isRegular) regularTargets.value == regular && next in regular.all else next !in watched && next in preloadTargets.value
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
        val replayStarted = now()
        val before = lock.withLock { cachedHistory[series].orEmpty() }
        val depth = if (deep) chartCacheBars else minOf(chartCacheBars, RECENT_GAP_BARS)
        val bars = try { readSeries(series, before, replayStarted, depth) }
            catch (_: TimeoutCancellationException) { null }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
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
                    if (series in watched) return
                    val closed = bars.filter { it.timeMs <= replayStarted - series.second.millis }
                        .let { if (before.isEmpty() || deep && before.size <= chartCacheBars) it.takeLast(depth) else it }
                    cachedHistory[series] = closed
                    history = history + (series to bars.takeLast(chartCacheBars))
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
                    if (series !in watched) {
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
        strictHistory: Boolean = false, display: Boolean = false) {
        val owner = currentCoroutineContext().job
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        val page = PreloadPage(load, historyOnly, strictHistory, series.second.isDaily, display)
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
                    }, owner = owner)
                } catch (error: Exception) {
                    // As for a chart: only closing the socket releases a subscription whose identifiers never arrived.
                    // The quotes and orders use that connection too, so the reader then stays away from it for a while.
                    if (error is TimeoutCancellationException) lock.withLock { preloadPausedUntil = now() + PRELOAD_RESET_PAUSE_MS }
                    if (error is TimeoutCancellationException || (error is TradovateRemoteException && error.status == 0)) resetChartConnection(socket)
                    throw error
                }
                ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
                if (strictHistory || display) {
                    check(chartSubscriptionKey(response["historicalId"]) != null) { "已收盘 K 线历史通道缺失" }
                    val mode = response.str("mode")
                    check(mode == null || mode == "RealTime" || display && mode == "Delayed") { "历史行情处于延迟模式" }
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
            if (lock.withLock { !load.failed }) withTimeout(PRELOAD_PAGE_TIMEOUT_MS) { page.ended.await() }
        } finally {
            withContext(NonCancellable) { retired = cancelExtraCharts(socket, ids) }
        }
        // Reading on would open one more subscription for each one the server keeps.
        check(retired) { "历史订阅未能取消" }
    }

    /**
     * Retires subscriptions outside the time-bar watch and says whether the server confirmed it. What it did not confirm
     * stays pending for the next cleanup, here or the chart's; the connection the quotes use is not reset for it.
     */
    private suspend fun cancelExtraCharts(socket: TradovateSocket, ids: List<JsonPrimitive>): Boolean = chartCancelLock.withLock {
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
                    socket.request("md/cancelChart", buildJsonObject { put("subscriptionId", id) })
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
                if (revision != cacheRevision && (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty())) scheduleCandleCacheSave()
            }
        }
    }

    private suspend fun saveCandleCache() {
        val (regular, pending, writers) = lock.withLock { Triple(regularDirty.toMap(), dirtyHistory.toMap(), regularCache to candleCache) }
        val (regularWriter, writer) = writers
        for ((series, bars) in regular) {
            try {
                if (series.first.isUnified()) {
                    val plan = lock.withLock { plans.value[series.first].takeIf { regularDirty[series] === bars } }
                    if (plan != null) derivedCache(plan, true).saveChart(series, bars, now())
                } else regularWriter.saveChart(series, bars, now())
                lock.withLock { if (regularDirty[series] === bars) regularDirty.remove(series) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Keep failed snapshots for the next save. */ }
        }
        for ((series, bars) in pending) {
            try {
                val id = rawId(series.first)
                if (lock.withLock { dirtyHistory[series] !== bars }) continue
                if (id == null) writer.saveChart(series, bars, now())
                else if (bars.isNotEmpty()) {
                    val end = minOf(now(), bars.last().timeMs + series.second.millis)
                    if (end > bars.first().timeMs) rawSources.save(id, series.second, bars.filter { it.timeMs < end },
                        CandleHistorySpan(bars.first().timeMs, end))
                }
                lock.withLock { if (dirtyHistory[series] === bars) dirtyHistory.remove(series) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Disposable cache failure must not interrupt market data. */ }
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

    private suspend fun marketEvent(frame: JsonObject) = lock.withLock {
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
                if (now() - time in -5_000..15_000 && (previous == null || time - previous.time > 15_000) &&
                    (incomingBid != null || incomingAsk != null || incomingTrade != null)) {
                    val alias = spec.futures?.productCode + "1!"
                    val plan = plans.value[alias]
                    if (plan != null && plan.calendarTail && plan.main.symbol == spec.symbol && time > plan.verification.close)
                        calendarChanged(alias)
                }
                // A fresh trade on the verified execution contract is evidence of market activity, not a replacement
                // for a continuous candle. Recover only a stalled subscription; never synthesize bars from quotes.
                if (incomingTrade != null && now() - time in -5_000..5_000) recoverStalledContinuousCharts(spec.symbol, time)
                val bid = next.bid ?: continue
                val ask = next.ask ?: continue
                if (ask < bid) continue
                val quoteTime = minOf(bidTime ?: continue, askTime ?: continue)
                quotes = quotes + (spec.symbol to Quote(bid, ask, quoteTime, next.lastTrade, next.settlement))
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
            val rangeOnly = packets.isNotEmpty() && packets.all {
                val key = chartSubscriptionKey(it["id"])
                key in rangeChannels || key in rangePageChannels
            }
            packets.forEach(::chartEvent)
            // Range charts have their own state flow. Their faster snapshots need no account rebuild.
            if (rangeOnly) return@withLock
        }
        rebuild()
    }

    private fun chartEvent(chart: JsonObject) {
        val subscription = chartSubscriptionKey(chart["id"])
        if (chart.bool("eoh") == true) retireHistoryLease(subscription)
        if (subscription in cancelledChartIds) return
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
            if ((page.strictHistory || page.display) && (subscription != page.historicalKey || chart.str("s") == "s")) return
            val incoming = chartBars(chart, strictVolume = page.strictHistory, daily = page.daily && (page.strictHistory || page.display))
            val endOfHistory = chart.bool("eoh") == true
            val historical = page.historyOnly || endOfHistory ||
                if (page.shared) chart.str("s") !in listOf("", "s") else subscription == page.historicalKey
            val received = chart.array("bars").size
            page.load.filtered += received - incoming.size
            page.load.accept(incoming, historical, endOfHistory, incoming.size == received)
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
        val incoming = chartBars(chart)
        if (page.basis != null) {
            val plan = plans.value[key.first] ?: return
            if (key !in watched || plan.version != page.basis || page.sourceSymbol != plan.main.symbol ||
                !plan.live(now()) || continuousRoutes[key.first]?.spec?.tradeSymbol != plan.main.symbol) return
            val current = incoming.filter { it.timeMs >= plan.cut(key.second) }
            if (current.isEmpty()) return
            if (key.second.isDaily && key.second != Timeframe.D1) {
                val start = dailyBucket(current.first().timeMs, key.second)
                if (chartBackfillJobs[key]?.isActive != true) chartBackfillJobs[key] = scope.launch {
                    rawSources.save(plan.datedKey(), Timeframe.D1, current, CandleHistorySpan(current.first().timeMs, current.last().timeMs + 1))
                    val result = unifiedHistory(key.first, key.second, start, now())
                    lock.withLock {
                        if (key in watched && plans.value[key.first]?.version == plan.version && result.cacheable) {
                            history = history + (key to mergeCandleHistory(history[key].orEmpty(), result.candles, chartCacheCapacity.coerceIn(6000, 50000)))
                            publish()
                        }
                    }
                }
                return
            }
            val bars = mergeCandleHistory(history[key].orEmpty(), current, chartCacheCapacity.coerceIn(6000, 50000))
            history = history + (key to bars)
            if (key.second == Timeframe.M1 || key.second == Timeframe.ofSeconds(1))
                updateRegular(key.first, key.second, bars, current, reseed = false)
            return
        }
        val endOfHistory = !page.liveOnly && !page.ended && chart.bool("eoh") == true
        val historical = page.historyOnly || endOfHistory ||
            if (channel.shared) chart.str("s") == "db" || (chart.str("s") !in listOf("", "s") && !page.ended) else channel.historical
        if (!historical && chart.str("s") != "db" && incoming.isNotEmpty() && incoming.size == chart.array("bars").size && key.first in continuousRoutes) {
            continuousChartProgress[key] = now()
            incoming.maxOfOrNull(Candle::timeMs)?.let { newest -> continuousChartLiveBar[key] = maxOf(continuousChartLiveBar[key] ?: newest, newest) }
        }
        page.load.accept(incoming, historical, endOfHistory, incoming.size == chart.array("bars").size, countForBackfill = !page.liveOnly)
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
        if ((key.second == Timeframe.M1 || key.second == Timeframe.ofSeconds(1)) && !page.load.failed && !page.load.extended) {
            if (endOfHistory && !page.historyOnly && page.load.anchor == null) page.confirmedColdStart = bars.firstOrNull()?.timeMs
            if (endOfHistory || !historical) {
                val minutes = page.regularMinutes()
                if (minutes.isNotEmpty()) updateRegular(key.first, key.second, minutes, incoming, reseed = endOfHistory)
            }
        }
        // A cached chart still reading the bars it lacks would draw the live bar right after its stale last one.
        val joining = page.load.anchor != null && !page.load.complete && !page.load.failed && !endOfHistory && now() - page.startedAt < CHART_JOIN_HOLD_MS
        // The server replays a page newest day first; shown packet by packet, a chart would fill from right to left.
        if (!joining && (chart.str("s") != "db" || chart.bool("eoh") == true)) history = history + (key to page.load.visibleCandles())
        if (page.load.complete && bars.isNotEmpty() && !page.load.extended) {
            val cacheKey = chartCacheKey(key, page.sourceSymbol)
            cachedHistory[cacheKey] = bars
            dirtyHistory[cacheKey] = bars
            cacheRevision++
            scheduleCandleCacheSave()
        }
        if (!page.ended && chart.bool("eoh") == true) {
            page.ended = true
            if (page.load.failed) problem = "历史补取未接上缓存，已保留原缓存；可重新选择品种或周期重试"
            if (page.historyOnly || !page.liveOnly && page.load.nextPageBefore != null) continueChartHistory(page)
        }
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
            startWatch(series, forceRefresh = true)
        }
    }

    private fun chartBars(chart: JsonObject, strictVolume: Boolean = false, daily: Boolean = false): List<Candle> = chart.array("bars").mapNotNull { bar ->
        val stamp = bar.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null
        // DailyBar usually omits td. A conflicting explicit trade date must never shift the window.
        val time = if (!daily) stamp else {
            val labels = listOf(chart, bar).filter { "td" in it }.map { it.long("td") ?: return@mapNotNull null }.distinct()
            if (labels.size > 1) return@mapNotNull null
            val date = try { labels.singleOrNull()?.let(::dailyBarTimestamp) ?: stamp }
                catch (_: IllegalArgumentException) { return@mapNotNull null }
            if (date % DAY_MS_FUTURES != 0L || stamp % DAY_MS_FUTURES == 0L && stamp != date) return@mapNotNull null
            date
        }
        val o = bar.priceValue("open") ?: return@mapNotNull null
        val h = bar.priceValue("high") ?: return@mapNotNull null
        val l = bar.priceValue("low") ?: return@mapNotNull null
        val c = bar.priceValue("close") ?: return@mapNotNull null
        if (h < maxOf(o, c) || l > minOf(o, c)) return@mapNotNull null
        fun count(key: String) = bar.long(key) ?: if (!daily) null else
            decimalUnits(bar.str(key), 6)?.takeIf { it >= 0 && it % 1_000_000 == 0L }?.div(1_000_000)
        val up = count("upVolume")
        val down = count("downVolume")
        val volume = if (strictVolume && (up == null || down == null)) null
            else listOfNotNull(up, down).takeIf { v -> v.isNotEmpty() && v.all { it >= 0 } }?.sum()?.takeIf { it >= 0 }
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
                    f.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null, f.long("orderId").toString())
            }.sortedBy { it.timeMs }
            val finance = financials[aid]?.values
            val cash = latestUsdCashBalance(aid)
            val balance = finance?.moneyValue("totalCashValue") ?: cash?.moneyValue("amount")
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
                dailyPnl = financials[aid]?.dailyPnl, drawdown = drawdown)
            nextFlows.getOrPut(account.id) { MutableStateFlow(snapshot) }.value = snapshot
        }
        incompleteAccounts = incomplete.toSet()
        accountFlows = nextFlows.toMap()
        mutableCatalog.value = BrokerCatalog((contractSpecs.values + continuousRoutes.values.map { it.spec }).distinctBy { it.symbol }.sortedBy { it.symbol }, mappedAccounts)
        publish()
    }

    /**
     * The account state a quantity limit depends on. A limit found while this changes is thrown away; book.revision would
     * not do, as it also moves for every contract lookup and history row, which voided nearly every search of a dozen seconds.
     */
    private fun capacityBasis(accountId: Long): List<Any?> = listOf(
        book.list("position").filter { it.long("accountId") == accountId }.map { it.long("contractId") to it.long("netPos") },
        book.list("order").filter { it.long("accountId") == accountId && activeOrder(it) }.map { order ->
            listOf(order.long("id"), order.str("ordStatus"), order.long("id")?.let { book.orderVersion(it) }?.long("orderQty"))
        },
        book.list("cashBalance").filter { it.long("accountId") == accountId }.map { it.long("id") to it["amount"] },
    )

    private fun latestUsdCashBalance(accountId: Long): JsonObject? = book.list("cashBalance")
        .filter { it.long("accountId") == accountId && book.item("currency", it.long("currencyId") ?: 0)?.str("name") == "USD" }
        .maxByOrNull { it.str("timestamp") ?: "" }

    private fun publish() {
        val unresolved = unknownCommands.isNotEmpty()
        val pending = awaiting.isNotEmpty()
        val message = when {
            unresolved -> "有交易指令尚待核对，已暂停发送后续指令。请同步账户或到 Tradovate 官网核对"
            pending -> "指令已受理，等待服务端订单/仓位更新"
            else -> problem
        }
        mutableMarket.value = MarketSnapshot(quotes, now(), mutableMarket.value.revision + 1, connected,
            statusMessage = message, tradingReady = connected && marketReady && !connecting && !synchronizing && !unresolved && !pending,
            connectionLatencyMs = latencyMs.takeIf { connected && !stopped && latencySampleAtMs?.let { now() - it in 0..LATENCY_VALID_MS } == true })
    }
    private fun fresh(quote: Quote?): Boolean = quote != null && now() - quote.timeMs in -5_000..15_000
    private suspend fun rest(method: String, path: String, body: JsonObject? = null): JsonElement = requestSlots.withPermit {
        requestPace.withLock {
            lastRequestMs?.let { previous ->
                val elapsed = Clock.System.now().toEpochMilliseconds() - previous
                if (elapsed < 750) delay(750 - elapsed.coerceAtLeast(0))
            }
            lastRequestMs = Clock.System.now().toEpochMilliseconds()
        }
        wire.request(credentials.hosts, credentials.accessToken, method, path, body)
    }

    override fun openSession(accountId: String): AccountSession {
        val info = accounts.firstOrNull { it.id == accountId } ?: error("当前授权中没有该账户")
        val flow = accountFlows.getValue(accountId)
        return object : AccountSession {
            override val account = info
            override val state: StateFlow<AccountSnapshot> = flow.asStateFlow()
            override fun preview(request: OrderRequest) = estimate(accountId, request)
            override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity = capacityLock.withLock {
                try { validateContinuous(request) }
                catch (e: IllegalArgumentException) { return@withLock OrderCapacity(message = e.message) }
                if (!market.value.tradingReady || account.readOnly || accountId in incompleteAccounts)
                    return@withLock OrderCapacity(message = "账户或行情尚未就绪，无法确认可下单数量")
                val contractId = lock.withLock { contractSpecs.entries.firstOrNull { it.value.symbol == request.symbol }?.key }
                    ?: return@withLock OrderCapacity(message = "合约规格尚未加载")
                if (request.kind != OrderKind.MARKET && request.entryPrice?.let { it > 0 && it % contractSpecs.getValue(contractId).tickSize == 0L } != true)
                    return@withLock OrderCapacity(message = "请先输入有效的订单价格")
                val basis = lock.withLock { capacityBasis(accountId.toLong()) }
                val result = discoverOrderCapacity(lastKnown) { quantity ->
                    // Keep this endpoint below its documented 500/hour budget, with >=1s between calls.
                    val time = now()
                    capacityChecks.removeAll { time - it >= 3_600_000 }
                    check(capacityChecks.size < 450) { "数量校验频率受限" }
                    capacityChecks.lastOrNull()?.let { delay((1_000 - (time - it)).coerceIn(0, 1_000)) }
                    // Dryrun evaluates server-side risk without sending an order. A quiet/closed
                    // market's last local quote must not prevent quantity selection; estimate()
                    // still enforces fresh quotes before any actual trading command.
                    check(!stopped && market.value.tradingReady && lock.withLock { capacityBasis(accountId.toLong()) == basis }) { "账户状态已变化" }
                    validateContinuous(request)
                    capacityChecks.add(now())
                    rest("POST", "order/dryrun", capacityBody(accountId.toLong(), contractId, request, quantity)).jsonObject
                }
                if (!market.value.tradingReady || lock.withLock { capacityBasis(accountId.toLong()) != basis })
                    OrderCapacity(message = "账户状态已变化，请刷新数量上限")
                else result
            }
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
                    val raw = lock.withLock { book.item("order", orderId.toLong()) }
                    require(raw?.str("ordStatus") == "Working") { "订单正在处理，暂不可修改" }
                    val limit = order.request.kind == OrderKind.LIMIT
                    sendWrite(accountId, requestId, "modify", orderId.toLong(), "order/modifyorder", buildJsonObject {
                        put("orderId", orderId.toLong()); put("orderQty", lotsHundredths / 100); put("orderType", if (limit) "Limit" else "Stop")
                        put(if (limit) "price" else "stopPrice", jsonNumber(price, spec.priceDecimals)); put("clOrdId", tag(requestId)); put("isAutomated", false)
                    })
                }
            override suspend fun placeOrder(requestId: String, request: OrderRequest) = command(accountId, requestId, "place:$request") {
                // Price mappings are resolved before submission. Their updates share this command lock.
                request.sourceSymbol?.takeUnless(::usesContinuousPriceMatching)?.let { refreshContinuous(it) }
                val estimate = estimate(accountId, request)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val spec = instruments.first { it.symbol == request.symbol }
                val hasProtection = request.stopLoss != null || request.takeProfit != null
                val existingNet = lock.withLock { book.list("position").any { p -> p.long("accountId")?.toString() == accountId &&
                    contractSpecs[p.long("contractId")]?.symbol == request.symbol && (p.long("netPos") ?: 0) != 0L } }
                require(!hasProtection || !existingNet) { "已有净仓时不能再添加括号单，请先在官网核对保护关系" }
                val bound = request.sourceSymbol?.takeIf { it.isUnified() }?.let { source ->
                    validateContinuous(request)
                    val id = requireNotNull(plans.value[source]).executionId(request.symbol, now())
                    requireNotNull(contractSpecs[id]?.takeIf { it.symbol == request.symbol && it == spec })
                }
                val body = orderBody(accountId, requestId, request, bound ?: spec)
                sendWrite(accountId, requestId, "place", null, if (hasProtection) "order/placeoso" else "order/placeorder", body)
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
        val cancel = sendWrite(accountId, cancelId, "cancel", oldId, "order/cancelorder",
            buildJsonObject { put("orderId", oldId); put("clOrdId", tag(cancelId)); put("isAutomated", false) })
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
        if (problem != null) return TradeResult(false, problem)
        val result = sendWrite(accountId, requestId, "protect", null, "order/placeoco", protectionBody(accountId, requestId, p, spec, stopLoss, takeProfit))
        return when {
            result.accepted -> result.copy(message = "已撤销原$old，止损+止盈已作为 OCO 重新提交：${result.message}")
            result.outcome == CommandOutcome.UNKNOWN -> result.copy(message = "原${old}已撤销；${result.message}")
            else -> result.copy(message = "原${old}已撤销，但 OCO 被拒：${result.message}；仓位当前没有$old，请立即处理")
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
        if (!order.standaloneEditable) return refused("这张订单不能单独修改，请刷新后重试")
        if (lotsHundredths <= order.filledLotsHundredths) return refused("数量须大于已成交的 ${order.filledLotsHundredths / 100} 张")
        val estimate = estimate(accountId, order.request.copy(entryPrice = price, lotsHundredths = lotsHundredths, stopLoss = null, takeProfit = null),
            modifying = true, restingOnly = true)
        val position = accountFlows[accountId]?.value?.positions?.firstOrNull { it.symbol == order.request.symbol }
        val reverses = position != null && position.side != order.request.side && lotsHundredths > position.lotsHundredths
        return estimate.copy(warnings = estimate.warnings + listOfNotNull(position?.takeIf { reverses }?.let { "数量大于当前净仓 ${it.lotsHundredths / 100} 张，全部成交后会反向持仓" }))
    }

    private fun estimate(accountId: String, request: OrderRequest, modifying: Boolean = false, restingOnly: Boolean = false): OrderPreview = try {
        validateContinuous(request)
        require(market.value.tradingReady) { market.value.statusMessage.ifBlank { "交易连接未就绪" } }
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

    private suspend fun command(accountId: String, requestId: String, signature: String, action: suspend () -> TradeResult): TradeResult = commandLock.withLock {
        val key = "$accountId/$requestId"
        results[key]?.let { return@withLock if (it.first == signature) it.second else TradeResult(false, "同一请求 ID 不可用于不同指令") }
        val result = try {
            require(requestId.length in 1..50 && requestId.all { it.isLetterOrDigit() || it == '-' }) { "请求 ID 无效" }
            require(connected && !connecting && !synchronizing && unknownCommands.isEmpty() && awaiting.isEmpty()) { market.value.statusMessage }
            require(accounts.first { it.id == accountId }.readOnly.not()) { "账户为只读" }
            action()
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: IllegalArgumentException) { TradeResult(false, safeMessage(e.message ?: "请求无效")) }
        catch (_: Exception) { TradeResult(false, "操作未完成，请刷新账户状态后核对") }
        results[key] = signature to result
        lock.withLock {
            localEvents[accountId] = ((localEvents[accountId] ?: emptyList()) + ActivityEvent(now(), result.message)).takeLast(200)
            rebuild()
        }
        result
    }

    private suspend fun sendWrite(account: String, requestId: String, kind: String, entity: Long?, route: String, body: JsonObject): TradeResult {
        val key = "$account/$requestId"
        val wait = lock.withLock { Awaiting(account, kind, entity, tag(requestId), now(),
            entity?.let { book.orderVersion(it)?.long("id") } ?: 0,
            if (body["stopPrice"] != null) "stopPrice" else if (body["price"] != null) "price" else null,
            body.priceValue("stopPrice") ?: body.priceValue("price"),
            if (kind == "close") book.list("position").firstOrNull { it.long("accountId")?.toString() == account && it.long("contractId") == entity }?.long("id") else null) }
        lock.withLock {
            awaiting[key] = wait
            if (kind == "place") {
                val contract = contractSpecs.entries.firstOrNull { it.value.symbol == body.str("symbol") }?.key
                if (contract != null) tradeFillTracker.prepareEntry(book, account.toLong(), contract,
                    body.str("action") ?: "", body.long("orderQty") ?: 0, wait.tag)
            }
            publish()
        }
        return try {
            val response = rest("POST", route, body).jsonObject
            val failure = response.str("failureReason")
            if (failure != null && failure != "Success") {
                lock.withLock {
                    awaiting.remove(key)
                    if (kind == "place") tradeFillTracker.rejectEntry(account.toLong(), wait.tag)
                }
                TradeResult(false, "Tradovate 拒绝：${safeMessage(response.str("failureText") ?: failure)}")
            } else {
                val placing = kind == "place" || kind == "protect"
                if (placing && response.long("orderId") == null) throw TradovateRemoteException(0, "缺少订单回执 ID，无法确认结果")
                // placeOCO answers with the second order's id as ocoId; without it the other leg is not confirmed.
                if (route == "order/placeoco" && (response.long("ocoId") ?: 0) <= 0) throw TradovateRemoteException(0, "缺少 OCO 另一条订单的回执 ID，无法确认结果")
                lock.withLock {
                    if (placing) awaiting[key] = wait.copy(entity = response.long("orderId"))
                    if (kind == "place") {
                        tradeFillTracker.acceptEntry(account.toLong(), wait.tag, response.long("orderId")!!)
                        tradeFillTracker.drain(book, authorizedAccounts).forEach { tradeEvents.tryEmit(it) }
                    }
                    reconcile(); publish()
                }
                TradeResult(true, "Tradovate 已受理，最终结果以服务器订单/成交更新为准", response.long("orderId")?.toString() ?: entity?.toString())
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { lock.withLock { unknownCommands.add(key); publish() } }
            throw cancel
        } catch (error: Exception) {
            val certainRejection = error is TradovateRemoteException && error.status in 400..499
            lock.withLock {
                if (certainRejection) {
                    awaiting.remove(key)
                    if (kind == "place") tradeFillTracker.rejectEntry(account.toLong(), wait.tag)
                } else unknownCommands.add(key)
                publish()
            }
            if (certainRejection) TradeResult(false, safeMessage(error.message ?: "请求被拒绝"))
            else TradeResult(false, "交易结果未知，未自动重试。请到 Tradovate 官网核对，当前会话已暂停发送交易指令。", outcome = CommandOutcome.UNKNOWN)
        }
    }

    private fun reconcile(fullSnapshot: Boolean = false, deletedPositionId: Long? = null, deletedOrderId: Long? = null) {
        val completed = awaiting.filter { (_, wait) ->
            if (wait.account.toLongOrNull() !in authorizedAccounts) return@filter false
            val completeAccount = fullSnapshot && book.list("account").any { it.long("id")?.toString() == wait.account }
            when (wait.kind) {
                "place", "protect" -> book.list("order").any { it.long("accountId")?.toString() == wait.account &&
                    (wait.entity != null && it.long("id") == wait.entity || it.str("clOrdId") == wait.tag) }
                "modify" -> book.item("order", wait.entity ?: 0)?.let { order ->
                    val version = book.orderVersion(wait.entity ?: 0)
                    !activeOrder(order) || order.str("clOrdId") == wait.tag || version != null &&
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
