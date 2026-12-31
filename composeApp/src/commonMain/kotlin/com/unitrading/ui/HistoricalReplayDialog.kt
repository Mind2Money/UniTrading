package com.unitrading.ui

import com.unitrading.tradovate.ApiSource
import com.unitrading.tradovate.observedHistory
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.chart.pine.pineSessionFeed
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.indicatorTitle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.AccountBrackets
import com.unitrading.app.AccountRiskRule
import com.unitrading.app.RiskPresets
import com.unitrading.app.TicketUnit
import com.unitrading.app.ChartPreferences
import com.unitrading.app.ChartSyncSettings
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.replayChartPeriodAvailable
import com.unitrading.app.ChartSession
import com.unitrading.app.ChartUndoCoordinator
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ReplayRecord
import com.unitrading.app.ReplayRecords
import com.unitrading.app.ReplayEquityPoint
import com.unitrading.app.TradingDayDividerSettings
import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.drawing.DrawingToolbar
import com.unitrading.chart.drawing.DrawingLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant
import kotlin.time.Clock
import kotlin.random.Random
import kotlin.math.roundToLong
import kotlin.math.roundToInt

internal data class ReplayInput(val instrument: Instrument, val timeframe: Timeframe, val regular: Boolean,
    val zone: ChartTimeZone, val raw: List<Candle>, val indicators: List<IndicatorConfig>,
    val rawFrame: Timeframe = timeframe, val instruments: List<Instrument> = listOf(instrument),
    val intervals: IntervalOptions = IntervalOptions(), val priceAxis: PriceAxisSettings = PriceAxisSettings(),
    val skipConfirmation: Boolean = false,
    val riskConfig: ReplayRiskConfig = defaultReplayRiskConfig(), val secondHistory: Boolean = false,
    val minuteReplay: Boolean = false, val startTimeMs: Long? = null,
    val minuteWindows: Map<String, ReplayMinuteWindow> = emptyMap())

internal typealias ReplayMinuteLoader = suspend (symbol: String, from: Long, until: Long, backward: Boolean, limit: Int) -> ReplayHistoryPage

/** Hide the broker's continuous-series caveat in replay, without hiding actual data-loading errors. */
internal fun visibleReplayHistoryError(message: String?): String? = message?.split("；")
    ?.filterNot { "券商连续历史的拼接或复权规则未确认" in it }
    ?.joinToString("；")?.takeIf { it.isNotBlank() }

private data class ReplayOrderIntent(val instrument: Instrument, val regular: Boolean, val side: Side, val kind: OrderKind,
    val price: Long?, val quantity: Long, val stop: Long?, val target: Long?)
private data class ReplayLineIntent(val instrument: Instrument, val regular: Boolean, val action: LineAction)
/** Each slot has independent, temporary state. Only the script library is shared. */
internal class ReplayIndicatorPanes(private val library: IndicatorLibrary, initial: List<IndicatorConfig>) {
    private val seed = IndicatorSettings(initial.toList()).also { it.validate() }
    internal class Pane(val indicators: IndicatorController, val layers: ChartObjectLayers)
    private val panes = mutableMapOf<String, Pane>()

    fun forSlot(id: String): Pane = panes.getOrPut(id) {
        val controller = IndicatorController(MemorySnapshotStore(), library)
        // Use the immutable input snapshot, never another pane's edited stack.
        controller.settings.value = seed.copy(indicators = seed.indicators.toList())
        Pane(controller, ChartObjectLayers(MemorySnapshotStore()))
    }
}

private val replayChartIds = List(ChartPreferences.MAX_WORKSPACE_PANES, ::splitChartId)
@Composable
internal fun ReplayPrompt(
    onDismissRequest: () -> Unit, title: @Composable () -> Unit, text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit, dismissButton: (@Composable () -> Unit)? = null,
    danger: Boolean = false,
) {
    val palette = TradingColors
    val workspace = workspaceDialogs
    val warning = workspace && danger
    val tint = if (warning) palette.Loss else palette.Brand
    TabletLargeDialog(onDismissRequest, DialogProperties(usePlatformDefaultWidth = false), width = 456.dp) {
        Surface(Modifier.padding(12.dp).widthIn(max = 432.dp).fillMaxWidth().testTag("replay-prompt"),
            shape = RoundedCornerShape(12.dp), color = palette.Surface, contentColor = palette.Ink,
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.Border), shadowElevation = if (workspace) 8.dp else 6.dp) {
            val fixedFooter = workspace || LocalTabletWorkspace.current
            val scroll = rememberScrollState()
            Column(Modifier.fillMaxWidth().imePadding().then(if (fixedFooter) Modifier else Modifier.verticalScroll(scroll))) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(30.dp).background(tint.copy(alpha = .1f), RoundedCornerShape(7.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(if (warning) AppIcons.Delete else AppIcons.ReplayEntry, null, Modifier.size(19.dp), tint = tint)
                    }
                    ProvideTextStyle(MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), title)
                }
                Box(Modifier.fillMaxWidth().then(if (fixedFooter) Modifier.weight(1f, fill = false).verticalScroll(scroll) else Modifier)
                    .padding(horizontal = 20.dp, vertical = 16.dp)) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                }
                DividerLine()
                val actions = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                if (workspace) DialogActions(actions) {
                    dismissButton?.invoke()
                    confirmButton()
                } else FlowRow(actions, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}

@Composable
private fun ReplayAction(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    destructive: Boolean = false, content: @Composable RowScope.() -> Unit) {
    if (workspaceDialogs) DialogActionButton(onClick, modifier, enabled = enabled, danger = destructive, content = content)
    else Button(onClick, modifier, enabled = enabled, shape = RoundedCornerShape(7.dp),
        colors = if (destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError) else brandButtonColors(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), content = content)
}

@Composable
internal fun ReplayCancel(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    if (workspaceDialogs) DialogCancelButton(onClick, modifier, content = content)
    else TextButton(onClick, modifier, content = content)
}

private enum class ReplayRestartPrompt { WARNING, SAVE }

/** A separate modal and ledger: no AccountSession is passed into the replay at any point. */
@Composable
internal fun HistoricalReplayDialog(input: ReplayInput, revision: Long = 0,
    records: ReplayRecords? = null,
    history: (String, Timeframe) -> List<Candle> = { _, _ -> emptyList() },
    watch: (String, Timeframe) -> Unit = { _, _ -> }, drawingDefaults: DrawingLibrary? = null,
    globalDrawings: DrawingLibrary? = null,
    historyError: String? = null,
    historyBroker: BrokerPlugin? = null,
    replayHistoryRange: (suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult)? = null,
    minutePage: ReplayMinuteLoader? = null,
    intervals: IntervalOptions = input.intervals,
    tablet: Boolean = false,
    phone: Boolean = false,
    indicatorLibrary: IndicatorLibrary? = null,
    tradingDayDivider: TradingDayDividerSettings = TradingDayDividerSettings(),
    onGuideFinished: (() -> Unit)? = null,
    saveReplayTimeZone: suspend (ChartTimeZone) -> Boolean = { true },
    replayHoldKey: String? = null,
    tab: DesktopReplayTab? = null,
    onDismiss: () -> Unit) {
    var selected by remember(input) { mutableStateOf(input.instrument) }
    var fineSnapshot by remember(input) { mutableStateOf<List<Candle>?>(null) }
    var displayZone by remember(input) { mutableStateOf(input.zone) }
    // Unsaved completed runs belong to this replay window, even after a restart or symbol change.
    val temporaryRecords = remember(input) { mutableStateListOf<ReplayRecord>() }
    val window = input.minuteWindows[selected.symbol]
    val fineHistory = remember(revision, selected.symbol, input.rawFrame) { history(selected.symbol, input.rawFrame) }
    LaunchedEffect(selected, fineHistory) {
        if (window == null && (selected.symbol != input.instrument.symbol || input.raw.size < 2) && fineSnapshot == null && fineHistory.size >= 2)
            fineSnapshot = fineHistory.toList()
    }
    val raw = window?.candles ?: fineSnapshot ?: if (selected.symbol == input.instrument.symbol) input.raw else emptyList()
    var fullscreen by remember(input) { mutableStateOf(false) }
    val pageActive = tab?.active != false
    var guideDismissed by remember(input) { mutableStateOf(false) }
    val showGuide = onGuideFinished != null && !phone && !guideDismissed
    val rawFrame = input.rawFrame
    val prepared = remember(raw, selected, rawFrame, input.minuteReplay) {
        if (input.minuteReplay) raw to null
        else if (raw.size <= 500) raw.sortedBy(Candle::timeMs) to null
        else null
    }
    val loaded by key(raw, selected, rawFrame) { produceState<Pair<List<Candle>, String?>?>(prepared, raw, selected, rawFrame) {
        value = prepared ?: withContext(Dispatchers.Default) {
            raw.sortedBy(Candle::timeMs) to null
        }
    }
    }
    LaunchedEffect(tab?.closeRequested, loaded) {
        if (tab?.closeRequested == true && loaded?.first.isNullOrEmpty()) onDismiss()
    }
    ReplayHost(tab) {
        Surface((if (tab != null || tablet || fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth(.96f).fillMaxHeight(.94f)).testTag("historical-replay"),
            shape = if (tab != null || tablet || fullscreen) RoundedCornerShape(0.dp) else MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
            val bars = loaded?.first.orEmpty()
            if (loaded == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("正在准备历史数据…")
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
            }
            else if (bars.isEmpty()) Column(Modifier.padding(24.dp)) {
                Text(loaded?.second ?: "正在等待该品种的历史 K 线")
                TextButton(onClick = onDismiss) { Text("关闭") }
            } else InterfaceGuideHost(showGuide, replayGuideSteps, "replay-controls-guide", onFinish = {
                guideDismissed = true
                onGuideFinished?.invoke()
            }, modifier = Modifier.fillMaxSize(), visible = pageActive && tab?.detached != true && !fullscreen) {
                key(selected.symbol, rawFrame) {
                    ReplayWorkspace(input.copy(instrument = selected), bars, rawFrame,
                        changeSymbol = { symbol -> input.instruments.firstOrNull { it.symbol == symbol }?.let {
                            selected = it; fineSnapshot = null; watch(symbol, input.rawFrame)
                        } }, history = history, watch = watch, revision = revision, drawingDefaults = drawingDefaults, globalDrawings = globalDrawings, historyError = historyError,
                        historyBroker = historyBroker, replayHistoryRange = replayHistoryRange, minutePage = minutePage,
                        records = records, temporaryRecords = temporaryRecords, intervals = intervals, tablet = tablet, phone = phone,
                        indicatorLibrary = indicatorLibrary,
                        tradingDayDivider = tradingDayDivider,
                        displayZone = displayZone, selectDisplayZone = { zone ->
                            saveReplayTimeZone(zone).also { if (it) displayZone = zone }
                        },
                        replayHoldKey = replayHoldKey, fullscreen = fullscreen, onFullscreenChange = { fullscreen = it }, tab = tab, onDismiss = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun ReplayWorkspace(input: ReplayInput, initialBars: List<Candle>, initialFrame: Timeframe,
    changeSymbol: (String) -> Unit,
    history: (String, Timeframe) -> List<Candle>, watch: (String, Timeframe) -> Unit,
    revision: Long, drawingDefaults: DrawingLibrary?, globalDrawings: DrawingLibrary?, historyError: String?, records: ReplayRecords?,
    historyBroker: BrokerPlugin?, replayHistoryRange: (suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult)?,
    minutePage: ReplayMinuteLoader?,
    temporaryRecords: MutableList<ReplayRecord>, intervals: IntervalOptions, tablet: Boolean, phone: Boolean, indicatorLibrary: IndicatorLibrary?,
    tradingDayDivider: TradingDayDividerSettings,
    displayZone: ChartTimeZone, selectDisplayZone: suspend (ChartTimeZone) -> Boolean,
    replayHoldKey: String?, fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit, tab: DesktopReplayTab?, onDismiss: () -> Unit) {
    val pageActive = tab?.active != false
    val language = LocalLanguage.current
    val initialMark = initialBars[(initialBars.size - 100).coerceIn(0, initialBars.lastIndex)].takeIf { input.startTimeMs == null }
    val series = remember(input, initialBars) {
        val instruments = if (input.minuteWindows.isEmpty()) listOf(input.instrument) else input.instruments
        instruments.associate { instrument ->
            val window = input.minuteWindows[instrument.symbol]
            instrument.symbol to ReplaySeries(instrument, window?.candles ?: initialBars, window).apply {
                mark = initialMark?.takeIf { instrument == input.instrument }
            }
        }
    }
    val products = remember(series) { series.values.toList() }
    val byOrderSymbol = remember(series) { products.associateBy { it.instrument.replayOrderSymbol } }
    val multiProduct = products.size > 1
    val startTime = input.startTimeMs ?: requireNotNull(initialMark).timeMs
    val session = products.first().window?.session
    var choosingDate by remember { mutableStateOf(false) }
    var seek by remember { mutableStateOf<Long?>(null) }
    var landed by remember { mutableStateOf<Long?>(null) }
    var seekCursor by remember { mutableStateOf<Long?>(null) }
    var focusRevision by remember { mutableIntStateOf(0) }
    fun beginSeek(time: Long) {
        seekCursor = null
        seek = time
    }
    var sourceFrame by remember { mutableStateOf(initialFrame) }
    var playhead by remember { mutableStateOf(initialMark?.timeMs) }
    var state by remember { mutableStateOf(ReplayState(0)) }
    var forwardJob by remember { mutableStateOf<Job?>(null) }
    var queuedStep by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var speed by remember { mutableDoubleStateOf(1.0) }
    var stepFrame by remember { mutableStateOf(sourceFrame) }
    var autoStep by remember { mutableStateOf(true) }
    // Never inherit the live account's editor, limits or preset repository.
    val replayPresets = remember(input) { RiskPresets(MemorySnapshotStore()) }
    val editors = remember(input) { mutableMapOf<String, TicketEditor>() }
    fun editorFor(spec: Instrument) = editors.getOrPut(spec.symbol) {
        TicketEditor(replayPresets, null, AccountInfo("replay", "回放模拟账户", spec.currency), AccountBrackets())
    }
    val drafts = remember { mutableStateMapOf<String, OrderDraft>() }
    fun draftFor(spec: Instrument) = drafts[spec.symbol]
        ?: OrderDraft(quantity = spec.formatQuantity(spec.minLotsHundredths.coerceAtLeast(spec.lotStepHundredths)))
    fun updateDraft(spec: Instrument, draft: OrderDraft) { drafts[spec.symbol] = draft }
    var draftSymbol by remember { mutableStateOf<String?>(null) }
    var lineToConfirm by remember { mutableStateOf<ReplayLineIntent?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var restartPrompt by remember { mutableStateOf<ReplayRestartPrompt?>(null) }
    var restartError by remember { mutableStateOf<String?>(null) }
    var confirmExit by remember { mutableStateOf(false) }
    var switchTo by remember { mutableStateOf<String?>(null) }
    var recordId by remember { mutableStateOf("${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}") }
    // Deleting the active session must not immediately recreate it through autosave or normal exit.
    var currentRecordDeleted by remember { mutableStateOf(false) }
    // A completed run is already handled by the user's save/discard choice.
    var completionFinalized by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<ReplayRecord?>(null) }
    var description by remember { mutableStateOf("") }
    val equityPoints = remember { mutableStateListOf<ReplayEquityPoint>() }
    var savedRecords by remember { mutableStateOf<List<ReplayRecord>>(emptyList()) }
    var recordsExpanded by remember { mutableStateOf(false) }
    var clearRecords by remember { mutableStateOf(false) }
    var recordToDelete by remember { mutableStateOf<ReplayRecord?>(null) }
    var recordDeleteError by remember { mutableStateOf<String?>(null) }
    var orderToConfirm by remember { mutableStateOf<ReplayOrderIntent?>(null) }
    var sideTab by remember { mutableIntStateOf(0) }
    var panelOpen by remember { mutableStateOf(true) }
    var fullscreenTicket by remember { mutableStateOf(false) }
    var floatingReplayControls by remember { mutableStateOf(false) }
    var controlsBeforeFullscreen by remember { mutableStateOf(false) }
    var replayControlsCollapsed by remember { mutableStateOf(false) }
    val replayControlsBounds = remember { mutableStateOf<Rect?>(null) }
    var replayControlsPosition by remember { mutableStateOf<Offset?>(null) }
    fun setFullscreen(enabled: Boolean) {
        if (enabled && !fullscreen) {
            controlsBeforeFullscreen = floatingReplayControls
            floatingReplayControls = true
        } else if (!enabled && fullscreen) {
            floatingReplayControls = controlsBeforeFullscreen
            fullscreenTicket = false
        }
        onFullscreenChange(enabled)
    }
    val riskConfig = input.riskConfig
    var showFailure by remember { mutableStateOf(false) }
    var showSuccess by remember { mutableStateOf(false) }
    var risk by remember { mutableStateOf(ReplayRiskState.initial(riskConfig)) }
    var layout by remember { mutableStateOf(ChartSplitLayout.SINGLE) }
    var activeChart by remember { mutableStateOf("main") }
    var sync by remember { mutableStateOf(ChartSyncSettings()) }
    val link = remember(recordId, focusRevision) {
        ChartSyncWorkspace().apply {
            alignFrom(activeChart.takeIf { layout.count > 1 && (sync.time || sync.dateRange) })
        }
    }
    val chartIds = replayChartIds.take(layout.count)
    val slots = remember {
        val symbols = listOf(input.instrument.symbol) + (series.keys - input.instrument.symbol)
        replayChartIds.mapIndexed { index, id ->
            id to ChartSlot(id, symbols.getOrElse(index) { input.instrument.symbol }, input.timeframe)
        }.toMutableStateMap()
    }
    fun seriesFor(id: String) = series.getValue(slots.getValue(id).symbol)
    val spec = seriesFor(activeChart).instrument
    SideEffect { tab?.symbol = spec.symbol }
    val chartFrame = slots.getValue(activeChart).timeframe
    val chartSessions = remember { mutableStateMapOf<String, Boolean>() }
    fun isRegular(id: String) = chartSessions[id] ?: (session != null || input.regular)
    val regular = isRegular(activeChart)
    var pendingSource by remember { mutableStateOf<Timeframe?>(null) }
    var requestedRegularChart by remember { mutableStateOf<String?>(null) }
    var priceAxis by remember { mutableStateOf(input.priceAxis) }
    val shortestFrame = replayShortestVisibleFrame(chartIds.map { slots.getValue(it).timeframe })
    val stepChoices = remember(shortestFrame, sourceFrame) { replayStepOptions(shortestFrame, sourceFrame) }
    val selectedStep = if (autoStep) stepChoices.firstOrNull() ?: shortestFrame else
        stepFrame.takeIf { it in stepChoices } ?: stepChoices.firstOrNull() ?: shortestFrame
    val draft = draftFor(spec)
    var showIndicators by remember { mutableStateOf(false) }
    var editingIndicator by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pineInputPick by remember { mutableStateOf<PineInputPick?>(null) }
    var initialPineAnchors by remember { mutableStateOf<List<PineInputAnchor>>(emptyList()) }
    val foldedIndicatorLists = remember { mutableStateMapOf<String, Boolean>() }
    var showHistory by remember { mutableStateOf(true) }
    val localIndicatorLibrary = indicatorLibrary ?: remember { IndicatorLibrary(MemorySnapshotStore()) }
    val panes = remember(localIndicatorLibrary) { ReplayIndicatorPanes(localIndicatorLibrary, input.indicators) }
    var indicatorTarget by remember { mutableStateOf(activeChart) }
    fun openPaneIndicators(id: String) {
        activeChart = id
        indicatorTarget = id
        editingIndicator = null
        showIndicators = true
    }
    val activePane = panes.forSlot(activeChart)
    val indicatorController = activePane.indicators
    val cmeSnapshot by com.unitrading.broker.CmeTradingCalendars.snapshots.collectAsState()
    val indicatorLibrarySettings by localIndicatorLibrary.settings.collectAsState()
    val pineLibraries = indicatorLibrarySettings.pineLibraries
    val indicatorSettings by key(activeChart) { indicatorController.settings.collectAsState() }
    val scope = rememberCoroutineScope()
    // Every split chart owns its local drawings. Layout drawings are shared only inside this replay;
    // global drawings use the same on-device library as the main workspace.
    val replayLibraries = remember(drawingDefaults, globalDrawings) {
        val defaults = drawingDefaults ?: DrawingLibrary(MemorySnapshotStore())
        val layout = DrawingLibrary(MemorySnapshotStore())
        val global = globalDrawings ?: DrawingLibrary(MemorySnapshotStore())
        Triple(defaults, layout, global)
    }
    val replayDrawings = remember(replayLibraries) { mutableMapOf<String, ChartDrawings>() }
    fun drawingsFor(id: String): ChartDrawings = replayDrawings.getOrPut("$id:${seriesFor(id).instrument.symbol}") {
        ChartDrawings(DrawingLibrary(MemorySnapshotStore()), replayLibraries.first, replayLibraries.second, replayLibraries.third)
            .also { it.bind(seriesFor(id).instrument.symbol) }
    }
    val drawings = drawingsFor(activeChart)
    val undoBySlot = remember(panes) { mutableMapOf<String, Pair<ChartDrawings, ChartUndoCoordinator>>() }
    fun clockTime() = landed ?: playhead ?: startTime
    fun visibleUntil() = landed ?: playhead?.plus(sourceFrame.millis) ?: startTime
    val beforeStart = playhead == null
    val replayTime = clockTime()
    val replayEnd = visibleUntil()
    val replayZoneLabel = displayZone.labelAt(replayTime)
    var chooseTimeZone by remember { mutableStateOf(false) }
    // The active pane selects the clock mode. Each product supplies its own eligible bars.
    // Custom windows fast-forward through raw bars to settle pending orders and risk.
    // Only exchange RTH discards out-of-session bars before matching.
    val stepRegular = regular && sourceFrame.seconds < Timeframe.DAY
    val executionRegular = stepRegular && session == null
    fun hasNext(from: Long) = products.any { it.moreAhead || it.next(from, executionRegular) != null }
    val canStep = !risk.failed && !risk.targetReached && hasNext(playhead?.plus(1) ?: startTime)

    fun orderBar(instrument: Instrument, regularOnly: Boolean): Candle? = series.getValue(instrument.symbol).mark
        ?.takeIf { it.timeMs == playhead && (!regularOnly || sourceFrame.seconds >= Timeframe.DAY || isRegularChartTime(instrument.symbol, it.timeMs, session)) }

    fun tradingBar(instrument: Instrument, regularOnly: Boolean): Candle =
        checkNotNull(orderBar(instrument, regularOnly)) {
            if (playhead == null) "请先播放或前进一步，再提交模拟订单" else "该品种在当前回放时刻没有可成交的 K 线"
        }

    fun useFinerHistory(frame: Timeframe, data: List<Candle>): Boolean {
        val sorted = data.sortedBy(Candle::timeMs)
        val end = visibleUntil()
        val index = lowerBound(sorted, end - frame.millis)
        val mark = sorted.getOrNull(index)?.takeIf { it.timeMs + frame.millis == end }
        if (mark == null) {
            message = "券商的 ${frame.label} 历史未覆盖当前回放时刻"
            return false
        }
        val active = series.getValue(spec.symbol)
        active.bars = sorted
        if (playhead != null) {
            active.mark = mark
            playhead = mark.timeMs
        }
        sourceFrame = frame
        message = null
        return true
    }
    val pendingBars = remember(revision, pendingSource, spec.symbol) {
        pendingSource?.let { history(spec.symbol, it) }.orEmpty()
    }
    LaunchedEffect(pendingSource, pendingBars) {
        val frame = pendingSource
        if (frame != null && pendingBars.size >= 2) {
            pendingSource = null
            if (useFinerHistory(frame, pendingBars)) requestedRegularChart?.let { chartSessions[it] = true }
            requestedRegularChart = null
        }
    }
    fun requestFinerHistory(frame: Timeframe, regularChart: String? = null) {
        playing = false
        watch(spec.symbol, frame)
        val cached = history(spec.symbol, frame)
        if (cached.size >= 2) {
            if (useFinerHistory(frame, cached) && regularChart != null) chartSessions[regularChart] = true
        } else {
            pendingSource = frame; requestedRegularChart = regularChart
            message = "正在向券商获取 ${frame.label} 历史…"
        }
    }
    // Validate all visible panes before changing any of them. Hidden panes keep their independent choices.
    fun updateLayout(
        next: ChartSplitLayout = layout, settings: ChartSyncSettings = sync, source: ChartSlot = slots.getValue(activeChart),
    ): Boolean {
        val ids = replayChartIds.take(next.count)
        val selected = if (source.id in ids) source else slots.getValue("main")
        val updated = ids.associateWith { id ->
            val slot = slots.getValue(id)
            if (id == selected.id) selected else slot.copy(
                symbol = if (settings.symbol) selected.symbol else slot.symbol,
                timeframe = if (settings.interval) selected.timeframe else slot.timeframe,
            )
        }
        for ((id, slot) in updated) {
            if (slot == slots[id]) continue
            if (!replayChartPeriodAvailable(slot.symbol, slot.timeframe, input.minuteReplay)) {
                message = "该品种的回放使用 1 分钟历史，请选择可用的图表周期"
                return false
            }
            if (isRegular(id)) {
                val error = chartSessionCandles(emptyList(), slot.symbol, slot.timeframe, true).second
                if (error != null) { message = error; return false }
            }
        }
        val changed = updated.any { (id, slot) -> slots[id] != slot }
        if (!settings.crosshair || next != layout || changed) link.clearCursor()
        if (next != layout || changed || settings.time != sync.time || settings.dateRange != sync.dateRange) {
            link.alignFrom(selected.id.takeIf { next.count > 1 && (settings.time || settings.dateRange) })
        }
        slots.putAll(updated)
        activeChart = selected.id
        layout = next
        sync = settings
        return true
    }
    fun changeFrame(id: String, frame: Timeframe) {
        val source = slots.getValue(id).copy(timeframe = frame)
        if (!updateLayout(source = source)) return
        pendingSource = null; requestedRegularChart = null
        val regularChart = (if (sync.interval) chartIds else listOf(id)).firstOrNull(::isRegular)
        val required = regularChart?.let { chartSessionSource(slots.getValue(it).symbol, frame, true) }
        if (required != null && sourceFrame != required) requestFinerHistory(required, regularChart)
        else if (frame.seconds < sourceFrame.seconds && sourceFrame.seconds % frame.seconds == 0) requestFinerHistory(frame)
        else message = null
    }
    fun loadAhead(requested: List<ReplaySeries>, requiredForStep: Boolean = false) {
        if (forwardJob?.isActive == true || minutePage == null) return
        // A full page of closed minutes must not exhaust the lookahead budget of a pending step.
        val limits = requested.associateWith { if (requiredForStep) REPLAY_MINUTE_BATCH else it.aheadLimit(visibleUntil()) }
            .filter { (product, limit) -> product.window != null && product.moreAhead && limit > 0 }
        if (limits.isEmpty()) return
        val activeRecord = recordId
        forwardJob = scope.launch {
            try {
                val pages = coroutineScope { limits.map { (product, limit) -> async {
                    val from = product.bars.last().timeMs + Timeframe.M1.millis
                    product to minutePage(product.instrument.symbol, from, requireNotNull(product.window).bounds.end, false, limit)
                } }.awaitAll() }
                ensureActive()
                if (recordId != activeRecord) return@launch
                for ((product, page) in pages) {
                    check(!page.hasMore || (page.candles.lastOrNull()?.timeMs ?: Long.MIN_VALUE) > product.bars.last().timeMs) {
                        "历史数据未向前推进，请重试"
                    }
                    product.append(page)
                    visibleReplayHistoryError(page.warnings.joinToString("；"))?.let { message = it }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                playing = false
                queuedStep = false
                seek = null
                message = failure.message ?: "下一批 1 分钟回放数据读取失败"
            } finally { if (recordId == activeRecord) forwardJob = null }
        }
    }

    fun loadEarlier(product: ReplaySeries) {
        val window = product.window ?: return
        val until = product.earlierUntil(visibleUntil()) ?: return
        if (minutePage == null) return
        playing = false
        queuedStep = false
        product.earlierNotice = "正在读取更早的回放 K 线…"
        product.earlierJob = scope.launch {
            try {
                val page = minutePage(product.instrument.symbol, window.bounds.start, until, true, REPLAY_MINUTE_BATCH)
                ensureActive()
                product.earlier = page.candles + product.earlier
                product.earlierExhausted = !page.hasMore
                product.earlierNotice = visibleReplayHistoryError(page.warnings.joinToString("；"))
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { product.earlierNotice = failure.message ?: "更早的回放 K 线读取失败" }
        }
    }

    fun realized(ledger: ReplayState) = ledger.trades.fold(0L) { sum, trade -> checkedAdd(sum, trade.pnlMicros) }
    fun floating(ledger: ReplayState, excluding: Instrument? = null) = ledger.positions
        .filterNot { it.symbol == excluding?.replayOrderSymbol }
        .fold(0L) { sum, position ->
            val product = byOrderSymbol.getValue(position.symbol)
            checkedAdd(sum, ledger.netPositionPnl(product.instrument, position, requireNotNull(product.mark).close))
        }

    fun closeAll(ledger: ReplayState, time: Long, reason: String, at: Instrument? = null, price: Long? = null): ReplayState {
        var closed = ledger.copy(pending = emptyList())
        for (position in ledger.positions) {
            val product = byOrderSymbol.getValue(position.symbol)
            val exit = price?.takeIf { at?.replayOrderSymbol == position.symbol } ?: requireNotNull(product.mark).close
            closed = closed.close(product.instrument, position, exit, time, reason)
        }
        return closed
    }

    fun accept(instrument: Instrument, proposed: ReplayState, sourceBar: Candle) {
        val before = state.forInstrument(instrument)
        val next = proposed.forInstrument(instrument)
        // A minute bar does not establish where the other markets were when its high or low occurred.
        val others = floating(proposed, instrument)
        val reconstructed = replaySoftStopAfterAdditions(instrument, riskConfig, risk, before, next, sourceBar, others)
        val softPrice = reconstructed?.price ?: replaySoftStopPrice(instrument, riskConfig, risk, before, next, sourceBar, others)
        val local = reconstructed?.state ?: next
        val checked = if (reconstructed == null) proposed else proposed.replaceInstrument(instrument, local)
        // Once flattened, later prices in this OHLC bar cannot affect the closed position.
        val bar = if (softPrice == null) sourceBar else sourceBar.copy(open = softPrice, high = softPrice, low = softPrice, close = softPrice)
        val checkedLedger = if (softPrice == null) checked else closeAll(checked, bar.timeMs, "每日软止损自动平仓", instrument, softPrice)
        val balance = checkedAdd(riskConfig.initialMicros, realized(checkedLedger))
        val equity = if (softPrice == null) local.closingEquity(instrument, riskConfig, bar.close, others) else balance
        var observedEquity = equity
        val wasDailyHit = risk.dailyLossHit
        val wasConsistencyHit = risk.consistencyHit
        risk = risk.observe(riskConfig, bar.timeMs, balance, equity)
        if (softPrice == null && local.index > before.index && local.positions.isNotEmpty()) {
            val worstFloating = local.positions.fold(others) { sum, position ->
                val price = if (position.side == Side.BUY) bar.low else bar.high
                checkedAdd(sum, local.netPositionPnl(instrument, position, price))
            }
            observedEquity = minOf(equity, checkedAdd(balance, worstFloating))
            risk = risk.observe(riskConfig, bar.timeMs, balance, observedEquity).copy(lastEquity = equity)
        }
        val softLocked = risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT
        var accepted = if (risk.failed || softLocked) checkedLedger.copy(pending = emptyList()) else checkedLedger
        if (softLocked && !risk.failed && accepted.positions.isNotEmpty()) {
            accepted = closeAll(accepted, bar.timeMs, "每日软止损自动平仓", instrument, bar.close)
            val settled = checkedAdd(riskConfig.initialMicros, realized(accepted))
            risk = risk.observe(riskConfig, bar.timeMs, settled, settled).copy(dailyLossHit = true)
        }
        val profitTrigger = replayProfitTrigger(instrument, riskConfig, risk, before, accepted.forInstrument(instrument),
            bar, floating(accepted, instrument))
        if (profitTrigger != null) {
            val reason = if (profitTrigger.kind == ReplayProfitKind.TARGET) "盈利目标自动平仓" else "一致性自动平仓"
            accepted = closeAll(accepted, bar.timeMs, reason, instrument, profitTrigger.price)
            val settled = checkedAdd(riskConfig.initialMicros, realized(accepted))
            risk = risk.observe(riskConfig, bar.timeMs, settled, settled).copy(
                targetReached = profitTrigger.kind == ReplayProfitKind.TARGET,
                consistencyHit = profitTrigger.kind == ReplayProfitKind.CONSISTENCY)
        }
        val tradeChanged = accepted.trades.size != state.trades.size
        val previousSample = equityPoints.lastOrNull()
        if (previousSample == null || tradeChanged || bar.timeMs == previousSample.timeMs || bar.timeMs - previousSample.timeMs >= 900_000L || risk.failed) {
            val sampled = if (risk.failed && next.index > state.index) observedEquity else risk.lastEquity
            val point = ReplayEquityPoint(bar.timeMs, sampled)
            if (previousSample?.timeMs == bar.timeMs) equityPoints[equityPoints.lastIndex] = point else equityPoints.add(point)
            if (equityPoints.size > 5_000) equityPoints.removeAt(0)
        }
        state = accepted
        if (softLocked && !wasDailyHit) message = "触及每日软止损：已自动平仓并撤销挂单，下一交易日前禁止开仓。"
        if (!risk.dailyLossHit && wasDailyHit) message = "新交易日开始，已解除每日软止损限制。"
        if (risk.consistencyHit && !wasConsistencyHit) message = "达到今日一致性盈利上限：已自动平仓并撤销挂单，下一交易日恢复开仓。"
        if (!risk.consistencyHit && wasConsistencyHit) message = "新交易日开始，已解除一致性开仓限制。"
        if (risk.failed) { playing = false; showFailure = true; message = if (risk.dailyFailure) "触及最大日亏损，考核失败。" else "触及最大总亏损，考核失败。" }
        else if (risk.targetReached) { playing = false; showSuccess = true; message = null; orderToConfirm = null; lineToConfirm = null }
        if (!risk.failed && !risk.targetReached && !softLocked && !risk.consistencyHit && profitTrigger == null) next.lastNotice?.let { message = it }
    }

    fun flattenBeforeOvernight() {
        if (state.positions.isEmpty() && state.pending.isEmpty()) return
        val product = products.firstOrNull { it.mark != null }
            ?: error("禁止过夜：没有可用的平仓 K 线")
        val time = playhead ?: startTime
        val closed = closeAll(state, time + sourceFrame.millis, "禁止过夜自动平仓")
        accept(product.instrument, closed, requireNotNull(product.mark).copy(timeMs = time))
        message = "禁止过夜：已按截止前最后一根可用 K 线收盘价平仓，并撤销挂单。"
    }

    fun match(product: ReplaySeries, bar: Candle) {
        val instrument = product.instrument
        val before = state.forInstrument(instrument)
        val others = floating(state, instrument)
        val pendingAtOpen = replaySinglePendingAtOpen(instrument, before, bar)
        val pendingProfitAtOpen = pendingAtOpen?.let { replayProfitAtOpen(instrument, riskConfig, risk, it, bar, others) } == true
        val nextIndex = before.index + 1
        fun acceptMatch(next: ReplayState, evaluation: Candle) {
            accept(instrument, state.replaceInstrument(instrument, next), evaluation)
            product.mark = bar
        }
        if (replayProfitAtOpen(instrument, riskConfig, risk, before, bar, others) || pendingProfitAtOpen) {
            val openingBar = bar.copy(high = bar.open, low = bar.open, close = bar.open)
            acceptMatch((if (pendingProfitAtOpen) requireNotNull(pendingAtOpen) else before).copy(index = nextIndex, lastNotice = null), openingBar)
            return
        }
        val softPrice = replaySoftStopBeforeAdvance(instrument, riskConfig, risk, before, bar, others)
        val pendingSoftPrice = pendingAtOpen?.let { replaySoftStopBeforeAdvance(instrument, riskConfig, risk, it, bar, others) }
        val triggerPrice = softPrice ?: pendingSoftPrice
        if (triggerPrice != null) {
            val triggerBar = bar.copy(open = triggerPrice, high = triggerPrice, low = triggerPrice, close = triggerPrice)
            val entry = if (softPrice == null) requireNotNull(pendingAtOpen) else before
            acceptMatch(entry.copy(index = nextIndex, lastNotice = null), triggerBar)
            return
        }
        val pendingProfitBeforeTp = pendingAtOpen?.let { replayProfitPrecedesTakeProfit(instrument, riskConfig, risk, it, bar, others) } == true
        val next = when {
            pendingProfitBeforeTp -> requireNotNull(pendingAtOpen).copy(index = nextIndex, lastNotice = null)
            replayProfitPrecedesTakeProfit(instrument, riskConfig, risk, before, bar, others) -> before.copy(index = nextIndex, lastNotice = null)
            else -> before.advance(instrument, bar)
        }
        acceptMatch(next, bar)
    }

    // Both fast-forward and ordinary stepping settle every timestamp in order.
    fun advanceThrough(first: Long, until: Long, target: Long? = null) {
        var from = first
        val result = runCatching {
            while (from <= until && !risk.failed && !risk.targetReached) {
                val upcoming = products.mapNotNull { product -> product.next(from, executionRegular)?.let { product to it } }
                val nextTime = upcoming.minOfOrNull { it.second.timeMs }?.takeIf { it <= until } ?: break
                if (target == null && session?.contains(nextTime) == false) {
                    beginSeek(nextTime)
                    break
                }
                val previous = playhead
                val action = if (previous != null && !riskConfig.allowOvernight &&
                    (state.positions.isNotEmpty() || state.pending.isNotEmpty()))
                    replayCutoffAction(previous + sourceFrame.millis, nextTime, nextTime + sourceFrame.millis, riskConfig.overnightCutoffMinutes)
                else ReplayCutoffAction.NONE
                if (action == ReplayCutoffAction.BEFORE_NEXT) {
                    flattenBeforeOvernight()
                    if (risk.failed || risk.targetReached) break
                }
                // A gap over the cutoff must be settled even when we stop before the next bar.
                if (target != null && nextTime >= target && session?.contains(nextTime) != false) {
                    landed = nextTime
                    focusRevision++
                    seek = null
                    break
                }
                for ((product, bar) in upcoming) {
                    if (bar.timeMs != nextTime) continue
                    match(product, bar)
                    if (risk.failed || risk.targetReached) break
                }
                landed = null
                playhead = nextTime
                started = true
                if (action == ReplayCutoffAction.AFTER_NEXT && !risk.failed && !risk.targetReached) flattenBeforeOvernight()
                from = nextTime + 1
            }
        }
        if (result.isFailure || risk.failed || risk.targetReached) {
            seek = null
            playing = false
            if (result.isFailure) message = result.exceptionOrNull()?.message ?: "回放撮合失败"
        } else if (!hasNext(from)) {
            playing = false
            if (seek != null) {
                message = "已到回放末尾，没有后续可用的时段数据"
                focusRevision++
            }
            seek = null
        } else if (target != null && seek != null) {
            // Raw pages can be entirely outside RTH. Keep a separate paging cursor.
            seekCursor = until + 1
        } else if (target == null && session != null && seek == null) {
            val next = products.mapNotNull { it.next(from, executionRegular)?.timeMs }.minOrNull()
            if (!session.contains(visibleUntil()) || next != null && !session.contains(next)) beginSeek(visibleUntil())
        }
    }

    fun step() {
        if (tab?.active == false || tab?.closeRequested == true) return
        if (selectedStep !in stepChoices) {
            playing = false
            message = "当前回放数据不支持所选图表周期的步长"
            return
        }
        val first = playhead?.plus(1) ?: startTime
        val electronic = !stepRegular && selectedStep.seconds in Timeframe.HOUR until Timeframe.DAY &&
            historyBroker?.descriptor?.environment?.isRithmicChartSource == true
        // Respect the earliest bucket boundary even if the active instrument has no bar or
        // another product closes earlier. Matching below uses the same per-product cursor.
        val targetTime = products.mapNotNull { product ->
            product.next(first, executionRegular)?.let { next ->
                replayStepThrough(next.timeMs, selectedStep, sourceFrame,
                    product.instrument.symbol, stepRegular, electronic && usesCmeElectronicSession(product.instrument.symbol), session)
            }
        }.minOrNull()
        val waiting = products.filter { it.moreAhead && (targetTime == null || it.bars.last().timeMs < targetTime) }
        if (waiting.isNotEmpty()) {
            queuedStep = !playing
            loadAhead(waiting, requiredForStep = true)
            return
        }
        val until = targetTime ?: run { playing = false; queuedStep = false; return }

        advanceThrough(first, until)
    }
    val manualStepEnabled = stepChoices.isNotEmpty() && canStep
    fun manualStep() {
        if (!manualStepEnabled || queuedStep || choosingDate || seek != null) return
        playing = false
        step()
    }
    val guide = LocalGuideAnchors.current
    var heldKey by remember(recordId, replayHoldKey) { mutableStateOf<Key?>(null) }
    val keyboardBlocked = !pageActive || tab?.closeRequested == true || choosingDate ||
            guide?.activeTarget != null || restartPrompt != null || confirmExit || switchTo != null ||
            orderToConfirm != null || lineToConfirm != null || recordsExpanded || report != null ||
            showIndicators ||
            editingIndicator != null || pineInputPick != null || chooseTimeZone
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, keyboardBlocked) {
        if (!windowFocused || keyboardBlocked) heldKey = null
    }
    fun replayKey(event: KeyEvent): Boolean {
        if (event.type == KeyEventType.KeyUp) {
            if (event.key != heldKey) {
                if (heldKey != null && replayHoldKey?.contains('+') == true) heldKey = null
                return false
            }
            heldKey = null
            return true
        }
        if (event.type != KeyEventType.KeyDown || keyboardBlocked) return false
        val chord = event.replayChord() ?: return false
        if (chord != "Space" && chord != replayHoldKey) return false
        // Ignore OS auto-repeat even when continuous stepping is disabled.
        if (heldKey == null) {
            heldKey = event.key
            manualStep()
        }
        return true
    }
    val repeatStep by rememberUpdatedState {
        if (!keyboardBlocked && !queuedStep && seek == null) manualStep()
    }
    LaunchedEffect(heldKey, replayHoldKey) {
        val key = heldKey ?: return@LaunchedEffect
        if (replayHoldKey == null || (key == Key.Spacebar && replayHoldKey != "Space")) return@LaunchedEffect
        delay(350)
        while (heldKey == key) {
            repeatStep()
            delay(100)
        }
    }
    val tailTimes = products.map { it.bars.last().timeMs to it.moreAhead }
    fun requestExit() {
        seek = null
        choosingDate = false
        playing = false
        queuedStep = false
        if (started || temporaryRecords.isNotEmpty()) confirmExit = true else onDismiss()
    }
    fun cancelExit() {
        confirmExit = false
        tab?.exitApplication = null
    }
    LaunchedEffect(pageActive, tab?.closeRequested) {
        if (!pageActive) {
            playing = false
            queuedStep = false
        } else if (tab?.closeRequested == true) {
            tab.closeRequested = false
            requestExit()
        }
    }
    LaunchedEffect(pageActive, playing, seek, speed, selectedStep, stepRegular, playhead, tailTimes) {
        if (!pageActive) return@LaunchedEffect
        if (playing && !canStep) playing = false
        if (playing && canStep && seek == null) {
            delay((1000.0 / speed).roundToLong().coerceAtLeast(50))
            step()
        }
    }
    LaunchedEffect(recordId) {
        if (session != null && playhead == null && canStep) beginSeek(startTime)
    }
    LaunchedEffect(pageActive, seek, seekCursor, tailTimes, recordId) {
        val target = seek ?: return@LaunchedEffect
        if (!pageActive || tab?.closeRequested == true || confirmExit) return@LaunchedEffect
        val first = seekCursor ?: playhead?.plus(1) ?: startTime
        val waiting = products.filter { it.moreAhead && it.bars.last().timeMs < first }
        if (waiting.isNotEmpty()) {
            if (minutePage == null) { seek = null; playing = false; message = "无法读取后续回放数据" }
            else loadAhead(waiting, requiredForStep = true)
            return@LaunchedEffect
        }
        // Wait for every symbol before settling the next shared timestamp.
        val boundary = products.filter { it.moreAhead }.minOfOrNull { it.bars.last().timeMs }
            ?: products.maxOf { it.bars.last().timeMs }
        val limit = products.mapNotNull { it.bars.getOrNull(lowerBound(it.bars, first) + 1999)?.timeMs }.minOrNull()
        advanceThrough(first, minOf(boundary, limit ?: boundary), target)
    }
    LaunchedEffect(tailTimes) {
        if (pageActive && queuedStep) { queuedStep = false; step() }
    }
    LaunchedEffect(started, playhead, tailTimes, recordId) {
        if (started) loadAhead(products.filter { it.bars.size - lowerBound(it.bars, replayEnd) in 1..100 })
    }
    fun checkOrderAllowed(instrument: Instrument, regularOnly: Boolean): Candle {
        require(seek == null && session?.contains(clockTime()) != false) { "当前不在自定义时段内" }
        val bar = tradingBar(instrument, regularOnly)
        require(landed == null || bar.timeMs + sourceFrame.millis == landed) { "请先推进一根 K 线再下单" }
        require(!risk.failed) { "已触及模拟回撤限额，不能新开仓" }
        require(!risk.targetReached) { "已达到盈利目标，不能新开仓" }
        require(!(risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT)) { "已触及每日软止损，下一交易日前禁止开仓" }
        require(!risk.consistencyHit) { "已达到今日一致性盈利上限，下一交易日前禁止开仓" }
        require(riskConfig.allowOvernight || !replayOvernightBlocked(bar.timeMs + sourceFrame.millis, riskConfig.overnightCutoffMinutes)) {
            "当前处于禁止过夜限制时段"
        }
        return bar
    }

    fun applyOrder(instrument: Instrument, bar: Candle, side: Side, kind: OrderKind, price: Long?,
        quantity: Long, stop: Long?, target: Long?): ReplayState {
        val marketable = kind == OrderKind.MARKET || kind == OrderKind.LIMIT && price != null &&
            if (side == Side.BUY) price >= bar.close else price <= bar.close
        return if (marketable) state.open(instrument, bar, side, quantity, stop, target)
        else state.enqueue(instrument, side, kind, quantity, price ?: error("请输入挂单价格"), stop, target, bar.close)
    }

    fun executeOrder(order: ReplayOrderIntent) {
        runCatching {
            val instrument = order.instrument
            val bar = checkOrderAllowed(instrument, order.regular)
            accept(instrument, applyOrder(instrument, bar, order.side, order.kind, order.price, order.quantity, order.stop, order.target), bar)
        }.onSuccess {
            started = true
            draftSymbol = null
            if (fullscreen) fullscreenTicket = false
        }.onFailure { message = it.message ?: "无法模拟下单" }
    }

    fun ticketInstrument(instrument: Instrument) =
        if (instrument.isContinuous && instrument.executionSymbol == null) instrument.copy(isContinuous = false) else instrument

    fun quoteFor(instrument: Instrument, regularOnly: Boolean): Quote? =
        orderBar(instrument, regularOnly)?.let { Quote(it.close, it.close, it.timeMs) }

    val chartOrders = remember(state.pending, replayTime) { state.pending.map { order ->
        PendingOrder("replay-order-${order.id}", OrderRequest(order.symbol, order.side, order.kind,
            order.quantity, order.price, order.stop, order.target), createdAtMs = replayTime, editable = true, protectionEditable = true)
    } }
    val snapshot = AccountSnapshot("replay", 0, positions = state.positions, orders = chartOrders)
    fun priced(instrument: Instrument, regularOnly: Boolean) = replayTicket(
        ticketInstrument(instrument), quoteFor(instrument, regularOnly), draftFor(instrument),
        editorFor(instrument).terms, snapshot,
    )

    fun requestOrder(instrument: Instrument, regularOnly: Boolean) {
        runCatching {
            checkOrderAllowed(instrument, regularOnly)
            val ticket = priced(instrument, regularOnly)
            val order = requireNotNull(ticket.order) { ticket.error ?: "请输入有效数量和价格" }
            ReplayOrderIntent(instrument, regularOnly, order.side, order.kind, order.entryPrice,
                order.lotsHundredths, order.stopLoss, order.takeProfit)
        }.onSuccess { order ->
            message = null; playing = false
            if (input.skipConfirmation) executeOrder(order) else orderToConfirm = order
        }.onFailure { message = it.message ?: "无法模拟下单" }
    }

    fun pendingId(id: String): Long = id.removePrefix("replay-order-").toLongOrNull() ?: error("模拟挂单不存在")
    fun pendingPreview(instrument: Instrument, regularOnly: Boolean, id: String, price: Long, sl: Long?, tp: Long?): OrderPreview = runCatching {
        state.modifyPending(instrument, pendingId(id), price, sl, tp, tradingBar(instrument, regularOnly).close)
        OrderPreview(price)
    }.getOrElse { OrderPreview(null, errors = listOf(it.message ?: "模拟挂单修改无效")) }

    fun previewOrder(instrument: Instrument, regularOnly: Boolean, order: OrderRequest): OrderPreview = runCatching {
        val bar = checkOrderAllowed(instrument, regularOnly)
        val price = order.entryPrice ?: bar.close
        applyOrder(instrument, bar, order.side, order.kind, price, order.lotsHundredths, order.stopLoss, order.takeProfit)
        OrderPreview(price, feesKnown = false, marginKnown = false)
    }.getOrElse { OrderPreview(null, errors = listOf(it.message ?: "模拟订单无效")) }

    fun orderFromDrawing(instrument: Instrument, regularOnly: Boolean, drawing: com.unitrading.chart.drawing.Drawing) {
        panelOpen = true; sideTab = 0; playing = false
        runCatching {
            val order = com.unitrading.chart.drawing.positionDrawingOrder(drawing, ticketInstrument(instrument),
                requireNotNull(quoteFor(instrument, regularOnly)) { "请先播放到该品种有 K 线的时刻" })
            val preview = previewOrder(instrument, regularOnly, order)
            require(preview.valid) { preview.errors.firstOrNull() ?: "模拟订单无效" }
            ReplayOrderIntent(instrument, regularOnly, order.side, order.kind, order.entryPrice, order.lotsHundredths, order.stopLoss, order.takeProfit)
        }.onSuccess { order ->
            message = null; orderToConfirm = order
        }.onFailure { message = it.message ?: "无法从绘图创建模拟挂单" }
    }

    fun editDraft(instrument: Instrument, draft: OrderDraft) {
        updateDraft(instrument, draft)
        draftSymbol = instrument.symbol
    }

    fun updateLeg(instrument: Instrument, stop: Boolean, price: String?) {
        val editor = editorFor(instrument)
        editor.terms = if (stop) editor.terms.copy(sl = TicketUnit.PRICE, stop = "")
            else editor.terms.copy(tp = TicketUnit.PRICE, target = "")
        val next = draftFor(instrument).withProtectionPrice(stop, price.orEmpty())
        editDraft(instrument, if (price != null) next else next.withProtectionEnabled(instrument, null, stop, false))
    }

    fun openDraft(instrument: Instrument, draft: OrderDraft) {
        playing = false
        sideTab = 0
        panelOpen = true
        editDraft(instrument, draft)
        if (fullscreen) fullscreenTicket = true
        message = null
    }

    fun executeLine(intent: ReplayLineIntent) {
        val (instrument, regularOnly, action) = intent
        runCatching {
            when (action) {
                is LineAction.ClosePosition -> {
                    val bar = tradingBar(instrument, regularOnly)
                    accept(instrument, state.close(instrument, action.position, bar.close, bar.timeMs, "手动平仓"), bar)
                }
                is LineAction.CancelOrder -> state = state.copy(pending = state.pending.filterNot { "replay-order-${it.id}" == action.order.id })
                is LineAction.RemoveProtection -> state = state.protect(instrument, action.position, tradingBar(instrument, regularOnly).close,
                    if (action.stop) null else action.position.stopLoss, if (action.stop) action.position.takeProfit else null)
                is LineAction.RemovePendingProtection -> state = state.modifyPending(instrument, pendingId(action.order.id), action.order.request.entryPrice ?: error("挂单价格无效"),
                    if (action.stop) null else action.order.request.stopLoss, if (action.stop) action.order.request.takeProfit else null, tradingBar(instrument, regularOnly).close)
                is LineAction.RemoveDraftProtection -> updateLeg(instrument, action.stop, null)
                LineAction.SubmitDraft -> requestOrder(instrument, regularOnly)
                LineAction.CloseDraft -> draftSymbol = null
                LineAction.EditDraftQuantity -> Unit
            }
        }.onFailure { message = it.message }
    }

    fun requestLine(instrument: Instrument, regularOnly: Boolean, action: LineAction) {
        val intent = ReplayLineIntent(instrument, regularOnly, action)
        if (!input.skipConfirmation && (action is LineAction.ClosePosition || action is LineAction.CancelOrder)) {
            playing = false; lineToConfirm = intent
        } else executeLine(intent)
    }

    fun chartActions(instrument: Instrument, regularOnly: Boolean, id: String): ChartOrderActions {
        fun modifyPending(order: PendingOrder, price: Long, sl: Long?, tp: Long?) {
            runCatching { state.modifyPending(instrument, pendingId(order.id), price, sl, tp, tradingBar(instrument, regularOnly).close) }
                .onSuccess { state = it; message = null }.onFailure { message = it.message }
        }
        fun modifyProtection(position: Position, sl: Long?, tp: Long?) {
            runCatching { state.protect(instrument, position, tradingBar(instrument, regularOnly).close, sl, tp) }
                .onSuccess { state = it; message = null }.onFailure { message = it.message }
        }
        val ticket = priced(instrument, regularOnly)
        val terms = editorFor(instrument).terms
        return ChartOrderActions(
            estimateDraft = { proposed ->
                try {
                    val moved = terms.copy(
                        sl = if (proposed.stopLoss != ticket.chart?.stopLoss) TicketUnit.PRICE else terms.sl,
                        tp = if (proposed.takeProfit != ticket.chart?.takeProfit) TicketUnit.PRICE else terms.tp,
                    )
                    val estimate = if (!moved.active) proposed else moved.price(proposed, ticketInstrument(instrument),
                        instrument.currency, quoteFor(instrument, regularOnly), AccountRiskRule(), snapshot, false, null)
                    estimate to previewOrder(instrument, regularOnly, estimate)
                } catch (e: IllegalArgumentException) {
                    proposed.copy(lotsHundredths = 0) to OrderPreview(null, errors = listOf(e.message ?: "无法计算订单预览"))
                }
            },
            onDraftEntry = { price -> editDraft(instrument, draftFor(instrument).copy(entry = instrument.formatPrice(price))) },
            onDraftProtection = { isStop, price ->
                updateLeg(instrument, isStop, instrument.formatPrice(price))
            }, editPending = true,
            estimatePending = { orderId, price ->
                state.pending.firstOrNull { "replay-order-${it.id}" == orderId }
                    ?.let { pendingPreview(instrument, regularOnly, orderId, price, it.stop, it.target) } ?: OrderPreview(null)
            },
            onPendingEntry = { order, price -> modifyPending(order, price, order.request.stopLoss, order.request.takeProfit) },
            editPendingProtection = true,
            estimatePendingProtection = { orderId, sl, tp ->
                state.pending.firstOrNull { "replay-order-${it.id}" == orderId }
                    ?.let { pendingPreview(instrument, regularOnly, orderId, it.price, sl, tp) } ?: OrderPreview(null)
            },
            onPendingProtection = { order, sl, tp -> order.request.entryPrice?.let { modifyPending(order, it, sl, tp) } },
            onProtection = ::modifyProtection,
            breakEvenPrice = { position -> state.breakEvenPrice(instrument, position) },
            onMoveStopToEntry = { position, stop ->
                if (position in state.positions) modifyProtection(position, stop, position.takeProfit)
                else message = "模拟仓位或止损/止盈已更新，请重新选择"
            },
            onLineAction = { requestLine(instrument, regularOnly, it) }, addPositionProtection = true, removeProtection = true,
            addProtection = true, draftQuantity = draftFor(instrument).quantity,
            onDraftQuantity = { editDraft(instrument, draftFor(instrument).copy(quantity = it)) },
            inlineDraftQuantity = terms.risk == null, directDraftSubmit = true,
            entryKinds = OrderKind.entries.toSet(), entryLots = if (terms.risk == null) instrument.parseQuantity(draftFor(instrument).quantity) else ticket.order?.lotsHundredths,
            onEntryOrder = { side, kind, price ->
                activeChart = id
                openDraft(instrument, OrderDraft(side, kind, draftFor(instrument).quantity,
                    price?.takeUnless { kind == OrderKind.MARKET }?.let(instrument::formatPrice).orEmpty()))
            },
            positionPnlOverride = { position, quote ->
                runCatching {
                    val exit = if (position.side == Side.BUY) quote.bid else quote.ask
                    state.positionGrossPnl(instrument, position, exit)
                }.getOrNull()
            },
            positionGrossAtExit = { position, exit ->
                runCatching { state.positionGrossPnl(instrument, position, exit) }.getOrNull()
            },
            positionExitPnlOverride = { position, quantity, exit ->
                runCatching {
                    val closedLots = minOf(quantity, position.lotsHundredths)
                    val entryFee = if (closedLots == position.lotsHundredths) position.entryFeeMicros
                        else multiplyDivide(position.entryFeeMicros, closedLots, 1, position.lotsHundredths)
                    checkedAdd(state.positionGrossPnl(instrument, position, exit, closedLots),
                        -checkedAdd(entryFee, commission(instrument, closedLots)))
                }.getOrNull()
            },
        )
    }
    val ticketSpec = ticketInstrument(spec)
    val replayQuote = quoteFor(spec, regular)
    val editor = editorFor(spec)
    val ticket = priced(spec, regular)
    val draftPreview = ticket.order?.let { previewOrder(spec, regular, it) }
        ?: ticket.error?.let { OrderPreview(null, errors = listOf(it)) }
    val desktopTicket = !phone && (tablet || LocalChartPlatform.current == ChartPlatform.DESKTOP)
    val window = LocalWindowInfo.current.containerSize
    val presentation = LocalTabletPresentation.current
    val floatingTicket = tablet && presentation?.floating == true && sideTab == 0 && panelOpen
    val portraitTicket = tablet && !floatingTicket && (presentation?.portrait ?: (window.height > window.width)) &&
        sideTab == 0 && panelOpen

    val wideReplay = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() >= 1360.dp }
    @Composable fun replayOrderPanel(modifier: Modifier, close: () -> Unit) {
        val closeTag = if (fullscreen) "fullscreen-ticket-close" else "replay-order-collapse"
        CompositionLocalProvider(LocalTicketEditor provides editor, LocalDesktopTicketCloseTag provides closeTag, LocalTouchTicket provides tablet) {
            Box(modifier.testTag("replay-order-ticket")) {
                OrderTicket(ticketSpec, replayQuote, BrokerCapabilities(hedging = false), draft,
                    onDraft = { editDraft(spec, it) }, preview = draftPreview, busy = replayQuote == null,
                    onSubmit = { requestOrder(spec, regular) }, modifier = Modifier.fillMaxWidth(),
                    capacity = ticket.capacity, brackets = editor.terms.brackets(editor.saved, ticketSpec),
                    bracketOrder = ticket.order, skipConfirmation = input.skipConfirmation,
                    accountName = editor.account.name, platformName = editor.account.name,
                    showPriceExplanation = false, showEstimates = false,
                    floating = desktopTicket || fullscreen, compactFloating = phone,
                    onClose = close, closeLabel = "收起下单面板",
                    closeTag = closeTag)
            }
        }
    }
    fun closedTrades(ledger: ReplayState) = ledger.trades.mapIndexed { index, trade ->
        val p = trade.position
        ClosedTrade("replay-trade-$index", p.id, p.symbol, p.side, p.lotsHundredths, p.entryPrice, trade.exit,
            p.openedAtMs, trade.exitTimeMs, trade.pnlMicros, trade.reason)
    }
    val historyTrades = remember(state.trades) { closedTrades(state) }
    fun currentRecord(status: String = if (risk.failed) "失败" else if (risk.targetReached) "已达成" else "进行中",
        ledger: ReplayState = state): ReplayRecord {
        val equity = runCatching { checkedAdd(riskConfig.initialMicros, checkedAdd(realized(ledger), floating(ledger))) }.getOrNull()
        val finalEquity = if (risk.failed && ledger === state) equityPoints.lastOrNull()?.equityMicros ?: equity else equity
        val samples = listOf(ReplayEquityPoint(startTime, riskConfig.initialMicros)) + equityPoints
        val completedSamples = if (finalEquity == null) samples else
            samples.dropLastWhile { it.timeMs == replayTime } + ReplayEquityPoint(replayTime, finalEquity)
        return ReplayRecord(recordId, products.joinToString(" ＋ ") { it.instrument.symbol }, input.instrument.currency, riskConfig.initialMicros,
            Clock.System.now().toEpochMilliseconds(), closedTrades(ledger), status, replayTime, finalEquity,
            completedSamples, input.instrument.priceDecimals, description, startedAtMs = startTime,
            tradePriceDecimals = if (multiProduct) byOrderSymbol.mapValues { it.value.instrument.priceDecimals } else emptyMap())
    }
    LaunchedEffect(started, historyTrades, riskConfig.initialMicros, recordId, showSuccess, showFailure, currentRecordDeleted, completionFinalized) {
        if (started && !showSuccess && !showFailure && !currentRecordDeleted && !completionFinalized && historyTrades.isNotEmpty() && records != null) {
            runCatching { records.save(currentRecord()) }.onFailure { message = "回放记录保存失败：${it.message ?: "请检查存储"}" }
        }
    }
    fun restartReplay() {
        seek = null; seekCursor = null; landed = null; choosingDate = false
        forwardJob?.cancel()
        forwardJob = null
        playing = false; queuedStep = false; started = false
        for (product in products) product.reset(initialMark?.takeIf { product.instrument == input.instrument })
        playhead = initialMark?.timeMs
        sourceFrame = initialFrame
        state = ReplayState(0)
        pendingSource = null; requestedRegularChart = null
        risk = ReplayRiskState.initial(riskConfig)
        equityPoints.clear(); description = ""; showFailure = false; showSuccess = false; message = null; currentRecordDeleted = false; completionFinalized = false
        restartPrompt = null; restartError = null
        drafts.clear(); editors.clear(); draftSymbol = null; fullscreenTicket = false; orderToConfirm = null; lineToConfirm = null
        recordId = "${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
    }
    fun restartWithRecord(save: Boolean) {
        runCatching {
            if (!completionFinalized) {
                val settled = closeAll(state, replayTime, "重新开始回放平仓")
                if (save) requireNotNull(records).save(currentRecord(if (risk.failed) "失败" else "已结束", settled))
                else records?.delete(recordId)
            }
        }.onSuccess { restartReplay() }
            .onFailure { restartError = it.message ?: "处理回放记录失败" }
    }
    fun finishReplay(after: () -> Unit) {
        if (records == null || historyTrades.isEmpty() || currentRecordDeleted || completionFinalized) { after(); return }
        runCatching { records.save(currentRecord("已结束")) }.onSuccess { after() }
            .onFailure {
                if (confirmExit) cancelExit()
                message = "回放记录保存失败：${it.message ?: "请检查存储"}"
            }
    }
    val openExecutions = remember(state.positions) { state.positions.map { p ->
        Execution("replay-execution-${p.id}", p.symbol, p.side, p.lotsHundredths, p.entryPrice, p.openedAtMs, p.id)
    } }
    val realizedPnl = remember(state.trades) { runCatching { realized(state) }.getOrNull() }
    val floatingPnl = runCatching { floating(state) }.getOrNull()
    val jumpZone = TimeZone.of(displayZone.zoneId)
    fun jumpDate(time: Long) = Instant.fromEpochMilliseconds(time).toLocalDateTime(jumpZone).date
    val earliest = jumpDate(replayTime).plus(1, DateTimeUnit.DAY)
    val latest = jumpDate(products.maxOf { it.window?.bounds?.end?.minus(1) ?: it.bars.last().timeMs })
    if (pageActive && choosingDate) ReplayCalendarDialog(earliest.toString(), earliest..latest, { choosingDate = false }, "跳转日期（只能向后）") { date ->
        choosingDate = false
        val target = replayDateRange(date, date, displayZone)?.start
        if (target != null && target > clockTime()) beginSeek(target) else message = "请选择当前回放时间之后的有效日期"
    }
    if (pageActive && seek != null) ReplayPrompt(onDismissRequest = {}, title = { Text("正在快进") },
        text = { Text("已处理至 ${crosshairTimeLabel(replayTime, sourceFrame, displayZone.zoneId, language)} · 持续执行撮合和风控") },
        confirmButton = { ReplayAction(onClick = { playing = false; seek = null }) { Text("停止快进") } })
    @Composable
    fun RowScope.replayClockActions() {
        Column(if (fullscreen || !panelOpen) Modifier.widthIn(max = 192.dp) else Modifier.weight(1f)) {
            Text(crosshairTimeLabel(replayTime, sourceFrame, displayZone.zoneId, language),
                Modifier.guideAnchor(GuideTarget.REPLAY_CLOCK).testTag("replay-clock"),
                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = TradingColors.Ink, maxLines = 1)
            Text("$replayZoneLabel · ${spec.symbol}", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        IconButton(onClick = { chooseTimeZone = true }, modifier = Modifier.size(36.dp).testTag("replay-clock-zone")) {
            Icon(AppIcons.Language, "回放时区", Modifier.size(18.dp))
        }
        if (chooseTimeZone) ChartTimeZoneDialog("回放时区", displayZone, replayTime, "replay-timezone",
            onDismiss = { chooseTimeZone = false }, onSelect = selectDisplayZone)
        ActionIcon(AppIcons.Close, "关闭回放", "replay-close", modifier = Modifier.size(36.dp), iconSize = 18.dp) {
            requestExit()
        }
    }
    @Composable
    fun replayControls(modifier: Modifier, dragModifier: Modifier = Modifier) {
        Surface(modifier.testTag("replay-controls"),
            shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surface,
            shadowElevation = if (floatingReplayControls) 2.dp else 0.dp,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            val colors = MaterialTheme.colorScheme
            var speedMenu by remember { mutableStateOf(false) }
            var periodMenu by remember { mutableStateOf(false) }
            val buttonSize = if (tablet) 48.dp else 40.dp
            val speeds = listOf(10.0, 7.0, 5.0, 3.0, 2.0, 1.0, .5, .3, .2, .1)
            fun speedLabel(value: Double) = if (value >= 1) "${value.toInt()}x" else "${value}x"
            fun stepLabel(frame: Timeframe) = when {
                frame.seconds % Timeframe.DAY == 0 -> "${frame.seconds / Timeframe.DAY}天"
                frame.seconds % Timeframe.HOUR == 0 -> "${frame.seconds / Timeframe.HOUR}小时"
                frame.seconds % Timeframe.MINUTE == 0 -> "${frame.seconds / Timeframe.MINUTE}分"
                else -> "${frame.seconds}秒"
            }
            BoxWithConstraints {
                val actionWidth = if (tablet) 44.dp else 36.dp
                val leadingSpace = if (floatingReplayControls || replayControlsCollapsed) 0.dp
                    else minOf(actionWidth * 2f, maxWidth / 4f)
                Row(modifier = if (floatingReplayControls) Modifier else Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (floatingReplayControls) Arrangement.Start else Arrangement.Center) {
                    if (leadingSpace > 0.dp) Spacer(Modifier.width(leadingSpace))
                    if (floatingReplayControls) {
                        Box(dragModifier.size(width = 20.dp, height = 40.dp).testTag("replay-controls-drag"), contentAlignment = Alignment.Center) {
                            Icon(AppIcons.DragIndicator, "拖动回放控制栏", Modifier.size(16.dp), tint = TradingColors.Muted)
                        }
                    }
                    if (!replayControlsCollapsed) Box(Modifier.weight(1f, fill = false).padding(horizontal = 6.dp, vertical = 3.dp), contentAlignment = Alignment.Center) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (tablet) 4.dp else 2.dp)) {
                            TextButton(onClick = { playing = false; queuedStep = false; restartPrompt = ReplayRestartPrompt.WARNING },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant), shape = RoundedCornerShape(7.dp),
                                modifier = Modifier.height(buttonSize).guideAnchor(GuideTarget.REPLAY_RESTART).testTag("replay-reset"),
                                contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) {
                                Icon(AppIcons.RestartAlt, null, Modifier.size(if (tablet) 22.dp else 19.dp))
                                Spacer(Modifier.width(4.dp)); Text("重新开始", maxLines = 1)
                            }
                            TextButton(onClick = { playing = false; queuedStep = false; choosingDate = true },
                                enabled = canStep && earliest <= latest && seek == null,
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant), shape = RoundedCornerShape(7.dp),
                                modifier = Modifier.height(buttonSize).testTag("replay-jump-date"),
                                contentPadding = PaddingValues(horizontal = 8.dp)) {
                                Icon(AppIcons.Calendar, null, Modifier.size(if (tablet) 22.dp else 19.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("跳转日期", maxLines = 1)
                            }
                            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 4.dp), color = colors.outlineVariant)
                            FilledIconButton(onClick = { queuedStep = false; playing = !playing },
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = TradingColors.Brand, contentColor = TradingColors.OnBrand),
                                enabled = stepChoices.isNotEmpty() && canStep,
                                modifier = Modifier.size(buttonSize).guideAnchor(GuideTarget.REPLAY_PLAY).testTag("replay-play")) {
                                Icon(if (playing) AppIcons.Pause else AppIcons.PlayArrow, if (playing) "暂停" else "播放", Modifier.size(if (tablet) 24.dp else 21.dp))
                            }
                            ActionIcon(AppIcons.ChevronRight, if (phone) "前进一步" else "前进一步（空格）",
                                "replay-next", Modifier.size(buttonSize), enabled = manualStepEnabled,
                                iconSize = if (tablet) 24.dp else 21.dp, onClick = ::manualStep)
                            Box {
                                TextButton(onClick = { speedMenu = true }, modifier = Modifier.height(buttonSize)
                                    .guideAnchor(GuideTarget.REPLAY_PACE).testTag("replay-speed-menu"),
                                    contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) { Text(speedLabel(speed), fontWeight = FontWeight.SemiBold) }
                                WorkspaceDropdown(speedMenu, { speedMenu = false }, modifier = Modifier.widthIn(min = 220.dp).heightIn(max = if (tablet) 560.dp else 500.dp)) {
                                    speeds.forEach { value ->
                                        val detail = if (value >= 1) "每1秒更新${value.toInt()}次" else "约每${(1.0 / value * 10).roundToLong() / 10.0}秒更新1次"
                                        WorkspaceMenuItem(text = { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(speedLabel(value), fontWeight = if (speed == value) FontWeight.SemiBold else FontWeight.Normal)
                                            Text(detail, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                        } }, onClick = { speed = value; speedMenu = false },
                                            modifier = Modifier.heightIn(min = if (tablet) 48.dp else 40.dp).testTag("replay-speed-${if (value >= 1) value.toInt().toString() else value.toString()}"),
                                            checked = speed == value, trailingIcon = if (speed == value) ({ Icon(AppIcons.Check, "当前速度", Modifier.size(18.dp)) }) else null)
                                    }
                                }
                            }
                            Box {
                                // A dismissed menu can leave its trigger focused. Space still belongs to replay.
                                TextButton(onClick = { periodMenu = true }, modifier = Modifier.height(buttonSize)
                                    .onFocusChanged { if (!it.isFocused && heldKey == Key.Spacebar) heldKey = null }
                                    .onPreviewKeyEvent { event ->
                                        !periodMenu && event.key == Key.Spacebar && replayKey(event)
                                    }.testTag("replay-period-menu"),
                                    contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) { Text(stepLabel(selectedStep), fontWeight = FontWeight.SemiBold) }
                                WorkspaceDropdown(periodMenu, { periodMenu = false }, modifier = Modifier.widthIn(min = 220.dp).heightIn(max = if (tablet) 560.dp else 500.dp)) {
                                    val options = replayStepCandidates(shortestFrame)
                                    options.forEach { frame ->
                                        val canLoadSecond = frame == Timeframe.ofSeconds(1) && input.secondHistory && sourceFrame.seconds > 1
                                        val available = frame in stepChoices || canLoadSecond
                                        WorkspaceMenuItem(text = { Text(stepLabel(frame) + if (available) "" else " · 不可用") },
                                            onClick = { stepFrame = frame; autoStep = false; periodMenu = false; if (canLoadSecond) requestFinerHistory(frame) }, enabled = available,
                                            modifier = Modifier.heightIn(min = if (tablet) 48.dp else 40.dp).testTag("replay-step-${frame.id}"),
                                            checked = selectedStep == frame, trailingIcon = if (selectedStep == frame) ({ Icon(AppIcons.Check, "当前更新周期", Modifier.size(18.dp)) }) else null)
                                    }
                                    HorizontalDivider()
                                    WorkspaceMenuItem(text = { Text("自动选择周期") }, onClick = { autoStep = !autoStep },
                                        trailingIcon = { CompactSwitch(checked = autoStep, onCheckedChange = { autoStep = it }, modifier = Modifier.testTag("replay-auto-step")) })
                                }
                            }
                        }
                    }
                    ActionIcon(if (replayControlsCollapsed) AppIcons.ChevronRight else AppIcons.ChevronLeft,
                        if (replayControlsCollapsed) "展开回放控制栏" else "收起回放控制栏", "replay-controls-collapse",
                        modifier = Modifier.size(if (tablet) 44.dp else 36.dp).guideAnchor(GuideTarget.REPLAY_CONTROLS), iconSize = 18.dp) {
                        replayControlsCollapsed = !replayControlsCollapsed
                    }
                    ActionIcon(if (floatingReplayControls) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                        if (floatingReplayControls) "停靠回放控制栏" else "浮动回放控制栏", "replay-controls-float",
                        modifier = Modifier.size(if (tablet) 44.dp else 36.dp), iconSize = 18.dp) {
                        floatingReplayControls = !floatingReplayControls
                    }
                }
            }
        }
    }
    ReplayWindow(tab, fullscreen) {
    // Child controls opt in separately so text fields and dialogs retain normal keyboard input.
    val workspaceFocus = remember { FocusRequester() }
    var workspaceFocused by remember { mutableStateOf(false) }
    LaunchedEffect(pageActive, fullscreen, confirmExit, tab?.detached) { if (pageActive && !confirmExit) workspaceFocus.requestFocus() }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = pageActive && fullscreen,
        onBackCompleted = { setFullscreen(false) })
    Column(Modifier.fillMaxSize().focusRequester(workspaceFocus).onFocusChanged { if (workspaceFocused && !it.isFocused) heldKey = null
            workspaceFocused = it.isFocused }
        .onPreviewKeyEvent { event ->
            if (drawings.inlineText != null || (event.key == Key.Escape && drawings.capturesEscape)) return@onPreviewKeyEvent false
            if (fullscreen && event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                setFullscreen(false); true
            } else workspaceFocused && replayKey(event)
        }.focusable().padding(horizontal = if (tablet || fullscreen) 0.dp else 4.dp, vertical = if (tablet || fullscreen) 0.dp else 2.dp)) {
        visibleReplayHistoryError(historyError)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("replay-history-error")) }
        Box(Modifier.fillMaxWidth().weight(1f).then(if (fullscreen) Modifier.testTag("replay-fullscreen-workspace") else Modifier)) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 12.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        ChartToolbar(spec, input.instruments, { sym ->
                            if (sym != spec.symbol) {
                                if (sym in series) {
                                    if (updateLayout(source = slots.getValue(activeChart).copy(symbol = sym))) message = null
                                } else if (started) { playing = false; switchTo = sym } else changeSymbol(sym)
                            }
                        }, chartFrame, { changeFrame(activeChart, it) }, intervals.copy(range = null), emptyList(), ChartToggle("指标 ${indicatorSettings.indicators.size}", true) {
                            openPaneIndicators(activeChart)
                        },
                            Modifier.weight(1f), additionalControls = {
                                ChartToolbarChip(onClick = { showHistory = !showHistory }, modifier = Modifier.testTag("replay-history-toggle"),
                                    label = { Text("历史订单", maxLines = 1) }, leadingIcon = { Icon(AppIcons.History, null, Modifier.size(18.dp)) },
                                    colors = AssistChipDefaults.assistChipColors(containerColor = if (showHistory) MaterialTheme.colorScheme.secondaryContainer else toolbarSurface(MaterialTheme.colorScheme.surfaceContainerHigh)),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                                Box(Modifier.guideAnchor(GuideTarget.REPLAY_LAYOUT)) {
                                    ChartLayoutMenu(layout, sync, { updateLayout(settings = it) }) { updateLayout(next = it) }
                                }
                                ChartSessionControls(if (regular) ChartSession.REGULAR else ChartSession.ELECTRONIC, session) { selected ->
                                    pendingSource = null; requestedRegularChart = null
                                    val nextRegular = selected == ChartSession.REGULAR
                                    val unavailable = if (nextRegular) chartSessionCandles(emptyList(), spec.symbol, Timeframe.M1, true).second else null
                                    if (unavailable != null) message = unavailable
                                    else if (nextRegular && chartFrame.seconds > Timeframe.DAY) message = "多日周期暂不支持常规时段"
                                    else if (nextRegular && sourceFrame != chartSessionSource(spec.symbol, chartFrame, true)) {
                                        requestFinerHistory(chartSessionSource(spec.symbol, chartFrame, true), activeChart)
                                    } else { chartSessions[activeChart] = nextRegular; message = null }
                                }
                                ChartToolbarChip(onClick = { setFullscreen(!fullscreen) }, modifier = Modifier.testTag("replay-fullscreen"),
                                    label = { Text(if (fullscreen) "退出全屏" else "图表全屏", maxLines = 1) },
                                    leadingIcon = { Icon(if (fullscreen) AppIcons.FullscreenExit else AppIcons.Fullscreen, null, Modifier.size(18.dp)) },
                                    colors = AssistChipDefaults.assistChipColors(
                                        containerColor = toolbarSurface(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .94f)),
                                        labelColor = MaterialTheme.colorScheme.onSurface,
                                        leadingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            }, singleRow = true, phoneWheel = phone)
                        if (fullscreen || !panelOpen || portraitTicket || floatingTicket) replayClockActions()
                    }
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (!fullscreen && (!tablet || drawings.toolbarOpen)) DrawingToolbar(drawings, indicatorSettings.indicators.size,
                        { scope.launch { indicatorController.apply(IndicatorSettings()) } },
                        historyVisible = showHistory, onHistoryChange = { showHistory = it })
                    ChartSplitWorkspace(layout, activeChart, { id, cellModifier ->
                        val product = seriesFor(id)
                        val instrument = product.instrument
                        val window = product.window
                        val frame = slots.getValue(id).timeframe
                        val synchronization = if (layout.count > 1) remember(link, id, sync) {
                            ChartPaneSynchronization(link, id, sync)
                        } else null
                        val cellDrawings = drawingsFor(id)
                        val pane = panes.forSlot(id)
                        val cellController = pane.indicators
                        val cellSettings by key(cellController) { cellController.settings.collectAsState() }
                        LaunchedEffect(cellController) { cellController.restorePine() }
                        if (undoBySlot[id]?.first !== cellDrawings) {
                            undoBySlot[id] = cellDrawings to ChartUndoCoordinator(cellController, cellDrawings, pane.layers, scope)
                        }
                        val cellRegular = isRegular(id)
                        val electronic = !cellRegular && frame.seconds in Timeframe.HOUR until Timeframe.DAY &&
                            historyBroker?.descriptor?.environment?.isRithmicChartSource == true && usesCmeElectronicSession(instrument.symbol)
                        val useSource = frame.seconds >= sourceFrame.seconds && frame.seconds % sourceFrame.seconds == 0 &&
                            (frame.seconds < Timeframe.DAY || frame == sourceFrame || cellRegular && frame.seconds == Timeframe.DAY) &&
                            (!electronic || Timeframe.HOUR % sourceFrame.seconds == 0) &&
                            (!cellRegular || sourceFrame == chartSessionSource(instrument.symbol, frame, true))
                        val brokerFrame = chartSessionSource(instrument.symbol, frame, cellRegular)
                        val dayMs = Timeframe.D1.millis
                        val firstDaily = window?.let { it.firstDaily ?: it.bounds.start / dayMs * dayMs }
                        val dailyStart = firstDaily?.let { maxOf(it, product.bars.first().timeMs / dayMs * dayMs - 93 * dayMs) }
                        val dailyEnd = window?.let { minOf(it.bounds.end, product.bars.last().timeMs + Timeframe.M1.millis) / dayMs * dayMs }
                        val dailyHistory by key(instrument.symbol) {
                            produceState<HistoricalRangeResult?>(null, useSource, brokerFrame, dailyStart, dailyEnd) {
                                if (useSource || brokerFrame != Timeframe.D1 || dailyStart == null || dailyEnd == null || replayHistoryRange == null) return@produceState
                                value = try {
                                    if (dailyStart < dailyEnd) replayHistoryRange(instrument.symbol, Timeframe.D1, dailyStart, dailyEnd)
                                    else HistoricalRangeResult(emptyList())
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (failure: Exception) { HistoricalRangeResult(emptyList(), failure.message ?: "日线回放数据读取失败") }
                            }
                        }
                        LaunchedEffect(instrument.symbol, brokerFrame, useSource) {
                            if (!useSource && window == null) watch(instrument.symbol, brokerFrame)
                        }
                        val brokerBars = remember(revision, instrument.symbol, brokerFrame, useSource, dailyHistory) {
                            if (useSource) emptyList()
                            else if (window != null) dailyHistory?.candles.orEmpty()
                            else history(instrument.symbol, brokerFrame)
                        }
                        val revealed = remember(product, product.bars, product.earlier, replayEnd, useSource) {
                            if (useSource) product.revealed(replayEnd) else emptyList()
                        }
                        var pineFrames by remember(recordId, id, instrument.symbol) { mutableStateOf<Set<Timeframe>>(emptySet()) }
                        var pineWarmupLimit by remember(recordId, id, instrument.symbol) { mutableStateOf(0) }
                        var pineCrossRequests by remember(recordId, id, instrument.symbol) {
                            mutableStateOf<Set<Pair<String, Timeframe>>>(emptySet())
                        }
                        val pineCrossFeeds = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
                        val pineCrossUnavailable = mutableMapOf<Pair<String, Timeframe>, String>()
                        val pineCrossPartial = mutableSetOf<Pair<String, Timeframe>>()
                        for ((request, target) in pineCrossRequests) {
                            val pair = request to target
                            val feed = pineSessionFeed(request)
                            val symbol = feed?.symbol ?: request
                            val targetRegular = feed?.regular ?: cellRegular
                            val other = products.firstOrNull { it.instrument.symbol == symbol }
                            if (other == null || target.seconds < sourceFrame.seconds || target.seconds >= Timeframe.DAY ||
                                target.seconds % sourceFrame.seconds != 0) {
                                pineCrossUnavailable[pair] = "跨品种回放需要已选品种及可由回放原始周期合成的日内周期"
                                continue
                            }
                            val raw = other.revealed(replayEnd)
                            val electronicTarget = !targetRegular && target.seconds >= Timeframe.HOUR &&
                                historyBroker?.descriptor?.environment?.isRithmicChartSource == true && usesCmeElectronicSession(symbol)
                            val bars = runCatching {
                                replayChartBars(raw, raw.lastIndex, sourceFrame, target, symbol, targetRegular, electronicTarget, session)
                            }.getOrNull()
                            if (bars.isNullOrEmpty()) pineCrossUnavailable[pair] = "所请求品种在当前回放时间没有可用 K 线"
                            else {
                                pineCrossFeeds[pair] = bars
                                pineCrossPartial.add(pair)
                            }
                        }
                        val pineRevealed = remember(product, product.bars, product.earlier, replayEnd) { product.revealed(replayEnd) }
                        val pineDailyEnd = (replayEnd / dayMs + 2) * dayMs
                        val pineDailyStart = firstDaily ?: product.bars.firstOrNull()?.let { it.timeMs / dayMs * dayMs }
                        val pineDaily by produceState<HistoricalRangeResult?>(null, instrument.symbol, pineDailyStart, pineDailyEnd,
                            Timeframe.D1 in pineFrames, cellRegular, replayHistoryRange) {
                            if (cellRegular || Timeframe.D1 !in pineFrames || pineDailyStart == null || replayHistoryRange == null) return@produceState
                            value = try { replayHistoryRange(instrument.symbol, Timeframe.D1, pineDailyStart, pineDailyEnd) }
                                catch (cancel: CancellationException) { throw cancel }
                                catch (failure: Exception) { HistoricalRangeResult(emptyList(), failure.message ?: "回放日线读取失败") }
                        }
                        val pineFeeds = mutableMapOf<Timeframe, List<Candle>>()
                        val pineUnavailable = mutableMapOf<Timeframe, String>()
                        val pinePartial = mutableSetOf<Timeframe>()
                        for (target in pineFrames) {
                            val targetElectronic = !cellRegular && target.seconds in Timeframe.HOUR until Timeframe.DAY &&
                                historyBroker?.descriptor?.environment?.isRithmicChartSource == true && usesCmeElectronicSession(instrument.symbol)
                            if (target.seconds < sourceFrame.seconds) {
                                // The replay's source may be 1m while Pine requests seconds. Load a bounded broker window;
                                // PineSecurityContext filters all bars after the replay clock before evaluating expressions.
                                val block = target.millis * 2_500L
                                val slot = replayEnd / block
                                val earliest = window?.bounds?.start ?: product.bars.first().timeMs
                                val latest = window?.bounds?.end ?: (product.bars.last().timeMs + sourceFrame.millis)
                                val from = maxOf(earliest, (slot - 1).coerceAtLeast(0) * block)
                                val until = minOf(latest, (slot + 2) * block)
                                val finer by key(target) {
                                    produceState<Pair<Pair<Long, Long>, HistoricalRangeResult>?>(null, instrument.symbol, target, from, until, replayHistoryRange) {
                                        if (replayHistoryRange == null || from >= until) return@produceState
                                        val result = try { replayHistoryRange(instrument.symbol, target, from, until) }
                                            catch (cancel: CancellationException) { throw cancel }
                                            catch (failure: Exception) { HistoricalRangeResult(emptyList(), failure.message ?: "低周期历史读取失败") }
                                        value = (from to until) to result
                                    }
                                }
                                val history = finer?.takeIf { it.first == (from to until) }?.second
                                if (replayHistoryRange == null) pineUnavailable[target] = "当前回放无法向券商读取更低周期历史"
                                else if (history != null && history.candles.isEmpty())
                                    pineUnavailable[target] = history.warning ?: "券商未返回该低周期历史数据"
                                else if (history != null) pineFeeds[target] = if (cellRegular && session != null)
                                    history.candles.filter { session.contains(it.timeMs) } else history.candles
                            } else if (target == Timeframe.D1 && !cellRegular) {
                                if (replayHistoryRange == null) pineUnavailable[target] = "回放无法读取跨周期日线历史"
                                else if (pineDaily != null) {
                                    val history = pineDaily!!
                                    if (history.candles.isEmpty() && history.warning != null)
                                        pineUnavailable[target] = history.warning ?: "回放日线读取失败"
                                    else {
                                        val daily = replaySecurityDailyBars(history.candles, pineRevealed, instrument.symbol, replayEnd)
                                        if (daily == null) pineUnavailable[target] = "回放当前日线缺少开盘前数据，请先向左加载历史"
                                        else { pineFeeds[target] = daily; pinePartial.add(target) }
                                    }
                                }
                            } else if (target.seconds >= sourceFrame.seconds && target.seconds % sourceFrame.seconds == 0 &&
                                (target.seconds < Timeframe.DAY || cellRegular && target == Timeframe.D1)) {
                                val bars = runCatching { replayChartBars(pineRevealed, pineRevealed.lastIndex, sourceFrame, target,
                                    instrument.symbol, cellRegular, targetElectronic, session) }
                                bars.onSuccess { pineFeeds[target] = it; pinePartial.add(target) }
                                    .onFailure { pineUnavailable[target] = it.message ?: "无法计算回放跨周期数据" }
                            } else pineUnavailable[target] = "回放数据周期不能生成所请求的跨周期 K 线"
                        }
                        val visible = remember(cmeSnapshot, revealed, instrument.symbol, sourceFrame, frame, cellRegular, session, electronic, brokerBars, replayEnd, useSource) {
                            if (useSource) runCatching {
                                replayChartBars(revealed, revealed.lastIndex, sourceFrame, frame, instrument.symbol, cellRegular, electronic, session)
                            }.getOrElse { emptyList() }
                            else {
                                val completed = replayCompletedBrokerBars(brokerBars, brokerFrame, replayEnd, electronic, instrument.symbol)
                                if (cellRegular && frame.seconds <= Timeframe.DAY)
                                    runCatching { chartSessionCandles(completed, instrument.symbol, frame, true, session).first }.getOrElse { emptyList() }
                                else completed
                            }
                        }
                        val currentHistoryRange by rememberUpdatedState(replayHistoryRange)
                        val pineWarmup = rememberPineWarmup(recordId.takeIf { replayHistoryRange != null || historyBroker != null },
                            instrument.symbol, frame, cellRegular, pineWarmupLimit, visible, custom = session) { target, from, until ->
                            currentHistoryRange?.invoke(instrument.symbol, target, from, until)
                                ?: historyBroker?.observedHistory(instrument.symbol, target, from, until, ApiSource.INDICATOR) ?: HistoricalRangeResult(emptyList())
                        }
                        val olderHistory = remember(historyBroker, instrument.symbol, frame, cellRegular, window, useSource, recordId) {
                            historyBroker?.takeIf { window == null || !useSource && brokerFrame == Timeframe.D1 && replayHistoryRange != null }?.let { broker ->
                                DesktopOlderHistory(broker, instrument.symbol, frame, cellRegular, scope, useCache = false,
                                    fetchRange = { source, from, until ->
                                        currentHistoryRange?.invoke(instrument.symbol, source, from, until)
                                            ?: broker.observedHistory(instrument.symbol, source, from, until, ApiSource.REPLAY)
                                    }, earliest = firstDaily ?: 0L)
                            }
                        }
                        DisposableEffect(olderHistory) { onDispose { olderHistory?.dispose() } }
                        SideEffect { olderHistory?.retainDisplaced(visible) }
                        val shown = remember(visible, olderHistory?.older) {
                            if (visible.isEmpty()) visible else olderHistory?.displayed(visible) ?: visible
                        }
                        val requestEarlier by rememberUpdatedState { loadEarlier(product) }
                        val earlier: ((Long) -> Unit)? = if (window != null && useSource)
                            remember(product) { { _: Long -> requestEarlier() } }
                        else remember(olderHistory) { olderHistory?.let { loader -> { before: Long -> loader.request(before) } } }
                        val mark = product.mark
                        val price = if (cellRegular && sourceFrame.seconds < Timeframe.DAY && (mark == null || !isRegularChartTime(instrument.symbol, mark.timeMs, session)))
                            visible.lastOrNull()?.close else mark?.close ?: revealed.lastOrNull()?.close
                        val cellDraft = if (draftSymbol == instrument.symbol) priced(instrument, cellRegular).chart else null
                        val orderSymbol = instrument.replayOrderSymbol
                        Box(cellModifier.testTag("replay-chart-$id").semantics { contentDescription = language.render("回放 ${instrument.symbol} ${frame.label}") }.pointerInput(id) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.type == PointerEventType.Press && event.changes.none { it.isConsumed }) activeChart = id
                                }
                            }
                        }) {
                            TradingChart(accountKey = "local-historical-replay-$recordId-$id", instrument = instrument,
                                quote = price?.let { Quote(it, it, replayEnd) }, candles = shown, timeframe = frame,
                                onTimeframe = { changeFrame(id, it) },
                                positions = state.positions.filter { it.symbol == orderSymbol },
                                trades = historyTrades.filter { it.symbol == orderSymbol }, selectedPositionId = null, focusedTrade = null,
                                draft = cellDraft, preview = cellDraft?.let { previewOrder(instrument, cellRegular, it) },
                                orders = chartOrders.filter { it.request.symbol == orderSymbol }, actions = chartActions(instrument, cellRegular, id),
                                executions = openExecutions.filter { it.symbol == orderSymbol },
                                onSide = { side ->
                                    activeChart = id
                                    openDraft(instrument, draftFor(instrument).withSide(side, ticketInstrument(instrument), quoteFor(instrument, cellRegular)))
                                },
                                onIndicators = { openPaneIndicators(id) },
                                modifier = Modifier.fillMaxSize(), indicators = if (cellDrawings.hideIndicators) emptyList() else cellSettings.indicators,
                                chrome = ChartChrome(drawings = cellDrawings, showDrawingFavorites = false, synchronization = synchronization,
                                    priceAxis = priceAxis, onPriceAxis = { priceAxis = it }, sharedToolbar = true, showHistory = showHistory,
                                    onShowHistory = { showHistory = it },
                                    allIndicators = cellSettings.indicators,
                                    onIndicatorChanges = { configs -> scope.launch { cellController.apply(IndicatorSettings(configs)) } },
                                    indicatorListCollapsed = foldedIndicatorLists[id],
                                    onIndicatorListCollapsed = { foldedIndicatorLists[id] = it },
                                    onIndicatorVisibility = { indicator -> scope.launch {
                                        cellController.update { items -> items.map { if (it.id == indicator) it.copy(visible = !it.visible) else it } }
                                    } },
                                    onEditIndicator = { indicator, title ->
                                        activeChart = id
                                        indicatorTarget = id
                                        editingIndicator = indicator to title
                                        initialPineAnchors = emptyList()
                                        showIndicators = true
                                    },
                                    pineInputAnchorTitle = pineInputPick?.takeIf { it.chartId == id }?.anchor?.title,
                                    onPineInputAnchor = pineInputPick?.takeIf { it.chartId == id }?.let { pick -> { time, price ->
                                        pineInputPick = null
                                        pick.select(time, price)
                                    } },
                                    onCancelPineInputAnchor = pineInputPick?.takeIf { it.chartId == id }?.let { pick -> { pineInputPick = null; pick.cancel() } },
                                    onDeleteIndicator = { indicator -> scope.launch {
                                        cellController.update { items -> items.filterNot { it.id == indicator } }
                                    } },
                                    objectLayers = pane.layers,
                                    onDrawingPositionOrder = { drawing -> activeChart = id; orderFromDrawing(instrument, cellRegular, drawing) },
                                    onOpenOrderAt = { price ->
                                        activeChart = id
                                        openDraft(instrument, draftFor(instrument).copy(kind = OrderKind.LIMIT, entry = instrument.formatPrice(price)))
                                    },
                                    desktopAxisStyle = true, tabletCompactAxis = tablet, phoneContextMenu = phone, compactContextMenu = tablet,
                                    onNeedEarlierHistory = earlier, historyNotice = if (window != null && useSource) product.earlierNotice else olderHistory?.notice,
                                    replayAxisSession = "$recordId:$cellRegular:$focusRevision", onReplayKey = ::replayKey, onReplayBlur = { heldKey = null },
                                    replayControlsBounds = if (floatingReplayControls) replayControlsBounds else null,
                                    pineReplayTime = replayEnd,
                                    pineSecurityFeeds = pineFeeds, pineReplayPartialFrames = pinePartial, pineUnavailableFrames = pineUnavailable,
                                    pineLibraries = pineLibraries,
                                    pineWarmup = pineWarmup,
                                    onPineWarmupRequest = { pineWarmupLimit = it },
                                    pineElectronicSession = historyBroker?.descriptor?.environment?.isRithmicChartSource == true && usesCmeElectronicSession(instrument.symbol),
                                    onPineSecurityRequests = { pineFrames = it },
                                    pineCrossInstruments = products.map { it.instrument },
                                    pineCrossFeeds = pineCrossFeeds, pineCrossUnavailable = pineCrossUnavailable,
                                    pineReplayCrossPartialFrames = pineCrossPartial,
                                    onPineCrossRequests = { pineCrossRequests = it },
                                    showNavigation = false, showWatermark = true, chartTimeZone = displayZone, chartTimeZoneLabel = replayZoneLabel,
                                    tradingDayDivider = tradingDayDivider, regularSession = cellRegular, replaySession = session.takeIf { cellRegular }))
                            if (!useSource && visible.isEmpty()) Surface(Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text(visibleReplayHistoryError(dailyHistory?.warning)
                                    ?: if (brokerBars.isEmpty() && (window == null || dailyHistory == null)) "正在读取 ${frame.label} 历史…"
                                    else "当前回放时刻没有已完成的 ${frame.label} 历史",
                                    Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                            }
                            if (beforeStart && useSource && visible.isEmpty()) Surface(Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text("点击播放或前进一步显示首根 K 线", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                            }
                            if (!useSource && frame.seconds >= Timeframe.DAY && visible.isNotEmpty())
                                Text("日线历史 · 仅显示已完成 K 线", Modifier.align(Alignment.BottomStart).padding(8.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                        }
                    }, Modifier.weight(1f).fillMaxHeight(), favoriteDrawings = drawings, showFrames = !phone,
                        onAltSelect = if (phone || tablet) null else ({ id -> activeChart = id; true }))
                    }

                }

                if (!fullscreen && panelOpen && !portraitTicket && !floatingTicket) Surface(Modifier.widthIn(min = if (tablet) 240.dp else 260.dp, max = if (tablet && sideTab == 0) 368.dp else if (tablet) 272.dp else if (wideReplay && desktopTicket && sideTab == 0) 380.dp else 310.dp).fillMaxHeight().testTag("replay-side-panel"),
                    shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxSize().padding(if (tablet) 8.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            replayClockActions()
                        }
                        message?.let {
                            Text(it, color = if (completionFinalized && it.startsWith("本次回放")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (sideTab == 0) {
                            replayOrderPanel(Modifier.weight(1f).fillMaxWidth()) { panelOpen = false }
                            if (state.pending.isNotEmpty()) Column(Modifier.fillMaxWidth().heightIn(max = 150.dp)
                                .verticalScroll(rememberScrollState()).testTag("replay-pending-list")) {
                                ReplaySection("模拟挂单") {
                                    state.pending.forEach { order ->
                                        val instrument = byOrderSymbol.getValue(order.symbol).instrument
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            val prefix = if (multiProduct) "${instrument.symbol} · " else ""
                                            Text("$prefix${if (order.side == Side.BUY) "买" else "卖"} ${if (order.kind == OrderKind.LIMIT) "限价" else "止损"} ${instrument.formatPrice(order.price)}",
                                                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                            TextButton(onClick = { chartOrders.firstOrNull { it.id == "replay-order-${order.id}" }
                                                ?.let { requestLine(instrument, false, LineAction.CancelOrder(it)) } }) { Text("撤单") }
                                        }
                                    }
                                }
                            }
                        } else {
                            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("回放分析", style = MaterialTheme.typography.titleLarge)
                            Text("查看本次回放或选择已保存的记录。", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { playing = false; report = currentRecord() }, modifier = Modifier.fillMaxWidth().testTag("replay-current-report")) { Text("查看本次回放分析") }
                            OutlinedButton(onClick = {
                                playing = false
                                runCatching {
                                    val temporaryIds = temporaryRecords.map { it.id }.toSet()
                                    (records?.list().orEmpty().filterNot { it.id in temporaryIds } + temporaryRecords).sortedByDescending { it.savedAtMs }
                                }
                                    .onSuccess { savedRecords = it; recordsExpanded = true }
                                    .onFailure {
                                        message = "读取本地记录失败：${it.message ?: "请检查存储"}"
                                        if (temporaryRecords.isNotEmpty()) {
                                            savedRecords = temporaryRecords.sortedByDescending { it.savedAtMs }; recordsExpanded = true
                                        }
                                    }
                            }, enabled = records != null || temporaryRecords.isNotEmpty(), modifier = Modifier.fillMaxWidth().testTag("replay-records-picker")) { Text("选择回放记录") }
                            }
                        }
                    }
                }
                if (!fullscreen) {
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationRail(Modifier.width(if (tablet) 64.dp else 72.dp).fillMaxHeight().testTag("replay-panel-rail"), windowInsets = WindowInsets(0, 0, 0, 0)) {
                        NavigationRailItem(selected = panelOpen && sideTab == 0, onClick = { panelOpen = !panelOpen || sideTab != 0; sideTab = 0 }, icon = { Icon(AppIcons.OrderEntry, null) },
                            label = { Text("下单") }, modifier = Modifier.testTag("replay-tab-0"))
                        NavigationRailItem(selected = panelOpen && sideTab == 1, onClick = { panelOpen = !panelOpen || sideTab != 1; sideTab = 1 }, icon = { Icon(AppIcons.Analytics, null) },
                            label = { Text("分析") }, modifier = Modifier.testTag("replay-tab-1"))
                    }
                }
            }
            if (floatingReplayControls) BoxWithConstraints(Modifier.fillMaxSize().testTag("replay-controls-floating")) {
                val density = LocalDensity.current
                var controlSize by remember { mutableStateOf(IntSize.Zero) }
                val maxX = (constraints.maxWidth - controlSize.width).coerceAtLeast(0).toFloat()
                val maxY = (constraints.maxHeight - controlSize.height).coerceAtLeast(0).toFloat()
                val start = Offset(maxX / 2f, (maxY - with(density) { 8.dp.toPx() }).coerceAtLeast(0f))
                val current = replayControlsPosition ?: start
                val x = current.x.coerceIn(0f, maxX)
                val y = current.y.coerceIn(0f, maxY)
                replayControls(
                    Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                        .widthIn(max = (maxWidth - 16.dp).coerceAtLeast(1.dp))
                        .onSizeChanged { controlSize = it }
                        .onGloballyPositioned { replayControlsBounds.value = it.boundsInRoot() },
                    Modifier.pointerInput(maxX, maxY) {
                        detectDragGestures { change, amount ->
                            change.consume()
                            val previous = replayControlsPosition ?: start
                            replayControlsPosition = Offset((previous.x + amount.x).coerceIn(0f, maxX), (previous.y + amount.y).coerceIn(0f, maxY))
                        }
                    },
                )
            }
            if (!fullscreen && portraitTicket) {
                TabletBottomOrder(Modifier.align(Alignment.BottomCenter)) {
                    Column(Modifier.fillMaxSize().testTag("replay-side-panel")) {
                        message?.let { Text(it, Modifier.padding(8.dp), color = TradingColors.Loss) }
                        replayOrderPanel(Modifier.weight(1f).fillMaxWidth()) { panelOpen = false }
                    }
                }
            }
            if (if (fullscreen) fullscreenTicket else floatingTicket) {
                val dismissTicket = { if (fullscreen) fullscreenTicket = false else panelOpen = false }
                FullscreenOrderOverlay(spec.symbol, dismissTicket, compact = tablet || phone, integrated = desktopTicket) { modifier ->
                    Column(modifier) {
                        message?.let { Text(it, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        replayOrderPanel(Modifier.weight(1f, fill = !desktopTicket).fillMaxWidth(), dismissTicket)
                    }
                }
            }
            if (fullscreen && !fullscreenTicket) message?.let { notice ->
                Surface(Modifier.align(Alignment.TopCenter).padding(8.dp).testTag("replay-fullscreen-message"),
                    shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.errorContainer) {
                    Text(notice, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (forwardJob?.isActive == true && (queuedStep || products.any { it.moreAhead && it.bars.last().timeMs <= replayTime })) {
            Text("正在加载下一批 1 分钟 K 线…", Modifier.padding(4.dp).testTag("replay-page-loading"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        if (!floatingReplayControls) {
            val dock = if (replayControlsCollapsed) Modifier.wrapContentWidth() else Modifier.fillMaxWidth()
            replayControls(dock.padding(top = 6.dp))
        }
        Surface(Modifier.fillMaxWidth().padding(top = if (tablet) 3.dp else 8.dp).testTag("replay-account-strip"), shape = MaterialTheme.shapes.small,
            color = TradingColors.Surface, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = if (tablet) 4.dp else 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                val balance = realizedPnl?.let { runCatching { checkedAdd(riskConfig.initialMicros, it) }.getOrNull() }
                val equity = if (balance != null && floatingPnl != null) runCatching { checkedAdd(balance, floatingPnl) }.getOrNull() else null
                val daily = floatingPnl?.let { value -> runCatching { replayTradeDayPnl(replayTime, state.trades, value) }.getOrNull() }
                val dailyEquity = runCatching { checkedAdd(risk.lastEquity, -risk.dayOpeningBalance) }.getOrNull()
                Metric("本交易日盈亏 · 交易口径", daily?.let { money(it, true) } ?: "—", color = TradingColors.pnl(daily), valueTag = "replay-daily-pnl")
                Metric("当日净值变化 · 风控口径", dailyEquity?.let { money(it, true) } ?: "—", color = TradingColors.pnl(dailyEquity), valueTag = "replay-daily-equity")
                Metric("模拟余额 · ${spec.currency}", balance?.let { money(it) } ?: "—")
                Metric("净值 · ${spec.currency}", equity?.let { money(it) } ?: "—")
                Metric("已实现盈亏", realizedPnl?.let { money(it, true) } ?: "—", color = TradingColors.pnl(realizedPnl), valueTag = "replay-realized")
                if (LocalFloatingUnit.current == com.unitrading.app.FloatingUnit.TICKS && state.positions.isNotEmpty()) {
                    state.positions.forEachIndexed { index, position ->
                        val product = byOrderSymbol.getValue(position.symbol)
                        val mark = product.mark?.close
                        val gross = mark?.let { runCatching { state.positionGrossPnl(product.instrument, position, it) }.getOrNull() }
                        val result = if (gross == null || mark == null) "—" else
                            positionTicks(product.instrument, position, Quote(mark, mark, replayTime), gross)
                        Metric("浮动盈亏 · ${product.instrument.symbol}", result, color = TradingColors.pnl(gross),
                            valueTag = if (index == 0) "replay-floating" else "replay-floating-$index")
                    }
                } else Metric("浮动盈亏", floatingPnl?.let { money(it, true) } ?: "—", color = TradingColors.pnl(floatingPnl), valueTag = "replay-floating")
                Metric("回撤线 · ${when (riskConfig.mode) { ReplayDrawdown.STATIC -> "静态"; ReplayDrawdown.EOD -> "日终"; ReplayDrawdown.TDD -> "浮动" }}",
                    "${money(risk.threshold)}${if (risk.failed) " · 已触及" else ""}")
                Metric("最大日亏损 · ${when (riskConfig.dailyLossMode) {
                    ReplayDailyLoss.SOFT -> "软止损"; ReplayDailyLoss.HARD -> "硬止损"; ReplayDailyLoss.NONE -> "无止损"
                }}", riskConfig.maxDailyLossMicros?.let { money(it) } ?: "未设置")
                Metric("盈利目标", "${money(riskConfig.targetMicros)}${if (risk.targetReached) " · 已达成" else ""}")
                Metric("一致性 · ${riskConfig.consistencyPercent}%", riskConfig.consistencyLimitMicros?.let { "每日 ${money(it)}${if (risk.consistencyHit) " · 已触及" else ""}" } ?: "关闭", valueTag = "replay-consistency-status")
                Metric("持仓过夜", if (riskConfig.allowOvernight) "允许" else "禁止 · ${replayCutoffText(riskConfig.overnightCutoffMinutes)} 芝加哥")
                Metric("交易统计", "成交 ${state.trades.size} 笔 · 胜 ${state.trades.count { it.pnlMicros > 0 }} · 负 ${state.trades.count { it.pnlMicros < 0 }}", valueTag = "replay-trade-count")
            }
            }
        }
    }
    if (recordsExpanded) ReplayRecordsPicker(savedRecords, temporaryRecords.map { it.id }.toSet(),
        onOpen = { playing = false; report = it; recordsExpanded = false },
        onDelete = { recordDeleteError = null; recordToDelete = it },
        onClear = { recordDeleteError = null; clearRecords = true },
        onDismiss = { recordsExpanded = false })
    if (clearRecords) ReplayPrompt(
        danger = true, onDismissRequest = { clearRecords = false },
        title = { Text("删除全部回放记录？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("将永久删除列表中的所有回放记录，包括临时记录。不会清除行情缓存或当前模拟持仓。")
            if (savedRecords.any { it.id == recordId } && !completionFinalized)
                Text("这是当前回放的记录；删除后本次回放将不再自动保存，可在考核结束时选择保存。")
            recordDeleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { ReplayAction({
            val ids = savedRecords.map { it.id }.toSet()
            runCatching {
                records?.deleteAll(ids)
                temporaryRecords.removeAll { it.id in ids }
            }.onSuccess {
                if (recordId in ids) currentRecordDeleted = true
                savedRecords = emptyList()
                clearRecords = false
            }.onFailure { recordDeleteError = "删除失败：${it.message ?: "请检查存储"}" }
        }, Modifier.testTag("replay-records-clear-confirm"), destructive = true) { Text("全部删除") } },
        dismissButton = { ReplayCancel({ clearRecords = false }, Modifier.testTag("replay-records-clear-cancel")) { Text("取消") } })
    recordToDelete?.let { saved -> ReplayPrompt(
        danger = true, onDismissRequest = { recordToDelete = null; recordDeleteError = null },
        title = { Text("删除回放记录？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("将删除 ${saved.symbol} 的这条回放记录及其已平仓交易，删除后无法恢复。")
            if (saved.id == recordId && !completionFinalized) Text("这是当前回放的记录；删除后本次回放将不再自动保存，可在考核结束时选择保存。")
            recordDeleteError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("replay-record-delete-error")) }
        } },
        confirmButton = { ReplayAction(onClick = {
            runCatching {
                if (temporaryRecords.any { it.id == saved.id }) temporaryRecords.removeAll { it.id == saved.id }
                else requireNotNull(records).delete(saved.id)
            }.onSuccess {
                if (saved.id == recordId) currentRecordDeleted = true
                savedRecords = savedRecords.filterNot { it.id == saved.id }
                recordToDelete = null; recordDeleteError = null
            }.onFailure { recordDeleteError = "删除失败：${it.message ?: "请检查存储"}" }
        }, modifier = Modifier.testTag("replay-record-delete-confirm"), destructive = true) { Text("删除") } },
        dismissButton = { ReplayCancel(onClick = { recordToDelete = null; recordDeleteError = null },
            modifier = Modifier.testTag("replay-record-delete-cancel")) { Text("取消") } },
    ) }
    report?.let { saved -> Dialog(onDismissRequest = { report = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(.96f).fillMaxHeight(.94f), shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { report = null }, modifier = Modifier.testTag("replay-report-close")) { Text("关闭") }
                }
                ReplayDashboard(saved, Modifier.weight(1f).fillMaxWidth()) { text ->
                    val updated = saved.copy(description = text)
                    runCatching {
                        val temporaryIndex = temporaryRecords.indexOfFirst { it.id == saved.id }
                        if (temporaryIndex >= 0) temporaryRecords[temporaryIndex] = updated
                        else if (saved.id != recordId || !currentRecordDeleted) records?.save(updated)
                    }.onSuccess {
                        if (saved.id == recordId) description = text
                        report = updated
                    }.onFailure { message = "保存备注失败：${it.message ?: "请检查存储"}" }
                }
            }
        }
    } }
    if (showIndicators) key(indicatorTarget) {
        val targetController = panes.forSlot(indicatorTarget).indicators
        val edit = editingIndicator
        PhonePanelScale(phone, .86f) {
            if (edit == null) IndicatorPickerDialog(targetController, localIndicatorLibrary,
                onConfirmPine = { config, anchors ->
                    initialPineAnchors = anchors
                    editingIndicator = config.id to config.indicatorTitle()
                }) { showIndicators = false }
            else IndicatorSettingsDialog(targetController, edit.first, edit.second, pineLibraries,
                pickingAnchor = pineInputPick != null,
                initialAnchors = initialPineAnchors,
                onPickAnchor = { anchor, apply -> pineInputPick = PineInputPick(indicatorTarget, anchor, apply) }) {
                showIndicators = false
                editingIndicator = null
                pineInputPick = null
                initialPineAnchors = emptyList()
            }
        }
    }
    lineToConfirm?.let { intent ->
        val action = intent.action
        ReplayPrompt(onDismissRequest = { lineToConfirm = null },
        title = { Text(if (action is LineAction.ClosePosition) "确认平仓" else "确认撤单") },
        text = { Text(if (action is LineAction.ClosePosition) "按当前回放价格平仓？" else "撤销此模拟挂单？") },
        confirmButton = { ReplayAction(onClick = { lineToConfirm = null; executeLine(intent) }, Modifier.testTag("replay-confirm-line")) { Text("确认") } },
        dismissButton = { ReplayCancel(onClick = { lineToConfirm = null }) { Text("取消") } }) }
    orderToConfirm?.let { order ->
        val spec = order.instrument
        val at = quoteFor(spec, order.regular)
        OrderReviewCard(phone, spec, order.side, order.kind, order.quantity, order.price,
            order.price ?: if (order.side == Side.BUY) at?.ask else at?.bid, order.stop, order.target,
            editor.account.name, "", "历史回放", null, keyboard = false, busy = false,
            onCancel = { orderToConfirm = null }, onConfirm = { orderToConfirm = null; executeOrder(order) }, replay = true)
    }
    switchTo?.let { symbol -> ReplayPrompt(onDismissRequest = { switchTo = null }, title = { Text("切换回放品种？") },
        text = { Text("切换品种会结束当前回放，模拟仓位和挂单将清除；已保存的平仓记录可用于分析。") },
        confirmButton = { ReplayAction(onClick = { finishReplay { switchTo = null; changeSymbol(symbol) } }) { Text("切换品种") } },
        dismissButton = { ReplayCancel(onClick = { switchTo = null }) { Text("取消") } }) }
    when (restartPrompt) {
        ReplayRestartPrompt.WARNING -> ReplayPrompt(onDismissRequest = { restartPrompt = null },
            title = { Text("重新开始回放？") },
            text = { Text("重新开始会回到原先选择的开始日期。本次模拟持仓将按回放价平仓，所有模拟挂单将撤销。") },
            confirmButton = { ReplayAction(onClick = { restartPrompt = ReplayRestartPrompt.SAVE },
                modifier = Modifier.testTag("replay-confirm-reset")) { Text("继续") } },
            dismissButton = { ReplayCancel(onClick = { restartPrompt = null }) { Text("取消") } })
        ReplayRestartPrompt.SAVE -> ReplayPrompt(onDismissRequest = { restartPrompt = null; restartError = null },
            title = { Text(if (completionFinalized) "返回回放起点？" else "是否保存本次回放？") },
            text = { restartError?.let { Text(it, color = MaterialTheme.colorScheme.error) } },
            confirmButton = {
                if (completionFinalized) ReplayAction(onClick = { restartReplay() }, Modifier.testTag("replay-restart-finished")) { Text("重新开始") }
                else ReplayAction(onClick = { restartWithRecord(true) }, Modifier.testTag("replay-restart-save"),
                    enabled = records != null) { Text("保存并重新开始") }
            },
            dismissButton = {
                val options: @Composable () -> Unit = {
                    if (!completionFinalized) TextButton(onClick = { restartWithRecord(false) },
                        Modifier.testTag("replay-restart-discard")) {
                        Text("不保存并重新开始", color = if (workspaceDialogs) TradingColors.Loss else Color.Unspecified)
                    }
                    ReplayCancel(onClick = { restartPrompt = null; restartError = null }) { Text("取消") }
                }
                if (workspaceDialogs) options() else Row { options() }
            })
        null -> Unit
    }
    val exitingApp = tab?.exitApplication != null
    if (confirmExit) ReplayPrompt(onDismissRequest = ::cancelExit, title = { Text(if (exitingApp) "关闭回放并退出 UniTrading？" else "关闭回放？") },
        text = { Text(if (temporaryRecords.isNotEmpty()) "本次模拟仓位和挂单将清除；临时回放记录将随回放界面关闭而删除，已保存的记录仍可用于分析。"
            else "本次模拟仓位和挂单将清除；已保存的平仓记录可用于分析。") }, confirmButton = {
            ReplayAction(onClick = { finishReplay(onDismiss) }, modifier = Modifier.testTag("confirm-close-replay")) {
                Text(if (exitingApp) "退出 UniTrading" else "关闭回放")
            }
        }, dismissButton = {
            val closeTag = Modifier.testTag("cancel-close-replay")
            if (workspaceDialogs) DialogCancelButton(::cancelExit, closeTag) { Text("取消") }
            else OutlinedButton(onClick = ::cancelExit, shape = RoundedCornerShape(7.dp), modifier = closeTag) { Text("取消") }
        })
    if (showSuccess) Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(Modifier.widthIn(max = 460.dp).fillMaxWidth(.94f).testTag("replay-success"),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 8.dp) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(AppIcons.Star, null, Modifier.size(18.dp), tint = Color(0xFFE6A23C))
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                        Icon(AppIcons.Star, null, Modifier.padding(16.dp).size(34.dp), tint = Color(0xFFE6A23C))
                    }
                    Icon(AppIcons.Star, null, Modifier.size(18.dp), tint = Color(0xFFE6A23C))
                }
                Text("恭喜达成盈利目标！", style = MaterialTheme.typography.headlineSmall)
                Text("本次回放已自动平仓并撤销挂单。", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("盈利目标 ${money(riskConfig.targetMicros)} ${spec.currency}", style = MaterialTheme.typography.titleMedium,
                    color = TradingColors.Profit)
                message?.takeIf { it.contains("失败：") }?.let {
                    Text(it, Modifier.testTag("replay-success-error"), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = {
                    runCatching { requireNotNull(records).save(currentRecord("已达成")) }
                        .onSuccess {
                            currentRecordDeleted = false; completionFinalized = true; showSuccess = false
                            message = "本次回放已保存，可查看分析或重新开始。"
                        }.onFailure { message = "回放记录保存失败：${it.message ?: "请检查存储"}" }
                }, modifier = Modifier.fillMaxWidth().testTag("replay-success-save").dialogButtonSize(), enabled = records != null,
                    shape = dialogButtonShape, colors = brandButtonColors()) { Text("保存本次回放") }
                OutlinedButton(onClick = {
                    val completed = currentRecord("已达成")
                    runCatching { records?.let { if (it.list().any { saved -> saved.id == recordId }) it.delete(recordId) } }.onSuccess {
                        temporaryRecords.removeAll { it.id == recordId }
                        temporaryRecords.add(completed)
                        currentRecordDeleted = true; completionFinalized = true; showSuccess = false
                        message = "本次回放仅临时保留，可查看分析或重新开始；关闭回放后清除。"
                    }
                        .onFailure { message = "回放记录删除失败：${it.message ?: "请检查存储"}" }
                }, modifier = Modifier.fillMaxWidth().testTag("replay-success-discard").dialogButtonSize(false),
                    shape = if (workspaceDialogs) dialogButtonShape else ButtonDefaults.outlinedShape) {
                    Text("不保存本次回放", color = if (workspaceDialogs) TradingColors.Loss else Color.Unspecified)
                }
            }
        }
    }
    if (showFailure) ReplayPrompt(onDismissRequest = {}, title = { Text("回放考核失败") },
        text = { Column {
            Text(if (risk.dailyFailure) "账户触及最大日亏损。" else "账户触及最大总亏损。")
            Text("重新开始前将平仓并撤销剩余挂单。")
            restartError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { ReplayAction(onClick = { restartWithRecord(true) }, modifier = Modifier.testTag("replay-failure-save"),
            enabled = records != null) { Text("保存记录并重新开始") } },
        dismissButton = { ReplayCancel(onClick = { restartWithRecord(false) },
            modifier = Modifier.testTag("replay-failure-discard")) { Text("不保存并重新开始") } })
    }
}

@Composable
private fun ReplaySection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun ReplayMetric(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

