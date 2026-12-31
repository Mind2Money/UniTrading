package com.unitrading.app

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
import kotlin.random.Random

interface SnapshotStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun keys(): List<String> = emptyList()
    fun sizeBytes(key: String): Long? = read(key)?.encodeToByteArray()?.size?.toLong()
    fun delete(key: String) { throw UnsupportedOperationException("This store does not support deletion") }
}

/** Desktop layouts can be replaced while old Compose effects are still disposing. */
internal interface ChartStoreProvider {
    fun chartStoreView(): SnapshotStore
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

class TradingRuntime(private val store: SnapshotStore, additionalPlugins: List<com.unitrading.broker.BrokerPlugin> = emptyList(), credentialStore: CredentialStore? = null, includeDemoBrokers: Boolean = false, chartCacheBars: Int = 10_000, chartCacheMaximum: Int = 50_000, automaticHistoryLimit: Int = Int.MAX_VALUE, replayStore: SnapshotStore = store, alertPlatform: AlertPlatform? = null,
    verifiedFillFeeItemsHost: String? = null) {
    internal val alerts by lazy {
        AlertController(store, alertPlatform, { ref -> drawingsForChart(ref.chart).findDrawing(ref.symbol, ref.id) })
    }
    val candleCacheSettings = CandleCacheSettings(store, chartCacheBars, chartCacheMaximum)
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
    internal val workspaceAccounts: WorkspaceAccounts by lazy { WorkspaceAccounts(store) }
    val chartLockedTime = MutableStateFlow<Long?>(null)
    val orderCapacity: OrderCapacityCache by lazy { OrderCapacityCache(store) }

    // A layout import replaces chart controllers together, never the broker registry, account or credentials.
    private inner class Workspace {
        val files = (store as? ChartStoreProvider)?.chartStoreView() ?: store
        val preferences by lazy { ChartPreferencesController(files) }
        val templates by lazy { ChartTemplateController(files) }
        val desktop by lazy { DesktopLayoutController(files) }
        val watch by lazy { MarketWatchPreferences(files) }
        val library by lazy { IndicatorLibrary(files) }
        val indicators by lazy { IndicatorController(files, library) }
        val drawingLibrary by lazy { com.unitrading.chart.drawing.DrawingLibrary(files) }
        val views by lazy { com.unitrading.chart.ChartViewMemory(files) }
        val global by lazy { com.unitrading.chart.drawing.DrawingLibrary(chartStore("drawing-sync-global")) }
        val drawings by lazy {
            com.unitrading.chart.drawing.ChartDrawings(drawingLibrary, drawingLibrary, layoutDrawings("main"), global)
        }
    }
    private var workspace = Workspace()
    internal val workspaceRevision = MutableStateFlow(0L)
    internal var desktopLayoutTarget: (() -> String?)? = null
    val chartPreferences get() = workspace.preferences
    val chartTemplates get() = workspace.templates
    val desktopLayout get() = workspace.desktop
    val marketWatch get() = workspace.watch
    internal val indicatorLibrary get() = workspace.library
    val indicators get() = workspace.indicators
    val drawingLibrary get() = workspace.drawingLibrary
    val chartViews get() = workspace.views
    internal val globalDrawings get() = workspace.global
    val drawings get() = workspace.drawings

    internal fun reloadChartWorkspace(restoreTheme: Boolean) {
        val next = Workspace()
        check(next.preferences.error.value == null) { "图表设置格式不兼容" }
        val colors = if (restoreTheme) ThemeController(store).also {
            check(it.error.value == null) { "主题格式不兼容" }
        }.settings.value else null
        workspace = next
        chartIndicatorControllers.clear()
        chartDrawingControllers.clear()
        layoutDrawingLibraries.clear()
        chartObjectLayers.clear()
        chartUndoControllers.clear()
        if (colors != null) theme.settings.value = colors
        workspaceRevision.value++
    }

    // Each chart has separate indicator settings and a separate drawing library, including when symbols match.
    private val chartIndicatorControllers = mutableMapOf<String, IndicatorController>()
    private val chartDrawingControllers = mutableMapOf<String, com.unitrading.chart.drawing.ChartDrawings>()
    private val layoutDrawingLibraries = mutableMapOf<String, com.unitrading.chart.drawing.DrawingLibrary>()
    private val chartObjectLayers = mutableMapOf<String, com.unitrading.chart.ChartObjectLayers>()
    private val chartUndoControllers = mutableMapOf<String, ChartUndoCoordinator>()
    internal fun communityDraft(owner:String,value:String?=null):String? {
        val key="social-draft-"+(communityShareKey(owner) ?: return null)
        if(value==null)return store.read(key)
        if(value.isEmpty())store.delete(key) else store.write(key,value)
        return null
    }

    internal fun orderFlowStore(): SnapshotStore = chartStore("order-flow-preferences")

    private fun chartStore(id: String): SnapshotStore {
        val files = workspace.files
        val safeId = id.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return object : SnapshotStore {
            private fun scoped(key: String) = "chart-$safeId-$key"
            override fun read(key: String) = files.read(scoped(key))
            override fun write(key: String, value: String) = files.write(scoped(key), value)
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
        chartObjectLayers.getOrPut(id) { com.unitrading.chart.ChartObjectLayers(if (id == "main") workspace.files else chartStore(id)) }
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
    internal val ticketPresets by lazy { RiskPresets(store) }
    internal val accountRisk by lazy { AccountRiskController(store) }
    internal val analyticsCache by lazy { AnalyticsTradeCache(store) }
    internal var replayHistoryArchive: ReplayHistoryArchive? = null
    internal val pineHistory by lazy { com.unitrading.chart.pine.PineHistoryArchive(replayStore) }
    internal val replayHistory by lazy { ReplayHistoryCache(replayStore, replayHistoryArchive) }
    internal val helpProgress by lazy { HelpProgress(store) }
    internal val replayRecords by lazy { ReplayRecords(store) }
    /** System notice (Android Live Update, iOS Live Activity) with the displayed account; the platform runs it with its presenter. */
    val livePnl: LivePnlController by lazy {
        LivePnlController(store, names = accountAliases.aliases, preferences = tradingPreferences.preferences)
    }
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
        chartCacheBars = chartCacheBars, cacheSize = { candleCacheSettings.size.value },
        rithmicCacheSize = { candleCacheSettings.sizeFor(CandleCacheProvider.RITHMIC).value },
        automaticHistoryLimit = automaticHistoryLimit,
        verifiedFillFeeItemsHost = verifiedFillFeeItemsHost, budgetSnapshots = store,
        copyExecutionReports = { accountRisk.copyPolicy.value != null })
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
                    related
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
