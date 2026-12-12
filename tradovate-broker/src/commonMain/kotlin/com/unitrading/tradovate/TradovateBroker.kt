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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlinx.datetime.plus
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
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
    private val nativeMemorySeriesLimit: Int = 24,
) : BrokerPlugin, RegularChartHistory, RangeChartFeed, ContinuousContractBinding, NativeContinuousMarket {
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
    private val productCatalog = TradovateProductCatalog()
    private val contractSpecs = mutableMapOf<Long, Instrument>()
    private data class ContinuousRoute(val productId: Long, val spec: Instrument, val checkedAt: Long? = null, val validUntil: Long = 0)
    private var continuousRoutes = emptyMap<String, ContinuousRoute>()
    private data class NativeConfig(val mode: NativeFuturesMode, val demoOrders: Boolean)
    private data class NativePast(val directory: NativeTradovateDirectory, val records: List<FuturesRollRecord>, val preferDated: Boolean = true) {
        fun withRecentHours(recent: NativeTradovateDirectory): NativePast {
            val calendar = directory.calendar
            val last = calendar.sessions.last()
            val newer = recent.calendar.sessions.filter { it.tradingDate > last.tradingDate && it.opensAt >= last.closesAt }
            if (newer.isEmpty()) return this
            return copy(directory = directory.copy(calendar = FuturesExchangeCalendar(calendar.revision, calendar.sessions + newer,
                calendar.unknownTradingDates - newer.map(FuturesExchangeSession::tradingDate).toSet())))
        }
    }
    private data class NativeRoute(val directory: NativeTradovateDirectory, val socket: TradovateSocket,
        val mode: NativeFuturesMode, val status: NativeContinuousStatus, val records: List<FuturesRollRecord>, val past: NativePast? = null,
        val projectionRevision: Long = 0) {
        val chartDirectory get() = past?.directory ?: directory
        val chartRecords get() = past?.records ?: records
        val chartLedgerRevision = chartRecords.filter { record ->
            chartDirectory.timeline.boundaries.any(record.evidence.boundary::matches)
        }.maxOfOrNull { it.generation } ?: 0L
    }
    private data class NativeViewBasis(val active: BrokerFuturesId?, val historyRevision: Long, val ledgerRevision: Long,
        val coverageStart: Long?, val projectionRevision: Long, val market: String, val official: String? = null) {
        fun samePrices(other: NativeViewBasis) = active == other.active && historyRevision == other.historyRevision &&
            projectionRevision == other.projectionRevision && market == other.market && official == other.official
    }
    private data class NativeView(val basis: NativeViewBasis, val builtAt: Long, val raw: List<Candle>, val adjusted: List<Candle>,
        val adjustmentComplete: Boolean, val warning: String?, val sourceFingerprint: Long,
        val lastSourceBar: Long?, val missing: List<CandleHistorySpan>, val defaultState: NativeDefaultHistoryState?,
        val nextBefore: Long?, val sourceLimit: Long? = null, val official: NativeCachedReference? = null,
        val coverage: List<CandleHistorySpan> = emptyList()) {
        val defaultReady get() = defaultState?.finished == true
    }
    private data class NativePriceAppend(val from: NativeViewBasis, val to: NativeViewBasis,
        val effectiveAt: Long, val tradingDate: kotlinx.datetime.LocalDate, val difference: Long)
    private val officialBases = MutableStateFlow<Map<String, String>>(emptyMap())
    private val priceAppends = MutableStateFlow<Map<String, List<NativePriceAppend>>>(emptyMap())
    private data class NativeRevision(val generation: Long, val change: NativeRawRevision)
    private val rawChartRevisions = MutableStateFlow<Map<String, List<NativeRevision>>>(emptyMap())
    private val neededNativeRepairs = mutableMapOf<Pair<String, Timeframe>, CandleHistorySpan>()
    private var nativeProjectionRevision = 0L
    private data class ChartPageMemo(val version: NativeHistoryVersion, val span: CandleHistorySpan, val result: HistoricalRangeResult)
    private val chartPages = linkedMapOf<Pair<Pair<String, Timeframe>, CandleHistorySpan>, ChartPageMemo>()
    private val nativePageReads = Array(16) { Mutex() }
    private data class NativeStream(val key: NativeRawSeries, val calendar: FuturesExchangeCalendar, val socket: TradovateSocket,
        val liveOnly: Boolean)
    private data class NativeStreamBars(val stream: NativeStream, val candles: List<Candle>, val archivedThrough: Long = -1)
    private data class NativeArchive(val stream: NativeStream, val candles: List<Candle>, val repairs: Map<Long, Candle?>)
    private data class CachedNativeView(val series: NativeCacheSeries, val contract: DatedFuturesContract, val preview: NativeCachedPreview)
    private data class NativePublication(val routes: Map<String, NativeRoute> = emptyMap(),
        val views: Map<Pair<String, Timeframe>, NativeView> = emptyMap(),
        val live: Map<Pair<String, Timeframe>, NativeStreamBars> = emptyMap(),
        val previews: Map<Pair<String, Timeframe>, CachedNativeView> = emptyMap())
    private val nativeConfig = MutableStateFlow(NativeConfig(NativeFuturesMode.DISABLED, false))
    private val nativePublication = MutableStateFlow(NativePublication())
    private val nativeStreams = MutableStateFlow<Map<Pair<String, Timeframe>, NativeStream>>(emptyMap())
    private val nativeDirty = mutableMapOf<String, NativeArchive>()
    private val nativeRepairsPending = MutableStateFlow<Set<String>>(emptySet())
    private val pendingSourceRepairs = MutableStateFlow<Set<Pair<String, Timeframe>>>(emptySet())

    private fun repairing(root: String, frame: Timeframe) = (root to nativeSourceFrame(frame)) in pendingSourceRepairs.value
    private val displayedNativeHistory = MutableStateFlow<Map<String, NativeDisplayedHistory>>(emptyMap())
    override fun nativeDisplayedHistory(symbol: String) = displayedNativeHistory.value[symbol]
    private fun displayHistory(symbol: String, bars: List<Candle>, official: OfficialReferenceHistory? = null,
        cached: Boolean = false, reference: NativeCachedReference? = null) {
        val first = bars.firstOrNull()?.timeMs ?: return
        displayedNativeHistory.update { old ->
            val prior = old[symbol]
            val cutoff = listOfNotNull(official?.bars?.lastOrNull()?.candle?.timeMs, reference?.ranges?.lastOrNull()?.end?.minus(1), prior?.referenceCutoff).maxOrNull()
            old + (symbol to NativeDisplayedHistory(minOf(first, prior?.earliest ?: first), official?.symbol ?: reference?.symbol ?: prior?.officialSymbol, cached, cutoff))
        }
    }
    private val nativeErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    private val nativeRetry = mutableMapOf<String, Long>()
    private val nativeViewRetry = mutableMapOf<Pair<String, Timeframe>, Pair<NativeViewBasis, Long>>()
    private var nativeGeneration = 0L
    private val nativeReviews = mutableMapOf<String, Job>()
    private val nativeBuilders = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val nativePreviewReads = mutableMapOf<Pair<Pair<String, Timeframe>, NativeFuturesMode>, CompletableDeferred<Unit>>()
    private val nativePreviewMiss = linkedMapOf<Pair<Pair<String, Timeframe>, NativeFuturesMode>, Long>()
    private val nativeNeedsGap = mutableMapOf<Pair<String, Timeframe>, Boolean>()
    private val nativeRecentlyUsed = linkedMapOf<Pair<String, Timeframe>, Long>()
    private var nativeUseSequence = 0L
    private class NativeOpening(val id: Long, val started: TimeMark) {
        val milestones = mutableSetOf<String>()
    }
    private val nativeOpenings = MutableStateFlow<Map<Pair<String, Timeframe>, NativeOpening>>(emptyMap())
    private val nativeFetchSlots = Semaphore(2)
    private val nativeCacheWriteSlots = Semaphore(2)
    private val pendingNativeSaves = MutableStateFlow<Set<Job>>(emptySet())
    private val nativeHistoryExpansion = Array(8) { Mutex() }
    private val nativeHistoryLogs = NativeHistoryLogs(candleCacheStore)
    private var nativeChartIntents = emptyList<Pair<String, Timeframe>>()
    private var nativeExtendedIntents = emptySet<Pair<String, Timeframe>>()
    private val nativeData by lazy {
        candleCacheStore?.let { store -> TradovateNativeHistory(store, descriptor.id, now, { credentials.hosts.market },
            credentials.environment.marketHost, publishedThrough = ::nativePublishedThrough,
            publishedFrom = ::nativePublishedFrom, onHistoryChanged = ::publishNativeHistoryChange, continuousCapacity = chartCacheCapacity) { month, frame, from, until ->
            datedHistoricalRange(month.broker.symbol, frame, from, until, month.broker.contractId)
        } }
    }
    private fun officialProvider(store: CandleCacheStore) = OfficialHistoryProvider(store, now, ::officialHistoryId,
        { symbol, frame, from, until -> datedHistoricalRange(symbol, frame, from, until, officialHistory = true) },
        ::officialEarlierExists)
    private var officialHistory = candleCacheStore?.let(::officialProvider)
    private data class OfficialIdentity(val source: TradovateHosts, val productId: Long, val id: Long?, val checked: Long)
    private val nativeBridgeChecks = mutableMapOf<String, Triple<TradovateSocket, BrokerFuturesId?, Long>>()
    private val officialIdentities = mutableMapOf<String, OfficialIdentity>()
    private val officialDiscoveryLocks = Array(8) { Mutex() }
    private suspend fun officialHistoryId(directory: NativeTradovateDirectory, name: String): Long? =
        officialDiscoveryLocks[(name.hashCode() and Int.MAX_VALUE) % officialDiscoveryLocks.size].withLock {
            discoverOfficialIdentity(directory, name)
        }

    private suspend fun discoverOfficialIdentity(directory: NativeTradovateDirectory, name: String): Long? {
        val source = credentials.hosts
        val product = directory.registry.contracts.first().broker.productId
        val cached = lock.withLock { officialIdentities[name] }
        if (cached != null && cached.source == source && cached.productId == product &&
            now() - cached.checked in 0 until (if (cached.id == null) 30_000L else 300_000L)) return cached.id
        val id = discoveryOrNull {
            val encoded = name.encodeURLParameter()
            val alias = discoveryOrNull { rest("GET", "contract/find?name=$encoded") as? JsonObject }?.takeIf { it.str("name") == name }
                ?: rest("GET", "contract/suggest?t=$encoded&l=8").jsonArray.filterIsInstance<JsonObject>()
                    .filter { it.str("name") == name }.distinctBy { it.long("id") }.single()
            val contract = requireNotNull(alias.long("id")).also { require(it > 0) }
            require(directory.registry.contracts.none { it.broker.contractId == contract })
            val direct = alias.long("productId")
            val linked = alias.long("contractMaturityId")?.let { mid ->
                val maturity = rest("GET", "contractMaturity/item?id=$mid").jsonObject
                require(mid > 0 && maturity.long("id") == mid)
                requireNotNull(maturity.long("productId")).also { require(direct == null || it == direct) }
            } ?: requireNotNull(direct)
            require(linked > 0)
            if (linked != product) {
                val metadata = rest("GET", "product/item?id=$linked").jsonObject
                val base = requireNotNull(directory.reference).product
                require(metadata.long("id") == linked && metadata.str("name") == name &&
                    (metadata.str("exchange") == directory.registry.product.exchange ||
                        base.long("exchangeId")?.let { it == metadata.long("exchangeId") } == true))
            }
            contract
        }
        lock.withLock { if (credentials.hosts == source) officialIdentities[name] = OfficialIdentity(source, product, id, now()) }
        return id
    }

    private suspend fun officialEarlierExists(symbol: String, frame: Timeframe, until: Long): Boolean? {
        val load = ChartLoad(emptyList(), extended = true)
        val socket = marketSocket ?: return null
        val range = buildJsonObject {
            put("closestTimestamp", Instant.fromEpochMilliseconds(until - 1).toString())
            put("asMuchAsElements", 1)
        }
        return discoveryOrNull {
            val budget = currentCoroutineContext()[NativeChartBudget]
            suspend fun requestProbe() = preloadPage(symbol to frame, load, range, historyOnly = true, strictHistory = true, expectedSocket = socket)
            if (budget == null) requestProbe() else {
                if (budget.claim() == null) return@discoveryOrNull null
                withTimeout(budget.remainingMs.coerceAtLeast(1L)) { nativeFetchSlots.withPermit { requestProbe() } }
                budget.record(load.pageBarCount)
            }
            require(!load.failed && load.complete && marketSocket === socket)
            require(load.candles.all { it.timeMs < until })
            load.candles.isNotEmpty()
        }
    }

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
        val sourceSymbol: String = series.first, val native: NativeStream? = null) {
        var verifiedLiveSource = false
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
    private class PreloadPage(val load: ChartLoad, val historyOnly: Boolean, val strictHistory: Boolean,
        val series: Pair<String, Timeframe>) {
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
        val catalogSource = credentials.hosts
        scope.launch {
            productCatalog.refresh(candleCacheStore, descriptor.id, catalogSource.api, now(),
                { !stopped && credentials.hosts == catalogSource }, beforeRefresh = waitForForeground@{
                    delay(8_000)
                    // Foreground resolution owns the paced REST budget during a cold open.
                    repeat(12) {
                        if (lock.withLock { nativeReviews.isEmpty() }) return@waitForForeground
                        delay(1_000)
                    }
                }) { path -> rest("GET", path) }
        }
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
                    quoteWatchJobs[symbol]?.isActive != true && continuousRoutes[symbol]?.spec?.tradeSymbol == null &&
                        needsContinuousCheck(symbol, force = false)
                } }) refreshQuoteWatch()
                if (nativeConfig.value.mode != NativeFuturesMode.DISABLED) refreshNativeTargets()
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
            nativePublication.value = nativePublication.value.copy(live = emptyMap())
            minuteRecoveryJobs.values.forEach { it.cancel() }; minuteRecoveryJobs.clear()
            regularRetryAt.clear(); regularSeries.values.forEach { it.restart() }
            quoteSides.clear(); quotes = emptyMap(); realTimeQuoteSymbols.clear()
            activeDom = null; subscribedDom = null; domTimeMs = null
            mutableOrderFlow.value = OrderFlowSnapshot(statusMessage = "行情重连，等待深度订阅")
        }
        try {
            lateinit var socket: TradovateSocket
            socket = TradovateSocket(wire.socket(credentials.hosts.marketUrl), scope, { frame -> marketEvent(socket, frame) }) closed@{
                if (marketSocket !== socket) return@closed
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
            val builders = lock.withLock {
                resetRangeCharts()
                nativeBuilders.values.toList() + nativeReviews.values.toList()
            }
            builders.forEach { it.cancel() }; builders.joinAll()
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
            pendingNativeSaves.value.toList().joinAll()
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
            suspend fun suggest(root: String) = (rest("GET", "contract/suggest?t=${root.encodeURLParameter()}&l=100") as? JsonArray)
                ?.filterIsInstance<JsonObject>() ?: error("合约搜索返回无效")
            val specific = FuturesDeliveryQuery.parse(text)
            val direct = if (specific == null) suggest(text) else {
                val names = specific.names()
                val batch = discoveryOrNull { rest("GET", "contract/finds?names=" + names.joinToString(",").encodeURLParameter()).jsonArray }
                    .orEmpty().filterIsInstance<JsonObject>().filter { it.str("name") in names }
                batch.ifEmpty { names.mapNotNull { name ->
                    discoveryOrNull { rest("GET", "contract/find?name=$name").jsonObject }?.takeIf { it.str("name") in names }
                } }
            }
            val matches = productCatalog.matching(text)
            val roots = if (direct.isEmpty() && matches.isEmpty())
                discoveryOrNull { rest("GET", "product/suggest?t=${text.encodeURLParameter()}&l=8").jsonArray }
                    .orEmpty().filterIsInstance<JsonObject>().filter { it.str("productType") == "Futures" }.mapNotNull { it.str("name") }
                else matches.map { it.root }
            val expanded = if (direct.any { it.str("name")?.startsWith(text, true) == true }) emptyList()
                else roots.distinct().filter { it != text }.take(4).flatMap { root -> discoveryOrNull { suggest(root) }.orEmpty() }
            val contracts = (direct + expanded).distinctBy { it.long("id") }.take(100).ifEmpty {
                listOfNotNull(discoveryOrNull { rest("GET", "contract/find?name=${text.encodeURLParameter()}").jsonObject }
                    ?.takeIf { it.str("name") == text })
            }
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
        if (nativeConfig.value.mode != NativeFuturesMode.DISABLED) scope.launch { refreshNativeTargets() }
    }

    override suspend fun refreshContinuousQuotes(symbols: Set<String>) {
        if (symbols.any { nativeFuturesProduct(it) != null }) refreshNativeTargets(force = true)
        val targets = symbols.filter { it.startsWith("@") && continuousRoutes.containsKey(it) }.distinct()
        val previousJobs = lock.withLock { targets.mapNotNull { quoteWatchJobs.remove(it) } }
        previousJobs.forEach { it.cancel() }; previousJobs.joinAll()
        if (watching?.first in targets) { continuousJob?.cancelAndJoin(); continuousJob = null }
        coroutineScope { targets.map { symbol -> async {
            refreshContinuous(symbol, force = true)
            // Each product can restart its own displayed chart without waiting for other products.
            if (usesContinuousPriceMatching(symbol)) watched.filter { it.first == symbol }.forEach { startWatch(it, forceRefresh = true) }
        } }.awaitAll() }
        syncWatchQuotes()
    }

    override fun configureNativeFutures(mode: NativeFuturesMode, demoOrders: Boolean) {
        val config = NativeConfig(mode, demoOrders && descriptor.environment == BrokerEnvironment.REMOTE_DEMO)
        if (nativeConfig.value == config) return
        nativeConfig.value = config
        scope.launch {
            commandLock.withLock {
                lock.withLock {
                    if (nativeConfig.value != config) return@launch
                    nativeReviews.values.forEach { it.cancel() }
                    nativeReviews.clear()
                    nativeBuilders.values.forEach { it.cancel() }
                    nativeBuilders.clear()
                    nativeRetry.clear()
                    nativeViewRetry.clear()
                    nativePreviewMiss.clear()
                    nativeErrors.value = emptyMap()
                    nativePublication.value = if (mode == NativeFuturesMode.DISABLED) NativePublication()
                        else nativePublication.value.copy(
                            routes = nativePublication.value.routes.mapValues { (_, route) ->
                                route.copy(mode = mode, status = route.status.copy(
                                    backAdjusted = mode == NativeFuturesMode.BACK_ADJUSTED,
                                    demoOrders = false, validUntil = if (config.demoOrders) null else route.status.validUntil))
                            })
                    rebuild()
                }
            }
            nativeChartIntents.forEach { (symbol, frame) -> prepareNativeChartPreview(symbol, frame) }
            applyNativeChartTargets()
            refreshNativeTargets()
        }
    }

    private fun nativeCacheSeries(symbol: String, frame: Timeframe) =
        NativeCacheSeries(descriptor.id, "${credentials.hosts.api}/${credentials.hosts.market}", symbol, frame)

    override fun prepareNativeChartPreview(symbol: String, frame: Timeframe) {
        scope.launch { readChartPreview(symbol, frame) }
    }

    private suspend fun readChartPreview(symbol: String, frame: Timeframe) {
        if (nativeFuturesProduct(symbol) == null || stopped) return
        val mode = nativeConfig.value.mode
        if (mode == NativeFuturesMode.DISABLED) return
        val engine = nativeData ?: return
        val key = symbol to frame
        val source = nativeCacheSeries(symbol, frame)
        val attempt = key to mode
        val (reading, owner) = lock.withLock {
            val published = nativePublication.value
            val memory = published.views[key]?.takeIf { it.basis.market == source.market }
            val preview = published.previews[key]?.takeIf { it.series == source && it.preview.mode == mode.name }
            if (nativeConfig.value.mode != mode || memory != null || preview != null ||
                now() < (nativePreviewMiss[attempt] ?: 0L)) return
            val pending = nativePreviewReads[attempt]
            if (pending != null) pending to false else
                CompletableDeferred<Unit>().also { nativePreviewReads[attempt] = it } to true
        }
        if (!owner) {
            reading.await()
            return
        }
        try {
            val end = now()
            traceHistory(symbol, frame, (end - frame.millis * NATIVE_PREVIEW_BARS).coerceAtLeast(0), end, "continuous-preview") { trace ->
                trace.mode = mode
                val cycle = engine.cacheCycle(source)
                val index = cycle.index
                val preview = index?.let { cycle.cache.preview(it, mode, end) }
                trace.outcome = "CONTINUOUS_CACHE_MISS"
                if (index == null || preview == null) {
                    lock.withLock {
                        if (engine.isCurrent(cycle)) {
                            nativePreviewMiss[attempt] = now() + 5_000L
                            if (nativePreviewMiss.size > 96) nativePreviewMiss.remove(nativePreviewMiss.keys.first())
                        }
                    }
                    return@traceHistory
                }
                lock.withLock {
                    if (stopped || nativeConfig.value.mode != mode || nativeCacheSeries(symbol, frame) != source ||
                        !engine.isCurrent(cycle) || cacheResetState.value.active || nativePublication.value.views.containsKey(key)) return@withLock
                    val state = nativePublication.value
                    val previews = state.previews + (key to CachedNativeView(source, index.active, preview))
                    nativePublication.value = state.copy(previews = previews.entries.sortedBy {
                        if (it.key in nativeChartIntents) Long.MAX_VALUE else nativeRecentlyUsed[it.key] ?: 0L
                    }.takeLast(32).associate { it.toPair() })
                    displayHistory(symbol, preview.candles, cached = true, reference = preview.reference)
                    trace.published = preview.candles.size
                    trace.outcome = "CONTINUOUS_CACHE_FIRST_DISPLAY"
                    trace.diskSnapshotHit = true
                    trace.chartEvidence = buildJsonObject {
                        put("earliestSnapshotMs", preview.candles.first().timeMs)
                        put("cachedThroughMs", preview.until)
                    }
                    nativeOpenStage(key, "chart-first-disk", preview.candles.size)
                    if (instruments.none { it.symbol == symbol }) rebuild() else publish()
                }
            }
        } finally {
            reading.complete(Unit)
            withContext(NonCancellable) { lock.withLock { if (nativePreviewReads[attempt] === reading) nativePreviewReads.remove(attempt) } }
        }
    }

    private fun nativeRoute(root: String, published: NativePublication = nativePublication.value): NativeRoute? = published.routes[root]?.takeIf {
        val time = now()
        marketReady && marketSocket === it.socket && it.socket.available && nativeConfig.value.mode == it.mode &&
            it.status.validUntil?.let { expiry -> time < expiry } == true &&
            it.status.nextRollAt?.let { cut -> time < cut } != false
    }

    override fun nativeStatus(symbol: String): NativeContinuousStatus? {
        val root = nativeFuturesProduct(symbol) ?: return null
        if (nativeConfig.value.mode == NativeFuturesMode.DISABLED) return null
        nativeRoute(root)?.let { return it.status }
        val previous = nativePublication.value.routes[root]
        val problem = nativeErrors.value[root]
        val phase = when {
            !marketReady || problem != null -> NativeRollPhase.DEGRADED
            previous?.socket === marketSocket && previous?.status?.nextRollAt?.let { now() >= it } == true -> NativeRollPhase.SWITCHING
            else -> NativeRollPhase.PREPARING
        }
        return NativeContinuousStatus(previous?.status?.generation ?: 0, phase, detail = problem ?: when (phase) {
            NativeRollPhase.DEGRADED -> "行情断开，等待重新核实"
            NativeRollPhase.SWITCHING -> "正在切换月份，等待验证"
            else -> "正在核实月份和交易时段"
        }, backAdjusted = nativeConfig.value.mode == NativeFuturesMode.BACK_ADJUSTED)
    }

    override fun nativeTimeline(symbol: String): FuturesTimeline? =
        nativeFuturesProduct(symbol)?.let { nativeRoute(it) }?.chartDirectory?.timeline

    override fun nativeCalendar(symbol: String): FuturesExchangeCalendar? =
        nativeFuturesProduct(symbol)?.let { nativeRoute(it) }?.chartDirectory?.calendar

    override fun nativeCoverageStart(symbol: String): Long? {
        val root = nativeFuturesProduct(symbol)
        val directory = if (root != null) nativeRoute(root)?.chartDirectory else nativePublication.value.routes.keys.asSequence()
            .mapNotNull { nativeRoute(it) }.map { it.chartDirectory }.firstOrNull { it.registry.bySymbol(symbol) != null }
        return directory?.timeline?.firstSession?.opensAt ?: directory?.calendar?.sessions?.firstOrNull()?.opensAt
    }

    override suspend fun nativeRollRecords(symbol: String): List<FuturesRollRecord> {
        val root = nativeFuturesProduct(symbol) ?: return emptyList()
        val boundaries = nativeRoute(root)?.chartDirectory?.timeline?.boundaries ?: return emptyList()
        return nativeData?.records(root).orEmpty().filter { record ->
            boundaries.any(record.evidence.boundary::matches)
        }
    }

    override suspend fun nativeRevalidateRoll(symbol: String, effectiveAt: Long): FuturesRollRecord? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val route = nativeRoute(root) ?: return null
        val engine = nativeData ?: return null
        val older = route.chartDirectory
        val index = older.timeline.boundaries.indexOfFirst { it.effectiveAt == effectiveAt }
        if (index < 0) return null
        val (directory, records) = nativeFetchSlots.withPermit {
            val revised = engine.revalidateVolume(older, effectiveAt)
            val cut = revised.timeline.boundaries[index]
            revised to engine.refreshLedger(revised, now(), refreshLatest = false, revalidateAt = cut.effectiveAt)
        }
        val cut = directory.timeline.boundaries[index]
        lock.withLock {
            if (nativeRoute(root) !== route || root in nativeRepairsPending.value) return null
            val publication = nativePublication.value
            val candidate = route.copy(past = NativePast(directory, records))
            val revised = if (chartCuts(route, now()) == chartCuts(candidate, now())) candidate
                else candidate.copy(projectionRevision = ++nativeProjectionRevision)
            nativePublication.value = publication.copy(routes = publication.routes + (root to revised))
            rebuild()
        }
        refreshNativeViews()
        return records.lastOrNull { it.evidence.boundary.matches(cut) }
    }

    private suspend fun <T> traceHistory(symbol: String, frame: Timeframe, from: Long, until: Long, stage: String,
        action: suspend (NativeHistoryTrace) -> T): T {
        currentCoroutineContext()[NativeHistoryTrace]?.let { return action(it) }
        val trace = NativeHistoryTrace(symbol, frame, from, until, stage, credentials.hosts.market)
        val opening = nativeOpenings.value[symbol to frame]
        trace.chartOpenId = opening?.id
        return withContext(trace) {
            try { trace.timed("total") { action(trace) } }
            catch (cancel: CancellationException) { trace.outcome = "CANCELLED"; trace.stopReason = "CANCELLED"; throw cancel }
            catch (error: Exception) { trace.outcome = "FAILED"; throw error }
            finally {
                trace.elapsedSinceOpenUs = opening?.started?.elapsedNow()?.inWholeMicroseconds
                if (stage != "live-check" || trace.requestsSent > 0 || trace.restRequests > 0 || trace.dailyEvaluated || trace.outcome == "FAILED")
                    withContext(NonCancellable) { runCatching { nativeHistoryLogs.save(trace) } }
            }
        }
    }

    override suspend fun nativeHistory(symbol: String, frame: Timeframe, from: Long, until: Long,
        includeRetired: Boolean): NativeFuturesHistory? {
        if (nativeFuturesProduct(symbol) == null) return null
        require(from in 0 until until)
        return traceHistory(symbol, frame, from, until, "source") { trace ->
            readNativeHistory(symbol, frame, from, until, includeRetired, trace)?.also {
                trace.rawBars = it.sourceBars.size
                trace.outcome = if (it.missing.isEmpty()) "SOURCE_READY" else "SOURCE_INCOMPLETE"
            }
        }
    }

    private suspend fun readNativeHistory(symbol: String, frame: Timeframe, from: Long, until: Long,
        includeRetired: Boolean, trace: NativeHistoryTrace, cycle: NativeCacheCycle? = null, chartReference: Boolean = false): NativeFuturesHistory? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val data = nativeData ?: return null
        val first = nativeRoute(root) ?: return null
        trace.route(first.status.active)
        val budget = currentCoroutineContext()[NativeChartBudget]
        val ordinaryChart = budget != null
        val localOnly = budget?.localOnly == true
        fun repairsPending() = if (ordinaryChart) repairing(root, frame) else root in nativeRepairsPending.value
        var expansionWarning: String? = null
        fun needsEarlier(directory: NativeTradovateDirectory): Boolean = directory.timeline.firstSession?.let { day ->
            from < if (frame.isDaily) nativeDateStamp(day.tradingDate) else day.opensAt
        } == true
        suspend fun expand(cachedOnly: Boolean = false, maxPairs: Int = Int.MAX_VALUE) {
            val mutex = nativeHistoryExpansion[(root.hashCode() and Int.MAX_VALUE) % nativeHistoryExpansion.size]
            mutex.withLock {
                val current = nativeRoute(root) ?: return@withLock
                if (!needsEarlier(current.chartDirectory)) return@withLock
                val reviewed = try {
                    suspend fun extend() = data.historicalVolumes(current.chartDirectory, frame, from, { directory, month ->
                        trace.oldMonthChecks++
                        nativeLookupMonth(directory, month)
                    }, cachedOnly, maxPairs)
                    if (ordinaryChart) extend() else nativeFetchSlots.withPermit { extend() }
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    trace.directoryFailure = "HISTORICAL_EVIDENCE_INCOMPLETE"
                    expansionWarning = "更早月份或换月证据待核实 · ${safeMessage(error.message ?: "请稍后重新拖动重试")}"
                    return@withLock
                }
                val expanded = reviewed.timeline
                val previous = current.chartDirectory.timeline
                if (expanded.matches(previous)) return@withLock
                val checked = now()
                if (expanded.firstSession?.opensAt?.let { it <= (previous.firstSession?.opensAt ?: 0L) } != true ||
                    expanded.at(checked)?.broker != previous.at(checked)?.broker ||
                    previous.boundaries.any { old -> expanded.boundaries.none(old::matches) } ||
                    expanded.upcoming(checked)?.let { previous.upcoming(checked)?.matches(it) != true } == true) {
                    trace.timelineDecision = "EXPANSION_WOULD_CHANGE_CONFIRMED_CHAIN"
                    return@withLock
                }
                val records = data.refreshLedger(reviewed, checked, refreshLatest = false)
                lock.withLock publishExtension@{
                    if (nativeRoute(root) !== current || repairsPending()) return@publishExtension
                    val state = nativePublication.value
                    val updated = current.copy(past = NativePast(reviewed, records, preferDated = maxPairs != 1))
                    val previousBasis = nativeBasis(root, current)
                    val nextBasis = nativeBasis(root, updated)
                    val views = state.views.mapValues { (series, view) ->
                        val firstBar = view.raw.firstOrNull()?.timeMs
                        if (nativeFuturesProduct(series.first) == root && view.basis == previousBasis && firstBar != null &&
                            previous.boundaries.filter { it.effectiveAt > firstBar } == expanded.boundaries.filter { it.effectiveAt > firstBar } &&
                            current.chartRecords.filter { it.evidence.boundary.effectiveAt > firstBar } ==
                            records.filter { it.evidence.boundary.effectiveAt > firstBar }) view.copy(basis = nextBasis)
                        else view
                    }
                    // Prepending an older interval cannot change recent bars after the added cuts.
                    nativePublication.value = state.copy(routes = state.routes + (root to updated), views = views)
                    publish()
                }
            }
        }
        if (repairsPending()) return null
        val provider = officialHistory
        val cacheSeries = nativeCacheSeries(symbol, frame)
        val useReference = chartReference && !includeRetired && provider != null && first.status.phase == NativeRollPhase.ACTIVE
        if (useReference && needsEarlier(first.chartDirectory)) {
            if (!ordinaryChart) expand(cachedOnly = true)
            else {
                val archivedOwners = cycle?.index?.blocks.orEmpty().asSequence().filter {
                    it.span.end > from && it.span.start < until && it.source.broker != first.status.active
                }.map { it.source.broker }.distinct().take(3).count()
                if (archivedOwners > 0) expand(cachedOnly = true, maxPairs = archivedOwners)
            }
        }
        var chartRoute = nativeRoute(root) ?: return null
        val chartCut = chartRoute.chartDirectory.timeline.observedRolls(now()).lastOrNull()
        val officialNeeded = needsEarlier(chartRoute.chartDirectory) || chartCut?.let {
            from < (if (frame.isDaily) nativeDateStamp(it.tradingDate) else it.effectiveAt)
        } == true
        var prefix: HybridPrefix? = null
        if (useReference && officialNeeded) {
            val cachedOwner = chartRoute.past?.preferDated == true || cycle?.index?.blocks?.any { it.span.start < (chartCut?.effectiveAt ?: from) } == true
            if (!localOnly && chartCut == null && !cachedOwner && needsEarlier(chartRoute.chartDirectory) &&
                officialHistoryId(chartRoute.directory, requireNotNull(FuturesProductRegistry[root]).spec.officialHistorySymbol) != null) {
                // Share the one possible predecessor review across all cycles of this open chart and product.
                val canCheck = lock.withLock {
                    val prior = nativeBridgeChecks[root]
                    if (ordinaryChart && prior?.first === chartRoute.socket && prior.second == chartRoute.status.active &&
                        now() - prior.third in 0 until 300_000L) false else {
                        if (ordinaryChart) nativeBridgeChecks[root] = Triple(chartRoute.socket, chartRoute.status.active, now())
                        true
                    }
                }
                if (canCheck) {
                    expand(maxPairs = 1)
                    chartRoute = nativeRoute(root) ?: return null
                }
            }
            if (ordinaryChart) return readHybridChart(chartRoute, data, symbol, frame, from, until, trace, cycle, true)
            val basisBefore = nativeBasis(root, chartRoute)
            fun current() = officialHistory === provider && nativeRoute(root)?.let { nativeBasis(root, it) } == basisBefore &&
                !cacheResetState.value.active && !stopped
            prefix = discoveryOrNull {
                suspend fun reference() = provider?.page(cacheSeries, chartRoute.chartDirectory, nativeSourceFrame(frame),
                    from, until, chartRoute.chartRecords, cachedOwner, data::bridgeDaily, ::current)
                if (ordinaryChart) reference() else nativeFetchSlots.withPermit { reference() }
            }
            if (!current()) return null
            if (prefix == null) {
                trace.officialSymbol = requireNotNull(FuturesProductRegistry[root]).spec.officialHistorySymbol
                trace.officialStatus = "UNAVAILABLE"
                expansionWarning = OFFICIAL_HISTORY_UNAVAILABLE
            } else expansionWarning = null
        }
        if (ordinaryChart) return readHybridChart(chartRoute, data, symbol, frame, from, until, trace, cycle, useReference)
        if (prefix == null && needsEarlier(chartRoute.chartDirectory)) expand()
        val route = nativeRoute(root) ?: return null
        if (repairsPending()) return null
        val basis = nativeBasis(root, route)
        suspend fun read(current: NativeViewBasis): NativeFuturesHistory? {
            val version = nativeVersion(symbol, route, current, route.mode, true)
            val start = prefix?.end ?: from
            val dated = if (start >= until) NativeFuturesHistory(route.chartDirectory.timeline, emptyList(), nativeSourceFrame(frame),
                emptyList(), route.chartRecords, marketSource = "${descriptor.id}/${credentials.hosts.market}")
            else trace.timed("sourceHistory") {
                suspend fun dated() = data.history(route.chartDirectory, frame, start, until, includeRetired, route.chartRecords, cycle)
                if (ordinaryChart) dated() else nativeFetchSlots.withPermit { dated() }
            }
            val result = prefix?.let { part ->
                val missing = rawMissingSpans(CandleHistorySpan(from, part.end), part.spans)
                dated.copy(official = part.history, officialStatus = part.status, missing = missing + dated.missing,
                    coverage = CandleHistorySpan(from, dated.coverage?.end?.coerceAtLeast(part.end) ?: part.end),
                    warning = part.notice ?: dated.warning)
            } ?: dated
            return result.takeIf { nativeRoute(root)?.let { nativeBasis(root, it).samePrices(current) && it.mode == route.mode } == true && !repairsPending() }
                ?.copy(rawHistoryRevision = current.historyRevision, warning = expansionWarning ?: result.warning, nativeVersion = version)
        }
        val firstRead = read(basis)
        if (firstRead != null) return firstRead
        // A read may itself repair a known interval. Retry from the now-cached rows under the new raw version.
        val replacement = nativeRoute(root) ?: return null
        val updated = nativeBasis(root, replacement)
        if (repairsPending() || replacement.mode != route.mode ||
            !basis.copy(historyRevision = updated.historyRevision).samePrices(updated) ||
            !replacement.chartDirectory.timeline.matches(route.chartDirectory.timeline)) return null
        return if (updated.historyRevision != basis.historyRevision) read(updated) else null
    }

    /** Establish the dated suffix from the present owner. An older island cannot extend it across an unproved session. */
    private suspend fun readHybridChart(route: NativeRoute, data: TradovateNativeHistory, symbol: String,
        frame: Timeframe, from: Long, until: Long, trace: NativeHistoryTrace, cycle: NativeCacheCycle?,
        allowOfficial: Boolean): NativeFuturesHistory? {
        val root = requireNotNull(nativeFuturesProduct(symbol))
        val before = nativeBasis(root, route)
        val result = readHybridChartOnce(route, data, symbol, frame, from, until, trace, cycle, allowOfficial)
        if (result != null) return result
        // Filling an L1 hole can itself advance the raw revision. Re-read the same range from the
        // repaired facts within the original wire budget, provided the execution and price identity agree.
        val latest = nativeRoute(root) ?: return null
        val after = nativeBasis(root, latest)
        if (latest.mode != route.mode || latest.socket !== route.socket || before.historyRevision == after.historyRevision ||
            !before.copy(historyRevision = after.historyRevision).samePrices(after) || repairing(root, frame) ||
            cacheResetState.value.active) return null
        return readHybridChartOnce(latest, data, symbol, frame, from, until, trace, cycle, allowOfficial)
    }

    private suspend fun readHybridChartOnce(route: NativeRoute, data: TradovateNativeHistory, symbol: String,
        frame: Timeframe, from: Long, until: Long, trace: NativeHistoryTrace, cycle: NativeCacheCycle?,
        allowOfficial: Boolean): NativeFuturesHistory? {
        val root = requireNotNull(nativeFuturesProduct(symbol))
        val directory = route.chartDirectory
        val timeline = directory.timeline
        val clock = now()
        val currentOwner = timeline.observedContract(clock)?.takeIf { it.broker == route.status.active } ?: return null
        val source = nativeSourceFrame(frame)
        val latest = timeline.observedRolls(clock).lastOrNull()
        val first = timeline.firstSession ?: return null
        val activeStart = if (source.isDaily) nativeDateStamp(latest?.tradingDate ?: first.tradingDate)
            else latest?.effectiveAt ?: first.opensAt
        val series = nativeCacheSeries(symbol, frame)
        val initialBasis = nativeBasis(root, route)
        val provider = officialHistory
        fun current() = !cacheResetState.value.active && !stopped && officialHistory === provider &&
            nativeRoute(root)?.let {
                val actual = nativeBasis(root, it)
                actual.copy(official = initialBasis.official).samePrices(initialBasis) && it.mode == route.mode &&
                    (actual.official == initialBasis.official || initialBasis.official == null)
            } == true
        val hasOwned = route.past?.preferDated == true || cycle?.index?.blocks.orEmpty().any {
            it.source.broker != currentOwner.broker && it.span.end > from && it.span.start < activeStart
        }
        val datedFrom = if (hasOwned) from else maxOf(from, activeStart)
        val dated = if (datedFrom < until) trace.timed("sourceHistory") {
            data.history(directory, frame, datedFrom, until, false, route.chartRecords, cycle, cachedPredecessors = true)
        } else NativeFuturesHistory(timeline, emptyList(), source, emptyList(), route.chartRecords,
            marketSource = "${descriptor.id}/${credentials.hosts.market}")
        if (!current()) return null
        val limit = dated.coverage?.end ?: until
        val wanted = CandleHistorySpan(from, minOf(until, limit).coerceAtLeast(from + 1))
        val adjustedGaps = dated.chartGaps(route.mode, clock)
        val ownedProof = dated.coverage?.let { withoutHistoryGaps(it, adjustedGaps) }.orEmpty()
        val adjoining = until >= activeStart || cycle?.index?.coverage.orEmpty().any { it.start <= until && it.end >= activeStart }
        val suffix = if (adjoining) connectedHistorySuffix(ownedProof, minOf(until, activeStart)) else null
        val ownedEdge = suffix?.start ?: activeStart
        val ownerCandidate = dated.sourceBars.firstOrNull { it.candle.timeMs >= ownedEdge && it.candle.timeMs < activeStart }
        val seam = ownerCandidate?.let { row ->
            val day = scopedNativeSessions(directory.registry.product, directory.calendar, row.tradingDate, row.tradingDate)
                .session(row.tradingDate)
            val owner = timeline.forDate(row.tradingDate)
            if (day != null && owner?.broker == row.contract) DatedHandoff(owner, day) else null
        }
        val needReference = allowOfficial && from < activeStart && (suffix == null || from < ownedEdge)
        val part = if (needReference && provider != null) discoveryOrNull {
            provider.page(series, directory, source, from, minOf(until, activeStart), route.chartRecords, false,
                data::bridgeDaily, ::current, seam)
        } else null
        if (!current()) return null
        val split = part?.end ?: if (from >= activeStart) from else minOf(until, maxOf(from, ownedEdge))
        val prefixGaps = if (split > from) rawMissingSpans(CandleHistorySpan(from, split), part?.spans.orEmpty()) else emptyList()
        val ownership = if (split < wanted.end) {
            val portion = CandleHistorySpan(maxOf(from, split), wanted.end)
            rawMissingSpans(portion, ownedProof)
        } else emptyList()
        val gaps = joinedHistorySpans(prefixGaps + ownership)
        val status = part?.status ?: HistoricalRangeStatus.RETRY.takeIf { needReference && part == null }
        val warning = if (gaps.isEmpty()) null else part?.notice ?: (if (prefixGaps.isNotEmpty()) OFFICIAL_HISTORY_UNAVAILABLE else dated.warning)
            ?: "部分月份的历史区间缺失"
        val reference = part?.history?.takeIf { it.bars.isNotEmpty() }
        if (reference != null && reference.fingerprint != initialBasis.official && !adoptOfficialBasis(root, initialBasis, reference)) return null
        val version = nativeVersion(symbol, route, nativeBasis(root, route), route.mode, true)
        return dated.copy(sourceBars = dated.sourceBars.dropWhile { it.candle.timeMs < split }, missing = gaps,
            official = part?.history, officialStatus = status, coverage = wanted, warning = warning,
            nativeVersion = version, rawHistoryRevision = initialBasis.historyRevision)
    }

    /** Publish one product-wide reference generation. Dated samples survive an incompatible vendor re-anchor. */
    private suspend fun adoptOfficialBasis(root: String, expected: NativeViewBasis, reference: OfficialReferenceHistory): Boolean =
        lock.withLock {
            val route = nativeRoute(root) ?: return@withLock false
            val current = nativeBasis(root, route)
            if (!current.copy(official = expected.official).samePrices(expected)) return@withLock false
            if (current.official == reference.fingerprint) return@withLock true
            if (current.official != expected.official || reference.bars.isEmpty()) return@withLock false
            officialBases.value = officialBases.value + (root to reference.fingerprint)
            val state = nativePublication.value
            val views = state.views.mapValues { (series, view) ->
                if (nativeFuturesProduct(series.first) != root) return@mapValues view
                val next = view.basis.copy(official = reference.fingerprint)
                val prior = view.official
                if (prior == null || prior.fingerprint == reference.fingerprint) return@mapValues view.copy(basis = next)
                val valid = coverageWithout(view.coverage, prior.ranges)
                val suffix = valid.lastOrNull()
                fun retained(rows: List<Candle>) = if (suffix == null) emptyList() else rows.filter {
                    it.timeMs in suffix.start until suffix.end && !prior.intersects(it.timeMs, it.timeMs + series.second.millis)
                }
                view.copy(basis = next, raw = retained(view.raw), adjusted = retained(view.adjusted), coverage = valid,
                    missing = joinedHistorySpans(view.missing + prior.ranges), official = null,
                    defaultState = null, nextBefore = suffix?.start)
            }
            chartPages.keys.removeAll { nativeFuturesProduct(it.first.first) == root }
            nativePublication.value = state.copy(views = views, previews = state.previews.filterKeys { nativeFuturesProduct(it.first) != root })
            true
        }

    /** Read-only D1 comparison. Each chunk has a finite shared wire budget; missing evidence stays explicit. */
    suspend fun compareNativeDaily(symbol: String, from: Long, until: Long): JsonObject {
        val root = requireNotNull(nativeFuturesProduct(symbol))
        require(from < until && until - from <= 366L * Timeframe.D1.millis)
        val frame = Timeframe.D1
        val route = nativeRoute(root)
        val engine = nativeData
        if (route?.status?.active == null || engine == null) return buildJsonObject { put("status", "UNCONFIRMED_ROUTE") }
        val active = requireNotNull(route.status.active)
        val official = requireNotNull(FuturesProductRegistry[root]).spec.officialHistorySymbol
        val directory = route.chartDirectory
        val cycle = engine.cacheCycle(nativeCacheSeries(symbol, frame))
        val asOf = now()
        val before = cycle.index
        val diskRaw = before?.let { cycle.cache.preview(it, NativeFuturesMode.UNADJUSTED, asOf) }?.candles.orEmpty().associateBy { it.timeMs }
        val diskAdj = before?.let { cycle.cache.preview(it, NativeFuturesMode.BACK_ADJUSTED, asOf) }?.candles.orEmpty().associateBy { it.timeMs }
        val product = directory.registry.product
        val cal = scopedNativeSessions(product, directory.calendar, nativeUtcDate(from), nativeUtcDate(until - 1))
        val current = directory.registry.contracts.first { it.broker == active }
        val realId = officialHistoryId(directory, official)
        val daily = mutableListOf<JsonObject>()
        val gaps = mutableListOf<CandleHistorySpan>()
        val requests = mutableListOf<JsonObject>()
        var fromMs = from
        while (fromMs < until && nativeRoute(root)?.status?.active == active) {
            val stop = minOf(until, fromMs + 32 * frame.millis)
            val budget = NativeChartBudget(NativeChartDemand.PRICE_REPAIR, 32)
            withContext(budget) {
                val actualRows = datedHistoricalRange(active.symbol, frame, fromMs, stop, actualContractId = active.contractId).candles.associateBy { it.timeMs }
                val officialRows = if (realId == null) emptyMap() else
                    datedHistoricalRange(official, frame, fromMs, stop, officialHistory = true).candles.associateBy { it.timeMs }
                val report = traceHistory(symbol, frame, fromMs, stop, "daily-comparison") { trace ->
                    trace.demand = "READ_ONLY_COMPARISON"
                    readNativeHistory(symbol, frame, fromMs, stop, false, trace, cycle, chartReference = true)
                }
                val raw = report?.chartProjection(frame, NativeFuturesMode.UNADJUSTED, now())
                val adj = report?.chartProjection(frame, NativeFuturesMode.BACK_ADJUSTED, now())
                val displayedRaw = raw?.candles.orEmpty().associateBy { it.timeMs }
                val displayedAdj = adj?.candles.orEmpty().associateBy { it.timeMs }
                val origins = report?.sourceBars.orEmpty().associateBy { it.candle.timeMs }
                val ref = report?.official
                val vendor = ref?.bars.orEmpty().associateBy { it.candle.timeMs }
                val basis = report?.let { it.timeline.priceBasis(it.records, NativeFuturesMode.BACK_ADJUSTED, now()) }
                gaps += report?.missing ?: listOf(CandleHistorySpan(fromMs, stop))
                var stamp = fromMs
                while (stamp < stop) {
                    val date = nativeUtcDate(stamp)
                    val day = cal.session(date)
                    val native = origins[stamp]
                    val external = vendor[stamp]
                    val owner = native?.contract
                    val anchor = if (external != null) ref?.anchor else owner
                    fun bar(c: Candle?): JsonElement = c?.let { Json.encodeToJsonElement(Candle.serializer(), it) } ?: JsonNull
                    daily += buildJsonObject {
                        put("tradingDay", date.toString()); put("timeMs", stamp)
                        put("session", if (day != null) "OPEN" else if (date in cal.unknownTradingDates) "UNKNOWN" else "CLOSED")
                        put("opensAt", day?.opensAt); put("closesAt", day?.closesAt)
                        put("actualDaily", bar(actualRows[stamp])); put("officialDaily", bar(officialRows[stamp]))
                        put("rawMode", bar(displayedRaw[stamp])); put("backAdjusted", bar(displayedAdj[stamp]))
                        put("persistedRawPreview", bar(diskRaw[stamp])); put("persistedAdjustedPreview", bar(diskAdj[stamp]))
                        put("source", if (external != null) official else owner?.symbol); put("datedContractId", owner?.contractId)
                        put("sourcePrice", bar(external?.raw ?: native?.candle)); put("normalization", external?.normalization)
                        put("bridgeOffset", ref?.bridgeOffset?.takeIf { external != null }); put("rollOffset", anchor?.let { basis?.offset(it) })
                        put("referenceDay", ref?.referenceDay?.toString()); put("boundary", ref?.boundary?.opensAt)
                        put("priceBasis", ref?.fingerprint ?: report?.nativeVersion?.officialPriceBasis)
                        put("sourceDigest", external?.contentRevision ?: native?.sourceRevision)
                        put("connected", displayedRaw.containsKey(stamp)); put("actualDayCompleted", day?.let { it.closesAt <= asOf && stamp in actualRows })
                    }
                    stamp += frame.millis
                }
                requests += buildJsonObject {
                    put("from", fromMs); put("until", stop); put("pages", budget.pages)
                    put("status", report?.officialStatus?.name ?: if (report?.missing?.isEmpty() == true) "COMPLETE" else "PARTIAL")
                }
            }
            fromMs = stop
        }
        return buildJsonObject {
            put("status", if (nativeRoute(root)?.status?.active != active) "ROUTE_CHANGED" else if (gaps.isEmpty()) "COMPLETE" else "PARTIAL")
            put("product", root); put("exchange", product.exchange); put("symbol", symbol); put("official", official)
            put("officialId", realId); put("contractId", active.contractId); put("maturityId", active.maturityId)
            put("active", active.symbol); put("expiry", current.expirationDate.toString()); put("timeZone", "America/Chicago")
            put("deliveryYear", current.year); put("deliveryMonth", current.month)
            put("candidateVolumeCheck", directory.volumeCheck?.daily?.let { Json.encodeToJsonElement(it) } ?: JsonNull)
            val roll = directory.timeline.observedRolls(asOf).lastOrNull()
            put("confirmationDay", roll?.referenceDate?.toString()); put("effectiveDay", roll?.tradingDate?.toString())
            put("priceScale", "10^-" + current.priceDecimals); put("schema", CACHE_SCHEMA); put("marketDelay", "UNKNOWN_UNLESS_REPORTED_BY_FEED")
            put("subscribedDatedSymbols", JsonArray(nativeStreams.value.keys.filter { it.first == active.symbol }.map { JsonPrimitive(it.first) }.distinct()))
            put("calendarSources", JsonArray(directory.calendarSources.map(::JsonPrimitive)))
            put("from", from); put("until", until); put("knownMissing", Json.encodeToJsonElement(joinedHistorySpans(gaps)))
            put("derivedCacheAccepted", before != null); put("cachedSchema", before?.schemaVersion)
            put("appliedRollLedger", before?.ledger); put("fromArchive", false)
            put("days", JsonArray(daily)); put("requests", JsonArray(requests))
        }
    }

    private fun nativeBasis(root: String, route: NativeRoute) =
        NativeViewBasis(route.status.active, nativeData?.revision(root) ?: 0L, route.chartLedgerRevision,
            route.chartDirectory.timeline.firstSession?.opensAt, route.projectionRevision,
            credentials.hosts.api + "/" + credentials.hosts.market, officialBases.value[root])

    private fun nativeVersion(symbol: String, route: NativeRoute, basis: NativeViewBasis,
        mode: NativeFuturesMode, ready: Boolean, fingerprint: Long = 0) =
        NativeHistoryVersion(symbol, route.status.active?.let { active ->
            route.directory.registry.contracts.firstOrNull { it.broker == active }?.quarterIndex?.toLong()
        }
            ?: 0L, basis.historyRevision, mode, ready, route.status.generation, basis.ledgerRevision, fingerprint,
            basis.market, basis.coverageStart, projectionLedgerRevision = basis.projectionRevision, officialPriceBasis = basis.official)

    override fun nativeHistoryVersion(symbol: String): NativeHistoryVersion? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val route = nativeRoute(root) ?: return null
        return nativeVersion(symbol, route, nativeBasis(root, route), route.mode, root !in nativeRepairsPending.value)
    }

    override fun nativeChartHistoryVersion(symbol: String, frame: Timeframe): NativeHistoryVersion? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val route = nativeRoute(root) ?: return null
        return nativeVersion(symbol, route, nativeBasis(root, route), route.mode, !repairing(root, frame))
    }

    override fun nativeChartNotice(symbol: String, frame: Timeframe): String? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val route = nativeRoute(root) ?: return nativeStatus(symbol)?.detail
        if (repairing(root, frame)) return "正在确认历史修订"
        val view = nativePublication.value.views[symbol to frame]?.takeIf { it.basis.samePrices(nativeBasis(root, route)) }
        return when {
            view == null -> "正在读取实际月份行情"
            route.mode == NativeFuturesMode.BACK_ADJUSTED && !view.adjustmentComplete -> {
                val missing = route.chartDirectory.timeline.observedRolls(now()).filter { roll ->
                    route.chartRecords.none { it.evidence.boundary.matches(roll) }
                }.joinToString("、") { "${it.old.broker.symbol}→${it.next.broker.symbol} ${it.referenceDate}" }
                "较早的月份缺少已核实的日收盘价" + missing.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
            }
            else -> view.warning ?: route.status.detail
        }
    }

    @Serializable
    private data class NativeDirectoryMetadata(val source: TradovateHosts, val checked: Long, val id: Long,
        val product: JsonObject, val exchange: String, val currency: String, val maturities: List<JsonObject>, val contracts: List<JsonObject>)

    private val directoryBatchSupport = mutableMapOf<Pair<TradovateHosts, String>, Boolean>()
    private suspend fun nativeDirectory(root: String, allowMetadataCache: Boolean): NativeTradovateDirectory {
        val source = credentials.hosts
        val key = "native-directory-nearby-v2-${descriptor.id}-${nativeCacheDigest(source.api + "/" + source.market)}-$root"
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        suspend fun rows(path: String) = rest("GET", path).jsonArray.map { it.jsonObject }
        suspend fun confirm(meta: NativeDirectoryMetadata): NativeTradovateDirectory {
            val groups = meta.maturities.map { requireNotNull(it.long("id")) }.chunked(50)
            val marketSessions = groups.flatMap { rows("tradingSession/ldeps?masterids=${it.joinToString(",")}") }
            check(credentials.hosts == source)
            return nativeTradovateDirectory(descriptor.id, root, meta.id, meta.exchange, now(), meta.product,
                meta.maturities, meta.contracts, marketSessions, meta.currency)
        }
        if (allowMetadataCache) {
            val cached = try {
                trace.timed("directoryDiskRead") { candleCacheStore?.read(key) }?.let {
                    if (trace != null) trace.diskReadBytes += it.length
                    Json.decodeFromString<NativeDirectoryMetadata>(it)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            if (cached?.source == source && now() - cached.checked in 0 until 6 * 3_600_000L &&
                cached.maturities.isNotEmpty() && cached.contracts.isNotEmpty()) {
                try { return confirm(cached) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* Retry verification with a fresh directory. */ }
            }
        }
        var marketProduct = lock.withLock { continuousRoutes["@$root"]?.productId }
        if (marketProduct == null) {
            val product = rest("GET", "product/find?name=${root.encodeURLParameter()}").jsonObject
            marketProduct = product.long("id")?.takeIf { product.str("name") == root }
        }
        val id = requireNotNull(marketProduct) { "券商尚未提供该产品目录" }
        val product = rest("GET", "product/item?id=$id").jsonObject
        val exchange = product.str("exchange") ?: product.long("exchangeId")?.let { rest("GET", "exchange/item?id=$it").jsonObject.str("name") }
        val currencyId = requireNotNull(product.long("currencyId"))
        val currency = lock.withLock { book.item("currency", currencyId)?.takeIf { !it.str("name").isNullOrBlank() } }
            ?: rest("GET", "currency/item?id=$currencyId").jsonObject
        require(currency.long("id") == currencyId)
        val capability = source to root
        val tryBatch = lock.withLock { directoryBatchSupport[capability] != false }
        val nearby = nearbyContracts(root, id, historicalTradingDate(now()), tryBatch) { path ->
            if (!path.startsWith("contract/finds?")) rest("GET", path)
            else {
                val result = discoveryOrNull { rest("GET", path) }
                // This is a session-local optimization. Missing IDs still get individual signed REST lookups.
                lock.withLock { directoryBatchSupport[capability] = result is JsonArray }
                result ?: JsonNull
            }
        }
        val meta = NativeDirectoryMetadata(source, now(), id, product, requireNotNull(exchange), requireNotNull(currency.str("name")),
            nearby.maturities, nearby.contracts)
        val confirmed = confirm(meta)
        try {
            val text = Json.encodeToString(meta)
            trace.timed("directoryDiskWrite") { candleCacheStore?.write(key, text) }
            if (trace != null && candleCacheStore != null) trace.diskWriteBytes += text.length
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* The verified market directory can still be used. */ }
        return confirmed
    }

    private suspend fun nativeLookupMonth(directory: NativeTradovateDirectory, delivery: NativeDelivery): NativeTradovateDirectory {
        if (directory.registry.contracts.any { it.delivery == delivery }) return directory
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val reference = directory.reference ?: return directory
        val product = directory.registry.product
        val productId = directory.registry.contracts.first().broker.productId
        var tryLongYear = false
        for (name in delivery.lookupNames(product.root)) {
            if (name.endsWith(delivery.year.toString()) && !tryLongYear) continue
            try {
                val reply = rest("GET", "contract/find?name=${name.encodeURLParameter()}")
                val contract = reply as? JsonObject
                val maturityId = contract?.long("contractMaturityId")?.takeIf { it > 0 }
                if (contract == null || maturityId == null) {
                    tryLongYear = true
                    trace?.discoveryFailures?.put(name, "NOT_RETURNED")
                    continue
                }
                val maturity = rest("GET", "contractMaturity/item?id=$maturityId").jsonObject
                val found = nativeTradovateMonth(product, descriptor.id, productId, now(), reference, maturity, contract)
                if (found == null || found.first.delivery != delivery ||
                    directory.registry.contracts.any { it.broker.contractId == found.first.broker.contractId ||
                        it.broker.maturityId == found.first.broker.maturityId }) {
                    tryLongYear = true
                    trace?.discoveryFailures?.put(name, "IDENTITY_MISMATCH")
                    continue
                }
                return directory.withMonth(found.first, found.second)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: TradovateRemoteException) { if (error.status == 404) tryLongYear = true; trace?.discoveryFailures?.put(name, "HTTP_${error.status}") }
            catch (_: Exception) { trace?.discoveryFailures?.put(name, "LOOKUP_FAILED") }
        }
        return directory
    }

    private suspend fun refreshNativeTargets(force: Boolean = false) {
        val config = nativeConfig.value
        if (config.mode == NativeFuturesMode.DISABLED || !marketReady || stopped) return
        val socket = marketSocket ?: return
        val roots = (nativeChartIntents.map { it.first } + quoteWatchSymbols).mapNotNull(::nativeFuturesProduct).toSet()
        lock.withLock {
            finalizeNativeBars()
            (nativeReviews.keys - roots).forEach { nativeReviews.remove(it)?.cancel() }
            (nativeBuilders.keys - nativeChartIntents.toSet()).forEach { nativeBuilders.remove(it)?.cancel() }
            nativeViewRetry.keys.retainAll(nativeChartIntents.toSet())
            val visible = nativeChartIntents.mapNotNull { nativeFuturesProduct(it.first) }.toSet()
            val waitingForVisible = visible.any { nativeRoute(it) == null && (nativeErrors.value[it] == null) }
            for (root in roots) {
                if (!force && root !in visible && waitingForVisible) continue
                val route = nativeRoute(root)
                if (!force && route?.status?.phase == NativeRollPhase.ACTIVE &&
                    (!config.demoOrders || route.status.demoOrders)) continue
                val previous = nativePublication.value.routes[root]
                val crossed = previous?.status?.nextRollAt?.let { cut -> now() >= cut } == true &&
                    previous?.status?.phase == NativeRollPhase.ACTIVE
                if (nativeReviews[root]?.isActive == true || !force && !crossed && previous?.socket === socket &&
                    now() < (nativeRetry[root] ?: 0L)) continue
                if (!force && previous == null && now() < (nativeRetry[root] ?: 0L)) continue
                if (crossed) rebuild()
                nativeRetry[root] = now() + 60_000L
                nativeReviews[root] = scope.launch {
                    try { nativeFetchSlots.withPermit {
                        val end = now()
                        traceHistory(requireNotNull(nativeFuturesSymbol(root)), Timeframe.D1,
                            (end - 30 * Timeframe.D1.millis).coerceAtLeast(0), end, "live-check") { trace ->
                            trace.mode = config.mode
                            prepareNative(root, socket, config, force, trace)
                        }
                    } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        lock.withLock {
                            if (marketSocket === socket && nativeConfig.value == config) {
                                val state = nativePublication.value
                                // Disable execution immediately while retaining the last priced view.
                                val prior = state.routes[root]
                                if (prior != null) nativePublication.value = state.copy(routes = state.routes +
                                    (root to prior.copy(status = prior.status.copy(validUntil = 0, demoOrders = false))))
                                nativeErrors.value = nativeErrors.value + (root to safeMessage(error.message ?: "月份核实失败"))
                                rebuild()
                            }
                        }
                    } finally {
                        val owner = currentCoroutineContext().job
                        withContext(NonCancellable) { lock.withLock { if (nativeReviews[root] === owner) nativeReviews.remove(root) } }
                    }
                }
            }
        }
        refreshNativeViews()
    }

    private suspend fun prepareNative(root: String, socket: TradovateSocket, config: NativeConfig, force: Boolean,
        trace: NativeHistoryTrace) {
        val data = requireNotNull(nativeData) { "持久化行情缓存不可用" }
        val reference = trace.timed("directory") { nativeDirectory(root, allowMetadataCache = !force && !config.demoOrders) }
        val directory = trace.timed("activeReview") { data.liveVolumes(reference, force, ::nativeLookupMonth) }
        val checked = now()
        val timeline = directory.timeline
        val active = timeline.observedContract(checked)
        val following = timeline.upcoming(checked)
        val cut = following?.effectiveAt
        val orderEligible = active?.let { it.tradable && checked < it.newOrderUntil } == true
        val allowedUntil = listOfNotNull(directory.registry.validUntil, active?.lastTradeAt, cut,
            active?.newOrderUntil?.takeIf { config.demoOrders && orderEligible },
            directory.calendar.sessions.firstOrNull { it.closesAt > checked }?.closesAt).min()
        val records = trace.timed("rollLedger") { data.refreshLedger(directory, checked, force) }
        trace.route(active?.broker)
        trace.directory(directory, records, checked)
        trace.dailyEvaluated = directory.volumeCheck?.dailyEvaluated == true
        trace.outcome = if (directory.volumeCheck?.complete == true) "LIVE_REVIEWED" else "LATEST_VOLUME_UNVERIFIED"
        val recent = timeline.boundaries.lastOrNull { it.effectiveAt <= checked }
        val referenceIsKnown = recent == null || records.any { it.evidence.boundary.matches(recent) && it.evidence.availableAt <= now() }
        val routeProblem = when {
            active == null -> "已到交易限制或有效主力月份尚未核实"
            directory.volumeCheck?.complete != true -> "最新成交量待核实，暂用上次确认的月份行情"
            !orderEligible && config.demoOrders -> "实际月份已达到交易限制或缺少交割限制日期"
            else -> null
        }
        val adjustmentWarning = "较早月份缺少已核实的日收盘价".takeIf { !referenceIsKnown && config.mode == NativeFuturesMode.BACK_ADJUSTED }
        val revision = records.filter { it.evidence.boundary.effectiveAt <= checked && it.evidence.availableAt <= now() }
            .maxOfOrNull { it.generation } ?: 0L
        val fresh = NativeContinuousStatus(0L, if (routeProblem == null) NativeRollPhase.ACTIVE else NativeRollPhase.DEGRADED,
            active?.broker, following?.next?.broker ?: active?.let { month ->
                val next = month.delivery.step(requireNotNull(nativeFuturesRule(root)), 1)
                directory.registry.contracts.firstOrNull { it.delivery == next }?.broker
            }, cut, allowedUntil, revision,
            listOfNotNull(routeProblem ?: adjustmentWarning, directory.volumeCheck?.daily?.notice).joinToString("；").ifEmpty { null },
            demoOrders = config.demoOrders && routeProblem == null && orderEligible && referenceIsKnown && directory.calendar.at(checked) != null,
            backAdjusted = config.mode == NativeFuturesMode.BACK_ADJUSTED)
        val applied = commandLock.withLock {
            lock.withLock routeLock@{
                if (nativeConfig.value != config || marketSocket !== socket || !marketReady || stopped) return@routeLock false
                val state = nativePublication.value
                val previous = state.routes[root]
                if (previous != null && previous.socket === socket && previous.directory.timeline.matches(timeline) &&
                    previous.status.historyRevision > revision) return@routeLock false
                val same = previous != null && previous.socket === socket && previous.mode == config.mode &&
                    previous.directory.timeline.matches(timeline) && previous.directory.calendar.sessions == directory.calendar.sessions &&
                    previous.status.copy(generation = 0L, validUntil = allowedUntil, historyRevision = revision) == fresh
                val generation = if (same) requireNotNull(previous).status.generation else ++nativeGeneration
                contractSpecs.putAll(directory.specifications)
                val past = previous?.let {
                    if (it.directory.timeline.matches(timeline)) it.past?.withRecentHours(directory)
                    else mergeNativePast(it, directory, records)
                }
                val provisional = NativeRoute(directory, socket, config.mode, fresh.copy(generation = generation), records, past)
                val pricesStayed = previous != null && previous.status.active == active?.broker &&
                    chartCuts(previous, checked) == chartCuts(provisional, checked)
                val route = provisional.copy(projectionRevision = if (pricesStayed) requireNotNull(previous).projectionRevision
                    else ++nativeProjectionRevision)
                val views = rollChartViews(root, previous, route, checked, state.views)
                nativePublication.value = state.copy(routes = state.routes + (root to route), views = views)
                nativeErrors.value = nativeErrors.value - root
                if (fresh.phase == NativeRollPhase.ACTIVE) for (series in nativeChartIntents) {
                    if (nativeFuturesProduct(series.first) == root) nativeOpenStage(series, "chart-current-verified")
                }
                rebuild()
                true
            }
        }
        if (applied) {
            applyNativeChartTargets()
            syncWatchQuotes()
            if (requestedDom?.let(::nativeFuturesProduct) == root) syncDom()
            refreshNativeViews()
        }
    }

    private data class NativeChartCut(val old: BrokerFuturesId, val next: BrokerFuturesId, val at: Long,
        val date: kotlinx.datetime.LocalDate, val difference: Long?)
    private fun chartCuts(route: NativeRoute, at: Long): List<NativeChartCut> =
        route.chartDirectory.timeline.boundaries.filter { it.effectiveAt <= at }.map { cut ->
            val record = route.chartRecords.lastOrNull { it.evidence.boundary.matches(cut) && it.pointInTimeAvailableAt <= at }
            NativeChartCut(cut.old.broker, cut.next.broker, cut.effectiveAt, cut.tradingDate, record?.evidence?.difference)
        }

    /** Preserve already verified ownership ahead of the newly confirmed live chain. */
    private fun mergeNativePast(previous: NativeRoute, directory: NativeTradovateDirectory, records: List<FuturesRollRecord>): NativePast? {
        val past = previous.past ?: return null
        val timeline = past.directory.timeline
        val anchor = directory.timeline.first
        val oldPrefix = timeline.boundaries.takeWhile { it.old.quarterIndex < anchor.quarterIndex }
        if (timeline.first.broker != anchor.broker && oldPrefix.lastOrNull()?.next?.broker != anchor.broker) return null
        val older = oldPrefix.map(FuturesRollBoundary::old).distinctBy { it.broker }
        var combined = directory
        for (month in older) if (combined.registry.bySymbol(month.broker.symbol) == null) combined = combined.withMonth(month)
        val byId = combined.registry.contracts.associateBy { it.broker }
        val cuts = (oldPrefix + directory.timeline.boundaries).map { edge ->
            val old = byId[edge.old.broker] ?: return null
            val next = byId[edge.next.broker] ?: return null
            edge.copy(old = old, next = next)
        }
        val start = listOfNotNull(timeline.firstSession, directory.timeline.firstSession).minByOrNull { it.opensAt }
        val first = cuts.firstOrNull()?.old ?: anchor
        val merged = directory.copy(registry = combined.registry, timeline = FuturesTimeline(first, cuts, start))
        return NativePast(merged, (past.records + records).distinctBy(FuturesRollRecord::generation).sortedBy(FuturesRollRecord::generation),
            past.preferDated)
    }

    private fun rollChartViews(root: String, previous: NativeRoute?, route: NativeRoute, at: Long,
        views: Map<Pair<String, Timeframe>, NativeView>): Map<Pair<String, Timeframe>, NativeView> {
        if (previous == null) return views
        val old = nativeBasis(root, previous)
        val next = nativeBasis(root, route)
        if (old.samePrices(next)) return views
        if (old.active == null || next.active == null || old.active == next.active || old.market != next.market) return views
        val original = chartCuts(previous, (previous.status.nextRollAt?.minus(1) ?: at).coerceAtMost(at))
        val cuts = chartCuts(route, at)
        val prefixStable = cuts.size > original.size && original == cuts.take(original.size)
        val suffix = if (prefixStable) cuts.drop(original.size) else emptyList()
        if (suffix.firstOrNull()?.old != old.active || suffix.lastOrNull()?.next != next.active || suffix.any { it.difference == null }) return views
        val first = suffix.first()
        val diff = suffix.fold(0L) { sum, cut -> checkedAdd(sum, requireNotNull(cut.difference)) }
        val append = NativePriceAppend(old, next, first.at, first.date, diff)
        priceAppends.update { rows -> rows + (root to (rows[root].orEmpty() + append).takeLast(16)) }
        return views.mapValues { (series, view) ->
            if (nativeFuturesProduct(series.first) != root || !view.matches(series, old)) return@mapValues view
            val frame = series.second
            val before = append.boundary(frame)
            fun cut(rows: List<Candle>): List<Candle> {
                val index = lowerBound(rows, before)
                return if (index == rows.size) rows else rows.subList(0, index)
            }
            val raw = cut(view.raw)
            val adjusted = cut(view.adjusted)
            nativeNeedsGap[series] = true
            val reference = view.official?.takeIf { ref -> ref.ranges.all { it.end <= before } }?.let {
                it.copy(rollOffset = checkedAdd(it.rollOffset, diff))
            }
            view.copy(basis = next, raw = raw, adjusted = if (diff == 0L) adjusted else ShiftedNativeCandles(adjusted, diff),
                lastSourceBar = view.lastSourceBar?.takeIf { raw.size == view.raw.size }, official = reference)
        }
    }

    private fun NativePriceAppend.boundary(frame: Timeframe) =
        nativeBucketStart(frame, effectiveAt, tradingDate, effectiveAt)

    private fun relevantRawChanges(symbol: String, frame: Timeframe, firstRevision: Long, lastRevision: Long): List<NativeRawRevision>? {
        if (firstRevision == lastRevision) return emptyList()
        val root = nativeFuturesProduct(symbol) ?: return null
        val changes = rawChartRevisions.value[root].orEmpty().filter { it.generation in (firstRevision + 1)..lastRevision }
        if (firstRevision >= lastRevision || changes.size.toLong() != lastRevision - firstRevision) return null
        return changes.map(NativeRevision::change).filter { it.series.frame == nativeSourceFrame(frame) }
    }

    private fun NativeRawRevision.bucketSpan(frame: Timeframe): CandleHistorySpan {
        fun bucket(at: Long): Long {
            val date = historicalTradingDate(at, frame.isDaily)
            val open = if (frame.isDaily) at else historicalDayStart(date, daily = false)
            return nativeBucketStart(frame, at, date, open)
        }
        val last = bucket(lastAffected)
        val end = if (frame.isDaily && frame.seconds == 30 * Timeframe.DAY)
            nativeDateStamp(nativeUtcDate(last).plus(1, kotlinx.datetime.DateTimeUnit.MONTH)) else last + frame.millis
        return CandleHistorySpan(bucket(firstAffected), end)
    }

    override fun nativeChartRepairRange(symbol: String, frame: Timeframe, before: NativeHistoryPriceBasis,
        after: NativeHistoryPriceBasis, from: Long, until: Long): CandleHistorySpan? {
        if (before.copy(historyRevision = after.historyRevision) != after) return null
        val updates = relevantRawChanges(symbol, frame, before.historyRevision, after.historyRevision)
            ?.map { it.bucketSpan(frame) }?.filter { it.start < until && it.end > from }.orEmpty()
        if (updates.isEmpty()) return null
        return CandleHistorySpan(maxOf(from, updates.minOf { it.start }), minOf(until, updates.maxOf { it.end }))
    }

    override fun nativeChartPriceShift(symbol: String, frame: Timeframe, before: NativeHistoryPriceBasis,
        after: NativeHistoryPriceBasis, start: Long, end: Long): Long? {
        if (before == after) return 0L
        if (before.seriesId != symbol || after.seriesId != symbol || before.marketSource != after.marketSource ||
            before.adjustmentMode != after.adjustmentMode || before.officialPriceBasis != after.officialPriceBasis) return null
        val root = nativeFuturesProduct(symbol) ?: return null
        val raw = relevantRawChanges(symbol, frame, before.historyRevision, after.historyRevision) ?: return null
        if (raw.any { change -> change.bucketSpan(frame).let { it.start < end && it.end > start } }) return null
        var current = before.copy(historyRevision = after.historyRevision)
        if (current == after) return 0L
        var shift = 0L
        for (append in priceAppends.value[root].orEmpty()) {
            if (current.ledgerRevision != append.from.projectionRevision || end > append.boundary(frame)) continue
            if (current.adjustmentMode == NativeFuturesMode.BACK_ADJUSTED) shift = checkedAdd(shift, append.difference)
            current = current.copy(ledgerRevision = append.to.projectionRevision,
                rollGeneration = if (append.to.active == nativeRoute(root)?.status?.active) after.rollGeneration else current.rollGeneration)
            if (current == after) return shift
        }
        return null
    }

    private fun NativeView.matches(series: Pair<String, Timeframe>, current: NativeViewBasis): Boolean {
        if (basis.samePrices(current)) return true
        if (!basis.copy(historyRevision = current.historyRevision).samePrices(current)) return false
        val first = raw.firstOrNull()?.timeMs ?: return false
        val last = raw.last().timeMs
        val updates = relevantRawChanges(series.first, series.second, basis.historyRevision, current.historyRevision) ?: return false
        return updates.none { change -> change.bucketSpan(series.second).let { it.start <= last && it.end > first } }
    }

    /** Broker-scoped LRU. The subscription set can change without changing a series' price identity. */
    private fun trimNativeViews(views: Map<Pair<String, Timeframe>, NativeView>): Map<Pair<String, Timeframe>, NativeView> {
        var bars = views.values.sumOf { it.raw.size + it.adjusted.size }
        val result = views.toMutableMap()
        val candidates = views.entries.filter { it.key !in nativeChartIntents }.sortedBy { nativeRecentlyUsed[it.key] ?: 0L }
        for ((key, view) in candidates) {
            if (result.size <= nativeMemorySeriesLimit && bars <= 240_000) break
            result.remove(key)
            nativeRecentlyUsed.remove(key)
            nativeViewRetry.remove(key)
            bars -= view.raw.size + view.adjusted.size
        }
        return result
    }

    private fun nativeChartPriority(series: Pair<String, Timeframe>, warmup: Boolean = false): Int {
        if (series !in nativeChartIntents) return 2
        val focus = focusedHistory.value
        val focused = if (focus == null) nativeChartIntents.firstOrNull() == series else
            focus.range == null && focus.symbol == series.first && focus.timeframe == series.second
        return if (!warmup && focused && foregroundHistory.value) 0 else 1
    }

    private suspend fun refreshNativeViews() {
        lock.withLock {
            val targets = nativeChartIntents.filter { nativeFuturesProduct(it.first) != null }.take(64)
            val state = nativePublication.value
            val retained = trimNativeViews(state.views)
            if (retained != state.views) nativePublication.value = state.copy(views = retained)
            for (series in targets) {
                val root = requireNotNull(nativeFuturesProduct(series.first))
                val route = nativeRoute(root) ?: continue
                val engine = nativeData ?: continue
                val frame = series.second
                val basis = nativeBasis(root, route)
                val current = retained[series]?.takeIf { it.matches(series, basis) }
                val live = route.status.active?.let { state.live[it.symbol to nativeSourceFrame(frame)] }?.candles.orEmpty()
                val buffered = live.size - lowerBound(live, (current?.lastSourceBar ?: -1L) + 1)
                val uncovered = nativeNeedsGap.remove(series) == true ||
                    current?.lastSourceBar?.let { last -> live.firstOrNull()?.timeMs?.let { it > last + nativeSourceFrame(frame).millis } } == true
                val needsReload = current?.defaultState == null || uncovered || buffered > 384 || series in neededNativeRepairs
                val retry = nativeViewRetry[series]
                if (!needsReload || repairing(root, frame) || cacheResetState.value.active || nativeBuilders[series]?.isActive == true ||
                    retry?.let { it.first.samePrices(basis) && now() < it.second } == true) {
                    if (uncovered && needsReload) nativeNeedsGap[series] = true
                    continue
                }
                nativeViewRetry[series] = basis to (if (current == null) Long.MAX_VALUE else now() + 8_000L)
                nativeBuilders[series] = scope.launch(HistoryRequestContext { nativeChartPriority(series) }) {
                    try { fillNativeChart(engine, series, root, uncovered || buffered > 384) }
                    catch (cancel: CancellationException) {
                        withContext(NonCancellable) { lock.withLock {
                            val stateNow = nativePublication.value
                            stateNow.views[series]?.takeIf { !it.defaultReady && it.basis.samePrices(basis) }?.let {
                                nativePublication.value = stateNow.copy(views = stateNow.views + (series to it.copy(defaultState = NativeDefaultHistoryState.CANCELLED)))
                            }
                        } }
                        throw cancel
                    }
                    catch (_: Exception) { /* Retry a missing first view on a later chart demand. */ }
                    finally {
                        val owner = currentCoroutineContext().job
                        withContext(NonCancellable) { lock.withLock { if (nativeBuilders[series] === owner) nativeBuilders.remove(series) } }
                    }
                }
            }
        }
    }

    private suspend fun fillNativeChart(engine: TradovateNativeHistory, series: Pair<String, Timeframe>, root: String, fillGap: Boolean) {
        val (symbol, frame) = series
        val repair = lock.withLock { neededNativeRepairs[series] }
        if (repair != null) {
            val window = chartPageSpan(frame, repair.start, repair.end, NATIVE_HISTORY_PAGE_BARS)
            val fixed = withContext(NativeChartBudget(NativeChartDemand.PRICE_REPAIR, NATIVE_HISTORY_PAGE_BARS)) {
                buildNativeView(engine, series, root, window, NativeChartDemand.PRICE_REPAIR)
            }
            lock.withLock {
                if (fixed != null && rawMissingSpans(repair, fixed.verifiedCoverage).isEmpty() &&
                    neededNativeRepairs[series] == repair) neededNativeRepairs.remove(series)
            }
            if (fixed == null || rawMissingSpans(repair, fixed.verifiedCoverage).isNotEmpty()) return
        }
        val target = minOf(chartCacheBars, CHART_BARS).coerceAtLeast(1)
        val initial = minOf(INITIAL_VISIBLE_BARS, target)
        val route = nativeRoute(root) ?: return
        readChartPreview(symbol, frame)
        val end = now()
        val basis = nativeBasis(root, route)
        val prior = nativePublication.value.views[series]?.takeIf { it.matches(series, basis) }
        if (prior == null) {
            val directory = route.chartDirectory
            val liveCut = directory.timeline.observedRolls(end).lastOrNull()
            val firstKnown = if (frame.isDaily) {
                (liveCut?.tradingDate ?: directory.timeline.firstSession?.tradingDate)?.let(::nativeDateStamp)
            } else liveCut?.effectiveAt ?: directory.timeline.firstSession?.opensAt
            val recentDays = requireNotNull(nativeFuturesRule(root)).recentPrefetchDays
            val since = maxOf(0, firstKnown ?: 0L, end - recentDays * Timeframe.D1.millis)
            val start = if (since < end) recentVisibleStart(directory, frame, since, end, initial) else since
            if (start < end) withContext(NativeChartBudget(NativeChartDemand.FIRST_VISIBLE, initial)) {
                buildNativeView(engine, series, root, CandleHistorySpan(start, end), NativeChartDemand.FIRST_VISIBLE)
            }
        } else if (fillGap) {
            val source = nativeSourceFrame(frame)
            val anchor = (prior.lastSourceBar ?: prior.raw.lastOrNull()?.timeMs ?: (end - source.millis)) + source.millis
            val start = maxOf(anchor, end - nativeChartWindow(frame, NATIVE_HISTORY_PAGE_BARS))
            if (start < end && (end - start >= source.millis || frame.isDaily)) {
                withContext(NativeChartBudget(NativeChartDemand.LIVE_GAP, NATIVE_HISTORY_PAGE_BARS)) {
                    buildNativeView(engine, series, root, CandleHistorySpan(start, end), NativeChartDemand.LIVE_GAP)
                }
            }
        }
        val starting = nativePublication.value.views[series]?.takeIf { it.matches(series, nativeBasis(root, nativeRoute(root) ?: return)) }
        if (starting?.defaultReady == true) return
        val budget = NativeChartBudget(NativeChartDemand.DEFAULT_HISTORY, target)
        var cursor = starting?.nextBefore ?: starting?.raw?.firstOrNull()?.timeMs ?: end
        var stop = "DEFAULT_WINDOW_BUDGET"
        withContext(budget) {
            repeat(NATIVE_DEFAULT_WINDOWS) {
                currentCoroutineContext().ensureActive()
                val current = nativePublication.value.views[series]
                if (series !in nativeChartIntents || stopped) { stop = "CANCELLED"; return@withContext }
                if (nativeRoute(root)?.status?.active != route.status.active) { stop = "ROUTE_RECHECK"; return@withContext }
                val bars = if (route.mode == NativeFuturesMode.BACK_ADJUSTED) current?.adjusted.orEmpty() else current?.raw.orEmpty()
                val missing = target - bars.size
                if (missing <= 0) { stop = "TARGET_REACHED"; return@withContext }
                if (cursor <= 0L || budget.exhausted) { stop = "DEFAULT_WIRE_BUDGET"; return@withContext }
                // Leave room for market closures, but never use the cache capacity to size the request.
                val visibleMissing = initial - bars.size
                val demandBars = if (visibleMissing > 0) visibleMissing else missing
                val span = chartPageSpan(frame, 0, cursor, minOf(NATIVE_HISTORY_PAGE_BARS, maxOf(demandBars, 32)))
                val purpose = if (visibleMissing > 0) NativeChartDemand.VISIBLE_WINDOW else NativeChartDemand.DEFAULT_HISTORY
                val result = buildNativeView(engine, series, root, span, purpose)
                when (result?.status) {
                    HistoricalRangeStatus.SOURCE_LIMIT -> { stop = "BROKER_SOURCE_LIMIT"; return@withContext }
                    HistoricalRangeStatus.RETRY -> { stop = "HISTORY_UNAVAILABLE"; return@withContext }
                    null -> { stop = "ROUTE_RECHECK"; return@withContext }
                    else -> Unit
                }
                val next = result.nextBefore
                if (next == null || next >= cursor) { stop = if (budget.exhausted) "DEFAULT_WIRE_BUDGET" else "NO_PROGRESS"; return@withContext }
                cursor = next
            }
        }
        val current = lock.withLock {
            val state = nativePublication.value
            val view = state.views[series] ?: return@withLock null
            if (series !in nativeChartIntents || !view.matches(series, nativeBasis(root, nativeRoute(root) ?: return@withLock null)))
                return@withLock null
            val completion = when (stop) {
                "TARGET_REACHED" -> NativeDefaultHistoryState.TARGET_REACHED
                "BROKER_SOURCE_LIMIT" -> NativeDefaultHistoryState.CONFIRMED_SOURCE_LIMIT
                "DEFAULT_WIRE_BUDGET", "DEFAULT_WINDOW_BUDGET" -> NativeDefaultHistoryState.BUDGET_EXHAUSTED
                "HISTORY_UNAVAILABLE" -> NativeDefaultHistoryState.RETRY
                "ROUTE_RECHECK" -> NativeDefaultHistoryState.ROUTE_CHANGED
                "CANCELLED" -> NativeDefaultHistoryState.CANCELLED
                else -> NativeDefaultHistoryState.PARTIAL
            }
            nativePublication.value = state.copy(views = state.views + (series to view.copy(defaultState = completion, nextBefore = cursor)))
            nativeOpenStage(series, if (completion.finished) "chart-default-finished" else "chart-default-paused", view.raw.size, reason = completion.name)
            publish()
            view
        }
        traceHistory(symbol, frame, cursor.coerceAtMost(end - 1), end, "default-stop") { trace ->
            trace.demand = NativeChartDemand.DEFAULT_HISTORY.name
            trace.targetBars = target
            trace.published = if (route.mode == NativeFuturesMode.BACK_ADJUSTED) current?.adjusted?.size ?: 0 else current?.raw?.size ?: 0
            trace.nextBefore = cursor
            trace.stopReason = stop
            trace.outcome = stop
        }
    }

    private suspend fun buildNativeView(engine: TradovateNativeHistory, series: Pair<String, Timeframe>, root: String,
        span: CandleHistorySpan, demand: NativeChartDemand): HistoricalRangeResult? {
        val (symbol, frame) = series
        val stage = when (demand) {
            NativeChartDemand.FIRST_VISIBLE -> "first-visible"
            NativeChartDemand.LIVE_GAP -> "live-gap"
            else -> "recent"
        }
        return traceHistory(symbol, frame, span.start, span.end, stage) { trace ->
            val route = nativeRoute(root) ?: return@traceHistory null
            val cycle = engine.cacheCycle(nativeCacheSeries(symbol, frame))
            trace.mode = route.mode
            trace.demand = demand.name
            trace.targetBars = currentCoroutineContext()[NativeChartBudget]?.targetBars
            val data = readNativeHistory(symbol, frame, span.start, span.end, false, trace, cycle,
                chartReference = demand != NativeChartDemand.LIVE_GAP) ?: return@traceHistory null
            val latest = nativeRoute(root) ?: return@traceHistory null
            val renderedBasis = nativeBasis(root, latest)
            if (data.nativeVersion?.priceBasis() != nativeVersion(symbol, latest, renderedBasis, latest.mode, true).priceBasis()) return@traceHistory null
            val projectionTime = now()
            val displayRecent = demand == NativeChartDemand.FIRST_VISIBLE || demand == NativeChartDemand.LIVE_GAP ||
                demand == NativeChartDemand.VISIBLE_WINDOW && nativePublication.value.views[series]?.raw.isNullOrEmpty()
            val (raw, adjusted) = withContext(Dispatchers.Default) {
                val raw = trace.timed("rawProjection") { data.chartProjection(frame, NativeFuturesMode.UNADJUSTED, projectionTime, displayRecent) }
                val active = data.timeline.observedContract(projectionTime)?.broker
                // The current dated month has zero offset in both modes.
                val adjusted = if (active != null && data.official == null && data.sourceBars.all { it.contract == active }) raw
                    else trace.timed("adjustedProjection") { data.chartProjection(frame, NativeFuturesMode.BACK_ADJUSTED, projectionTime, displayRecent) }
                raw to adjusted
            }
            val projection = if (route.mode == NativeFuturesMode.BACK_ADJUSTED) adjusted else raw
            val page = chartPageResult(data, projection, span, trace)
            val reference = data.cachedReference(frame, projectionTime)
            fun current() = nativeRoute(root)?.let { nativeBasis(root, it).samePrices(renderedBasis) } == true &&
                !repairing(root, frame) && engine.isCurrent(cycle) && nativeCacheSeries(symbol, frame) == cycle.series &&
                !cacheResetState.value.active
            val accepted = lock.withLock {
                if (!current() || series !in nativeChartIntents) return@withLock null
                val state = nativePublication.value
                val older = state.views[series]?.takeIf {
                    if (demand == NativeChartDemand.PRICE_REPAIR) it.basis.copy(historyRevision = renderedBasis.historyRevision).samePrices(renderedBasis)
                    else it.matches(series, renderedBasis)
                }
                if (demand == NativeChartDemand.PRICE_REPAIR && rawMissingSpans(span, page.verifiedCoverage).isNotEmpty())
                    return@withLock null
                if (projection.candles.isEmpty() && older == null) return@withLock null
                val default = minOf(chartCacheBars, CHART_BARS)
                val keepBars = when (demand) {
                    NativeChartDemand.FIRST_VISIBLE -> minOf(default, INITIAL_VISIBLE_BARS)
                    NativeChartDemand.VISIBLE_WINDOW, NativeChartDemand.DEFAULT_HISTORY -> maxOf(default, older?.raw?.size ?: 0)
                    else -> maxOf(default, chartCacheCapacity.coerceAtMost(8_000))
                }
                fun previous(bars: List<Candle>) = if (demand == NativeChartDemand.PRICE_REPAIR)
                    bars.filterNot { bar -> page.verifiedCoverage.any { bar.timeMs in it.start until it.end } } else bars
                val overlap = older?.official
                val mergedReference = reference?.let { overlap?.merge(it) ?: it } ?: overlap
                val incompatible = overlap != null && reference != null && overlap.merge(reference) == null
                val priorCoverage = coverageWithout(older?.coverage.orEmpty(),
                    (if (incompatible) overlap?.ranges.orEmpty() else emptyList()) + page.missingCoverage)
                val proof = joinedHistorySpans(priorCoverage + listOfNotNull(page.connectedCoverage))
                val connected = proof.lastOrNull()
                fun sticky(bars: List<Candle>): List<Candle> {
                    if (connected == null) return emptyList()
                    val selected = previous(bars).let { if (!incompatible) it else it.filterNot { bar ->
                        overlap!!.intersects(bar.timeMs, bar.timeMs + frame.millis)
                    } }
                    return selected.subList(lowerBound(selected, connected.start), lowerBound(selected, connected.end))
                }
                fun joined(old: List<Candle>, fresh: List<Candle>): List<Candle> {
                    if (connected == null) return emptyList()
                    return mergeCandles(sticky(old), fresh.subList(lowerBound(fresh, connected.start),
                        lowerBound(fresh, connected.end)), keepBars)
                }
                val newRaw = joined(older?.raw.orEmpty(), raw.candles)
                val newAdjusted = joined(older?.adjusted.orEmpty(), adjusted.candles)
                val oldMissing = older?.missing.orEmpty().flatMap { rawMissingSpans(it, page.verifiedCoverage) }
                val historyMissing = joinedHistorySpans(oldMissing + data.missing)
                val view = NativeView(renderedBasis, projectionTime, newRaw, newAdjusted,
                    adjusted.adjustmentComplete && older?.adjustmentComplete != false, page.warning,
                    if (raw.candles.isEmpty()) older?.sourceFingerprint ?: data.sourceRevisionFingerprint
                    else data.sourceRevisionFingerprint,
                    listOfNotNull(older?.lastSourceBar, data.sourceBars.lastOrNull()?.candle?.timeMs).maxOrNull(),
                    historyMissing, older?.defaultState,
                    when (demand) {
                        NativeChartDemand.FIRST_VISIBLE -> page.nextBefore
                        NativeChartDemand.VISIBLE_WINDOW, NativeChartDemand.DEFAULT_HISTORY -> page.nextBefore
                        else -> older?.nextBefore
                    },
                    if (page.status == HistoricalRangeStatus.SOURCE_LIMIT) span.end else older?.sourceLimit,
                    mergedReference, proof)
                val shown = if (latest.mode == NativeFuturesMode.BACK_ADJUSTED) newAdjusted else newRaw
                val disk = state.previews[series]?.preview
                // A verified small tail may publish within the same UI frame as the larger disk snapshot.
                // Retain the read-only first screen while that exact tail is independently being extended.
                val retainDisk = disk != null && disk.mode == latest.mode.name && disk.priceBasis == renderedBasis.active &&
                    (disk.reference == null || disk.reference.fingerprint == renderedBasis.official) &&
                    shown.isNotEmpty() && disk.candles.size > shown.size && disk.candles.takeLast(shown.size) == shown &&
                    cycle.changedStamps.isEmpty() && cycle.damagedChunks.isEmpty() && page.missingCoverage.none {
                        it.start <= disk.candles.last().timeMs && it.end > disk.candles.first().timeMs
                    }
                nativePublication.value = state.copy(views = trimNativeViews(state.views + (series to view)),
                    previews = if (retainDisk) state.previews else state.previews - series)
                if (shown.isNotEmpty()) nativeOpenStage(series, "chart-first-candles", shown.size)
                if (shown.size >= minOf(INITIAL_VISIBLE_BARS, default)) nativeOpenStage(series, "chart-visible-ready", shown.size)
                displayHistory(symbol, shown, reference = view.official)
                trace.published = shown.size
                trace.outcome = if (data.missing.isEmpty()) "PUBLISHED" else page.status.name
                publish()
                view
            }
            if (accepted != null && latest.status.phase == NativeRollPhase.ACTIVE && projection.candles.isNotEmpty()) {
                saveNativeCache(engine, cycle, data, route.mode, projectionTime, accepted) {
                    nativePublication.value.routes[root]?.let { nativeBasis(root, it).samePrices(renderedBasis) } == true &&
                        engine.isCurrent(cycle) && nativeCacheSeries(symbol, frame) == cycle.series &&
                        !cacheResetState.value.active && (nativePublication.value.views[series]?.builtAt ?: projectionTime) <= projectionTime
                }
            }
            page
        }
    }

    private fun saveNativeCache(engine: TradovateNativeHistory, cycle: NativeCacheCycle, data: NativeFuturesHistory,
        mode: NativeFuturesMode, at: Long, view: NativeView? = null, current: () -> Boolean) {
        val span = data.coverage ?: return
        val provenance = if (view == null) data else data.copy(missing = view.missing)
        val preview = if (mode == NativeFuturesMode.BACK_ADJUSTED) view?.adjusted else view?.raw
        val alternate = if (mode == NativeFuturesMode.BACK_ADJUSTED) view?.raw else view?.adjusted
        val task = scope.launch(start = CoroutineStart.LAZY) {
            nativeCacheWriteSlots.withPermit {
                if (!current() || !engine.isCurrent(cycle)) return@withPermit
                traceHistory(cycle.series.symbol, cycle.series.frame, span.start, span.end, "continuous-save") { trace ->
                    trace.mode = mode
                    trace.outcome = "CONTINUOUS_SAVE_SKIPPED"
                    engine.commitContinuous(cycle, provenance, mode, at, preview, alternate, view?.official, current)
                    if (view != null && current()) lock.withLock { nativePreviewMiss.keys.removeAll { it.first == (cycle.series.symbol to cycle.series.frame) } }
                }
            }
        }
        pendingNativeSaves.update { it + task }
        task.invokeOnCompletion { pendingNativeSaves.update { jobs -> jobs - task } }
        task.start()
    }

    override fun nativeChartBars(symbol: String, frame: Timeframe, mode: NativeFuturesMode): List<Candle> {
        return nativeChartSnapshot(symbol, frame, mode)?.candles.orEmpty()
    }

    override fun nativeChartSnapshot(symbol: String, frame: Timeframe, mode: NativeFuturesMode): NativeChartSnapshot? {
        val root = nativeFuturesProduct(symbol) ?: return null
        val published = nativePublication.value
        val route = nativeRoute(root, published)
        val series = nativeCacheSeries(symbol, frame)
        val cached = published.previews[symbol to frame]?.takeIf { it.series == series &&
            it.preview.mode == mode.name && nativeConfig.value.mode == mode && !cacheResetState.value.active }
        fun cacheSnapshot() = cached?.let {
            NativeChartSnapshot(NativeHistoryVersion(symbol, it.contract.quarterIndex.toLong(), 0, mode, false,
                marketSource = series.market, cachedThrough = it.preview.until, officialPriceBasis = it.preview.reference?.fingerprint), it.preview.candles,
                "本机历史缓存 · 截至 ${Instant.fromEpochMilliseconds(it.preview.until)} · 正在核实主力及补齐行情",
                cacheOrigin = NativeChartCacheOrigin.DISK, defaultHistoryReady = false, missing = it.preview.missing)
        }
        val memory = published.views[symbol to frame]?.takeIf { it.basis.market == series.market && !cacheResetState.value.active }
        fun held() = memory?.takeIf { mode == nativeConfig.value.mode }?.let {
            val bars = if (mode == NativeFuturesMode.BACK_ADJUSTED) it.adjusted else it.raw
            NativeChartSnapshot(NativeHistoryVersion(symbol, 0, it.basis.historyRevision, mode, false,
                marketSource = series.market, cachedThrough = bars.lastOrNull()?.timeMs, projectionLedgerRevision = it.basis.projectionRevision, officialPriceBasis = it.basis.official),
                bars, nativeStatus(symbol)?.detail, defaultHistoryReady = false, cacheOrigin = NativeChartCacheOrigin.MEMORY)
        }
        if (route == null) return held() ?: cacheSnapshot() ?: nativeStatus(symbol)?.let {
            NativeChartSnapshot(NativeHistoryVersion(symbol, 0, 0, mode, false, it.generation), emptyList(), it.detail,
                defaultHistoryReady = false)
        }
        val basis = nativeBasis(root, route)
        val view = memory?.takeIf { it.matches(symbol to frame, basis) && !repairing(root, frame) }
        if (view == null) (held() ?: cacheSnapshot())?.let { return it }
        if (view != null && view.defaultState == null &&
            cached?.preview?.priceBasis == route.status.active) cacheSnapshot()?.let { return it }
        val version = nativeVersion(symbol, route, basis, mode, view != null, view?.sourceFingerprint ?: 0L)
        val base = (if (mode == NativeFuturesMode.BACK_ADJUSTED) view?.adjusted else view?.raw).orEmpty()
        val notice = nativeChartNotice(symbol, frame)
        val candles = view?.let { nativeLiveTail(published, route, frame, it, base) } ?: base
        return if (nativeRoute(root)?.let { nativeBasis(root, it).samePrices(basis) } == true && (view == null || !repairing(root, frame)))
            NativeChartSnapshot(if (view != null && candles.isNotEmpty() && view.missing.any { it.end > candles.last().timeMs + frame.millis })
                version.copy(cachedThrough = candles.last().timeMs) else version, candles, notice, defaultHistoryReady = view?.defaultReady == true,
                cacheOrigin = NativeChartCacheOrigin.MEMORY.takeIf { view != null }, defaultState = view?.defaultState, missing = view?.missing.orEmpty())
            else NativeChartSnapshot(version.copy(ready = false), emptyList(), "正在重建月份行情", defaultHistoryReady = false)
    }

    private fun nativeLiveTail(state: NativePublication, route: NativeRoute, frame: Timeframe, view: NativeView,
        base: List<Candle>): List<Candle> {
        val actual = route.status.active ?: return base
        val sourceFrame = nativeSourceFrame(frame)
        val live = state.live[actual.symbol to sourceFrame]?.takeIf {
            it.stream.socket === route.socket && it.stream.key.contract.broker == actual
        }?.candles.orEmpty()
        val timeline = route.directory.timeline
        val firstRoll = timeline.boundaries.lastOrNull { it.next.broker == actual }
        val firstSession = route.directory.calendar.sessions.first()
        val first = if (sourceFrame.isDaily) nativeDateStamp(firstRoll?.tradingDate ?: firstSession.tradingDate)
            else firstRoll?.effectiveAt ?: firstSession.opensAt
        val from = lowerBound(live, maxOf(first, (view.lastSourceBar ?: -1) + 1))
        if (from >= live.size) return base
        if (sourceFrame == frame) return NativeJoinedCandles(base, live.subList(from, live.size))
        val tail = mutableListOf<Candle>()
        base.lastOrNull()?.let(tail::add)
        val calendar = route.directory.calendar
        for (index in from until live.size) {
            val bar = live[index]
            val session = if (sourceFrame.isDaily) calendar.session(nativeUtcDate(bar.timeMs)) else calendar.at(bar.timeMs)
            if (session == null) continue
            val bucket = nativeBucketStart(frame, bar.timeMs, session.tradingDate, session.opensAt)
            if (view.missing.any { it.start < bar.timeMs && it.end > minOf(bucket, (tail.lastOrNull()?.timeMs ?: bucket) + sourceFrame.millis) } || bucket < (tail.lastOrNull()?.timeMs ?: 0)) continue
            addNativeBar(tail, bucket, bar)
        }
        return NativeJoinedCandles(base.subList(0, maxOf(0, base.size - 1)), tail)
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
                    quoteWatchJobs[symbol] = scope.launch {
                        if (instruments.none { it.symbol == symbol }) {
                            try { quoteDiscoverySlots.withPermit { withTimeout(20_000) { searchInstruments(symbol) } } }
                            catch (_: TimeoutCancellationException) { /* Keep the saved entry available for retry. */ }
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
        val socket = marketSocket ?: return
        try { chartWatchLock.withLock { if (marketSocket === socket) syncQuoteSubscriptions(socket) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { lock.withLock {
            if (marketSocket === socket) { problem = "部分自选行情订阅失败，请检查行情权限"; publish() }
        } }
    }

    /** Called under chartWatchLock; chart and watch-list subscriptions share one owner. */
    private suspend fun syncQuoteSubscriptions(socket: TradovateSocket) {
        val (wanted, already) = lock.withLock {
            if (marketSocket !== socket) return
            val requested = quoteWatchSymbols + watched.map { it.first }
            val loaded = instruments.filterNot { it.isContinuous }.mapTo(HashSet()) { it.symbol }
            val heldContracts = book.list("position").filter { (it.long("netPos") ?: 0L) != 0L }.mapNotNull { it.long("contractId") } +
                book.list("order").filter(::activeOrder).mapNotNull { it.long("contractId") }
            val heldSymbols = heldContracts.distinct().mapNotNull { id ->
                contractSpecs[id]?.symbol ?: book.item("contract", id)?.str("name")
            }
            val names = (accountFlows.values.flatMap { flow ->
                flow.value.positions.map(Position::symbol) + flow.value.orders.map { it.request.symbol }
            } + heldSymbols + instruments.filter { it.symbol in requested }.mapNotNull { it.priceSymbol }.filter { it in loaded }).toSet()
            names to subscribedQuotes.toSet()
        }
        for (old in already - wanted) {
            socket.request("md/unsubscribequote", buildJsonObject { put("symbol", old) })
            lock.withLock { if (marketSocket === socket) { subscribedQuotes.remove(old); realTimeQuoteSymbols.remove(old) } }
        }
        // Multiple symbols can wait for acknowledgements at once; writes to the socket itself
        // remain serialized, and one refused subscription cannot cancel the other symbols.
        val failures = coroutineScope { (wanted - already).map { name -> async { priceQuoteSlots.withPermit {
            try {
                val response = socket.request("md/subscribequote", buildJsonObject { put("symbol", name) })
                val mode = response.str("mode")
                if (mode != null && mode != "RealTime") throw TradovateRemoteException(403, "行情模式 $mode，不允许使用延迟报价下单")
                lock.withLock {
                    if (marketSocket === socket) {
                        subscribedQuotes.add(name)
                        if (mode == "RealTime") realTimeQuoteSymbols.add(name)
                    }
                }
                null
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { error }
        } } }.awaitAll() }
        failures.firstOrNull { it != null }?.let { throw it }
    }

    /** Initial and explicit resolution share the completed-day fingerprint. */
    suspend fun refreshContinuous(symbol: String, force: Boolean = false) {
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

    private suspend fun completedDailyData(symbol: String, session: CompletedSession, requireClose: Boolean): DailyFingerprint = volumeSlots.withPermit {
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        check(marketReady) { "行情尚未就绪" }
        val overflow = lock.withLock { earlyChartOverflow }
        val body = buildJsonObject {
            put("symbol", symbol)
            put("chartDescription", chartDescription(Timeframe.D1))
            put("timeRange", dailyVolumeRange(session))
        }
        val response = requestMarketChart(socket, body, priority = { 2 })
        val ids = listOfNotNull(response["historicalId"] as? JsonPrimitive, response["realtimeId"] as? JsonPrimitive).distinct()
        try {
            require(response.str("mode") == null || response.str("mode") == "RealTime") { "日成交量行情权限或模式不可用" }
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

    private fun validateContinuous(request: OrderRequest, accountId: String, sending: Boolean = false) {
        require(!request.symbol.startsWith("@") && nativeFuturesProduct(request.symbol) == null) { "连续合约不能直接下单，请等待主力合约解析" }
        val source = request.sourceSymbol
        val root = source?.let(::nativeFuturesProduct)
        if (root != null || request.nativePin != null) {
            val route = root?.let { nativeRoute(it) }
            val dated = route?.directory?.registry?.bySymbol(request.symbol)
            val real = dated?.broker
            resolveNativeExecution(request, route?.status, descriptor, accountId, now(), real?.contractId,
                real?.let { it.symbol in subscribedQuotes && it.symbol in realTimeQuoteSymbols && fresh(quotes[it.symbol]) } == true,
                nativeConfig.value.demoOrders && dated?.let { it.tradable && now() < it.newOrderUntil } == true &&
                    connected && !stopped && !connecting && !synchronizing && marketReady &&
                    unknownCommands.isEmpty() && (sending || awaiting.isEmpty()) && route?.directory?.calendar?.at(now()) != null)
            return
        }
        if (source == null) return
        val route = continuousRoutes[source] ?: errorArgument("连续合约映射尚未加载")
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
                        val mapped = mapInstrument(contract, maturity, product, currency) ?: return@withPermit
                        val catalog = productCatalog.byId(product.long("id"))
                        val exchange = product.str("exchange") ?: catalog?.exchange?.takeIf { it.isNotBlank() }
                        val spec = mapped.copy(futures = mapped.futures?.copy(exchange = exchange),
                            category = listOfNotNull(mapped.category, exchange, catalog?.category).distinct().joinToString(" · "))
                        lock.withLock {
                            contractSpecs[id] = spec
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

    override fun history(symbol: String, timeframe: Timeframe): List<Candle> =
        if (nativeFuturesProduct(symbol) != null) nativeChartBars(symbol, timeframe, nativeConfig.value.mode)
        else history[symbol to timeframe].orEmpty()
    override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean): CachedCandleHistory =
        withContext(Dispatchers.Default) {
            if (nativeFuturesProduct(symbol) != null) CachedCandleHistory()
            else (if (regular) regularCache else candleCache).history(symbol to timeframe, now())
        }

    override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
        candles: List<Candle>, regular: Boolean) {
        if (nativeFuturesProduct(symbol) == null) (if (regular) regularCache else candleCache).saveRange(symbol to timeframe, candles, span, now())
    }

    override suspend fun nativeChartPage(symbol: String, frame: Timeframe, from: Long, until: Long, demand: NativeChartDemand,
        targetBars: Int): HistoricalRangeResult {
        require(from in 0 until until)
        if (nativeFuturesProduct(symbol) == null) return historicalRange(symbol, frame, from, until)
        val target = targetBars.coerceIn(1, NATIVE_HISTORY_PAGE_BARS)
        val span = chartPageSpan(frame, from, until, target)
        val priority = HistoryRequestContext { nativeChartPriority(symbol to frame, demand == NativeChartDemand.PINE_WARMUP) }
        return withContext(NativeChartBudget(demand, target) + priority) {
            traceHistory(symbol, frame, span.start, span.end, "chart-page") { trace ->
                trace.demand = demand.name
                trace.targetBars = target
                val series = symbol to frame
                val mutex = nativePageReads[(series.hashCode() and Int.MAX_VALUE) % nativePageReads.size]
                trace.sharedFlight = mutex.isLocked
                mutex.withLock {
                    val root = requireNotNull(nativeFuturesProduct(symbol))
                    val route = nativeRoute(root) ?: return@withLock HistoricalRangeResult(emptyList(), "正在核实月份和交易时段")
                    val version = nativeChartHistoryVersion(symbol, frame) ?: return@withLock HistoricalRangeResult(emptyList())
                    if (!version.ready) return@withLock HistoricalRangeResult(emptyList(), nativeVersion = version)
                    trace.mode = route.mode
                    val key = series to span
                    val saved = lock.withLock {
                        val cached = chartPages.entries.lastOrNull { (identity, page) ->
                            identity.first == series && page.version.priceBasis() == version.priceBasis() &&
                                page.span.start <= span.start && page.span.end >= span.end
                        }
                        if (cached == null) null else {
                            val (identity, page) = cached
                            chartPages.remove(identity)
                            chartPages[identity] = page
                            page.result.copy(candles = page.result.candles.subList(lowerBound(page.result.candles, span.start),
                                lowerBound(page.result.candles, span.end)), verifiedCoverage = listOf(span), nextBefore = span.start)
                        }
                    }
                    if (saved != null) {
                        trace.memoryHit = true
                        trace.cachedBars = saved.candles.size
                        trace.published = saved.candles.size
                        trace.outcome = "MEMORY_PAGE"
                        trace.nextBefore = saved.nextBefore
                        return@withLock saved.copy(nativeVersion = version)
                    }
                    val engine = nativeData ?: return@withLock HistoricalRangeResult(emptyList(), nativeVersion = version)
                    val cycle = engine.cacheCycle(nativeCacheSeries(symbol, frame))
                    val data = readNativeHistory(symbol, frame, span.start, span.end, false, trace, cycle, chartReference = true)
                        ?: return@withLock HistoricalRangeResult(emptyList(), "正在核实并重建月份历史", nativeVersion = version)
                    val projection = withContext(Dispatchers.Default) {
                        trace.timed("chartProjection") { data.chartProjection(frame, route.mode, now()) }
                    }
                    val latest = nativeChartHistoryVersion(symbol, frame)
                    if (latest?.ready != true || data.nativeVersion?.priceBasis() != latest.priceBasis())
                        return@withLock HistoricalRangeResult(emptyList(), "正在核实并重建月份历史")
                    val projected = chartPageResult(data, projection, span, trace).copy(nativeVersion = latest)
                    val bars = projected.candles
                    if (bars.isNotEmpty()) {
                        lock.withLock {
                            if (nativeChartHistoryVersion(symbol, frame)?.priceBasis() != latest.priceBasis() || cacheResetState.value.active) return@withLock
                            if (projected.status == HistoricalRangeStatus.COMPLETE) {
                                if (rawMissingSpans(span, projected.verifiedCoverage).isEmpty())
                                    chartPages[key] = ChartPageMemo(latest, span, projected)
                                while (chartPages.size > 48 || chartPages.values.sumOf { it.result.candles.size } > 32_000)
                                    chartPages.remove(chartPages.keys.first())
                            }
                            if (demand != NativeChartDemand.PINE_WARMUP) displayHistory(symbol, bars, data.official,
                                cached = trace.officialCached > 0 && trace.officialCached == trace.officialRows || demand == NativeChartDemand.VIEWPORT_RESTORE)
                        }
                        if (demand != NativeChartDemand.VIEWPORT_RESTORE) saveNativeCache(engine, cycle, data, route.mode, now()) {
                            val current = nativePublication.value.routes[root]
                            current != null && nativeVersion(symbol, current, nativeBasis(root, current), route.mode, true).priceBasis() == latest.priceBasis() &&
                                engine.isCurrent(cycle) && !cacheResetState.value.active
                        }
                    }
                    projected
                }
            }
        }
    }

    override suspend fun nativeRestoreViewport(symbol: String, frame: Timeframe, at: Long, visibleBars: Int): HistoricalRangeResult {
        val right = nativeBucketStart(frame, at, historicalTradingDate(at, frame.isDaily),
            if (frame.isDaily) at else at - at % frame.millis) + frame.millis
        val bars = (visibleBars + 32).coerceIn(64, NATIVE_HISTORY_PAGE_BARS)
        val start = (right - nativeChartWindow(frame, bars)).coerceAtLeast(0L)
        return nativeChartPage(symbol, frame, start, right, NativeChartDemand.VIEWPORT_RESTORE, bars)
    }

    private fun chartPageResult(data: NativeFuturesHistory, projection: NativeFuturesProjection, span: CandleHistorySpan,
        trace: NativeHistoryTrace): HistoricalRangeResult {
        val candles = projection.candles
        val status = when {
            data.officialStatus == HistoricalRangeStatus.SOURCE_LIMIT && candles.isEmpty() -> HistoricalRangeStatus.SOURCE_LIMIT
            !projection.adjustmentComplete -> HistoricalRangeStatus.MISSING_ADJUSTMENT
            projection.gaps.isEmpty() && projection.connected != null && data.officialStatus != HistoricalRangeStatus.RETRY -> HistoricalRangeStatus.COMPLETE
            candles.isNotEmpty() -> HistoricalRangeStatus.PARTIAL
            else -> HistoricalRangeStatus.RETRY
        }
        val verified = projection.verifiedCoverage
        val next = projection.connected?.start
        trace.unattributed += projection.unmatchedContractBars
        trace.adjustmentFiltered = projection.missingAdjustmentBars
        trace.rawBars = data.sourceBars.size
        trace.published = candles.size
        trace.outcome = status.name
        trace.chartEvidence = buildJsonObject {
            put("verifiedCoverage", Json.encodeToJsonElement(verified))
            put("connectedCoverage", projection.connected?.let { Json.encodeToJsonElement(it) } ?: JsonNull)
            put("missingCoverage", Json.encodeToJsonElement(projection.gaps))
            put("basis", data.nativeVersion?.officialPriceBasis)
            val official = data.official
            put("referenceDay", official?.referenceDay?.toString()); put("boundaryAt", official?.boundary?.opensAt)
            if (data.sourceFrame == Timeframe.D1 && candles.isNotEmpty()) {
                val officialRows = official?.bars.orEmpty().associateBy { it.candle.timeMs }
                val nativeRows = data.sourceBars.associateBy { it.candle.timeMs }
                put("dailySamples", buildJsonArray { for (row in (candles.take(3) + candles.takeLast(3)).distinctBy { it.timeMs }) {
                    val vendor = officialRows[row.timeMs]; val owned = nativeRows[row.timeMs]
                    add(buildJsonObject {
                        put("time", row.timeMs); put("source", if (vendor != null) official?.symbol else owned?.contract?.symbol)
                        put("contractId", owned?.contract?.contractId); put("normalization", vendor?.normalization)
                        put("raw", (vendor?.raw ?: owned?.candle)?.let { Json.encodeToJsonElement(it) } ?: JsonNull)
                        put("displayed", Json.encodeToJsonElement(row)); put("contentDigest", vendor?.contentRevision ?: owned?.sourceRevision)
                    })
                } })
            }
        }
        trace.nextBefore = next
        return HistoricalRangeResult(candles, data.warning, requestStatistics = data.statistics, status = status,
            nativeVersion = data.nativeVersion, verifiedCoverage = verified, nextBefore = next,
            missingCoverage = projection.gaps, connectedCoverage = projection.connected)
    }

    override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
        if (nativeFuturesProduct(symbol) == null) return datedHistoricalRange(symbol, timeframe, startMs, endMs)
        return traceHistory(symbol, timeframe, startMs, endMs, "page") { trace ->
            val engine = nativeData
            val series = symbol to timeframe
            repeat(3) {
                val cycle = if (series in nativeChartIntents) engine?.cacheCycle(nativeCacheSeries(symbol, timeframe)) else null
                val data = readNativeHistory(symbol, timeframe, startMs, endMs, false, trace, cycle, chartReference = true) ?: return@repeat
                val version = data.nativeVersion ?: return@repeat
                trace.mode = version.adjustmentMode
                val result = withContext(Dispatchers.Default) { data.project(timeframe, version.adjustmentMode, now()) }
                val current = nativeHistoryVersion(symbol)
                if (current?.ready != true || current.priceBasis() != version.priceBasis() ||
                    current.coverageStart != version.coverageStart) return@repeat
                val status = when {
                    data.officialStatus == HistoricalRangeStatus.SOURCE_LIMIT && result.candles.isEmpty() -> HistoricalRangeStatus.SOURCE_LIMIT
                    !result.adjustmentComplete -> HistoricalRangeStatus.MISSING_ADJUSTMENT
                    data.missing.isEmpty() -> HistoricalRangeStatus.COMPLETE
                    result.candles.isNotEmpty() -> HistoricalRangeStatus.PARTIAL
                    else -> HistoricalRangeStatus.RETRY
                }
                trace.unattributed += result.unmatchedContractBars
                trace.adjustmentFiltered = result.missingAdjustmentBars
                displayHistory(symbol, result.candles, data.official, cached = trace.officialCached > 0 && trace.officialCached == trace.officialRows)
                trace.published = result.candles.size
                trace.outcome = status.name
                if (cycle != null && engine != null && result.candles.isNotEmpty()) {
                    saveNativeCache(engine, cycle, data, version.adjustmentMode, now()) {
                        val root = requireNotNull(nativeFuturesProduct(symbol))
                        val newest = nativePublication.value.routes[root]?.let { nativeVersion(symbol, it, nativeBasis(root, it), it.mode, true) }
                        newest?.priceBasis() == version.priceBasis() && newest.coverageStart == version.coverageStart &&
                            engine.isCurrent(cycle) && !cacheResetState.value.active
                    }
                }
                return@traceHistory HistoricalRangeResult(result.candles,
                    "$symbol · 缺少换月确认日的收盘价，较早月份暂无法复权".takeIf { status == HistoricalRangeStatus.MISSING_ADJUSTMENT }
                        ?: data.warning, requestStatistics = data.statistics, status = status, nativeVersion = version)
            }
            trace.outcome = "BASIS_REBUILDING"
            HistoricalRangeResult(emptyList(), "正在核实并重建月份历史")
        }
    }

    private suspend fun datedHistoricalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long,
        actualContractId: Long? = null, officialHistory: Boolean = false): HistoricalRangeResult {
        require(startMs >= 0 && startMs < endMs) { "历史数据日期范围无效" }
        check(marketReady && !stopped) { "券商行情尚未连接" }
        val socket = checkNotNull(marketSocket)
        val context = currentCoroutineContext()
        val trace = context[NativeHistoryTrace]
        val budget = context[NativeChartBudget]
        val hardLimit = budget?.let { NATIVE_REPLY_BARS * 4 }
        val load = ChartLoad(emptyList(), startMs, extended = true, maxFreshPages = budget?.let { it.maxRequests + 1 } ?: Int.MAX_VALUE,
            requireRangeCoverage = true, hardLimit = hardLimit)
        var before = endMs - 1
        var requests = 0
        var largestReply = 0
        var completed = emptyList<Candle>()
        var verifiedFrom = endMs
        var complete = false
        var exhausted = false
        val failure = try {
            while (before >= startMs) {
                val limit = budget?.claim()
                if (budget != null && limit == null) { exhausted = true; break }
                lock.withLock { load.beginPage() }
                requests++
                suspend fun requestPage() = preloadPage(symbol to timeframe, load, chartBackfillRange(startMs, before, limit),
                    historyOnly = true, strictHistory = actualContractId != null || officialHistory,
                    actualContractId = actualContractId, expectedSocket = socket)
                if (budget == null) requestPage() else withTimeout(budget.remainingMs.coerceAtLeast(1L)) {
                    nativeFetchSlots.withPermit { requestPage() }
                }
                val next = lock.withLock {
                    check(marketReady && marketSocket === socket) { "行情连接已重新建立，请重新读取月份历史" }
                    largestReply = maxOf(largestReply, load.pageBarCount)
                    budget?.record(load.pageBarCount)
                    trace?.let { it.rawReturned += load.pageBarCount }
                    check(!load.failed) { "券商未确认本页或未返回更早的 K 线" }
                    val edge = if (load.complete) null else checkNotNull(load.nextPageBefore) { "券商历史分页未完成" }
                    check(edge == null || edge <= before && edge > startMs) { "券商历史分页未向前推进" }
                    completed = load.candles
                    val retainedEdge = if (hardLimit != null && load.candles.size >= hardLimit)
                        load.candles.firstOrNull()?.timeMs?.takeIf { it > (edge ?: startMs) } else null
                    complete = load.complete && retainedEdge == null
                    verifiedFrom = retainedEdge ?: edge ?: startMs
                    if (retainedEdge != null) exhausted = true
                    retainedEdge ?: edge
                } ?: break
                before = next - 1
                if (exhausted) break
            }
            if (exhausted) "已达到本次历史读取预算" else null
        } catch (timeout: TimeoutCancellationException) {
            context.ensureActive()
            "券商历史请求超时"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            safeMessage(error.message ?: "券商历史请求失败")
        }
        check(marketReady && marketSocket === socket) { "行情连接已重新建立，请重新读取月份历史" }
        val bars = completed.filter { it.timeMs in startMs until endMs }
        val warning = when {
            failure != null -> "$symbol · $failure"
            bars.isEmpty() -> "$symbol · 券商未返回所请求区间的 K 线"
            symbol.startsWith("@") && !officialHistory -> "券商连续历史的拼接或复权规则未确认"
            else -> null
        }
        val status = when {
            failure == null && complete -> HistoricalRangeStatus.COMPLETE
            bars.isNotEmpty() -> HistoricalRangeStatus.PARTIAL
            else -> HistoricalRangeStatus.RETRY
        }
        if (exhausted) trace?.stopReason = "WIRE_BUDGET"
        val verified = if (verifiedFrom >= endMs) emptyList() else listOf(CandleHistorySpan(verifiedFrom, endMs))
        return HistoricalRangeResult(bars, warning, cacheable = status == HistoricalRangeStatus.COMPLETE,
            requestStatistics = HistoricalRequestStatistics(requests, largestReply), status = status, verifiedCoverage = verified,
            nextBefore = verifiedFrom.takeIf { it > startMs && it < endMs })
    }
    override fun watch(symbol: String, timeframe: Timeframe) = watchAll(listOf(symbol to timeframe))

    override fun chartSymbols(): Set<String> = (nativeChartIntents + watched).mapTo(mutableSetOf()) { it.first } +
        rangeTargets.value.map { it.symbol } + regularTargets.value.visible.map { it.first }

    override suspend fun relatedChartSymbols(symbols: Set<String>): Set<String> = lock.withLock {
        val result = symbols.toMutableSet()
        continuousRoutes.forEach { (alias, route) ->
            route.spec.tradeSymbol?.let { contract -> if (alias in symbols || contract in symbols) { result.add(alias); result.add(contract) } }
        }
        nativePublication.value.routes.forEach { (root, route) ->
            val alias = nativeFuturesSymbol(root) ?: return@forEach
            val months = route.chartDirectory.registry.contracts.map { it.broker.symbol }
            if (alias in symbols) result.addAll(months)
            if (months.any { it in symbols }) result.add(alias)
        }
        result
    }

    override suspend fun clearNativeContinuousCache(symbols: Set<String>?) {
        val fresh = candleCacheStore?.newSession() ?: return
        lock.withLock {
            displayedNativeHistory.update { rows -> rows.filterKeys { symbols != null && it !in symbols } }
            officialBases.value = officialBases.value.filterKeys { symbols != null && "${it}1!" !in symbols }
            officialHistory = officialProvider(fresh)
            nativeData?.resetContinuous(fresh)
            val state = nativePublication.value
            nativePublication.value = state.copy(previews = state.previews.filterKeys { symbols != null && it.first !in symbols })
            nativePreviewMiss.keys.removeAll { symbols == null || it.first.first in symbols }
            chartPages.keys.removeAll { symbols == null || it.first.first in symbols }
            nativePublication.value = nativePublication.value.copy(views = state.views.filterKeys { symbols != null && it.first !in symbols })
            publish()
        }
    }

    override suspend fun clearChartHistory(symbols: Set<String>?) {
        fun selected(symbol: String) = symbols == null || symbol in symbols
        val freshStore = candleCacheStore?.newSession()
        if (freshStore != null) officialHistory = officialProvider(freshStore)
        val (jobs, oldIds) = lock.withLock {
            val published = nativePublication.value
            nativePublication.value = published.copy(views = published.views.filterKeys { !selected(it.first) },
                live = published.live.filterKeys { !selected(it.first) }, previews = published.previews.filterKeys { !selected(it.first) })
            nativePreviewMiss.keys.removeAll { selected(it.first.first) }
            chartPages.keys.removeAll { selected(it.first.first) }
            nativeNeedsGap.keys.removeAll { selected(it.first) }
            neededNativeRepairs.keys.removeAll { selected(it.first) }
            nativeRecentlyUsed.keys.removeAll { selected(it.first) }
            nativeDirty.entries.removeAll { selected(it.value.stream.key.series.first) }
            updateNativeRepairs()
            cacheResetState.value = CacheResetState(true, symbols)
            val streams = rangeSubscriptions.filterKeys { selected(it.symbol) }.values.toList()
            val allJobs = watchJobs.filterKeys { selected(it.first) }.values.toList() +
                chartBackfillJobs.filterKeys { selected(it.first) }.values.toList() +
                minuteRecoveryJobs.filterKeys { selected(it.first) }.values.toList() +
                preloadRunning.values.toList() + listOfNotNull(preloadJob, cacheSaveJob) +
                streams.flatMap { listOfNotNull(it.gapJob, it.historyTimeout) } +
                nativeBuilders.filterKeys { selected(it.first) }.values.toList()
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
            freshStore?.let { nativeData?.resetRaw(it) }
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
            if (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty() || nativeDirty.isNotEmpty()) scheduleCandleCacheSave()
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

    /** Called under lock; stage timing is captured before the asynchronous diagnostic write. */
    private fun nativeOpenStage(series: Pair<String, Timeframe>, stage: String, bars: Int = 0, reason: String? = null) {
        val open = nativeOpenings.value[series] ?: return
        val first = when (stage) {
            "chart-first-memory", "chart-first-disk", "chart-first-candles" -> "first"
            else -> stage
        }
        if (first == "first" && bars >= minOf(INITIAL_VISIBLE_BARS, chartCacheBars))
            nativeOpenStage(series, "chart-visible-ready", bars)
        if (!open.milestones.add(first)) return
        val end = now()
        val trace = NativeHistoryTrace(series.first, series.second, (end - 1).coerceAtLeast(0L), end, stage, credentials.hosts.market)
        trace.chartOpenId = open.id
        trace.elapsedSinceOpenUs = open.started.elapsedNow().inWholeMicroseconds
        trace.mode = nativeConfig.value.mode
        trace.published = bars
        trace.memoryHit = stage == "chart-first-memory"
        trace.diskSnapshotHit = stage == "chart-first-disk"
        trace.outcome = stage
        trace.stopReason = reason
        scope.launch { discoveryOrNull { nativeHistoryLogs.save(trace) } }
    }

    override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) {
        val previous = nativeChartIntents
        nativeChartIntents = series.distinct()
        val selected = nativeChartIntents
        val began = TimeSource.Monotonic.markNow()
        scope.launch {
            lock.withLock {
                val known = nativeOpenings.value.filterKeys { it in nativeChartIntents }.toMutableMap()
                for (key in selected) {
                    if (key !in nativeChartIntents || nativeFuturesProduct(key.first) == null) continue
                    nativeRecentlyUsed[key] = ++nativeUseSequence
                    if (key !in previous || key !in known) known[key] = NativeOpening(nativeUseSequence, began)
                }
                nativeOpenings.value = known
                for (key in selected.filterNot { it in previous }) nativeViewRetry.remove(key)
                for (key in selected.filter { it !in previous && it in nativeChartIntents }) {
                    val root = nativeFuturesProduct(key.first) ?: continue
                    val resident = nativePublication.value.views[key]?.takeIf { it.basis.market == nativeCacheSeries(key.first, key.second).market }
                    if (resident != null) {
                        if (resident.defaultState?.finished == false) {
                            val state = nativePublication.value
                            nativePublication.value = state.copy(views = state.views + (key to resident.copy(defaultState = null)))
                        }
                        nativeNeedsGap[key] = true
                        nativeOpenStage(key, "chart-first-memory", resident.raw.size)
                        if (resident.defaultReady) nativeOpenStage(key, "chart-default-finished", resident.raw.size, "MEMORY")
                    }
                    if (nativeRoute(root)?.status?.phase == NativeRollPhase.ACTIVE) nativeOpenStage(key, "chart-current-verified")
                }
                while (nativeRecentlyUsed.size > 96) nativeRecentlyUsed.remove(nativeRecentlyUsed.keys.first())
            }
        }
        nativeExtendedIntents = extended
        nativeChartIntents.forEach { (symbol, frame) -> prepareNativeChartPreview(symbol, frame) }
        applyNativeChartTargets()
        if (nativeConfig.value.mode != NativeFuturesMode.DISABLED) scope.launch { refreshNativeTargets() }
    }

    private fun applyNativeChartTargets() {
        val intents = nativeChartIntents
        val physical = intents.filter { nativeFuturesProduct(it.first) == null }
        val targets = linkedMapOf<Pair<String, Timeframe>, NativeStream>()
        val state = nativePublication.value
        for ((alias, frame) in intents) {
            val root = nativeFuturesProduct(alias) ?: continue
            val route = nativeRoute(root, state) ?: continue
            val next = route.status.next?.takeIf { route.status.nextRollAt?.let { it - now() in 0..172_800_000L } == true }
            for (id in listOfNotNull(route.status.active, next)) {
                val month = route.directory.registry.bySymbol(id.symbol)?.takeIf { it.broker == id } ?: continue
                val key = NativeRawSeries(month, credentials.hosts.market, nativeSourceFrame(frame))
                targets[key.series] = NativeStream(key, route.directory.calendar, route.socket, key.series !in physical)
            }
        }
        val previous = nativeStreams.value
        nativeStreams.value = targets
        val changed = (targets.keys + previous.keys).filter { series ->
            val before = previous[series]
            val after = targets[series]
            before?.key?.provenance != after?.key?.provenance || before?.socket !== after?.socket || before?.liveOnly != after?.liveOnly
        }.toSet()
        applyPhysicalChartTargets(physical + targets.keys, nativeExtendedIntents.intersect(physical.toSet()), changed)
    }

    private fun applyPhysicalChartTargets(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>,
        changedIdentity: Set<Pair<String, Timeframe>>) {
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
            val changed = one in changedDepth || one in changedIdentity
            if (index == 0 || one !in previous || changed) startWatch(one, forceRefresh = changed)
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
                lock.withLock {
                    continuousChartProgress.remove(series); continuousChartLiveBar.remove(series); continuousChartRetryAfter.remove(series)
                    val state = nativePublication.value
                    val stream = state.live[series]
                    val viewUpdates = if (stream == null) state.views else state.views.mapValues { (key, view) ->
                        val root = nativeFuturesProduct(key.first)
                        val route = root?.let { nativeRoute(it, state) }
                        if (route == null || nativeSourceFrame(key.second) != series.second ||
                            route.status.active != stream.stream.key.contract.broker || !view.basis.samePrices(nativeBasis(root, route)))
                            return@mapValues view
                        val closed = stream.candles.takeWhile { nativeBarClosed(stream.stream, it, now()) }
                        val settled = state.copy(live = state.live + (series to stream.copy(candles = closed)))
                        val last = closed.lastOrNull()?.timeMs?.takeIf { it > (view.lastSourceBar ?: -1L) } ?: return@mapValues view
                        view.copy(raw = nativeLiveTail(settled, route, key.second, view, view.raw).takeLast(8_000),
                            adjusted = nativeLiveTail(settled, route, key.second, view, view.adjusted).takeLast(8_000),
                            lastSourceBar = last)
                    }
                    stream?.let { archiveClosedNativeBars(it, now()) }
                    if (nativeDirty.isNotEmpty()) scheduleCandleCacheSave()
                    nativePublication.value = state.copy(live = state.live - series, views = viewUpdates)
                }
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
            chartWatchLock.withLock watchLock@ {
                // The chart reads the series it shows itself; the background read of it would repeat every request.
                lock.withLock { preloadRunning[series to false]?.cancel() }
                wakePreload()
                val socket = marketSocket ?: return@launch
                if (!marketReady) return@launch
                val source = symbol
                val native = nativeStreams.value[series]?.takeIf { it.socket === socket }
                val nativeOnly = native?.liveOnly == true
                val cacheSeries = chartCacheKey(series, source)
                val deep = series in extendedHistory
                val cached = if (deep || nativeOnly) emptyList() else lock.withLock { cachedHistory[cacheSeries] } ?: candleCache.read(cacheSeries, now()).also { bars ->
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
                            page.native?.key?.provenance == native?.key?.provenance && !page.load.failed &&
                            (nativeOnly || page.load.complete || now() - page.startedAt < 30_000) } } }) return@launch
                    // Serialize both cancellation and binding so rapid switches cannot orphan IDs.
                    withContext(NonCancellable) {
                        // This series' own stale charts, and those of series that no chart shows any more.
                        cancelCharts(socket, keep = watched.filter { it != series })
                        if (series !in watched || stopped || !marketReady) return@withContext
                        val load = ChartLoad(cached, if (nativeOnly) null else if (deep) 0L else chartHistoryFloor(timeframe, now(), chartCacheBars), extended = deep,
                            maxFreshPages = if (deep || chartCacheBars > CHART_BARS) 240 else MAX_FRESH_HISTORY_PAGES,
                            targetBars = chartCacheBars, gapCapacity = minOf(chartCacheCapacity, automaticHistoryLimit))
                        val firstRange = chartTimeRange(cached, if (nativeOnly) 1 else if (deep) chartCacheBars else INITIAL_VISIBLE_BARS)
                        requestChart(socket, ChartPage(series, load, now(), liveOnly = nativeOnly || cached.isNotEmpty(), historyOnly = false,
                            sourceSymbol = source, native = native), firstRange, owner)
                        if (cached.isNotEmpty() && series in watched && !stopped) {
                            val end = now()
                            val start = recentGapStart(timeframe, cached.last().timeMs, end)
                            lock.withLock { load.beginPage(start) }
                            requestChart(socket, ChartPage(series, load, end, liveOnly = false, historyOnly = true, sourceSymbol = source, native = native),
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
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val range = body["timeRange"] as? JsonObject
        val description = body["chartDescription"] as? JsonObject
        val onSent = trace?.let { log -> { log.sent(body.long("symbol"), range?.str("asFarAsTimestamp")?.let(::timestamp),
            range?.str("closestTimestamp")?.let(::timestamp), description?.let { "${it.str("underlyingType")}/${it.long("elementSize")}" }) } }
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
                try { sent = true; return socket.requestChart(value, onSent) }
                catch (error: TradovateRemoteException) {
                    if (error.message?.contains("simultaneous chart", ignoreCase = true) != true) throw error
                }
                delay(wait)
            }
            sent = true
            return socket.requestChart(value, onSent)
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
                val actual = page.native?.key?.contract?.broker?.contractId
                if (actual == null) put("symbol", page.sourceSymbol) else put("symbol", actual)
                put("chartDescription", chartDescription(page.series.second))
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
            check(marketSocket === socket && marketReady) { "行情连接已变化" }
            page.verifiedLiveSource = response.str("mode").let { it == null || it == "RealTime" }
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
                            requestChart(socket, ChartPage(page.series, page.load, page.startedAt, liveOnly = false, historyOnly = true,
                                sourceSymbol = page.sourceSymbol, native = page.native),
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
            values.distinct().filter { (symbol, frame) -> nativeFuturesProduct(symbol) == null && supportsRegularHistory(symbol, frame) }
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
        val bars = lock.withLock { regularDirty[key] } ?: regularCache.read(key, now())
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
        preloadTargets.value = series.distinct().filter { nativeFuturesProduct(it.first) == null }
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
        strictHistory: Boolean = false, actualContractId: Long? = null, expectedSocket: TradovateSocket? = null) {
        val owner = currentCoroutineContext().job
        val socket = checkNotNull(marketSocket) { "行情连接不可用" }
        val page = PreloadPage(load, historyOnly, strictHistory, series)
        var ids = emptyList<JsonPrimitive>()
        var retired = true
        try {
            // An acknowledgement arriving after a cancellation would leave a subscription this client never learns of.
            withContext(NonCancellable) {
                check(marketReady && !stopped && (expectedSocket == null || socket === expectedSocket)) { "行情尚未就绪" }
                val overflow = lock.withLock { earlyChartOverflow }
                val response = try {
                    requestMarketChart(socket, buildJsonObject {
                        if (actualContractId == null) put("symbol", series.first) else put("symbol", actualContractId)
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
                if (strictHistory) {
                    check(chartSubscriptionKey(response["historicalId"]) != null) { "已收盘 K 线历史通道缺失" }
                    check(response.str("mode").let { it == null || it == "RealTime" }) { "历史行情处于延迟模式" }
                }
                lock.withLock {
                    check(marketSocket === socket && marketReady) { "历史行情连接已变化" }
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
                if (revision != cacheRevision && (dirtyHistory.isNotEmpty() || regularDirty.isNotEmpty() || nativeDirty.isNotEmpty()))
                    scheduleCandleCacheSave()
            }
        }
    }

    private suspend fun saveCandleCache() {
        val native = lock.withLock { nativeDirty.toMap() }
        val (regular, pending, writers) = lock.withLock { Triple(regularDirty.toMap(), dirtyHistory.toMap(), regularCache to candleCache) }
        val (regularWriter, writer) = writers
        for ((key, complete) in native) {
            try {
                nativeData?.archive(complete.stream.key, complete.stream.calendar, complete.candles, complete.repairs)
                lock.withLock {
                    if (nativeDirty[key] === complete) {
                        nativeDirty.remove(key)
                        updateNativeRepairs()
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Confirmed rows remain bounded and dirty for the next save. */ }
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

    private suspend fun marketEvent(socket: TradovateSocket, frame: JsonObject) = lock.withLock {
        if (marketSocket !== socket) return@withLock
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
            val endOfHistory = chart.bool("eoh") == true
            if (page.historyOnly && page.historicalKey != null && subscription != page.historicalKey) return
            val live = page.strictHistory && chart.str("s") == "s"
            if (live && !endOfHistory) return
            val incoming = if (live) emptyList() else chartBars(chart, page.series, page.strictHistory)
            val historical = page.historyOnly || endOfHistory ||
                if (page.shared) chart.str("s") !in listOf("", "s") else subscription == page.historicalKey
            page.load.accept(incoming, historical, endOfHistory, live || incoming.size == chart.array("bars").size)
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
        val incoming = chartBars(chart, key, page.native != null)
        val endOfHistory = !page.liveOnly && !page.ended && chart.bool("eoh") == true
        val historical = page.historyOnly || endOfHistory ||
            if (channel.shared) chart.str("s") == "db" || (chart.str("s") !in listOf("", "s") && !page.ended) else channel.historical
        if (page.native != null && !page.historyOnly && incoming.size == chart.array("bars").size &&
            (!historical || page.native.liveOnly && chart.bool("eoh") == true)) acceptNativeCandles(page, incoming, historical)
        if (page.native?.liveOnly == true) return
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

    /** This live tail is populated only by the actual numerical-ID subscription attached to the current socket. */
    private fun acceptNativeCandles(page: ChartPage, incoming: List<Candle>, historical: Boolean) {
        val request = page.native ?: return
        val stream = nativeStreams.value[page.series] ?: return
        if (!page.verifiedLiveSource || stream.key.provenance != request.key.provenance ||
            stream.socket !== request.socket || marketSocket !== stream.socket) return
        val time = now()
        val valid = incoming.filter { bar -> bar.timeMs < stream.key.contract.lastTradeAt &&
            nativeSession(stream, bar)?.let { time >= it.opensAt } == true && (stream.key.frame.isDaily || bar.timeMs <= time) }
        if (valid.isEmpty()) return
        val state = nativePublication.value
        val before = state.live[page.series]?.takeIf {
            it.stream.socket === stream.socket && it.stream.key.provenance == stream.key.provenance
        }
        val confirmed = valid.filter { nativeBarClosed(stream, it, time) }
        if (confirmed.isNotEmpty()) {
            val through = maxOf(before?.archivedThrough ?: -1L, nativePublishedThrough(stream.key, state))
            val prior = before?.candles.orEmpty()
            val late = confirmed.mapNotNull { bar ->
                if (bar.timeMs > through) return@mapNotNull null
                val old = prior.getOrNull(lowerBound(prior, bar.timeMs))?.takeIf { it.timeMs == bar.timeMs }
                if (nativeCandleChange(old, bar, through, closed = true) == NativeCandleChange.NO_CHANGE) null else bar to old
            }
            if (late.isNotEmpty()) queueNativeArchive(stream, late.map { it.first }, late.associate { it.first.timeMs to it.second })
        }
        val live = NativeStreamBars(stream, mergeCandles(before?.candles.orEmpty(), valid, 512), before?.archivedThrough ?: -1)
        for (series in nativeChartIntents) {
            val root = nativeFuturesProduct(series.first) ?: continue
            if (nativeSourceFrame(series.second) == stream.key.frame && nativeRoute(root)?.status?.active == stream.key.contract.broker)
                nativeOpenStage(series, if (historical) "chart-stream-seeded" else "chart-first-live", valid.size)
        }
        nativePublication.value = state.copy(live = state.live + (page.series to archiveClosedNativeBars(live, time)))
    }

    private fun nativePublishedThrough(key: NativeRawSeries): Long = nativePublishedThrough(key, nativePublication.value)

    private fun nativePublishedFrom(key: NativeRawSeries): Long = nativePublication.value.views.asSequence()
        .filter { (series, _) -> nativeFuturesProduct(series.first) == key.contract.product.root && nativeSourceFrame(series.second) == key.frame }
        .mapNotNull { (_, view) -> view.raw.firstOrNull()?.timeMs }
        .minOrNull() ?: Long.MAX_VALUE

    private fun publishNativeHistoryChange(change: NativeRawRevision) {
        val root = change.series.contract.product.root
        val revision = nativeData?.revision(root) ?: return
        rawChartRevisions.update { journal -> journal + (root to (journal[root].orEmpty() + NativeRevision(revision, change)).takeLast(64)) }
        scope.launch {
            val visible = lock.withLock {
                if (stopped) return@withLock false
                val state = nativePublication.value
                val route = nativeRoute(root) ?: return@withLock false
                val basis = nativeBasis(root, route)
                val revised = state.views.mapValues { (series, view) ->
                    if (nativeFuturesProduct(series.first) != root ||
                        !view.basis.copy(historyRevision = basis.historyRevision).samePrices(basis)) return@mapValues view
                    val first = view.raw.firstOrNull()?.timeMs ?: return@mapValues view
                    val end = (view.raw.lastOrNull()?.timeMs ?: first) + series.second.millis
                    val affected = relevantRawChanges(series.first, series.second, view.basis.historyRevision, basis.historyRevision)
                        ?.map { it.bucketSpan(series.second) } ?: return@mapValues view
                    val overlapping = affected.filter { it.start < end && it.end > first }
                    if (overlapping.isEmpty()) view.copy(basis = basis)
                    else {
                        neededNativeRepairs[series] = CandleHistorySpan(maxOf(first, overlapping.minOf { it.start }),
                            overlapping.maxOf { it.end })
                        nativeViewRetry.remove(series)
                        view
                    }
                }
                nativePublication.value = state.copy(views = revised)
                publish()
                nativeChartIntents.any { nativeFuturesProduct(it.first) == root }
            }
            if (visible) refreshNativeViews()
        }
    }

    private fun nativePublishedThrough(key: NativeRawSeries, state: NativePublication): Long {
        val root = key.contract.product.root
        return state.views.asSequence()
            .filter { (series, _) -> nativeFuturesProduct(series.first) == root && nativeSourceFrame(series.second) == key.frame }
            .mapNotNull { (_, view) -> view.lastSourceBar }
            .maxOrNull() ?: -1L
    }

    /** Caller holds the broker lock. A quiet session can close without another tick. */
    private fun finalizeNativeBars() {
        val state = nativePublication.value
        val time = now()
        if (state.live.isNotEmpty()) nativePublication.value = state.copy(live = state.live.mapValues { (_, live) ->
            if (live.stream.socket === marketSocket) archiveClosedNativeBars(live, time) else live
        })
        if (nativeDirty.isNotEmpty()) scheduleCandleCacheSave()
    }

    private fun archiveClosedNativeBars(live: NativeStreamBars, time: Long): NativeStreamBars {
        val from = lowerBound(live.candles, live.archivedThrough + 1)
        val closed = live.candles.subList(from, live.candles.size).takeWhile { nativeBarClosed(live.stream, it, time) }
        if (closed.isEmpty()) return live
        queueNativeArchive(live.stream, closed)
        return live.copy(archivedThrough = closed.last().timeMs)
    }

    private fun nativeSession(stream: NativeStream, bar: Candle) = if (stream.key.frame.isDaily)
        stream.calendar.session(nativeUtcDate(bar.timeMs)) else stream.calendar.at(bar.timeMs)

    private fun nativeBarClosed(stream: NativeStream, bar: Candle, time: Long) = nativeSession(stream, bar)?.let { session ->
        val frame = stream.key.frame
        (if (frame.isDaily) session.closesAt else minOf(session.closesAt, bar.timeMs + frame.millis)) <= time
    } == true

    private fun queueNativeArchive(stream: NativeStream, bars: List<Candle>, repairs: Map<Long, Candle?> = emptyMap()) {
        val key = stream.key.provenance
        if (key !in nativeDirty && nativeDirty.size >= 128) {
            val oldest = nativeDirty.entries.firstOrNull { it.value.repairs.isEmpty() }?.key ?: return
            nativeDirty.remove(oldest)
        }
        val previous = nativeDirty[key]
        val merged = mergeCandles(previous?.candles.orEmpty(), bars, 1024)
        val expected = (repairs + previous?.repairs.orEmpty()).filterKeys { time ->
            merged.getOrNull(lowerBound(merged, time))?.timeMs == time
        }
        nativeDirty[key] = NativeArchive(stream, merged, expected)
        if (repairs.isNotEmpty()) updateNativeRepairs()
        cacheRevision++
        scheduleCandleCacheSave()
    }

    private fun updateNativeRepairs() {
        val pending = nativeDirty.values.filter { it.repairs.isNotEmpty() }
        nativeRepairsPending.value = pending.mapTo(mutableSetOf()) { it.stream.key.contract.product.root }
        pendingSourceRepairs.value = pending.mapTo(mutableSetOf()) { it.stream.key.contract.product.root to it.stream.key.frame }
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

    private fun chartBars(chart: JsonObject, series: Pair<String, Timeframe>, confirmed: Boolean): List<Candle> {
        val signedPrices = nativeFuturesRule(futuresProductCode(series.first))?.allowsNonPositiveHistory == true
        return chart.array("bars").mapNotNull { bar ->
            val stamp = bar.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null
            val time = if (confirmed && series.second.isDaily)
                runCatching { dailyBarDateStamp(chart, bar, stamp) }.getOrNull() ?: return@mapNotNull null else stamp
            val o = bar.priceValue("open") ?: return@mapNotNull null
            val h = bar.priceValue("high") ?: return@mapNotNull null
            val l = bar.priceValue("low") ?: return@mapNotNull null
            val c = bar.priceValue("close") ?: return@mapNotNull null
            if ((!signedPrices && l <= 0) || h < maxOf(o, c) || l > minOf(o, c)) return@mapNotNull null
            val volume = if (confirmed && series.second.isDaily) completedBarVolume(bar)
                else listOfNotNull(bar.long("upVolume"), bar.long("downVolume")).takeIf { it.isNotEmpty() }?.sum()?.takeIf { it >= 0 }
            Candle(time, o, h, l, c, volume)
        }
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
        val native = if (nativeConfig.value.mode == NativeFuturesMode.DISABLED) emptyList() else continuousRoutes.values.mapNotNull { route ->
            val alias = route.spec.futures?.productCode?.let(::nativeFuturesSymbol) ?: return@mapNotNull null
            val status = nativeStatus(alias) ?: return@mapNotNull null
            val spec = status.active?.let { contractSpecs[it.contractId] } ?: route.spec
            spec.copy(symbol = alias, category = "自建连续合约", isContinuous = true,
                tradeSymbol = status.active?.symbol, quoteSymbol = status.active?.symbol, tradeSymbolStatus = status.detail, nativeContinuous = status)
        }
        val cachedNative = nativePublication.value.previews.values.mapNotNull { cached ->
            val alias = cached.series.symbol
            if (nativeConfig.value.mode.name != cached.preview.mode || cached.series != nativeCacheSeries(alias, cached.series.frame))
                return@mapNotNull null
            val month = cached.contract
            Instrument(alias, alias, "自建连续合约", month.priceDecimals, month.tickSize,
                (month.tickSize * month.pointValue).toLong(), isContinuous = true, currency = month.currency,
                tradeSymbolStatus = "本机历史缓存 · 主力待核实", nativeContinuous = nativeStatus(alias))
        }
        mutableCatalog.value = BrokerCatalog((contractSpecs.values + continuousRoutes.values.map { it.spec } + native + cachedNative)
            .distinctBy { it.symbol }.sortedBy { it.symbol }, mappedAccounts)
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
    private suspend fun rest(method: String, path: String, body: JsonObject? = null,
        beforeWire: (suspend () -> Unit)? = null): JsonElement = requestSlots.withPermit {
        requestPace.withLock {
            lastRequestMs?.let { previous ->
                val elapsed = Clock.System.now().toEpochMilliseconds() - previous
                if (elapsed < 750) delay(750 - elapsed.coerceAtLeast(0))
            }
            lastRequestMs = Clock.System.now().toEpochMilliseconds()
        }
        beforeWire?.invoke()
        currentCoroutineContext()[NativeHistoryTrace]?.let { it.restRequests++ }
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
                try { validateContinuous(request, accountId) }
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
                    validateContinuous(request, accountId)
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
                request.sourceSymbol?.takeUnless { usesContinuousPriceMatching(it) || nativeFuturesProduct(it) != null }
                    ?.let { refreshContinuous(it) }
                val estimate = estimate(accountId, request)
                require(estimate.valid) { estimate.errors.joinToString("；") }
                val spec = instruments.first { it.symbol == request.symbol }
                request.nativePin?.let { pin ->
                    val fresh = rest("GET", "contract/find?name=${request.symbol.encodeURLParameter()}").jsonObject
                    require(fresh.long("id") == pin.actual.contractId && fresh.str("name") == pin.actual.symbol &&
                        fresh.long("contractMaturityId") == pin.actual.maturityId) { "券商合约身份已变化，请重新确认" }
                }
                val hasProtection = request.stopLoss != null || request.takeProfit != null
                val existingNet = lock.withLock { book.list("position").any { p -> p.long("accountId")?.toString() == accountId &&
                    contractSpecs[p.long("contractId")]?.symbol == request.symbol && (p.long("netPos") ?: 0) != 0L } }
                require(!hasProtection || !existingNet) { "已有净仓时不能再添加括号单，请先在官网核对保护关系" }
                val body = orderBody(accountId, requestId, request, spec)
                sendWrite(accountId, requestId, "place", null, if (hasProtection) "order/placeoso" else "order/placeorder", body,
                    nativeOrder = request.takeIf { it.nativePin != null })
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
        validateContinuous(request, accountId)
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

    private suspend fun sendWrite(account: String, requestId: String, kind: String, entity: Long?, route: String, body: JsonObject,
        nativeOrder: OrderRequest? = null): TradeResult {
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
            val response = rest("POST", route, body, beforeWire = nativeOrder?.let { order ->
                { lock.withLock { validateContinuous(order, account, sending = true) } }
            }).jsonObject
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
        } catch (rejected: NativeExecutionRejected) {
            lock.withLock { awaiting.remove(key); tradeFillTracker.rejectEntry(account.toLong(), wait.tag); publish() }
            TradeResult(false, safeMessage(rejected.message ?: "换月映射已失效"))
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
