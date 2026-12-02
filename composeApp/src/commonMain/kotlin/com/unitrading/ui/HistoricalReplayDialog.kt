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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.ReplayHistoryCounts
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.replayChartPeriodAvailable
import com.unitrading.app.ChartSession
import com.unitrading.app.ChartUndoCoordinator
import com.unitrading.app.IndicatorController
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
    val minuteCounts: Map<String, ReplayHistoryCounts> = emptyMap(),
    val minuteReplay: Boolean = false, val startTimeMs: Long? = null,
    val minuteWindows: Map<String, ReplayMinuteWindow> = emptyMap())

internal typealias ReplayMinuteLoader = suspend (symbol: String, from: Long, until: Long, backward: Boolean, limit: Int) -> ReplayHistoryPage

/** Hide the broker's continuous-series caveat in replay, without hiding actual data-loading errors. */
internal fun visibleReplayHistoryError(message: String?): String? = message?.split("；")
    ?.filterNot { "券商连续历史的拼接或复权规则未确认" in it }
    ?.joinToString("；")?.takeIf { it.isNotBlank() }

private data class ReplayOrderIntent(val side: Side, val kind: OrderKind, val price: Long?, val quantity: Long,
    val stop: Long?, val target: Long?)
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
    tradingDayDivider: TradingDayDividerSettings = TradingDayDividerSettings(),
    onDismiss: () -> Unit) {
    var selected by remember(input) { mutableStateOf(input.instrument) }
    var fineSnapshot by remember(input) { mutableStateOf<List<Candle>?>(null) }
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
            } else key(selected.symbol, rawFrame) {
                ReplayWorkspace(input.copy(instrument = selected), bars, rawFrame,
                    changeSymbol = { symbol -> input.instruments.firstOrNull { it.symbol == symbol }?.let {
                        selected = it; fineSnapshot = null; watch(symbol, input.rawFrame)
                    } }, history = history, watch = watch, revision = revision, drawingDefaults = drawingDefaults, globalDrawings = globalDrawings, historyError = historyError,
                    historyBroker = historyBroker, replayHistoryRange = replayHistoryRange, window = window, minutePage = minutePage,
                    records = records, temporaryRecords = temporaryRecords, intervals = intervals, tablet = tablet, phone = phone,
                    tradingDayDivider = tradingDayDivider,
                    fullscreen = fullscreen, onFullscreenChange = { fullscreen = it }, onDismiss = onDismiss)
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
    window: ReplayMinuteWindow?, minutePage: ReplayMinuteLoader?,
    temporaryRecords: MutableList<ReplayRecord>, intervals: IntervalOptions, tablet: Boolean, phone: Boolean,
    tradingDayDivider: TradingDayDividerSettings,
    fullscreen: Boolean, onFullscreenChange: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val spec = input.instrument
    var bars by remember { mutableStateOf(initialBars) }
    var sourceFrame by remember { mutableStateOf(initialFrame) }
    val resetIndex = remember(initialBars, input.startTimeMs) {
        input.startTimeMs?.let { lowerBound(initialBars, it) - 1 }
            ?: (initialBars.size - 100).coerceIn(0, initialBars.lastIndex)
    }
    val startTime = input.startTimeMs ?: initialBars[resetIndex].timeMs
    var state by remember { mutableStateOf(ReplayState(resetIndex)) }
    var moreAhead by remember { mutableStateOf(window?.after?.hasMore == true) }
    var forwardJob by remember { mutableStateOf<Job?>(null) }
    var queuedStep by remember { mutableStateOf(false) }
    var earlierMinutes by remember { mutableStateOf(emptyList<Candle>()) }
    var earlierJob by remember { mutableStateOf<Job?>(null) }
    var earlierNotice by remember { mutableStateOf<String?>(null) }
    var earlierExhausted by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var speed by remember { mutableDoubleStateOf(1.0) }
    var stepFrame by remember { mutableStateOf(sourceFrame) }
    var autoStep by remember { mutableStateOf(true) }
    var draft by remember { mutableStateOf(OrderDraft(quantity = spec.formatQuantity(spec.minLotsHundredths.coerceAtLeast(spec.lotStepHundredths)))) }
    var showDraft by remember { mutableStateOf(false) }
    var lineToConfirm by remember { mutableStateOf<LineAction?>(null) }
    val quantity = draft.quantity
    val stop = draft.stopLoss.takeIf { draft.stopLossEnabled }.orEmpty()
    val target = draft.takeProfit.takeIf { draft.takeProfitEnabled }.orEmpty()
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
    val orderKind = draft.kind
    val orderPrice = draft.entry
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
    val frames = remember { mutableStateMapOf<String, Timeframe>() }
    val chartFrame = frames[activeChart] ?: input.timeframe
    val chartSessions = remember { mutableStateMapOf<String, Boolean>() }
    val regular = chartSessions[activeChart] ?: input.regular
    var pendingSource by remember { mutableStateOf<Timeframe?>(null) }
    var requestedRegularChart by remember { mutableStateOf<String?>(null) }
    var priceAxis by remember { mutableStateOf(input.priceAxis) }
    val stepChoices = remember(chartFrame, sourceFrame) { replayStepOptions(chartFrame, sourceFrame) }
    val selectedStep = if (autoStep) stepChoices.firstOrNull() ?: chartFrame else stepFrame.takeIf { it in stepChoices } ?: stepChoices.firstOrNull() ?: chartFrame
    var showIndicators by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(true) }
    val indicatorController = remember { IndicatorController(MemorySnapshotStore()) }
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
    fun drawingsFor(id: String): ChartDrawings = replayDrawings.getOrPut(id) {
        ChartDrawings(DrawingLibrary(MemorySnapshotStore()), replayLibraries.first, replayLibraries.second, replayLibraries.third)
            .also { it.bind(spec.symbol) }
    }
    val drawings = drawingsFor(activeChart)
    remember(indicatorController, drawings, objectLayers) { ChartUndoCoordinator(indicatorController, drawings, objectLayers, scope) }.scope = scope
    val current = bars.getOrNull(state.index)
    val beforeStart = current == null || current.timeMs < startTime
    val replayTime = if (beforeStart) startTime else requireNotNull(current).timeMs
    val replayEnd = if (beforeStart) startTime else replayTime + sourceFrame.millis
    val canStep = (state.index < bars.lastIndex || moreAhead) && !risk.failed && !risk.targetReached
    fun tradingBar(): Candle = checkNotNull(current?.takeUnless { beforeStart }) { "请先播放或前进一步，再提交模拟订单" }
    val regularIndices = remember(bars, regular, sourceFrame) {
        if (regular && sourceFrame.seconds < Timeframe.DAY) bars.indices.filter { isRegularChartTime(bars[it].timeMs) } else emptyList()
    }
    fun useFinerHistory(frame: Timeframe, data: List<Candle>): Boolean {
        val sorted = data.sortedBy(Candle::timeMs)
        val end = replayEnd
        val index = sorted.binarySearch { (it.timeMs + frame.millis).compareTo(end) }.let { if (it < 0) -it - 2 else it }
        if (index !in sorted.indices || sorted[index].timeMs + frame.millis != end) {
            message = "券商的 ${frame.label} 历史未覆盖当前回放时刻"
            return false
        }
        state = state.copy(index = index)
        bars = sorted.toList(); sourceFrame = frame; message = null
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
    fun loadAhead() {
        if (!moreAhead || forwardJob?.isActive == true || window == null || minutePage == null) return
        val from = bars.last().timeMs + Timeframe.M1.millis
        val limit = REPLAY_MINUTE_BATCH - (bars.lastIndex - state.index)
        if (limit <= 0) return
        val activeRecord = recordId
        forwardJob = scope.launch {
            try {
                val page = minutePage(spec.symbol, from, window.bounds.end, false, limit)
                if (recordId != activeRecord) return@launch
                if (page.candles.isNotEmpty()) {
                    val retained = (state.index - REPLAY_MINUTE_BATCH).coerceAtLeast(0)
                    bars = bars.drop(retained) + page.candles
                    state = state.copy(index = state.index - retained)
                }
                moreAhead = page.hasMore
                if (!moreAhead && state.index == bars.lastIndex) { playing = false; queuedStep = false }
                visibleReplayHistoryError(page.warnings.takeIf { it.isNotEmpty() }?.joinToString("；"))?.let { message = it }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                playing = false
                queuedStep = false
                message = failure.message ?: "下一批 1 分钟回放数据读取失败"
            } finally { if (recordId == activeRecord) forwardJob = null }
        }
    }
    val visibleFrom = if (window == null) 0 else (state.index - REPLAY_MINUTE_BATCH).coerceAtLeast(0)
    fun loadEarlier() {
        if (window == null || minutePage == null || earlierJob?.isActive == true || earlierExhausted) return
        val until = earlierMinutes.firstOrNull()?.timeMs ?: bars[visibleFrom].timeMs
        if (until <= window.bounds.start) return
        playing = false; queuedStep = false
        earlierNotice = "正在读取更早的回放 K 线…"
        earlierJob = scope.launch {
            try {
                val page = minutePage(spec.symbol, window.bounds.start, until, true, REPLAY_MINUTE_BATCH)
                earlierMinutes = page.candles + earlierMinutes
                earlierExhausted = !page.hasMore
                earlierNotice = visibleReplayHistoryError(page.warnings.takeIf { it.isNotEmpty() }?.joinToString("；"))
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { earlierNotice = failure.message ?: "更早的回放 K 线读取失败" }
        }
    }
    fun accept(next: ReplayState, evaluationBar: Candle? = null) {
        val sourceBar = evaluationBar ?: bars[next.index]
        val reconstructed = replaySoftStopAfterAdditions(spec, riskConfig, risk, state, next, sourceBar)
        val softPrice = reconstructed?.price ?: replaySoftStopPrice(spec, riskConfig, risk, state, next, sourceBar)
        var checked = reconstructed?.state ?: next
        if (softPrice != null) {
            checked = checked.copy(pending = emptyList())
            checked.positions.toList().forEach { position ->
                checked = checked.close(spec, position, softPrice, sourceBar.timeMs, "每日软止损自动平仓")
            }
        }
        // Once flattened, later prices in this OHLC bar cannot affect the closed position.
        val bar = if (softPrice == null) sourceBar else sourceBar.copy(open = softPrice, high = softPrice, low = softPrice, close = softPrice)
        val realized = checked.trades.fold(0L) { n, trade -> checkedAdd(n, trade.pnlMicros) }
        val floating = checked.positions.fold(0L) { n, p -> checkedAdd(n,
            checkedAdd(checked.positionGrossPnl(spec, p, bar.close),
                -checkedAdd(p.entryFeeMicros, commission(spec, p.lotsHundredths)))) }
        val balance = checkedAdd(riskConfig.initialMicros, realized)
        val equity = checkedAdd(balance, floating)
        var observedEquity = equity
        val wasDailyHit = risk.dailyLossHit
        val wasConsistencyHit = risk.consistencyHit
        risk = risk.observe(riskConfig, bar.timeMs, balance, equity)
        // Intrabar prices can cross a risk line and recover before the candle closes.
        if (checked.index > state.index && checked.positions.isNotEmpty()) {
            val worstFloating = checked.positions.fold(0L) { n, p ->
                val price = if (p.side == Side.BUY) bar.low else bar.high
                checkedAdd(n, checkedAdd(checked.positionGrossPnl(spec, p, price),
                    -checkedAdd(p.entryFeeMicros, commission(spec, p.lotsHundredths))))
            }
            observedEquity = minOf(equity, checkedAdd(balance, worstFloating))
            risk = risk.observe(riskConfig, bar.timeMs, balance, observedEquity).copy(lastEquity = equity)
        }
        val softLocked = risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT
        var accepted = if (risk.failed || softLocked) checked.copy(pending = emptyList()) else checked
        // A changed ledger may not have a safely reconstructible intrabar trigger; flatten at the known close.
        if (softLocked && !risk.failed && accepted.positions.isNotEmpty()) {
            accepted.positions.toList().forEach { position ->
                accepted = accepted.close(spec, position, sourceBar.close, sourceBar.timeMs, "每日软止损自动平仓")
            }
            val settled = accepted.closingEquity(spec, riskConfig, sourceBar.close)
            risk = risk.observe(riskConfig, sourceBar.timeMs, settled, settled).copy(dailyLossHit = true)
        }
        val profitTrigger = replayProfitTrigger(spec, riskConfig, risk, state, accepted, bar)
        if (profitTrigger != null) {
            accepted = accepted.copy(pending = emptyList())
            val reason = if (profitTrigger.kind == ReplayProfitKind.TARGET) "盈利目标自动平仓" else "一致性自动平仓"
            accepted.positions.toList().forEach { position ->
                accepted = accepted.close(spec, position, profitTrigger.price, bar.timeMs, reason)
            }
            val settled = accepted.closingEquity(spec, riskConfig, profitTrigger.price)
            risk = risk.observe(riskConfig, bar.timeMs, settled, settled).copy(
                targetReached = profitTrigger.kind == ReplayProfitKind.TARGET,
                consistencyHit = profitTrigger.kind == ReplayProfitKind.CONSISTENCY)
        }
        val tradeChanged = accepted.trades.size != state.trades.size
        if (equityPoints.isEmpty() || tradeChanged || bar.timeMs - equityPoints.last().timeMs >= 900_000L || risk.failed) {
            val sampled = if (risk.failed && next.index > state.index) observedEquity
                else if (profitTrigger != null) risk.lastEquity else equity
            val point = ReplayEquityPoint(bar.timeMs, sampled)
            if (equityPoints.lastOrNull()?.timeMs == bar.timeMs) equityPoints[equityPoints.lastIndex] = point else equityPoints.add(point)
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
        val index = if (!regular || sourceFrame.seconds >= Timeframe.DAY) state.index else {
            val found = regularIndices.binarySearch(state.index).let { if (it < 0) -it - 2 else it }
            regularIndices.getOrNull(found) ?: error("禁止过夜：没有可用的常规时段平仓 K 线")
        }
        val bar = bars[index]
        var closed = state.copy(pending = emptyList())
        for (position in state.positions) closed = closed.close(spec, position, bar.close, bar.timeMs + sourceFrame.millis, "禁止过夜自动平仓")
        accept(closed)
        message = "禁止过夜：已按截止前最后一根可用 K 线收盘价平仓，并撤销挂单。"
    }
    fun step() {
        if (selectedStep !in stepChoices) { playing = false; message = "当前回放数据不支持所选图表周期的步长"; return }
        val atTail = state.index >= bars.lastIndex
        val stepCrossesBatch = !beforeStart && moreAhead && replayTime + selectedStep.millis > bars.last().timeMs
        if (atTail || stepCrossesBatch) {
            if (moreAhead) { queuedStep = !playing; loadAhead() } else playing = false
            return
        }
        earlierJob?.cancel()
        earlierMinutes = emptyList(); earlierNotice = null; earlierExhausted = false
        val last = if (beforeStart) {
            if (regular && sourceFrame.seconds < Timeframe.DAY) {
                val firstRegular = regularIndices.binarySearch(state.index + 1).let { if (it < 0) -it - 1 else it }
                regularIndices.getOrNull(firstRegular) ?: bars.lastIndex
            } else state.index + 1
        } else replayStepEnd(bars, state.index, selectedStep)
        while (state.index < last) {
            if (state.index >= bars.lastIndex || risk.failed || risk.targetReached) { playing = false; return }
            val previous = bars.getOrNull(state.index)
            val next = bars[state.index + 1]
            val action = try {
                if (previous != null && !riskConfig.allowOvernight && (state.positions.isNotEmpty() || state.pending.isNotEmpty()))
                    replayCutoffAction(previous.timeMs + sourceFrame.millis, next.timeMs, next.timeMs + sourceFrame.millis, riskConfig.overnightCutoffMinutes)
                else ReplayCutoffAction.NONE
            } catch (failure: Exception) { playing = false; message = failure.message ?: "无法计算过夜时间"; return }
            if (action == ReplayCutoffAction.BEFORE_NEXT) {
                val closed = runCatching { flattenBeforeOvernight() }
                if (closed.isFailure) { playing = false; message = closed.exceptionOrNull()?.message; return }
                if (risk.failed || risk.targetReached) { playing = false; return }
            }
            if (regular && sourceFrame.seconds < Timeframe.DAY && !isRegularChartTime(bars[state.index + 1].timeMs)) {
                state = state.copy(index = state.index + 1)
                if (action == ReplayCutoffAction.AFTER_NEXT) {
                    val closed = runCatching { flattenBeforeOvernight() }
                    if (closed.isFailure) { playing = false; message = closed.exceptionOrNull()?.message; return }
                }
                started = true
                continue
            }
            val result = runCatching {
                val nextBar = bars[state.index + 1]
                val pendingAtOpen = replaySinglePendingAtOpen(spec, state, nextBar)
                val pendingProfitAtOpen = pendingAtOpen?.let { replayProfitAtOpen(spec, riskConfig, risk, it, nextBar) } == true
                if (replayProfitAtOpen(spec, riskConfig, risk, state, nextBar) || pendingProfitAtOpen) {
                    val openingBar = nextBar.copy(high = nextBar.open, low = nextBar.open, close = nextBar.open)
                    accept((if (pendingProfitAtOpen) pendingAtOpen!! else state).copy(index = state.index + 1, lastNotice = null), openingBar)
                } else {
                    val softPrice = replaySoftStopBeforeAdvance(spec, riskConfig, risk, state, nextBar)
                    val pendingSoftPrice = pendingAtOpen?.let { replaySoftStopBeforeAdvance(spec, riskConfig, risk, it, nextBar) }
                    if (softPrice != null || pendingSoftPrice != null) {
                        val triggerPrice = softPrice ?: pendingSoftPrice!!
                        val triggerBar = nextBar.copy(open = triggerPrice, high = triggerPrice, low = triggerPrice, close = triggerPrice)
                        accept((if (softPrice == null) pendingAtOpen!! else state).copy(index = state.index + 1, lastNotice = null), triggerBar)
                    } else {
                        val pendingProfitBeforeTp = pendingAtOpen?.let { replayProfitPrecedesTakeProfit(spec, riskConfig, risk, it, nextBar) } == true
                        val nextState = if (pendingProfitBeforeTp) pendingAtOpen!!.copy(index = state.index + 1, lastNotice = null)
                            else if (replayProfitPrecedesTakeProfit(spec, riskConfig, risk, state, nextBar)) state.copy(index = state.index + 1, lastNotice = null)
                            else state.advance(spec, nextBar)
                        accept(nextState)
                    }
                }
            }
            if (result.isFailure) { playing = false; message = result.exceptionOrNull()?.message ?: "回放撮合失败"; return }
            if (action == ReplayCutoffAction.AFTER_NEXT) {
                val closed = runCatching { flattenBeforeOvernight() }
                if (closed.isFailure) { playing = false; message = closed.exceptionOrNull()?.message; return }
            }
            started = true
        }
        if (state.index == bars.lastIndex && !moreAhead) playing = false
    }
    val lastBarTime = bars.last().timeMs
    LaunchedEffect(playing, speed, state.index, lastBarTime) {
        if (playing && state.index < bars.lastIndex) {
            delay((1000.0 / speed).roundToLong().coerceAtLeast(50)); step()
        } else if (playing && moreAhead) loadAhead()
    }
    LaunchedEffect(queuedStep, lastBarTime) {
        if (queuedStep && state.index < bars.lastIndex) { queuedStep = false; step() }
    }
    LaunchedEffect(started, state.index, lastBarTime, recordId) {
        if (started && bars.lastIndex - state.index in 1..100) loadAhead()
    }
    fun executeOrder(order: ReplayOrderIntent) {
        runCatching {
            val current = tradingBar()
            require(!risk.failed) { "已触及模拟回撤限额，不能新开仓" }
            require(!risk.targetReached) { "已达到盈利目标，不能新开仓" }
            require(!(risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT)) { "已触及每日软止损，下一交易日前禁止开仓" }
            require(!risk.consistencyHit) { "已达到今日一致性盈利上限，下一交易日前禁止开仓" }
            require(riskConfig.allowOvernight || !replayOvernightBlocked(current.timeMs + sourceFrame.millis, riskConfig.overnightCutoffMinutes)) { "禁止过夜：当前处于平仓后至下一交易日开始的限制时段" }
            val marketableLimit = order.kind == OrderKind.LIMIT && order.price != null &&
                if (order.side == Side.BUY) order.price >= current.close else order.price <= current.close
            val next = if (order.kind == OrderKind.MARKET || marketableLimit)
                state.open(spec, current, order.side, order.quantity, order.stop, order.target)
            else state.enqueue(spec, order.side, order.kind, order.quantity, order.price ?: error("请输入挂单价格"), order.stop, order.target, current.close)
            accept(next)
        }.onSuccess {
            started = true
            showDraft = false
            if (fullscreen) fullscreenTicket = false
        }
            .onFailure { message = it.message ?: "无法模拟下单" }
    }
    fun requestOrder(side: Side, kind: OrderKind = orderKind, price: Long? = if (kind == OrderKind.MARKET) null else spec.parsePrice(orderPrice)) {
        runCatching {
            val current = tradingBar()
            require(!risk.failed) { "已触及模拟回撤限额，不能新开仓" }
            require(!risk.targetReached) { "已达到盈利目标，不能新开仓" }
            require(!(risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT)) { "已触及每日软止损，下一交易日前禁止开仓" }
            require(!risk.consistencyHit) { "已达到今日一致性盈利上限，下一交易日前禁止开仓" }
            require(riskConfig.allowOvernight || !replayOvernightBlocked(current.timeMs + sourceFrame.millis, riskConfig.overnightCutoffMinutes)) { "禁止过夜：当前处于平仓后至下一交易日开始的限制时段" }
            require(!regular || sourceFrame.seconds >= Timeframe.DAY || isRegularChartTime(current.timeMs)) { "当前回放时间不在常规时段，请前进到开市时间" }
            val qty = spec.parseQuantity(quantity) ?: error("请输入有效数量")
            require(kind == OrderKind.MARKET || price != null) { "请输入挂单价格" }
            ReplayOrderIntent(side, kind, price, qty,
                if (stop.isBlank()) null else spec.parsePrice(stop) ?: error("请输入有效止损价"),
                if (target.isBlank()) null else spec.parsePrice(target) ?: error("请输入有效止盈价"))
        }.onSuccess { order ->
            message = null; playing = false
            if (input.skipConfirmation) executeOrder(order) else orderToConfirm = order
        }.onFailure { message = it.message ?: "无法模拟下单" }
    }
    fun pendingId(id: String): Long = id.removePrefix("replay-order-").toLongOrNull() ?: error("模拟挂单不存在")
    fun pendingPreview(id: String, price: Long, sl: Long?, tp: Long?): OrderPreview = runCatching {
        state.modifyPending(spec, pendingId(id), price, sl, tp, tradingBar().close)
        OrderPreview(price)
    }.getOrElse { OrderPreview(null, errors = listOf(it.message ?: "模拟挂单修改无效")) }
    val ticketSpec = if (spec.isContinuous && spec.executionSymbol == null) spec.copy(isContinuous = false) else spec
    val replayQuote = current?.takeUnless { beforeStart }?.let { Quote(it.close, it.close, it.timeMs) }
    fun previewOrder(order: OrderRequest): OrderPreview = runCatching {
        val current = tradingBar()
        require(!risk.failed) { "已触及回撤限制" }
        require(!risk.targetReached) { "已达到盈利目标，不能新开仓" }
        require(!(risk.dailyLossHit && riskConfig.dailyLossMode == ReplayDailyLoss.SOFT)) { "已触及每日软止损，下一交易日前禁止开仓" }
        require(!risk.consistencyHit) { "已达到今日一致性盈利上限，下一交易日前禁止开仓" }
        require(riskConfig.allowOvernight || !replayOvernightBlocked(current.timeMs + sourceFrame.millis, riskConfig.overnightCutoffMinutes)) { "当前处于禁止过夜限制时段" }
        require(!regular || sourceFrame.seconds >= Timeframe.DAY || isRegularChartTime(current.timeMs)) { "当前回放时间不在常规时段" }
        val price = order.entryPrice ?: current.close
        val marketable = order.kind == OrderKind.MARKET || order.kind == OrderKind.LIMIT &&
            if (order.side == Side.BUY) price >= current.close else price <= current.close
        if (marketable) state.open(spec, current, order.side, order.lotsHundredths, order.stopLoss, order.takeProfit)
        else state.enqueue(spec, order.side, order.kind, order.lotsHundredths, price, order.stopLoss, order.takeProfit, current.close)
        OrderPreview(if (marketable) current.close else price, feesKnown = false, marginKnown = false)
    }.getOrElse { OrderPreview(null, errors = listOf(it.message ?: "模拟订单无效")) }
    /** Prepare the same drawing order as the main chart, but only for the replay's private ledger. */
    fun orderFromDrawing(drawing: com.unitrading.chart.drawing.Drawing) {
        panelOpen = true; sideTab = 0; playing = false
        val result = runCatching {
            val order = com.unitrading.chart.drawing.positionDrawingOrder(drawing, ticketSpec, requireNotNull(replayQuote) { "请先播放或前进一步" })
            val preview = previewOrder(order)
            require(preview.valid) { preview.errors.firstOrNull() ?: "模拟订单无效" }
            ReplayOrderIntent(order.side, order.kind, order.entryPrice, order.lotsHundredths, order.stopLoss, order.takeProfit)
        }
        result.onSuccess { order ->
            playing = false; message = null; orderToConfirm = order
        }.onFailure { message = it.message ?: "无法从绘图创建模拟挂单" }
    }
    val draftRequest = draft.request(ticketSpec)
    val draftPreview = draftRequest?.let(::previewOrder)
    fun prepareDraft(side: Side, kind: OrderKind, price: Long?) {
        playing = false; sideTab = 0; panelOpen = true; showDraft = true
        if (fullscreen) fullscreenTicket = true
        draft = OrderDraft(side, kind, draft.quantity, price?.takeUnless { kind == OrderKind.MARKET }?.let(spec::formatPrice).orEmpty())
        message = null
    }
    fun executeLine(action: LineAction) {
        runCatching {
            when (action) {
                is LineAction.ClosePosition -> accept(state.close(spec, action.position, tradingBar().close, replayTime, "手动平仓"))
                is LineAction.CancelOrder -> state = state.copy(pending = state.pending.filterNot { "replay-order-${it.id}" == action.order.id })
                is LineAction.RemoveProtection -> state = state.protect(spec, action.position, tradingBar().close,
                    if (action.stop) null else action.position.stopLoss, if (action.stop) action.position.takeProfit else null)
                is LineAction.RemovePendingProtection -> state = state.modifyPending(spec, pendingId(action.order.id), action.order.request.entryPrice ?: error("挂单价格无效"),
                    if (action.stop) null else action.order.request.stopLoss, if (action.stop) action.order.request.takeProfit else null, tradingBar().close)
                is LineAction.RemoveDraftProtection -> draft = draft.withProtectionEnabled(ticketSpec, replayQuote, action.stop, false)
                LineAction.SubmitDraft -> requestOrder(draft.side, draft.kind, if (draft.kind == OrderKind.MARKET) null else ticketSpec.parsePrice(draft.entry))
                LineAction.CloseDraft -> showDraft = false
                LineAction.EditDraftQuantity -> Unit
            }
        }.onFailure { message = it.message }
    }
    fun requestLine(action: LineAction) {
        if (!input.skipConfirmation && (action is LineAction.ClosePosition || action is LineAction.CancelOrder)) {
            playing = false; lineToConfirm = action
        } else executeLine(action)
    }
    val localChartActions = ChartOrderActions(
        estimateDraft = { it to previewOrder(it) },
        onDraftEntry = { price -> draft = draft.copy(entry = ticketSpec.formatPrice(price)); showDraft = true },
        onDraftProtection = { isStop, price -> draft = draft.withProtectionPrice(isStop, ticketSpec.formatPrice(price)); showDraft = true }, editPending = true,
        estimatePending = { id, price -> state.pending.firstOrNull { "replay-order-${it.id}" == id }?.let { pendingPreview(id, price, it.stop, it.target) } ?: OrderPreview(null) },
        onPendingEntry = { order, price -> runCatching { state.modifyPending(spec, pendingId(order.id), price, order.request.stopLoss, order.request.takeProfit, tradingBar().close) }
            .onSuccess { state = it; message = null }.onFailure { message = it.message } }, editPendingProtection = true,
        estimatePendingProtection = { id, sl, tp -> state.pending.firstOrNull { "replay-order-${it.id}" == id }?.let { pendingPreview(id, it.price, sl, tp) } ?: OrderPreview(null) },
        onPendingProtection = { order, sl, tp -> runCatching { state.modifyPending(spec, pendingId(order.id), order.request.entryPrice ?: error("挂单价格无效"), sl, tp, tradingBar().close) }
            .onSuccess { state = it; message = null }.onFailure { message = it.message } },
        onProtection = { position, sl, tp -> runCatching { state.protect(spec, position, tradingBar().close, sl, tp) }
            .onSuccess { state = it; message = null }.onFailure { message = it.message } },
        onLineAction = { action -> requestLine(action) }, addPositionProtection = true, removeProtection = true,
        addProtection = true, draftQuantity = draft.quantity, onDraftQuantity = { draft = draft.copy(quantity = it) },
        inlineDraftQuantity = true, directDraftSubmit = true,
        entryKinds = OrderKind.entries.toSet(), entryLots = spec.parseQuantity(quantity),
        onEntryOrder = { side, kind, price -> prepareDraft(side, kind, price) },
        positionPnlOverride = { position, quote ->
            runCatching {
                val exit = if (position.side == Side.BUY) quote.bid else quote.ask
                state.positionGrossPnl(spec, position, exit)
            }.getOrNull()
        },
        positionExitPnlOverride = { position, quantity, exit ->
            runCatching {
                val closedLots = minOf(quantity, position.lotsHundredths)
                val entryFee = if (closedLots == position.lotsHundredths) position.entryFeeMicros
                    else multiplyDivide(position.entryFeeMicros, closedLots, 1, position.lotsHundredths)
                checkedAdd(state.positionGrossPnl(spec, position, exit, closedLots),
                    -checkedAdd(entryFee, commission(spec, closedLots)))
            }.getOrNull()
        },
    )
    val chartOrders = remember(state.pending, spec) { state.pending.map { order ->
        PendingOrder("replay-order-${order.id}", OrderRequest(spec.executionSymbol ?: spec.symbol, order.side, order.kind,
            order.quantity, order.price, order.stop, order.target), createdAtMs = replayTime, editable = true, protectionEditable = true)
    } }
    fun closedTrades(ledger: ReplayState) = ledger.trades.mapIndexed { index, trade ->
        val p = trade.position
        ClosedTrade("replay-trade-$index", p.id, p.symbol, p.side, p.lotsHundredths, p.entryPrice, trade.exit,
            p.openedAtMs, trade.exitTimeMs, trade.pnlMicros, trade.reason)
    }
    val historyTrades = remember(state.trades) { closedTrades(state) }
    fun currentRecord(status: String = if (risk.failed) "失败" else if (risk.targetReached) "已达成" else "进行中",
        ledger: ReplayState = state): ReplayRecord {
        val equity = runCatching { ledger.closingEquity(spec, riskConfig, current?.close ?: 0) }.getOrNull()
        val finalEquity = if (risk.failed && ledger === state) equityPoints.lastOrNull()?.equityMicros ?: equity else equity
        val samples = listOf(ReplayEquityPoint(startTime, riskConfig.initialMicros)) + equityPoints
        val completedSamples = if (finalEquity == null) samples else
            samples.dropLastWhile { it.timeMs == replayTime } + ReplayEquityPoint(replayTime, finalEquity)
        return ReplayRecord(recordId, spec.symbol, spec.currency, riskConfig.initialMicros,
            Clock.System.now().toEpochMilliseconds(), closedTrades(ledger), status, replayTime, finalEquity,
            completedSamples, spec.priceDecimals, description, startedAtMs = startTime)
    }
    LaunchedEffect(started, historyTrades, riskConfig.initialMicros, recordId, showSuccess, showFailure, currentRecordDeleted, completionFinalized) {
        if (started && !showSuccess && !showFailure && !currentRecordDeleted && !completionFinalized && historyTrades.isNotEmpty() && records != null) {
            runCatching { records.save(currentRecord()) }.onFailure { message = "回放记录保存失败：${it.message ?: "请检查存储"}" }
        }
    }
    fun restartReplay() {
        forwardJob?.cancel()
        earlierJob?.cancel()
        forwardJob = null; earlierJob = null; earlierMinutes = emptyList(); earlierNotice = null; earlierExhausted = false
        playing = false; queuedStep = false; started = false
        bars = initialBars; sourceFrame = initialFrame; state = ReplayState(resetIndex); moreAhead = window?.after?.hasMore == true
        pendingSource = null; requestedRegularChart = null
        risk = ReplayRiskState.initial(riskConfig)
        equityPoints.clear(); description = ""; showFailure = false; showSuccess = false; message = null; currentRecordDeleted = false; completionFinalized = false
        restartPrompt = null; restartError = null
        draft = OrderDraft(quantity = spec.formatQuantity(spec.minLotsHundredths.coerceAtLeast(spec.lotStepHundredths)))
        showDraft = false; fullscreenTicket = false; orderToConfirm = null; lineToConfirm = null
        recordId = "${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
    }
    fun restartWithRecord(save: Boolean) {
        runCatching {
            if (!completionFinalized) {
                var settled = state.copy(pending = emptyList())
                for (position in settled.positions.toList()) {
                    val bar = if (regular && sourceFrame.seconds < Timeframe.DAY) {
                        val index = regularIndices.binarySearch(state.index).let { if (it < 0) -it - 2 else it }
                        bars[regularIndices[index]]
                    } else requireNotNull(current)
                    settled = settled.close(spec, position, bar.close, replayTime, "重新开始回放平仓")
                }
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
    val realized = remember(state.trades) { runCatching { state.trades.fold(0L) { sum, trade -> checkedAdd(sum, trade.pnlMicros) } }.getOrNull() }
    val analysis = remember(state.trades) { runCatching { replayAnalysis(state.trades) }.getOrNull() }
    val markPrice = remember(bars, state.index, regular, sourceFrame, regularIndices) {
        if (current != null && regular && sourceFrame.seconds < Timeframe.DAY && !isRegularChartTime(current.timeMs)) {
            val found = regularIndices.binarySearch(state.index).let { if (it < 0) -it - 2 else it }
            regularIndices.getOrNull(found)?.let { bars[it].close }
        } else current?.close
    }
    val floating = remember(state.positions, state.entryCosts, markPrice) { if (state.positions.isEmpty()) 0L else if (markPrice == null) null else runCatching {
        state.positions.fold(0L) { sum, p ->
            val gross = state.positionGrossPnl(spec, p, markPrice)
            checkedAdd(sum, checkedAdd(gross, -checkedAdd(p.entryFeeMicros, commission(spec, p.lotsHundredths))))
        }
    }.getOrNull() }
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
                                modifier = Modifier.height(buttonSize).testTag("replay-reset"),
                                contentPadding = PaddingValues(horizontal = if (tablet) 12.dp else 8.dp)) {
                                Icon(AppIcons.RestartAlt, null, Modifier.size(if (tablet) 22.dp else 19.dp))
                                Spacer(Modifier.width(4.dp)); Text("重新开始", maxLines = 1)
                            }
                            VerticalDivider(Modifier.height(24.dp).padding(horizontal = 4.dp), color = colors.outlineVariant)
                            IconButton(onClick = { queuedStep = false; playing = !playing },
                                enabled = stepChoices.isNotEmpty() && canStep,
                                modifier = Modifier.size(buttonSize).testTag("replay-play")) {
                                Icon(if (playing) AppIcons.Pause else AppIcons.PlayArrow, if (playing) "暂停" else "播放", Modifier.size(if (tablet) 24.dp else 21.dp))
                            }
                            IconButton(onClick = { playing = false; step() }, enabled = stepChoices.isNotEmpty() && canStep,
                                modifier = Modifier.size(buttonSize).testTag("replay-next")) {
                                Icon(AppIcons.ChevronRight, "前进一步", Modifier.size(if (tablet) 24.dp else 21.dp))
                            }
                            Box {
                                TextButton(onClick = { speedMenu = true }, modifier = Modifier.height(buttonSize).testTag("replay-speed-menu"),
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
                                    val options = replayStepCandidates(chartFrame)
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
                        modifier = Modifier.size(if (tablet) 44.dp else 36.dp), iconSize = 18.dp) {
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
    val revealedMinutes = remember(bars, visibleFrom, state.index, earlierMinutes) {
        val revealed = bars.subList(visibleFrom, state.index + 1)
        if (earlierMinutes.isEmpty()) revealed else earlierMinutes + revealed
    }
    val requestEarlier by rememberUpdatedState(::loadEarlier)
    val moreMinutes: (Long) -> Unit = remember { { requestEarlier() } }
    val chartIds = listOf("main", "split1", "split2", "split3").take(layout.count)
    val needsDaily = chartIds.any { (frames[it] ?: input.timeframe) == Timeframe.D1 && !(chartSessions[it] ?: input.regular) }
    val dayMs = Timeframe.D1.millis
    val dailyStart = window?.let { maxOf(it.bounds.start / dayMs * dayMs, bars.first().timeMs / dayMs * dayMs - 93 * dayMs) }
    val dailyEnd = window?.let { minOf(it.bounds.end, lastBarTime + Timeframe.M1.millis) / dayMs * dayMs }
    val dailyHistory by produceState<HistoricalRangeResult?>(null, spec.symbol, dailyStart, dailyEnd, needsDaily) {
        if (!needsDaily || dailyStart == null || dailyEnd == null || replayHistoryRange == null) return@produceState
        value = try {
            if (dailyStart < dailyEnd) replayHistoryRange(spec.symbol, Timeframe.D1, dailyStart, dailyEnd)
            else HistoricalRangeResult(emptyList())
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { HistoricalRangeResult(emptyList(), failure.message ?: "日线回放数据读取失败") }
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
                    Text("历史回放 · 本地模拟", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Text("${spec.symbol} · 图表 ${chartFrame.label} · 推进 ${selectedStep.label}", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    Text(chartBarDateTime(replayTime, sourceFrame, input.zone.zoneId), Modifier.testTag("replay-clock"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    ActionIcon(AppIcons.Close, "关闭回放", "replay-close", modifier = Modifier.size(36.dp), iconSize = 18.dp) {
                        playing = false; if (started) confirmExit = true else onDismiss()
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (!fullscreen) input.minuteCounts[spec.symbol]?.let { ReplayMinuteHistorySummary(spec.symbol, it) }
        visibleReplayHistoryError(historyError)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("replay-history-error")) }
        Box(Modifier.fillMaxWidth().weight(1f).then(if (fullscreen) Modifier.testTag("replay-fullscreen-workspace") else Modifier)) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 12.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    ChartToolbar(spec, input.instruments, { sym ->
                        if (sym != spec.symbol) {
                            if (started) { playing = false; switchTo = sym } else changeSymbol(sym)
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
                    }, intervals.copy(range = null), emptyList(), ChartToggle("指标 ${indicatorSettings.indicators.size}", true) { showIndicators = true },
                        Modifier.fillMaxWidth(), additionalControls = {
                            AssistChip(onClick = { showHistory = !showHistory }, modifier = Modifier.testTag("replay-history-toggle"),
                                label = { Text("历史订单") }, leadingIcon = { Icon(AppIcons.History, null, Modifier.size(18.dp)) },
                                colors = AssistChipDefaults.assistChipColors(containerColor = if (showHistory) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh),
                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
                            ChartLayoutMenu(layout) { next ->
                                layout = next
                                if (activeChart !in listOf("main", "split1", "split2", "split3").take(next.count)) activeChart = "main"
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
                        val frame = frames[id] ?: input.timeframe
                        val cellDrawings = drawingsFor(id)
                        val cellRegular = chartSessions[id] ?: input.regular
                        val electronic = !cellRegular && frame.seconds in Timeframe.HOUR until Timeframe.DAY &&
                            historyBroker?.descriptor?.environment?.isRithmicChartSource == true && usesCmeElectronicSession(spec.symbol)
                        val useSource = frame.seconds >= sourceFrame.seconds && frame.seconds % sourceFrame.seconds == 0 &&
                            (frame.seconds < Timeframe.DAY || frame == sourceFrame || cellRegular && frame.seconds == Timeframe.DAY) &&
                            (!electronic || Timeframe.HOUR % sourceFrame.seconds == 0) &&
                            (!cellRegular || sourceFrame == chartSessionSource(spec.symbol, frame, true))
                        val brokerFrame = chartSessionSource(spec.symbol, frame, cellRegular)
                        LaunchedEffect(spec.symbol, brokerFrame, useSource) { if (!useSource && window == null) watch(spec.symbol, brokerFrame) }
                        val brokerBars = remember(revision, spec.symbol, brokerFrame, useSource, dailyHistory) {
                            if (useSource) emptyList()
                            else if (window != null) dailyHistory?.candles.orEmpty()
                            else history(spec.symbol, brokerFrame)
                        }
                        val visible = remember(revealedMinutes, sourceFrame, frame, cellRegular, electronic, brokerBars, replayEnd, useSource) {
                            if (useSource) runCatching {
                                replayChartBars(revealedMinutes, revealedMinutes.lastIndex, sourceFrame, frame, spec.symbol, cellRegular, electronic)
                            }.getOrElse { emptyList() }
                            else {
                                val completed = replayCompletedBrokerBars(brokerBars, brokerFrame, replayEnd, electronic)
                                if (cellRegular && frame.seconds <= Timeframe.DAY)
                                    runCatching { chartSessionCandles(completed, spec.symbol, frame, true).first }.getOrElse { emptyList() }
                                else completed
                            }
                        }
                        val currentHistoryRange by rememberUpdatedState(replayHistoryRange)
                        val olderHistory = remember(historyBroker, spec.symbol, frame, cellRegular, input.minuteReplay) {
                            historyBroker?.takeUnless { input.minuteReplay }?.let { broker ->
                                DesktopOlderHistory(broker, spec.symbol, frame, cellRegular, scope, useCache = false,
                                    fetchRange = { source, from, until ->
                                        currentHistoryRange?.invoke(spec.symbol, source, from, until)
                                            ?: broker.historicalRange(spec.symbol, source, from, until)
                                    })
                            }
                        }
                        DisposableEffect(olderHistory) { onDispose { olderHistory?.dispose() } }
                        val shown = remember(visible, olderHistory?.older) {
                            if (visible.isEmpty()) visible else olderHistory?.displayed(visible) ?: visible
                        }
                        val earlier: ((Long) -> Unit)? = if (window != null) moreMinutes.takeIf { useSource } else
                            remember(olderHistory) { olderHistory?.let { loader -> { before: Long -> loader.request(before) } } }
                        val price = if (cellRegular && sourceFrame.seconds < Timeframe.DAY && (current == null || !isRegularChartTime(current.timeMs)))
                            visible.lastOrNull()?.close else current?.close
                        Box(cellModifier.testTag("replay-chart-$id").semantics { contentDescription = "回放 ${spec.symbol} ${frame.label}" }.pointerInput(id) {
                            awaitPointerEventScope { while (true) { if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) activeChart = id } }
                        }) {
                            TradingChart(accountKey = "local-historical-replay-$recordId-$id", instrument = spec,
                                quote = price?.let { Quote(it, it, replayEnd) }, candles = shown, timeframe = frame,
                                onTimeframe = { if (replayChartPeriodAvailable(spec.symbol, it, input.minuteReplay)) frames[id] = it },
                                positions = state.positions, trades = historyTrades, selectedPositionId = null,
                                focusedTrade = null, draft = draftRequest.takeIf { showDraft }, preview = draftPreview.takeIf { showDraft }, orders = chartOrders, actions = localChartActions,
                                executions = openExecutions,
                                onSide = { side -> activeChart = id; playing = false; sideTab = 0; panelOpen = true; showDraft = true
                                    if (fullscreen) fullscreenTicket = true
                                    draft = draft.withSide(side, ticketSpec, replayQuote) },
                                modifier = Modifier.fillMaxSize(), indicators = if (cellDrawings.hideIndicators) emptyList() else indicatorSettings.indicators,
                                chrome = ChartChrome(drawings = cellDrawings, showDrawingFavorites = false,
                                    priceAxis = priceAxis, onPriceAxis = { priceAxis = it }, sharedToolbar = true, showHistory = showHistory,
                                    allIndicators = indicatorSettings.indicators,
                                    onIndicatorChanges = { configs -> scope.launch { indicatorController.apply(IndicatorSettings(configs)) } },
                                    objectLayers = objectLayers,
                                    onDrawingPositionOrder = { drawing -> activeChart = id; orderFromDrawing(drawing) },
                                    onOpenOrderAt = { price ->
                                        activeChart = id; playing = false; sideTab = 0; panelOpen = true; showDraft = true
                                        if (fullscreen) fullscreenTicket = true
                                        draft = draft.copy(kind = OrderKind.LIMIT, entry = ticketSpec.formatPrice(price))
                                        message = null
                                    },
                                    desktopAxisStyle = true, tabletCompactAxis = tablet, phoneContextMenu = phone, compactContextMenu = tablet,
                                    onNeedEarlierHistory = earlier, historyNotice = if (window != null) earlierNotice else olderHistory?.notice,
                                    replayAxisSession = "$recordId:$cellRegular",
                                    showNavigation = false, showWatermark = true, chartTimeZone = input.zone,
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
                    }, Modifier.weight(1f).fillMaxHeight(), favoriteDrawings = drawings)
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
                                Text(spec.symbol, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        message?.let {
                            Text(it, color = if (completionFinalized && it.startsWith("本次回放")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (sideTab == 0) {
                            OrderTicket(ticketSpec, replayQuote, BrokerCapabilities(hedging = false), draft,
                                onDraft = { draft = it; showDraft = true }, preview = draftPreview, busy = beforeStart,
                                onSubmit = { requestOrder(draft.side, draft.kind, if (draft.kind == OrderKind.MARKET) null else ticketSpec.parsePrice(draft.entry)) },
                                modifier = Modifier.weight(1f).fillMaxWidth().testTag("replay-order-ticket"), skipConfirmation = input.skipConfirmation,
                                accountName = "回放模拟账户", showPriceExplanation = false, showEstimates = false, compactFloating = tablet,
                                onClose = { panelOpen = false }, closeLabel = "收起下单面板", closeTag = "replay-order-collapse")
                            if (state.pending.isNotEmpty()) Column(Modifier.fillMaxWidth().heightIn(max = 150.dp)
                                .verticalScroll(rememberScrollState()).testTag("replay-pending-list")) {
                                ReplaySection("模拟挂单") {
                                    state.pending.forEach { order -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${if (order.side == Side.BUY) "买" else "卖"} ${if (order.kind == OrderKind.LIMIT) "限价" else "止损"} ${spec.formatPrice(order.price)}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        TextButton(onClick = { chartOrders.firstOrNull { it.id == "replay-order-${order.id}" }?.let { requestLine(LineAction.CancelOrder(it)) } }) { Text("撤单") }
                                    } }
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
                        onDraft = { draft = it; showDraft = true }, preview = draftPreview, busy = beforeStart,
                        onSubmit = { requestOrder(draft.side, draft.kind, if (draft.kind == OrderKind.MARKET) null else ticketSpec.parsePrice(draft.entry)) },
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
        if (forwardJob?.isActive == true && state.index == bars.lastIndex) {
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
                val balance = realized?.let { runCatching { checkedAdd(riskConfig.initialMicros, it) }.getOrNull() }
                val equity = if (balance != null && floating != null) runCatching { checkedAdd(balance, floating) }.getOrNull() else null
                val daily = floating?.let { value -> runCatching { replayTradeDayPnl(replayTime, state.trades, value) }.getOrNull() }
                val dailyEquity = runCatching { checkedAdd(risk.lastEquity, -risk.dayOpeningBalance) }.getOrNull()
                Metric("本交易日盈亏 · 交易口径", daily?.let { money(it, true) } ?: "—", color = TradingColors.pnl(daily), valueTag = "replay-daily-pnl")
                Metric("当日净值变化 · 风控口径", dailyEquity?.let { money(it, true) } ?: "—", color = TradingColors.pnl(dailyEquity), valueTag = "replay-daily-equity")
                Metric("模拟余额 · ${spec.currency}", balance?.let { money(it) } ?: "—")
                Metric("净值 · ${spec.currency}", equity?.let { money(it) } ?: "—")
                Metric("已实现盈亏", realized?.let { money(it, true) } ?: "—", color = TradingColors.pnl(realized), valueTag = "replay-realized")
                Metric("浮动盈亏", floating?.let { money(it, true) } ?: "—", color = TradingColors.pnl(floating), valueTag = "replay-floating")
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
    if (showIndicators) IndicatorSettingsDialog(indicatorController) { showIndicators = false }
    lineToConfirm?.let { action -> AlertDialog(onDismissRequest = { lineToConfirm = null },
        title = { Text(if (action is LineAction.ClosePosition) "确认平仓" else "确认撤单") },
        text = { Text(if (action is LineAction.ClosePosition) "按当前回放价格平仓？" else "撤销此模拟挂单？") },
        confirmButton = { TextButton(onClick = { lineToConfirm = null; executeLine(action) }, Modifier.testTag("replay-confirm-line")) { Text("确认") } },
        dismissButton = { TextButton(onClick = { lineToConfirm = null }) { Text("取消") } }) }
    orderToConfirm?.let { order -> AlertDialog(onDismissRequest = { orderToConfirm = null },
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

