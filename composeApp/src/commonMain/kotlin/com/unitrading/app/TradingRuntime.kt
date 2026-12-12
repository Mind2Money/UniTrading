package com.unitrading.app

import com.unitrading.ui.MarketSeriesRepository
import com.unitrading.broker.BrokerRegistry
import com.unitrading.demo.DemoBroker
import com.unitrading.demo.DemoConfigs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlin.random.Random

interface SnapshotStore {
    fun read(key: String): String?
    fun tail(key: String, limit: Int): String? = read(key)?.takeLast(limit)
    val atomicConcurrentReads: Boolean get() = false
    fun write(key: String, value: String)
    fun keys(): List<String> = emptyList()
    fun sizeBytes(key: String): Long? = read(key)?.encodeToByteArray()?.size?.toLong()
    fun delete(key: String) { throw UnsupportedOperationException("This store does not support deletion") }
}

class MemorySnapshotStore : SnapshotStore {
    private val values = mutableMapOf<String, String>()
    override fun read(key: String): String? = values[key]
    override fun write(key: String, value: String) { values[key] = value }
    override fun keys(): List<String> = values.keys.toList()
    override fun delete(key: String) { values.remove(key) }
}

internal data class CandleResetRevision(val generation: Long = 0, val all: Map<CandleCacheProvider?, Long> = emptyMap(),
    val symbols: Map<Pair<CandleCacheProvider?, String>, Long> = emptyMap()) {
    fun forSymbol(symbol: String, provider: CandleCacheProvider? = null): Long = maxOf(all[null] ?: 0,
        all[provider] ?: 0, symbols[null to symbol] ?: 0, symbols[provider to symbol] ?: 0)
    fun next(selection: Set<String>?, provider: CandleCacheProvider? = null): CandleResetRevision {
        val next = generation + 1
        return if (selection == null) copy(generation = next, all = all + (provider to next))
        else copy(generation = next, symbols = symbols + selection.associate { (provider to it) to next })
    }
}

internal const val NATIVE_CHART_PAGING_DIAGNOSTICS = "native-chart-paging-diagnostics-v1"

class TradingRuntime(private val store: SnapshotStore, additionalPlugins: List<com.unitrading.broker.BrokerPlugin> = emptyList(), credentialStore: CredentialStore? = null, includeDemoBrokers: Boolean = false, chartCacheBars: Int = 10_000, chartCacheMaximum: Int = 50_000, automaticHistoryLimit: Int = Int.MAX_VALUE, replayStore: SnapshotStore = store) {
    val candleCacheSettings = CandleCacheSettings(store, chartCacheBars, chartCacheMaximum)
    private val chartPagingLogLock = Mutex()

    internal suspend fun recordNativeChartPaging(event: JsonObject) = withContext(NonCancellable) {
        chartPagingLogLock.withLock {
            withContext(Dispatchers.Default) {
                runCatching {
                    val previous = store.read(NATIVE_CHART_PAGING_DIAGNOSTICS)?.let { raw ->
                        runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull()
                    }.orEmpty()
                    store.write(NATIVE_CHART_PAGING_DIAGNOSTICS, JsonArray((previous + event).takeLast(256)).toString())
                }
            }
        }
        Unit
    }
    internal val chartSeries by lazy { MarketSeriesRepository() }
    internal var startupUpdateAttempted = false
    internal var startupUpdateWaiting = false
    internal val startupUpdateRelease = MutableStateFlow<AppRelease?>(null)
    val startupError = MutableStateFlow<String?>(null)
    val storageError = MutableStateFlow<String?>(null)
    val paused = MutableStateFlow(false)
    /** The active desktop screen supplies a snapshot for the save-before-exit flow. */
    val desktopWorkspaceCount = MutableStateFlow(0)
    var desktopWorkspaceSaver: (suspend () -> Boolean)? = null
    private val saveMutex = Mutex()
    val theme = ThemeController(store)
    val tradingPreferences: TradingPreferencesController by lazy { TradingPreferencesController(store) }
    /**
     * Interval favourites and custom intervals; read lazily so startup only touches the theme and demo snapshots, and in
     * the background the analytics cache it trims ([analyticsTrim]).
     */
    val chartPreferences: ChartPreferencesController by lazy { ChartPreferencesController(store) }
    internal val workspaceAccounts: WorkspaceAccounts by lazy { WorkspaceAccounts(store) }
    val chartTemplates: ChartTemplateController by lazy { ChartTemplateController(store) }
    /** A locked time cursor is shared between charts in this running workspace. */
    val chartLockedTime = MutableStateFlow<Long?>(null)
    /** Desktop panel sizes are independent of chart preferences and broker/account state. */
    val desktopLayout: DesktopLayoutController by lazy { DesktopLayoutController(store) }
    val marketWatch: MarketWatchPreferences by lazy { MarketWatchPreferences(store) }
    val orderCapacity: OrderCapacityCache by lazy { OrderCapacityCache(store) }
    /** Chart indicator stack; also read lazily, when the first chart asks for it. */
    val indicators: IndicatorController by lazy { IndicatorController(store, indicatorLibrary) }
    internal val indicatorLibrary by lazy { IndicatorLibrary(store) }
    /** Chart drawings of every symbol, read when the first chart opens. */
    val drawingLibrary: com.unitrading.chart.drawing.DrawingLibrary by lazy { com.unitrading.chart.drawing.DrawingLibrary(store) }
    /** How each series was last shown: bars across the plot, where the view stood, a price axis set by hand. */
    val chartViews: com.unitrading.chart.ChartViewMemory by lazy { com.unitrading.chart.ChartViewMemory(store) }
    /** The drawings of the main window's chart; every other chart window has a controller of its own on the same library. */
    val drawings: com.unitrading.chart.drawing.ChartDrawings by lazy {
        com.unitrading.chart.drawing.ChartDrawings(drawingLibrary, drawingLibrary, layoutDrawings("main"), globalDrawings)
    }
    // Each chart has separate indicator settings and a separate drawing library, including when symbols match.
    private val chartIndicatorControllers = mutableMapOf<String, IndicatorController>()
    private val chartDrawingControllers = mutableMapOf<String, com.unitrading.chart.drawing.ChartDrawings>()
    private val layoutDrawingLibraries = mutableMapOf<String, com.unitrading.chart.drawing.DrawingLibrary>()
    internal val globalDrawings by lazy { com.unitrading.chart.drawing.DrawingLibrary(chartStore("drawing-sync-global")) }
    private val chartObjectLayers = mutableMapOf<String, com.unitrading.chart.ChartObjectLayers>()
    private val chartUndoControllers = mutableMapOf<String, ChartUndoCoordinator>()
    private fun chartStore(id: String): SnapshotStore {
        val safeId = id.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return object : SnapshotStore {
            private fun scoped(key: String) = "chart-$safeId-$key"
            override fun read(key: String) = store.read(scoped(key))
            override fun write(key: String, value: String) = store.write(scoped(key), value)
        }
    }
    private fun chartWorkspace(id: String): String = if (id == "main" || id.startsWith("split")) "main" else id.substringBefore('s')
    private fun drawingEpoch(workspace: String) = chartPreferences.preferences.value.drawingLayoutEpochs[workspace] ?: 0L
    private fun layoutDrawings(workspace: String): com.unitrading.chart.drawing.DrawingLibrary {
        val key = "$workspace-${drawingEpoch(workspace)}"
        return layoutDrawingLibraries.getOrPut(key) {
            com.unitrading.chart.drawing.DrawingLibrary(chartStore("drawing-sync-layout-$key"))
        }
    }
    private fun drawingChartStore(id: String): SnapshotStore {
        val epoch = drawingEpoch(chartWorkspace(id))
        return chartStore(if (epoch == 0L) id else "drawing-chart-$id-$epoch")
    }
    /** Reuse of a tab id must not give a new layout the drawings or undo history of the closed layout. */
    suspend fun prepareNewDrawingLayout(workspace: String): Boolean {
        val ids = chartDrawingControllers.keys.filter { chartWorkspace(it) == workspace }
        if (!ids.all { chartDrawingControllers[it]?.flush() != false }) return false
        if (!chartPreferences.advanceDrawingLayoutEpoch(workspace)) return false
        ids.forEach { chartDrawingControllers.remove(it); chartUndoControllers.remove(it) }
        return true
    }
    fun indicatorsForChart(id: String): IndicatorController = if (id == "main") indicators else
        chartIndicatorControllers.getOrPut(id) { IndicatorController(chartStore(id), indicatorLibrary) }
    internal fun objectLayersForChart(id: String): com.unitrading.chart.ChartObjectLayers =
        chartObjectLayers.getOrPut(id) { com.unitrading.chart.ChartObjectLayers(if (id == "main") store else chartStore(id)) }
    fun drawingsForChart(id: String): com.unitrading.chart.drawing.ChartDrawings = if (id == "main") drawings else
        chartDrawingControllers.getOrPut(id) {
            com.unitrading.chart.drawing.ChartDrawings(com.unitrading.chart.drawing.DrawingLibrary(drawingChartStore(id)), drawingLibrary,
                layoutDrawings(chartWorkspace(id)), globalDrawings)
        }
    internal fun undoForChart(id: String, scope: kotlinx.coroutines.CoroutineScope): ChartUndoCoordinator =
        chartUndoControllers.getOrPut(id) { ChartUndoCoordinator(indicatorsForChart(id), drawingsForChart(id), objectLayersForChart(id), scope) }.also { it.scope = scope }
    suspend fun flushChartDrawings(): Boolean {
        if (!drawings.flush()) return false
        return chartDrawingControllers.values.all { it.flush() }
    }
    /** Names the user gave logins and accounts on this device. */
    val accountAliases: AccountAliasesController by lazy { AccountAliasesController(store) }
    internal val accountRisk by lazy { AccountRiskController(store) }
    internal val analyticsCache by lazy { AnalyticsTradeCache(store) }
    internal var replayHistoryArchive: ReplayHistoryArchive? = null
    internal val replayHistory by lazy { ReplayHistoryCache(replayStore, replayHistoryArchive) }
    internal val replayRecords by lazy { ReplayRecords(store) }
    /** System notice (Android Live Update, iOS Live Activity) with the displayed account; the platform runs it with its presenter. */
    val livePnl: LivePnlController by lazy { LivePnlController(store, names = accountAliases.aliases) }
    val brokers: List<DemoBroker> = (if (includeDemoBrokers) DemoConfigs.all else emptyList()).map { config ->
        try {
            DemoBroker(config, store.read(config.id))
        } catch (error: Exception) {
            startupError.value = "无法恢复 ${config.id}：${error.message}。原文件尚未覆盖。"
            DemoBroker(config, seedTrades = false)
        }
    }
    val registry = BrokerRegistry(brokers + additionalPlugins)
    val savedLogins = SavedTradovateAccounts(registry, credentialStore, candleCacheStore = candleCacheSettings.cacheStore,
        chartCacheBars = chartCacheBars, cacheSize = { candleCacheSettings.size.value }, automaticHistoryLimit = automaticHistoryLimit)
    private val candleReset = Mutex()
    internal val candleResetRevision = MutableStateFlow(CandleResetRevision())

    /** An older page started before clearing cannot save its result after the reset. */
    internal suspend fun saveChartHistoryIfCurrent(symbol: String, revision: Long, provider: CandleCacheProvider? = null, save: suspend () -> Unit) = candleReset.withLock {
        if (candleResetRevision.value.forSymbol(symbol, provider) == revision) save()
    }

    /** Clear both persisted history and every connected chart, without touching account state. */
    suspend fun clearCandleCache(selection: Set<String>?, provider: CandleCacheProvider? = null, activeBrokerId: String? = null): Boolean = candleReset.withLock {
        withContext(NonCancellable) {
            savedLogins.withStableConnections {
                val plugins = registry.plugins.filter { provider == null || candleCacheProviderForBroker(it.descriptor.id) == provider }
                    .sortedBy { if (it.descriptor.id == activeBrokerId) 0 else 1 }
                val effective = selection?.let { requested ->
                    var related = requested
                    do {
                        val before = related
                        for (plugin in plugins) related = plugin.relatedChartSymbols(related)
                    } while (related != before)
                    candleCacheSettings.cacheStore.relatedNativeCacheSymbols(related)
                }
                if (!candleCacheSettings.clear(effective, provider)) return@withStableConnections false
                candleResetRevision.value = candleResetRevision.value.next(effective, provider)
                var failed = false
                plugins.forEach { plugin ->
                    try { plugin.clearChartHistory(effective) }
                    catch (_: Exception) { failed = true }
                }
                if (failed) candleCacheSettings.error.value = "缓存已删除，但部分图表未能刷新，请重试或重新登录。"
                !failed
            }
        }
    }
    suspend fun clearNativeContinuousCache(selection: Set<String>?): Boolean = candleReset.withLock {
        withContext(NonCancellable) {
            savedLogins.withStableConnections {
                if (!candleCacheSettings.clearContinuous(selection)) return@withStableConnections false
                candleResetRevision.value = candleResetRevision.value.next(selection, CandleCacheProvider.TRADOVATE)
                registry.plugins.filter { candleCacheProviderForBroker(it.descriptor.id) == CandleCacheProvider.TRADOVATE }
                    .forEach { it.clearNativeContinuousCache(selection) }
                true
            }
        }
    }

    /**
     * Trims the trades cached for the analytics page as the runtime is created, in the background, whatever the start
     * shows next: the license screen, the login page or a login that never updates the cache. Declared last, so the file
     * is read after the reads above.
     */
    internal val analyticsTrim = analyticsCache.pruneInBackground()

    suspend fun run() {
        if (brokers.isEmpty()) return
        var ticks = 0
        while (true) {
            delay(1_000)
            if (startupError.value == null && !paused.value) {
                brokers.forEach { it.advance(15) }
                if (++ticks % 5 == 0) save()
            }
        }
    }

    suspend fun save(): Boolean = saveMutex.withLock {
        if (startupError.value != null) return@withLock false
        val snapshots = brokers.associate { it.descriptor.id to it.exportState() }
        try {
            withContext(Dispatchers.Default) { snapshots.forEach { (key, value) -> store.write(key, value) } }
            storageError.value = null
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            storageError.value = "操作已生效，但未能保存：${error.message}。请重试保存后再退出。"
            paused.value = true
            false
        }
    }

    suspend fun resetAll() {
        brokers.forEach { it.reset() }
        startupError.value = null
        storageError.value = null
        paused.value = false
        save()
    }
}

fun requestId(): String = Random.nextLong().toULong().toString(16) + Random.nextLong().toULong().toString(16)
