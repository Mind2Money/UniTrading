package com.unitrading.ui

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
import androidx.compose.material3.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.chart.pine.pineSessionFeed
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PineHistoryVersions
import com.unitrading.chart.indicatorTitle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.ChartPreferences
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
private val replayChartIds = List(ChartPreferences.MAX_WORKSPACE_PANES, ::splitChartId)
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
    Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface((if (tablet || fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth(.96f).fillMaxHeight(.94f)).testTag("historical-replay"),
            shape = if (tablet || fullscreen) RoundedCornerShape(0.dp) else MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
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
            }, modifier = Modifier.fillMaxSize(), visible = !fullscreen) {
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
                        fullscreen = fullscreen, onFullscreenChange = { fullscreen = it }, onDismiss = onDismiss)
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
    fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit, onDismiss: () -> Unit) {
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
    val byOrderSymbol = remember(series) {
        products.flatMap { product ->
            val spec = product.instrument
            product.native?.contracts?.map { month ->
                ReplayOrderMarket(product, spec.copy(symbol = month.broker.symbol, name = month.broker.symbol,
                    isContinuous = false, tradeSymbol = null, nativeContinuous = null,
                    futures = FuturesContractSpec(month.product.root, month.product.exchange, month.pointValue, month.expirationDate)), month)
            } ?: listOf(ReplayOrderMarket(product, spec))
        }.sortedBy { it.actual == null }.distinctBy { it.instrument.replayOrderSymbol }.associateBy { it.instrument.replayOrderSymbol }
    }
    val multiProduct = products.size > 1
    val startTime = input.startTimeMs ?: requireNotNull(initialMark).timeMs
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
    var recordToDelete by remember { mutableStateOf<ReplayRecord?>(null) }
    var recordDeleteError by remember { mutableStateOf<String?>(null) }
    var orderToConfirm by remember { mutableStateOf<ReplayOrderIntent?>(null) }
    var sideTab by remember { mutableIntStateOf(0) }
    var panelOpen by remember { mutableStateOf(true) }
    var fullscreenTicket by remember { mutableStateOf(false) }
    var floatingReplayControls by remember { mutableStateOf(false) }
    var controlsBeforeFullscreen by remember { mutableStateOf(false) }
    var replayControlsCollapsed by remember { mutableStateOf(false) }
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
    val chartIds = replayChartIds.take(layout.count)
    val symbols = remember { mutableStateMapOf<String, String>() }
    fun seriesFor(id: String) = series.getValue(symbols[id] ?: input.instrument.symbol)
    fun displayedInstrument(product: ReplaySeries, at: Long) = product.native?.display(product.instrument, at) ?: product.instrument
    val spec = displayedInstrument(seriesFor(activeChart), playhead?.plus(sourceFrame.millis) ?: startTime)
    val frames = remember { mutableStateMapOf<String, Timeframe>() }
    val chartFrame = frames[activeChart] ?: input.timeframe
    val chartSessions = remember { mutableStateMapOf<String, Boolean>() }
    val regular = chartSessions[activeChart] ?: input.regular
    var pendingSource by remember { mutableStateOf<Timeframe?>(null) }
    var requestedRegularChart by remember { mutableStateOf<String?>(null) }
    var priceAxis by remember { mutableStateOf(input.priceAxis) }
    val shortestFrame = replayShortestVisibleFrame(chartIds.map { frames[it] ?: input.timeframe })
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
    val indicatorController = remember(localIndicatorLibrary) { IndicatorController(MemorySnapshotStore(), localIndicatorLibrary) }
    val indicatorLibrarySettings by localIndicatorLibrary.settings.collectAsState()
    val pineLibraries = indicatorLibrarySettings.pineLibraries
    val objectLayers = remember { ChartObjectLayers(MemorySnapshotStore()) }
    val indicatorSettings by indicatorController.settings.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(indicatorController) { indicatorController.apply(IndicatorSettings(input.indicators)) }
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
    remember(indicatorController, drawings, objectLayers) { ChartUndoCoordinator(indicatorController, drawings, objectLayers, scope) }.scope = scope
    fun clockTime() = playhead ?: startTime
    fun visibleUntil() = playhead?.plus(sourceFrame.millis) ?: startTime
    val beforeStart = playhead == null
    val replayTime = clockTime()
    val replayEnd = visibleUntil()
    val replayZoneLabel = displayZone.labelAt(replayTime)
    var chooseTimeZone by remember { mutableStateOf(false) }
    val zoneChoices = remember { ChartTimeZone.entries.sortedBy { it.fixedOffsetHours != null } }
    val canStep = products.any { it.moreAhead || it.bars.last().timeMs >= (playhead?.plus(1) ?: startTime) } &&
        !risk.failed && !risk.targetReached
    // The shared minute clock always matches every selected product. A chart's RTH filter is display-only in split replay.
    val executionRegular = !multiProduct && regular && sourceFrame.seconds < Timeframe.DAY

    fun orderBar(instrument: Instrument, regularOnly: Boolean): Candle? {
        val market = byOrderSymbol[instrument.replayOrderSymbol] ?: return null
        val product = series[instrument.symbol]
        if (product != null && market.product !== product) return null
        return market.mark?.takeIf {
            it.timeMs == playhead && market.actual?.let { month -> visibleUntil() <= month.lastTradeAt } != false &&
                (!regularOnly || sourceFrame.seconds >= Timeframe.DAY || isRegularChartTime(it.timeMs))
        }
    }

    fun execution(instrument: Instrument, bar: Candle): Instrument {
        val plan = series[instrument.symbol]?.native ?: return instrument
        val selected = plan.timeline.at(bar.timeMs)?.takeIf {
            it.broker == instrument.nativeContinuous?.active && it.broker == plan.timeline.at(visibleUntil())?.broker
        } ?: error("回放已换月，请重新确认实际月份")
        return byOrderSymbol.getValue(selected.broker.symbol).instrument
    }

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
        if (seriesFor(activeChart).native != null) {
            message = "自建连续回放以核实的原始分钟线作为撮合时钟"
            return
        }
        watch(spec.symbol, frame)
        val cached = history(spec.symbol, frame)
        if (cached.size >= 2) {
            if (useFinerHistory(frame, cached) && regularChart != null) chartSessions[regularChart] = true
        } else {
            pendingSource = frame; requestedRegularChart = regularChart
            message = "正在向券商获取 ${frame.label} 历史…"
        }
    }
    fun loadAhead(requested: List<ReplaySeries>) {
        if (forwardJob?.isActive == true || minutePage == null) return
        val limits = requested.associateWith { it.aheadLimit(visibleUntil()) }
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
                for ((product, page) in pages) product.native?.checkPage(page)
                for ((product, page) in pages) {
                    product.append(page)
                    visibleReplayHistoryError(page.warnings.joinToString("；"))?.let { message = it }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                playing = false
                queuedStep = false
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
                product.native?.checkPage(page)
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
            val exit = price?.takeIf { at?.replayOrderSymbol == position.symbol } ?: run {
                val mark = requireNotNull(product.mark)
                require(product.actual?.let { time in mark.timeMs..minOf(mark.timeMs + sourceFrame.millis, it.lastTradeAt) } != false) {
                    "${position.symbol} 此时缺少该月份原始行情，无法计算模拟平仓价"
                }
                mark.close
            }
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
        val product = byOrderSymbol.values.firstOrNull { it.mark?.timeMs == playhead }
            ?: error("禁止过夜：没有可用的平仓 K 线")
        val time = clockTime()
        val closed = closeAll(state, time + sourceFrame.millis, "禁止过夜自动平仓")
        accept(product.instrument, closed, requireNotNull(product.mark).copy(timeMs = time))
        message = "禁止过夜：已按截止前最后一根可用 K 线收盘价平仓，并撤销挂单。"
    }

    fun match(product: ReplayOrderMarket, bar: Candle) {
        val instrument = product.instrument
        val before = state.forInstrument(instrument)
        val others = floating(state, instrument)
        val pendingAtOpen = replaySinglePendingAtOpen(instrument, before, bar)
        val pendingProfitAtOpen = pendingAtOpen?.let { replayProfitAtOpen(instrument, riskConfig, risk, it, bar, others) } == true
        val nextIndex = before.index + 1
        fun acceptMatch(next: ReplayState, evaluation: Candle) {
            accept(instrument, state.replaceInstrument(instrument, next), evaluation)
            product.record(bar)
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

    fun step() {
        if (selectedStep !in stepChoices) {
            playing = false
            message = "当前回放数据不支持所选图表周期的步长"
            return
        }
        val first = playhead?.plus(1) ?: startTime
        val target = playhead?.plus(selectedStep.millis) ?: startTime
        val targetTime = if (playhead == null && executionRegular) {
            products.single().bars.asSequence().drop(lowerBound(products.single().bars, target))
                .firstOrNull { isRegularChartTime(it.timeMs) }?.timeMs
        } else products.mapNotNull { it.next(target)?.timeMs }.minOrNull()
        val waiting = products.filter { it.moreAhead && (targetTime == null || it.bars.last().timeMs < targetTime) }
        if (waiting.isNotEmpty()) {
            queuedStep = !playing
            loadAhead(waiting)
            return
        }
        val until = targetTime ?: products.maxOf { it.bars.last().timeMs }
        if (first > until) { playing = false; queuedStep = false; return }

        var from = first
        val result = runCatching {
            while (from <= until && !risk.failed && !risk.targetReached) {
                val primary = products.mapNotNull { product -> product.next(from)?.let { product to it } }
                val exposure = (state.positions.map { it.symbol } + state.pending.map { it.symbol })
                    .distinct().mapNotNull(byOrderSymbol::get)
                val overlap = exposure.mapNotNull { market -> market.nextRetired(from)?.let { market to it } }
                val nextTime = listOfNotNull(primary.minOfOrNull { it.second.timeMs }, overlap.minOfOrNull { it.second.timeMs })
                    .minOrNull()?.takeIf { it <= until } ?: break
                val expired = exposure.firstOrNull { it.actual?.let { month -> nextTime >= month.lastTradeAt } == true }
                require(expired == null) { "${expired?.instrument?.symbol} 已停止交易，持仓及挂单保留，等待可核实的到期结算" }
                val active = primary.mapNotNull { (product, bar) ->
                    val symbol = product.native?.timeline?.at(bar.timeMs)?.broker?.symbol ?: product.instrument.replayOrderSymbol
                    byOrderSymbol[symbol]?.takeIf { it.product === product }?.let { it to bar }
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
                for ((product, bar) in (active + overlap).filter { it.second.timeMs == nextTime }.distinctBy { it.first.instrument.replayOrderSymbol }) {
                    if (executionRegular && !isRegularChartTime(bar.timeMs)) continue
                    match(product, bar)
                    if (risk.failed || risk.targetReached) break
                }
                playhead = nextTime
                started = true
                if (action == ReplayCutoffAction.AFTER_NEXT && !risk.failed && !risk.targetReached) flattenBeforeOvernight()
                from = nextTime + 1
            }
        }
        if (result.isFailure) { playing = false; message = result.exceptionOrNull()?.message ?: "回放撮合失败" }
        if (products.none { it.moreAhead || it.next(from) != null }) playing = false
    }
    val tailTimes = products.map { it.bars.last().timeMs to it.moreAhead }
    LaunchedEffect(playing, speed, selectedStep, executionRegular, playhead, tailTimes) {
        if (playing && canStep) {
            delay((1000.0 / speed).roundToLong().coerceAtLeast(50))
            step()
        }
    }
    LaunchedEffect(tailTimes) {
        if (queuedStep) { queuedStep = false; step() }
    }
    LaunchedEffect(started, playhead, tailTimes, recordId) {
        if (started) loadAhead(products.filter { it.bars.size - lowerBound(it.bars, replayEnd) in 1..100 })
    }
    fun checkOrderAllowed(instrument: Instrument, regularOnly: Boolean): Candle {
        val bar = tradingBar(instrument, regularOnly)
        execution(instrument, bar)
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
        val actual = execution(instrument, bar)
        return if (marketable) state.open(actual, bar, side, quantity, stop, target)
        else state.enqueue(actual, side, kind, quantity, price ?: error("请输入挂单价格"), stop, target, bar.close)
    }

    fun executeOrder(order: ReplayOrderIntent) {
        runCatching {
            val instrument = order.instrument
            val bar = checkOrderAllowed(instrument, order.regular)
            accept(execution(instrument, bar), applyOrder(instrument, bar, order.side, order.kind, order.price, order.quantity, order.stop, order.target), bar)
        }.onSuccess {
            started = true
            draftSymbol = null
            if (fullscreen) fullscreenTicket = false
        }.onFailure { message = it.message ?: "无法模拟下单" }
    }

    fun requestOrder(instrument: Instrument, regularOnly: Boolean) {
        runCatching {
            checkOrderAllowed(instrument, regularOnly)
            val draft = draftFor(instrument)
            val qty = instrument.parseQuantity(draft.quantity) ?: error("请输入有效数量")
            val price = if (draft.kind == OrderKind.MARKET) null else instrument.parsePrice(draft.entry) ?: error("请输入挂单价格")
            val stop = draft.stopLoss.takeIf { draft.stopLossEnabled && it.isNotBlank() }
            val target = draft.takeProfit.takeIf { draft.takeProfitEnabled && it.isNotBlank() }
            ReplayOrderIntent(instrument, regularOnly, draft.side, draft.kind, price, qty,
                stop?.let { instrument.parsePrice(it) ?: error("请输入有效止损价") },
                target?.let { instrument.parsePrice(it) ?: error("请输入有效止盈价") })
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

    fun ticketInstrument(instrument: Instrument) = when {
        instrument.nativeContinuous != null -> instrument.copy(nativeContinuous = null)
        instrument.isContinuous && instrument.executionSymbol == null -> instrument.copy(isContinuous = false)
        else -> instrument
    }

    fun quoteFor(instrument: Instrument, regularOnly: Boolean): Quote? =
        orderBar(instrument, regularOnly)?.let { Quote(it.close, it.close, it.timeMs) }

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
                is LineAction.RemoveDraftProtection -> editDraft(instrument, draftFor(instrument).withProtectionEnabled(
                    ticketInstrument(instrument), quoteFor(instrument, regularOnly), action.stop, false))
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
        return ChartOrderActions(
            estimateDraft = { it to previewOrder(instrument, regularOnly, it) },
            onDraftEntry = { price -> editDraft(instrument, draftFor(instrument).copy(entry = instrument.formatPrice(price))) },
            onDraftProtection = { isStop, price ->
                editDraft(instrument, draftFor(instrument).withProtectionPrice(isStop, instrument.formatPrice(price)))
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
            onMoveStopToEntry = { position ->
                if (position in state.positions) modifyProtection(position, position.entryPrice, position.takeProfit)
                else message = "模拟仓位或止损/止盈已更新，请重新选择"
            },
            onLineAction = { requestLine(instrument, regularOnly, it) }, addPositionProtection = true, removeProtection = true,
            addProtection = true, draftQuantity = draftFor(instrument).quantity,
            onDraftQuantity = { editDraft(instrument, draftFor(instrument).copy(quantity = it)) },
            inlineDraftQuantity = true, directDraftSubmit = true,
            entryKinds = OrderKind.entries.toSet(), entryLots = instrument.parseQuantity(draftFor(instrument).quantity),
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
    val chartOrders = remember(state.pending, replayTime) { state.pending.map { order ->
        PendingOrder("replay-order-${order.id}", OrderRequest(order.symbol, order.side, order.kind,
            order.quantity, order.price, order.stop, order.target), createdAtMs = replayTime, editable = true, protectionEditable = true)
    } }
    val ticketSpec = ticketInstrument(spec)
    val replayQuote = quoteFor(spec, regular)
    val draftPreview = draft.request(ticketSpec)?.let { previewOrder(spec, regular, it) }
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
        drafts.clear(); draftSymbol = null; fullscreenTicket = false; orderToConfirm = null; lineToConfirm = null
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
            .onFailure { message = "回放记录保存失败：${it.message ?: "请检查存储"}" }
    }
    val openExecutions = remember(state.positions) { state.positions.map { p ->
        Execution("replay-execution-${p.id}", p.symbol, p.side, p.lotsHundredths, p.entryPrice, p.openedAtMs, p.id)
    } }
    val realizedPnl = remember(state.trades) { runCatching { realized(state) }.getOrNull() }
    val floatingPnl = runCatching { floating(state) }.getOrNull()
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
                                modifier = Modifier.height(buttonSize).guideAnchor(GuideTarget.REPLAY_RESTART).testTag("replay-reset"),
                                contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) {
                                Icon(AppIcons.RestartAlt, null, Modifier.size(if (tablet) 22.dp else 19.dp))
                                Spacer(Modifier.width(4.dp)); Text("重新开始", maxLines = 1)
                            }
                            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 4.dp), color = colors.outlineVariant)
                            IconButton(onClick = { queuedStep = false; playing = !playing },
                                enabled = stepChoices.isNotEmpty() && canStep,
                                modifier = Modifier.size(buttonSize).guideAnchor(GuideTarget.REPLAY_PLAY).testTag("replay-play")) {
                                Icon(if (playing) AppIcons.Pause else AppIcons.PlayArrow, if (playing) "暂停" else "播放", Modifier.size(if (tablet) 24.dp else 21.dp))
                            }
                            IconButton(onClick = { playing = false; step() }, enabled = stepChoices.isNotEmpty() && canStep,
                                modifier = Modifier.size(buttonSize).testTag("replay-next")) {
                                Icon(AppIcons.ChevronRight, "前进一步", Modifier.size(if (tablet) 24.dp else 21.dp))
                            }
                            Box {
                                TextButton(onClick = { speedMenu = true }, modifier = Modifier.height(buttonSize)
                                    .guideAnchor(GuideTarget.REPLAY_PACE).testTag("replay-speed-menu"),
                                    contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) { Text(speedLabel(speed), fontWeight = FontWeight.SemiBold) }
                                DropdownMenu(speedMenu, { speedMenu = false }, modifier = Modifier.widthIn(min = 220.dp).heightIn(max = if (tablet) 560.dp else 500.dp)) {
                                    speeds.forEach { value ->
                                        val detail = if (value >= 1) "每1秒更新${value.toInt()}次" else "约每${(1.0 / value * 10).roundToLong() / 10.0}秒更新1次"
                                        DropdownMenuItem(text = { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(speedLabel(value), fontWeight = if (speed == value) FontWeight.SemiBold else FontWeight.Normal)
                                            Text(detail, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                        } }, onClick = { speed = value; speedMenu = false },
                                            modifier = Modifier.heightIn(min = if (tablet) 48.dp else 40.dp).testTag("replay-speed-${if (value >= 1) value.toInt().toString() else value.toString()}"),
                                            trailingIcon = if (speed == value) ({ Icon(AppIcons.Check, "当前速度", Modifier.size(18.dp)) }) else null)
                                    }
                                }
                            }
                            Box {
                                TextButton(onClick = { periodMenu = true }, modifier = Modifier.height(buttonSize).testTag("replay-period-menu"),
                                    contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) { Text(stepLabel(selectedStep), fontWeight = FontWeight.SemiBold) }
                                DropdownMenu(periodMenu, { periodMenu = false }, modifier = Modifier.widthIn(min = 220.dp).heightIn(max = if (tablet) 560.dp else 500.dp)) {
                                    val options = replayStepCandidates(shortestFrame)
                                    options.forEach { frame ->
                                        val canLoadSecond = frame == Timeframe.ofSeconds(1) && input.secondHistory && sourceFrame.seconds > 1
                                        val available = frame in stepChoices || canLoadSecond
                                        DropdownMenuItem(text = { Text(stepLabel(frame) + if (available) "" else " · 不可用") },
                                            onClick = { stepFrame = frame; autoStep = false; periodMenu = false; if (canLoadSecond) requestFinerHistory(frame) }, enabled = available,
                                            modifier = Modifier.heightIn(min = if (tablet) 48.dp else 40.dp).testTag("replay-step-${frame.id}"),
                                            trailingIcon = if (selectedStep == frame) ({ Icon(AppIcons.Check, "当前更新周期", Modifier.size(18.dp)) }) else null)
                                    }
                                    HorizontalDivider()
                                    DropdownMenuItem(text = { Text("自动选择周期") }, onClick = { autoStep = !autoStep },
                                        trailingIcon = { Switch(checked = autoStep, onCheckedChange = { autoStep = it }, modifier = Modifier.testTag("replay-auto-step")) })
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
    val fullscreenFocus = remember { FocusRequester() }
    LaunchedEffect(fullscreen) { if (fullscreen) fullscreenFocus.requestFocus() }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = fullscreen,
        onBackCompleted = { setFullscreen(false) })
    Column(Modifier.fillMaxSize().focusRequester(fullscreenFocus).onPreviewKeyEvent { event ->
        if (fullscreen && event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
            setFullscreen(false); true
        } else false
    }.focusable().padding(horizontal = if (tablet || fullscreen) 0.dp else 4.dp, vertical = if (tablet || fullscreen) 0.dp else 2.dp)) {
        if (!fullscreen) {
            Surface(Modifier.fillMaxWidth().testTag("replay-header"), shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(start = 4.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppLogo(24.dp, Modifier.testTag("replay-header-logo"))
                    Text(if (phone) "历史回放" else "历史回放 · 本地模拟", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Text("${spec.symbol} · 图表 ${chartFrame.label} · 推进 ${selectedStep.label}", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    Column(horizontalAlignment = Alignment.End) {
                        Text(chartBarDateTime(replayTime, sourceFrame, displayZone.zoneId),
                            Modifier.guideAnchor(GuideTarget.REPLAY_CLOCK).testTag("replay-clock"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        Text(replayZoneLabel, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    Box {
                        IconButton(onClick = { chooseTimeZone = true }, modifier = Modifier.size(36.dp).testTag("replay-clock-zone")) {
                            Icon(AppIcons.Language, "回放时区", Modifier.size(18.dp))
                        }
                        DropdownMenu(chooseTimeZone, { chooseTimeZone = false }, Modifier.widthIn(min = 208.dp).heightIn(max = 352.dp)) {
                            for (zone in zoneChoices) {
                                if (zone == ChartTimeZone.UTC_MINUS_12) HorizontalDivider()
                                DropdownMenuItem(text = { Text(zone.labelAt(replayTime)) },
                                    leadingIcon = { RadioButton(zone == displayZone, onClick = null) },
                                    modifier = Modifier.testTag("replay-timezone-${zone.name}"),
                                    onClick = {
                                        chooseTimeZone = false
                                        scope.launch { if (!selectDisplayZone(zone)) message = "回放时区保存失败，请重试" }
                                    })
                            }
                        }
                    }
                    ActionIcon(AppIcons.Close, "关闭回放", "replay-close", modifier = Modifier.size(36.dp), iconSize = 18.dp) {
                        playing = false; if (started) confirmExit = true else onDismiss()
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        visibleReplayHistoryError(historyError)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("replay-history-error")) }
        Box(Modifier.fillMaxWidth().weight(1f).then(if (fullscreen) Modifier.testTag("replay-fullscreen-workspace") else Modifier)) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 12.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    ChartToolbar(spec, input.instruments, { sym ->
                        if (sym != spec.symbol) {
                            if (sym in series) {
                                symbols[activeChart] = sym
                                message = null
                            } else if (started) { playing = false; switchTo = sym } else changeSymbol(sym)
                        }
                    }, chartFrame, { frame ->
                        if (!replayChartPeriodAvailable(spec.symbol, frame, input.minuteReplay)) {
                            message = "该品种的回放使用 1 分钟历史，请选择可用的图表周期"
                        } else if (regular && frame.seconds > Timeframe.DAY) message = "多日周期暂不支持常规时段"
                        else {
                            pendingSource = null; requestedRegularChart = null
                            frames[activeChart] = frame
                            if (regular && sourceFrame != chartSessionSource(spec.symbol, frame, true)) {
                                requestFinerHistory(chartSessionSource(spec.symbol, frame, true), activeChart)
                            } else if (frame.seconds < sourceFrame.seconds && sourceFrame.seconds % frame.seconds == 0) {
                                requestFinerHistory(frame)
                            } else message = null
                        }
                    }, intervals.copy(range = null), emptyList(), ChartToggle("指标 ${indicatorSettings.indicators.size}", true) {
                        editingIndicator = null
                        showIndicators = true
                    },
                        Modifier.fillMaxWidth(), additionalControls = {
                            AssistChip(onClick = { showHistory = !showHistory }, modifier = Modifier.testTag("replay-history-toggle"),
                                label = { Text("历史订单") }, leadingIcon = { Icon(AppIcons.History, null, Modifier.size(18.dp)) },
                                colors = AssistChipDefaults.assistChipColors(containerColor = if (showHistory) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh),
                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            Box(Modifier.guideAnchor(GuideTarget.REPLAY_LAYOUT)) {
                                ChartLayoutMenu(layout) { next ->
                                    for (index in layout.count until next.count) {
                                        val id = replayChartIds[index]
                                        if (id !in symbols && multiProduct) symbols[id] =
                                            products.filter { it.instrument != input.instrument }
                                                .getOrNull(index - 1)?.instrument?.symbol ?: input.instrument.symbol
                                    }
                                    layout = next
                                    if (activeChart !in replayChartIds.take(next.count)) activeChart = "main"
                                }
                            }
                            ChartSessionControls(if (regular) ChartSession.REGULAR else ChartSession.ELECTRONIC) { selected ->
                                pendingSource = null; requestedRegularChart = null
                                val nextRegular = selected == ChartSession.REGULAR
                                val unavailable = if (nextRegular) chartSessionCandles(emptyList(), spec.symbol, Timeframe.M1, true).second else null
                                if (unavailable != null) message = unavailable
                                else if (nextRegular && chartFrame.seconds > Timeframe.DAY) message = "多日周期暂不支持常规时段"
                                else if (nextRegular && sourceFrame != chartSessionSource(spec.symbol, chartFrame, true)) {
                                    requestFinerHistory(chartSessionSource(spec.symbol, chartFrame, true), activeChart)
                                } else { chartSessions[activeChart] = nextRegular; message = null }
                            }
                            AssistChip(onClick = { setFullscreen(!fullscreen) }, modifier = Modifier.testTag("replay-fullscreen"),
                                label = { Text(if (fullscreen) "退出全屏" else "图表全屏") },
                                leadingIcon = { Icon(if (fullscreen) AppIcons.FullscreenExit else AppIcons.Fullscreen, null, Modifier.size(18.dp)) })
                        }, singleRow = true)
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (!fullscreen && (!tablet || drawings.toolbarOpen)) DrawingToolbar(drawings, indicatorSettings.indicators.size,
                        { scope.launch { indicatorController.apply(IndicatorSettings()) } })
                    ChartSplitWorkspace(layout, activeChart, { id, cellModifier ->
                        val product = seriesFor(id)
                        val native = product.native
                        val instrument = displayedInstrument(product, replayEnd)
                        val window = product.window
                        val frame = frames[id] ?: input.timeframe
                        val cellDrawings = drawingsFor(id)
                        val cellRegular = chartSessions[id] ?: input.regular
                        val electronicFutures = (native != null || historyBroker?.descriptor?.environment?.isRithmicChartSource == true) &&
                            usesCmeElectronicSession(instrument.symbol)
                        val electronic = !cellRegular && frame.seconds in Timeframe.HOUR until Timeframe.DAY && electronicFutures
                        val useSource = frame.seconds >= sourceFrame.seconds && frame.seconds % sourceFrame.seconds == 0 &&
                            (frame.seconds < Timeframe.DAY || frame == sourceFrame || cellRegular && frame.seconds == Timeframe.DAY) &&
                            (!electronic || Timeframe.HOUR % sourceFrame.seconds == 0) &&
                            (!cellRegular || sourceFrame == chartSessionSource(instrument.symbol, frame, true))
                        val brokerFrame = if (native != null && !cellRegular && frame.isDaily) Timeframe.D1
                            else chartSessionSource(instrument.symbol, frame, cellRegular)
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
                        val pineRevealed = remember(product, product.bars, product.earlier, replayEnd) { product.displayed(replayEnd) }
                        val revealed = if (useSource) pineRevealed else emptyList()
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
                            val nativeDaily = other?.native != null && target == Timeframe.D1 && !targetRegular
                            if (other == null || target.seconds < sourceFrame.seconds || target.seconds >= Timeframe.DAY && !nativeDaily ||
                                target.seconds % sourceFrame.seconds != 0) {
                                pineCrossUnavailable[pair] = "跨品种回放需要已选品种及可由回放原始周期合成的日内周期"
                                continue
                            }
                            val raw = other.displayed(replayEnd, feed?.backAdjusted)
                            val electronicTarget = !targetRegular && target.seconds >= Timeframe.HOUR &&
                                (other.native != null || historyBroker?.descriptor?.environment?.isRithmicChartSource == true) &&
                                usesCmeElectronicSession(symbol)
                            val bars = if (nativeDaily) {
                                val from = other.window?.firstDaily ?: (other.bars.first().timeMs / dayMs * dayMs)
                                val until = (replayEnd / dayMs + 2) * dayMs
                                val daily by key(pair) {
                                    produceState<HistoricalRangeResult?>(null, symbol, from, until, replayHistoryRange) {
                                        if (from >= until || replayHistoryRange == null) return@produceState
                                        value = try { replayHistoryRange(symbol, Timeframe.D1, from, until) }
                                            catch (cancel: CancellationException) { throw cancel }
                                            catch (failure: Exception) { HistoricalRangeResult(emptyList(), failure.message ?: "回放日线读取失败") }
                                    }
                                }
                                daily?.let { data ->
                                    val plan = requireNotNull(other.native)
                                    val closed = plan.completed(data.candles, Timeframe.D1, replayEnd)
                                    val displayed = plan.rebase(closed, Timeframe.D1, replayEnd, feed?.backAdjusted)
                                    replaySecurityDailyBars(displayed, raw, symbol, replayEnd, plan.calendar)
                                }
                            } else runCatching {
                                replayChartBars(raw, raw.lastIndex, sourceFrame, target, symbol, targetRegular, electronicTarget)
                            }.getOrNull()
                            if (bars.isNullOrEmpty()) pineCrossUnavailable[pair] = "所请求品种在当前回放时间没有可用 K 线"
                            else {
                                pineCrossFeeds[pair] = bars
                                pineCrossPartial.add(pair)
                            }
                        }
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
                            val targetElectronic = !cellRegular && target.seconds in Timeframe.HOUR until Timeframe.DAY && electronicFutures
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
                                else if (history != null) pineFeeds[target] = native?.rebase(
                                    history.candles.takeWhile { it.timeMs + target.millis <= replayEnd }, target, replayEnd) ?: history.candles
                            } else if (target == Timeframe.D1 && !cellRegular) {
                                if (replayHistoryRange == null) pineUnavailable[target] = "回放无法读取跨周期日线历史"
                                else if (pineDaily != null) {
                                    val history = pineDaily!!
                                    if (history.candles.isEmpty() && history.warning != null)
                                        pineUnavailable[target] = history.warning ?: "回放日线读取失败"
                                    else {
                                        val closed = if (native == null) history.candles else native.rebase(
                                            native.completed(history.candles, Timeframe.D1, replayEnd),
                                            Timeframe.D1, replayEnd)
                                        val daily = replaySecurityDailyBars(closed, pineRevealed, instrument.symbol, replayEnd, native?.calendar)
                                        if (daily == null) pineUnavailable[target] = "回放当前日线缺少开盘前数据，请先向左加载历史"
                                        else { pineFeeds[target] = daily; pinePartial.add(target) }
                                    }
                                }
                            } else if (target.seconds >= sourceFrame.seconds && target.seconds % sourceFrame.seconds == 0 &&
                                (target.seconds < Timeframe.DAY || cellRegular && target == Timeframe.D1)) {
                                val bars = runCatching { replayChartBars(pineRevealed, pineRevealed.lastIndex, sourceFrame, target,
                                    instrument.symbol, cellRegular, targetElectronic) }
                                bars.onSuccess { pineFeeds[target] = it; pinePartial.add(target) }
                                    .onFailure { pineUnavailable[target] = it.message ?: "无法计算回放跨周期数据" }
                            } else pineUnavailable[target] = "回放数据周期不能生成所请求的跨周期 K 线"
                        }
                        val visible = remember(revealed, instrument.symbol, sourceFrame, frame, cellRegular, electronic, brokerBars, replayEnd, useSource) {
                            if (useSource) runCatching {
                                replayChartBars(revealed, revealed.lastIndex, sourceFrame, frame, instrument.symbol, cellRegular, electronic)
                            }.getOrElse { emptyList() }
                            else {
                                val raw = native?.completed(brokerBars, brokerFrame, replayEnd)
                                    ?: replayCompletedBrokerBars(brokerBars, brokerFrame, replayEnd, electronicFutures, instrument.symbol)
                                val completed = native?.rebase(raw, brokerFrame, replayEnd) ?: raw
                                if (cellRegular && frame.seconds <= Timeframe.DAY)
                                    runCatching { chartSessionCandles(completed, instrument.symbol, frame, true).first }.getOrElse { emptyList() }
                                else if (native != null && brokerFrame == Timeframe.D1 && frame.isDaily) native.calendarBars(completed, frame)
                                else completed
                            }
                        }
                        val currentHistoryRange by rememberUpdatedState(replayHistoryRange)
                        val pineWarmup = rememberPineWarmup(recordId.takeIf { native == null && (replayHistoryRange != null || historyBroker != null) },
                            instrument.symbol, frame, cellRegular, pineWarmupLimit, visible) { target, from, until ->
                            currentHistoryRange?.invoke(instrument.symbol, target, from, until)
                                ?: historyBroker?.historicalRange(instrument.symbol, target, from, until) ?: HistoricalRangeResult(emptyList())
                        }
                        val olderHistory = remember(historyBroker, instrument.symbol, frame, cellRegular, window, useSource, recordId) {
                            historyBroker?.takeIf { native == null && (window == null || !useSource && brokerFrame == Timeframe.D1 && replayHistoryRange != null) }?.let { broker ->
                                DesktopOlderHistory(broker, instrument.symbol, frame, cellRegular, scope, useCache = false,
                                    fetchRange = { source, from, until ->
                                        currentHistoryRange?.invoke(instrument.symbol, source, from, until)
                                            ?: broker.historicalRange(instrument.symbol, source, from, until)
                                    }, earliest = firstDaily ?: 0L)
                            }
                        }
                        DisposableEffect(olderHistory) { onDispose { olderHistory?.dispose() } }
                        SideEffect { olderHistory?.retainDisplaced(visible) }
                        val shown = remember(visible, olderHistory?.older) {
                            if (visible.isEmpty()) visible else olderHistory?.displayed(visible) ?: visible
                        }
                        val replayVersions = PineHistoryVersions(
                            native?.historyVersion(instrument.symbol, replayEnd, product.historyRevision, shown.isNotEmpty()),
                            pineFrames.mapNotNull { period -> native?.historyVersion(instrument.symbol, replayEnd,
                                product.historyRevision, !pineFeeds[period].isNullOrEmpty())?.let { period to it } }.toMap(),
                            pineCrossRequests.mapNotNull { target ->
                                val feed = pineSessionFeed(target.first)
                                val series = products.firstOrNull { it.instrument.symbol == (feed?.symbol ?: target.first) }
                                series?.native?.historyVersion(series.instrument.symbol, replayEnd, series.historyRevision,
                                    !pineCrossFeeds[target].isNullOrEmpty(), feed?.backAdjusted)?.let { target to it }
                            }.toMap())
                        val requestEarlier by rememberUpdatedState { loadEarlier(product) }
                        val earlier: ((Long) -> Unit)? = if (window != null && useSource)
                            remember(product) { { _: Long -> requestEarlier() } }
                        else remember(olderHistory) { olderHistory?.let { loader -> { before: Long -> loader.request(before) } } }
                        val mark = product.mark?.takeIf { native == null ||
                            native.timeline.at(it.timeMs)?.broker == instrument.nativeContinuous?.active }
                        val price = if (cellRegular && sourceFrame.seconds < Timeframe.DAY && (mark == null || !isRegularChartTime(mark.timeMs)))
                            visible.lastOrNull()?.close else mark?.close ?: revealed.lastOrNull()?.close
                        val cellDraft = draftFor(instrument).request(ticketInstrument(instrument)).takeIf {
                            draftSymbol == instrument.symbol && (native == null || orderBar(instrument, cellRegular) != null)
                        }
                        val rollNotice = if (instrument.nativeContinuous?.backAdjusted == true &&
                            pineRevealed.size < product.revealed(replayEnd).size) "回放时点缺少复权依据，较早区段暂不可见" else null
                        val orderSymbol = instrument.replayOrderSymbol
                        Box(cellModifier.testTag("replay-chart-$id").semantics { contentDescription = "回放 ${instrument.symbol} ${frame.label}" }.pointerInput(id) {
                            awaitPointerEventScope { while (true) { if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) activeChart = id } }
                        }) {
                            TradingChart(accountKey = "local-historical-replay-$recordId-$id", instrument = instrument,
                                quote = price?.let { Quote(it, it, replayEnd) }, candles = shown, timeframe = frame,
                                onTimeframe = { if (replayChartPeriodAvailable(instrument.symbol, it, input.minuteReplay)) frames[id] = it },
                                positions = state.positions.filter { it.symbol == orderSymbol },
                                trades = historyTrades.filter { it.symbol == orderSymbol }, selectedPositionId = null, focusedTrade = null,
                                draft = cellDraft, preview = cellDraft?.let { previewOrder(instrument, cellRegular, it) },
                                orders = chartOrders.filter { it.request.symbol == orderSymbol }, actions = chartActions(instrument, cellRegular, id),
                                executions = openExecutions.filter { it.symbol == orderSymbol },
                                onSide = { side ->
                                    activeChart = id
                                    openDraft(instrument, draftFor(instrument).withSide(side, ticketInstrument(instrument), quoteFor(instrument, cellRegular)))
                                },
                                modifier = Modifier.fillMaxSize(), indicators = if (cellDrawings.hideIndicators) emptyList() else indicatorSettings.indicators,
                                chrome = ChartChrome(drawings = cellDrawings, showDrawingFavorites = false,
                                    priceAxis = priceAxis, onPriceAxis = { priceAxis = it }, sharedToolbar = true, showHistory = showHistory,
                                    allIndicators = indicatorSettings.indicators,
                                    onIndicatorChanges = { configs -> scope.launch { indicatorController.apply(IndicatorSettings(configs)) } },
                                    indicatorListCollapsed = foldedIndicatorLists[id],
                                    onIndicatorListCollapsed = { foldedIndicatorLists[id] = it },
                                    onIndicatorVisibility = { indicator -> scope.launch {
                                        indicatorController.update { items -> items.map { if (it.id == indicator) it.copy(visible = !it.visible) else it } }
                                    } },
                                    onEditIndicator = { indicator, title ->
                                        activeChart = id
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
                                        indicatorController.update { items -> items.filterNot { it.id == indicator } }
                                    } },
                                    objectLayers = objectLayers,
                                    onDrawingPositionOrder = { drawing -> activeChart = id; orderFromDrawing(instrument, cellRegular, drawing) },
                                    onOpenOrderAt = { price ->
                                        activeChart = id
                                        openDraft(instrument, draftFor(instrument).copy(kind = OrderKind.LIMIT, entry = instrument.formatPrice(price)))
                                    },
                                    desktopAxisStyle = true, tabletCompactAxis = tablet, phoneContextMenu = phone, compactContextMenu = tablet,
                                    onNeedEarlierHistory = earlier, historyNotice = rollNotice ?: if (window != null && useSource) product.earlierNotice else olderHistory?.notice,
                                    replayAxisSession = "$recordId:$cellRegular",
                                    pineReplayTime = replayEnd,
                                    pineHistoryVersions = replayVersions,
                                    nativeRolls = native?.timeline?.observedRolls(replayEnd).orEmpty(),
                                    pineSecurityFeeds = pineFeeds, pineReplayPartialFrames = pinePartial, pineUnavailableFrames = pineUnavailable,
                                    pineLibraries = pineLibraries,
                                    pineWarmup = pineWarmup,
                                    onPineWarmupRequest = { pineWarmupLimit = it },
                                    pineElectronicSession = electronicFutures,
                                    onPineSecurityRequests = { pineFrames = it },
                                    pineCrossInstruments = products.map { displayedInstrument(it, replayEnd) },
                                    pineCrossFeeds = pineCrossFeeds, pineCrossUnavailable = pineCrossUnavailable,
                                    pineReplayCrossPartialFrames = pineCrossPartial,
                                    onPineCrossRequests = { pineCrossRequests = it },
                                    showNavigation = false, showWatermark = true, chartTimeZone = displayZone, chartTimeZoneLabel = replayZoneLabel,
                                    tradingDayDivider = tradingDayDivider, regularSession = cellRegular))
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
                    }, Modifier.weight(1f).fillMaxHeight(), favoriteDrawings = drawings, showFrames = !phone)
                    }

                }

                if (!fullscreen && panelOpen) Surface(Modifier.widthIn(min = if (tablet) 240.dp else 260.dp, max = if (tablet) 272.dp else 310.dp).fillMaxHeight().testTag("replay-side-panel"),
                    shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxSize().padding(if (tablet) 8.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("本地模拟", style = MaterialTheme.typography.titleMedium)
                                Text(spec.nativeContinuous?.let { "${spec.symbol} · ${it.active?.symbol ?: "月份待确认"}" } ?: spec.symbol,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        message?.let {
                            Text(it, color = if (completionFinalized && it.startsWith("本次回放")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (sideTab == 0) {
                            OrderTicket(ticketSpec, replayQuote, BrokerCapabilities(hedging = false), draft,
                                onDraft = { editDraft(spec, it) }, preview = draftPreview, busy = replayQuote == null,
                                onSubmit = { requestOrder(spec, regular) },
                                modifier = Modifier.weight(1f).fillMaxWidth().testTag("replay-order-ticket"), skipConfirmation = input.skipConfirmation,
                                accountName = "回放模拟账户", showPriceExplanation = false, showEstimates = false, compactFloating = tablet,
                                onClose = { panelOpen = false }, closeLabel = "收起下单面板", closeTag = "replay-order-collapse")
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
                            val oldPositions = state.positions.filter { position ->
                                val market = byOrderSymbol[position.symbol]
                                market?.actual != null && market.product.native?.timeline?.at(replayEnd)?.broker != market.actual.broker
                            }
                            if (oldPositions.isNotEmpty()) ReplaySection("旧月份持仓") {
                                for (position in oldPositions) {
                                    val actual = byOrderSymbol.getValue(position.symbol).instrument
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${position.symbol} · ${actual.formatQuantity(position.lotsHundredths)}",
                                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        TextButton(onClick = { requestLine(actual, false, LineAction.ClosePosition(position)) },
                                            enabled = orderBar(actual, false) != null) { Text("平仓") }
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
                        .onSizeChanged { controlSize = it },
                    Modifier.pointerInput(maxX, maxY) {
                        detectDragGestures { change, amount ->
                            change.consume()
                            val previous = replayControlsPosition ?: start
                            replayControlsPosition = Offset((previous.x + amount.x).coerceIn(0f, maxX), (previous.y + amount.y).coerceIn(0f, maxY))
                        }
                    },
                )
            }
            if (fullscreen && fullscreenTicket) FullscreenOrderOverlay(spec.symbol, { fullscreenTicket = false }, compact = tablet || phone) { modifier ->
                Column(modifier.padding(if (tablet || phone) 8.dp else 12.dp)) {
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    OrderTicket(ticketSpec, replayQuote, BrokerCapabilities(hedging = false), draft,
                        onDraft = { editDraft(spec, it) }, preview = draftPreview, busy = replayQuote == null,
                        onSubmit = { requestOrder(spec, regular) },
                        modifier = Modifier.weight(1f).fillMaxWidth().testTag("replay-order-ticket"), skipConfirmation = input.skipConfirmation,
                        accountName = "回放模拟账户", showPriceExplanation = false, showEstimates = false, compactFloating = tablet || phone,
                        onClose = { fullscreenTicket = false }, closeLabel = "关闭下单面板", closeTag = "replay-order-collapse")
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
                Metric("浮动盈亏", floatingPnl?.let { money(it, true) } ?: "—", color = TradingColors.pnl(floatingPnl), valueTag = "replay-floating")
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
    if (recordsExpanded) AlertDialog(onDismissRequest = { recordsExpanded = false },
        title = { Text("选择回放记录") },
        text = { Column(Modifier.widthIn(min = 320.dp, max = 500.dp).heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (savedRecords.isEmpty()) Text("暂无已保存的回放记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (savedRecords.any { saved -> temporaryRecords.any { it.id == saved.id } })
                Text("临时记录将在关闭回放后清除", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            savedRecords.forEach { saved ->
                Surface(onClick = { playing = false; report = saved; recordsExpanded = false },
                    modifier = Modifier.fillMaxWidth().testTag("replay-record-${saved.id}"), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${saved.symbol} · ${saved.trades.size} 笔", style = MaterialTheme.typography.titleSmall)
                            Text("${if (temporaryRecords.any { it.id == saved.id }) "临时 · " else ""}${saved.status} · ${Instant.fromEpochMilliseconds(saved.savedAtMs).toString().replace('T', ' ').take(16)} UTC",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { recordDeleteError = null; recordToDelete = saved },
                            modifier = Modifier.testTag("replay-record-delete-${saved.id}")) {
                            Icon(AppIcons.Delete, contentDescription = "删除回放记录", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(AppIcons.ChevronRight, null)
                    }
                }
            }
        } }, confirmButton = { TextButton(onClick = { recordsExpanded = false }, modifier = Modifier.testTag("replay-records-close")) { Text("关闭") } })
    recordToDelete?.let { saved -> AlertDialog(
        onDismissRequest = { recordToDelete = null; recordDeleteError = null },
        title = { Text("删除回放记录？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("将删除 ${saved.symbol} 的这条回放记录及其已平仓交易，删除后无法恢复。")
            if (saved.id == recordId && !completionFinalized) Text("这是当前回放的记录；删除后本次回放将不再自动保存，可在考核结束时选择保存。")
            recordDeleteError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("replay-record-delete-error")) }
        } },
        confirmButton = { TextButton(onClick = {
            runCatching {
                if (temporaryRecords.any { it.id == saved.id }) temporaryRecords.removeAll { it.id == saved.id }
                else requireNotNull(records).delete(saved.id)
            }.onSuccess {
                if (saved.id == recordId) currentRecordDeleted = true
                savedRecords = savedRecords.filterNot { it.id == saved.id }
                recordToDelete = null; recordDeleteError = null
            }.onFailure { recordDeleteError = "删除失败：${it.message ?: "请检查存储"}" }
        }, modifier = Modifier.testTag("replay-record-delete-confirm")) { Text("删除") } },
        dismissButton = { TextButton(onClick = { recordToDelete = null; recordDeleteError = null },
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
    if (showIndicators) {
        val edit = editingIndicator
        if (edit == null) IndicatorPickerDialog(indicatorController, localIndicatorLibrary,
            onConfirmPine = { config, anchors ->
                initialPineAnchors = anchors
                editingIndicator = config.id to config.indicatorTitle()
            }) { showIndicators = false }
        else IndicatorSettingsDialog(indicatorController, edit.first, edit.second, pineLibraries,
            pickingAnchor = pineInputPick != null,
            initialAnchors = initialPineAnchors,
            onPickAnchor = { anchor, apply -> pineInputPick = PineInputPick(activeChart, anchor, apply) }) {
            showIndicators = false
            editingIndicator = null
            pineInputPick = null
            initialPineAnchors = emptyList()
        }
    }
    lineToConfirm?.let { intent ->
        val action = intent.action
        AlertDialog(onDismissRequest = { lineToConfirm = null },
        title = { Text(if (action is LineAction.ClosePosition) "确认平仓" else "确认撤单") },
        text = { Text(if (action is LineAction.ClosePosition) "按当前回放价格平仓？" else "撤销此模拟挂单？") },
        confirmButton = { TextButton(onClick = { lineToConfirm = null; executeLine(intent) }, Modifier.testTag("replay-confirm-line")) { Text("确认") } },
        dismissButton = { TextButton(onClick = { lineToConfirm = null }) { Text("取消") } }) }
    orderToConfirm?.let { order ->
        val spec = order.instrument
        AlertDialog(onDismissRequest = { orderToConfirm = null },
        title = { Text("确认模拟订单") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${spec.symbol} · ${if (order.side == Side.BUY) "买入" else "卖出"} · ${when (order.kind) { OrderKind.MARKET -> "市价"; OrderKind.LIMIT -> "限价"; OrderKind.STOP -> "止损" }}")
            Text("数量 ${spec.formatQuantity(order.quantity)} ${spec.quantityUnit}")
            order.price?.let { Text("价格 ${spec.formatPrice(it)}") }
            Text("止损 ${order.stop?.let(spec::formatPrice) ?: "—"} · 止盈 ${order.target?.let(spec::formatPrice) ?: "—"}")
        } }, confirmButton = { TextButton(onClick = { orderToConfirm = null; executeOrder(order) }, modifier = Modifier.testTag("replay-confirm-order")) { Text("确认模拟下单") } },
        dismissButton = { TextButton(onClick = { orderToConfirm = null }, modifier = Modifier.testTag("replay-cancel-order")) { Text("取消") } }) }
    switchTo?.let { symbol -> AlertDialog(onDismissRequest = { switchTo = null }, title = { Text("切换回放品种？") },
        text = { Text("切换品种会结束当前回放，模拟仓位和挂单将清除；已保存的平仓记录可用于分析。") },
        confirmButton = { TextButton(onClick = { finishReplay { switchTo = null; changeSymbol(symbol) } }) { Text("切换品种") } },
        dismissButton = { TextButton(onClick = { switchTo = null }) { Text("取消") } }) }
    when (restartPrompt) {
        ReplayRestartPrompt.WARNING -> AlertDialog(onDismissRequest = { restartPrompt = null },
            title = { Text("重新开始回放？") },
            text = { Text("重新开始会回到原先选择的开始日期。本次模拟持仓将按回放价平仓，所有模拟挂单将撤销。") },
            confirmButton = { TextButton(onClick = { restartPrompt = ReplayRestartPrompt.SAVE },
                modifier = Modifier.testTag("replay-confirm-reset")) { Text("继续") } },
            dismissButton = { TextButton(onClick = { restartPrompt = null }) { Text("取消") } })
        ReplayRestartPrompt.SAVE -> AlertDialog(onDismissRequest = { restartPrompt = null; restartError = null },
            title = { Text(if (completionFinalized) "返回回放起点？" else "是否保存本次回放？") },
            text = { restartError?.let { Text(it, color = MaterialTheme.colorScheme.error) } },
            confirmButton = {
                if (completionFinalized) TextButton(onClick = { restartReplay() }, Modifier.testTag("replay-restart-finished")) { Text("重新开始") }
                else TextButton(onClick = { restartWithRecord(true) }, Modifier.testTag("replay-restart-save"),
                    enabled = records != null) { Text("保存并重新开始") }
            },
            dismissButton = {
                Row {
                    if (!completionFinalized) TextButton(onClick = { restartWithRecord(false) },
                        Modifier.testTag("replay-restart-discard")) { Text("不保存并重新开始") }
                    TextButton(onClick = { restartPrompt = null; restartError = null }) { Text("取消") }
                }
            })
        null -> Unit
    }
    if (confirmExit) AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("关闭回放？") },
        text = { Text(if (temporaryRecords.isNotEmpty()) "本次模拟仓位和挂单将清除；临时回放记录将随回放界面关闭而删除，已保存的记录仍可用于分析。"
            else "本次模拟仓位和挂单将清除；已保存的平仓记录可用于分析。") }, confirmButton = {
            TextButton(onClick = { finishReplay(onDismiss) }) { Text("关闭回放") }
        }, dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("取消") } })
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
                }, modifier = Modifier.fillMaxWidth().testTag("replay-success-save"), enabled = records != null,
                    colors = brandButtonColors()) { Text("保存本次回放") }
                OutlinedButton(onClick = {
                    val completed = currentRecord("已达成")
                    runCatching { records?.let { if (it.list().any { saved -> saved.id == recordId }) it.delete(recordId) } }.onSuccess {
                        temporaryRecords.removeAll { it.id == recordId }
                        temporaryRecords.add(completed)
                        currentRecordDeleted = true; completionFinalized = true; showSuccess = false
                        message = "本次回放仅临时保留，可查看分析或重新开始；关闭回放后清除。"
                    }
                        .onFailure { message = "回放记录删除失败：${it.message ?: "请检查存储"}" }
                }, modifier = Modifier.fillMaxWidth().testTag("replay-success-discard")) { Text("不保存本次回放") }
            }
        }
    }
    if (showFailure) AlertDialog(onDismissRequest = {}, title = { Text("回放考核失败") },
        text = { Column {
            Text(if (risk.dailyFailure) "账户触及最大日亏损。" else "账户触及最大总亏损。")
            Text("重新开始前将平仓并撤销剩余挂单。")
            restartError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = { restartWithRecord(true) }, modifier = Modifier.testTag("replay-failure-save"),
            enabled = records != null) { Text("保存记录并重新开始") } },
        dismissButton = { TextButton(onClick = { restartWithRecord(false) },
            modifier = Modifier.testTag("replay-failure-discard")) { Text("不保存并重新开始") } })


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

