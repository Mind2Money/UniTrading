package com.unitrading.ui

import com.unitrading.tradovate.ApiSource
import com.unitrading.tradovate.observedHistory
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.unitrading.app.UiFontSize
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.chartSessionCandles
import com.unitrading.chart.chartSessionSource
import com.unitrading.chart.regularSourcePeriod
import com.unitrading.chart.regularTradingWeeks
import com.unitrading.chart.isRegularWarmTime
import com.unitrading.chart.isRithmicChartSource
import com.unitrading.chart.ChartLayerState
import com.unitrading.chart.ChartTabAxis
import com.unitrading.chart.ChartToggle
import com.unitrading.chart.ChartToolbar
import com.unitrading.chart.ChartStyleMenu
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartAlertActions
import com.unitrading.chart.ChartPineState
import com.unitrading.chart.PineMarketSnapshots
import com.unitrading.chart.LocalChartPineState
import com.unitrading.chart.ChartPaneSynchronization
import com.unitrading.chart.ChartSyncWorkspace
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.MarketStopPreview
import com.unitrading.chart.IntervalOptions
import com.unitrading.chart.LineAction
import com.unitrading.chart.RangeDiagnosticDialog
import com.unitrading.chart.RangeDiagnosticTarget
import com.unitrading.chart.RangeIntervalOptions
import com.unitrading.chart.TradingChart
import com.unitrading.chart.indicatorTitle
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PineSessionFeed
import com.unitrading.chart.pine.pineSessionFeed
import com.unitrading.tradovate.TradovateLogin
import com.unitrading.rithmic.RithmicBroker
import com.unitrading.tradovate.TradovateBroker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock

/** Orders, edits, cancels and history work on Paper Trading; closing a position is unverified live, and conformance is pending. */
private const val RITHMIC_LOGIN_ENABLED = true

/** The session scheduler follows the local clock; injected clocks make session transitions testable. */
internal val LocalToggleFloatingUnit = staticCompositionLocalOf<(() -> Unit)?> { null }

internal val LocalChartSessionClock = staticCompositionLocalOf<() -> Long> {
    { Clock.System.now().toEpochMilliseconds() }
}

/** Compare snapshots by identity: quote-only revisions retain the same immutable candle list. */
internal class CandleSnapshotKey(private val candles: List<Candle>) {
    override fun equals(other: Any?) = other is CandleSnapshotKey && candles === other.candles
    override fun hashCode() = 0
}
private class SessionResult(val candles: List<Candle>, val notice: String?)
private data class TabHistoryKey(val symbol: String, val timeframe: Timeframe, val regular: Boolean, val revision: Long)

private class OpenChartData(val pine: ChartPineState) {
    var history: Pair<TabHistoryKey, DesktopOlderHistory>? = null
    val axis = ChartTabAxis()

    fun release() {
        pine.clear()
        history?.second?.dispose()
        history = null
    }
}

@Composable
internal fun pineCrossHistory(plugin: BrokerPlugin, feed: PineSessionFeed, frame: Timeframe, revision: Long): List<Candle> =
    displayedChartHistory(plugin, feed.symbol, frame, feed.regular, revision).candles

@Composable
private fun displayedChartHistory(feed: BrokerPlugin, symbol: String, timeframe: Timeframe, regular: Boolean, revision: Long): SessionResult {
    if (regular && feed is RegularChartHistory && supportsRegularHistory(symbol, timeframe.regularSourcePeriod())) {
        return key(feed, symbol, timeframe) {
            val series = symbol to timeframe.regularSourcePeriod()
            val updates = remember { feed.regularHistory.map { it[series].orEmpty() }.distinctUntilChanged { a, b -> a === b } }
            val bars by updates.collectAsState(feed.regularHistory.value[series].orEmpty())
            val display = if (timeframe == Timeframe.W1) remember(bars) { regularTradingWeeks(symbol, bars) } else bars
            SessionResult(display, if (display.isEmpty()) "正在读取常规时段历史 K 线。" else null)
        }
    }
    val source = chartSessionSource(symbol, timeframe, regular)
    val raw = remember(feed, symbol, source, revision) { feed.history(symbol, source) }
    if (!regular) return SessionResult(raw, null)
    return key(feed, symbol, timeframe) {
        val result by produceState(SessionResult(emptyList(), null), CandleSnapshotKey(raw)) {
            val (bars, notice) = withContext(Dispatchers.Default) {
                chartSessionCandles(raw, symbol, timeframe, true) { coroutineContext.ensureActive() }
            }
            value = SessionResult(bars, notice)
        }
        result
    }
}

@Composable
fun UniTradingApp(store: SnapshotStore, login: TradovateLogin? = null) {
    val runtime = remember(store) { TradingRuntime(store) }
    TradingScreen(runtime, login)
}

@Composable
fun TradingScreen(runtime: TradingRuntime, login: TradovateLogin? = null, soundPlayer: TradeSoundPlayer? = null, updates: AppUpdates? = null) {
    val player = soundPlayer ?: rememberTradeSoundPlayer()
    LaunchedEffect(runtime, player) {
        runtime.alerts.run(runtime.registry, player) { runtime.tradingPreferences.preferences.value.language.render(it) }
    }
    LaunchedEffect(runtime, player) {
        val enabled = runtime.tradingPreferences.preferences.map { it.tradeSounds }.stateIn(this)
        TradeSoundController(player, enabled = enabled, settings = runtime.tradingPreferences).run(runtime.registry)
    }
    // Automatic flattens that ended unconfirmed or were cut off, each kept until it is dismissed, whichever page shows
    // meanwhile. The controller keeps them, so a screen built again (Android recreates it for dark mode, font size or
    // language) still shows the unread ones.
    val unreadFailures by runtime.accountRisk.unreadFailures.collectAsState()
    LaunchedEffect(runtime) { runtime.accountRisk.monitor(runtime.registry) }
    val theme by runtime.theme.settings.collectAsState()
    val aliases by runtime.accountAliases.aliases.collectAsState()
    val candleResetRevision by runtime.candleResetRevision.collectAsState()
    val workspaceRevision by runtime.workspaceRevision.collectAsState()
    val indicatorLibrarySettings by key(workspaceRevision) { runtime.indicatorLibrary.settings.collectAsState() }
    val pineLibraries = indicatorLibrarySettings.pineLibraries
    /** The notice of [failure]. One shows at a time, so they share an id, below zero where no other notice has one. */
    fun failureNotice(failure: FlattenFailure) = TradingNotice(-1, aliases.account(failure.login, failure.account) +
        (if (failure.manual) " 平仓被中断，结果待核对" else if (failure.interrupted) " 自动平仓被中断，结果待核对" else " 自动平仓未完成") + "，请检查券商持仓和挂单。" +
        (if (failure.login.startsWith("tradovate-")) "\n$PROTECTION_WARNING" else ""), NoticeTone.ATTENTION, persistent = true)
    val display by runtime.tradingPreferences.preferences.collectAsState()
    val displayScope = rememberCoroutineScope()
    val toggleFloatingUnit: () -> Unit = remember(runtime, displayScope) {
        { displayScope.launch { runtime.tradingPreferences.toggleFloatingUnit() }; Unit }
    }
    val desktopFont = if (LocalChartPlatform.current == ChartPlatform.DESKTOP) display.fontSize else UiFontSize.STANDARD
    val desktopUi = if (desktopReview) runtime.tradingPreferences.desktopAppearance.collectAsState().value
        else LocalDesktopUi.current
    val floatingTickets = if (desktopReview) remember { mutableStateMapOf<Any, TicketBounds>() } else null
    CompositionLocalProvider(LocalTicketObstacles provides floatingTickets,
        LocalDesktopUi provides desktopUi, LocalDensity provides scaledDensity(desktopFont),
        LocalAxisPreferences provides runtime.chartPreferences,
        LocalAccountAliases provides aliases, LocalLanguage provides display.language, LocalSpreadDisplay provides display.spreadDisplay,
        LocalFloatingUnit provides display.floatingUnit, LocalToggleFloatingUnit provides toggleFloatingUnit) {
    TradingTheme(theme) {
        // The account toolbar can leave composition when the IME opens or the layout changes.
        // Keep the editor here so it survives that transition on both mobile platforms.
        LocalCommunity.current?.let { actions -> actions.aliasRequest?.let { AliasManager(actions, it) } }
        var renaming by remember { mutableStateOf<AliasEdit?>(null) }
        renaming?.let { AliasDialog(it) { renaming = null } }
        var busy by remember { mutableStateOf(false) }
        if (updates != null) StartupUpdatePrompt(runtime, updates, busy)
        val colors = TradingColors
        val registry = runtime.registry
        val plugins by registry.state.collectAsState()
        var brokerId by rememberSaveable { mutableStateOf(plugins.firstOrNull()?.descriptor?.id ?: "") }
        val loginScope = rememberCoroutineScope()
        val restoredBrokerId by runtime.savedLogins.restoredBrokerId.collectAsState()
        val loginMessage by runtime.savedLogins.message.collectAsState()
        var manuallySelected by remember { mutableStateOf(false) }
        LaunchedEffect(runtime) { runtime.savedLogins.restore() }
        LaunchedEffect(restoredBrokerId) { if (!manuallySelected) restoredBrokerId?.let { brokerId = it } }
        // A picker selection carries the login and child together. Persisting the choice can take
        // longer than a recomposition, so never initialise the new ticket from the old saved child.
        var requestedChild by remember { mutableStateOf<Pair<BrokerPlugin, String>?>(null) }
        fun selectBroker(id: String) {
            requestedChild = null
            manuallySelected = true
            brokerId = id
            loginScope.launch { runtime.savedLogins.select(id) }
        }
        var showTheme by remember { mutableStateOf(false) }
        if (showTheme) ThemeSettingsDialog(runtime.theme) { showTheme = false }
        var alertEntry by remember { mutableStateOf<AlertEntry?>(null) }
        // Display only. Keep the alert controller, rule evaluation and delivery running.
        var showIndicators by remember { mutableStateOf(false) }
        var showConnection by remember { mutableStateOf(false) }
        if (showConnection) TradovateConnectionDialog(runtime, login, ::selectBroker, { showConnection = false })
        var showRithmicConnection by remember { mutableStateOf(false) }
        if (showRithmicConnection) RithmicConnectionDialog(runtime, ::selectBroker, { showRithmicConnection = false })
        val connectRithmic: (() -> Unit)? = if (RITHMIC_LOGIN_ENABLED) ({ showRithmicConnection = true }) else null
        var showHyperpropConnection by remember { mutableStateOf(false) }
        var showHyperpropSource by remember { mutableStateOf(false) }
        var hyperpropSourceError by remember { mutableStateOf<String?>(null) }
        var bindingHyperpropSource by remember { mutableStateOf(false) }
        var pendingHyperpropAccount by remember { mutableStateOf<String?>(null) }
        if (showHyperpropConnection) HyperpropConnectionDialog(runtime) { showHyperpropConnection = false }
        if (showHyperpropSource) HyperpropSourceDialog(hyperpropSources(plugins), hyperpropSourceError, bindingHyperpropSource,
            onDismiss = { showHyperpropSource = false; hyperpropSourceError = null; pendingHyperpropAccount = null }, onSelected = { source, sourceAccountId ->
                bindingHyperpropSource = true
                loginScope.launch {
                    try {
                        pendingHyperpropAccount?.let { runtime.savedLogins.select(HYPERPROP_BROKER_ID, it) }
                        bindHyperpropSource(registry, source, sourceAccountId)
                        showHyperpropSource = false; hyperpropSourceError = null
                        pendingHyperpropAccount = null
                        selectBroker(HYPERPROP_BROKER_ID)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { hyperpropSourceError = error.message ?: "选择行情来源失败" }
                    finally { bindingHyperpropSource = false }
                }
            })
        fun selectWithSource(id: String) {
            if (id == HYPERPROP_BROKER_ID) { pendingHyperpropAccount = null; hyperpropSourceError = null; showHyperpropSource = true }
            else selectBroker(id)
        }
        val plugin = plugins.firstOrNull { it.descriptor.id == brokerId } ?: plugins.firstOrNull()
        // The pages in front of the trading screen have no notices of their own: an unread failure shows over them.
        val failureOverlay: @Composable BoxScope.() -> Unit = {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val centered = LocalChartPlatform.current == ChartPlatform.DESKTOP || minOf(maxWidth, maxHeight) >= 600.dp
                unreadFailures.firstOrNull()?.let { failure ->
                    FloatingNoticeCard(failureNotice(failure), "trade-notice", { runtime.accountRisk.acknowledge(failure) },
                        Modifier.align(if (centered) Alignment.Center else Alignment.TopCenter).safeDrawingPadding()
                            .padding(start = 12.dp, end = 12.dp, top = if (centered) 0.dp else 56.dp).widthIn(max = 420.dp), title = "操作提示")
                }
            }
        }
        if (plugin == null) {
            Box(Modifier.fillMaxSize()) {
                LoginWelcome(runtime, { showConnection = true }, { showTheme = true }, onLoginRithmic = connectRithmic)
                failureOverlay()
            }
            return@TradingTheme
        }
        // A saved login comes back at the next start and the broker would not return its older trades again, so they stay
        // cached; a login that is not saved (Rithmic without "remember") does not come back by itself, so they are deleted.
        fun disconnectCurrent() {
            val id = plugin.descriptor.id
            val saved = runtime.savedLogins.saved(id)
            registry.unregister(id)
            // Unregistered first, so the screen's collector writes nothing more for it after the deletion.
            if (!saved) loginScope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { runtime.analyticsCache.clear(id) } }
            selectBroker(registry.plugins.firstOrNull()?.descriptor?.id ?: "")
        }
        val catalog by key(plugin) { plugin.catalog.collectAsState() }
        if (catalog.accounts.isEmpty() || catalog.instruments.isEmpty()) {
            val feed by key(plugin) { plugin.market.collectAsState() }
            val emptyScope = rememberCoroutineScope()
            var query by remember(plugin) { mutableStateOf("MES") }
            var searchError by remember(plugin) { mutableStateOf<String?>(null) }
            Surface(Modifier.fillMaxSize(), color = colors.Shell) {
                Column(Modifier.safeDrawingPadding()) {
                    PageTopBar(aliases.login(plugin.descriptor), feed.statusMessage, actions = {
                        EnvironmentBadge(plugin.descriptor.environment)
                        ActionIcon(AppIcons.Palette, "外观与主题", "open-theme") { showTheme = true }
                    })
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).widthIn(max = 560.dp).padding(top = 8.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("账户和合约由交易商提供。列表为空时，应用不会用本地数据填充。", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium, color = colors.Muted)
                        BrokerAccountChooser(registry, plugin, "", ::selectWithSource, {})
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(query, { query = it }, Modifier.weight(1f), label = { Text("搜索服务器合约，如 MES") }, singleLine = true)
                            Button({ emptyScope.launch { try { plugin.searchInstruments(query) } catch (_: Exception) { searchError = "合约搜索失败，请检查连接和权限" } } }, enabled = feed.connected, colors = brandButtonColors()) { Text("查询合约") }
                        }
                        searchError?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
                        ListSubheader("连接")
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ showConnection = true }, Modifier.fillMaxWidth()) { Text("连接 / 重新登录 Tradovate") }
                            connectRithmic?.let { OutlinedButton(it, Modifier.fillMaxWidth()) { Text("连接 / 重新登录 Rithmic") } }
                            TextButton({ disconnectCurrent() }, Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("断开连接") }
                            SavedLoginControls(runtime) { selectBroker(registry.plugins.firstOrNull()?.descriptor?.id ?: "") }
                        }
                    }
                }
                Box(Modifier.fillMaxSize(), content = failureOverlay)
            }
            return@TradingTheme
        }
        var chosenAccountId by remember(plugin) {
            mutableStateOf(requestedChild?.takeIf { it.first === plugin }?.second
                ?: runtime.savedLogins.selectedAccount(plugin.descriptor.id) ?: catalog.accounts.first().id)
        }
        if (requestedChild != null) SideEffect { requestedChild = null }
        // Detached workspaces may select a different subaccount without replacing the main window's selection.
        // The chart slots below are rebuilt from disk on a workspace reload. Start with the root slot,
        // then activate the restored selection so it cannot inherit the previous root's instrument.
        var activeChart by remember(plugin, workspaceRevision) { mutableStateOf(MAIN_CHART) }
        val supportsDetachedAccounts = LocalChartPlatform.current == ChartPlatform.DESKTOP && LocalPanelWindowHost.current != null
        val mainAccountId = chosenAccountId.takeIf { id -> catalog.accounts.any { it.id == id } } ?: catalog.accounts.first().id
        val detachedAccounts = remember(plugin, supportsDetachedAccounts) { mutableStateMapOf<String, String>().apply {
            if (supportsDetachedAccounts) {
                val saved = runtime.workspaceAccounts.selections.value[plugin.descriptor.id].orEmpty()
                runtime.chartPreferences.preferences.value.detachedWorkspaces.forEach { put(it, saved[it] ?: mainAccountId) }
            }
        } }
        val unresolvedDetachedAccounts = remember(plugin, supportsDetachedAccounts) { mutableStateMapOf<String, Boolean>().apply {
            if (supportsDetachedAccounts && !runtime.workspaceAccounts.readable)
                runtime.chartPreferences.preferences.value.detachedWorkspaces.forEach { put(it, true) }
        } }
        val activeAccountWorkspace = if (activeChart == MAIN_CHART || activeChart.startsWith("split")) MAIN_CHART else activeChart.substringBefore("s")
        val accountId = detachedAccounts[activeAccountWorkspace]?.takeIf { id -> catalog.accounts.any { it.id == id } } ?: mainAccountId
        val localDemo = plugin.descriptor.environment == BrokerEnvironment.LOCAL_DEMO
        val mainSession = remember(plugin, mainAccountId) { runtime.accountRisk.guard(plugin, plugin.openSession(mainAccountId)) }
        val session = remember(plugin, accountId, mainSession) {
            if (accountId == mainAccountId) mainSession else runtime.accountRisk.guard(plugin, plugin.openSession(accountId))
        }
        DisposableEffect(plugin, session) {
            runtime.livePnl.track(plugin, session)
            onDispose { runtime.livePnl.untrack(session) }
        }
        val account by key(session) { session.state.collectAsState() }
        val mainAccount by key(mainSession) { mainSession.state.collectAsState() }
        // What this device cached of the account's closed trades; the local demo keeps its whole history itself.
        val cachedByAccount = if (localDemo) emptyMap() else {
            val cached by runtime.analyticsCache.rows.collectAsState()
            // The only writer of the cache. A login that was just disconnected or forgotten is not written back.
            LaunchedEffect(session) {
                session.state.map { it.trades }.distinctUntilChanged().collect { trades ->
                    if (registry.plugins.any { it === plugin }) runtime.analyticsCache.update(plugin.descriptor.id, accountId, trades)
                }
            }
            LaunchedEffect(mainSession, session) {
                if (mainSession !== session) mainSession.state.map { it.trades }.distinctUntilChanged().collect { trades ->
                    if (registry.plugins.any { it === plugin }) runtime.analyticsCache.update(plugin.descriptor.id, mainAccountId, trades)
                }
            }
            cached[plugin.descriptor.id].orEmpty()
        }
        val cachedTrades = cachedByAccount[accountId].orEmpty()
        val mainCachedTrades = cachedByAccount[mainAccountId].orEmpty()
        val analyticsTrades = remember(cachedTrades, account.trades) { mergeAnalyticsTrades(cachedTrades, account.trades) }
        val mainAnalyticsTrades = remember(mainCachedTrades, mainAccount.trades) { mergeAnalyticsTrades(mainCachedTrades, mainAccount.trades) }
        val loginName = aliases.login(plugin.descriptor)
        val accountName = aliases.account(plugin.descriptor.id, session.account)
        val market by key(plugin) { plugin.market.collectAsState() }
        val riskRules by runtime.accountRisk.rules.collectAsState()
        val riskRule = riskRules[plugin.descriptor.id]?.get(accountId)
        val savedBrackets = riskRule?.brackets ?: AccountBrackets()
        val paused by runtime.paused.collectAsState()
        val startupError by runtime.startupError.collectAsState()
        val storageError by runtime.storageError.collectAsState()
        val workspaceAccountError = if (supportsDetachedAccounts) {
            val value by runtime.workspaceAccounts.error.collectAsState()
            value
        } else null
        val accountKey = "$brokerId/$accountId/${plugin.hashCode()}"
        // Keep the active broker, account and outstanding transaction notices across a layout import.
        var notice by remember { mutableStateOf<TradingNotice?>(null) }
        var nextNoticeId by remember { mutableLongStateOf(0) }
        val closeHistory = remember(session, accountKey) { mutableStateListOf<ReviewActivity>() }
        val reviewDesktop = desktopReview
        // Follow only the visible receipt on its original session, using local broker state.
        notice?.let { current ->
            current.receipt?.takeIf { it.account == accountId }?.let { receipt ->
                LaunchedEffect(session, current.id, account) {
                    val cancelled = when (val broker = plugin) {
                        is TradovateBroker -> broker.orderCancellationConfirmed(accountId, receipt.request.symbol, receipt.id)
                        is RithmicBroker -> broker.orderCancellationConfirmed(accountId, receipt.request.symbol, receipt.id)
                        else -> false
                    }
                    val stage = receipt.stage(account, cancelled)
                    if (notice?.id == current.id && stage != current.stage) notice = current.copy(stage = stage)
                }
            }
        }
        var closingNotice by remember(session) { mutableStateOf<PendingCloseNotice?>(null) }
        // A missing HTTP receipt may be followed by a definitive order/position update.
        // Read only the original session. A later notice must never be dismissed by this one.
        closingNotice?.takeIf { it.id == notice?.id && plugin is TradovateBroker }?.let { pending ->
            val tdv = plugin as TradovateBroker
            val unresolved by tdv.tradeResultUnknown.collectAsState()
            fun status() = pending.status(session.state.value, tdv.market.value, tdv.tradeResultUnknown.value,
                tdv.catalog.value.accounts.any { it.id == pending.accountId && !it.readOnly })
            val phase = pending.status(account, market, unresolved, catalog.accounts.any { it.id == pending.accountId && !it.readOnly })
            val remaining = if (reviewDesktop && phase == CloseNoticePhase.ORDERS) pending.remainingOrders(account) else null
            val remainingMessage = if (remaining == null) "当前已空仓，仍有挂单。请核对止损止盈单。"
                else reviewText("当前已空仓，仍有 $remaining 笔挂单。请核对止损止盈单。",
                    "Flat with $remaining working orders. Check stops and targets.")
            LaunchedEffect(pending, phase, remaining) {
                if (phase == CloseNoticePhase.CLEAR) delay(500)
                if (notice?.id == pending.id && status() == phase) {
                    val message = when (phase) {
                        CloseNoticePhase.UNKNOWN -> pending.original
                        CloseNoticePhase.ORDERS -> pending.prefix + remainingMessage
                        CloseNoticePhase.PAUSED -> pending.prefix + "当前已空仓，交易状态仍待核对。请勿重复下单。"
                        CloseNoticePhase.CLEAR -> pending.prefix + "已核对，当前无持仓和挂单。"
                    }
                    val attention = phase != CloseNoticePhase.CLEAR
                    notice = TradingNotice(pending.id, message, if (attention) NoticeTone.ATTENTION else NoticeTone.INFO, persistent = attention, closePhase = phase)
                    if (reviewDesktop) {
                        closeHistory.add(ReviewActivity(Clock.System.now().toEpochMilliseconds(), message, phase))
                        if (closeHistory.size > 120) closeHistory.removeAt(0)
                    }
                    if (!attention) closingNotice = null
                }
            }
        }
        // Applying a layout replaces the workspace, not the feed. Publish the next
        // demand directly, keeping shared bars and quote subscriptions alive.
        val chartFeed = plugin.chartFeed
        DisposableEffect(runtime, chartFeed) {
            onDispose {
                chartFeed.blurHistory()
                runtime.alerts.clearChartQuotes(chartFeed)
                runtime.alerts.clearChartSeries(chartFeed)
                (chartFeed as? RegularChartHistory)?.watchRegularHistory(emptyList(), emptyList())
            }
        }
        key(workspaceRevision) {
        val savedChart = remember(plugin) { runtime.chartPreferences.preferences.value }
        val chartSourceId = plugin.chartSourceId
        val sourceMarket by key(chartFeed) { chartFeed.market.collectAsState() }
        val sourceAccountName = (plugin as? HyperpropChartBroker)?.sourceAccountId?.let { id ->
            chartFeed.catalog.value.accounts.firstOrNull { it.id == id }?.let { aliases.account(chartFeed.descriptor.id, it) }
        }
        val statusMarket = if (plugin is HyperpropChartBroker) sourceMarket.copy(
            statusMessage = "行情：${aliases.login(chartFeed.descriptor)}${sourceAccountName?.let { " · $it" } ?: ""} · ${sourceMarket.statusMessage}\n交易：${market.statusMessage}") else market
        val tradingWarning = if (plugin is HyperpropChartBroker && !market.tradingReady) "交易未就绪" else null
        val remoteAccountNote = if (plugin is HyperpropChartBroker)
            "行情：${aliases.login(chartFeed.descriptor)}${sourceAccountName?.let { " · $it" } ?: ""} · 交易：Hyperprop${if (market.tradingReady) "" else "（未就绪）"}"
        else "状态以服务器为准 · ${plugin.descriptor.environment.label}"
        // The last chart symbol can load after the first catalog snapshot; keep it pending until it loads or the user picks one.
        // A portable layout may have been saved on a different connection. Prefer its own
        // unambiguous, locally listed instrument before falling back to the first tab.
        fun storedSymbol(symbols: Map<String, String>): String? = symbols[chartSourceId]
            ?: symbols.values.distinct().singleOrNull()?.takeIf { value -> catalog.instruments.any { it.symbol == value } }
        var restoring by remember(plugin) { mutableStateOf(storedSymbol(savedChart.lastSymbols)) }
        var chosenSymbol by remember(plugin) { mutableStateOf(restoring?.takeIf { saved -> catalog.instruments.any { it.symbol == saved } } ?: catalog.instruments.first().symbol) }
        val instrument = catalog.instruments.firstOrNull { it.symbol == chosenSymbol } ?: catalog.instruments.first()
        val symbol = instrument.symbol
        val executionSymbol = instrument.executionSymbol
        var previousExecutionSymbol by remember(accountKey, symbol) { mutableStateOf(executionSymbol) }
        val quote = market.quotes[executionSymbol]
        // The main chart's interval outlives a change of broker, whichever chart was being worked on then.
        val mainTimeframe = remember { arrayOf(savedChart.lastTimeframe ?: Timeframe.M5) }
        var timeframe by remember(plugin) { mutableStateOf(mainTimeframe[0]) }
        /**
         * The chart the user last worked in is the active chart: [chosenSymbol] and [timeframe] are its symbol and interval,
         * and the order panel, the market list's selection and the order flow follow it. Every other chart window waits in
         * [parkedCharts] with its own symbol and interval until a press makes it the active one, when the two trade places.
         */
        var indicatorChartId by remember(plugin) { mutableStateOf(MAIN_CHART) }
        var editingIndicator by remember(plugin) { mutableStateOf<Pair<String, String>?>(null) }
        var pineInputPick by remember(plugin) { mutableStateOf<PineInputPick?>(null) }
        var initialPineAnchors by remember(plugin) { mutableStateOf<List<PineInputAnchor>>(emptyList()) }
        var parkedCharts by remember(plugin) {
            mutableStateOf((savedChart.extraCharts + savedChart.workspaceCells).associate {
                it.id to ChartSlot(it.id, storedSymbol(it.symbols) ?: chosenSymbol, Timeframe.ofSeconds(it.timeframeSeconds))
            })
        }
        /** Each tab is a workspace with its own root chart and saved subcharts. */
        var chartOrder by remember(plugin) { mutableStateOf(savedChart.extraCharts.map { it.id }) }
        var workspaceOrder by remember(plugin) {
            // An explicit order without main means the original tab was closed. Legacy layouts
            // without an order (or without a usable docked tab) still need a default chart.
            val keepMain = MAIN_CHART in savedChart.workspaceOrder || savedChart.workspaceOrder.none {
                it in chartOrder && it !in savedChart.detachedWorkspaces
            }
            val available = if (keepMain) listOf(MAIN_CHART) + chartOrder else chartOrder
            val saved = savedChart.workspaceOrder.filter { it in available }.distinct()
            mutableStateOf(saved + available.filterNot { it in saved })
        }
        val workspaceLayouts = remember(plugin) { mutableStateMapOf<String, ChartSplitLayout>().apply {
            savedChart.workspaceLayouts.forEach { (id, name) -> ChartSplitLayout.entries.firstOrNull { it.name == name }?.let { put(id, it) } }
        } }
        val workspaceRatios = remember(plugin) { mutableStateMapOf<String, MutableMap<String, Float>>().apply {
            workspaceOrder.forEach { id ->
                put(id, mutableStateMapOf<String, Float>().apply { putAll(savedChart.workspaceRatios[id].orEmpty()) })
            }
        } }
        val workspaceSync = remember(plugin) { mutableStateMapOf<String, ChartSyncSettings>().apply { putAll(savedChart.workspaceSync) } }
        val chartLinks = remember(plugin) { mutableMapOf<String, ChartSyncWorkspace>() }
        fun syncSettings(workspace: String) = workspaceSync[workspace] ?: ChartSyncSettings()
        fun chartLink(workspace: String) = chartLinks.getOrPut(workspace) { ChartSyncWorkspace() }
        val canDetachWorkspaces = LocalChartPlatform.current == ChartPlatform.DESKTOP && LocalPanelWindowHost.current != null
        var detachedWorkspaces by remember(plugin, canDetachWorkspaces) {
            mutableStateOf(if (canDetachWorkspaces) savedChart.detachedWorkspaces.intersect(workspaceOrder.toSet()) else emptySet())
        }
        var selectedWorkspace by remember(plugin) {
            val available = workspaceOrder.filterNot { it in detachedWorkspaces }
            mutableStateOf(savedChart.selectedWorkspace.takeIf { it in available } ?: available.firstOrNull() ?: MAIN_CHART)
        }
        val workspaceSelected = remember(plugin) { mutableStateMapOf<String, String>().apply {
            workspaceOrder.forEach { workspace ->
                val candidate = savedChart.workspaceSelections[workspace] ?: workspace
                val count = (workspaceLayouts[workspace] ?: ChartSplitLayout.SINGLE).count
                val validIds = (0 until count).map { index ->
                    if (index == 0) workspace else if (workspace == MAIN_CHART) "split$index" else "${workspace}s$index"
                }
                if (candidate in validIds && (candidate == MAIN_CHART || candidate in parkedCharts)) put(workspace, candidate)
            }
        } }
        fun workspaceOf(id: String): String = if (id == MAIN_CHART || id.startsWith("split")) MAIN_CHART else id.substringBefore("s")
        fun cellId(workspace: String, index: Int): String = if (index == 0) workspace
            else if (workspace == MAIN_CHART) "split$index" else "${workspace}s$index"
        fun layoutOf(workspace: String) = workspaceLayouts[workspace] ?: ChartSplitLayout.SINGLE
        var tabletWorkspaceTabsVisible by remember { mutableStateOf(false) }
        val phoneWorkspace = LocalChartPlatform.current != ChartPlatform.DESKTOP && !tabletWorkspaceTabsVisible
        fun livePaneCount(workspace: String) = layoutOf(workspace).count.let { if (phoneWorkspace) minOf(it, PHONE_MAX_CHARTS) else it }
        fun splitIds(workspace: String) = (0 until livePaneCount(workspace)).map { cellId(workspace, it) }
        val localLinks = LocalCommunity.current?.forgetLocal
        val communityTabs = LocalCommunity.current?.takeIf { it.catalog != null }
        var cloudOpening by remember(plugin) { mutableStateOf(false) }
        var chartOpening by remember(plugin) { mutableStateOf(false) }
        var showResetLayout by remember { mutableStateOf(false) }
        // The chart's symbol menu lists the market page's watch list, in its order.
        val watchLists by runtime.marketWatch.lists.collectAsState()
        val watchSymbols = watchLists[chartSourceId].orEmpty().toSet()
        // Open tabs own live chart series even while another tab is selected. Keep only the cells in each
        // workspace's current split layout; parked cells from an old larger layout are not open charts.
        val tabsEnabled = (LocalChartPlatform.current == ChartPlatform.DESKTOP && LocalPanelWindowHost.current != null) || tabletWorkspaceTabsVisible
        val liveWorkspaces = if (tabsEnabled) workspaceOrder.toSet() else detachedWorkspaces + selectedWorkspace
        val liveChartIds = liveWorkspaces.flatMapTo(linkedSetOf(), ::splitIds)
        val liveParkedCharts = parkedCharts.filterKeys { id -> id in liveChartIds }
        val copyDock = if (LocalChartPlatform.current == ChartPlatform.DESKTOP) LocalCopyDock.current else null
        val copyVisible = copyDock?.selected == true
        var showCommunity by remember { mutableStateOf(false) }
        var orderFlowTab by remember(chartFeed, workspaceRevision) { mutableStateOf<OrderFlowWorkspace?>(null) }
        // An embedded view owns display settings only. Its regular chart slot still owns
        // selection, symbol, interval, account and order session.
        val paneFlows = remember(chartFeed, workspaceRevision) { mutableStateMapOf<String, OrderFlowWorkspace>() }
        val studyPanes = remember(plugin) {
            mutableStateMapOf<String, ChartStudyPanes>().apply {
                putAll(savedChart.chartStudyPanes)
                // Migrate the old shared heights before exporting a tab to another device.
                if (savedChart.indicatorPaneFractions.isNotEmpty()) {
                    (workspaceOrder + savedChart.workspaceCells.map { it.id }).forEach { id ->
                        put(id, savedChart.studyPanesFor(id))
                    }
                }
            }
        }
        fun studyFor(id: String) = studyPanes[id] ?: ChartStudyPanes(savedChart.indicatorPaneFractions)
        // A saved view also records the cell's mode. Keep it while its market feed is unavailable
        // or while a smaller layout parks the cell. Ordinary charts have no entry.
        val flowSnapshots = remember(plugin, chartFeed) {
            mutableStateMapOf<String, ChartFlowView>().apply {
                putAll(runtime.chartPreferences.preferences.value.chartOrderFlows)
            }
        }
        fun OrderFlowWorkspace.captureView() = ChartFlowView(instrument.flowProduct(), controls.viewSettings())
        fun flowViewFor(id: String) = paneFlows[id]?.captureView() ?: flowSnapshots[id]
        val savedPaneFlows by remember(plugin, chartFeed) {
            derivedStateOf { flowSnapshots.toMap() + paneFlows.mapValues { it.value.captureView() } }
        }
        var flowWorkspaces by remember(plugin) {
            mutableStateOf(savedChart.orderFlowWorkspaces.intersect(workspaceOrder.toSet()))
        }
        val flowTabs = remember(chartFeed, workspaceRevision) { mutableStateListOf<OrderFlowWorkspace>() }
        var showOrderFlow by remember(chartFeed, workspaceRevision) { mutableStateOf(false) }
        var replayTab by remember(runtime) { mutableStateOf<DesktopReplayTab?>(null) }
        val replayActive = replayTab?.let { it.active && !it.detached } == true
        // The flow tab owns its contract and timeframe. Never park it in a split layout
        // or use the background chart's quote for sizing, confirmation or placement.
        // The active ticket is independent of the selected tab in the main window. Native
        // overlay focus (e.g. a pending confirmation) must never retarget a ticket.
        var activeFlowChild by remember(chartFeed, workspaceRevision) { mutableStateOf<OrderFlowWorkspace?>(null) }
        val flowChildren = flowTabs.filter { it.detached }.associateBy { it.id }
        fun tradingFlow(): OrderFlowWorkspace? {
            if (workspaceOf(activeChart) in detachedWorkspaces) return null
            activeFlowChild?.let { return it.takeIf { tab -> tab.detached && tab in flowTabs } }
            return orderFlowTab?.takeIf {
                !it.detached && showOrderFlow && !showCommunity && replayTab?.let { r -> r.active && !r.detached } != true
            }
        }
        fun flowSpecFor(tab: OrderFlowWorkspace) = catalog.instruments.firstOrNull { it.symbol == tab.instrument.symbol }
        val activeFlowTicket = if (chartFeed.marketData != null &&
            (LocalChartPlatform.current == ChartPlatform.DESKTOP || tabletWorkspaceTabsVisible)) tradingFlow() else null
        val ticketId = activeFlowTicket?.id ?: activeChart
        val ticketInstrument = activeFlowTicket?.let { flowSpecFor(it) ?: it.instrument } ?: instrument
        val ticketExecution = ticketInstrument.executionSymbol
        val ticketQuote = market.quotes[ticketExecution]
        val chartSymbols = liveParkedCharts.values.mapTo(mutableSetOf()) { it.symbol }
        flowTabs.filter { it.detached || it === orderFlowTab }.forEach { tab ->
            flowSpecFor(tab)?.let { chartSymbols.add(it.symbol) }
        }
        if (chartFeed is RangeChartFeed) chartSymbols.add(restoring ?: symbol)
        if (tabsEnabled) {
            workspaceOrder.forEach { workspace ->
                val selected = workspaceSelected[workspace] ?: workspace
                val tabSymbol = if (selected == activeChart) restoring ?: symbol else parkedCharts[selected]?.symbol
                if (tabSymbol != null) chartSymbols.add(tabSymbol)
            }
        }
        val watchInstruments = watchLists[chartSourceId].orEmpty().mapNotNull { saved -> catalog.instruments.firstOrNull { it.symbol == saved } }
        val orderSessions = remember(accountKey) { mutableMapOf<String, MobileOrderSession>() }
        val orderSession = remember(accountKey, ticketId, ticketInstrument.symbol, ticketExecution, activeFlowTicket) {
            orderSessions.getOrPut("$ticketId/${ticketInstrument.symbol}/$ticketExecution") { MobileOrderSession(ticketInstrument) }
        }
        var draft by orderSession.draft
        val ticket = remember(orderSession, savedBrackets, plugin, session.account) {
            orderSession.editor?.takeIf { it.saved == savedBrackets && it.plugin === plugin && it.account == session.account }
                ?: TicketEditor(runtime, plugin, session.account, savedBrackets).also { orderSession.editor = it }
        }
        val terms = ticket.terms
        val brackets = terms.brackets(savedBrackets, ticketInstrument)
        val sizeByRisk = brackets.sizingRisk != null
        var showDraft by orderSession.previewVisible
        var selectedPositionId by remember(accountKey) { mutableStateOf<String?>(null) }
        var focusedTrade by remember(accountKey) { mutableStateOf<ClosedTrade?>(null) }
        var focusedExecution by remember(accountKey) { mutableStateOf<Execution?>(null) }
        var protection by remember(accountKey) { mutableStateOf<ProtectionEdit?>(null) }
        var pendingEdit by remember(accountKey) { mutableStateOf<PendingEntryEdit?>(null) }
        var standaloneEdit by remember(accountKey) { mutableStateOf<StandaloneOrderEdit?>(null) }
        var pendingProtection by remember(accountKey) { mutableStateOf<PendingProtectionEdit?>(null) }
        var confirmation by remember(accountKey, activeFlowTicket, ticketInstrument.symbol, ticketExecution) { mutableStateOf<Confirmation?>(null) }
        var mobileTab by remember { mutableStateOf(1) }
        // A user fold is independent of the temporary hiding used by the order panel and keyboard.
        var previousPhonePage by rememberSaveable { mutableIntStateOf(0) }
        var phonePreview by remember(chartFeed) { mutableStateOf<Pair<String, Timeframe>?>(null) }
        var phoneChartAccountsCollapsed by rememberSaveable { mutableStateOf(false) }
        var showOverview by remember { mutableStateOf(false) }
        var accountTab by remember { mutableStateOf(0) }
        var showSettings by remember { mutableStateOf(false) }
        var communityOpen by remember { mutableStateOf(false) }
        val communityTab = remember(communityOpen) { CommunityTabState() }
        fun showSocialTab(value: Boolean) {
            if (value) {
                copyDock?.hide()
                communityOpen = true
            }
            showCommunity = value
        }
        val communityBridge = remember(accountKey) { CommunityBridge { showSocialTab(true) } }
        val reviewsEnabled = LocalCommunity.current?.reportRenderer != null && reportEligible(plugin.descriptor.environment)
        var communityQuery by remember { mutableStateOf<String?>(null) }
        var settingsWorkspace by remember { mutableStateOf("main") }
        var settingsChart by remember { mutableStateOf("main") }
        var showActivity by remember(accountKey) { mutableStateOf(false) }
        var priceSettingsChart by remember { mutableStateOf("main") }
        var appearanceRequested by remember { mutableStateOf(false) }
        fun openChartSettings(id: String, priceId: String = id, fromPlot: Boolean = false) {
            appearanceRequested = fromPlot
            priceSettingsChart = priceId
            settingsWorkspace = workspaceOf(id)
            settingsChart = id
            showActivity = false
            showSettings = true
        }
        var showOrder by remember { mutableStateOf(false) }
        // A parked tab still owns its settings. Keep observation outside the market-data panel.
        for (tab in flowTabs) key(tab) {
            SaveFlowSettings(tab) { runtime.storageError.value = "订单流设置未能保存，请检查本地存储空间。" }
        }
        LaunchedEffect(orderFlowTab, showOrderFlow) {
            if (showOrderFlow) orderFlowTab?.let { it.preferences?.refresh(it.controls) }
        }
        fun closeOrderFlow(reset: Boolean = false) {
            if (reset) {
                flowWorkspaces = emptySet()
                flowSnapshots.clear()
            } else flowSnapshots.putAll(savedPaneFlows)
            paneFlows.values.forEach { it.lineGesture?.cancelDrag() }
            showOrderFlow = false
            orderSessions.keys.removeAll { it.substringBefore('/').isFlowTab() }
            activeFlowChild = null
            paneFlows.clear()
            flowTabs.clear()
            orderFlowTab = null
        }
        val detachedOrderRequests = remember(plugin) { mutableStateMapOf<String, Int>() }
        var orderPanelState by orderSession.panelState
        // The docked order bar's "更多设置" fold. It opens at once and is saved, so the next order and the next start find it as it was left.
        // When the latest change cannot be saved the fold goes back to the saved one, as the preferences themselves do.
        var advancedOrder by remember(runtime) { mutableStateOf(runtime.tradingPreferences.preferences.value.orderMoreSettings) }
        var advancedChanges by remember(runtime) { mutableIntStateOf(0) }
        val orderOpen = orderPanelState == MobileOrderPanelState.EDITING
        val orderActive = orderPanelState != MobileOrderPanelState.CLOSED
        var cancelReview by remember(accountKey) { mutableStateOf<List<PendingOrder>?>(null) }
        var flattenReview by remember { mutableStateOf<FlattenReview?>(null) }
        var flattenResults by remember { mutableStateOf<List<FlattenOutcome>?>(null) }
        var flattenSkipped by remember { mutableStateOf<List<Pair<FlattenTarget, FlattenSkip>>>(emptyList()) }
        var flattening by remember { mutableStateOf(false) }
        var flattenTotal by remember { mutableIntStateOf(0) }
        // A detached window must not change the account behind another window's pending order or edit.
        fun accountOperationPending() = busy || confirmation != null || cancelReview != null || flattenReview != null || flattening || flattenResults != null ||
            protection != null || pendingEdit != null || pendingProtection != null || standaloneEdit != null
        fun selectFlowNeighbor(index: Int) {
            orderFlowTab = flowTabs.drop(index).firstOrNull { !it.detached } ?: flowTabs.lastOrNull { !it.detached }
            if (orderFlowTab == null) showOrderFlow = false
        }
        fun closeFlowTab(id: String) {
            val index = flowTabs.indexOfFirst { it.id == id }
            if (index < 0 || flowTabs[index].detached || accountOperationPending()) return
            val removed = flowTabs.removeAt(index)
            removed.lineGesture?.cancelDrag()
            orderSessions.keys.removeAll { it.startsWith("$id/") }
            if (removed === orderFlowTab) selectFlowNeighbor(index)
        }
        /** The window the user last worked in: null for the main window, else the key of a window that holds part of the workspace. */
        var activeWindow by remember { mutableStateOf<String?>(null) }
        val liveWindows = remember { mutableStateListOf<String>() }
        val panelWindows = canDetachWorkspaces
        /** Whether the order ticket has a window of its own, where it fits whatever the main window's width. */
        fun orderDetached() = panelWindows && WorkspacePanel.ORDER in runtime.desktopLayout.preferences.value.detached
        val scope = rememberCoroutineScope()
        fun showNotice(message: String, attention: Boolean = false) {
            notice = TradingNotice(++nextNoticeId, message, if (attention) NoticeTone.ATTENTION else NoticeTone.INFO, persistent = attention)
        }
        // The first unread failed flatten takes the notice's place whenever there is no other notice. A later notice only puts
        // it off, and an account switch, which clears the notice of the moment, leaves it: it goes when it is dismissed.
        fun shownNotice() = notice?.takeUnless { it.quota != null && unreadFailures.isNotEmpty() }
            ?: unreadFailures.firstOrNull()?.let(::failureNotice)
        // Only the card of a failure takes that failure off. A receipt can be dismissed twice: the minimized sheet keeps its
        // form composed, with a second card of the notice that times out beside the one over the chart.
        fun dismissNotice(current: TradingNotice) {
            if (notice?.id == current.id) notice = null
            else unreadFailures.firstOrNull { failureNotice(it) == current }?.let(runtime.accountRisk::acknowledge)
        }
        fun syncAccount() {
            if (busy || !market.connected) return
            busy = true
            scope.launch {
                try {
                    if (plugin is HyperpropChartBroker) chartFeed.resynchronize()
                    plugin.resynchronize(); showNotice("账户状态已同步")
                }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { showNotice("同步失败，请检查连接后重试；未重发交易指令", attention = true) }
                finally { busy = false }
            }
        }
        val tradingPreferences by runtime.tradingPreferences.preferences.collectAsState()
        val landscapeLeft = tradingPreferences.landscapeLeft
        val changeHand: () -> Unit = { scope.launch { runtime.tradingPreferences.setLandscapeLeft(!landscapeLeft) } }
        val skipConfirmation = tradingPreferences.skipConfirmation
        val chartPreferences by runtime.chartPreferences.preferences.collectAsState()
        val baseColors = TradingColors
        val defaultCandles = remember(baseColors) { candleParts.associate { it.name to colorHex(baseColors.color(it)) } }
        val rangeFeed = chartFeed as? RangeChartFeed
        var showRangeDiagnostics by remember(plugin) { mutableStateOf(false) }
        var showRangeRthNotice by remember(plugin) { mutableStateOf(false) }
        fun rangeTicksFor(chartId: String) = chartPreferences.chartRangeTicks[chartId].takeIf { rangeFeed != null }
        LaunchedEffect(rangeFeed, chartPreferences.chartRangeTicks, chartPreferences.chartSessions, chartPreferences.chartSession) {
            if (rangeFeed != null && !runtime.chartPreferences.enforceRangeSessions()) {
                showNotice("无法保存图表交易时段，请重试", attention = true)
            }
        }
        fun selectChartSession(chartId: String, value: ChartSession) {
            scope.launch {
                val saved = runtime.chartPreferences.setChartSessionFor(chartId, value, enforceRange = rangeFeed != null)
                if (!saved && value == ChartSession.REGULAR && rangeFeed != null &&
                    chartId in runtime.chartPreferences.preferences.value.chartRangeTicks) {
                    showRangeRthNotice = true
                } else if (!saved) showNotice("无法保存图表交易时段，请重试", attention = true)
            }
        }
        if (showRangeRthNotice) RangeRthNotice { showRangeRthNotice = false }
        val historyVisible by runtime.chartPreferences.historyVisible.collectAsState()
        fun changeHistory(visible: Boolean) {
            val preferences = runtime.chartPreferences
            preferences.selectHistoryVisible(visible)
            scope.launch { preferences.saveHistoryVisibility() }
        }
        val selectedPriceAxis by runtime.chartPreferences.priceAxis.collectAsState()
        val lockedCrosshairTime by runtime.chartLockedTime.collectAsState()
        val intervals = IntervalOptions(chartPreferences.favorites, chartPreferences.custom,
            onToggleFavorite = { frame -> scope.launch { runtime.chartPreferences.toggleFavorite(frame) } },
            onAddCustom = { frame -> scope.launch { runtime.chartPreferences.addCustom(frame) } })
        // Open workspaces come first, including symbols that are not on the watch list.
        val openPreloadSymbols = if (plugin.descriptor.environment.remote)
            (listOf(restoring ?: symbol) + liveParkedCharts.values.map { it.symbol }).distinct() else emptyList()
        val preload = remember(watchLists[chartSourceId], symbol, timeframe, chartPreferences.favorites, openPreloadSymbols) {
            historyPreloadSeries(watchLists[chartSourceId].orEmpty(), symbol, timeframe, chartPreferences.favorites, openPreloadSymbols)
        }
        DisposableEffect(chartFeed) { onDispose { chartFeed.preloadHistory(emptyList()) } }
        val hedging = plugin.capabilities.hedging
        val savedRule = riskRule ?: AccountRiskRule()
        fun restrictedCode(id: String, spec: Instrument?): String? {
            if (spec == null) return null
            return riskRules[plugin.descriptor.id]?.get(id)?.orderLimits?.blockedCode(
                spec.executionSymbol ?: spec.symbol, spec.symbol)
        }
        val restricted = restrictedCode(accountId, ticketInstrument)
        val orderRule = savedRule.copy(brackets = brackets)
        // Keep sizing local. A fresh broker limit may veto a preview like any manual order,
        // but its expiry must neither disable the calculator nor silently increase the size.
        val tradovateCapacity = plugin.descriptor.id.startsWith("tradovate-") && !localDemo
        val rithmicCapacity = plugin.descriptor.id.startsWith("rithmic-") && !localDemo
        // Sizing gives way to a quantity typed by hand while the draft works against the position held: these are the lots it may take off.
        val reducible = if (!sizeByRisk || hedging || ticketExecution == null) 0L else symbolExposure(account, ticketExecution).closable(draft.side)
        val (serverCapacity, refreshCapacity) = rememberQuantityCapacity(runtime.orderCapacity, plugin.descriptor.id, session, ticketInstrument, draft, account,
            market.tradingReady, localDemo, requirePanel = true) { message, countdown ->
            // Do not overwrite a trade result or an unread flatten failure.
            if (!tradovateCapacity && shownNotice() == null && !flattening && flattenResults == null)
                notice = TradingNotice(++nextNoticeId, message, quota = countdown)
        }
        LaunchedEffect(session, market.tradingReady, serverCapacity.countdown, serverCapacity.loading) {
            val displayed = notice?.quota
            if (displayed != null && (!market.tradingReady || (!serverCapacity.loading && displayed !== serverCapacity.countdown)))
                notice = null
        }
        // Copy uses a local group ceiling. Never treat it as proof of a server quantity check.
        val copyRevision by runtime.accountRisk.copyBindingRevision.collectAsState()
        val copyPolicy by runtime.accountRisk.copyPolicy.collectAsState()
        fun managedLimit(order: OrderRequest): Long? {
            val server = if (savedBrackets.sizingRisk != null) serverCapacity.forOrder(order) else null
            val group = if (sizeByRisk) copyPolicy?.room(plugin, session, order) else null
            return if (group == null) server else minOf(group, server ?: group)
        }
        fun bracketed(order: OrderRequest, at: Quote?) =
            orderRule.bracketed(order, ticketInstrument, session.account.currency, at, account, hedging, managedLimit(order))
        val orderInput = draft.copy(stopLossEnabled = draft.stopLossEnabled && !brackets.controls(true) &&
            terms.sl == TicketUnit.PRICE && draft.stopLoss.isNotBlank(),
            takeProfitEnabled = draft.takeProfitEnabled && !brackets.controls(false) && terms.tp == TicketUnit.PRICE)
        var reviewBasis: TicketReview? = null
        val builtOrder = runCatching {
            val input = when {
                !sizeByRisk -> {
                    if (orderInput.stopLossEnabled) {
                        require(ticketInstrument.parsePrice(orderInput.stopLoss)?.let { it > 0 } == true) { "请输入有效止损价 SL" }
                    }
                    orderInput.request(ticketInstrument)
                }
                // A reduction has no use for the stop that sizes an entry, and takes off no more than the position.
                reducible > 0 -> orderInput.copy(stopLossEnabled = false).request(ticketInstrument)?.also { order ->
                    // Only a quantity outside 1..reducible makes it an opening order, which needs the stop this branch leaves out.
                    require(!orderRule.bracketsApply(account, hedging, order)) {
                        if (order.lotsHundredths <= 0) "请输入有效的减仓数量"
                        else "减仓数量不能超过持仓的 ${ticketInstrument.formatQuantity(reducible)} ${ticketInstrument.quantityUnit}；反手请先平仓"
                    }
                    // Beside the orders already working against the position it could fill after them and open the other
                    // side with no stop: the guard refuses that, so the form says it first. A stop order may go.
                    orderRule.reductionRefusal(account, hedging, order)?.let { throw IllegalArgumentException(it) }
                }
                else -> {
                    require(terms.sl != TicketUnit.PRICE || ticketInstrument.parsePrice(orderInput.stopLoss)?.let { it > 0 } == true) { "请输入有效止损价 SL" }
                    orderInput.copy(stopLossEnabled = terms.sl == TicketUnit.PRICE).request(ticketInstrument, quantityOverride = ticketInstrument.minLotsHundredths)
                }
            }
            input?.let { base ->
                if (!terms.active) bracketed(base, ticketQuote)
                else {
                    val reducing = newOrderExposure(account, hedging, base).reduces
                    val priced = terms.price(base, ticketInstrument, session.account.currency, ticketQuote, savedRule, account, hedging,
                        if (sizeByRisk && !reducing) copyPolicy?.room(plugin, session, base) else null)
                    reviewBasis = TicketReview(base, terms, ticketInstrument, savedBrackets, reducing, accountId, plugin, priced)
                    priced
                }
            }
        }
        val request = builtOrder.getOrNull()
        val ticketReview = reviewBasis
        // A draft with an unfinished risk or R calculation still needs its SL handle.
        // Only the independently priced request above can enter review or submission.
        val chartDraft = request ?: when {
            sizeByRisk && reducible == 0L -> orderInput.copy(
                stopLossEnabled = ticketInstrument.parsePrice(orderInput.stopLoss)?.let { it > 0 } == true,
                takeProfitEnabled = orderInput.takeProfitEnabled && ticketInstrument.parsePrice(orderInput.takeProfit)?.let { it > 0 } == true,
            ).request(ticketInstrument, quantityOverride = 0L)
            !sizeByRisk && !brackets.controls(true) && terms.tp == TicketUnit.R && !orderInput.stopLossEnabled ->
                orderInput.request(ticketInstrument)?.takeIf { !newOrderExposure(account, hedging, it).reduces }
            else -> null
        }
        val bracketError = builtOrder.exceptionOrNull()?.message
        // An order against the position goes without the account's brackets and the sizing stop; the minimized bar shows them off.
        val reduction = request != null && brackets.enabled && !orderRule.bracketsApply(account, hedging, request)
        // The order forms read every bound on the quantity from here: the server's limit, the position a reduction works
        // against, and the ceiling that cut a sized quantity short.
        val capacity = serverCapacity.copy(reducible = reducible.takeIf { it > 0 }, sizedUnder = request?.takeIf { sizeByRisk && reducible == 0L }?.let {
            brackets.sizingLimit(it, ticketInstrument, ticketQuote, orderRule.lotRoom(account, hedging, it), managedLimit(it))
        })
        val cooling = ticketCooling(runtime.accountRisk, plugin, accountId, riskRule?.cooldown)
        val preview = remember(session, ticketInstrument, request, market.revision, account, capacity, bracketError, cooling, copyPolicy, copyRevision) {
            request?.let { order ->
                val checked = session.preview(order).withCapacity(order, capacity)
                val copyError = runtime.accountRisk.copyRefusal(plugin, session, RiskCheck.Place(order))
                if (copyError != null) checked.copy(errors = listOf(copyError) + checked.errors)
                else if (cooling && !newOrderExposure(account, hedging, order).harmless)
                    checked.copy(errors = listOf("亏损后冷静期，已暂停开仓和加仓。") + checked.errors)
                else checked
            } ?: bracketError?.let { OrderPreview(null, errors = listOf(it)) }
        }
        // Pass a Boolean to the mobile workspace. D8 miscompiled the nullable preview check inside its large lambda.
        val exitAllowed = restricted == null || request?.let { newOrderExposure(account, hedging, it).harmless } == true
        val canSubmitDraft = exitAllowed && request != null && preview?.valid == true
        /**
         * The quantity limit [order] is checked against. The order panel's limit belongs to its own side; an order on the
         * other side can only use a matching verified Tradovate result. Other brokers retain their previous cache policy.
         */
        fun capacityFor(order: OrderRequest): QuantityCapacityState = if (rithmicCapacity &&
            (order.side != draft.side || order.symbol != ticketExecution)) QuantityCapacityState() // The adapter checks this order against its own side.
        else if (tradovateCapacity || localDemo || order.side == draft.side) capacity else
            runtime.orderCapacity.entries.value[OrderCapacityCache.key(plugin.descriptor.id, session.account.id, order.symbol, order.side)]
                ?.let { QuantityCapacityState(it.maximum, it.message) } ?: QuantityCapacityState()
        LaunchedEffect(runtime) { runtime.run() }
        // Keep every open tab's actual timeframe live; only the focused chart takes priority.
        val watchedCharts = listOf(ChartSlot(activeChart, restoring ?: symbol, timeframe)) + liveParkedCharts.values.filter { it.id != activeChart }
        val rangeCharts = watchedCharts.mapNotNull { slot ->
            val ticks = rangeTicksFor(slot.id) ?: return@mapNotNull null
            val spec = catalog.instruments.firstOrNull { it.symbol == slot.symbol }
            val series = spec?.executionSymbol?.let { RangeSeries(it, ticks) }
            RangeDiagnosticTarget(slot.symbol, series, ticks, spec?.priceDecimals ?: 0)
        }
        val rangeSeries = rangeCharts.mapNotNull { it.series }.toSet()
        val focusedSlot = watchedCharts.firstOrNull()
        val focusedRange = if (focusedSlot != null && rangeTicksFor(focusedSlot.id) != null) rangeCharts.firstOrNull()?.series else null
        LaunchedEffect(chartFeed, focusedSlot, focusedRange) {
            if (focusedSlot != null) chartFeed.focusHistory(focusedSlot.symbol,
                focusedSlot.timeframe.takeIf { rangeTicksFor(focusedSlot.id) == null }, focusedRange)
        }
        // Restore the selected chart's priority before starting watch-list discovery.
        LaunchedEffect(chartFeed, watchSymbols, chartSymbols, phonePreview?.first) {
            runtime.alerts.chartQuotes(chartFeed, watchSymbols + chartSymbols + listOfNotNull(phonePreview?.first))
        }
        LaunchedEffect(rangeFeed, rangeSeries) { rangeFeed?.watchRangeCharts(rangeSeries) }
        DisposableEffect(rangeFeed) { onDispose { rangeFeed?.watchRangeCharts(emptySet()) } }
        if (rangeFeed != null && showRangeDiagnostics) {
            RangeDiagnosticDialog(rangeFeed, chartFeed.descriptor.environment, rangeCharts) { showRangeDiagnostics = false }
        }
        val pineSecurityRequests = remember(chartFeed) { mutableStateMapOf<String, Set<Timeframe>>() }
        val flowPine = remember(chartFeed) { FlowPineSubscriptions() }
        val pineCrossRequests = remember(chartFeed) { mutableStateMapOf<String, Set<Pair<String, Timeframe>>>() }
        val pineWarmupLimits = remember(chartFeed) { mutableStateMapOf<String, Int>() }
        val pineFootprintCharts = remember(chartFeed) { mutableStateMapOf<String, Boolean>() }
        val pineSnapshots = remember(chartFeed) { PineMarketSnapshots() }
        val pineWarmups = remember(chartFeed) { PineWarmupCache() }
        val openChartData = remember(chartFeed) { mutableMapOf<String, OpenChartData>() }
        val openChartIds = workspaceOrder.flatMap(::splitIds).toSet()
        fun clearChartPineRequests(id: String) {
            pineSecurityRequests.remove(id)
            pineCrossRequests.remove(id)
            pineWarmupLimits.remove(id)
            pineFootprintCharts.remove(id)
        }
        LaunchedEffect(chartFeed, openChartIds) {
            val closed = openChartData.keys.toSet() - openChartIds
            closed.forEach { id ->
                openChartData.remove(id)?.release()
                clearChartPineRequests(id)
            }
        }
        DisposableEffect(chartFeed) {
            onDispose {
                openChartData.values.forEach(OpenChartData::release)
                pineWarmups.clear()
            }
        }
        val timeCharts = watchedCharts.filter { rangeTicksFor(it.id) == null }
        val securityCharts = timeCharts.flatMap { slot ->
            pineSecurityRequests[slot.id].orEmpty().map { frame -> slot.copy(timeframe = frame) } +
                pineCrossRequests[slot.id].orEmpty().mapNotNull { (symbol, frame) ->
                    slot.copy(symbol = symbol, timeframe = frame).takeIf { pineSessionFeed(symbol) == null }
                }
        }
        val alternateSecuritySeries = (timeCharts.flatMap { slot ->
            pineCrossRequests[slot.id].orEmpty().mapNotNull { (key, frame) -> pineSessionFeed(key)?.let { it to frame } }
        } + flowPine.series).distinct()
        // Keep the visible charts first: requested Pine periods use the same broker subscription and session paths.
        val dataCharts = (timeCharts + securityCharts).distinct()
        val regularHistory = chartFeed as? RegularChartHistory
        val regularCharts = dataCharts.filter { chartPreferences.sessionForChart(it.id) == ChartSession.REGULAR }
        val sessionClock = LocalChartSessionClock.current
        val regularOpen by produceState(isRegularWarmTime(sessionClock()), sessionClock) {
            while (true) {
                delay(15_000)
                value = isRegularWarmTime(sessionClock())
            }
        }
        // Both streams stay resident through a session switch while the regular session is open.
        val warmCharts = if (regularHistory != null && regularOpen) dataCharts else regularCharts
        val regularTargets = (warmCharts.filter { it.timeframe != Timeframe.W1 || it in regularCharts }
            .map { it.symbol to it.timeframe.regularSourcePeriod() } +
            alternateSecuritySeries.filter { it.first.regular }.map { (feed, frame) -> feed.symbol to frame.regularSourcePeriod() })
            .filter { (name, frame) -> supportsRegularHistory(name, frame) }.distinct()
            .let { targets -> if (regularHistory != null && regularOpen) targets.sortedWith(compareBy({ it.first }, { it.second.seconds })) else targets }
        val liveSeries = (dataCharts.flatMap { slot ->
            if (regularHistory != null && regularOpen && supportsRegularHistory(slot.symbol, slot.timeframe)) {
                listOf(slot.symbol to slot.timeframe, slot.symbol to chartSessionSource(slot.symbol, slot.timeframe, true))
            } else {
                listOf(slot.symbol to chartSessionSource(slot.symbol, slot.timeframe, slot in regularCharts))
            }
        } + alternateSecuritySeries.map { (feed, frame) -> feed.symbol to chartSessionSource(feed.symbol, frame, feed.regular) } + listOfNotNull(phonePreview)).distinct()
        val extendedSeries = if (regularHistory != null) emptySet() else
            (regularCharts.map { it.symbol to it.timeframe } +
                alternateSecuritySeries.filter { it.first.regular }.map { (feed, frame) -> feed.symbol to frame })
            .map { (symbol, frame) -> symbol to chartSessionSource(symbol, frame, true) }
            .filter { it.second == Timeframe.M1 || it.second == Timeframe.ofSeconds(1) }.toSet()
        val pineOnly = if (chartFeed is TradovateBroker) {
            // Only tag native Pine intervals. Keep primary charts and RTH source streams independent.
            val primary = timeCharts.flatMap { slot ->
                listOf(slot.symbol to slot.timeframe, slot.symbol to chartSessionSource(slot.symbol, slot.timeframe, true))
            }.toSet()
            (securityCharts.filterNot { it in regularCharts }.map { it.symbol to it.timeframe } +
                alternateSecuritySeries.filterNot { it.first.regular }.map { it.first.symbol to it.second })
                .intersect(liveSeries.toSet()) - primary
        } else emptySet()
        LaunchedEffect(chartFeed, executionSymbol, liveSeries, extendedSeries, pineOnly) {
            runtime.alerts.chartSeries(chartFeed, liveSeries, extendedSeries, executionSymbol, pineOnly)
        }
        LaunchedEffect(chartFeed, preload) { chartFeed.preloadHistory(preload) }
        if (regularHistory != null) {
            val regularPreload = remember(preload) { preload.filter { (name, frame) -> supportsRegularHistory(name, frame) } }
            LaunchedEffect(regularHistory, regularTargets, regularPreload) {
                regularHistory.watchRegularHistory(regularTargets, regularPreload)
            }
        }
        // Pine owns the legacy snapshot. The analysis panel collects its own read-only tape.
        val pineActiveTape = pineFootprintCharts[activeChart] == true
        LaunchedEffect(chartFeed, symbol, executionSymbol, mobileTab, pineActiveTape) {
            chartFeed.watchOrderFlow(symbol.takeIf { pineActiveTape })
        }
        DisposableEffect(chartFeed) { onDispose { chartFeed.watchOrderFlow(null) } }
        LaunchedEffect(symbol, executionSymbol) {
            if (previousExecutionSymbol != executionSymbol) {
                selectedPositionId = null; focusedTrade = null; focusedExecution = null
                protection = null; pendingEdit = null; pendingProtection = null; standaloneEdit = null
                previousExecutionSymbol = executionSymbol
            }
        }
        LaunchedEffect(accountKey) { showOrder = false; notice = null }
        LaunchedEffect(plugin, catalog.instruments.map { it.symbol }) {
            val saved = restoring
            val target = if (saved != null && catalog.instruments.any { it.symbol == saved }) saved.also { restoring = null } else symbol
            if (chosenSymbol != target) {
                chosenSymbol = target
                selectedPositionId = null; focusedTrade = null; focusedExecution = null; protection = null; pendingEdit = null; pendingProtection = null; standaloneEdit = null; confirmation = null
            }
        }
        LaunchedEffect(chartFeed, catalog.instruments.isEmpty()) { runtime.marketWatch.initialize(chartSourceId, catalog.instruments, symbol) }
        // A saved remote symbol may need a server search; give up once the search cannot find it.
        LaunchedEffect(plugin, restoring, market.connected) {
            val saved = restoring ?: return@LaunchedEffect
            if (!market.connected || catalog.instruments.any { it.symbol == saved }) return@LaunchedEffect
            try { withTimeoutOrNull(20_000) { plugin.searchInstruments(saved) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Still missing: fall through. */ }
            if (catalog.instruments.none { it.symbol == saved }) restoring = null
        }
        // Saved on every change, so the chart reopens where the user left it however the app exits.
        // Each chart reopens with what it showed, whichever of them was the active one at the end.
        fun chartSlot(id: String): ChartSlot? = when {
            id.isFlowTab() -> flowTabs.firstOrNull { it.id == id }?.let { ChartSlot(id, it.instrument.symbol, it.controls.period ?: timeframe) }
            id == activeChart -> ChartSlot(id, restoring ?: symbol, timeframe)
            else -> parkedCharts[id]
        }
        val mainChart = chartSlot(if (MAIN_CHART in workspaceOrder) MAIN_CHART else selectedWorkspace) ?: ChartSlot(MAIN_CHART, symbol, timeframe)
        SideEffect { mainTimeframe[0] = mainChart.timeframe }
        // A symbol still being restored is the saved one itself, so saving it changes nothing until it loads or is given up.
        LaunchedEffect(plugin, mainChart) { runtime.chartPreferences.setLastChart(chartSourceId, mainChart.symbol, mainChart.timeframe) }
        val extraCharts = chartOrder.mapNotNull(::chartSlot)
        LaunchedEffect(plugin, extraCharts) {
            runtime.chartPreferences.setExtraCharts(chartSourceId, extraCharts.map { Triple(it.id, it.symbol, it.timeframe) })
        }

        val workspaceCellIds = workspaceOrder.flatMap { ws ->
            (1 until ChartPreferences.MAX_WORKSPACE_PANES).map { cellId(ws, it) }
        }
        val workspaceCells = workspaceCellIds.mapNotNull(::chartSlot)
        val savedLayouts = workspaceLayouts.toMap().mapValues { it.value.name }
        val savedRatios = workspaceRatios.mapValues { it.value.toMap() }
        val savedSelections = workspaceSelected.toMap()
        val savedDetachedAccounts = detachedAccounts.toMap()
        val savedSync = workspaceSync.toMap()
        val savedFlowWorkspaces = flowWorkspaces.takeIf { canDetachWorkspaces }
        val savedStudies = studyPanes.toMap()
        val savedViews = savedPaneFlows
        LaunchedEffect(plugin, workspaceCells, savedLayouts, savedRatios, savedSelections, detachedWorkspaces,
            selectedWorkspace, workspaceOrder, savedSync, savedFlowWorkspaces, savedStudies, savedViews) {
            runtime.chartPreferences.setWorkspaces(chartSourceId, savedLayouts, savedRatios,
                workspaceCells.map { Triple(it.id, it.symbol, it.timeframe) }, savedSelections, detachedWorkspaces, selectedWorkspace, workspaceOrder, savedSync, savedFlowWorkspaces,
                savedStudies, savedViews)
        }
        LaunchedEffect(plugin, savedDetachedAccounts, detachedWorkspaces, supportsDetachedAccounts) {
            if (supportsDetachedAccounts) runtime.workspaceAccounts.save(plugin.descriptor.id, savedDetachedAccounts.filterKeys { it in detachedWorkspaces })
        }

        val saveDesktopWorkspace by rememberUpdatedState<suspend () -> Boolean>({
            runtime.chartPreferences.setLastChart(chartSourceId, mainChart.symbol, mainChart.timeframe) &&
                runtime.chartPreferences.setExtraCharts(chartSourceId, extraCharts.map { Triple(it.id, it.symbol, it.timeframe) }) &&
                runtime.chartPreferences.setWorkspaces(chartSourceId, savedLayouts, savedRatios,
                    workspaceCells.map { Triple(it.id, it.symbol, it.timeframe) }, savedSelections, detachedWorkspaces, selectedWorkspace, workspaceOrder, savedSync, savedFlowWorkspaces,
                    studyPanes.toMap(), savedPaneFlows) &&
                (!supportsDetachedAccounts || runtime.workspaceAccounts.save(plugin.descriptor.id, savedDetachedAccounts.filterKeys { it in detachedWorkspaces })) &&
                runtime.chartPreferences.saveDisplayDefaults(defaultCandles) &&
                runtime.desktopLayout.save() && runtime.flushChartDrawings()
        })
        val layoutTarget by rememberUpdatedState<() -> String?>({
            if (accountOperationPending() || chartOpening || notice?.persistent == true || unreadFailures.isNotEmpty()) null
            else activeAccountWorkspace.takeIf { it in detachedWorkspaces } ?: selectedWorkspace
        })
        SideEffect { runtime.desktopWorkspaceCount.value = workspaceOrder.size }
        DisposableEffect(runtime, plugin) {
            val saver: suspend () -> Boolean = { saveDesktopWorkspace() }
            runtime.desktopWorkspaceSaver = saver
            runtime.desktopLayoutTarget = { layoutTarget() }
            onDispose {
                if (runtime.desktopWorkspaceSaver === saver) {
                    runtime.desktopWorkspaceSaver = null
                    runtime.desktopLayoutTarget = null
                    runtime.desktopWorkspaceCount.value = 0
                }
            }
        }

        fun showSymbol(value: String) {
            chosenSymbol = value
            restoring = null
        }
        fun updateSplitSlots(ids: Collection<String>, change: (ChartSlot) -> ChartSlot) {
            val changed = ids.mapNotNull { parkedCharts[it]?.let(change) }
            parkedCharts = parkedCharts + changed.associateBy { it.id }
        }
        fun selectChartSymbol(value: String) {
            showSymbol(value)
            val workspace = workspaceOf(activeChart)
            if (syncSettings(workspace).symbol) updateSplitSlots(splitIds(workspace)) { it.copy(symbol = value) }
        }
        fun chooseFlowSymbol(tab: OrderFlowWorkspace, value: String) {
            if ((!tab.detached && (tab !== orderFlowTab || !showOrderFlow)) || tab !in flowTabs || accountOperationPending()) return
            val spec = catalog.instruments.firstOrNull { it.symbol == value } ?: return
            if (spec == tab.instrument) return
            tab.instrument = spec
            focusedTrade = null
            focusedExecution = null
            selectedPositionId = null
        }
        /** The continuous chart of a contract, while one trades it or last did. A dated chart has only that contract's own, thinner history. */
        fun continuousChart(contract: String) = catalog.instruments.firstOrNull { it.isContinuous && it.priceSymbol == contract }?.symbol
        fun showContract(contract: String) {
            if (activeFlowTicket != null) {
                if (contract != ticketExecution) chooseFlowSymbol(activeFlowTicket, continuousChart(contract) ?: contract)
                return
            }
            if (contract != executionSymbol) selectChartSymbol(continuousChart(contract) ?: contract)
        }
        // A chart opens by hand only from the watch list, so a dated chart outside it came from a saved list click or the start-up fallback.
        val replacement = continuousChart(symbol).takeIf { restoring == null && !instrument.isContinuous && symbol !in watchSymbols }
        LaunchedEffect(replacement) { replacement?.let(::showSymbol) }
        fun chooseSymbol(value: String) {
            if (accountOperationPending()) return
            selectChartSymbol(value)
            focusedTrade = null
            focusedExecution = null
            selectedPositionId = null
            protection = null
            pendingEdit = null
            pendingProtection = null
            standaloneEdit = null
            confirmation = null
            mobileTab = 1
        }
        /** Makes [id] the chart the screen works on. It trades places with the active chart; each keeps its symbol and interval. */
        fun activateChart(id: String) {
            if (id.isFlowTab() || id == COPY_TAB) return // A virtual tab never replaces a regular chart slot.
            if ((id != activeChart || activeFlowChild != null) && accountOperationPending()) return
            activeFlowChild = null
            workspaceSelected[workspaceOf(id)] = id
            if (id == activeChart) return
            val target = parkedCharts[id] ?: return
            // The chart being left keeps what it was asked to show, also while that symbol is still being loaded.
            parkedCharts = parkedCharts - id + (activeChart to ChartSlot(activeChart, restoring ?: chosenSymbol, timeframe))
            activeChart = id
            if (target.symbol != chosenSymbol) {
                focusedTrade = null; focusedExecution = null; selectedPositionId = null
                protection = null; pendingEdit = null; pendingProtection = null; standaloneEdit = null; confirmation = null
            }
            // A symbol the broker has not loaded yet waits the way the saved chart does at start, and is not saved over meanwhile.
            if (catalog.instruments.any { it.symbol == target.symbol }) showSymbol(target.symbol) else restoring = target.symbol
            timeframe = target.timeframe
        }
        fun setRangesFor(ids: Collection<String>, ticks: Int?, rememberChoice: Boolean = false) {
            if (rangeFeed == null || ids.isEmpty()) return
            val targets = ids.toSet()
            scope.launch {
                if (!runtime.chartPreferences.setRangeTicksFor(targets, ticks, rememberChoice)) showNotice("无法保存图表周期，请重试", attention = true)
            }
        }
        fun intervalTargets(chartId: String): List<String> {
            val workspace = workspaceOf(chartId)
            return if (syncSettings(workspace).interval) splitIds(workspace) else listOf(chartId)
        }
        fun selectTimeframe(chartId: String, frame: Timeframe) {
            activateChart(chartId)
            if (activeChart != chartId) return
            timeframe = frame
            val targets = intervalTargets(chartId)
            updateSplitSlots(targets) { it.copy(timeframe = frame) }
            setRangesFor(targets, null)
        }
        fun transferFor(id: String, current: Timeframe) = ChartTransfer(runtime, id, current, rangeFeed != null,
            activate = {
                if (accountOperationPending()) false else {
                    activateChart(id)
                    activeChart == id
                }
            },
            setPeriod = { frame, ticks ->
                timeframe = frame
                val targets = intervalTargets(id)
                updateSplitSlots(targets) { it.copy(timeframe = frame) }
                setRangesFor(targets, ticks)
            })
        fun intervalsFor(chartId: String) = if (rangeFeed == null) intervals else intervals.copy(
            range = RangeIntervalOptions(rangeTicksFor(chartId),
                onSelect = { ticks ->
                    activateChart(chartId)
                    if (activeChart == chartId && !accountOperationPending()) {
                        val targets = intervalTargets(chartId)
                        updateSplitSlots(targets) { it.copy(timeframe = timeframe) }
                        setRangesFor(targets, ticks, rememberChoice = true)
                    }
                },
                onDiagnostics = { showRangeDiagnostics = true },
                custom = chartPreferences.customRangeTicks,
                onRemove = { ticks -> scope.launch {
                    if (!runtime.chartPreferences.forgetCustomRange(ticks)) showNotice("无法保存图表周期，请重试", attention = true)
                } }),
        )
        fun newPaneFlow(id: String, spec: Instrument, frame: Timeframe, view: ChartFlowView? = null) =
            OrderFlowWorkspace(id, spec, frame, runtime.indicatorsForChart(flowToolsId(id, id)), id = id,
                preferences = FlowViewStore(runtime.orderFlowStore(), "pane-$id")
            ).also { tab ->
                // An explicit layout beats the last-used settings or template on this device.
                if (view?.product == spec.flowProduct()) tab.controls.restoreSettings(view.settings)
                tab.controls.period = frame
            }

        val tapeSource = chartFeed.marketData
        val restoreFlows = (flowSnapshots.keys + flowWorkspaces).intersect(liveChartIds)
        LaunchedEffect(chartFeed, catalog.instruments, restoreFlows, tapeSource, phoneWorkspace, mainChart, extraCharts, workspaceCells) {
            if (tapeSource != null && !phoneWorkspace) restoreFlows.forEach { id ->
                if (id !in paneFlows) {
                    val slot = chartSlot(id) ?: return@forEach
                    val spec = catalog.instruments.firstOrNull { it.symbol == slot.symbol } ?: return@forEach
                    paneFlows[id] = newPaneFlow(id, spec, slot.timeframe, flowSnapshots[id])
                }
            }
        }
        val workspaceTapes = if (tapeSource != null && !phoneWorkspace) {
            val panes = mutableMapOf<OrderFlowWorkspace, Pair<Instrument, Timeframe>>()
            for (id in liveChartIds) {
                val tab = paneFlows[id] ?: continue
                val slot = chartSlot(id) ?: continue
                val spec = catalog.instruments.firstOrNull { it.symbol == slot.symbol } ?: continue
                panes[tab] = spec to slot.timeframe
            }
            rememberWorkspaceTapes(chartFeed, tapeSource, panes)
        } else emptyMap()
        // When the last docked workspace leaves, prepare its replacement before moving the original.
        fun openChart(replacing: String? = null, duplicate: String? = null,
            blank: Boolean = false, template: ChartTemplate? = null, orderFlow: Boolean = false) {
            if (chartOpening || cloudOpening || accountOperationPending()) return
            if (chartOrder.size >= ChartPreferences.MAX_EXTRA_CHARTS) { showNotice("最多同时打开 ${ChartPreferences.MAX_EXTRA_CHARTS} 个图表窗口", attention = true); return }
            val id = generateSequence(1) { it + 1 }.map { "c$it" }.first { it !in chartOrder }
            val original = replacing ?: duplicate
            val clean = blank || template != null
            val host = selectedWorkspace
            val sources = if (original != null) splitIds(original).map { chartSlot(it) ?: return }
                else if (clean) listOf(chartSlot(workspaceSelected[host] ?: host) ?: return)
                else listOf(ChartSlot(activeChart, restoring ?: chosenSymbol, timeframe))
            val flowSpec = if (orderFlow) {
                catalog.instruments.firstOrNull { it.symbol == sources.first().symbol } ?: run {
                    showNotice("合约尚未就绪，请稍后再新建订单流", attention = true)
                    return
                }
            } else null
            val layout = original?.let { layoutOf(it) } ?: ChartSplitLayout.SINGLE
            val ratios = original?.let { workspaceRatios[it]?.toMap() }.orEmpty()
            val sync = original?.let { syncSettings(it) }
            val selected = sources.indexOfFirst { it.id == workspaceSelected[original] }.coerceAtLeast(0)
            val prefs = chartPreferences
            val copies = sources.mapIndexed { index, source -> source.copy(id = cellId(id, index)) }
            val settings = sources.map { if (clean) IndicatorSettings(template?.indicators.orEmpty())
                else runtime.indicatorsForChart(it.id).settings.value }
            val ranges = sources.map { rangeTicksFor(it.id) }
            val copiedViews = if (original == null) emptyMap() else sources.mapIndexedNotNull { index, slot ->
                flowViewFor(slot.id)?.let { copies[index].id to it }
            }.toMap()
            chartOpening = true
            scope.launch {
                try {
                    if (!runtime.prepareNewDrawingLayout(id)) error("新布局的绘图设置无法保存")
                    for ((index, source) in sources.withIndex()) {
                        val dest = copies[index].id
                        if (!clean) runtime.drawingsForChart(dest).copySymbolFrom(runtime.drawingsForChart(source.id), source.symbol)
                        if (original != null || orderFlow) {
                            val indicators = if (original != null) runtime.indicatorsForChart(flowToolsId(source.id, source.id)).settings.value
                                else settings[index]
                            check(runtime.indicatorsForChart(flowToolsId(dest, dest)).initializeSplit(indicators)) { "订单流指标设置无法保存" }
                        }
                        if (!runtime.indicatorsForChart(dest).apply(settings[index])) error("指标设置无法保存")
                        if (!runtime.chartPreferences.setRangeTicksFor(dest, ranges[index])) error("图表周期无法保存")
                        if (original != null) {
                            check(runtime.chartPreferences.copyCellDisplay(source.id, listOf(dest))) { "图表显示设置无法保存" }
                        }
                        if (original != null || clean) {
                            check(runtime.chartPreferences.setChartStyleFor(dest, prefs.styleForChart(source.id))) { "图表样式无法保存" }
                        }
                    }
                    val axis = template?.axis ?: if (original != null) prefs.axisForLayout(original)
                        else prefs.axisForLayout(host).copy(bidAskLines = false, showExtremes = false)
                    // Only an explicit copy or a replacement inherits the old tab's per-layout settings.
                    val sourceDisplay = if (original != null) prefs.displayFor(original) else LayoutDisplay()
                    check(runtime.chartPreferences.updateDisplay(id) {
                        sourceDisplay.copy(candleColors = defaultCandles + sourceDisplay.candleColors)
                    }) { "图表显示设置无法保存" }
                    check(runtime.chartPreferences.setWorkspaceAxis(id,axis)) { "价格轴设置无法保存" }
                    if (accountOperationPending() || original != null && (original !in workspaceOrder || original in detachedWorkspaces)) return@launch
                    if ((clean || duplicate != null) && selectedWorkspace != host) return@launch
                    if (flowSpec != null && (plugin.catalog.value.instruments.none { it.symbol == flowSpec.symbol } ||
                        chartFeed.marketData == null)) return@launch
                    localLinks?.invoke(id)
                    communityTabs?.catalog?.let { bridge ->
                        when {
                            duplicate != null -> bridge.copied(duplicate,id)
                            template != null -> bridge.template(id,template.name)
                            else -> bridge.close(id)
                        }
                    }
                    if (original != null) {
                        copies.forEachIndexed { index, slot -> studyPanes[slot.id] = studyFor(sources[index].id) }
                        flowSnapshots.putAll(copiedViews)
                        if (original in flowWorkspaces) flowWorkspaces = flowWorkspaces + id
                    }
                    if (flowSpec != null) {
                        flowWorkspaces = flowWorkspaces + id
                        paneFlows[id] = newPaneFlow(id, flowSpec, copies.first().timeframe)
                    }
                    parkedCharts = parkedCharts + copies.associateBy { it.id }
                    chartOrder = chartOrder + id
                    workspaceOrder = workspaceOrder + id
                    workspaceLayouts[id] = layout
                    workspaceRatios[id] = mutableStateMapOf<String, Float>().apply { putAll(ratios) }
                    if (sync != null) workspaceSync[id] = sync
                    if (replacing != null) {
                        detachedAccounts[replacing] = mainAccountId
                        unresolvedDetachedAccounts.remove(replacing)
                        detachedWorkspaces = detachedWorkspaces + replacing
                        activeWindow = null
                    }
                    selectedWorkspace = id
                    activateChart(copies[selected].id)
                } catch (cancel: CancellationException) { throw cancel }
                  catch (error: Exception) { showNotice("新建窗口失败：${error.message ?: "请重试"}", attention = true) }
                finally { chartOpening = false }
            }
        }
        fun selectSplitLayout(workspace: String, layout: ChartSplitLayout) {
            if (chartOpening || cloudOpening || accountOperationPending()) return
            val ids = (0 until layout.count).map { cellId(workspace, it) }
            // A saved cell is authoritative, including a saved, deliberately empty indicator list.
            // New cells inherit the root, even when the user opened the menu on another pane.
            val root = chartSlot(workspace) ?: return
            val missing = ids.filter { chartSlot(it) == null }
            val originalRange = rangeTicksFor(workspace)
            fun reveal() {
                if (workspace !in workspaceOrder || accountOperationPending()) return
                if ((workspaceSelected[workspace] ?: workspace) !in ids) workspaceSelected[workspace] = workspace
                if (workspaceOf(activeChart) == workspace && activeChart !in ids) activateChart(workspace)
                parkedCharts = parkedCharts + missing.associateWith { root.copy(id = it) }
                val source = chartSlot(workspaceSelected[workspace] ?: workspace) ?: root
                val synchronization = syncSettings(workspace)
                val targets = ids - source.id
                if (synchronization.symbol || synchronization.interval) updateSplitSlots(targets) { slot -> slot.copy(
                    symbol = if (synchronization.symbol) source.symbol else slot.symbol,
                    timeframe = if (synchronization.interval) source.timeframe else slot.timeframe)
                }
                if (synchronization.interval) setRangesFor(targets, rangeTicksFor(source.id))
                else setRangesFor(missing, originalRange)
                workspaceLayouts[workspace] = layout
                chartLink(workspace).alignFrom(source.id.takeIf { layout.count > 1 && (synchronization.time || synchronization.dateRange) })
            }
            if (missing.isEmpty()) { reveal(); return }
            val view = flowViewFor(workspace)
            val spec = if (view != null) catalog.instruments.firstOrNull { it.symbol == root.symbol } else null
            val studies = studyFor(workspace)
            val stack = runtime.indicatorsForChart(workspace).settings.value
            val flowStack = runtime.indicatorsForChart(flowToolsId(workspace, workspace)).settings.value
            // Do not publish a new cell until its private copy is durable. A failed write can be retried.
            chartOpening = true
            scope.launch {
                try {
                    for (id in missing) {
                        check(runtime.indicatorsForChart(id).initializeSplit(stack))
                        check(runtime.indicatorsForChart(flowToolsId(id, id)).initializeSplit(flowStack))
                    }
                    check(runtime.chartPreferences.copyCellDisplay(workspace, missing))
                    if (workspace !in workspaceOrder || accountOperationPending()) return@launch
                    for (id in missing) {
                        studyPanes[id] = studies
                        if (view != null) {
                            flowSnapshots[id] = view
                            if (spec != null && tapeSource != null && !phoneWorkspace) {
                                paneFlows[id] = newPaneFlow(id, spec, root.timeframe, view)
                            }
                        }
                    }
                    reveal()
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { showNotice("分屏设置无法保存，请检查存储后重试。", attention = true) }
                finally { chartOpening = false }
            }
        }
        fun changeChartSync(workspace: String, next: ChartSyncSettings) {
            if (accountOperationPending()) return
            val previous = syncSettings(workspace)
            val source = chartSlot(workspaceSelected[workspace] ?: workspace) ?: return
            workspaceSync[workspace] = next
            val targets = splitIds(workspace) - source.id
            if (next.symbol && !previous.symbol) updateSplitSlots(targets) { it.copy(symbol = source.symbol) }
            if (next.interval && !previous.interval) {
                updateSplitSlots(targets) { it.copy(timeframe = source.timeframe) }
                setRangesFor(targets, rangeTicksFor(source.id))
            }
            val link = chartLink(workspace)
            if (!next.crosshair) link.clearCursor()
            if (next.time != previous.time || next.dateRange != previous.dateRange) {
                link.alignFrom(source.id.takeIf { next.time || next.dateRange })
            }
        }
        fun reorderWorkspaces(visibleOrder: List<String>) {
            val currentVisible = workspaceOrder.filterNot { it in detachedWorkspaces }
            if (visibleOrder.size != currentVisible.size || visibleOrder.toSet() != currentVisible.toSet()) return
            val reordered = visibleOrder.iterator()
            workspaceOrder = workspaceOrder.map { if (it in detachedWorkspaces) it else reordered.next() }
        }
        fun selectWorkspace(id: String) {
            if (accountOperationPending()) return
            if (id !in workspaceOrder || id in detachedWorkspaces) return
            activeWindow = null
            selectedWorkspace = id
            activateChart(workspaceSelected[id] ?: id)
        }
        fun detachWorkspace(id: String) {
            if (accountOperationPending()) return
            if (id in detachedWorkspaces) return
            val remaining = workspaceOrder.filter { it != id && it !in detachedWorkspaces }
            if (id !in workspaceOrder) return
            if (remaining.isEmpty()) { openChart(replacing = id); return }
            detachedAccounts[id] = if (workspaceOf(activeChart) == id) accountId else mainAccountId
            unresolvedDetachedAccounts.remove(id)
            detachedWorkspaces = detachedWorkspaces + id
            if (selectedWorkspace == id) selectWorkspace(remaining.first())
        }
        fun dockWorkspace(id: String) {
            if (accountOperationPending()) return
            detachedWorkspaces = detachedWorkspaces - id
            detachedAccounts.remove(id)
            unresolvedDetachedAccounts.remove(id)
            detachedOrderRequests.remove(id)
            selectedWorkspace = id
            activateChart(workspaceSelected[id] ?: id)
        }
        fun closeChart(id: String) {
            if (accountOperationPending()) return
            if (id !in workspaceOrder || id in detachedWorkspaces) return
            val fallback = workspaceOrder.firstOrNull { it != id && it !in detachedWorkspaces } ?: return
            if (workspaceOf(activeChart) == id) activateChart(workspaceSelected[fallback] ?: fallback)
            if (selectedWorkspace == id) selectedWorkspace = fallback
            detachedWorkspaces = detachedWorkspaces - id
            detachedAccounts.remove(id)
            unresolvedDetachedAccounts.remove(id)
            detachedOrderRequests.remove(id)
            paneFlows.keys.filter { workspaceOf(it) == id }.forEach { paneFlows.remove(it)?.lineGesture?.cancelDrag() }
            flowSnapshots.keys.filter { workspaceOf(it) == id }.forEach { flowSnapshots.remove(it) }
            studyPanes.keys.filter { workspaceOf(it) == id }.forEach { studyPanes.remove(it) }
            flowWorkspaces = flowWorkspaces - id
            orderSessions.keys.removeAll { workspaceOf(it.substringBefore('/')) == id }
            parkedCharts = parkedCharts.filterKeys { workspaceOf(it) != id }
            workspaceLayouts.remove(id)
            workspaceRatios.remove(id)
            workspaceSync.remove(id)
            chartLinks.remove(id)
            workspaceSelected.remove(id)
            localLinks?.invoke(id)
            communityTabs?.catalog?.close?.invoke(id)
            chartOrder = chartOrder - id
            workspaceOrder = workspaceOrder - id
            runtime.desktopLayout.setWindowBounds(chartWindowKey(id), null)
            scope.launch {
                runtime.chartPreferences.removeDisplay(id)
                runtime.chartPreferences.setWorkspaceAxis(id, null)
                runtime.chartPreferences.clearChartSessions((0 until ChartPreferences.MAX_WORKSPACE_PANES).map { cellId(id, it) }.toSet())
                runtime.desktopLayout.save()
            }
        }
        val restoreDesktopWorkspace = LocalChartPlatform.current == ChartPlatform.DESKTOP && panelWindows
        LaunchedEffect(plugin, restoreDesktopWorkspace) {
            if (restoreDesktopWorkspace) activateChart(workspaceSelected[selectedWorkspace] ?: selectedWorkspace)
        }
        fun clearAccountEditors() {
            confirmation = null; protection = null; pendingEdit = null; pendingProtection = null; standaloneEdit = null
            // A review opened in another window must not survive a global account change.
            cancelReview = null
            flattenReview = null
            focusedTrade = null; focusedExecution = null; selectedPositionId = null
            showOrder = false; showDraft = false; orderPanelState = MobileOrderPanelState.CLOSED
        }
        fun chooseBroker(value: String) {
            if (!accountOperationPending() && value != plugin.descriptor.id) {
                clearAccountEditors()
                if (value == HYPERPROP_BROKER_ID) { pendingHyperpropAccount = null; hyperpropSourceError = null; showHyperpropSource = true }
                else selectBroker(value)
            }
        }
        fun chooseAccount(value: String) {
            if (!accountOperationPending() && catalog.accounts.any { it.id == value }) {
                if (value != mainAccountId) clearAccountEditors()
                manuallySelected = true
                chosenAccountId = value
                loginScope.launch { runtime.savedLogins.select(plugin.descriptor.id, value) }
            }
        }
        fun chooseDetachedAccount(workspace: String, value: String) {
            if (accountOperationPending() ||
                workspace !in detachedWorkspaces || catalog.accounts.none { it.id == value } ||
                (plugins.firstOrNull { it.descriptor.id == brokerId } ?: plugins.firstOrNull()) !== plugin) return
            if ((detachedAccounts[workspace] ?: mainAccountId) != value) clearAccountEditors()
            detachedAccounts[workspace] = value
            unresolvedDetachedAccounts.remove(workspace)
            activeWindow = chartWindowKey(workspace)
            activateChart(workspaceSelected[workspace] ?: workspace)
        }
        fun chooseDesktopAccount(target: BrokerPlugin, child: String) {
            if (accountOperationPending() || registry.plugins.none { it === target } ||
                target.catalog.value.accounts.none { it.id == child } ||
                (registry.plugins.firstOrNull { it.descriptor.id == brokerId } ?: registry.plugins.firstOrNull()) !== plugin) return
            if (target === plugin) return chooseAccount(child)
            clearAccountEditors()
            val id = target.descriptor.id
            if (id == HYPERPROP_BROKER_ID) {
                pendingHyperpropAccount = child
                hyperpropSourceError = null
                showHyperpropSource = true
                return
            }
            manuallySelected = true
            requestedChild = target to child
            brokerId = id
            loginScope.launch { runtime.savedLogins.select(id, child) }
        }
        /** An account switch in another window can precede this window's next recomposition. */
        fun flowContextCurrent() = activeFlowTicket != null && activeFlowTicket === tradingFlow() &&
            activeFlowTicket.instrument.symbol == ticketInstrument.symbol &&
            plugin.catalog.value.instruments.firstOrNull { it.symbol == ticketInstrument.symbol } == ticketInstrument &&
            mainAccountId == accountId
        fun ticketContextChanged() = if (activeFlowTicket != null) !flowContextCurrent() else
            (restoring != null && restoring != symbol) || tradingFlow() != null
        fun accountContextCurrent(): Boolean {
            val currentBroker = plugins.firstOrNull { it.descriptor.id == brokerId } ?: plugins.firstOrNull()
            val workspace = workspaceOf(activeChart)
            if (workspace in unresolvedDetachedAccounts) return false
            val detached = detachedAccounts[workspace]
            if (detached != null && catalog.accounts.none { it.id == detached }) return false
            val currentAccount = detached ?: chosenAccountId.takeIf { id -> catalog.accounts.any { it.id == id } } ?: catalog.accounts.first().id
            return currentBroker === plugin && currentAccount == accountId
        }
        fun changeDraft(value: OrderDraft) {
            if (ticket.applyingPreset) {
                draft = value
                showDraft = true
                return
            }
            if (value.side == draft.side && value.kind == draft.kind) {
                if (value.stopLoss != draft.stopLoss || value.stopLossEnabled != draft.stopLossEnabled)
                    ticket.terms = ticket.terms.copy(sl = TicketUnit.PRICE)
                if (value.takeProfit != draft.takeProfit || value.takeProfitEnabled != draft.takeProfitEnabled)
                    ticket.terms = ticket.terms.copy(tp = TicketUnit.PRICE)
            }
            // Side/kind changes may seed reference protection for a manual ticket. Sizing uses the user's SL.
            draft = if (sizeByRisk && (value.side != draft.side || value.kind != draft.kind))
                value.copy(stopLoss = draft.stopLoss, stopLossEnabled = draft.stopLossEnabled)
            else value
            showDraft = true
        }
        fun perform(onAccepted: () -> Unit = {}, requireCurrentAccount: Boolean = true, closing: Position? = null,
            entry: OrderRequest? = null, cancelling: PendingOrder? = null, action: suspend () -> TradeResult) {
            if (busy) return
            if (requireCurrentAccount && !accountContextCurrent()) {
                showNotice("账户已切换，请重新检查后操作", attention = true)
                return
            }
            busy = true
            val origin = accountName
            val tracked = (entry ?: cancelling?.request)?.takeIf { reviewDesktop && closing == null }
            if (tracked != null && notice?.persistent != true && (closingNotice == null || closingNotice?.id != notice?.id)) {
                notice = TradingNotice(++nextNoticeId, "$origin · ${tracked.symbol}",
                    stage = if (cancelling != null) OrderStage.CANCELLING else OrderStage.SUBMITTING)
            }
            scope.launch {
                try {
                    val result = action()
                    runtime.save()
                    val attention = !result.accepted || result.outcome == CommandOutcome.UNKNOWN
                    if (tracked == null || !accountContextCurrent()) {
                        showNotice("$origin：${result.message}", attention = attention)
                    } else {
                        val stage = result.orderStage(cancelling != null)
                        val id = cancelling?.id ?: result.entityId
                        val receipt = if (attention || id.isNullOrBlank()) null else
                            OrderReceipt(accountId, id, tracked, cancelling != null, cancelling?.filledLotsHundredths ?: 0L)
                        notice = TradingNotice(++nextNoticeId, "$origin：${result.message}",
                            if (attention) NoticeTone.ATTENTION else NoticeTone.INFO, persistent = attention, stage = stage, receipt = receipt)
                    }
                    if (closing != null && plugin is TradovateBroker && result.outcome == CommandOutcome.UNKNOWN && accountContextCurrent()) {
                        closingNotice = PendingCloseNotice(nextNoticeId, accountId, closing, origin, "$origin：${result.message}")
                    }
                    if (result.accepted && result.outcome == CommandOutcome.ACCEPTED) {
                        if (!reviewDesktop) showDraft = false
                        onAccepted()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    showNotice("操作失败：${error.message}", attention = true)
                } finally { busy = false }
            }
        }
        fun breakEvenPrice(position: Position): Long? =
            plugin.instruments.firstOrNull { it.symbol == position.symbol }?.let(position::breakEvenStop)

        fun editProtection(position: Position, sl: Long? = position.stopLoss, tp: Long? = position.takeProfit,
            fromChart: Boolean = false, immediately: Boolean = false) {
            if (!plugin.capabilities.modifyProtection || !position.protectionEditable || busy) return
            val spec = plugin.instruments.firstOrNull { it.symbol == position.symbol }
                ?: run { showNotice("品种或账户已切换，请重新选择仓位", attention = true); return }
            if (immediately || fromChart && skipConfirmation) {
                val current = session.state.value.positions.firstOrNull { it.id == position.id }
                val error = when {
                    current == null || current.version != position.version || current.entryPrice != position.entryPrice ||
                        current.stopLoss != position.stopLoss || current.takeProfit != position.takeProfit -> "仓位或止损/止盈已更新，请重新选择"
                    else -> protectionEditError(plugin.capabilities, current, sl, tp)
                        ?: positionProtectionError(spec, current, plugin.market.value.quotes[current.symbol], sl, tp)
                }
                if (error != null) { showNotice(error, attention = true); return }
                perform { session.modifyProtection(requestId(), position.id, position.version, sl, tp) }
                return
            }
            showContract(position.symbol)
            selectedPositionId = position.id
            pendingProtection = null
            protection = ProtectionEdit(position, sl?.let(spec::formatPrice) ?: "", tp?.let(spec::formatPrice) ?: "")
        }

        /** Opens the confirmation for a pending entry's stop loss / take profit, prefilled with [sl] and [tp]. */
        fun editPendingProtection(order: PendingOrder, sl: Long? = order.request.stopLoss, tp: Long? = order.request.takeProfit, fromChart: Boolean = false) {
            if (busy) return
            val current = session.state.value.orders.firstOrNull { it.id == order.id }
            if (current == null || current.version != order.version || current.request != order.request || current.role != OrderRole.ENTRY ||
                !current.editable || !current.protectionEditable || !plugin.capabilities.modifyPendingProtection) {
                showNotice("订单状态或保护关联已变化，请重新选择", attention = true)
                return
            }
            val spec = catalog.instruments.firstOrNull { it.symbol == current.request.symbol } ?: return
            if (fromChart && skipConfirmation) {
                val error = pendingProtectionEditError(plugin.capabilities, current, sl, tp)
                    ?: if (listOfNotNull(sl, tp).any { it <= 0 || it % spec.tickSize != 0L }) "价格须大于零并符合最小变动单位"
                    else session.previewOrderProtection(current.id, sl, tp).errors.firstOrNull()
                if (error != null) { showNotice(error, attention = true); return }
                perform { session.modifyOrderProtection(requestId(), current.id, current.version, sl, tp) }
                return
            }
            showContract(current.request.symbol)
            protection = null
            pendingEdit = null
            showDraft = false
            pendingProtection = PendingProtectionEdit(current, sl?.let(spec::formatPrice) ?: "", tp?.let(spec::formatPrice) ?: "")
        }

        /**
         * One order changed on its own, apart from the position or entry it may belong to: a line dragged on the chart, or
         * the trade list's button. A drag goes out at once without confirmations; anything else opens the dialog.
         */
        fun changeAlone(order: PendingOrder, price: Long, lots: Long, fromChart: Boolean) {
            if (busy) return
            val current = session.state.value.orders.firstOrNull { it.id == order.id }
            if (current == null || current.version != order.version || !current.standaloneEditable) {
                showNotice("订单状态已变化，请重新选择", attention = true)
                return
            }
            if (fromChart && skipConfirmation) {
                val estimate = session.previewOrderChange(current.id, price, lots)
                if (!estimate.valid) { showNotice(estimate.errors.firstOrNull() ?: "改单价格无效", attention = true); return }
                perform { session.changeOrder(requestId(), current.id, current.version, price, lots) }
                return
            }
            val spec = catalog.instruments.firstOrNull { it.symbol == current.request.symbol } ?: return
            showContract(current.request.symbol)
            protection = null
            pendingProtection = null
            pendingEdit = null
            showDraft = false
            standaloneEdit = StandaloneOrderEdit(current, spec.formatPrice(price), spec.formatQuantity(lots))
        }

        fun editPending(order: PendingOrder, price: Long = order.request.entryPrice!!, fromChart: Boolean = false) {
            if (busy) return
            val current = session.state.value.orders.firstOrNull { it.id == order.id }
            if (current == null || current.version != order.version || current.role != order.role || current.request != order.request) {
                showNotice("订单状态或保护关联已变化，请重新选择", attention = true)
                return
            }
            // A stop or target that cannot move with its position moves on its own.
            if (current.standaloneEditable) { changeAlone(current, price, current.request.lotsHundredths, fromChart); return }
            if (!current.editable) {
                showNotice("订单状态或保护关联已变化，请重新选择", attention = true)
                return
            }
            if (current.isProtection) {
                val position = session.state.value.positions.firstOrNull { it.id == current.positionId && it.protectionEditable }
                if (position == null) { showNotice("保护单尚未唯一关联到当前仓位", attention = true); return }
                pendingEdit = null
                editProtection(position, if (current.role == OrderRole.STOP_LOSS) price else position.stopLoss,
                    if (current.role == OrderRole.TAKE_PROFIT) price else position.takeProfit, fromChart)
                return
            }
            if (current.role != OrderRole.ENTRY || !plugin.capabilities.modifyPendingOrders) return
            if (fromChart && skipConfirmation) {
                val estimate = session.previewOrderModification(current.id, price)
                if (!estimate.valid) { showNotice(estimate.errors.firstOrNull() ?: "改单价格无效", attention = true); return }
                perform { session.modifyOrder(requestId(), current.id, current.version, price) }
                return
            }
            val spec = catalog.instruments.firstOrNull { it.symbol == current.request.symbol } ?: return
            showContract(current.request.symbol)
            protection = null
            pendingProtection = null
            showDraft = false
            pendingEdit = PendingEntryEdit(current, spec.formatPrice(price))
        }

        val workspaceHelp = remember(runtime) { WorkspaceHelpState(runtime.helpProgress) }
        val privateCalendar = rememberPersonalCalendar(runtime)
        val copySelection = if (LocalCopyDock.current == null) null else {
            // Keep the same account picker checks, editor cleanup and saved child as the main toolbar.
            val logins = plugins
            CopyAccountSelection(plugin.descriptor.id, mainAccountId, !accountOperationPending()) { login, child ->
                val target = logins.singleOrNull { it.descriptor.id == login }
                if (target != null && target.market.value.let { it.connected && it.tradingReady } &&
                    target.catalog.value.accounts.singleOrNull { it.id == child }?.readOnly == false)
                    chooseDesktopAccount(target, child)
            }
        }
        CompositionLocalProvider(LocalTicketEditor provides ticket, LocalManualProgress provides runtime.helpProgress,
            LocalPersonalCalendar provides privateCalendar, LocalCopyAccountSelection provides copySelection) {
        Surface(Modifier.fillMaxSize(), color = colors.Shell) {
            val density = LocalDensity.current
            val imeBottom = WindowInsets.ime.getBottom(density)
            val keyboardOpen = imeBottom > 0
            val focusManager = LocalFocusManager.current
            val windowChromeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            val exitGuard = LocalReplayExitGuard.current
            DisposableEffect(exitGuard, replayTab) {
                exitGuard?.tab = replayTab
                onDispose { exitGuard?.tab = null }
            }
            var chartFullscreen by remember { mutableStateOf(false) }
            var fullscreenTicket by remember { mutableStateOf(false) }
            val detachedFullscreen = remember { mutableStateMapOf<String, Boolean>() }
            val detachedFullscreenTicket = remember { mutableStateMapOf<String, Boolean>() }
            fun workspaceFullscreen(id: String) = if (id in detachedWorkspaces) detachedFullscreen[id] == true else chartFullscreen
            LaunchedEffect(detachedWorkspaces, flowChildren.keys) {
                ((detachedFullscreen.keys + detachedFullscreenTicket.keys) - detachedWorkspaces - flowChildren.keys).forEach { detachedFullscreen.remove(it); detachedFullscreenTicket.remove(it) }
            }
            val fullscreenFocus = remember { FocusRequester() }
            val workspaceHasFocus = remember { mutableStateOf(false) }
            val desktopKeyboard = LocalChartPlatform.current == ChartPlatform.DESKTOP
            LaunchedEffect(workspaceHelp.visible, desktopKeyboard) {
                if (desktopKeyboard && !workspaceHelp.visible) {
                    // BoxWithConstraints removes the reader during layout, after this effect starts.
                    // Wait for its focus to leave, then preserve any active order field.
                    withFrameNanos { }
                    if (workspaceHelp.mounted && !workspaceHasFocus.value) fullscreenFocus.requestFocus()
                }
            }
            val fullFlowWindow = showOrderFlow && !showCommunity && orderFlowTab?.focused == true
            val fullWindow = (chartFullscreen || fullFlowWindow) && !replayActive
            ChartFullscreenEffect(fullWindow)
            LaunchedEffect(fullWindow) { if (fullWindow) fullscreenFocus.requestFocus() }
            LaunchedEffect(fullFlowWindow, orderFlowTab?.id, showOrderFlow) { if (showOrderFlow || !chartFullscreen) fullscreenTicket = false }
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(windowChromeInsets).focusRequester(fullscreenFocus)
                .onFocusChanged { workspaceHasFocus.value = it.hasFocus }.onPreviewKeyEvent { event ->
                val selectedPane = workspaceSelected[selectedWorkspace] ?: selectedWorkspace
                val selectedFlow = if (showOrderFlow) orderFlowTab else paneFlows[selectedPane]
                if (!copyVisible && !replayActive && !showCommunity && event.key == Key.Escape &&
                    event.type == KeyEventType.KeyDown && selectedFlow?.lineGesture?.cancelDrag() == true) {
                    true
                } else if (showOrderFlow && !replayActive && !showCommunity && orderFlowTab?.focused == true &&
                    event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    orderFlowTab?.focused = false
                    true
                } else if (!replayActive && !chartFullscreen && !showCommunity && !showSettings &&
                    !showIndicators && confirmation == null &&
                    !(event.key == Key.F1 && tradingPreferences.keyboardTrading &&
                        tradingPreferences.shortcuts?.ownerOf("F1") != null) && workspaceHelp.key(event)) true
                else if (!replayActive && chartFullscreen && event.key == Key.Escape && event.type == KeyEventType.KeyDown &&
                    !runtime.drawingsForChart(selectedFlow?.toolsId ?: activeChart).capturesEscape) {
                    chartFullscreen = false; fullscreenTicket = false; true
                } else false
            }.focusable()) {
                val nativeDesktop = LocalChartPlatform.current == ChartPlatform.DESKTOP
                val desktopPreview = nativeDesktop
                val flatTicket = desktopPreview && account.flatForTicket(accountId, ticketInstrument)
                val showTicketLines = showDraft && (!desktopPreview || (orderSession.desktopFormOpen && flatTicket))
                // Measure the workspace outside IME padding. On platforms that resize the host view first,
                // defer a height decrease briefly until the IME visibility signal has had time to arrive.
                val unoccludedHeight = remember(maxWidth, nativeDesktop) { mutableStateOf(maxHeight) }
                val observedHeight = maxHeight
                LaunchedEffect(observedHeight, keyboardOpen) {
                    if (!keyboardOpen) {
                        if (observedHeight < unoccludedHeight.value) delay(1500)
                        unoccludedHeight.value = observedHeight
                    }
                }
                val layoutHeight = if (nativeDesktop) maxHeight else maxOf(unoccludedHeight.value, maxHeight)
                // Tablet sizes use the desktop workspace in both orientations. The actual window host is
                // still desktop-only, so tabs can be reordered on tablets but cannot become OS windows.
                val systemBars = WindowInsets.systemBars
                val direction = LocalLayoutDirection.current
                val sizeWithBars = with(density) {
                    DpSize(maxWidth + (systemBars.getLeft(density, direction) + systemBars.getRight(density, direction)).toDp(),
                        layoutHeight + (systemBars.getTop(density) + systemBars.getBottom(density)).toDp())
                }
                val tablet = !nativeDesktop && minOf(sizeWithBars.width, sizeWithBars.height) >= 600.dp
                val desktop = tablet || copyVisible || (maxWidth >= 900.dp && layoutHeight >= 600.dp)
                val desktopStyle = nativeDesktop || tablet
                val flowAvailable = desktopStyle && chartFeed.marketData != null
                val flowTab = orderFlowTab.takeIf { flowAvailable }
                val flowVisible = flowTab != null && showOrderFlow && !showCommunity && !replayActive
                val flowFocus = flowVisible && flowTab.focused
                LaunchedEffect(flowAvailable) { if (!flowAvailable) closeOrderFlow() }
                if (desktopStyle) PersonalCalendarWorker(privateCalendar, plugin.descriptor.id, mainAccountId)
                val panelMode by runtime.tradingPreferences.desktopOrderMode.collectAsState()
                val floatingPanel = panelMode == com.unitrading.app.DesktopOrderMode.FLOATING
                val floatingMode = desktopStyle && (flowFocus || floatingPanel)
                val phoneScreen = !nativeDesktop && !tablet && !desktop
                val priceAxis = remember(phoneScreen, selectedPriceAxis, chartPreferences.priceAxisConfigured) {
                    chartPreferences.axisForScreen(phoneScreen, selectedPriceAxis)
                }
                LaunchedEffect(desktop, desktopStyle) {
                    if (!desktop || !desktopStyle) { chartFullscreen = false; fullscreenTicket = false }
                }
                val portraitTablet = tablet && sizeWithBars.height > sizeWithBars.width
                val tier = when {
                    portraitTablet -> TabletTier.DRAWER
                    tablet -> tabletTier(maxWidth)
                    else -> null
                }
                val wide = if (tablet) tier == TabletTier.DUAL else desktop && maxWidth >= 1240.dp
                var tabletReset by remember { mutableIntStateOf(0) }
                // Retain the visible ticket when crossing layout tiers. Never write an orientation
                // change to the user's saved docking or floating preference.
                val lastOrderVisible = remember(runtime, floatingMode, tabletReset) { mutableStateOf<Boolean?>(null) }
                val tabletSlot = remember(runtime, tier, floatingMode, tabletReset) {
                    if (tier == null || tier == TabletTier.DUAL) null
                    else TabletSlot(tier, runtime.desktopLayout.preferences.value, floatingMode).apply {
                        if (!floatingMode && lastOrderVisible.value == true) pane = TabletPane.ORDER
                        else if (lastOrderVisible.value == false && pane == TabletPane.ORDER) dismiss()
                    }
                }
                if (tablet) {
                    val panels by runtime.desktopLayout.preferences.collectAsState()
                    val orderVisible = if (tabletSlot != null) tabletSlot.pane == TabletPane.ORDER else panels.orderOpen
                    SideEffect { lastOrderVisible.value = !floatingMode && orderVisible }
                }
                var tabletTools by remember(tabletReset) { mutableStateOf(true) }
                val compact = !desktop
                val accountPickerWidth = if (maxWidth >= 1200.dp) 320.dp else 240.dp
                val tabletWorkspaces = tablet
                SideEffect { tabletWorkspaceTabsVisible = tabletWorkspaces }
                val chartWindowsShown = (nativeDesktop && desktop && panelWindows) || tabletWorkspaces
                fun changeAxis(chart: String, value: com.unitrading.chart.PriceAxisSettings) {
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        runtime.chartPreferences.setLayoutAxis(chart, value)
                    }
                }
                val primaryWorkspace = if (chartWindowsShown || phoneScreen || MAIN_CHART !in workspaceOrder) selectedWorkspace else MAIN_CHART
                val splitAvailable = desktop || phoneScreen || (maxWidth >= 600.dp && layoutHeight >= 550.dp)
                val phoneLandscape = phoneScreen && maxWidth > layoutHeight
                val savedLayout = layoutOf(primaryWorkspace)
                val phoneLayout = if (phoneLandscape && savedLayout in listOf(ChartSplitLayout.THREE_LEFT, ChartSplitLayout.THREE_TOP, ChartSplitLayout.TWO_ROWS)) savedLayout
                    else phoneChartLayout(savedLayout.count, phoneLandscape)
                val phoneSplit = phoneScreen && phoneLayout.count > 1
                val guideAnchors = remember(runtime) { GuideAnchors() }
                var workspaceGuideRequest by remember(runtime) { mutableIntStateOf(0) }
                var showTemplateFiles by remember(runtime) { mutableStateOf(false) }
                var replayGuideRequest by remember(runtime) { mutableStateOf<String?>(null) }
                val showWorkspaceGuide = InterfaceGuide.WORKSPACE !in tradingPreferences.viewedGuides
                val trackGuideAnchors = desktopStyle && (showWorkspaceGuide || workspaceGuideRequest > 0)
                val workspaceSteps = remember(chartWindowsShown, canDetachWorkspaces, rangeFeed != null, tablet, compact) {
                    workspaceGuideSteps(chartWindowsShown, canDetachWorkspaces, rangeFeed != null, tablet, compact)
                }
                fun finishGuide(guide: InterfaceGuide) {
                    scope.launch {
                        if (!runtime.tradingPreferences.finishGuide(guide)) showNotice("新手引导进度保存失败", attention = true)
                    }
                }
                fun reopenWorkspaceGuide() {
                    showSettings = false
                    activeWindow = null
                    chartFullscreen = false
                    mobileTab = 1
                    workspaceGuideRequest++
                }
                fun reopenReplayGuide() {
                    showSettings = false
                    activeWindow = null
                    chartFullscreen = false
                    mobileTab = 1
                    if (replayTab != null) replayTab?.moveToWindow(false)
                    else replayGuideRequest = primaryWorkspace
                }
                LaunchedEffect(chartWindowsShown) {
                    if (chartWindowsShown) activateChart(workspaceSelected[selectedWorkspace] ?: selectedWorkspace)
                }
                LaunchedEffect(plugin, phoneScreen, primaryWorkspace) {
                    if (phoneScreen) {
                        val selected = workspaceSelected[primaryWorkspace]
                        activateChart(selected?.takeIf { it in splitIds(primaryWorkspace) } ?: primaryWorkspace)
                    }
                }
                LaunchedEffect(chartWindowsShown, splitAvailable, activeChart, primaryWorkspace) {
                    val workspace = workspaceOf(activeChart)
                    val visibleSplit = splitAvailable && workspace == primaryWorkspace &&
                        activeChart in splitIds(primaryWorkspace)
                    if (!chartWindowsShown && !visibleSplit && !phoneScreen) activateChart(primaryWorkspace)
                }
                val compactShort = compact && layoutHeight < 550.dp
                // Compact windows wide enough for side navigation: landscape phones and portrait tablets.
                val rail = compact && (phoneLandscape || maxWidth >= 600.dp || (maxWidth >= 480.dp && maxWidth > layoutHeight))
                val denseLandscape = (compactShort || phoneLandscape) && rail
                val landscapeDock = rail && maxWidth > layoutHeight
                val environment = plugin.descriptor.environment
                val syncAction: (() -> Unit)? = if (plugin.capabilities.resynchronize) ({ syncAccount() }) else null
                val barStatus: @Composable () -> Unit = {
                    EnvironmentBadge(environment)
                    if (localDemo) Spacer(Modifier.width(12.dp)) else ConnectionStatusControl(statusMarket, compact = true, busy, syncAction, tradingWarning)
                }
                val selectTab: (Int) -> Unit = { tab ->
                    if (mobileTab != tab) {
                        if (mobileTab != 1) previousPhonePage = mobileTab
                        focusManager.clearFocus()
                        showActivity = false
                    }
                    showOrderFlow = false
                    mobileTab = tab
                }
                // The order page of compact screens is the one chosen in the settings: the sheet over the chart, which shares
                // the chart surface and never dims it, the dock measured alongside the chart, or a dialog.
                val chartFirst = compact && mobileTab == 1 && !flowVisible
                val unifiedChartBar = desktop || (tablet && chartFirst) || flowVisible
                val immersive = chartFirst && phoneLandscape
                if (phoneScreen) ChartFullscreenEffect(phoneLandscape)
                var cleanLandscape by remember(plugin, primaryWorkspace, immersive, orderActive) { mutableStateOf(false) }
                val singleTicketChart = phoneSplit && orderActive && (!immersive || orderOpen &&
                    (maxWidth < 710.dp || phoneLayout == ChartSplitLayout.THREE_COLUMNS && maxWidth < 910.dp))
                var focusedPlot by remember(plugin, primaryWorkspace, immersive, orderActive) { mutableStateOf(false) }
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = (focusedPlot || cleanLandscape) && !keyboardOpen,
                    onBackCompleted = { if (focusedPlot) focusedPlot = false else cleanLandscape = false })
                val orderLayout = if (immersive) OrderPanelLayout.DOCKED else tradingPreferences.orderPanelLayout.forScreen(phoneScreen)
                val keyboardTrading = !copyVisible && !showCommunity && !replayActive && !phoneScreen && tradingPreferences.keyboardTrading
                val useOrderPopup = orderLayout == OrderPanelLayout.POPUP
                // Context-menu orders use the right-hand ticket even in a narrower desktop/tablet workspace.
                var contextOrderSidebar by remember(panelMode) { mutableStateOf(false) }
                LaunchedEffect(panelMode) {
                    fullscreenTicket = false
                    detachedFullscreenTicket.clear()
                }
                var alertDockOpen by remember(plugin) { mutableStateOf(false) }
                var contextOrderRequest by remember { mutableIntStateOf(0) }
                // The sheet and the dock stay on the chart page for as long as an order is being prepared; the popup does not.
                val orderOnChart = orderActive && !useOrderPopup
                // Portrait phones keep their footer outside the sheet and dock. Compact desktop
                // windows keep navigation inside the animated idle bar to avoid a chart height jump.
                val showBottomNavigation = compact && !immersive && !rail && (phoneScreen || !chartFirst)
                val popupVisible = chartFirst && useOrderPopup && orderOpen && confirmation !is Confirmation.Place
                val panelOpen = popupVisible || chartFirst && orderOnChart && orderOpen
                @Composable fun phoneAccountRestore() {
                    if (phoneScreen && chartFirst && phoneChartAccountsCollapsed && !orderOnChart) {
                        val description = LocalLanguage.current.render("展开账户栏")
                        Row(Modifier.height(40.dp).widthIn(min = 40.dp).clip(RoundedCornerShape(9.dp))
                            .clickable(role = androidx.compose.ui.semantics.Role.Button) { phoneChartAccountsCollapsed = false }
                            .testTag("expand-chart-accounts").semantics { contentDescription = description }
                            .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                            Icon(AppIcons.ExpandMore, null, Modifier.size(20.dp), tint = colors.Muted)
                        }
                    }
                }
                val phonePicker: (@Composable () -> Unit)? = if (!phoneScreen || orderActive) null else ({
                    PhoneLayoutMenu(phoneLayout, phoneLandscape, syncSettings(primaryWorkspace),
                        { changeChartSync(primaryWorkspace, it) }, { selectSplitLayout(primaryWorkspace, it) })
                })
                // The receipt inside the dock's and the popup's form; the sheet shows it above its form, as it always did.
                val orderNotice: @Composable () -> Unit = {
                    shownNotice()?.takeUnless { desktopStyle }?.let { current ->
                        Box(Modifier.fillMaxWidth().heightIn(max = 96.dp).verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 2.dp)) {
                            FloatingNoticeCard(current, "trade-notice", { dismissNotice(current) }, title = "操作提示")
                        }
                    }
                }
                fun closeOrder() {
                    focusManager.clearFocus()
                    orderPanelState = MobileOrderPanelState.CLOSED
                    ticket.resetInputs()
                    // The sheet clears the draft once it has slid away, so its form does not change while it leaves.
                    if (orderLayout != OrderPanelLayout.SHEET) draft = OrderDraft(quantity = if (ticketInstrument.quantityDecimals == 0) "1" else "0.10")
                    showDraft = false
                    if (confirmation is Confirmation.Place) confirmation = null
                }
                fun currentPlaceOrder(order: OrderRequest, review: TicketReview? = null): OrderRequest {
                    if (review != null) {
                        require(ticket.terms == review.terms && review.spec == ticketInstrument) { "订单参数已变化，请重新检查" }
                        return review.checked(order, plugin, session.account, savedRule, session.state.value, plugin.market.value.quotes[order.symbol])
                    }
                    if (!brackets.enabled || order.kind != OrderKind.MARKET) return order
                    val refreshed = bracketed(order, plugin.market.value.quotes[order.symbol])
                    // A live quote can reduce a reviewed size; it cannot authorize a larger order.
                    return if (sizeByRisk) refreshed.copy(lotsHundredths = minOf(order.lotsHundredths, refreshed.lotsHundredths)) else refreshed
                }
                fun openOrderEditor() {
                    when {
                        compact -> orderPanelState = MobileOrderPanelState.EDITING
                        !wide && !orderDetached() -> showOrder = true
                        !runtime.desktopLayout.preferences.value.orderOpen -> {
                            runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true)
                            scope.launch { runtime.desktopLayout.save() }
                        }
                    }
                }
                fun openChartOrderEditor(chartId: String) {
                    if (chartId.isFlowTab()) {
                        val tab = activeFlowTicket?.takeIf { it.id == chartId && flowContextCurrent() } ?: return
                        when {
                            tab.detached && (tab.focused || floatingPanel) -> detachedFullscreenTicket[tab.id] = true
                            tab.detached -> detachedOrderRequests[tab.id] = (detachedOrderRequests[tab.id] ?: 0) + 1
                            floatingMode -> fullscreenTicket = true
                            tabletSlot != null -> { alertDockOpen = false; tabletSlot.pane = TabletPane.ORDER }
                            orderDetached() -> runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true)
                            else -> {
                                if (!wide && !tablet) contextOrderSidebar = true
                                tab.orderOpen = true
                            }
                        }
                        return
                    }
                    val workspace = workspaceOf(chartId)
                    if ((floatingMode && desktop) || (desktopStyle && workspaceFullscreen(workspace))) {
                        if (workspace in detachedWorkspaces) detachedFullscreenTicket[workspace] = true else fullscreenTicket = true
                    } else if (tabletSlot != null) {
                        alertDockOpen = false
                        showOrder = false
                        tabletSlot.pane = TabletPane.ORDER
                    } else if (desktop && workspace in detachedWorkspaces)
                        detachedOrderRequests[workspace] = (detachedOrderRequests[workspace] ?: 0) + 1
                    else if (desktop) {
                        contextOrderSidebar = true
                        contextOrderRequest++
                        showOrder = false
                        runtime.desktopLayout.setDetached(WorkspacePanel.ORDER, false)
                        if (!tablet) runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
                        runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true)
                        scope.launch { runtime.desktopLayout.save() }
                    }
                    else openOrderEditor()
                }
                fun placePreview(order: OrderRequest): OrderPreview {
                    val checked = session.preview(order).withCapacity(order, capacityFor(order))
                    if (order.fromPositionDrawing) {
                        val refusal = runtime.accountRisk.refusal(plugin, session, RiskCheck.Place(order))
                        if (refusal != null) return checked.copy(errors = checked.errors + refusal)
                    }
                    // A market order is repriced by the guard as it goes out. A priced entry has to meet the amounts as it
                    // stands; an order that just reduces the position has none to meet.
                    if (!checked.valid || order.kind == OrderKind.MARKET || !orderRule.bracketsApply(account, hedging, order)) return checked
                    val error = brackets.refusal(order, ticketInstrument, session.account.currency, checked.entryPrice)
                    return if (error == null) checked else checked.copy(errors = listOf(error))
                }
                fun executeTrade(action: Confirmation) {
                    if (busy) return
                    if (action !is Confirmation.Reset && !accountContextCurrent()) {
                        showNotice("账户已切换，请重新检查后操作", attention = true)
                        return
                    }
                    when (action) {
                        is Confirmation.Place -> {
                            if (ticketContextChanged() || action.request.symbol != ticketExecution) {
                                showNotice("当前图表品种已变更或尚未加载，请重新检查订单", attention = true)
                                return
                            }
                            val order = try { currentPlaceOrder(action.request, action.ticket) }
                            catch (error: IllegalArgumentException) {
                                showNotice(error.message ?: "无法计算金额止损止盈", attention = true)
                                return
                            }
                            if (action.reversing != null) {
                                val current = reversalRequest(session.state.value, action.reversing, ticketInstrument, hedging, sizeByRisk)
                                if (current == null || current.side != order.side || current.lotsHundredths != order.lotsHundredths) {
                                    showNotice("持仓或挂单已变化，请重新确认反手。", attention = true)
                                    return
                                }
                            }
                            val checked = placePreview(order)
                            if (!checked.valid) { showNotice(checked.errors.firstOrNull() ?: "订单参数无效", attention = true); return }
                            val submitted = draft
                            val submittedTerms = ticket.terms
                            perform(onAccepted = {
                                if (!action.fromChart) {
                                    if ((nativeDesktop && !compact) || activeFlowTicket != null) orderSession.startNextTicket(submitted, ticket, submittedTerms)
                                    else if (compact) closeOrder()
                                }
                            }, closing = action.closing?.takeIf { order.kind == OrderKind.MARKET }, entry = order) {
                                val exit = action.closing?.let { position ->
                                    KeyboardExit(position) { verify ->
                                        scope.launch {
                                            val result = verify() ?: return@launch
                                            showNotice("$accountName：${result.message}",
                                                attention = !result.accepted || result.outcome != CommandOutcome.ACCEPTED)
                                        }
                                    }
                                }
                                suspend fun send() = session.placeReviewedOrder(requestId(), order, action.reversing, exit)
                                if (action.ticket != null) kotlinx.coroutines.withContext(action.ticket) { send() } else send()
                            }
                        }
                        is Confirmation.Close -> {
                            val current = session.state.value.positions.firstOrNull { it.id == action.position.id }
                            if (current == null || current != action.position) {
                                showNotice("仓位已关闭或已更新，请重新选择", attention = true); return
                            }
                            perform(closing = current) { session.closeReviewedPosition(requestId(), current) }
                        }
                        is Confirmation.Cancel -> {
                            val current = session.state.value.orders.firstOrNull { it.id == action.order.id }
                            if (current == null || current.version != action.order.version || current.request != action.order.request) {
                                showNotice("挂单已成交、已撤销或已更新，请重新选择", attention = true); return
                            }
                            perform(cancelling = current) { session.cancelOrder(requestId(), current.id) }
                        }
                        Confirmation.Reset -> perform(requireCurrentAccount = false) { runtime.resetAll(); TradeResult(true, "已重置全部本地模拟数据") }
                    }
                }
                fun reviewTrade(action: Confirmation) {
                    if (busy) return
                    if (action !is Confirmation.Reset && !accountContextCurrent()) {
                        showNotice("账户已切换，请重新检查后操作", attention = true)
                        return
                    }
                    if (action is Confirmation.Place) {
                        if (ticketContextChanged() || action.request.symbol != ticketExecution) {
                            showNotice("当前图表品种已变更或尚未加载，请重新检查订单", attention = true)
                            return
                        }
                        // The guard's own classification, asked before a confirmation opens: an exit passes a lock and the limits.
                        runtime.accountRisk.refusal(plugin, session, RiskCheck.Place(action.request))?.let {
                            showNotice(it, attention = true)
                            return
                        }
                    }
                    if (skipConfirmation && action !is Confirmation.Reset && (action !is Confirmation.Place || !action.request.fromPositionDrawing && action.reversing == null)) executeTrade(action)
                    else confirmation = action
                }
                // The order pages get this function as a reference and today compare it by instance. References to one local
                // function are equal whatever draft each captured, so a page that compared them by equality would submit the
                // draft it first saw; read through these states, every reference submits the draft as it is when pressed.
                val latestMobileRequest by rememberUpdatedState(request?.let { Confirmation.Place(it, ticket = ticketReview) })
                val latestMobilePreview by rememberUpdatedState(preview)
                fun reviewMobileOrder() {
                    if (!busy && orderPanelState != MobileOrderPanelState.CLOSED && latestMobilePreview?.valid == true) {
                        latestMobileRequest?.let { reviewTrade(it) }
                    }
                }
                /** A button on an order line: the same paths as the trade list, so confirmations and version checks apply. */
                fun runLineAction(action: LineAction) {
                    when (action) {
                        is LineAction.ClosePosition -> reviewTrade(Confirmation.Close(action.position))
                        is LineAction.CancelOrder -> reviewTrade(Confirmation.Cancel(action.order))
                        is LineAction.RemoveProtection -> action.position.let { p ->
                            editProtection(p, p.stopLoss.takeUnless { action.stop }, p.takeProfit.takeIf { action.stop }, fromChart = true)
                        }
                        is LineAction.RemovePendingProtection -> action.order.request.let { r ->
                            editPendingProtection(action.order, r.stopLoss.takeUnless { action.stop }, r.takeProfit.takeIf { action.stop }, fromChart = true)
                        }
                        is LineAction.RemoveDraftProtection -> changeDraft(
                            if (sizeByRisk && action.stop) draft.withProtectionPrice(true, "").also { ticket.terms = ticket.terms.copy(sl = TicketUnit.PRICE) }
                            else draft.withProtectionEnabled(ticketInstrument, ticketQuote, action.stop, false)
                        )
                        LineAction.SubmitDraft -> {
                            val order = request
                            if (order == null || preview?.valid != true || order.lotsHundredths <= 0L)
                                showNotice(preview?.errors?.firstOrNull() ?: "订单参数无效，请检查数量与报价", attention = true)
                            // This line submits the ticket itself, unlike an independent chart shortcut.
                            else reviewTrade(Confirmation.Place(order, fromChart = !nativeDesktop || compact, ticket = ticketReview))
                        }
                        LineAction.EditDraftQuantity -> Unit
                        LineAction.CloseDraft -> if (compact && activeFlowTicket == null) closeOrder() else showDraft = false
                    }
                }
                /**
                 * An order requested by a trading shortcut. It uses the same quantity, account brackets and checks as the
                 * order panel; unlike a market order, a limit carries the hovered [price].
                 */
                fun orderFromChart(side: Side, kind: OrderKind, price: Long?, fromKeys: Boolean = false) {
                    val entry = price?.let(ticketInstrument::formatPrice).orEmpty()
                    if (sizeByRisk || terms.active) {
                        draft = OrderDraft(side, kind, draft.quantity, entry)
                        showDraft = true
                        openChartOrderEditor(activeChart)
                        return
                    }
                    val order = OrderDraft(side, kind, draft.quantity, entry).request(ticketInstrument)
                    if (order == null) {
                        showNotice(if (ticketInstrument.executionSymbol == null) "${ticketInstrument.executionLabel}，暂不可下单" else "请先在下单面板输入有效数量", attention = true)
                        return
                    }
                    val protectedOrder = try { bracketed(order, ticketQuote) }
                    catch (error: IllegalArgumentException) {
                        showNotice(error.message ?: "无法计算金额止损止盈", attention = true)
                        return
                    }
                    val closing = if (fromKeys && !hedging) session.state.value.positions
                        .singleOrNull { it.symbol == protectedOrder.symbol }
                        ?.takeIf { it.side != side && it.lotsHundredths == protectedOrder.lotsHundredths } else null
                    reviewTrade(Confirmation.Place(protectedOrder, fromChart = true, fromKeys = fromKeys, closing = closing))
                }
                fun runShortcut(action: TradingAction) {
                    if (!keyboardTrading || accountOperationPending() || showSettings || restoring != null) return
                    fun warn(message: String) = showNotice(message, attention = true)
                    if (restricted != null && action in setOf(TradingAction.BUY, TradingAction.SELL, TradingAction.BID,
                            TradingAction.ASK, TradingAction.REVERSE)) return warn("风控已禁止 $restricted 开仓")
                    val profile = tradingPreferences.shortcuts ?: return
                    if (action.preset != null || action == TradingAction.INCREASE || action == TradingAction.DECREASE) {
                        if (sizeByRisk && capacity.reducible == null) return warn("当前按风险自动计算数量。")
                        val max = listOfNotNull(capacity.checkedMaximum?.takeIf { it > 0 }, capacity.reducible).minOrNull() ?: ticketInstrument.maxLotsHundredths
                        val quantity = shortcutQuantity(action, profile.quantities, draft, ticketInstrument, max)
                            ?: return warn("数量超出可用范围或不符合合约步长。")
                        changeDraft(draft.copy(quantity = quantity))
                        return
                    }
                    val live = plugin.market.value
                    if (session.account.readOnly || !live.connected || !live.tradingReady) return warn("当前账户未就绪或为只读。")
                    val state = session.state.value
                    when (action) {
                        TradingAction.BUY, TradingAction.SELL, TradingAction.BID, TradingAction.ASK -> {
                            val buy = action == TradingAction.BUY || action == TradingAction.BID
                            val join = action == TradingAction.BID || action == TradingAction.ASK
                            val kind = if (join) OrderKind.LIMIT else OrderKind.MARKET
                            if (kind !in plugin.capabilities.orderKinds) return warn("当前账户不支持此订单类型。")
                            val book = live.quotes[ticketExecution]
                            if (join && (book == null || book.bid <= 0 || book.ask < book.bid)) return warn("暂无有效买卖报价。")
                            orderFromChart(if (buy) Side.BUY else Side.SELL, kind,
                                if (!join) null else if (buy) book?.bid else book?.ask, fromKeys = true)
                        }
                        TradingAction.CANCEL_ALL -> {
                            if (state.orders.isEmpty()) return warn("当前子账户没有挂单。")
                            cancelReview = state.orders.toList()
                        }
                        TradingAction.FLATTEN -> {
                            if (state.positions.isEmpty() && state.orders.isEmpty()) return warn("当前子账户没有持仓或挂单。")
                            flattenReview = FlattenReview(false, listOf(FlattenTarget(plugin, session.account)))
                        }
                        TradingAction.REVERSE, TradingAction.CLOSE, TradingAction.BREAK_EVEN -> {
                            val position = state.shortcutPosition(ticketExecution, selectedPositionId)
                                ?: return warn("当前合约没有唯一持仓，请先选择仓位。")
                            when (action) {
                                TradingAction.CLOSE -> reviewTrade(Confirmation.Close(position))
                                TradingAction.BREAK_EVEN -> {
                                    if (!plugin.capabilities.modifyProtection || !position.protectionEditable)
                                        return warn("当前持仓不支持修改止损。")
                                    val stop = breakEvenPrice(position) ?: return warn("无法计算保本价，请检查合约价格和最小跳动。")
                                    if (stop == position.stopLoss) return warn("止损已在保本价。")
                                    editProtection(position, sl = stop, fromChart = true)
                                }
                                else -> {
                                    if (OrderKind.MARKET !in plugin.capabilities.orderKinds) return warn("当前账户不支持此订单类型。")
                                    val order = reversalRequest(state, position, ticketInstrument, hedging, sizeByRisk)
                                        ?: return warn("反手需要净持仓、手动数量且当前合约没有挂单或保护单，请检查下单限额。")
                                    val protected = try { currentPlaceOrder(order) } catch (e: IllegalArgumentException) {
                                        return warn(e.message ?: "无法计算金额止损止盈")
                                    }
                                    reviewTrade(Confirmation.Place(protected, fromChart = true, fromKeys = true, reversing = position))
                                }
                            }
                        }
                        else -> Unit // The chart handles navigation. Quantity changes never send an order.
                    }
                }
                /** Drawings prepare a reviewed order, and never override a subaccount's order-risk configuration. */
                fun orderFromPositionDrawing(drawing: com.unitrading.chart.drawing.Drawing) {
                    if (busy || !accountContextCurrent()) return
                    if (runtime.accountRisk.storageUnreadable.value || runtime.accountRisk.rules.value[plugin.descriptor.id]?.get(accountId)?.brackets?.enabled == true) {
                        showNotice("当前子账户已启用订单风控或风控无法读取，不能从多头或空头仓位绘图创建挂单。", attention = true)
                        return
                    }
                    if (!ticketInstrument.currency.equals(session.account.currency, ignoreCase = true)) {
                        showNotice("合约与子账户币种不同，无法按绘图风险计算手数。", attention = true); return
                    }
                    val currentQuote = ticketInstrument.executionSymbol?.let { plugin.market.value.quotes[it] } ?: ticketQuote
                    val candidate = try {
                        requireNotNull(currentQuote) { "当前报价不可用，请等待有效行情" }
                        com.unitrading.chart.drawing.positionDrawingOrder(drawing, ticketInstrument, currentQuote)
                    } catch (error: IllegalArgumentException) { showNotice(error.message ?: "无法从绘图创建挂单", attention = true); return }
                    if (candidate.kind !in plugin.capabilities.orderKinds) { showNotice("当前交易商不支持此类型的挂单", attention = true); return }
                    val checked = placePreview(candidate)
                    if (!checked.valid) { showNotice(checked.errors.firstOrNull() ?: "绘图订单参数无效", attention = true); return }
                    reviewTrade(Confirmation.Place(candidate, fromChart = true))
                }
                /** Context-menu choices only prepare a draft; the user submits it from the order panel. */
                fun prepareChartOrder(chartId: String, side: Side, kind: OrderKind, price: Long?) {
                    if (chartId.isFlowTab() && (chartId != activeFlowTicket?.id || !flowContextCurrent())) return
                    val entry = price?.takeUnless { kind == OrderKind.MARKET }?.let(ticketInstrument::formatPrice).orEmpty()
                    draft = OrderDraft(side, kind, draft.quantity, entry)
                    showDraft = true
                    activeWindow = workspaceOf(chartId).takeIf { it in detachedWorkspaces || it in flowChildren }?.let(::chartWindowKey)
                    if (phoneScreen && !sizeByRisk) orderPanelState = MobileOrderPanelState.MINIMIZED else openChartOrderEditor(chartId)
                }
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = compact && mobileTab == 3 && showActivity, onBackCompleted = { showActivity = false })
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = (compact || tablet) && flowVisible, onBackCompleted = {
                        if (flowFocus) flowTab.focused = false else showOrderFlow = false
                    })
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = tablet && !flowVisible && chartFullscreen && !keyboardOpen,
                    onBackCompleted = { chartFullscreen = false; fullscreenTicket = false })
                // The popup put away with its draft on the chart: back drops the draft, as back on a minimized sheet or dock does.
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = chartFirst && useOrderPopup && orderPanelState == MobileOrderPanelState.MINIMIZED && !keyboardOpen,
                    onBackCompleted = { if (!busy) closeOrder() })
                val activate = rememberUpdatedState<(String) -> Unit> { id -> activateChart(id) }
                // One chart window. The active one shows the screen's symbol, interval, draft and selection; any other shows
                // its own symbol and interval and becomes the active one at the first press inside it.
                // What every chart shows, as this pass of the screen saw it. A chart's content decides from these alone, never from
                // the state behind them: in a window it is composed apart from the screen, and a newer active chart beside the
                // instrument of the previous one would show a wrong chart for a frame and drop its view.
                val workingChart = activeChart
                val shownCharts = parkedCharts + (workingChart to ChartSlot(workingChart, symbol, timeframe))
                val activeAlerts = activeChartAlerts(runtime.alerts)
                val layerStates = remember(plugin) { mutableMapOf<String, ChartLayerState>() }
                fun layersFor(id: String) = layerStates.getOrPut(id) { ChartLayerState() }
                // A normal desktop/tablet window has one alerts entry on its right rail.
                // Keep the toolbar shortcut in windows without that rail.
                fun hasAlertRail(workspace: String) = desktop && desktopStyle && !chartFullscreen && workspace !in detachedWorkspaces
                fun openAlertsFor(target: String, spec: Instrument, frame: Timeframe) {
                    alertEntry = AlertEntry(chartSourceId, target, spec, frame, chartFeed.market.value.quotes[spec.executionSymbol])
                }
                fun togglePaneFlow(id: String) {
                    if (!flowAvailable || accountOperationPending()) return
                    val slot = chartSlot(id) ?: return
                    val spec = catalog.instruments.firstOrNull { it.symbol == slot.symbol }
                    if (spec == null && id !in paneFlows) return
                    activateChart(id)
                    if (activeChart != id) return
                    focusManager.clearFocus(force = true)
                    val previous = paneFlows.remove(id)
                    if (previous != null) {
                        previous.lineGesture?.cancelDrag()
                        flowSnapshots.remove(id)
                        flowWorkspaces = flowWorkspaces - id
                    } else if (spec != null) {
                        paneFlows[id] = newPaneFlow(id, spec, slot.timeframe)
                    }
                }
                fun openOrderFlow(id: String? = null, create: Boolean = false, source: OrderFlowWorkspace? = null) {
                    if (!flowAvailable || accountOperationPending()) return
                    copyDock?.hide()
                    val requested = if (id != null) flowTabs.firstOrNull { it.id == id && !it.detached } ?: return else orderFlowTab
                    activeFlowChild = null
                    activeWindow = null
                    if (workspaceOf(activeChart) in detachedWorkspaces) activateChart(workspaceSelected[primaryWorkspace] ?: primaryWorkspace)
                    focusManager.clearFocus(force = true)
                    showCommunity = false
                    replayTab?.takeUnless { it.detached }?.active = false
                    chartFullscreen = false
                    val next = if (!create && requested != null) requested else {
                        // Resolve the selected workspace at click time, including changes from the native title row.
                        val origin = source ?: requested?.takeIf { showOrderFlow }
                        // Reuse the lowest vacant settings slot, without reviving a closed tab's order session.
                        val used = flowTabs.mapTo(mutableSetOf()) { it.id }
                        val key = if (FLOW_TAB !in used) FLOW_TAB else {
                            val number = (2..used.size + 1).first { "$FLOW_TAB-$it" !in used }
                            "$FLOW_TAB-$number"
                        }
                        val chart = origin?.chart ?: (workspaceSelected[primaryWorkspace] ?: primaryWorkspace)
                        val slot = chartSlot(chart)
                        val spec = origin?.instrument ?: catalog.instruments.firstOrNull { it.symbol == slot?.symbol } ?: instrument
                        val frame = origin?.controls?.period ?: slot?.timeframe ?: timeframe
                        val style = mutableStateOf(origin?.controls?.bubble ?: BubbleStyle())
                        OrderFlowWorkspace(chart, spec, frame,
                            runtime.indicatorsForChart(flowToolsId(chart, key)), style, key,
                            FlowViewStore(runtime.orderFlowStore(), key)).also {
                            if (create && source == null) it.controls.period = frame
                            flowTabs.add(it)
                        }
                    }
                    if (next !== orderFlowTab) {
                        orderFlowTab?.lineGesture?.cancelDrag()
                        orderFlowTab?.focused = false
                        focusedTrade = null
                        focusedExecution = null
                        selectedPositionId = null
                    }
                    orderFlowTab = next
                    showOrderFlow = true
                }
                fun dockFlowTab(tab: OrderFlowWorkspace) {
                    if (!tab.detached || tab !in flowTabs || accountOperationPending() || !flowAvailable) return
                    tab.lineGesture?.cancelDrag()
                    tab.focused = false
                    tab.detached = false
                    detachedOrderRequests.remove(tab.id)
                    detachedFullscreenTicket.remove(tab.id)
                    openOrderFlow(tab.id)
                }
                fun estimateChartDraft(order: OrderRequest, pricedFor: Instrument, quote: Quote?): Pair<OrderRequest, OrderPreview> {
                    return try {
                        val estimated = if (nativeDesktop && terms.active && chartDraft != null) {
                            // A dragged leg becomes a fixed price. Reprice any untouched relative leg
                            // as the entry or risk-sized quantity changes, exactly as on drop.
                            val moved = terms.copy(
                                sl = if (order.stopLoss != chartDraft.stopLoss) TicketUnit.PRICE else terms.sl,
                                tp = if (order.takeProfit != chartDraft.takeProfit) TicketUnit.PRICE else terms.tp)
                            moved.price(order,pricedFor,session.account.currency,quote,savedRule,account,hedging,null)
                        } else bracketed(order, quote)
                        estimated to session.preview(estimated).withCapacity(estimated, capacityFor(estimated))
                    } catch (error: IllegalArgumentException) {
                        (if (sizeByRisk) order.copy(lotsHundredths = 0L) else order) to
                            OrderPreview(null, errors = listOf(error.message ?: "无法计算订单预览"))
                    }
                }
                @Composable fun workspaceOrderFlow(
                    modifier: Modifier, tab: OrderFlowWorkspace, paneSpec: Instrument? = null,
                    paneFrame: Timeframe = timeframe, paneAccount: AccountSnapshot? = null, paneAccountId: String? = null,
                ) {
                    val embedded = paneSpec != null
                    // This subcomposition may see the new pane one frame before the parent publishes its tape.
                    // Wait for the exact workspace and instrument instead of subscribing a second time.
                    val hosted = if (paneSpec != null)
                        workspaceTapes[tab to paneSpec] ?: return else null
                    val flowSpec = paneSpec ?: flowSpecFor(tab)
                    val visibleHere = embedded || tab.detached || (flowVisible && tab === flowTab)
                    val appearance = chartPreferences.displayFor(workspaceOf(tab.chart))
                    val flowSession = if (embedded) session else mainSession
                    val snapshot = paneAccount ?: mainAccount
                    fun targetCurrent(): Boolean {
                        if (!embedded) return tab === activeFlowTicket && flowContextCurrent()
                        // Validate again on drop. A press may have selected a different cell or account.
                        return paneFlows[tab.chart] === tab && activeChart == tab.chart &&
                            activeFlowTicket == null && tradingFlow() == null && paneAccountId == accountId &&
                            (workspaceOf(tab.chart) in detachedWorkspaces || (!copyVisible && !showOrderFlow && !showCommunity && !replayActive)) &&
                            restoring == null && chosenSymbol == paneSpec?.symbol && ticketInstrument == paneSpec &&
                            plugin.catalog.value.instruments.firstOrNull { it.symbol == chosenSymbol } == paneSpec
                    }
                    val trading = visibleHere && targetCurrent() && accountContextCurrent()
                    val layout by runtime.desktopLayout.preferences.collectAsState()
                    val formOpen = when {
                        tab.detached && (tab.focused || floatingPanel) -> detachedFullscreenTicket[tab.id] == true
                        tab.detached -> tab.orderOpen
                        floatingMode -> fullscreenTicket
                        tabletSlot != null -> tabletSlot.pane == TabletPane.ORDER
                        embedded || WorkspacePanel.ORDER in layout.detached -> layout.orderOpen
                        else -> tab.orderOpen
                    }
                    LaunchedEffect(trading, formOpen, orderSession) {
                        if (!desktopPreview && trading && formOpen) showDraft = true
                    }
                    val drawings = runtime.drawingsForChart(tab.toolsId)
                    val flowRestricted = restrictedCode(paneAccountId ?: mainAccountId, flowSpec) != null
                    val flowContract = flowSpec?.executionSymbol
                    val flowQuote = market.quotes[flowContract]
                    val positions = snapshot.positions.filter { it.symbol == flowContract }
                    val selected = positions.firstOrNull { it.id == selectedPositionId } ?: positions.singleOrNull()
                    val editable = trading && !busy && !flowSession.account.readOnly && flowContract != null
                    fun current() = editable && targetCurrent() && accountContextCurrent() && !accountOperationPending()
                    val unit = LocalFloatingUnit.current
                    val visibleDraft = chartDraft.takeIf { trading && showTicketLines && exitAllowed }
                    val livePreview = preview.takeIf { trading && showTicketLines && exitAllowed }
                    val capabilities = plugin.capabilities
                    val inputKey = remember(orderSession, draft, terms, savedRule, showDraft) { Any() }
                    val gestures = remember(orderSession, tab.controls.period, tab.controls.tab, tab.controls.grid,
                        flowContract, editable, drawings.hideTrading) { FlowLineGesture() }
                    DisposableEffect(tab, gestures) {
                        tab.lineGesture = gestures
                        onDispose {
                            gestures.cancelDrag()
                            if (tab.lineGesture === gestures) tab.lineGesture = null
                        }
                    }
                    val lineActions = if (!editable || accountOperationPending()) null else ChartOrderActions(
                        estimateDraft = { order -> estimateChartDraft(order, ticketInstrument, flowQuote) },
                        draftStopManaged = brackets.controls(true) || reducible > 0,
                        draftTargetManaged = brackets.controls(false),
                        onDraftEntry = { price ->
                            if (current() && showDraft) changeDraft(draft.copy(entry = ticketInstrument.formatPrice(price)))
                        },
                        onDraftProtection = { stop, price ->
                            if (current() && showDraft) {
                                ticket.terms = if (stop) ticket.terms.copy(sl = TicketUnit.PRICE) else ticket.terms.copy(tp = TicketUnit.PRICE)
                                changeDraft(draft.withProtectionPrice(stop, ticketInstrument.formatPrice(price)))
                            }
                        },
                        editPending = capabilities.modifyPendingOrders,
                        estimatePending = flowSession::previewOrderModification,
                        onPendingEntry = { order, price -> if (current()) editPending(order, price, fromChart = true) },
                        editPendingProtection = capabilities.modifyPendingProtection,
                        estimatePendingProtection = flowSession::previewOrderProtection,
                        onPendingProtection = { order, sl, tp -> if (current()) editPendingProtection(order, sl, tp, fromChart = true) },
                        onProtection = { pos, sl, tp -> if (current()) editProtection(pos, sl, tp, fromChart = true) },
                        estimateStandalone = { order, price -> flowSession.previewOrderChange(order.id, price, order.request.lotsHundredths) },
                        onStandalone = { order, price -> if (current()) changeAlone(order, price, order.request.lotsHundredths, fromChart = true) },
                        addProtection = capabilities.addProtection, removeProtection = capabilities.removeProtection,
                        addPositionProtection = capabilities.modifyProtection && capabilities.addPositionProtection,
                        stopRequiredForSizing = sizeByRisk,
                        onLineAction = { action -> if (current()) runLineAction(action) },
                        draftQuantity = draft.quantity,
                        onDraftQuantity = { value ->
                            if (current() && showDraft && !sizeByRisk && visibleDraft?.symbol == flowContract)
                                changeDraft(draft.copy(quantity = value))
                        },
                        inlineDraftQuantity = !sizeByRisk,
                        directDraftSubmit = request != null && request.symbol == flowContract,
                    )
                    val layer = if (visibleHere && flowSpec != null && !drawings.hideTrading) {
                        val selectedId = selectedPositionId
                        val lines = flowTradeLines(flowSpec, snapshot, flowQuote, selectedId, visibleDraft, livePreview,
                            unit, lineActions, allowProtection = capabilities.modifyProtection)
                        FlowTradeLayer(lines, lineActions, inputKey, gestures) { drag ->
                            flowDragPreview(flowSpec, snapshot, flowQuote, selectedId, visibleDraft, livePreview,
                                unit, checkNotNull(lineActions), drag)
                        }
                    } else FlowTradeLayer()
                    val actions = if (visibleHere && flowSpec != null) FlowChartActions(
                        accountKey, flowContract, tablet,
                        !embedded && (!tablet || tabletTools), drawings,
                        runtime.objectLayersForChart(tab.toolsId), tab.menu.controller,
                        flowQuote, if (editable && !flowRestricted) plugin.capabilities.orderKinds else emptySet(),
                        if (!trading) null else if (sizeByRisk) request?.lotsHundredths else flowSpec.parseQuantity(draft.quantity), trading && sizeByRisk,
                        if (!trading) null else listOfNotNull("SL".takeIf { brackets.controls(true) }, "TP".takeIf { brackets.controls(false) })
                            .joinToString("/").ifEmpty { null },
                        selected,
                        breakEven = { p -> if (editable && plugin.capabilities.modifyProtection && p in positions) breakEvenPrice(p) else null },
                        moveStop = { p, stop ->
                            if (current() && plugin.capabilities.modifyProtection && p.symbol == flowContract &&
                                session.state.value.positions.any { it == p } && p.protectionEditable && p.stopLoss != null &&
                                breakEvenPrice(p) == stop && stop != p.stopLoss) editProtection(p, sl = stop, immediately = true)
                        },
                        prepare = { side, kind, price ->
                            if (current() && !flowRestricted && kind in plugin.capabilities.orderKinds) {
                                if (side != null) prepareChartOrder(tab.id, side, kind, price)
                                else if (price != null) {
                                    changeDraft(draft.copy(kind = OrderKind.LIMIT, entry = flowSpec.formatPrice(price)))
                                    showDraft = true
                                    openChartOrderEditor(tab.id)
                                }
                            }
                        },
                        settings = { openChartSettings(tab.chart, tab.id, fromPlot = true) },
                        alert = { price, item ->
                            alertEntry = AlertEntry(chartSourceId, tab.toolsId, flowSpec, tab.controls.period ?: timeframe,
                                flowQuote, price, drawing = item)
                        },
                        drawingOrder = { drawing -> if (!flowRestricted && current()) orderFromPositionDrawing(drawing) },
                        alerts = liveChartLevels(activeAlerts, runtime, chartFeed, flowSpec, flowQuote, sourceMarket.revision),
                        legend = ChartChrome(
                            legendCollapsed = chartPreferences.chartLegendCollapsed[tab.id] ?: false,
                            onLegendCollapsed = { value -> scope.launch { runtime.chartPreferences.setChartLegendCollapsed(tab.id, value) } },
                            indicatorListCollapsed = chartPreferences.chartIndicatorListCollapsed[tab.id],
                            onIndicatorListCollapsed = { value -> scope.launch { runtime.chartPreferences.setChartIndicatorListCollapsed(tab.id, value) } },
                        ),
                        pickSide = if (!editable || flowRestricted || accountOperationPending()) null else ({ side ->
                            if (current() && !flowRestricted) {
                                changeDraft(draft.withSide(side, flowSpec, flowQuote))
                                openChartOrderEditor(tab.id)
                            }
                        }),
                    ) else null
                    CompositionLocalProvider(LocalTradingPalette provides rememberChartPalette(appearance.candleColors),
                        LocalFlowChart provides actions, LocalFlowTrades provides layer, LocalOrderFlowTimeZone provides appearance.chartTimeZone,
                        LocalFlowAxisColors provides appearance.axisColors,
                        LocalFlowWatermark provides FlowWatermark(appearance.showChartWatermark, phoneScreen),
                        LocalFlowAxisSettings provides chartPreferences.axisForLayout(tab.id, priceAxis)) {
                        key(tab) {
                            if (paneSpec != null) {
                                LaunchedEffect(tab, paneSpec, paneFrame, tab.controls.period) {
                                    if (tab.instrument != paneSpec) tab.instrument = paneSpec
                                    tab.controls.period = paneFrame
                                }
                                SaveFlowSettings(tab) { runtime.storageError.value = "订单流设置未能保存，请检查本地存储空间。" }
                            }
                            OrderFlowPanel(chartFeed, flowSpec ?: tab.instrument, paneFrame, modifier,
                                indicators = tab.menu.controller, workspace = tab,
                                hostedView = hosted, pineSubscriptions = flowPine,
                                onNewTab = if (embedded) null else ({ openOrderFlow(create = true, source = tab) }),
                                onClose = { if (embedded) togglePaneFlow(tab.chart) else if (tab.detached) dockFlowTab(tab) else closeFlowTab(tab.id) })
                        }
                    }
                }
                fun flowLayers(controls: FlowControls) = if (controls.tab == FlowTool.BUBBLES && !controls.grid) listOf(
                        ChartToggle("左侧成交量分布", controls.bubble.profile) {
                            controls.bubble = controls.bubble.copy(profile = !controls.bubble.profile)
                        },
                        ChartToggle("下方 Delta 副图", controls.bubble.delta && controls.studies.count > 0) {
                            val enable = !controls.bubble.delta || controls.studies.count == 0
                            controls.studies.restore()
                            controls.bubble = controls.bubble.copy(delta = enable)
                        },
                        ChartToggle("CVD 副图", controls.bubble.delta && controls.studies.cvd) {
                            controls.studies.visible(FlowPane.CVD, !controls.bubble.delta || !controls.studies.cvd)
                            controls.bubble = controls.bubble.copy(delta = true)
                        },
                        ChartToggle("Delta 柱状图", controls.bubble.delta && controls.studies.delta) {
                            controls.studies.visible(FlowPane.DELTA, !controls.bubble.delta || !controls.studies.delta)
                            controls.bubble = controls.bubble.copy(delta = true)
                        },
                        ChartToggle("大单明细", controls.details) { controls.details = !controls.details },
                    ) else emptyList()
                @Composable fun orderFlowToolbar(tab: OrderFlowWorkspace, modifier: Modifier) {
                    val flowInstrument = flowSpecFor(tab) ?: tab.instrument
                    val controls = tab.controls
                    val stack by tab.menu.controller.settings.collectAsState()
                    val items = stack.indicators
                    val layers = flowLayers(controls)
                    BoxWithConstraints(modifier.testTag("flow-toolbar")) {
                        val abbreviated = !nativeDesktop && maxWidth < 415.dp
                        val shown = if (abbreviated) intervals.copy(favorites = emptyList()) else intervals
                        ChartToolbar(flowInstrument, watchInstruments.ifEmpty { listOf(flowInstrument) },
                        { chooseFlowSymbol(tab, it) }, controls.period ?: timeframe, { controls.period = it }, shown, layers,
                        ChartToggle(if (items.isEmpty()) "指标" else "指标 ${items.size}", items.any { it.visible }) {
                            tab.menu.picker = true
                        }, Modifier.fillMaxWidth(), compact = maxWidth < 300.dp,
                        additionalControls = {
                            val title = if (tab.focused) "退出全屏" else "图表全屏"
                            DesktopHint(title) {
                                AdaptiveChartChip(title, onClick = tab::toggleFocus, modifier = Modifier.testTag("flow-expand"), direct = true,
                                    label = { Text(title, maxLines = 1) },
                                    leadingIcon = { Icon(if (tab.focused) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                                        null, Modifier.size(18.dp)) },
                                    colors = AssistChipDefaults.assistChipColors(
                                        containerColor = toolbarSurface(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .94f)),
                                        leadingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            }
                        }, singleRow = true)
                    }
                }
                @Composable fun chartToolbarEnd(rangeChart: String?, narrowCloud: Boolean) {
                    val endSlot = if (narrowCloud) Modifier.widthIn(max = 32.dp) else Modifier
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (narrowCloud) 0.dp else 4.dp)) {
                        if (rangeChart != null) ChartSessionControls(ChartSession.ELECTRONIC,
                            onSession = { value -> selectChartSession(rangeChart, value) })
                        if (compact && flowAvailable) ActionIcon(WorkspaceIcons.orderFlow, "订单流分析", "open-order-flow") {
                            closeOrder(); openOrderFlow()
                        }
                        if (!localDemo) Box(if (tradingWarning == null) endSlot else Modifier) {
                            ConnectionStatusControl(statusMarket, compact = true, busy, syncAction, tradingWarning)
                        }
                        if (!immersive) { if (narrowCloud) Box(endSlot) { phoneAccountRestore() } else phoneAccountRestore() }
                    }
                }
                val narrowPhoneCloud = phoneScreen && maxWidth < 400.dp && LocalCommunity.current?.mobile == true
                val chartView: @Composable (String, Modifier, Boolean) -> Unit = cell@ { chartId, m, shared ->
                    val chartData = remember(openChartData, chartId) { openChartData.getOrPut(chartId) { OpenChartData(ChartPineState(scope, pineSnapshots, runtime.pineHistory)) } }
                    val active = chartId == workingChart
                    val chartWorkspace = workspaceOf(chartId)
                    val appearance = chartPreferences.displayFor(chartWorkspace)
                    val synchronization = if (shared && layoutOf(chartWorkspace).count > 1) {
                        val settings = syncSettings(chartWorkspace)
                        val link = chartLink(chartWorkspace)
                        remember(link, chartId, settings) { ChartPaneSynchronization(link, chartId, settings) }
                    } else null
                    val displayedAccountId = if (chartWorkspace in unresolvedDetachedAccounts) "" else detachedAccounts[chartWorkspace] ?: mainAccountId
                    val displayedSession = remember(plugin, displayedAccountId, session, mainSession, catalog.accounts) {
                        if (catalog.accounts.none { it.id == displayedAccountId }) null
                        else if (displayedAccountId == accountId) session
                        else if (displayedAccountId == mainAccountId) mainSession
                        else runtime.accountRisk.guard(plugin, plugin.openSession(displayedAccountId))
                    }
                    val displayedAccount = if (displayedSession == null) AccountSnapshot(displayedAccountId, 0, balanceKnown = false, equityKnown = false, marginKnown = false)
                    else {
                        val current by key(displayedSession) { displayedSession.state.collectAsState() }
                        current
                    }
                    val parked = shownCharts[chartId]
                    val shownInstrument = if (active) instrument else parked?.let { slot -> catalog.instruments.firstOrNull { it.symbol == slot.symbol } }
                    // A symbol this broker has not loaded: the window says so, and a press makes it the active chart, where another can be chosen.
                    if (shownInstrument == null) Box(m.background(colors.Surface).pointerInput(chartId) { detectTapGestures { activate.value(chartId) } }.testTag("chart-unavailable-$chartId"),
                        contentAlignment = Alignment.Center) {
                        EmptyState("品种未加载", "${parked?.symbol.orEmpty()} 不在当前交易商已加载的合约里。点一下这里，再在图表上另选品种。", icon = AppIcons.Candlestick)
                    } else {
                    val shownTimeframe = parked?.timeframe ?: timeframe
                    val selectable = m.pointerInput(chartId) {
                        // Observe without consuming the press used to interact with the chart.
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press && event.changes.none { it.isConsumed })
                                    activate.value(chartId)
                            }
                        }
                    }
                    val paneFlow = paneFlows[chartId]
                    if (flowAvailable && paneFlow != null) {
                        // A cloned regular pane can already be watching another symbol. Its
                        // indicator stack is now parked. Only the mounted flow stack owns requests.
                        LaunchedEffect(chartData, paneFlow) {
                            chartData.pine.clear()
                            clearChartPineRequests(chartId)
                        }
                        Box(selectable.testTag("pane-order-flow-$chartId")) {
                            CompositionLocalProvider(LocalFlowSync provides synchronization) {
                                workspaceOrderFlow(Modifier.fillMaxSize(), paneFlow, shownInstrument, shownTimeframe,
                                    displayedAccount, displayedAccountId)
                            }
                        }
                        return@cell
                    }
                    val entryBlocked = restrictedCode(displayedAccountId, shownInstrument) != null
                    val shownExecution = shownInstrument.executionSymbol
                    val shownQuote = if (active) quote else market.quotes[shownExecution]
                    val rangeTicks = rangeTicksFor(chartId)
                    val rangeKey = if (rangeTicks != null && shownExecution != null) RangeSeries(shownExecution, rangeTicks) else null
                    val rangeSnapshot = if (rangeKey != null && rangeFeed != null) {
                        val updates = remember(rangeFeed, rangeKey) { rangeFeed.rangeCharts.map { it[rangeKey] }.distinctUntilChanged() }
                        updates.collectAsState(rangeFeed.rangeCharts.value[rangeKey]).value
                    } else null
                    val cacheProvider = com.unitrading.app.candleCacheProviderForBroker(chartSourceId)
                    val resetRevision = candleResetRevision.forSymbol(shownInstrument.symbol, cacheProvider)
                    val recentRange = rangeSnapshot?.candles.orEmpty()
                    val olderRange = if (rangeFeed != null && rangeKey != null) remember(rangeFeed, rangeKey, resetRevision) {
                        DesktopOlderRangeHistory(rangeFeed, rangeKey, scope, runtime.candleCacheSettings.minimum)
                    } else null
                    if (olderRange != null) DisposableEffect(olderRange) { onDispose { olderRange.dispose() } }
                    val rangeBars = if (rangeTicks != null) olderRange?.displayed(recentRange) ?: recentRange else null
                    val rangeIssue = rangeSnapshot?.issue
                    val rangeNotice = if (rangeTicks == null) null else when {
                        shownExecution == null -> "等待连续合约匹配实际月份"
                        rangeIssue != null -> rangeIssue.label
                        !market.connected -> "Range 行情连接中断，等待重连"
                        rangeSnapshot?.historyBars == null -> "正在获取券商 Range 行情"
                        rangeBars.isNullOrEmpty() -> "当前合约暂未返回 Range K 线"
                        else -> null
                    }
                    val regularSession = rangeTicks == null && chartPreferences.sessionForChart(chartId) == ChartSession.REGULAR
                    val sessionResult = if (rangeBars == null) displayedChartHistory(chartFeed, shownInstrument.symbol, shownTimeframe, regularSession, sourceMarket.revision)
                    else SessionResult(remember(rangeBars) { rangeBars.map(RangeCandle::asCandle) }, rangeNotice)
                    val recovery = if (rangeBars == null && sourceMarket.connected) chartFeed as? ChartHistoryRecovery else null
                    val historyFrame = chartSessionSource(shownInstrument.symbol, shownTimeframe, regularSession)
                    val historyIssue = recovery?.chartHistoryIssue(shownInstrument.symbol, historyFrame)
                    val issueText = historyIssue?.message
                    val pineSecurityFeeds = pineSecurityRequests[chartId].orEmpty().sortedBy { it.seconds }.associateWith { frame ->
                        key(frame) { displayedChartHistory(chartFeed, shownInstrument.symbol, frame, regularSession, sourceMarket.revision).candles }
                    }
                    val pineCrossFeeds = pineCrossRequests[chartId].orEmpty().associateWith { (request, frame) ->
                        val feed = pineSessionFeed(request) ?: PineSessionFeed(request, regularSession)
                        key(request, frame) { pineCrossHistory(chartFeed, feed, frame, sourceMarket.revision) }
                    }
                    val historyKey = TabHistoryKey(shownInstrument.symbol, shownTimeframe, regularSession, resetRevision)
                    val olderHistory = if (rangeBars != null) null else remember(chartData, historyKey) {
                        chartData.history?.takeIf { it.first == historyKey }?.second
                            ?: DesktopOlderHistory(chartFeed, shownInstrument.symbol, shownTimeframe, regularSession, scope,
                                useCache = cacheProvider != null,
                                weeklyTarget = weeklyHistoryTarget(cacheProvider, runtime.candleCacheSettings.minimum),
                                writeCache = { span, bars, regular ->
                                runtime.saveChartHistoryIfCurrent(shownInstrument.symbol, resetRevision, cacheProvider) {
                                    chartFeed.cacheHistory(shownInstrument.symbol, shownTimeframe, span, bars, regular)
                                }
                            })
                    }
                    SideEffect {
                        if (chartData.history?.second !== olderHistory) {
                            chartData.history?.second?.dispose()
                            chartData.history = olderHistory?.let { historyKey to it }
                        }
                        if (sourceMarket.connected && rangeIssue == null && rangeSnapshot?.historyBars != null)
                            olderRange?.retainAndAlign(recentRange)
                        olderHistory?.retainDisplaced(sessionResult.candles)
                        if (sourceMarket.connected && sessionResult.notice == null) olderHistory?.alignInitialWeek()
                    }
                    if (phoneScreen && olderHistory != null && chartFeed is TradovateBroker) {
                        val failure = olderHistory.retryBefore
                        LaunchedEffect(olderHistory, failure) {
                            if (failure != null) {
                                kotlinx.coroutines.delay(4200)
                                olderHistory.expireFailure(failure)
                            }
                        }
                        val edge = olderHistory.recoveryEdge
                        LaunchedEffect(olderHistory, edge, sourceMarket.connected, sessionResult.notice, active) {
                            if (active && edge != null && sourceMarket.connected && sessionResult.notice == null) {
                                kotlinx.coroutines.delay(5000)
                                chartFeed.apiUsage.first { it.cooldownMs <= 0 && (it.routeWaitMs["md/getChart"] ?: 0L) <= 0 }
                                if (chartFeed.market.value.connected) olderHistory.recover(edge)
                            }
                        }
                    }
                    val shownCandles = remember(sessionResult.candles, olderHistory, olderHistory?.older) {
                        olderHistory?.displayed(sessionResult.candles) ?: sessionResult.candles
                    }
                    val pineWarmup = rememberPineWarmup(chartFeed.takeIf { sourceMarket.connected }?.let { it to resetRevision },
                        shownInstrument.symbol, shownTimeframe, regularSession, pineWarmupLimits[chartId] ?: 0, shownCandles, pineWarmups) { frame, from, until ->
                        if (chartFeed is TradovateBroker) chartFeed.pineHistory(shownInstrument.symbol, frame, from, until)
                        else chartFeed.observedHistory(shownInstrument.symbol, frame, from, until, ApiSource.INDICATOR)
                    }
                    val pineTape = if (active && pineFootprintCharts[chartId] == true) chartFeed.orderFlow?.collectAsState()?.value else null
                    val requestOlder = remember(olderHistory, olderRange, recentRange, sessionResult.notice, phoneScreen, sourceMarket.connected) {
                        if (phoneScreen && chartFeed is TradovateBroker && !sourceMarket.connected) null
                        else if (olderRange != null && rangeIssue == null) { _: Long -> olderRange.request(recentRange, automatic = true) }
                        else olderHistory?.takeIf { !regularSession || sessionResult.notice == null }?.let { loader -> { before: Long -> loader.request(before, automatic = true) } }
                    }
                    /** A step that belongs to the active chart. On any other chart it only makes that chart the active one, and the user repeats the step. */
                    fun onActive(block: () -> Unit) {
                        if (activeFlowTicket != null) return
                        if (!active) activateChart(chartId)
                        else if (displayedSession != null && displayedAccountId == accountId && accountContextCurrent()) block()
                    }
                    // Minimizing hides only the form; the active draft remains editable on the chart.
                    val draftShown = exitAllowed && activeFlowTicket == null && active && displayedAccountId == accountId && accountContextCurrent() && if (compact) orderActive else showTicketLines
                    // Draft lines take a drop at once; pending orders and positions wait for the confirmation dialogs.
                    val marketStop = if (nativeDesktop && draftShown && !busy && draft.kind == OrderKind.MARKET &&
                        terms.tp == TicketUnit.R && quote != null && reducible == 0L && !brackets.controls(true)) {
                        // Use the input ticket, not its changing, quote-derived size and R target.
                        val identity = remember(orderSession, instrument, draft, terms, savedRule) { Any() }
                        val snapshot = account
                        MarketStopPreview(identity) { moved ->
                            val input = moved.copy(takeProfit = null)
                            val entry = if (input.side == Side.BUY) quote.ask else quote.bid
                            try {
                                val estimate = terms.copy(sl = TicketUnit.PRICE, stop = "").price(input, instrument,
                                    session.account.currency, quote, savedRule, snapshot, hedging, null)
                                estimate to OrderPreview(entry, marginKnown = false, feesKnown = false)
                            } catch (e: IllegalArgumentException) {
                                (if (sizeByRisk) input.copy(lotsHundredths = 0L) else input) to
                                    OrderPreview(entry, errors = listOf(e.message ?: "无法计算订单预览"))
                            }
                        }
                    } else null
                    val actions = ChartOrderActions(
                        marketStopPreview = marketStop,
                        estimateDraft = { order -> estimateChartDraft(order, instrument, quote) },
                        // A reduction on a sized account carries no stop, so its draft offers none to add either.
                        draftStopManaged = brackets.controls(true) || reducible > 0,
                        draftTargetManaged = brackets.controls(false),
                        onDraftEntry = { price -> onActive { changeDraft(draft.copy(entry = instrument.formatPrice(price))) } },
                        onDraftProtection = { stop, price ->
                            onActive {
                                ticket.terms = if (stop) ticket.terms.copy(sl = TicketUnit.PRICE) else ticket.terms.copy(tp = TicketUnit.PRICE)
                                changeDraft(draft.withProtectionPrice(stop, instrument.formatPrice(price)))
                            }
                        },
                        editPending = plugin.capabilities.modifyPendingOrders,
                        estimatePending = displayedSession?.let { target -> target::previewOrderModification } ?: { _, _ -> OrderPreview(null) },
                        onPendingEntry = { order, price -> onActive { editPending(order, price, fromChart = true) } },
                        editPendingProtection = plugin.capabilities.modifyPendingProtection,
                        estimatePendingProtection = displayedSession?.let { target -> target::previewOrderProtection } ?: { _, _, _ -> OrderPreview(null) },
                        onPendingProtection = { order, sl, tp -> onActive { editPendingProtection(order, sl, tp, fromChart = true) } },
                        onProtection = { p, sl, tp -> onActive { editProtection(p, sl, tp, fromChart = true) } },
                        breakEvenPrice = ::breakEvenPrice,
                        onMoveStopToEntry = if (active && displayedSession?.account?.readOnly == false && plugin.capabilities.modifyProtection) {
                            { position, stop -> onActive {
                                if (!accountOperationPending()) editProtection(position, sl = stop, immediately = true)
                            } }
                        } else null,
                        onLineAction = { action -> onActive { runLineAction(action) } },
                        draftQuantity = draft.quantity,
                        onDraftQuantity = { value -> onActive { changeDraft(draft.copy(quantity = value)) } },
                        inlineDraftQuantity = (desktopStyle || phoneScreen) && !sizeByRisk,
                        directDraftSubmit = (desktopStyle || phoneScreen) && request != null,
                        addProtection = plugin.capabilities.addProtection,
                        addPositionProtection = plugin.capabilities.addPositionProtection,
                        removeProtection = plugin.capabilities.removeProtection,
                        entryKinds = if (entryBlocked) emptySet() else plugin.capabilities.orderKinds,
                        // A chart that is not the active one shows the quantity its symbol's order panel was left with.
                        entryLots = if (sizeByRisk) request?.lotsHundredths.takeIf { active }
                        else shownInstrument.parseQuantity(if (active) draft.quantity else
                            orderSessions["$chartId/${shownInstrument.symbol}/$shownExecution"]?.draft?.value?.quantity ?: if (shownInstrument.quantityDecimals == 0) "1" else "0.10"),
                        onEntryOrder = { side, kind, price -> if (!entryBlocked) onActive { prepareChartOrder(chartId, side, kind, price) } },
                        estimateStandalone = { order, price -> displayedSession?.previewOrderChange(order.id, price, order.request.lotsHundredths) ?: OrderPreview(null) },
                        onStandalone = { order, price -> onActive { changeAlone(order, price, order.request.lotsHundredths, fromChart = true) } },
                        tradingKeys = tradingPreferences.tradingKeys.takeIf { !entryBlocked && keyboardTrading && tradingPreferences.shortcuts == null && OrderKind.MARKET in plugin.capabilities.orderKinds },
                        shortcuts = tradingPreferences.shortcuts.takeIf {
                            keyboardTrading && !showSettings && confirmation == null && protection == null &&
                                cancelReview == null && flattenReview == null && flattenResults == null
                        },
                        onShortcut = { action -> onActive { runShortcut(action) } },
                        instantOrders = skipConfirmation,
                        stopRequiredForSizing = sizeByRisk,
                        attachedProtection = listOfNotNull("SL".takeIf { brackets.controls(true) }, "TP".takeIf { brackets.controls(false) })
                            .joinToString("/").ifEmpty { null },
                        onMarketOrder = { side -> onActive { orderFromChart(side, OrderKind.MARKET, null, fromKeys = true) } },
                    )
                    // Every chart has its own tools and selection; the drawings themselves are shared through the library.
                    val drawings = runtime.drawingsForChart(chartId)
                    val indicatorController = runtime.indicatorsForChart(chartId)
                    runtime.undoForChart(chartId, scope)
                    val chartIndicatorSettings by indicatorController.settings.collectAsState()
                    val inputPick = pineInputPick?.takeIf { it.chartId == chartId }
                    LaunchedEffect(indicatorController) { indicatorController.restorePine() }
                    BoxWithConstraints(selectable.testTag("chart-view-$chartId")) {
                    // Split cells can be narrower than the desktop window that contains them.
                    val chartCompact = compact || maxWidth < 600.dp
                    val chartShort = chartCompact && maxHeight < 550.dp
                    Row(Modifier.fillMaxSize()) {
                    if (!workspaceFullscreen(chartWorkspace) && !shared && !focusedPlot && !cleanLandscape && !(immersive && orderActive)) {
                        if (if (tablet) tabletTools else drawings.toolbarOpen || !chartCompact) com.unitrading.chart.drawing.DrawingToolbar(drawings, chartIndicatorSettings.indicators.size,
                            { scope.launch { indicatorController.apply(IndicatorSettings()) } },
                            historyVisible = historyVisible, onHistoryChange = ::changeHistory)
                    }
                    val chartColors = rememberChartPalette(appearance.candleColors)
                    CompositionLocalProvider(LocalChartPineState provides chartData.pine,
                        LocalCapture provides null,
                        LocalTradingPalette provides chartColors,
                        LocalLandscapePlot provides if (!immersive) null else LandscapePlot(
                            interactive = active && !focusedPlot && !orderActive,
                            pickEntry = active && orderOpen && !busy && confirmation == null &&
                                (draft.kind == OrderKind.LIMIT || draft.kind == OrderKind.STOP),
                            toggleFocus = if (orderActive) null else ({ focusedPlot = !focusedPlot }),
                        ),
                        com.unitrading.chart.LocalAxisWorkspace provides chartWorkspace) {
                    TradingChart("$brokerId/$displayedAccountId/${plugin.hashCode()}", shownInstrument, shownQuote, shownCandles, shownTimeframe, { frame -> selectTimeframe(chartId, frame) },
                        displayedAccount.positions.filter { it.symbol == shownExecution },
                        displayedAccount.trades.filter { it.symbol == shownExecution },
                        selectedPositionId.takeIf { active }, focusedTrade.takeIf { active }, chartDraft.takeIf { draftShown }, preview.takeIf { draftShown },
                        displayedAccount.orders.filter { it.request.symbol == shownExecution }, actions,
                        Modifier.weight(1f).fillMaxHeight(), environment = plugin.descriptor.environment, executions = displayedAccount.executions.filter { it.symbol == shownExecution }, indicators = if (drawings.hideIndicators) emptyList() else chartIndicatorSettings.indicators,
                        onIndicators = { activateChart(chartId); indicatorChartId = chartId; editingIndicator = null; initialPineAnchors = emptyList(); showIndicators = true },
                        focusedExecution = focusedExecution.takeIf { active },
                        instruments = watchInstruments, onSymbol = { value -> activateChart(chartId); chooseSymbol(value) }, intervals = intervalsFor(chartId),
                        connected = market.connected && (rangeTicks == null || rangeSnapshot?.subscribed == true),
                        indicatorPaneFractions = studyFor(chartId).fractions,
                        onIndicatorPaneFractions = { studyPanes[chartId] = studyFor(chartId).copy(fractions = it) },
                        initialStudyFolds = studyFor(chartId).folded,
                        onStudyFolds = { studyPanes[chartId] = studyFor(chartId).copy(folded = it) },
                        onSide = if (entryBlocked) null else { side -> onActive {
                            val base = if (compact && orderPanelState == MobileOrderPanelState.CLOSED)
                                OrderDraft(quantity = if (instrument.quantityDecimals == 0) "1" else "0.10") else draft
                            changeDraft(base.withSide(side, instrument, quote))
                            openChartOrderEditor(chartId)
                        } },
                        paintPreview = if (shownCandles.isEmpty() && !regularSession && rangeBars == null &&
                            chartFeed is TradovateBroker && sourceMarket.connected)
                            chartFeed.intradayPreview(shownInstrument.symbol, shownTimeframe) else emptyList(),
                        // The legend's fold is remembered once the user toggles it; until then short phone screens start folded.
                        chrome = ChartChrome(chartCompact, if (desktopStyle) chartPreferences.chartLegendCollapsed[chartId] ?: false else chartPreferences.legendCollapsed ?: (compactShort || chartShort),
                            { folded -> scope.launch { if (desktopStyle) runtime.chartPreferences.setChartLegendCollapsed(chartId, folded) else runtime.chartPreferences.setLegendCollapsed(folded) } },
                            ordering = compact && orderOnChart && orderOpen && (!immersive || active), drawings = drawings, showDrawingFavorites = active && !shared && !focusedPlot && !cleanLandscape && !(immersive && orderActive), views = runtime.chartViews,
                            tabAxis = chartData.axis,
                            chartViewId = if (chartId == MAIN_CHART) null
                                else "$chartId:${chartPreferences.drawingLayoutEpochs[chartWorkspace] ?: 0L}",
                            showHistory = historyVisible, onShowHistory = ::changeHistory,
                            sharedToolbar = shared || immersive, layerState = if (shared || phoneSplit || immersive) layersFor(chartId) else null,
                            phoneLayout = if (!shared) phonePicker else null,
                            chartStyle = chartPreferences.styleForChart(chartId),
                            rangeBars = rangeBars, rangeSeries = rangeKey,
                            onChartStyle = { style -> scope.launch { runtime.chartPreferences.setChartStyleFor(chartId, style) } },
                            desktopAxisStyle = desktopStyle, tabletCompactAxis = tablet,
                            showDrawingToolbarToggle = !tablet && !immersive && !workspaceFullscreen(chartWorkspace) && (!phoneScreen || !shared || active),
                            showNavigation = (!desktopStyle || tablet) && !(phoneScreen && shared),
                            statusQuote = shownInstrument.priceSymbol?.let { market.quotes[it] },
                            sessionCalendar = market.sessionCalendar,
                            showWatermark = appearance.showChartWatermark,
                            tradingDayDivider = appearance.tradingDayDivider,
                            chartTimeZone = appearance.chartTimeZone, sessionNotice = issueText ?: sessionResult.notice,
                            historyNotice = issueText ?: rangeNotice ?: olderHistory?.notice,
                            onHistoryRetry = if (historyIssue != null && recovery != null) {
                                { recovery.retryChartHistory(shownInstrument.symbol, historyFrame) }
                            } else null,
                            onNeedEarlierHistory = requestOlder,
                            onEarlierHistoryDrag = if (requestOlder != null) (olderHistory?.dragAction() ?: olderRange?.dragAction(recentRange)) else null,
                            onEarlierHistoryWheel = if (requestOlder != null) (olderHistory?.wheelAction() ?: olderRange?.dragAction(recentRange)) else null,
                            chartTimeZoneLabel = appearance.chartTimeZone.labelAt(if (market.connected) market.quotes.values.maxOfOrNull { it.timeMs } else null),
                            regularSession = regularSession,
                            marketDataSource = chartFeed,
                            pineHistoryRevision = resetRevision,
                            pineSecurityFeeds = pineSecurityFeeds,
                            pineLibraries = pineLibraries,
                            pineWarmup = pineWarmup,
                            onPineWarmupRequest = { limit ->
                                if (limit > 0) pineWarmupLimits[chartId] = limit else pineWarmupLimits.remove(chartId)
                            },
                            pineFootprintTape = pineTape,
                            onPineFootprintRequest = { enabled ->
                                if (enabled) pineFootprintCharts[chartId] = true else pineFootprintCharts.remove(chartId)
                            },
                            pineCrossInstruments = catalog.instruments,
                            pineCrossFeeds = pineCrossFeeds,
                            onPineCrossRequests = { requests ->
                                if (pineCrossRequests[chartId].orEmpty() != requests) {
                                    if (requests.isEmpty()) pineCrossRequests.remove(chartId) else pineCrossRequests[chartId] = requests
                                }
                            },
                            pineElectronicSession = plugin.descriptor.environment.isRithmicChartSource && usesCmeElectronicSession(shownInstrument.symbol),
                            onPineSecurityRequests = { frames ->
                                if (pineSecurityRequests[chartId].orEmpty() != frames) {
                                    if (frames.isEmpty()) pineSecurityRequests.remove(chartId) else pineSecurityRequests[chartId] = frames
                                }
                            },
                            onOpenSettings = { openChartSettings(chartId, fromPlot = true) },
                            priceAxis = chartPreferences.axisForLayout(chartId, priceAxis),
                            onPriceAxis = { value -> changeAxis(chartId,value) },
                            margins = chartPreferences.marginsFor(chartId),
                            onMargins = { value, all -> runtime.chartPreferences.setChartMargins(if (all) liveChartIds else setOf(chartId), value) },
                            lockedCrosshairTime = lockedCrosshairTime,
                            onLockedCrosshairTime = { runtime.chartLockedTime.value = it },
                            synchronization = synchronization,
                            templates = runtime.chartTemplates, templateTransfer = transferFor(chartId, shownTimeframe),
                            onApplyTemplate = { template -> scope.launch {
                                if (indicatorController.apply(IndicatorSettings(template.indicators))) {
                                    changeAxis(chartId,template.axis)
                                } else indicatorController.error.value?.let { showNotice(it, attention = true) }
                            } },
                            onIndicatorChanges = { configs -> scope.launch { indicatorController.apply(IndicatorSettings(configs)) } },
                            allIndicators = chartIndicatorSettings.indicators,
                            indicatorListCollapsed = chartPreferences.chartIndicatorListCollapsed[chartId],
                            onIndicatorListCollapsed = { folded -> scope.launch { runtime.chartPreferences.setChartIndicatorListCollapsed(chartId, folded) } },
                            onIndicatorVisibility = { id -> scope.launch {
                                indicatorController.update { items -> items.map { if (it.id == id) it.copy(visible = !it.visible) else it } }
                            } },
                            onEditIndicator = { id, title ->
                                activateChart(chartId)
                                indicatorChartId = chartId
                                editingIndicator = id to title
                                initialPineAnchors = emptyList()
                                showIndicators = true
                            },
                            pineInputAnchorTitle = inputPick?.anchor?.title,
                            onPineInputAnchor = inputPick?.let { pick -> { time, price ->
                                pineInputPick = null
                                pick.select(time, price)
                            } },
                            onCancelPineInputAnchor = inputPick?.let { pick -> { pineInputPick = null; pick.cancel() } },
                            onDeleteIndicator = { id -> scope.launch { indicatorController.update { items -> items.filterNot { it.id == id } } } },
                            objectLayers = runtime.objectLayersForChart(chartId),
                            onAlerts = if (!hasAlertRail(chartWorkspace) && !(tablet && chartFullscreen))
                                ({ alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument, shownTimeframe, shownQuote) }) else null,
                            alertLevels = liveChartLevels(activeAlerts, runtime, chartFeed, shownInstrument, shownQuote, sourceMarket.revision),
                            alertActions = ChartAlertActions(
                                rule = { id -> runtime.alerts.book.value.rules.firstOrNull { it.id == id } },
                                move = runtime.alerts::moveLevel,
                                pause = { id -> scope.launch { runtime.alerts.pause(id) } },
                                duplicate = { id -> alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument,
                                    shownTimeframe, shownQuote, copyId = id) },
                                remove = runtime.alerts::delete),
                            onIndicatorAlert = { config, options ->
                                val signal = IndicatorSignal(config, pineTitle = options.firstOrNull()?.first.orEmpty(),
                                    pineIndex = if (options.isEmpty() && hasDynamicAlerts(config.pineSource.orEmpty())) -1 else 0)
                                alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument, shownTimeframe, shownQuote,
                                    signal = signal, pine = options)
                            },
                            onEditAlert = { id -> alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument, shownTimeframe, shownQuote, editId = id) },
                            onPriceAlert = { price -> alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument, shownTimeframe, shownQuote, price) },
                            onDrawingAlert = { item -> alertEntry = AlertEntry(chartSourceId, chartId, shownInstrument, shownTimeframe, shownQuote, drawing = item) },
                            onDrawingPositionOrder = if (entryBlocked) null else { drawing -> onActive { orderFromPositionDrawing(drawing) } },
                            phoneContextMenu = phoneScreen,
                            compactContextMenu = tablet,
                            onOpenOrderAt = if (entryBlocked || OrderKind.LIMIT !in plugin.capabilities.orderKinds) null else { price: Long -> onActive {
                                changeDraft(draft.copy(kind = OrderKind.LIMIT, entry = instrument.formatPrice(price)))
                                showDraft = true
                                openChartOrderEditor(chartId)
                            } },
                            locked = chartPreferences.chartLocked && !chartCompact,
                            onLocked = if (chartCompact) null else { locked: Boolean -> scope.launch { runtime.chartPreferences.setChartLocked(locked) }; Unit }, toolbarEnd = {
                                chartToolbarEnd(chartId.takeIf { !shared && rangeTicks != null }, narrowPhoneCloud)
                            }))
                    }

                    }
                    }
                    }
                }
                @Composable fun replayView(ready: ReplayPrepared, input: ReplayInput, feed: BrokerPlugin,
                    forceGuide: Boolean, tab: DesktopReplayTab?, dismiss: () -> Unit) {
                    HistoricalReplayDialog(input, replayHoldKey = tradingPreferences.effectiveShortcuts.run { replayHoldKey.takeIf { replayHoldEnabled } },
                        records = runtime.replayRecords, intervals = intervals, tablet = tablet, phone = phoneScreen, tab = tab,
                        indicatorLibrary = runtime.indicatorLibrary,
                        saveReplayTimeZone = runtime.chartPreferences::setReplayTimeZone,
                        tradingDayDivider = chartPreferences.displayFor(primaryWorkspace).tradingDayDivider, drawingDefaults = runtime.drawingLibrary,
                        globalDrawings = runtime.globalDrawings, historyError = ready.warnings.takeIf { it.isNotEmpty() }?.joinToString("；"),
                        onGuideFinished = if (desktopStyle && (forceGuide || InterfaceGuide.REPLAY_CONTROLS !in tradingPreferences.viewedGuides))
                            ({ finishGuide(InterfaceGuide.REPLAY_CONTROLS) }) else null,
                        historyBroker = feed,
                        minutePage = { symbol, from, until, backward, limit ->
                            runtime.replayHistory.loadMinutePage(feed, symbol, from, until, backward,
                                desktopStyle, ready.useCache, limit)
                        },
                        replayHistoryRange = { symbol, frame, from, until ->
                            runtime.replayHistory.load(feed, symbol, frame, from, until,
                                cacheEnabled = desktopStyle, useCache = ready.useCache).result
                        },
                        onDismiss = dismiss)
                }
                // A toolbar follows the last-selected chart in its own workspace.
                @Composable fun sharedChartBar(workspace: String, modifier: Modifier, singleLine: Boolean) {
                    var replayInput by remember { mutableStateOf<ReplayInput?>(null) }
                    var replaySetup by remember { mutableStateOf(false) }
                    var replayPrepared by remember { mutableStateOf<ReplayPrepared?>(null) }
                    var forceReplayGuide by remember { mutableStateOf(false) }
                    LaunchedEffect(replayGuideRequest, workspace, desktopStyle) {
                        if (desktopStyle && replayGuideRequest == workspace) {
                            forceReplayGuide = true
                            replaySetup = true
                            replayGuideRequest = null
                        }
                    }
                    val target = workspaceSelected[workspace] ?: workspace
                    val slot = shownCharts[target]
                    val selectedInstrument = if (target == workingChart) instrument else
                        catalog.instruments.firstOrNull { it.symbol == slot?.symbol } ?: instrument
                    val selectedFrame = slot?.timeframe ?: timeframe
                    val currentLayers = layersFor(target)
                    val paneFlow = paneFlows[target].takeIf { flowAvailable }
                    val indicatorController = paneFlow?.menu?.controller ?: runtime.indicatorsForChart(target)
                    val indicatorSettings by indicatorController.settings.collectAsState()
                    fun work(action: () -> Unit) { activateChart(target); action() }
                    ChartToolbar(selectedInstrument, watchInstruments.ifEmpty { listOf(selectedInstrument) },
                        { value -> work { chooseSymbol(value) } }, selectedFrame, { value -> selectTimeframe(target, value) }, intervalsFor(target),
                        paneFlow?.let { flowLayers(it.controls) } ?: currentLayers.toggles(runtime.drawingsForChart(target)),
                        ChartToggle(if (indicatorSettings.indicators.isEmpty()) "指标" else "指标 ${indicatorSettings.indicators.size}",
                            indicatorSettings.indicators.any { it.visible }) {
                                if (paneFlow != null) paneFlow.menu.picker = true
                                else work { indicatorChartId = target; editingIndicator = null; showIndicators = true }
                            },
                        modifier, compact = compact && !singleLine, trailing = {
                            if (phoneScreen) chartToolbarEnd(target.takeIf { rangeTicksFor(it) != null }, narrowPhoneCloud)
                        }, phoneLayout = phonePicker,
                        onShare = null,
                        onAlerts = if (hasAlertRail(workspace) || (tablet && chartFullscreen)) null else ({ openAlertsFor(target, selectedInstrument, selectedFrame) }),
                        chartStyleControl = {
                            ChartStyleMenu(chartPreferences.styleForChart(target), framed = !phoneScreen) { style ->
                                scope.launch { runtime.chartPreferences.setChartStyleFor(target, style) }
                            }
                        },
                        additionalControls = {
                            if (phoneScreen) {
                                LocalCommunity.current?.takeIf { it.mobile }?.let { PhoneCommunityLayoutButton(it, workspace) }
                            } else {
                                if (LocalCloseChartTools.current == null) DesktopToolDivider()
                                ChartLayoutMenu(layoutOf(workspace), syncSettings(workspace), { changeChartSync(workspace, it) }) {
                                    selectSplitLayout(workspace, it)
                                }
                                LocalCommunity.current?.takeUnless { it.socialOnly }?.let { community -> CommunityLayoutButton(community, workspace) }
                            }
                            if (desktopStyle) DesktopToolDivider()
                            if (desktopStyle) ChartSessionControls(
                                if (rangeTicksFor(target) != null) ChartSession.ELECTRONIC else chartPreferences.sessionForChart(target),
                                onSession = { value -> selectChartSession(target, value) })
                            if (desktopStyle) DesktopHint(reviewText("历史回放", "Historical replay")) {
                                AdaptiveChartChip("回放", direct = true, onClick = {
                                    val current = replayTab
                                    if (current != null) {
                                        focusManager.clearFocus(force = true)
                                        current.moveToWindow(false)
                                    } else { forceReplayGuide = false; replaySetup = true }
                                },
                                    modifier = Modifier.testTag("open-historical-replay"), label = { Text("回放", maxLines = 1) },
                                    leadingIcon = { Icon(AppIcons.ReplayEntry, null, Modifier.size(18.dp)) },
                                    colors = AssistChipDefaults.assistChipColors(containerColor = toolbarSurface(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .94f)),
                                        leadingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            }
                            if (desktopStyle) DesktopHint(reviewText("双击图表空白处可切换全屏", "Double-click empty chart space to toggle fullscreen")) {
                                AdaptiveChartChip(if (workspaceFullscreen(workspace)) "退出全屏" else "图表全屏", direct = true,
                                    onClick = {
                                        work {
                                            if (workspace in detachedWorkspaces) {
                                                val next = !workspaceFullscreen(workspace)
                                                detachedFullscreen[workspace] = next
                                                if (!next) detachedFullscreenTicket.remove(workspace)
                                            } else { chartFullscreen = !chartFullscreen; if (!chartFullscreen) fullscreenTicket = false }
                                        }
                                    }, modifier = Modifier.testTag("chart-fullscreen"),
                                    label = { Text(if (workspaceFullscreen(workspace)) "退出全屏" else "图表全屏", maxLines = 1) },
                                    leadingIcon = { Icon(if (workspaceFullscreen(workspace)) AppIcons.FullscreenExit else AppIcons.Fullscreen, null, Modifier.size(18.dp)) },
                                    colors = AssistChipDefaults.assistChipColors(containerColor = toolbarSurface(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .94f)),
                                        leadingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            }
                        }, singleRow = singleLine, phoneWheel = phoneScreen)
                    if (replaySetup) ReplaySetupDialog(chartFeed, runtime.replayHistory, catalog.instruments, selectedInstrument,
                        chartPreferences.replayTimeZone ?: chartPreferences.displayFor(primaryWorkspace).chartTimeZone,
                        market.simulatedTimeMs, selectedFrame,
                        tablet = tablet, cacheAvailable = desktopStyle,
                        onGuideFinished = if (desktopStyle && (forceReplayGuide || InterfaceGuide.REPLAY_SETUP !in tradingPreferences.viewedGuides))
                            ({ finishGuide(InterfaceGuide.REPLAY_SETUP) }) else null,
                        saveReplayTimeZone = runtime.chartPreferences::setReplayTimeZone,
                        onDismiss = { replaySetup = false; forceReplayGuide = false }, onReady = { ready ->
                            replaySetup = false
                            val chosen = ready.instruments.firstOrNull { it.symbol == selectedInstrument.symbol } ?: ready.instruments.first()
                            val replayRegular = chartPreferences.sessionForChart(target) == ChartSession.REGULAR
                            val input = ReplayInput(chosen, ready.initialFrame, replayRegular,
                                ready.zone, ready.windows.getValue(chosen.symbol).candles, indicatorSettings.indicators.toList(),
                                Timeframe.M1, ready.instruments, intervals, priceAxis, skipConfirmation, ready.riskConfig,
                                minuteReplay = true, startTimeMs = ready.range.start,
                                minuteWindows = ready.windows)
                            if (nativeDesktop) {
                                focusManager.clearFocus(force = true)
                                replayTab = DesktopReplayTab(input, ready, chartFeed, forceReplayGuide)
                                forceReplayGuide = false
                            } else {
                                replayInput = input
                                replayPrepared = ready
                            }
                        })
                    if (replayPrepared != null && replayInput != null) {
                        replayView(requireNotNull(replayPrepared), requireNotNull(replayInput), chartFeed, forceReplayGuide, null) {
                            replayPrepared = null; replayInput = null; forceReplayGuide = false
                        }
                    }
                }
                @Composable fun workspaceView(workspace: String, m: Modifier, ownToolbar: Boolean) {
                    val selected = workspaceSelected[workspace] ?: workspace
                    val flow = paneFlows[selected].takeIf { flowAvailable }
                    val toolsId = flow?.toolsId ?: selected
                    val indicatorController = flow?.menu?.controller ?: runtime.indicatorsForChart(selected)
                    val indicatorSettings by indicatorController.settings.collectAsState()
                    val currentDrawings = runtime.drawingsForChart(toolsId)
                    runtime.undoForChart(toolsId, scope)
                    Column(m) {
                        if (!immersive && (ownToolbar || !unifiedChartBar)) {
                            CompositionLocalProvider(LocalDesktopChartBar provides if (nativeDesktop) DesktopChartBar.CHART else null) {
                                sharedChartBar(workspace, Modifier.fillMaxWidth().padding(horizontal = if (phoneScreen) 0.dp else 4.dp), ownToolbar)
                            }
                            DividerLine()
                        }
                        Row(Modifier.weight(1f).fillMaxWidth()) {
                            if (!workspaceFullscreen(workspace) && !(immersive && (cleanLandscape || orderActive))) {
                                if (if (tablet) tabletTools else !phoneScreen || currentDrawings.toolbarOpen) com.unitrading.chart.drawing.DrawingToolbar(currentDrawings, indicatorSettings.indicators.size,
                                    { scope.launch { indicatorController.apply(IndicatorSettings()) } },
                                    historyVisible = historyVisible, onHistoryChange = ::changeHistory)
                            }
                            key(workspace) {
                                ChartSplitWorkspace(if (phoneScreen) phoneLayout else layoutOf(workspace), selected, { id, cellModifier -> chartView(id, cellModifier, true) },
                                    Modifier.weight(1f).fillMaxHeight(), chartId = { id ->
                                        if (id == "main") workspace else cellId(workspace, id.removePrefix("split").toInt())
                                    }, ratiosOverride = workspaceRatios[workspace], favoriteDrawings = currentDrawings.takeUnless { immersive && (cleanLandscape || orderActive) },
                                    showFrames = !phoneScreen, phone = phoneScreen, lockSelection = immersive && orderActive,
                                    onAltSelect = if (!nativeDesktop) null else ({ id ->
                                        activateChart(id)
                                        activeChart == id
                                    }))
                            }
                        }
                    }
                }
                val chart: @Composable (Modifier) -> Unit = { m ->
                    when {
                        focusedPlot || singleTicketChart -> chartView(workingChart, m, false)
                        phoneScreen && !phoneSplit -> chartView(primaryWorkspace, m, false)
                        !splitAvailable -> chartView(primaryWorkspace, m.chartFrame(), false)
                        else -> workspaceView(primaryWorkspace, m, false)
                    }
                }
                // Notifications occupy overlay space, never alter chart/panel constraints, and do not dim the workspace.
                fun BoxScope.tradeNoticePosition(notice: TradingNotice): Modifier =
                    if (notice.tone == NoticeTone.ATTENTION) Modifier.align(Alignment.Center).padding(horizontal = 12.dp).widthIn(max = 420.dp)
                    else Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                        .widthIn(max = 420.dp)
                // Keep the log tab clickable even while a new trigger notification is on screen.
                val alertsAtRight = desktopStyle && (alertDockOpen && !chartFullscreen && activeWindow == null ||
                    alertEntry?.fromBell == true)
                val notices: @Composable BoxScope.(top: Dp, limit: Dp, end: Boolean) -> Unit = { top, limit, end ->
                Column(Modifier.align(when {
                    alertsAtRight -> Alignment.TopStart
                    end -> Alignment.TopEnd
                    else -> Alignment.TopCenter
                })
                    .padding(start = 12.dp, end = 12.dp, top = top)
                    .widthIn(max = 420.dp).fillMaxWidth().heightIn(max = limit)
                    .verticalScroll(rememberScrollState()).testTag("notification-overlay"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AlertNotice(runtime.alerts)
                    storageError?.let { message ->
                        FloatingNoticeCard(TradingNotice(0, message, NoticeTone.ATTENTION, persistent = true), "storage-notice", null,
                            title = "保存失败", action = { TextButton({ scope.launch { runtime.save() } }, Modifier.testTag("retry-storage-save")) { Text("重试保存") } })
                    }
                    workspaceAccountError?.let { message ->
                        FloatingNoticeCard(TradingNotice(0, message, NoticeTone.ATTENTION, persistent = true), "workspace-account-storage-notice", null,
                            title = "子窗口账户设置")
                    }
                    shownNotice()?.takeUnless { panelOpen || desktopStyle || it.tone != NoticeTone.ATTENTION }?.let { current ->
                        FloatingNoticeCard(current, "trade-notice", { dismissNotice(current) }, title = "操作提示")
                    }
                    loginMessage?.let { message -> key(message) {
                        var dismissed by remember { mutableStateOf(false) }
                        if (!dismissed) FloatingNoticeCard(TradingNotice(0, message, persistent = true), "saved-login-status", { dismissed = true }, title = "登录状态")
                    } }
                }
                if (!popupVisible) shownNotice()?.takeIf { desktopStyle || (!panelOpen && it.tone != NoticeTone.ATTENTION) }?.let { current ->
                    FloatingNoticeCard(current, "trade-notice", { dismissNotice(current) },
                        tradeNoticePosition(current), title = "操作提示")
                }
                }
                // Everything a trade or a chart can ask for in a dialog; it opens in the window the user is working in.
                val tradeDialogs: @Composable () -> Unit = {
                alertEntry?.let { entry ->
                    val indicators by runtime.indicatorsForChart(entry.chart).settings.collectAsState()
                    if (desktopStyle && entry.fromBell) {
                        // Full-screen and detached charts have no rail.
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                            AlertDockFrame(Modifier.width(380.dp).fillMaxHeight()) {
                                AlertCenter(runtime.alerts, entry, player, indicators.indicators,
                                    indicatorLibrarySettings.scripts, docked = true, phone = false) { alertEntry = null }
                            }
                        }
                    } else if (phoneScreen) {
                        PhoneAlertSheet(onClose = { alertEntry = null }) {
                            AlertCenter(runtime.alerts, entry, player, indicators.indicators,
                                indicatorLibrarySettings.scripts, docked = true, phone = true) {
                                alertEntry = null
                            }
                        }
                    } else {
                        AlertCenter(runtime.alerts, entry, player, indicators.indicators, indicatorLibrarySettings.scripts,
                            phone = false, editorOnly = desktopStyle && alertDockOpen && hasAlertRail(workspaceOf(entry.chart))) {
                            alertEntry = null
                        }
                    }
                }
                if (showIndicators) key(indicatorChartId) {
                    val controller = runtime.indicatorsForChart(indicatorChartId)
                    val edit = editingIndicator
                    PhonePanelScale(phoneScreen, .86f) {
                        if (edit == null) IndicatorPickerDialog(controller, runtime.indicatorLibrary, initialCommunity = communityQuery,
                            onConfirmPine = { config, anchors ->
                                initialPineAnchors = anchors
                                editingIndicator = config.id to config.indicatorTitle()
                            }) { showIndicators = false; communityQuery = null }
                        else IndicatorSettingsDialog(controller, edit.first, edit.second, pineLibraries,
                            pickingAnchor = pineInputPick != null,
                            initialAnchors = initialPineAnchors,
                            onPickAnchor = { anchor, apply -> pineInputPick = PineInputPick(indicatorChartId, anchor, apply) }) {
                            showIndicators = false
                            editingIndicator = null
                            pineInputPick = null
                            initialPineAnchors = emptyList()
                        }
                    }
                }
                if (!phoneScreen && (showOrder || popupVisible)) {
                    // The compact popup closes the way the dock minimizes: by its close button, by back or by a tap beside
                    // it, the draft stays on the chart and "下单" opens it again. Only "取消订单" drops it.
                    val dismissOrder: () -> Unit = { if (popupVisible) orderPanelState = MobileOrderPanelState.MINIMIZED else if (!busy) showOrder = false }
                    TabletPanelDialog(dismissOrder, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = !tablet),
                        tablet, width = 420.dp, height = 760.dp) {
                        Box {
                        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            if (desktopPreview) orderSession.BindDesktopForm(flatTicket)
                            OrderTicket(ticketInstrument, ticketQuote, plugin.capabilities, draft, ::changeDraft, preview, busy, {
                                if (!exitAllowed) showNotice("风控已禁止 $restricted 开仓", attention = true)
                                else if (popupVisible) reviewMobileOrder()
                                else request?.let { reviewTrade(Confirmation.Place(it, ticket = ticketReview)); showOrder = false }
                            }, Modifier.widthIn(max = 420.dp)
                                .fillMaxHeight(.94f).imePadding().testTag("order-popup"), environment = environment, capacity = capacity,
                                onRefreshCapacity = refreshCapacity, skipConfirmation = skipConfirmation, onClose = dismissOrder,
                                brackets = brackets, bracketOrder = request,
                                onChartAdjust = if (popupVisible) dismissOrder else null,
                                orderNotice = if (popupVisible) orderNotice else ({}),
                                onDiscard = if (popupVisible) ({ closeOrder() }) else null,
                                accountName = accountName, market = market, platformName = loginName, riskBlocked = !exitAllowed)
                        }
                        if (popupVisible && desktopStyle) shownNotice()?.let { current ->
                            FloatingNoticeCard(current, "trade-notice", { dismissNotice(current) },
                                tradeNoticePosition(current), title = "操作提示")
                        }
                        }
                    }
                }

                confirmation?.takeIf { action ->
                    val target = when (action) {
                        is Confirmation.Place -> action.request.symbol
                        is Confirmation.Close -> action.position.symbol
                        is Confirmation.Cancel -> action.order.request.symbol
                        Confirmation.Reset -> null
                    }
                    target == null || catalog.instruments.any { it.symbol == target }
                }?.let { action ->
                    val title = when (action) { is Confirmation.Place -> if (action.reversing != null) "确认反手 · 按双倍持仓量下单" else if (localDemo) "确认模拟下单" else "确认 ${plugin.descriptor.environment.label} 下单"; is Confirmation.Close -> "确认平仓"; is Confirmation.Cancel -> "确认撤单"; Confirmation.Reset -> "重置全部模拟数据？" }
                    val placeOrder = (action as? Confirmation.Place)?.let { runCatching { currentPlaceOrder(it.request, it.ticket) } }
                    val liveOrder = placeOrder?.getOrNull()
                    val livePreview = liveOrder?.let(::placePreview) ?: placeOrder?.exceptionOrNull()?.let {
                        OrderPreview(null, errors = listOf(it.message ?: "无法计算金额止损止盈"))
                    }
                    val confirmLabel = when (action) { is Confirmation.Place -> action.request.side.label(); is Confirmation.Close -> "平仓"; is Confirmation.Cancel -> "撤单"; Confirmation.Reset -> "重置" }
                    val confirmFocus = remember { FocusRequester() }
                    val confirmColor = when (action) {
                        is Confirmation.Place -> actionFill(if (action.request.side == Side.BUY) colors.Up else colors.Down)
                        else -> actionFill(MaterialTheme.colorScheme.error)
                    }
                    if (action is Confirmation.Close && action.chooseDemoSize && plugin is com.unitrading.demo.DemoBroker) {
                        val p = action.position
                        val spec = catalog.instruments.first { it.symbol == p.symbol }
                        DemoCloseReview(p, spec, market.quotes[p.symbol], accountName, busy,
                            onDismiss = { confirmation = null },
                            onConfirm = {
                                if (confirmation === action && !busy) {
                                    confirmation = null
                                    executeTrade(action)
                                }
                            })
                    } else if (action is Confirmation.Place) {
                        val r = liveOrder ?: action.request
                        val bracketsApply = orderRule.bracketsApply(account, hedging, r)
                        DesktopOrderConfirmation(title, loginName, accountName, environment.label, ticketInstrument, r, livePreview,
                            placeConfirmationDisclosure(r, bracketsApply, brackets.enabled, sizeByRisk), action.fromKeys, busy,
                            onCancel = { confirmation = null }, onConfirm = { confirmation = null; executeTrade(action) },
                            phone = phoneScreen, special = action.reversing != null,
                            reduction = newOrderExposure(account, hedging, r).reduces)
                    } else TradingFormDialog(
                        onDismissRequest = { if (!busy) confirmation = null },
                        title = { Text(title) },
                        // On a phone held sideways the rows do not fit: they scroll, and the buttons stay below them.
                        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("$loginName / $accountName / ${environment.label}", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            when (action) {
                                is Confirmation.Place -> Unit // Handled by the shared order review above.
                                is Confirmation.Close -> {
                                    Text("平掉 ${action.position.symbol} 的 #${shortId(action.position.id)} 全部 ${catalog.instruments.first { it.symbol == action.position.symbol }.formatQuantity(action.position.lotsHundredths)} ${catalog.instruments.first { it.symbol == action.position.symbol }.quantityUnit}，按当前可成交报价执行。")
                                    Text(TradingAction.CLOSE.help, style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                                }
                                is Confirmation.Cancel -> Text("撤销${action.order.role.label()} #${shortId(action.order.id)}。" +
                                    if (action.order.isProtection) "撤单后将移除这项保护，服务器也可能调整关联订单。" else "若已被触发，交易商将拒绝撤单。")
                                Confirmation.Reset -> Text("将覆盖两个交易商的全部本地模拟余额、仓位、挂单和历史，并重新生成演示交易。此操作不能撤销。")
                            }
                        } },
                        confirmButton = {
                            Button({
                                confirmation = null
                                executeTrade(action)
                            }, enabled = !busy && (livePreview == null || livePreview.valid), modifier = Modifier.testTag("confirm-action").focusRequester(confirmFocus).dialogButtonSize(), shape = dialogButtonShape,
                                colors = ButtonDefaults.buttonColors(containerColor = confirmColor, contentColor = contentOn(confirmColor))) { Text(confirmLabel) }
                        },
                        dismissButton = { DialogCancelButton({ confirmation = null }, enabled = !busy) { Text("取消") } },
                    )
                }
                cancelReview?.let { reviewed ->
                    ActionDialog("撤销全部挂单", AppIcons.DeleteSweep, "确认撤单",
                        onDismiss = { cancelReview = null }, onAction = {
                            if (!busy && cancelReview === reviewed) {
                                cancelReview = null
                                perform { cancelReviewedOrders(session, reviewed) { accountContextCurrent() } }
                            }
                        }, danger = true, tag = "confirm-cancel-all", enabled = !busy) {
                        ReviewSummary("$loginName / $accountName / ${environment.label}", "挂单数量 · ${reviewed.size}")
                        Text("包含所有品种的保护单，撤销后持仓可能失去止损或止盈。", color = colors.Loss)
                    }
                }
                flattenReview?.let { review ->
                    FlattenConfirmation(review, onCancel = { flattenReview = null }) {
                        if (!busy && !flattening && flattenReview === review) {
                            flattenReview = null
                            flattenSkipped = review.skipped
                            if (notice?.quota != null) notice = null
                            busy = true
                            flattenTotal = review.targets.size
                            flattening = true
                            scope.launch {
                                try {
                                    flattenResults = runtime.accountRisk.flattenAccounts(registry, review.targets)
                                    runtime.save()
                                } finally {
                                    flattening = false
                                    busy = false
                                }
                            }
                        }
                    }
                }
                if (flattening) ActionDialog("正在撤单和平仓", AppIcons.Sync, "", {}, {}, busy = true) {
                    ReviewSummary(reviewText("处理中 · $flattenTotal 个子账户", "Processing $flattenTotal subaccounts"),
                        reviewText("等待券商逐项确认。", "Waiting for broker confirmation for each account."))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                flattenResults?.let { FlattenResults(it, flattenSkipped) { flattenResults = null; flattenSkipped = emptyList() } }
                pendingEdit?.takeIf { edit -> catalog.instruments.any { it.symbol == edit.order.request.symbol } }?.let { edit ->
                    val order = edit.order
                    val spec = catalog.instruments.first { it.symbol == order.request.symbol }
                    val current = account.orders.firstOrNull { it.id == order.id }
                    val price = spec.parsePrice(edit.entry)
                    val canSize = nativeDesktop && order.editableEntrySize && (plugin is TradovateBroker || plugin is RithmicBroker)
                    val originalSize = order.request.lotsHundredths
                    val quantity = edit.quantity ?: spec.formatQuantity(originalSize)
                    val lots = if (canSize) spec.parseQuantity(quantity)?.takeIf { it > 0L } else originalSize
                    val validVersion = current != null && current.version == order.version && current.request == order.request &&
                        current.role == OrderRole.ENTRY && current.editable && (!canSize || current.editableEntrySize)
                    val estimate = when {
                        price == null || lots == null || !validVersion -> null
                        lots != originalSize -> session.previewOrderChange(order.id, price, lots)
                        else -> session.previewOrderModification(order.id, price)
                    }
                    TradingFormDialog(
                        modifier = Modifier.testTag("pending-entry-dialog"),
                        onDismissRequest = { if (!busy) pendingEdit = null },
                        title = { Text(if (canSize) reviewText("修改挂单", "Edit order") else "修改挂单入场价") },
                        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("${order.request.symbol} · ${order.request.side.label()}${order.request.kind.label()} · ${spec.formatQuantity(order.request.lotsHundredths)} ${spec.quantityUnit}", style = MaterialTheme.typography.titleSmall)
                            Text("原入场价 ${spec.formatPrice(order.request.entryPrice!!)}", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            PriceInput("新入场价", edit.entry, { pendingEdit = edit.copy(entry = it) }, "pending-entry")
                            if (canSize) {
                                PriceInput(reviewText("委托数量", "Quantity"), quantity, { pendingEdit = edit.copy(quantity = it) }, "pending-entry-size")
                                if (lots == null) Text(reviewText("请输入有效数量。", "Enter a valid quantity."), color = colors.Loss)
                                else if (lots != originalSize) EstimateRow(reviewText("数量变化", "Quantity change"),
                                    "${spec.formatQuantity(originalSize)} → ${spec.formatQuantity(lots)}")
                            }
                            EstimateRow("预计保证金", estimate?.takeIf { it.marginKnown }?.let { "${money(it.marginMicros)} USD" } ?: "—")
                            protectionDisplay(spec, order.request.side, price).Estimates(order.request.stopLoss, order.request.takeProfit,
                                estimate?.stopLossPnlMicros?.let { "${money(it, true)} USD" } ?: "未设置",
                                estimate?.takeProfitPnlMicros?.let { "${money(it, true)} USD" } ?: "未设置")
                            Text(if (canSize) reviewText("确认后按最新账户状态和报价重新校验。", "Account and quote will be checked again on confirmation.")
                                else "本次只改入场价，订单类型、数量和 SL/TP 不变。确认后会按最新报价重新校验。", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            if (!validVersion) Text("挂单已成交、已撤销或版本已更新，请取消后重新选择。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                            if (price == null) Text("请输入符合品种精度的有效价格。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                            estimate?.errors?.forEach { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
                            estimate?.warnings?.forEach { Text(it, Modifier.testTag("pending-entry-warning"), color = colors.Caution, style = MaterialTheme.typography.bodySmall) }
                        } },
                        confirmButton = { Button({
                            val newPrice = price ?: return@Button
                            val newSize = lots ?: return@Button
                            val latest = session.state.value.orders.singleOrNull { it.id == order.id }
                            if (latest == null || latest.version != order.version || latest.request != order.request ||
                                !latest.editable || latest.role != OrderRole.ENTRY || (newSize != originalSize && !latest.editableEntrySize)) {
                                showNotice("挂单已成交、已撤销或已更新，请重新选择", attention = true)
                                return@Button
                            }
                            pendingEdit = null
                            perform {
                                if (newSize != originalSize) session.changeOrder(requestId(), order.id, order.version, newPrice, newSize)
                                else session.modifyOrder(requestId(), order.id, order.version, newPrice)
                            }
                        }, Modifier.testTag("confirm-pending-entry").dialogButtonSize(), shape = dialogButtonShape,
                            enabled = !busy && validVersion && estimate?.valid == true, colors = brandButtonColors()) { Text(if (canSize) reviewText("确认改单", "Confirm changes")
                                else if (skipConfirmation) "应用改价" else "确认改价") } },
                        dismissButton = { DialogCancelButton({ pendingEdit = null }, enabled = !busy) { Text("取消") } },
                    )
                }
                standaloneEdit?.let { edit ->
                    val spec = catalog.instruments.firstOrNull { it.symbol == edit.order.request.symbol } ?: return@let
                    StandaloneOrderDialog(edit, spec, account.orders.firstOrNull { it.id == edit.order.id }, plugin.capabilities,
                        { price, lots -> session.previewOrderChange(edit.order.id, price, lots) }, busy, skipConfirmation, { standaloneEdit = it },
                        onConfirm = { price, lots ->
                            standaloneEdit = null
                            perform { session.changeOrder(requestId(), edit.order.id, edit.order.version, price, lots) }
                        },
                        onDismiss = { if (!busy) standaloneEdit = null })
                }
                pendingProtection?.let { edit ->
                    val spec = catalog.instruments.firstOrNull { it.symbol == edit.order.request.symbol } ?: return@let
                    PendingProtectionDialog(edit, spec, account.orders.firstOrNull { it.id == edit.order.id }, plugin.capabilities,
                        { sl, tp -> session.previewOrderProtection(edit.order.id, sl, tp) }, busy, { pendingProtection = it },
                        onConfirm = { sl, tp ->
                            pendingProtection = null
                            perform { session.modifyOrderProtection(requestId(), edit.order.id, edit.order.version, sl, tp) }
                        },
                        onDismiss = { if (!busy) pendingProtection = null }, skipConfirmation = skipConfirmation)
                }
                protection?.takeIf { edit -> catalog.instruments.any { it.symbol == edit.position.symbol } }?.let { edit ->
                    val p = edit.position
                    val spec = catalog.instruments.first { it.symbol == p.symbol }
                    val current = account.positions.firstOrNull { it.id == p.id }
                    val sl = if (edit.stopLoss.isBlank()) null else spec.parsePrice(edit.stopLoss)
                    val tp = if (edit.takeProfit.isBlank()) null else spec.parsePrice(edit.takeProfit)
                    val validInput = (edit.stopLoss.isBlank() || sl != null && sl > 0 && sl % spec.tickSize == 0L) && (edit.takeProfit.isBlank() || tp != null && tp > 0 && tp % spec.tickSize == 0L)
                    val validVersion = current?.version == p.version
                    val capabilityError = protectionEditError(plugin.capabilities, p, sl, tp)
                    val priceError = if (validInput) positionProtectionError(spec, p, market.quotes[p.symbol], sl, tp) else null
                    val addNote = protectionAddNote(plugin.capabilities, p, sl, tp)
                    fun inputLabel(line: String, current: Long?) = when {
                        current == null -> "$line（留空不设置）"
                        plugin.capabilities.removeProtection -> "新$line（留空移除）"
                        else -> "新$line（保留原价或修改）"
                    }
                    fun estimate(price: Long?): String = price?.takeIf { it > 0 }?.let {
                        runCatching { "${money(grossPnl(spec, p.side, p.lotsHundredths, p.entryPrice, it) - p.entryFeeMicros - commission(spec, p.lotsHundredths), true)} USD" }.getOrDefault("超出范围")
                    } ?: "未设置"
                    TradingFormDialog(
                        modifier = Modifier.testTag("protection-dialog"),
                        onDismissRequest = { if (!busy) protection = null },
                        title = { Text(if (addNote != null) "添加止损 / 止盈" else "修改止损 / 止盈") },
                        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("${p.symbol} · ${p.side.label()} ${spec.formatQuantity(p.lotsHundredths)} ${spec.quantityUnit} · #${shortId(p.id)}", style = MaterialTheme.typography.titleSmall)
                            Text("原 SL ${p.stopLoss?.let(spec::formatPrice) ?: "—"} / TP ${p.takeProfit?.let(spec::formatPrice) ?: "—"}", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            PriceInput(inputLabel("止损 SL", p.stopLoss), edit.stopLoss, { protection = edit.copy(stopLoss = it) }, "protect-sl")
                            PriceInput(inputLabel("止盈 TP", p.takeProfit), edit.takeProfit, { protection = edit.copy(takeProfit = it) }, "protect-tp")
                            if (addNote != null) Text(addNote, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("protection-add-note"))
                            else if (!plugin.capabilities.atomicProtectionEdit) Text("每次只能修改一条保护线。请等服务器确认后再修改另一条。", style = MaterialTheme.typography.bodySmall)
                            capabilityError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
                            protectionDisplay(spec, p.side, p.entryPrice).Estimates(sl, tp, estimate(sl), estimate(tp))
                            Text("当前显示预估结果。确认后由交易商校验并更新，跳空可能使实际结果与预估不同。", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            if (!validVersion) Text("仓位已关闭或止损/止盈已更新，请取消后重新选择。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                            if (!validInput) Text("价格须大于零，并符合该品种的最小变动单位。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
                            priceError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("protection-price-error")) }
                        } },
                        confirmButton = { Button({
                            protection = null
                            perform { session.modifyProtection(requestId(), p.id, p.version, sl, tp) }
                        }, Modifier.testTag("confirm-protection").dialogButtonSize(), shape = dialogButtonShape,
                            enabled = validInput && validVersion && capabilityError == null && priceError == null && !busy, colors = brandButtonColors()) { Text(if (skipConfirmation) "应用修改" else "确认修改") } },
                        dismissButton = { DialogCancelButton({ protection = null }, enabled = !busy) { Text("取消") } },
                    )
                }
                }
                val dialogsOpen = alertEntry != null || showIndicators || showOrder || popupVisible || confirmation != null || pendingEdit != null || pendingProtection != null || protection != null ||
                    standaloneEdit != null || cancelReview != null || flattenReview != null || flattening || flattenResults != null
                // A dialog stays in the window it opened in; notices follow the user from window to window. A window that
                // has gone hands both back to the main one.
                // Read as state where a window draws its overlay: that content belongs to another composition than this one.
                val dialogWindow = rememberUpdatedState(remember(dialogsOpen) { activeWindow }.takeIf { it in liveWindows })
                val noticeWindow = rememberUpdatedState(activeWindow.takeIf { it in liveWindows })
                val latestTradeDialogs = rememberUpdatedState(tradeDialogs)
                val mainFocused = LocalWindowInfo.current.isWindowFocused
                LaunchedEffect(mainFocused) {
                    if (mainFocused) {
                        activeWindow = null
                        if (!dialogsOpen && chartWindowsShown) activateChart(workspaceSelected[selectedWorkspace] ?: selectedWorkspace)
                    }
                }
                val windowOverlay: @Composable (String) -> Unit = { window ->
                    val focused = LocalWindowInfo.current.isWindowFocused
                    LaunchedEffect(focused) { if (focused) activeWindow = window }
                    DisposableEffect(window) {
                        liveWindows += window
                        onDispose { liveWindows -= window; if (activeWindow == window) activeWindow = null }
                    }
                    Box(Modifier.fillMaxSize()) {
                        if (noticeWindow.value == window) notices(12.dp, Dp.Unspecified, true)
                        if (dialogWindow.value == window) latestTradeDialogs.value()
                    }
                }
                // Overview, positions and orders, and analytics of the trading child: a tab on phones, a dialog on the desktop.
                val accountHub: @Composable (Modifier) -> Unit = { hubModifier ->
                    val details: @Composable ColumnScope.() -> Unit = {
                        when (accountTab) {
                            0 -> AccountOverviewPage(plugin, session.account, account, analyticsTrades, market, { if (!busy) accountTab = 1 },
                                Modifier.weight(1f).fillMaxWidth(), busy)
                            1 -> Column(Modifier.weight(1f).fillMaxWidth()) {
                                if (!phoneLandscape) PageTopBar("持仓与订单", accountName, actions = { barStatus() })
                                // The same buttons as a position's own "平仓" below, for the whole child or every child.
                                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val closeColors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                    OutlinedButton(
                                        onClick = { if (!accountOperationPending()) flattenReview = FlattenReview(false, listOf(FlattenTarget(plugin, session.account))) },
                                        modifier = Modifier.weight(1f).testTag("flatten-selected-account"),
                                        enabled = !busy && !session.account.readOnly && (account.positions.isNotEmpty() || account.orders.isNotEmpty()),
                                        colors = closeColors,
                                    ) { Text("平仓此子账户") }
                                    OutlinedButton(
                                        onClick = {
                                            if (accountOperationPending()) return@OutlinedButton
                                            // View-only accounts and logins that cannot trade now are listed as skipped, not as targets.
                                            val (targets, skipped) = bulkFlattenTargets(registry.plugins)
                                            if (targets.isNotEmpty() || skipped.isNotEmpty()) flattenReview = FlattenReview(true, targets, skipped)
                                        },
                                        modifier = Modifier.weight(1f).testTag("flatten-all-accounts"),
                                        enabled = !busy, colors = closeColors,
                                    ) { Text("平仓全部子账户") }
                                }
                                TradeTerminal(plugin, account, market, selectedPositionId, compact,
                                    onSelectPosition = { p -> focusedExecution = null; showContract(p.symbol); selectedPositionId = p.id; focusedTrade = null; mobileTab = 1; showOverview = false },
                                    onSelectTrade = { t -> focusedExecution = null; showContract(t.symbol); focusedTrade = t; mobileTab = 1; showOverview = false },
                                    onClose = { reviewTrade(Confirmation.Close(it)) }, onProtect = { editProtection(it) },
                                    onCancel = { reviewTrade(Confirmation.Cancel(it)) }, onEditOrder = { editPending(it) }, busy = busy,
                                    modifier = Modifier.weight(1f).fillMaxWidth(), onProtectOrder = { editPendingProtection(it) })
                            }
                            else -> key(plugin, accountId) {
                                AccountAnalyticsPage(session.account, analyticsTrades, Modifier.weight(1f).fillMaxWidth(),
                                    name = accountName, cachedSinceMs = cachedTrades.minOfOrNull { it.closedAtMs })
                            }
                        }
                    }
                    if (phoneLandscape) {
                        WideAccount(plugin,session.account,account,market,accountName,loginName,analyticsTrades,accountTab,
                            { accountTab = it },hubModifier,
                            picker = { close -> BrokerAccountChooser(registry,plugin,accountId,
                                { if (!accountOperationPending()) { close(); chooseBroker(it) } },
                                { if (!accountOperationPending()) { close(); chooseAccount(it) } }) },
                            sync = syncAction?.takeUnless { busy },
                            openPosition = { p -> if (!accountOperationPending()) {
                                focusedExecution = null; showContract(p.symbol); selectedPositionId = p.id
                                focusedTrade = null; selectTab(1)
                            } },
                            riskNotice = { LiveAccountRiskNotice(runtime.accountRisk, plugin, session, Modifier.padding(horizontal = 12.dp)) },
                            other = details)
                    } else {
                    Column(hubModifier.background(colors.Shell).testTag("account-hub")) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("总览", "交易", "分析").forEachIndexed { index, label ->
                                FilterChip(accountTab == index, { accountTab = index }, label = { Text(label) },
                                    modifier = Modifier.testTag("account-tab-$index"))
                            }
                        }
                        LiveAccountRiskNotice(runtime.accountRisk, plugin, session, Modifier.padding(horizontal = 12.dp))
                        details()
                    }
                    }
                }
                val titleBarSlot = LocalDesktopTitleBarSlot.current
                val tabs = if (chartWindowsShown) workspaceOrder
                    .filterNot { it in detachedWorkspaces }.map { id ->
                        val tabChart = chartSlot(workspaceSelected[id] ?: id)
                        val tabSymbol = tabChart?.symbol ?: "图表"
                        val tabInstrument = catalog.instruments.firstOrNull { it.symbol == tabSymbol }
                        if (id in flowWorkspaces && flowAvailable) WorkspaceTabData(id, tabSymbol, "", "", 0, orderFlow = true)
                        else workspaceTabData(id, tabSymbol, tabInstrument, tabInstrument?.priceSymbol?.let { market.quotes[it] }, market.connected)
                    } else emptyList()
                val replaySymbol = replayTab?.takeUnless { it.detached }?.symbol
                val chartTabs = if (tabs.isEmpty() && (copyDock?.inTab == true || replayTab != null || communityOpen || flowTab != null))
                    listOf(workspaceTabData(primaryWorkspace, instrument.symbol, instrument, quote, market.connected)) else tabs
                val tradingTabs = if (flowTab == null) chartTabs else chartTabs + flowTabs.filterNot { it.detached }.map {
                    WorkspaceTabData(it.id, it.instrument.symbol, "", "", 0)
                }
                val titleTabsData = if (copyDock?.inTab == true)
                    tradingTabs + WorkspaceTabData(COPY_TAB, "", "", "", copyDock.status) else tradingTabs
                val currentTab = when {
                    copyVisible -> COPY_TAB
                    showCommunity -> COMMUNITY_TAB
                    replayActive -> REPLAY_TAB
                    flowVisible -> flowTab.id
                    else -> primaryWorkspace
                }
                fun selectTitleTab(id: String) {
                    if (accountOperationPending()) return
                    if (id == COPY_TAB) {
                        orderFlowTab?.lineGesture?.cancelDrag()
                        paneFlows[workspaceSelected[primaryWorkspace] ?: primaryWorkspace]?.lineGesture?.cancelDrag()
                        focusManager.clearFocus(force = true)
                        showCommunity = false
                        replayTab?.takeUnless { it.detached }?.active = false
                        orderFlowTab?.focused = false
                        chartFullscreen = false
                        fullscreenTicket = false
                        alertDockOpen = false
                        workspaceHelp.close()
                        copyDock?.open()
                        return
                    }
                    if (copyVisible) focusManager.clearFocus(force = true)
                    copyDock?.hide()
                    if (id.isFlowTab()) { openOrderFlow(id); return }
                    orderFlowTab?.focused = false
                    if (showOrderFlow) focusManager.clearFocus(force = true)
                    showOrderFlow = false
                    if (showCommunity != (id == COMMUNITY_TAB)) focusManager.clearFocus(force = true)
                    showCommunity = id == COMMUNITY_TAB
                    if (showCommunity) {
                        replayTab?.takeUnless { it.detached }?.active = false
                        return
                    }
                    if (replayActive != (id == REPLAY_TAB)) focusManager.clearFocus(force = true)
                    replayTab?.takeUnless { it.detached }?.active = id == REPLAY_TAB
                    if (id != REPLAY_TAB && chartWindowsShown) selectWorkspace(id)
                }
                fun detachTitleTab(id: String) {
                    if (id == COPY_TAB) {
                        if (!canDetachWorkspaces || !chartWindowsShown || copyDock?.inTab != true || accountOperationPending()) return
                        if (copyVisible) focusManager.clearFocus(force = true)
                        copyDock.detach()
                        return
                    }
                    if (id.isFlowTab()) {
                        if (!canDetachWorkspaces || !chartWindowsShown || accountOperationPending()) return
                        val index = flowTabs.indexOfFirst { it.id == id && !it.detached }
                        if (index < 0) return
                        val tab = flowTabs[index]
                        focusManager.clearFocus(force = true)
                        tab.lineGesture?.cancelDrag()
                        tab.focused = false
                        tab.detached = true
                        if (orderFlowTab === tab) selectFlowNeighbor(index)
                        return
                    }
                    if (id == REPLAY_TAB) {
                        focusManager.clearFocus(force = true)
                        replayTab?.moveToWindow(true)
                    } else detachWorkspace(id)
                }
                fun closeTitleTab(id: String) {
                    if (id.isFlowTab()) { closeFlowTab(id); return }
                    when (id) {
                        COPY_TAB -> {
                            if (copyVisible) focusManager.clearFocus(force = true)
                            copyDock?.close()
                        }
                        COMMUNITY_TAB -> { showCommunity = false; communityOpen = false }
                        REPLAY_TAB -> replayTab?.requestClose()
                        else -> closeChart(id)
                    }
                }
                fun addTitleTab() {
                    if (accountOperationPending()) return
                    if (copyVisible || replayActive || showCommunity || showOrderFlow) focusManager.clearFocus(force = true)
                    copyDock?.hide()
                    showOrderFlow = false
                    showCommunity = false
                    replayTab?.takeUnless { it.detached }?.active = false
                    openChart()
                }
                val chartHost = LocalPanelWindowHost.current
                // This window belongs to the terminal, not to the currently visible chart or layout.
                if (copyDock?.detached == true) {
                    if (chartHost == null) LaunchedEffect(copyDock) { copyDock.dock(); copyDock.open() }
                    else DetachedCopyWindow(copyDock, chartHost, runtime.desktopLayout, scope) {
                        if (copyDock.detached) {
                            copyDock.dock()
                            // A pending order review keeps focus. Copy returns as a background tab in that case.
                            selectTitleTab(COPY_TAB)
                        }
                    }
                }
                // Preview/offline hosts can still create clean, copied or template tabs.
                val offlineTabs = remember { CommunityActions({}, {}).apply { socialOnly = true } }
                val launchActions = communityTabs ?: (LocalCommunity.current ?: offlineTabs).takeIf { tabletWorkspaces || (nativeDesktop && flowAvailable) }
                val launcher = if (!desktop || launchActions == null) null else {
                    val local by runtime.chartTemplates.templates.collectAsState()
                    val latestLocal by rememberUpdatedState(local)
                    val canCreate by rememberUpdatedState(!chartOpening && !cloudOpening && chartOrder.size < ChartPreferences.MAX_EXTRA_CHARTS)
                    fun createWorkspace(copy: Boolean = false, template: ChartTemplate? = null, orderFlow: Boolean = false) {
                        if (!accountOperationPending() && canCreate) {
                            if (copyVisible || replayActive || showCommunity || showOrderFlow) focusManager.clearFocus(force = true)
                            copyDock?.hide()
                            showOrderFlow = false
                            showCommunity = false
                            replayTab?.takeUnless { it.detached }?.active = false
                            openChart(duplicate = if (copy) primaryWorkspace else null, blank = !copy && template == null,
                                template = template, orderFlow = orderFlow)
                        }
                    }
                    val createLocal by rememberUpdatedState<(Boolean, ChartTemplate?) -> Unit>({ copy, template ->
                        createWorkspace(copy, template)
                    })
                    val focusExisting by rememberUpdatedState<(String) -> Boolean>({ id ->
                        when {
                            accountOperationPending() || chartOpening || cloudOpening || id !in workspaceOrder -> false
                            id in detachedWorkspaces -> chartHost?.focusChart(chartWindowKey(id)) == true
                            !chartWindowsShown -> false
                            else -> { selectTitleTab(id); true }
                        }
                    })
                    DisposableEffect(launchActions) {
                        val focus: (String) -> Boolean = { focusExisting(it) }
                        launchActions.focusTab = focus
                        onDispose { if (launchActions.focusTab === focus) launchActions.focusTab = null }
                    }
                    val openCloud by rememberUpdatedState<(LayoutEntry) -> Unit>(open@{ item ->
                        if (accountOperationPending() || cloudOpening || chartOpening) return@open
                        val existing = workspaceOrder.firstOrNull { launchActions.names[it] == item.title }
                        if (existing != null) {
                            if (!focusExisting(existing) && notice?.persistent != true && unreadFailures.isEmpty())
                                showNotice("此布局已打开，请先完成当前操作再切换")
                            return@open
                        }
                        if (!canCreate || notice?.persistent == true || unreadFailures.isNotEmpty()) return@open
                        if (replayTab != null) {
                            showNotice("请先结束回放，再打开新的云布局")
                            return@open
                        }
                        val from = selectedWorkspace
                        if (layoutTarget() != from) {
                            showNotice("请先完成当前操作并回到主图表")
                            return@open
                        }
                        val next = generateSequence(1) { it + 1 }.map { "c$it" }.first { it !in chartOrder }
                        val catalog = launchActions.catalog ?: return@open
                        val saver = runtime.desktopWorkspaceSaver
                        cloudOpening = true
                        scope.launch {
                            try {
                                val install = catalog.prepare(from,next,item)
                                if (saver === runtime.desktopWorkspaceSaver && layoutTarget() == from && selectedWorkspace == from &&
                                    next !in chartOrder && replayTab == null && !accountOperationPending()) install()
                                else if (notice?.persistent != true && unreadFailures.isEmpty()) showNotice("标签页或交易状态已变化，未加载云布局")
                            } catch (cancel: CancellationException) { throw cancel }
                              catch (_: Exception) {
                                if (notice?.persistent != true && unreadFailures.isEmpty()) showNotice("云布局未打开，请检查登录和布局版本后重试")
                            } finally { cloudOpening = false }
                        }
                    })
                    val newFlow by rememberUpdatedState<() -> Unit>({
                        if (nativeDesktop && chartWindowsShown) createWorkspace(orderFlow = true)
                        else if (!chartOpening && !cloudOpening) openOrderFlow(create = true)
                    })
                    remember(launchActions, plugin, flowAvailable) {
                        WorkspaceLauncher(launchActions, { createLocal(false,null) }, { createLocal(true,null) },
                            { openCloud(it) }, { latestLocal }, { createLocal(false,it) }, { canCreate }, current = { workspaceOf(activeChart) },
                            openOrderFlow = if (flowAvailable) ({ newFlow() }) else null)
                    }
                }
                val allowPlus = desktop && !chartOpening && !cloudOpening &&
                    (chartOrder.size < ChartPreferences.MAX_EXTRA_CHARTS || launcher != null)
                val showDesktopTitle = nativeDesktop && (desktop || copyDock?.inTab == true || replayTab != null || flowTab != null)
                // The native title row is a sibling composition. Publish its data and the current
                // workspace actions separately so live quotes cannot leave stale event handlers.
                val titleOwner = remember(titleBarSlot, plugin) { Any() }
                SideEffect {
                    if (titleBarSlot != null && showDesktopTitle) {
                        val titleTabs = DesktopTitleTabs(titleTabsData, currentTab, canDetachWorkspaces && chartWindowsShown, tabletWorkspaces,
                            allowPlus, guideAnchors.takeIf { trackGuideAnchors }, replaySymbol, launcher, communityOpen)
                        titleBarSlot.publish(titleOwner, titleTabs,
                            ::selectTitleTab, ::detachTitleTab, ::closeTitleTab, ::reorderWorkspaces, ::addTitleTab)
                    } else titleBarSlot?.clear(titleOwner)
                }
                val titleContent: @Composable () -> Unit = {
                    WorkspaceTabStrip(titleTabsData, currentTab, ::selectTitleTab, ::detachTitleTab, ::closeTitleTab, ::reorderWorkspaces,
                        Modifier.fillMaxWidth(), canDetach = canDetachWorkspaces && chartWindowsShown, touchSized = tabletWorkspaces,
                        onAdd = ::addTitleTab, canAdd = allowPlus, launcher = launcher,
                        titleBarStyle = tabletWorkspaces, replaySymbol = replaySymbol, communityOpen = communityOpen)
                }
                DisposableEffect(titleBarSlot, nativeDesktop, desktop, titleOwner) {
                    onDispose { titleBarSlot?.clear(titleOwner) }
                }
                val accountPicker: @Composable (String?, String, Modifier, Boolean) -> Unit = { workspace, child, m, enabled ->
                    DesktopAccountPicker(registry, plugin, child, runtime.accountAliases, m, enabled, workspace == null,
                        onSelect = { target, id ->
                            if (workspace == null) chooseDesktopAccount(target, id)
                            else if (target === plugin) chooseDetachedAccount(workspace, id)
                        },
                        onConnect = { if (!accountOperationPending()) showConnection = true },
                        onRithmic = connectRithmic, onHyperprop = { showHyperpropConnection = true })
                }
                val desktopControls: @Composable (String?, Boolean, Boolean) -> Unit = { workspace, showFlatten, showAccounts ->
                    val selectedId = when {
                        workspace == null -> mainAccountId
                        workspace in unresolvedDetachedAccounts -> ""
                        else -> detachedAccounts[workspace] ?: mainAccountId
                    }
                    val selected = catalog.accounts.firstOrNull { it.id == selectedId }
                    val targetSession = remember(plugin, selected?.id) {
                        selected?.let { runtime.accountRisk.guard(plugin, plugin.openSession(it.id)) }
                    }
                    val targetSnapshot = if (targetSession == null) null else {
                        val value by key(targetSession) { targetSession.state.collectAsState() }
                        value
                    }
                    fun selectionStillCurrent(): Boolean {
                        if (workspace != null && workspace in unresolvedDetachedAccounts) return false
                        val currentBroker = plugins.firstOrNull { it.descriptor.id == brokerId } ?: plugins.firstOrNull()
                        val current = if (workspace == null) chosenAccountId.takeIf { id -> catalog.accounts.any { it.id == id } }
                            ?: catalog.accounts.first().id else detachedAccounts[workspace] ?: mainAccountId
                        return currentBroker === plugin && current == selectedId && catalog.accounts.any { it.id == selectedId }
                    }
                    val accountActionsReady = !accountOperationPending()
                    val flattenButtons: @Composable () -> Unit = {
                        // Keep destructive actions distinct from the account selector; both still open their original confirmations.
                        Row(Modifier.testTag(if (tablet) "tablet-flatten-actions" else "desktop-flatten-actions"), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (tablet) 8.dp else 6.dp)) {
                            val actionColors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (tablet) MaterialTheme.colorScheme.surfaceContainerHigh else colors.Surface,
                                contentColor = MaterialTheme.colorScheme.error,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .6f))
                            val shape = RoundedCornerShape(if (tablet) 7.dp else 6.dp)
                            val allColors = if (tablet) actionColors else ButtonDefaults.outlinedButtonColors(
                                containerColor = colors.Loss.copy(alpha = .09f), contentColor = colors.Loss)
                            val buttonHeight = chartToolHeight()
                            val outline = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            OutlinedButton(onClick = {
                                if (!accountOperationPending() &&
                                    targetSession != null && selectionStillCurrent())
                                    flattenReview = FlattenReview(false, listOf(FlattenTarget(plugin, targetSession.account)))
                            },
                                modifier = (if (tablet) Modifier.widthIn(min = 100.dp, max = 144.dp) else Modifier).height(buttonHeight).testTag("flatten-selected-account"),
                                enabled = accountActionsReady && targetSession != null && !targetSession.account.readOnly &&
                                    (targetSnapshot?.positions?.isNotEmpty() == true || targetSnapshot?.orders?.isNotEmpty() == true),
                                shape = shape, border = outline, colors = actionColors, contentPadding = PaddingValues(horizontal = 10.dp)) {
                                Text(if (tablet) "平仓此子账户" else reviewText("平仓当前账户", "Flatten current"), maxLines = 1)
                            }
                            OutlinedButton(onClick = {
                                if (!accountOperationPending() && selectionStillCurrent()) {
                                    val (targets, skipped) = bulkFlattenTargets(registry.plugins)
                                    if (targets.isNotEmpty() || skipped.isNotEmpty()) flattenReview = FlattenReview(true, targets, skipped)
                                }
                            }, modifier = (if (tablet) Modifier.widthIn(min = 100.dp, max = 144.dp) else Modifier).height(buttonHeight).testTag("flatten-all-accounts"), enabled = accountActionsReady && targetSession != null,
                                shape = shape, border = outline, colors = allColors, contentPadding = PaddingValues(horizontal = 10.dp)) {
                                if (!tablet) {
                                    Icon(SettingsGlyph.group, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                }
                                Text("平仓全部账户", maxLines = 1)
                            }
                        }
                    }
                    val accountSelectors: @Composable () -> Unit = {
                        accountPicker(workspace, selectedId, Modifier.testTag("desktop-trade-accounts"), accountActionsReady)
                    }
                    if (nativeDesktop && showFlatten && showAccounts) {
                        DesktopAccountPair(flattenButtons, accountSelectors)
                    } else Row(verticalAlignment = Alignment.CenterVertically) {
                        if (showFlatten) flattenButtons()
                        if (showFlatten && showAccounts) {
                            if (tablet) Spacer(Modifier.width(32.dp))
                            else VerticalDivider(Modifier.padding(horizontal = 16.dp).height(22.dp), color = colors.Border)
                        }
                        if (showAccounts) accountSelectors()
                    }
                }
                val socialApi = LocalCommunity.current
                val socialWindow: @Composable (Modifier) -> Unit = { modifier ->
                    if (socialApi?.pine != null) CommunityWorkspace(socialApi, runtime, plugin, accountId, modifier,
                        tab = communityTab, bridge = communityBridge, watch = watchInstruments.map { it.symbol },
                        openChart = { card ->
                            val match = catalog.instruments.firstOrNull { it.symbol == card.symbol }
                                ?: catalog.instruments.singleOrNull { it.executionSymbol == card.symbol }
                            val frame = runCatching { Timeframe.ofSeconds(card.seconds) }.getOrNull()
                            if (match == null || frame == null || accountOperationPending()) false else {
                                chooseSymbol(match.symbol)
                                selectTimeframe(activeChart, frame)
                                communityBridge.locate = card.copy(symbol = match.symbol)
                                showCommunity = false
                                true
                            }
                        }, close = { showCommunity=false }, openLibrary = { title ->
                            showCommunity=false
                            showSettings=false
                            if (phoneScreen) selectTab(1)
                            indicatorChartId = workingChart
                            editingIndicator = null
                            initialPineAnchors = emptyList()
                            communityQuery = title
                            showIndicators = true
                        })
                }
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = showCommunity && !keyboardOpen, onBackCompleted = { showCommunity=false })
                NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
                    isBackEnabled = tablet && !keyboardOpen && !showCommunity && !showSettings && !showOverview &&
                        !fullscreenTicket && !replayActive && (alertEntry?.fromBell == true ||
                        (!dialogsOpen && !chartFullscreen && (alertDockOpen || (tabletSlot?.drawer == true && tabletSlot.pane != null)))),
                    onBackCompleted = {
                        when {
                            alertEntry?.fromBell == true -> alertEntry = null
                            alertDockOpen -> alertDockOpen = false
                            else -> tabletSlot?.dismiss()
                        }
                    })
                TradingWorkspaceFrame(
                    desktop = desktop,
                    tabletFont = display.fontSize.takeIf { tablet },
                    tabletPresentation = if (tablet) TabletPresentation(portraitTablet, floatingMode) else null,
                    guideAnchors = guideAnchors.takeIf { trackGuideAnchors },
                    railAtEnd = phoneLandscape && !landscapeLeft,
                    navigationRail = {
                        if (immersive && !cleanLandscape && !focusedPlot && !orderActive) {
                            val drawings = runtime.drawingsForChart(workingChart)
                            LandscapeChartRail(
                                layout = { phonePicker?.invoke() }, onBack = { selectTab(0) }, onReturn = { selectTab(previousPhonePage) },
                                left = landscapeLeft, onHand = changeHand,
                                onClean = { cleanLandscape = true },
                                onIndicators = {
                                    indicatorChartId = workingChart
                                    editingIndicator = null
                                    initialPineAnchors = emptyList()
                                    showIndicators = true
                                },
                                drawing = drawings.toolbarOpen, onDraw = { drawings.toolbarOpen = !drawings.toolbarOpen },
                                onAlerts = { openAlertsFor(workingChart, instrument, timeframe) },
                                onPositions = { accountTab = 1; selectTab(4) },
                                onOrder = {
                                    draft = OrderDraft(quantity = if (instrument.quantityDecimals == 0) "1" else "0.10")
                                    openOrderEditor()
                                },
                                onAccount = { accountTab = 0; selectTab(4) }, onSettings = { selectTab(3) },
                                accounts = {
                                    AccountContextBar(registry, plugin, accountId, ::chooseBroker, ::chooseAccount,
                                        Modifier.fillMaxWidth(), enabled = !busy, dense = true, aliases = runtime.accountAliases,
                                        phone = true, onRename = { renaming = it })
                                },
                                tools = {
                                    val layers = layersFor(workingChart)
                                    ChartStyleMenu(chartPreferences.styleForChart(workingChart), framed = false) { style ->
                                        scope.launch { runtime.chartPreferences.setChartStyleFor(workingChart, style) }
                                    }
                                    com.unitrading.chart.LayerMenu(layers.toggles(drawings), compact = true)
                                    LocalCommunity.current?.takeIf { it.mobile }?.let { PhoneCommunityLayoutButton(it, primaryWorkspace) }
                                    chartToolbarEnd(workingChart.takeIf { rangeTicksFor(it) != null }, false)
                                })
                        } else if (phoneLandscape && !immersive) WideNavigation(mobileTab, selectTab, landscapeLeft, changeHand)
                        else if (!immersive && rail) MobileNavigationRail(mobileTab, selectTab, dense = denseLandscape)
                    },
                    footer = {
                        if (showBottomNavigation && !flowVisible && !copyVisible) MobileNavigation(mobileTab, selectTab)
                        else if (!copyVisible && (desktop || tablet && flowVisible) && !chartFullscreen && !flowFocus) {
                            MainFundsBar(runtime.desktopLayout, tablet = tablet) {
                                val strip = when {
                                    flowVisible || (workspaceSelected[primaryWorkspace] ?: primaryWorkspace) in paneFlows ->
                                        Modifier.testTag("flow-account-bar")
                                    tablet -> Modifier.testTag("tablet-account-bar")
                                    else -> Modifier
                                }
                                AccountStrip(mainAccount, strip,
                                    compact = tablet, note = if (localDemo) "${if (paused) "模拟已暂停" else "模拟行情 ×15"} · 报价 ${clockLabel(market.simulatedTimeMs, true)} UTC · 无真实资金"
                                    else remoteAccountNote, connected = statusMarket.connected, apiUsage = (plugin as? TradovateBroker)?.apiUsage,
                                    rithmicUsage = (plugin as? RithmicBroker)?.apiUsage, realizedOnly = plugin is HyperpropChartBroker,
                                    environment = environment, currency = mainSession.account.currency)
                            }
                        }
                    },
                    header = {
                    // Other desktop systems keep their native title bar; the Windows frame supplies its own title slot.
                    if (showDesktopTitle && titleBarSlot == null) {
                        Row(Modifier.fillMaxWidth().height(40.dp).background(colors.Surface)
                            .testTag("desktop-title-toolbar").padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AppLogo(22.dp)
                            Text("UniTrading", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Box(Modifier.weight(1f).fillMaxHeight()) { titleContent() }
                        }
                        DividerLine()
                    }
                    },
                    replayActive = replayActive || (nativeDesktop && showCommunity),
                    replayContent = {
                        if (nativeDesktop && showCommunity) socialWindow(Modifier.fillMaxSize())
                        replayTab?.let { tab ->
                            WorkspacePage(tab.active && !tab.detached) {
                                replayView(tab.ready, tab.input, tab.feed, tab.guide, tab) {
                                    replayTab = null
                                    tab.exitApplication?.invoke()
                                }
                            }
                        }
                    },
                    toolbar = {
                    if (tabletWorkspaces && !chartFullscreen && !flowFocus && (desktop || chartFirst || flowTab != null)) {
                        Row(Modifier.fillMaxWidth().height(44.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .testTag("tablet-workspace-header").padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AppLogo(22.dp)
                            Text("UniTrading", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Box(Modifier.weight(1f).fillMaxHeight()) { titleContent() }
                            TabletAccountMenu(registry, plugin, mainAccountId, runtime.accountAliases,
                                enabled = !accountOperationPending(), onBroker = ::chooseBroker, onAccount = ::chooseAccount,
                                onRename = { renaming = it })
                        }
                    }
                    if (unifiedChartBar && !copyVisible) {
                        val toolbarStatus: @Composable () -> Unit = {
                            if (!desktopStyle) AccountContextBar(registry, plugin, accountId, ::chooseBroker, ::chooseAccount,
                                Modifier.width(accountPickerWidth), enabled = !busy,
                                aliases = runtime.accountAliases, onRename = { renaming = it })
                            if (desktop) {
                                if (!desktopStyle) ActionIcon(AppIcons.AccountCircle, "账户总览", "toggle-account-overview") { showOverview = true }
                                if (!localDemo) ConnectionStatusControl(statusMarket, compact = true, busy, syncAction, tradingWarning)
                                if (localDemo) ActionIcon(if (paused) AppIcons.PlayArrow else AppIcons.Pause,
                                    if (paused) "继续行情" else "暂停行情", "toggle-demo-feed") { runtime.paused.value = !paused }
                                if (!desktopStyle) {
                                    ActionIcon(WorkspaceIcons.resetLayout, "重置布局", "reset-desktop-layout") {
                                        closeOrderFlow(reset = true); runtime.desktopLayout.reset(); scope.launch { runtime.desktopLayout.save() }
                                    }
                                    ActionIcon(AppIcons.Settings, "设置", "open-settings") { openChartSettings(workingChart) }
                                    LocalCommunity.current?.let { ActionIcon(SettingsGlyph.group, "社区", "open-community", onClick = { if(it.pine!=null)showSocialTab(true) else it.account() }) }
                                }
                                if (!wide && !tablet) Button({
                                    showDraft = true
                                    if (desktopStyle) openChartOrderEditor(activeChart)
                                    else if (!orderDetached()) showOrder = true
                                    else { runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true); scope.launch { runtime.desktopLayout.save() } }
                                }, Modifier.testTag("open-order"), colors = brandButtonColors()) { Text("下单") }
                            } else if (!localDemo) ConnectionStatusControl(statusMarket, compact = true, busy, syncAction, tradingWarning)
                        }
                        Column(Modifier.fillMaxWidth().background(colors.Surface).testTag("app-toolbar")) {
                            if (nativeDesktop) DesktopChartHeader(flowVisible, chart = { area ->
                                if (flowVisible) orderFlowToolbar(flowTab, area)
                                else sharedChartBar(primaryWorkspace, area, true)
                            }, accounts = {
                                if (desktop) desktopControls(null, true, true)
                                toolbarStatus()
                            }) else Row(Modifier.fillMaxWidth().heightIn(min = if (tablet || flowVisible) 44.dp else 56.dp).padding(start = 6.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (desktop && !desktopStyle && !tabletWorkspaces) AppLogo(22.dp)
                                if (tablet && !chartFullscreen && !flowFocus) {
                                    ActionIcon(com.unitrading.chart.drawing.DrawingIcons.of(com.unitrading.chart.drawing.DrawingTool.TREND_LINE),
                                        "画图工具", "chart-drawing-tools", Modifier.size(44.dp).guideAnchor(GuideTarget.DRAWING_TOGGLE),
                                        tint = if (tabletTools) colors.Accent else colors.Muted) { tabletTools = !tabletTools }
                                }
                                if (flowVisible) {
                                    orderFlowToolbar(flowTab, Modifier.weight(1f))
                                } else sharedChartBar(primaryWorkspace, Modifier.weight(1f), true)
                                if (desktopStyle && desktop && !(tablet && fullWindow)) {
                                    desktopControls(null, true, !tablet)
                                }
                                toolbarStatus()
                            }
                        }
                        DividerLine()
                    }
                    if (compact && !unifiedChartBar && !phoneLandscape) {
                        val showAccountBar = !(chartFirst && (orderOnChart || phoneScreen && phoneChartAccountsCollapsed)) && (!keyboardOpen || popupVisible)
                        val accountBarHeight by animateDpAsState(
                            if (showAccountBar) { if (denseLandscape) 41.dp else if (phoneScreen) 49.dp else 57.dp } else 0.dp, tween(180), label = "account-bar-height")
                        Box(Modifier.fillMaxWidth().height(accountBarHeight).clipToBounds()) {
                            if (accountBarHeight > 0.dp) Column(Modifier.fillMaxWidth()) {
                                Row(Modifier.fillMaxWidth().background(colors.Surface).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (nativeDesktop) accountPicker(null, mainAccountId, Modifier.weight(1f, fill = false), !accountOperationPending() && showAccountBar)
                                    else AccountContextBar(registry, plugin, accountId, ::chooseBroker, ::chooseAccount,
                                        Modifier.weight(1f), enabled = !busy && showAccountBar, dense = denseLandscape, aliases = runtime.accountAliases, phone = phoneScreen,
                                        onRename = { renaming = it })
                                    if (phoneScreen && chartFirst) ActionIcon(AppIcons.ExpandLess, "收起账户栏", "collapse-chart-accounts",
                                        modifier = Modifier.size(40.dp), iconSize = 20.dp) { phoneChartAccountsCollapsed = true }
                                }
                                DividerLine()
                            }
                        }
                    }
                    },
                    desktopContent = {
                        @Composable fun workspaceAccount(workspace: String): Pair<AccountSession?, AccountSnapshot?> {
                            val id = if (workspace in unresolvedDetachedAccounts) "" else detachedAccounts[workspace] ?: mainAccountId
                            val target = remember(plugin, id, session, mainSession, catalog.accounts) {
                                if (catalog.accounts.none { it.id == id }) null
                                else if (id == accountId) session
                                else if (id == mainAccountId) mainSession
                                else runtime.accountRisk.guard(plugin, plugin.openSession(id))
                            }
                            val snapshot = if (target == null) null else {
                                val current by key(target) { target.state.collectAsState() }
                                current
                            }
                            return target to snapshot
                        }
                        fun readyForWorkspace(target: String): Boolean {
                            if (target.isFlowTab()) return activeFlowTicket?.id == target && flowContextCurrent() && accountContextCurrent()
                            if (activeFlowTicket != null || tradingFlow() != null) return false
                            return activeChart == target && restoring == null && chosenSymbol == symbol && accountContextCurrent()
                        }
                        // Opening a saved dock at startup is passive. Only an explicit click on
                        // the order rail may request a preview after switching workspaces.
                        var ticketTarget by remember(plugin) { mutableStateOf<String?>(null) }
                        fun revealTicket(target: String) {
                            if ((!nativeDesktop && !target.isFlowTab()) || accountOperationPending()) return
                            if (readyForWorkspace(target)) showDraft = true
                            else if (!target.isFlowTab()) {
                                activateChart(target)
                                ticketTarget = target
                            }
                        }
                        LaunchedEffect(ticketTarget, activeChart, orderSession, restoring) {
                            val target = ticketTarget ?: return@LaunchedEffect
                            if (activeChart == target && restoring != null) return@LaunchedEffect
                            if (readyForWorkspace(target)) showDraft = true
                            ticketTarget = null
                        }
                        fun workInWorkspace(target: String, action: () -> Unit) {
                            if (accountOperationPending()) { showNotice("请先完成当前交易操作", attention = true); return }
                            if (!readyForWorkspace(target)) {
                                activateChart(target)
                                showNotice("正在切换窗口，请检查账户与合约后重试", attention = true)
                                return
                            }
                            activeWindow = workspaceOf(target).takeIf { it in detachedWorkspaces || it in flowChildren }?.let(::chartWindowKey)
                            action()
                        }
                        // Slots can be composed in a separate native window. Keep their callbacks tied to the
                        // current account and draft even when Compose reuses a lambda after switching windows.
                        val submitWorkspaceOrder = rememberUpdatedState<(String) -> Unit> { target ->
                            workInWorkspace(target) {
                                request?.let { reviewTrade(Confirmation.Place(it, ticket = ticketReview)) }
                                    ?: showNotice("订单参数尚未准备好，请检查后重试", attention = true)
                            }
                        }
                        val selectWorkspacePosition = rememberUpdatedState<(String, Position) -> Unit> { target, p ->
                            workInWorkspace(target) { focusedExecution = null; showContract(p.symbol); selectedPositionId = p.id; focusedTrade = null }
                        }
                        val selectWorkspaceTrade = rememberUpdatedState<(String, ClosedTrade) -> Unit> { target, t ->
                            workInWorkspace(target) { focusedExecution = null; showContract(t.symbol); focusedTrade = t; selectedPositionId = null }
                        }
                        val locateWorkspaceRecord = rememberUpdatedState<(String, String, Execution?) -> Unit> { target, contract, fill ->
                            workInWorkspace(target) {
                                showContract(contract)
                                focusedExecution = fill
                                selectedPositionId = null
                                focusedTrade = null
                            }
                        }
                        val closeWorkspacePosition = rememberUpdatedState<(String, Position, Boolean) -> Unit> { target, p, bySize ->
                            workInWorkspace(target) {
                                if (nativeDesktop && plugin is com.unitrading.demo.DemoBroker && (bySize || !skipConfirmation)) {
                                    confirmation = Confirmation.Close(p, chooseDemoSize = true)
                                } else reviewTrade(Confirmation.Close(p))
                            }
                        }
                        val protectWorkspacePosition = rememberUpdatedState<(String, Position) -> Unit> { target, p ->
                            workInWorkspace(target) { editProtection(p) }
                        }
                        val cancelWorkspaceOrder = rememberUpdatedState<(String, PendingOrder) -> Unit> { target, o ->
                            workInWorkspace(target) { reviewTrade(Confirmation.Cancel(o)) }
                        }
                        val editWorkspaceOrder = rememberUpdatedState<(String, PendingOrder) -> Unit> { target, o ->
                            workInWorkspace(target) { editPending(o) }
                        }
                        val protectWorkspaceOrder = rememberUpdatedState<(String, PendingOrder) -> Unit> { target, o ->
                            workInWorkspace(target) { editPendingProtection(o) }
                        }
                        @Composable fun workspaceOrder(target: String, m: Modifier, minimize: () -> Unit, floating: Boolean = false) {
                            if (!readyForWorkspace(target)) {
                                Column(m.background(colors.Surface).padding(16.dp).testTag("inactive-workspace-order-$target"),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("下单 · ${chartSlot(target)?.symbol.orEmpty()}", style = MaterialTheme.typography.titleMedium)
                                    val wanted = detachedAccounts[workspaceOf(target)]
                                    Text(if (workspaceOf(target) in unresolvedDetachedAccounts || wanted != null && catalog.accounts.none { it.id == wanted }) "子账户不可用，请在此窗口重新选择子账户"
                                        else if (activeChart == target) "正在加载当前图表合约" else "切换到此窗口后显示对应合约的下单面板",
                                        color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                                    if (!target.isFlowTab() && activeChart != target) Button({ activateChart(target) }, Modifier.testTag("activate-workspace-order-$target")) { Text("激活此窗口") }
                                }
                            } else CompositionLocalProvider(
                                LocalTouchTicket provides tablet,
                                LocalTicketCopyLabel provides if (nativeDesktop && !tablet)
                                    LocalTicketRole.current(plugin.descriptor.id, session.account.id) else null,
                            ) {
                                if (desktopPreview) orderSession.BindDesktopForm(flatTicket)
                                val chartControl = if (desktopPreview && !savedBrackets.enabled && flatTicket && exitAllowed) {
                                    TicketChartControl(showTicketLines && chartDraft != null, chartDraft != null) {
                                        if (readyForWorkspace(target)) showDraft = it
                                    }
                                } else null
                                OrderTicket(ticketInstrument, ticketQuote, plugin.capabilities, draft, ::changeDraft, preview, busy,
                                    { if (exitAllowed) submitWorkspaceOrder.value(target)
                                      else showNotice("风控已禁止 $restricted 开仓", attention = true) },
                                    m.background(colors.Surface), environment = environment, capacity = capacity,
                                    onRefreshCapacity = refreshCapacity, skipConfirmation = skipConfirmation,
                                    onClose = minimize, closeLabel = "收起下单面板", closeTag = "desktop-order-minimize", brackets = brackets, bracketOrder = request,
                                    accountName = accountName, floating = floating || (desktopStyle && !savedBrackets.enabled), compactFloating = tablet,
                                    market = market, platformName = loginName, chartControl = chartControl, riskBlocked = !exitAllowed)
                            }
                        }
                        @Composable fun workspaceTerminal(target: String, m: Modifier) {
                            val (targetSession, targetSnapshot) = workspaceAccount(workspaceOf(target))
                            val targetAccount = targetSnapshot ?: AccountSnapshot("", 0, balanceKnown = false, equityKnown = false, marginKnown = false)
                            val targetTrades = when (targetSession?.account?.id) {
                                accountId -> analyticsTrades
                                mainAccountId -> mainAnalyticsTrades
                                else -> mergeAnalyticsTrades(cachedByAccount[targetSession?.account?.id].orEmpty(), targetAccount.trades)
                            }
                            if (desktopStyle) {
                                val chartSymbol = chartSlot(target)?.symbol
                                val contract = catalog.instruments.firstOrNull { it.symbol == chartSymbol }?.priceSymbol ?: chartSymbol
                                val callbacks = TerminalActions(
                                    select = { selectWorkspacePosition.value(target, it) },
                                    locate = { selectWorkspaceTrade.value(target, it) },
                                    review = if (reviewsEnabled && targetSession!=null) ({ trade, _ ->
                                        communityBridge.review(HistoryRequest(plugin, targetSession.account.id, trade, timeframe))
                                    }) else null,
                                    navigate = { name, fill -> locateWorkspaceRecord.value(target, name, fill) },
                                    close = { closeWorkspacePosition.value(target, it, false) },
                                    chooseDemoSize = if (nativeDesktop && plugin is com.unitrading.demo.DemoBroker && skipConfirmation)
                                        ({ p -> closeWorkspacePosition.value(target, p, true) }) else null,
                                    protect = { protectWorkspacePosition.value(target, it) },
                                    cancel = { cancelWorkspaceOrder.value(target, it) },
                                    edit = { editWorkspaceOrder.value(target, it) },
                                    bracket = { protectWorkspaceOrder.value(target, it) },
                                    details = if (plugin is HyperpropChartBroker) ({
                                        accountTab = 0
                                        if (desktop) showOverview = true else mobileTab = 4
                                    }) else null,
                                )
                                DesktopTradeTerminal(plugin, targetAccount, market, targetTrades, contract,
                                    selectedPositionId.takeIf { readyForWorkspace(target) },
                                    busy || targetSession == null || targetSession.account.readOnly || flattening,
                                    callbacks, m, tablet = tablet) {
                                    if (targetSession != null) LiveAccountRiskNotice(runtime.accountRisk, plugin, targetSession,
                                        Modifier.padding(horizontal = 12.dp))
                                }
                                return
                            }
                            Column(m.background(colors.Surface)) {
                                TradeTerminal(plugin, targetAccount, market, selectedPositionId.takeIf { readyForWorkspace(target) }, false,
                                    onSelectPosition = { p -> selectWorkspacePosition.value(target, p) },
                                    onSelectTrade = { t -> selectWorkspaceTrade.value(target, t) },
                                    onClose = { p -> closeWorkspacePosition.value(target, p, false) },
                                    onProtect = { p -> protectWorkspacePosition.value(target, p) },
                                    onCancel = { o -> cancelWorkspaceOrder.value(target, o) },
                                    onEditOrder = { o -> editWorkspaceOrder.value(target, o) }, busy = busy,
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                    onProtectOrder = { o -> protectWorkspaceOrder.value(target, o) },
                                    historyTrades = targetAccount.trades)
                            }
                        }
                        val mainWorkspace = primaryWorkspace
                        val mainTarget = if (flowVisible) flowTab.id else workspaceSelected[mainWorkspace] ?: mainWorkspace
                        val mainSlot = chartSlot(mainTarget)
                        val mainInstrument = catalog.instruments.firstOrNull { it.symbol == mainSlot?.symbol }
                        if (desktopStyle && chartFullscreen) {
                            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("fullscreen-chart-workspace")) {
                                chart(Modifier.fillMaxSize())
                                if (fullscreenTicket) FullscreenOrderOverlay(mainSlot?.symbol ?: symbol, { fullscreenTicket = false }, compact = tablet,
                                    integrated = desktopStyle && readyForWorkspace(mainTarget) && !savedBrackets.enabled) { m ->
                                    workspaceOrder(mainTarget, m, { fullscreenTicket = false }, floating = true)
                                }
                            }
                        } else DesktopWorkspace(runtime.desktopLayout, wide || contextOrderSidebar, Modifier.weight(1f).fillMaxWidth(),
                            onCopyOpen = { selectTitleTab(COPY_TAB) },
                            socialVisible = showCommunity && !nativeDesktop, showSocial = ::showSocialTab, socialView = socialWindow,
                            help = workspaceHelp.takeIf { desktopStyle },
                            contextOrderRequest = contextOrderRequest,
                            floatingOrder = fullscreenTicket,
                            onTicketOpened = { revealTicket(mainTarget) },
                            toggleFloatingOrder = if (floatingMode) ({
                                fullscreenTicket = !fullscreenTicket
                                if (fullscreenTicket && tablet) {
                                    if (mainTarget.isFlowTab()) revealTicket(mainTarget) else if (activeChart != mainTarget) activateChart(mainTarget) else showDraft = true
                                }
                            }) else null,
                            ticketOverlay = {
                                if (floatingMode && fullscreenTicket) {
                                    FullscreenOrderOverlay(mainSlot?.symbol ?: symbol, { fullscreenTicket = false }, compact = tablet,
                                        integrated = desktopStyle && readyForWorkspace(mainTarget) && !savedBrackets.enabled) { m ->
                                        workspaceOrder(mainTarget, m, { fullscreenTicket = false }, floating = true)
                                    }
                                }
                            },
                            tablet = tablet,
                            tabletSlot = tabletSlot,
                            onCompactOrderOpen = if (nativeDesktop && !floatingMode && !wide && !contextOrderSidebar) ({
                                contextOrderSidebar = true
                                contextOrderRequest++
                                showOrder = false
                                if (flowVisible) {
                                    flowTab.marketOpen = false
                                    flowTab.orderOpen = true
                                } else {
                                    runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
                                    runtime.desktopLayout.setOpen(DesktopPanel.ORDER, true)
                                    scope.launch { runtime.desktopLayout.save() }
                                }
                            }) else null,
                            market = { m, minimize -> MarketWatch(plugin, market, mainAccount, mainSlot?.symbol ?: symbol,
                                { value -> if (!dialogsOpen) {
                                    if (flowVisible) chooseFlowSymbol(flowTab, value) else {
                                        activateChart(mainTarget)
                                        chooseSymbol(value)
                                    }
                                    if (tabletSlot?.drawer == true) tabletSlot.dismiss()
                                } }, m, runtime.marketWatch, panel = true, onClose = minimize) },
                            chart = chart,
                            order = { m, minimize -> workspaceOrder(mainTarget, m, minimize) },
                            terminal = { m -> workspaceTerminal(mainTarget, m) },
                            terminalSummary = if (nativeDesktop) "" else "持仓 ${mainAccount.positions.size} · 挂单 ${terminalOrders(mainAccount).rows.size}",
                            orderFlow = if (flowAvailable) { { m -> flowTab?.let { workspaceOrderFlow(m, it) } } } else null,
                            orderFlowOpen = flowVisible, flowTab = flowTab,
                            paneFlowOpen = flowAvailable && !flowVisible && !showCommunity && !replayActive && mainTarget in paneFlows,
                            onOrderFlowOpenChange = {
                                if (!accountOperationPending()) when {
                                    copyVisible -> {
                                        copyDock.hide()
                                        if (!flowVisible && mainTarget !in paneFlows) togglePaneFlow(mainTarget)
                                    }
                                    flowVisible -> showOrderFlow = false
                                    showCommunity || replayActive -> openOrderFlow()
                                    else -> togglePaneFlow(mainTarget)
                                }
                            }, windowOverlay = windowOverlay,
                            analytics = if (desktopStyle) { { m, close ->
                                Column(m.background(colors.Shell)) {
                                    PanelHeader("交易分析", Modifier.background(colors.Surface), subtitle = aliases.account(plugin.descriptor.id, mainSession.account),
                                        actions = {
                                            HelpShortcut("10-08", "help-analysis", 36.dp, "查找平仓记录")
                                            ActionIcon(AppIcons.Close, "关闭分析", "close-desktop-analytics", onClick = close)
                                        })
                                    DividerLine()
                                    key(plugin, mainAccountId) {
                                        AccountAnalyticsPage(mainSession.account, mainAnalyticsTrades, Modifier.weight(1f).fillMaxWidth(),
                                            name = aliases.account(plugin.descriptor.id, mainSession.account), cachedSinceMs = mainCachedTrades.minOfOrNull { it.closedAtMs }, showHeading = false,
                                            ledgerAccount = LedgerAccount(plugin.descriptor, loginName, mainAccountId),
                                            snapshot = mainAccount, instruments = catalog.instruments,
                                            historyStore = runtime.analyticsCache.history,
                                            historyProvider = plugin as? com.unitrading.broker.AnalyticsHistoryProvider)
                                    }
                                }
                            } } else null,
                            onNewChartWindow = if (nativeDesktop || tabletWorkspaces) ({ addTitleTab() }) else null,
                            newChartWindowEnabled = !chartOpening && chartOrder.size < ChartPreferences.MAX_EXTRA_CHARTS,
                            onOpenAlerts = if (hasAlertRail(mainWorkspace)) ({
                                if (!alertDockOpen) tabletSlot?.dismiss()
                                alertDockOpen = !alertDockOpen
                            }) else null,
                            alertsOpen = alertDockOpen,
                            alerts = if (hasAlertRail(mainWorkspace)) { { modifier ->
                                val spec = mainInstrument ?: instrument
                                val alertChart = if (flowVisible) flowTab.toolsId else mainTarget
                                    val entry = AlertEntry(chartSourceId, alertChart, spec, mainSlot?.timeframe ?: timeframe,
                                    chartFeed.market.value.quotes[spec.executionSymbol])
                                val indicators by runtime.indicatorsForChart(alertChart).settings.collectAsState()
                                AlertDockFrame(modifier) {
                                    AlertCenter(runtime.alerts, entry, player, indicators.indicators,
                                        indicatorLibrarySettings.scripts, docked = true, phone = false) { alertDockOpen = false }
                                }
                            } } else null,
                            onOpenSettings = if (desktopStyle) ({ if (flowVisible) openChartSettings(flowTab.chart, flowTab.id) else openChartSettings(workingChart) }) else null,
                            onResetLayout = if (desktopStyle) ({ showResetLayout = true }) else null,
                            windowMenuExtra = {})
                        // A detached tab keeps its own workspace and can be returned to the tab strip.
                        val chartWindows = LocalPanelWindowHost.current
                        val layoutPreferences by runtime.desktopLayout.preferences.collectAsState()
                        if (chartWindows != null) (detachedWorkspaces + flowChildren.keys).forEach { id -> key(id) {
                            val childFlow = flowChildren[id]
                            val target = if (childFlow != null) id else workspaceSelected[id] ?: id
                            fun dockTab() {
                                if (childFlow != null) dockFlowTab(childFlow) else dockWorkspace(id)
                            }
                            val slot = chartSlot(target)
                            val detachedInstrument = catalog.instruments.firstOrNull { it.symbol == slot?.symbol }
                            val detachedQuote = workspaceTabData(id, slot?.symbol.orEmpty(), detachedInstrument,
                                detachedInstrument?.priceSymbol?.let { market.quotes[it] }, market.connected)
                            val window = chartWindowKey(id)
                            val title = if (childFlow != null || id in flowWorkspaces) "订单流" else "图表"
                            chartWindows.ChartWindow(window, "UniTrading · $title · ${slot?.symbol.orEmpty()} · ${slot?.timeframe?.label.orEmpty()}", layoutPreferences.windows[window], DpSize(1280.dp, 800.dp),
                                onBounds = { runtime.desktopLayout.setWindowBounds(window, it); scope.launch { runtime.desktopLayout.save() } },
                                onClose = { dockTab() }, header = { headerModifier ->
                                    var dragged by remember(id) { mutableStateOf(false) }
                                    Row(headerModifier.heightIn(min = 40.dp)
                                        .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                                        .background(MaterialTheme.colorScheme.surface).testTag("drag-workspace-$id")
                                        .pointerInput(id, chartWindows) {
                                            detectDragGestures(onDragStart = { dragged = false }, onDragEnd = {
                                                if (dragged && chartWindows.canDockAtPointer()) dockTab()
                                                dragged = false
                                            }, onDragCancel = { dragged = false }) { change, _ -> dragged = true; change.consume() }
                                        }.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(AppIcons.DragIndicator, null, Modifier.size(18.dp), tint = colors.Muted)
                                        Spacer(Modifier.width(5.dp))
                                        if (childFlow != null || id in flowWorkspaces) {
                                            Icon(WorkspaceIcons.orderFlow, "订单流", Modifier.size(18.dp), tint = colors.Accent)
                                            Spacer(Modifier.width(5.dp))
                                        }
                                        Text(slot?.symbol.orEmpty(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Spacer(Modifier.width(8.dp))
                                        Text(detachedQuote.price, Modifier.testTag("detached-workspace-price-$id"), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                        Spacer(Modifier.width(4.dp))
                                        Text(detachedQuote.change, Modifier.testTag("detached-workspace-change-$id"), style = MaterialTheme.typography.labelMedium,
                                            color = when { detachedQuote.direction > 0 -> colors.UpText; detachedQuote.direction < 0 -> colors.DownText; else -> colors.Muted }, maxLines = 1)
                                        ActionIcon(AppIcons.OpenInNew, "收回标签", "dock-workspace-$id") { dockTab() }
                                    }
                                }) {
                                WindowSurface(window, windowOverlay) {
                                    val (childSession, childSnapshot) = workspaceAccount(id)
                                    val childAccount = childSnapshot ?: AccountSnapshot("", 0, balanceKnown = false, equityKnown = false, marginKnown = false)
                                    val childFocused = LocalWindowInfo.current.isWindowFocused
                                    val childFull = childFlow?.focused ?: workspaceFullscreen(id)
                                    val childFloating = if (childFlow == null) floatingMode else floatingPanel
                                    val accountWorkspace = id.takeIf { childFlow == null }
                                    var childFundsOpen by remember(id) { mutableStateOf(true) }
                                    ChartFullscreenEffect(childFull)
                                    val childFocus = remember(id) { FocusRequester() }
                                    LaunchedEffect(childFull) { if (childFull) childFocus.requestFocus() }
                                    fun activateDetached() {
                                        activeWindow = window
                                        if (dialogsOpen || accountOperationPending()) return
                                        if (childFlow == null) activateChart(workspaceSelected[id] ?: id)
                                        else if (childFlow.detached && childFlow in flowTabs) {
                                            // Flow windows share the main account. Never park a flow id in the regular layout.
                                            if (workspaceOf(activeChart) in detachedWorkspaces)
                                                activateChart(workspaceSelected[primaryWorkspace] ?: primaryWorkspace)
                                            activeFlowChild = childFlow
                                        }
                                    }
                                    LaunchedEffect(childFocused, childFlow) { if (childFocused) activateDetached() }
                                    val activateChild by rememberUpdatedState(::activateDetached)
                                    val activationModifier = if (childFlow == null) Modifier else Modifier.pointerInput(childFlow) {
                                        awaitPointerEventScope { while (true) {
                                            if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) activateChild()
                                        } }
                                    }
                                    Column(Modifier.fillMaxSize().then(activationModifier).focusRequester(childFocus).onPreviewKeyEvent { event ->
                                        if (event.key != Key.Escape || event.type != KeyEventType.KeyDown) false
                                        else if ((childFlow ?: paneFlows[target])?.lineGesture?.cancelDrag() == true) true
                                        else if (childFull && !runtime.drawingsForChart((childFlow ?: paneFlows[target])?.toolsId ?: target).capturesEscape) {
                                            if (childFlow != null) childFlow.focused = false else detachedFullscreen[id] = false
                                            detachedFullscreenTicket.remove(id)
                                            true
                                        } else false
                                    }.focusable()) {
                                        BoxWithConstraints(Modifier.fillMaxWidth().background(colors.Surface)
                                            .pointerInput(window) {
                                                awaitPointerEventScope { while (true) {
                                                    if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) activeWindow = window
                                                } }
                                            }.testTag("detached-account-toolbar-$id")) {
                                            if (nativeDesktop) DesktopChartHeader(childFlow != null, chart = { area ->
                                                if (childFlow != null) orderFlowToolbar(childFlow, area)
                                                else sharedChartBar(id, area, true)
                                            }, accounts = { desktopControls(accountWorkspace, true, true) })
                                            else {
                                                val wrapControls = maxWidth < 900.dp
                                                Column(Modifier.fillMaxWidth()) {
                                                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 6.dp),
                                                        verticalAlignment = Alignment.CenterVertically) {
                                                        if (childFlow != null) orderFlowToolbar(childFlow, Modifier.weight(1f))
                                                        else sharedChartBar(id, Modifier.weight(1f), true)
                                                        if (!wrapControls) desktopControls(accountWorkspace, true, true)
                                                    }
                                                    if (wrapControls) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                                        .padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        desktopControls(accountWorkspace, true, true)
                                                    }
                                                }
                                            }
                                        }
                                        DividerLine()
                                        Box(Modifier.weight(1f).fillMaxWidth()) {
                                            DetachedWorkspace(id, flow = childFlow,
                                                floatingOrder = detachedFullscreenTicket[id] == true,
                                                onTicketOpened = { revealTicket(target) },
                                                toggleFloatingOrder = if (childFloating) ({
                                                    if (detachedFullscreenTicket[id] == true) detachedFullscreenTicket.remove(id)
                                                    else detachedFullscreenTicket[id] = true
                                                }) else null,
                                                chart = { m ->
                                                    if (childFlow != null) workspaceOrderFlow(m, childFlow)
                                                    else workspaceView(id, m, false)
                                                },
                                                market = { m, close -> MarketWatch(plugin, market, childAccount, slot?.symbol ?: symbol,
                                                    { value -> if (!dialogsOpen) {
                                                        activateDetached()
                                                        if (childFlow != null) chooseFlowSymbol(childFlow, value) else chooseSymbol(value)
                                                    } }, m, runtime.marketWatch, panel = true, onClose = close) },
                                                order = { m, close -> workspaceOrder(target, m, close) },
                                                terminal = { m -> workspaceTerminal(target, m) },
                                                restoreFunds = if (childFundsOpen) null else ({ childFundsOpen = true }),
                                                orderRequest = detachedOrderRequests[id] ?: 0,
                                                onActivate = ::activateDetached, fullscreen = childFull)
                                            if ((childFull || childFloating) && detachedFullscreenTicket[id] == true)
                                                FullscreenOrderOverlay(slot?.symbol.orEmpty(), { detachedFullscreenTicket.remove(id) }, compact = tablet,
                                                    integrated = desktopStyle && readyForWorkspace(target) && !savedBrackets.enabled) { m ->
                                                    workspaceOrder(target, m, { detachedFullscreenTicket.remove(id) }, floating = true)
                                                }
                                        }
                                        if (!childFull && childFundsOpen) DesktopFundsBar("detached-funds-$id", onFold = { childFundsOpen = false }) {
                                            AccountStrip(childAccount, Modifier.testTag("detached-account-strip-$id"),
                                                note = remoteAccountNote, connected = statusMarket.connected, apiUsage = (plugin as? TradovateBroker)?.apiUsage,
                                                rithmicUsage = (plugin as? RithmicBroker)?.apiUsage, realizedOnly = plugin is HyperpropChartBroker,
                                                environment = environment, currency = childSession?.account?.currency ?: "—")
                                        }
                                    }
                                }
                            }
                        } }
                        if (showResetLayout) ResetLayoutConfirmation(onCancel = { showResetLayout = false }) {
                            showResetLayout = false
                            closeOrderFlow(reset = true)
                            runtime.desktopLayout.reset()
                            if (tablet) tabletReset++
                            scope.launch { runtime.desktopLayout.save() }
                        }
                    },
                    mobileContent = {
                    if (flowVisible) {
                        workspaceOrderFlow(Modifier.weight(1f).fillMaxWidth(), flowTab)
                    } else {
                        when (mobileTab) {
                            4 -> accountHub(Modifier.weight(1f).fillMaxWidth())
                            0 -> if (phoneLandscape) {
                                var manage by remember { mutableStateOf(false) }
                                if (manage) {
                                    Column(Modifier.weight(1f)) {
                                        TextButton({ manage=false },Modifier.height(36.dp)) {
                                            Icon(AppIcons.ArrowBack,null,Modifier.size(17.dp))
                                            Text("行情")
                                        }
                                        MarketWatch(plugin, market, account, symbol, { previousPhonePage=0; chooseSymbol(it) },
                                            Modifier.weight(1f), runtime.marketWatch, accountName) { barStatus() }
                                    }
                                } else WideMarket(chartFeed,sourceMarket,symbol,runtime.marketWatch,Modifier.weight(1f).fillMaxWidth(),
                                    timeframe, { phonePreview=it }, { name, frame ->
                                        if (!accountOperationPending()) {
                                            previousPhonePage=0
                                            chooseSymbol(name)
                                            selectTimeframe(activeChart,frame)
                                        }
                                    },{ manage=true })
                            } else MarketWatch(plugin, market, account, symbol, ::chooseSymbol, Modifier.weight(1f), runtime.marketWatch, accountName) { barStatus() }
                            1 -> MobileChartTab(orderSession, rail, phoneScreen, denseLandscape,
                                splitWorkspace = primaryWorkspace.takeIf { phoneSplit && !singleTicketChart }) { dock ->
                                val tradeBar: @Composable () -> Unit = {
                                    Column(Modifier.fillMaxWidth()) {
                                        MobileTradeBar(account, onOpen = {
                                            // A draft the popup left on the chart opens again as it is.
                                            if (!orderActive) draft = OrderDraft(quantity = if (instrument.quantityDecimals == 0) "1" else "0.10")
                                            openOrderEditor()
                                        }, onPositions = { accountTab = 1; mobileTab = 4 }, modifier = Modifier.height(dock.tradeBarHeight),
                                            dense = denseLandscape, onDailyPnl = { accountTab = 0; mobileTab = 4 },
                                            resume = useOrderPopup && orderActive, realizedOnly = plugin is HyperpropChartBroker)
                                        if (dock.navigationInDock) MobileNavigation(mobileTab, selectTab)
                                    }
                                }
                                if (orderLayout == OrderPanelLayout.SHEET) {
                                    // The sheet keeps a full-height host while the chart dock changes continuously.
                                    val dockHeight by animateDpAsState(if (orderActive) MobileOrderPeekHeight else dock.idleHeight,
                                        animationSpec = tween(250), label = "chart-order-dock")
                                    MobileOrderSheet(instrument, quote, plugin.capabilities, draft, ::changeDraft,
                                        orderPanelState, { orderPanelState = it }, { closeOrder() }, ::reviewMobileOrder, canSubmitDraft,
                                        Modifier.weight(1f).fillMaxWidth(), busy = busy, skipConfirmation = skipConfirmation,
                                        onHidden = {
                                            if (orderPanelState == MobileOrderPanelState.CLOSED)
                                                draft = OrderDraft(quantity = if (instrument.quantityDecimals == 0) "1" else "0.10")
                                        },
                                        brackets = brackets, calculatedLots = request?.lotsHundredths, accountName = accountName,
                                        identity = PhoneOrderIdentity(environment, session.account.id), reduction = reduction,
                                        content = {
                                            shownNotice()?.takeUnless { desktopStyle }?.let { current ->
                                                Box(Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState())
                                                    .padding(horizontal = 16.dp, vertical = 8.dp)) {
                                                    FloatingNoticeCard(current, "trade-notice", { dismissNotice(current) }, title = "操作提示")
                                                }
                                            }
                                            OrderForm(instrument, quote, plugin.capabilities, draft, ::changeDraft, preview, busy,
                                                ::reviewMobileOrder, Modifier.weight(1f),
                                                environment = environment, capacity = capacity, onRefreshCapacity = refreshCapacity, skipConfirmation = skipConfirmation,
                                                brackets = brackets, bracketOrder = request,
                                                marketSession = rememberOrderMarketSession(instrument, market, environment))
                                        },
                                        body = {
                                            Column(Modifier.fillMaxSize()) {
                                                chart(Modifier.weight(1f))
                                                Box(Modifier.fillMaxWidth().height(dockHeight).clipToBounds()) {
                                                    androidx.compose.animation.AnimatedVisibility(!orderActive, enter = fadeIn(tween(180)), exit = fadeOut(tween(120))) {
                                                        tradeBar()
                                                    }
                                                }
                                            }
                                        })
                                } else MobileOrderDockLayout(
                                    Modifier.weight(1f).fillMaxWidth().then(if (orderOnChart && orderOpen) Modifier.imePadding() else Modifier),
                                    editing = orderOnChart && orderOpen, landscape = landscapeDock || immersive,
                                    immersive = immersive, minimized = immersive && orderOnChart && !orderOpen, dockLeft = immersive && landscapeLeft,
                                    keyboardOpen = keyboardOpen, advanced = advancedOrder,
                                    bottomHeight = if (orderOnChart) MobileOrderDockPeekHeight else dock.idleHeight,
                                    chart = { chart(Modifier.fillMaxSize()) },
                                    dock = {
                                        if (orderOnChart) {
                                            MobileOrderDock(instrument, quote, plugin.capabilities, accountName, draft, ::changeDraft,
                                                orderPanelState, { orderPanelState = it }, { closeOrder() }, ::reviewMobileOrder,
                                                canSubmitDraft, busy, skipConfirmation, keyboardOpen, immersive = immersive, dockLeft = immersive && landscapeLeft, brackets = brackets, calculatedLots = request?.lotsHundredths,
                                                identity = PhoneOrderIdentity(environment, session.account.id), reduction = reduction) {
                                                OrderForm(instrument, quote, plugin.capabilities, draft, ::changeDraft, preview, busy,
                                                    ::reviewMobileOrder, Modifier.weight(1f),
                                                    environment = environment, capacity = capacity, onRefreshCapacity = refreshCapacity,
                                                    skipConfirmation = skipConfirmation, dockAdvanced = advancedOrder,
                                                    onDockAdvanced = { open ->
                                                        advancedOrder = open
                                                        val change = ++advancedChanges
                                                        scope.launch {
                                                            if (!runtime.tradingPreferences.setOrderMoreSettings(open) && change == advancedChanges)
                                                                advancedOrder = runtime.tradingPreferences.preferences.value.orderMoreSettings
                                                        }
                                                    },
                                                    brackets = brackets, bracketOrder = request,
                                                    // The minimized dock keeps its form; the notice shows above the chart meanwhile.
                                                    orderNotice = if (orderOpen) orderNotice else ({}),
                                                    marketSession = rememberOrderMarketSession(instrument, market, environment))
                                            }
                                        } else if (!immersive) tradeBar()
                                    })
                            }
                            else -> if (showActivity) {
                                ActivityLogPage("$loginName · $accountName", account.events, checks = closeHistory,
                                    onBack = { showActivity = false }, modifier = Modifier.weight(1f).fillMaxWidth())
                            } else CompositionLocalProvider(LocalPhoneWide provides phoneLandscape) {
                                SettingsPage(runtime, plugin, accountId, market, busy,
                                ::chooseBroker, ::chooseAccount, workspace = primaryWorkspace, activeChartId = workingChart, openChartIds = liveChartIds,
                                priceChartId = workingChart, openPriceCharts = liveChartIds,
                                onCommunityFeed = { showCommunity=true },
                                onActivity = { showActivity = true }, onConnect = { showConnection = true }, onDisconnect = ::disconnectCurrent,
                                onForgotten = { selectBroker("") }, onSync = ::syncAccount, onReset = { confirmation = Confirmation.Reset },
                                modifier = Modifier.weight(1f).fillMaxWidth(), onConnectRithmic = connectRithmic,
                                onConnectHyperprop = { showHyperpropConnection = true },
                                onChooseHyperpropSource = if (plugin is HyperpropChartBroker) ({ if (!accountOperationPending()) { pendingHyperpropAccount = null; showHyperpropSource = true } }) else null,
                                barActions = { barStatus() }, updates = updates,
                                showOrderLayout = !nativeDesktop && !tablet, phone = phoneScreen, showChartSessionControls = !desktopStyle || !splitAvailable,
                                showDesktopExitSetting = nativeDesktop, showReplayCache = desktopStyle,
                                onWorkspaceGuide = if (desktopStyle) ::reopenWorkspaceGuide else null,
                                onTemplates = { showTemplateFiles = true },
                                onReplayGuide = if (desktopStyle && splitAvailable) ::reopenReplayGuide else null)
                            }
                        }
                    }
                }) {
                if (showCommunity && !nativeDesktop && (!desktop || chartFullscreen)) socialWindow(Modifier.fillMaxSize())
                if (!showCommunity && immersive && (cleanLandscape || focusedPlot) && !orderActive)
                    LandscapeRestore(landscapeLeft) { cleanLandscape = false; focusedPlot = false }
                // This warning belongs to the entire TDV login. Keep it independent of the
                // active account, dock and trade receipt, without remeasuring the workspace.
                if (plugin is TradovateBroker) {
                    Box(Modifier.align(Alignment.TopCenter).safeDrawingPadding()
                        .padding(start = 12.dp, end = 12.dp, top = if (desktop) 60.dp else 8.dp).widthIn(max = 540.dp)) {
                        UnknownTradeNotice(plugin.tradeResultUnknown)
                    }
                }
                if (noticeWindow.value == null) notices(if (desktop) 72.dp else if (keyboardOpen) 8.dp else 56.dp, observedHeight * .65f, desktop)
                if (desktop && showOverview) {
                    Dialog(onDismissRequest = { showOverview = false }) {
                        Surface(Modifier.widthIn(max = 720.dp).fillMaxWidth().fillMaxHeight(.9f), shape = MaterialTheme.shapes.extraLarge, color = colors.Shell) {
                            accountHub(Modifier.fillMaxSize().padding(top = 12.dp))
                        }
                    }
                }
                if (desktop && showSettings) {
                    val hostLinks = androidx.compose.ui.platform.LocalUriHandler.current
                    val navigation = remember { SettingsNavigation().apply { startOnAppearance = appearanceRequested } }
                    Dialog(onDismissRequest = {
                        when {
                            showActivity -> showActivity = false
                            navigation.detail != null -> navigation.back()
                            else -> showSettings = false
                        }
                    },
                        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                        CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides hostLinks) {
                            SettingsDialogSurface(tablet, observedHeight) {
                                if (showActivity) {
                                    ActivityLogPage("$loginName · $accountName", account.events, checks = closeHistory,
                                        onBack = { showActivity = false }, modifier = Modifier.fillMaxSize())
                                } else SettingsPage(runtime, plugin, accountId, market, busy,
                                    ::chooseBroker, ::chooseAccount, workspace = settingsWorkspace, activeChartId = settingsChart, openChartIds = liveChartIds,
                                    priceChartId = priceSettingsChart, openPriceCharts = liveChartIds + flowTabs.map { it.id },
                                    onActivity = { showActivity = true }, onConnect = { showConnection = true }, onDisconnect = ::disconnectCurrent,
                                    onForgotten = { selectBroker("") }, onSync = ::syncAccount, onReset = { confirmation = Confirmation.Reset },
                                    modifier = Modifier.fillMaxWidth(), navigation = navigation, onClose = { showSettings = false }, onConnectRithmic = connectRithmic,
                                    onConnectHyperprop = { showHyperpropConnection = true },
                                    onChooseHyperpropSource = if (plugin is HyperpropChartBroker) ({ if (!accountOperationPending()) { pendingHyperpropAccount = null; showHyperpropSource = true } }) else null, updates = updates,
                                    showOrderLayout = !nativeDesktop && !tablet, phone = phoneScreen, showChartSessionControls = !desktopStyle || !splitAvailable,
                                    showDesktopExitSetting = nativeDesktop, showReplayCache = desktopStyle,
                                    onWorkspaceGuide = if (desktopStyle) ::reopenWorkspaceGuide else null,
                                    onTemplates = { showTemplateFiles = true },
                                    onReplayGuide = if (desktopStyle && splitAvailable) ::reopenReplayGuide else null)
                            }
                        }
                    }
                }
                if (showTemplateFiles) {
                    val controller = runtime.indicatorsForChart(workingChart)
                    val settings by controller.settings.collectAsState()
                    com.unitrading.chart.ChartTemplatesDialog(runtime.chartTemplates, settings.indicators, chartPreferences.axisForLayout(workingChart, priceAxis),
                        onApply = { template -> scope.launch {
                            if (controller.apply(IndicatorSettings(template.indicators))) {
                                changeAxis(workingChart,template.axis)
                            } else controller.error.value?.let { showNotice(it, attention = true) }
                        } }, onDismiss = { showTemplateFiles = false }, phone = phoneScreen,
                        transfer = transferFor(workingChart, timeframe))
                }
                if (dialogWindow.value == null) tradeDialogs()
                if (startupError != null && confirmation !is Confirmation.Reset) ActionDialog(
                    "模拟存档无法读取", AppIcons.ErrorOutline, "检查重置操作",
                    onDismiss = {}, onAction = { confirmation = Confirmation.Reset }, cancel = null) {
                    ReviewSummary(reviewText("所有模拟账户", "All simulation accounts"), startupError)
                    Text(reviewText("请先备份原文件。继续重置会覆盖所有模拟账户。",
                        "Back up the original file before resetting all simulation accounts."), color = TradingColors.Loss)
                }
                if (desktopStyle) InterfaceGuideOverlay(guideAnchors, workspaceSteps,
                    "workspace-guide", offer = showWorkspaceGuide, request = workspaceGuideRequest,
                    // The introductory card must not cover the chart legend while editing a compact order.
                    visible = !workspaceHelp.visible && !copyVisible && !showCommunity && !replayActive &&
                        (workspaceSelected[primaryWorkspace] ?: primaryWorkspace) !in paneFlows &&
                        (desktop || chartFirst && !orderOnChart) && !showSettings && !showOverview &&
                        !dialogsOpen && !chartFullscreen && !flowVisible && activeWindow == null &&
                        !(tablet && (alertDockOpen || fullscreenTicket ||
                            (tabletSlot?.drawer == true && tabletSlot.pane != null))),
                    onFinish = { finishGuide(InterfaceGuide.WORKSPACE) })
                }
            }
        }
        } // ticket
        } // workspaceRevision
    }
    }
}


// Compact context menus retain the platform text metrics even when a tablet uses larger workspace type.
internal val LocalCompactMenuDensity = staticCompositionLocalOf<Density?> { null }

@Composable
internal fun scaledDensity(size: UiFontSize): Density {
    val host = LocalDensity.current
    return remember(host, size) {
        if (size == UiFontSize.STANDARD) host else Density(host.density, host.fontScale * (size.percent / 100f))
    }
}

/**
 * Separate slots keep Compose from lowering the toolbar and both layouts into a single
 * DEX method that Android can reject when loading TradingScreen after activation.
 */
@Composable
private fun TradingWorkspaceFrame(
    desktop: Boolean,
    tabletFont: UiFontSize?,
    tabletPresentation: TabletPresentation?,
    guideAnchors: GuideAnchors?,
    railAtEnd: Boolean,
    navigationRail: @Composable () -> Unit,
    footer: @Composable () -> Unit,
    header: @Composable ColumnScope.() -> Unit,
    replayActive: Boolean,
    replayContent: @Composable () -> Unit,
    toolbar: @Composable ColumnScope.() -> Unit,
    desktopContent: @Composable ColumnScope.() -> Unit,
    mobileContent: @Composable ColumnScope.() -> Unit,
    overlays: @Composable BoxScope.() -> Unit,
) {
    CompositionLocalProvider(LocalGuideAnchors provides guideAnchors,
        LocalTabletWorkspace provides (tabletFont != null),
        LocalTabletPresentation provides tabletPresentation,
        LocalCompactMenuDensity provides LocalDensity.current.takeIf { tabletFont != null },
        LocalDensity provides scaledDensity(tabletFont ?: UiFontSize.STANDARD)) {
        val content = if (desktop) desktopContent else mobileContent
        Box(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxSize()) {
                if (!railAtEnd) navigationRail()
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    header()
                    if (LocalChartPlatform.current == ChartPlatform.DESKTOP) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            WorkspacePage(!replayActive) {
                                Column(Modifier.fillMaxSize()) { toolbar(); content(); footer() }
                            }
                            replayContent()
                        }
                    } else {
                        toolbar()
                        content()
                        footer()
                    }
                }
                if (railAtEnd) navigationRail()
            }
            overlays()
        }
    }
}

