package com.unitrading.chart

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.error as fieldError
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingAction
import com.unitrading.app.ChartStyle
import com.unitrading.app.UiLanguage
import com.unitrading.app.TradingDayDividerSettings
import com.unitrading.chart.drawing.*
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.PineChartType
import com.unitrading.chart.pine.pinePriceFactor
import com.unitrading.ui.*
import com.unitrading.ui.LocalChartSessionClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Clock
import kotlin.time.Instant

private enum class ChartDragMode { PRICE, TIME, PLOT, PANE, NONE }
private sealed interface ChartPaneTarget {
    data object Price : ChartPaneTarget
    data class Indicator(val id: String) : ChartPaneTarget
}

// A period filter or an unfinished Pine calculation can leave a configured pane out of this frame.
// Dropping the final pane from the chart should still end price-only mode.
private fun List<IndicatorConfig>.hasPaneCandidate(runs: Map<String, ChartPineRun>): Boolean = any {
    it.visible && !it.volumeOnPrice && it.kind.pane == IndicatorPane.SEPARATE &&
        (it.kind != IndicatorKind.PINE || runs[it.id]?.result?.overlay != true)
}

/** Both chart types size the watermark against the price plot alone, excluding axes and studies. */
internal fun DrawScope.drawChartWatermark(
    watermark: String, plot: Rect, phone: Boolean, colors: TradingPalette, textMeasurer: TextMeasurer,
) {
    val watermarkSp = if (phone) 26f else 40f
    val style = TextStyle(color = colors.Muted.copy(alpha = .12f), fontSize = watermarkSp.sp)
    val full = textMeasurer.measure(watermark, style, softWrap = false, maxLines = 1)
    val available = if (phone) plot.width * .72f else plot.width
    val width = (available - 16.dp.toPx()).coerceAtLeast(1f)
    val mark = if (full.size.width <= width) full else textMeasurer.measure(watermark,
        style.copy(fontSize = (watermarkSp * width / full.size.width).coerceAtLeast(8f).sp), softWrap = false, maxLines = 1)
    drawText(mark, topLeft = Offset((plot.left + plot.right - mark.size.width) / 2f, (plot.top + plot.bottom - mark.size.height) / 2f))
}

/** Use the same bounds and opacity for the ordinary chart and order-flow drafts. */
internal fun DrawScope.drawDraftZones(
    scale: PriceScale, left: Float, plotWidth: Float, entry: Long, stop: Long?, target: Long?, colors: TradingPalette,
) {
    val entryY = scale.y(entry)
    fun band(price: Long?, color: Color) {
        if (price == null) return
        val y = scale.y(price)
        drawRect(color.copy(alpha = .07f), Offset(left + plotWidth * .62f, minOf(y, entryY)),
            Size(plotWidth * .38f, abs(y - entryY)))
    }
    band(stop, colors.Down)
    band(target, colors.Up)
}

private data class PriceTag(val price: Long, val ink: Color, val background: Color, val priority: Int = 1, val reference: Boolean = false, val side: String? = null)

/** Keep the tip at the fill itself, so inspecting a marker still uses the exact bar and price.
 * Size in chart pixels like the candles. A narrow bar should never get a fixed-size badge. */
private fun DrawScope.drawHistoryFill(
    x: Float, y: Float, upward: Boolean, step: Float, colors: TradingPalette, compact: Boolean,
    selected: Boolean = false,
) {
    val color = if (upward) colors.Up else colors.Down
    if (!compact) {
        val marker = Path().apply {
            moveTo(x, y + if (upward) -6f else 6f)
            lineTo(x - 5f, y + if (upward) 5f else -5f)
            lineTo(x + 5f, y + if (upward) 5f else -5f)
            close()
        }
        drawPath(marker, colors.Surface, style = Stroke(4f))
        drawPath(marker, color)
        if (selected) drawCircle(colors.Accent, 9.dp.toPx(), Offset(x, y), style = Stroke(2.dp.toPx()))
        return
    }
    val arm = (step * .35f).coerceIn(1.75f, 3.75f)
    val tail = if (upward) y + arm else y - arm
    val chevron = Path().apply {
        moveTo(x - arm, tail)
        lineTo(x, y)
        lineTo(x + arm, tail)
    }
    val stroke = if (selected) 1.85f else (arm * .45f).coerceIn(1.1f, 1.55f)
    drawPath(chevron, color, alpha = if (selected) 1f else .85f,
        style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    if (selected) drawCircle(colors.Accent, arm * 1.42f + 1.5f, Offset(x, y), style = Stroke(1.2f))
}

private sealed interface PriceObject {
    val rank: Long
    data class Indicator(val item: ComputedIndicator, override val rank: Long) : PriceObject
    data class Drawing(val scene: DrawingScene, override val rank: Long) : PriceObject
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun TradingChart(
    accountKey: String,
    instrument: Instrument,
    quote: Quote?,
    candles: List<Candle>,
    timeframe: Timeframe,
    onTimeframe: (Timeframe) -> Unit,
    positions: List<Position>,
    trades: List<ClosedTrade>,
    selectedPositionId: String?,
    focusedTrade: ClosedTrade?,
    draft: OrderRequest?,
    preview: OrderPreview?,
    orders: List<PendingOrder>,
    actions: ChartOrderActions,
    modifier: Modifier = Modifier,
    environment: BrokerEnvironment = BrokerEnvironment.LOCAL_DEMO,
    executions: List<Execution> = emptyList(),
    focusedExecution: Execution? = null,
    connected: Boolean = true,
    onSide: ((Side) -> Unit)? = {},
    instruments: List<Instrument> = emptyList(),
    onSymbol: (String) -> Unit = {},
    intervals: IntervalOptions = IntervalOptions(),
    chrome: ChartChrome = ChartChrome(),
    indicators: List<IndicatorConfig> = emptyList(),
    onIndicators: (() -> Unit)? = null,
    indicatorPaneFractions: Map<String, Float> = emptyMap(),
    paintPreview: List<Candle> = emptyList(),
    initialStudyFolds: Set<String> = emptySet(),
    onStudyFolds: (Set<String>) -> Unit = {},
    onIndicatorPaneFractions: (Map<String, Float>) -> Unit = {},
) {
    val colors = TradingColors
    val compact = chrome.compact
    val nativeDesktop = LocalChartPlatform.current == ChartPlatform.DESKTOP
    val mobilePlatform = !(chrome.desktopAxisStyle ?: (LocalChartPlatform.current == ChartPlatform.DESKTOP))
    val views = chrome.views
    val rangeBars = chrome.rangeBars
    val rangeTicks = intervals.range?.ticks
    val language = LocalLanguage.current
    val watermark = if (chrome.showWatermark) {
        language.render(chartWatermarkText(instrument.symbol, timeframe, rangeTicks, chrome.replayAxisSession != null))
    } else null
    val rangeSeries = chrome.rangeSeries
    val marketDataSource = chrome.marketDataSource ?: environment
    val seriesViewKey = if (rangeBars != null) "${instrument.symbol}|${environment.name}|${rangeSeries?.symbol.orEmpty()}|${rangeTicks}r"
        else chartViewKey(instrument.symbol, timeframe)
    val viewKey = chrome.chartViewId?.let { "$it/$seriesViewKey" } ?: seriesViewKey
    fun barDateTime(time: Long): String = if (rangeBars != null) rangeDateTime(time, chrome.chartTimeZone.zoneId)
        else chartBarDateTime(time, timeframe, chrome.chartTimeZone.zoneId)
    // The floating controls and charts (including split panes) share a root, not a local origin.
    val replayChartOrigin = remember { mutableStateOf(Offset.Zero) }
    val replayPlacement = if (chrome.replayControlsBounds == null) Modifier else Modifier.onGloballyPositioned {
        replayChartOrigin.value = it.positionInRoot()
    }
    // Pointer handlers keep the same viewport state throughout a run. A seek only moves it once.
    val replayRunKey = accountKey.takeIf { chrome.replayAxisSession != null }
    val replayFocus = chrome.replayAxisSession
    var appliedFocus by remember(replayRunKey, marketDataSource, viewKey) { mutableStateOf(replayFocus) }
    val refocus = replayFocus != null && replayFocus != appliedFocus
    /** This chart's bar count before a change of series: a series it has not shown before opens with it, on the newest bar. */
    val shownCount = remember(replayRunKey) {
        doubleArrayOf(views?.count ?: ChartViewport().count)
    }
    // A series shown before opens as it was left. A view of the past finds its right edge among the bars by time, so while
    // the bars are still on their way it waits for them in [restoring].
    val savedView = remember(marketDataSource, viewKey, replayRunKey) {
        val saved = views?.view(viewKey)
        if (saved == null && viewKey != seriesViewKey) views?.view(seriesViewKey) else saved
    }
    var restoring by remember(marketDataSource, viewKey, replayRunKey) { mutableStateOf(savedView?.takeIf { it.edgeTimeMs != null && candles.isEmpty() }) }
    var viewport by remember(marketDataSource, viewKey, replayRunKey) { mutableStateOf(savedView?.viewport(candles, rangeBars) ?: ChartViewport(count = shownCount[0])) }
    // Switching tabs removes the chart from composition, even when it is still following the latest bar.
    // Only an open pane can resume that live axis. A fresh session still fits the latest price.
    val tabAxis = chrome.tabAxis
    val resumedScale = remember(tabAxis, marketDataSource, viewKey, replayRunKey) { tabAxis?.restore(viewKey) }
    var manualScale by remember(tabAxis, marketDataSource, viewKey, replayRunKey) {
        mutableStateOf(resumedScale ?: savedView?.takeIf { it.edgeTimeMs != null }?.priceScale())
    }
    // Check a persisted historical axis against the data, but retain even a very tight zoom in the same tab.
    var manualChecked by remember(tabAxis, marketDataSource, viewKey, replayRunKey) {
        mutableStateOf(resumedScale != null || manualScale == null)
    }
    SideEffect { tabAxis?.keep(viewKey, manualScale.takeIf { manualChecked }) }
    /** The middle of the automatic axis while it follows the price; see [PriceScale.followedCenter]. */
    val autoCenter = remember(marketDataSource, viewKey, chrome.replayAxisSession, chrome.priceAxis.bidAskLines) { doubleArrayOf(Double.NaN) }
    /** Locked, the wheel moves the chart back and forth through time instead of zooming it. */
    val locked = chrome.locked
    var previousCandles by remember(marketDataSource, viewKey, replayRunKey) { mutableStateOf(candles) }
    var previousRangeBars by remember(marketDataSource, viewKey, replayRunKey) { mutableStateOf(rangeBars.orEmpty()) }
    val localLayers = remember { ChartLayerState() }
    val layerState = chrome.layerState ?: localLayers
    var localShowHistory by layerState::showHistory
    val showHistory = chrome.showHistory ?: (localShowHistory && chrome.drawings?.hideHistory != true)
    val showPositions = layerState.positionsVisible(chrome.drawings)
    val showOrders = layerState.ordersVisible(chrome.drawings)
    var showData by layerState::showData
    fun setHistory(visible: Boolean) {
        if (chrome.showHistory == null && visible) chrome.drawings?.hideHistory = false
        if (chrome.layerState != null || chrome.showHistory == null) localShowHistory = visible
        if (chrome.showHistory != null) chrome.onShowHistory(visible)
    }
    var crosshair by remember(accountKey, viewKey) { mutableStateOf<Int?>(null) }
    var lockedRangeBar by remember(accountKey, viewKey) { mutableStateOf<String?>(null) }
    /** Pointer row of the crosshair; null after keyboard moves, which keep only the vertical line. */
    var crosshairY by remember(accountKey, viewKey) { mutableStateOf<Float?>(null) }
    var dragCursorX by remember(accountKey, viewKey, instrument.executionSymbol) { mutableStateOf<Float?>(null) }
    var drag by remember(accountKey, viewKey, instrument.executionSymbol) { mutableStateOf<LineDrag?>(null) }
    var size by remember { mutableStateOf(IntSize(900, 400)) }
    var chartMeasured by remember { mutableStateOf(false) }
    /** Where the floating toolbar and legend sit over the plot; line labels keep clear of it. */
    var legendArea by remember { mutableStateOf<Rect?>(null) }
    /** Where the mouse rests; the tag button under it lights up and names itself. */
    var hoverPoint by remember { mutableStateOf<Offset?>(null) }
    var pineTableTap by remember(accountKey, viewKey) { mutableStateOf<Offset?>(null) }
    val chartTaps = remember(accountKey, viewKey, size) { ChartTapSequence() }
    var pineClickRequest by remember(accountKey, viewKey) { mutableStateOf<PineClickRequest?>(null) }
    // Keep price-only mode across symbol and interval changes, including frames without candles.
    // The live tab can leave composition. A focused indicator still belongs to just its series.
    val layoutId = chrome.chartViewId.orEmpty()
    var priceMaximized by remember(tabAxis, marketDataSource, layoutId, replayRunKey) {
        mutableStateOf(tabAxis?.priceOnlyChartId == layoutId)
    }
    var maximizedIndicator by remember(tabAxis, marketDataSource, viewKey, replayRunKey) { mutableStateOf<ChartPaneTarget.Indicator?>(null) }
    var lastChartPressWasTouch by remember { mutableStateOf(false) }
    var lineMenu by remember(accountKey, instrument.symbol) { mutableStateOf<LineMenu?>(null) }
    var plotMenu by remember(accountKey, instrument.symbol) { mutableStateOf<PlotMenu?>(null) }
    /** Whether key presses reach the chart: the trading keys only trade while they do. */
    var chartFocused by remember { mutableStateOf(false) }
    val chartFocus = remember { FocusRequester() }
    val saveLayout = com.unitrading.ui.LocalCommunity.current?.saveLayout
    val saveKey = remember { ChartSaveKey() }
    // A confirmation can take the release event without taking focus from this Compose root.
    // Reset when bindings are suspended for a dialog, never while an instant order is in flight.
    val heldTradingKeys = remember(actions.shortcuts) { mutableSetOf<Key>() }
    var selectedTrade by remember(accountKey, instrument.symbol) { mutableStateOf<ClosedTrade?>(null) }
    var selectedExecution by remember(accountKey, instrument.symbol) { mutableStateOf<Execution?>(null) }
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val clipboard = LocalClipboardManager.current
    var showObjectTree by remember { mutableStateOf(false) }
    var showTemplates by remember { mutableStateOf(false) }
    var showChartSettings by remember { mutableStateOf(false) }
    var showMargins by remember(chrome.chartViewId) { mutableStateOf(false) }
    var quantityMenu by remember(accountKey, instrument.symbol) { mutableStateOf(false) }
    val closeIcon = rememberVectorPainter(AppIcons.Close)
    val density = LocalDensity.current
    val axis = chrome.priceAxis
    val margins = chrome.margins
    // Horizontal panning must keep fitting the newly visible highs and lows.
    val fitVisibleBars = axis.fitAllBars || margins != null
    val axisPopup = rememberAxisPopup(axis.bidAskLines)
    val narrowPane = chrome.sharedToolbar && size.width < with(density) { 184.dp.toPx() }
    val shortPane = chrome.sharedToolbar && size.height < with(density) { 132.dp.toPx() }
    val landscapePlot = com.unitrading.ui.LocalLandscapePlot.current
    val phonePane = chrome.sharedToolbar && chrome.phoneContextMenu && chrome.replayAxisSession == null
    val smallPane = narrowPane || shortPane || phonePane
    // Measure formatted values, not the number of decimals or the full cached series.
    val axisFont = TextStyle(fontSize = if (phonePane) 10.sp else 11.sp, fontFeatureSettings = "tnum")
    var normalPriceColumn by remember(instrument.symbol, axis.mode, density, chrome.replayAxisSession, mobilePlatform) {
        mutableStateOf(with(density) { (if (mobilePlatform) 48.dp else 68.dp).toPx() })
    }
    val priceColumn = when {
        phonePane -> minOf(normalPriceColumn, size.width * .62f)
        narrowPane -> minOf(normalPriceColumn, size.width * .62f)
        else -> normalPriceColumn
    }
    val innerMargin = with(density) { (if (narrowPane) 2.dp else if (phonePane) 6.dp else 12.dp).toPx() }
    val left = if (axis.left) priceColumn else innerMargin
    val right = (size.width - if (axis.left) innerMargin else priceColumn).coerceAtLeast(left + 1)
    // Phone controls stay above the plot; the desktop-style workspace puts them below the axis.
    val top = with(density) {
        when {
            landscapePlot != null -> minOf(28.dp.toPx(), size.height * .2f)
            phonePane -> minOf(32.dp.toPx(), size.height * .23f)
            shortPane -> minOf(17.dp.toPx(), size.height * .25f)
            mobilePlatform -> 58.dp.toPx()
            else -> 18.dp.toPx()
        }
    }
    val bottomMargin = with(density) {
        if (shortPane) minOf(17.dp.toPx(), size.height * .24f) else if (landscapePlot != null) 19.dp.toPx() else if (phonePane) 23.dp.toPx() else if (mobilePlatform) 30.dp.toPx()
        else maxOf(26.dp.toPx(), textMeasurer.measure("00:00", axisFont).size.height + 8.dp.toPx())
    }
    val bottom = (size.height - bottomMargin).coerceAtLeast(top + 1)
    val plotWidth = right - left
    val synchronization = chrome.synchronization
    val periodMs = timeframe.millis
    val sharedWindow = synchronization?.remoteView.takeIf { rangeBars == null }
    val syncedDateRange = sharedWindow != null && synchronization?.settings?.dateRange == true
    LaunchedEffect(chartMeasured, plotWidth, viewport.count, candles.size, syncedDateRange) {
        if (chartMeasured && !syncedDateRange) {
            val fittedViewport = viewport.fitPixelWidth(plotWidth, candles.size)
            if (fittedViewport != viewport) viewport = fittedViewport
        }
    }
    // Reconcile the time view before drawing, rather than showing one frame with the new series and old offset.
    val seriesChanged = if (rangeBars == null) previousCandles.size != candles.size || previousCandles.lastOrNull()?.timeMs != candles.lastOrNull()?.timeMs
        else previousRangeBars.size != rangeBars.size || previousRangeBars.lastOrNull()?.key != rangeBars.lastOrNull()?.key
    fun follow(view: ChartViewport) = when {
        view.followsMargin(margins) -> view.bounded(candles.size)
        rangeBars == null -> view.following(previousCandles, candles)
        else -> view.followingRange(previousRangeBars, rangeBars)
    }
    val sharedViewport = sharedWindow?.takeIf { candles.isNotEmpty() }?.let { viewport.alignedWith(it, candles, periodMs, syncedDateRange) }
    val reconciledViewport = when {
        refocus -> viewport.copy(offset = 0.0)
        sharedViewport != null -> sharedViewport
        restoring != null && candles.isNotEmpty() -> restoring!!.viewport(candles, rangeBars)
        seriesChanged -> follow(viewport)
        else -> viewport
    }
    val publishViewport by rememberUpdatedState<(ChartViewport) -> Unit>({ next ->
        if (synchronization?.syncView == true && rangeBars == null) {
            next.timeWindow(candles, periodMs)?.let { synchronization.workspace.move(synchronization.chart, it) }
        }
    })
    fun navigateTo(next: ChartViewport) {
        viewport = next
        publishViewport(next)
    }
    val alignFromHere = synchronization?.requestedSource == true
    val followFromHere = synchronization?.followingSource == true
    LaunchedEffect(alignFromHere, followFromHere, chartMeasured, viewKey, candles.lastOrNull()?.timeMs) {
        if (chartMeasured && (alignFromHere || followFromHere && reconciledViewport.followsMargin(margins))) {
            publishViewport(reconciledViewport)
        }
    }
    // Only animate a replay following the newest edge. Replacements and prepends snap to avoid sweeping across history.
    val appended = previousCandles.isNotEmpty() && candles.size >= previousCandles.size &&
        candles.firstOrNull()?.timeMs == previousCandles.firstOrNull()?.timeMs &&
        (candles.lastOrNull()?.timeMs ?: Long.MIN_VALUE) >= (previousCandles.lastOrNull()?.timeMs ?: Long.MIN_VALUE)
    // A seek resets all panes to the latest revealed bar without animating through skipped history.
    val animatedTotal by key(replayRunKey, replayFocus) {
        animateFloatAsState(candles.size.toFloat(),
            animationSpec = if (chrome.replayAxisSession != null && appended) tween(120) else snap(), label = "replay-horizontal-follow")
    }
    val remote = environment != BrokerEnvironment.LOCAL_DEMO
    val sessionClock = LocalChartSessionClock.current
    var wallClockMs by remember(remote, sessionClock) { mutableLongStateOf(if (remote) sessionClock() else 0L) }
    LaunchedEffect(remote, sessionClock) {
        if (remote) while (true) {
            wallClockMs = sessionClock()
            delay(1_000)
        }
    }
    val nowMs = if (remote) wallClockMs.takeIf { it > 0 } else quote?.timeMs
    // A missing prefix may affect the open, extrema and volume. Paint separately so history,
    // Pine, saved views, order gestures and the crosshair never treat it as a verified bar.
    val pendingMinute = if (marketDataSource is com.unitrading.rithmic.RithmicBroker && connected &&
        timeframe == Timeframe.M1 && rangeBars == null && chrome.replayAxisSession == null &&
        chrome.replaySession == null && nowMs != null) {
        val previews = marketDataSource.minutePreviews.collectAsState()
        val bar by remember(previews, instrument.symbol) { derivedStateOf { previews.value[instrument.symbol] } }
        bar?.takeIf { nowMs in it.timeMs until it.timeMs + Timeframe.M1.millis &&
            it.timeMs > (candles.lastOrNull()?.timeMs ?: Long.MIN_VALUE) &&
            (!chrome.regularSession || isRegularChartTime(instrument.symbol, it.timeMs)) }
    } else null
    val plotViewport = when {
        chrome.replayAxisSession != null && reconciledViewport.followsMargin(margins) && appended ->
            reconciledViewport.copy(offset = reconciledViewport.offset + (candles.size - animatedTotal).toDouble().coerceAtLeast(0.0))
        pendingMinute != null && reconciledViewport.followsMargin(margins) ->
            reconciledViewport.copy(offset = reconciledViewport.offset - 1.0)
        else -> reconciledViewport
    }
    val range = plotViewport.range(candles.size)
    val slots = plotViewport.slots(candles.size)
    val visible = if (range.isEmpty()) emptyList() else candles.slice(range)
    val calendar by CmeTradingCalendars.snapshots.collectAsState()
    val divider = chrome.tradingDayDivider
    val dividerSlots = remember(calendar, candles, range, instrument.symbol, timeframe, chrome.regularSession, chrome.replaySession, rangeBars != null, divider.visible) {
        if (divider.visible && (rangeBars != null || timeframe.seconds < Timeframe.DAY))
            tradingDayDividerSlots(candles, range, instrument.symbol, chrome.regularSession, chrome.replaySession)
        else emptyList()
    }
    val heikinCache = remember(marketDataSource, viewKey) { HeikinAshiCache() }
    val displayCandles = remember(candles, chrome.chartStyle, heikinCache) {
        if (chrome.chartStyle == ChartStyle.HEIKIN_ASHI) heikinCache.update(candles) else candles
    }
    val displayVisible = if (range.isEmpty()) emptyList() else displayCandles.slice(range)
    // Use the same close as the painted candle, even for a pending first minute.
    // Scrolling the viewport must never substitute the last visible historical bar.
    val pendingDisplay = if (pendingMinute != null && chrome.chartStyle == ChartStyle.HEIKIN_ASHI)
        heikinCache.next(pendingMinute) else pendingMinute
    val latestDisplay = pendingDisplay ?: displayCandles.lastOrNull()
    val paintTip = pendingMinute != null && visible.isNotEmpty() && range.last == candles.lastIndex && candles.size in slots
    val paintRows = if (paintTip) visible + checkNotNull(pendingMinute) else visible
    val paintDisplay = when {
        !paintTip -> displayVisible
        chrome.chartStyle == ChartStyle.HEIKIN_ASHI -> displayVisible + checkNotNull(pendingDisplay)
        else -> paintRows
    }
    val oldestTime = candles.firstOrNull()?.timeMs
    val beforeSharedWindow = oldestTime != null && sharedWindow != null &&
        (sharedWindow.end <= oldestTime || syncedDateRange && sharedWindow.start < oldestTime)
    LaunchedEffect(chrome.onNeedEarlierHistory, plotViewport.offset, range.first, oldestTime, beforeSharedWindow) {
        if (beforeSharedWindow || plotViewport.offset > 0.0 && range.first <= maxOf(5, (plotViewport.count / 4).toInt())) {
            oldestTime?.let { chrome.onNeedEarlierHistory?.invoke(it) }
        }
    }
    val priceFactor = pinePriceFactor(instrument)
    // Pine sessions run independently in the background; align their output to the chart's time axis.
    var pinePointerPressed by remember(accountKey, viewKey, instrument.symbol) { mutableStateOf(false) }
    val configuredIndicators = chrome.allIndicators ?: indicators
    val activeIndicators = remember(indicators, timeframe, rangeBars != null) {
        indicators.filter { it.visible && it.visibility.includes(timeframe, rangeBars != null) }
    }
    val builtinConfigs = remember(activeIndicators) { activeIndicators.filter { it.kind != IndicatorKind.PINE } }
    val indicatorTimeframe = if (rangeBars == null) timeframe else Timeframe.M1
    val builtin = remember(candles, builtinConfigs, indicatorTimeframe) { computeIndicators(builtinConfigs, candles, indicatorTimeframe) }
    val activePineIds = remember(activeIndicators) {
        activeIndicators.filter { it.kind == IndicatorKind.PINE }.map { it.id }.toSet()
    }
    // Replay may reveal a partial higher-timeframe bar; its clock must not mark that bar confirmed.
    val pineRealtime = chrome.replayAxisSession != null || environment != BrokerEnvironment.LOCAL_DEMO || quote != null
    // Another pane's status quote cannot confirm this symbol's candle.
    val pineClock = chrome.pineReplayTime ?: quote?.timeMs
    val pineConfirmed = pineLastBarConfirmed(candles.lastOrNull(), timeframe, pineClock, pineRealtime,
        instrument, chrome.regularSession, chrome.pineElectronicSession)
    val pineFrame = if (rangeBars == null) rememberChartPine(Triple(marketDataSource, chrome.pineHistoryRevision, calendar.revision), instrument, timeframe, configuredIndicators, activePineIds, candles,
        colors.Ink.toArgb(), colors.Chart.toArgb(), pineConfirmed, pineRealtime, chrome.replayAxisSession,
        chrome.pineSecurityFeeds, chrome.regularSession, chrome.pineElectronicSession,
        pineClock, chrome.pineReplayPartialFrames, chrome.pineUnavailableFrames, chrome.onPineSecurityRequests,
        chrome.pineCrossInstruments, chrome.pineCrossFeeds, chrome.pineCrossUnavailable, chrome.onPineCrossRequests,
        chrome.pineWarmup, chrome.onPineWarmupRequest, chrome.pineFootprintTape, chrome.onPineFootprintRequest,
        chrome.pineLibraries, chrome.pineReplayCrossPartialFrames,
        PineChartContext(if (chrome.chartStyle == ChartStyle.HEIKIN_ASHI) PineChartType.HEIKIN_ASHI else PineChartType.STANDARD,
            visible.firstOrNull()?.timeMs, visible.lastOrNull()?.timeMs), phone = chrome.phoneContextMenu, pressed = pinePointerPressed) else {
        val state = LocalChartPineState.current
        SideEffect { state?.clear() }
        emptyMap()
    }
    val computedIndicators = remember(activeIndicators, builtin, pineFrame, candles) {
        mergeChartIndicators(activeIndicators, builtin, pineFrame, candles)
    }
    val canEditDrawnPine by rememberUpdatedState(chrome.onEditIndicator != null && computedIndicators.any { it.pine != null })
    val currentEditIndicator by rememberUpdatedState(chrome.onEditIndicator)
    val currentPineIds by rememberUpdatedState(activePineIds)
    val inputAnchorPick by rememberUpdatedState(chrome.onPineInputAnchor)
    val localObjectLayers = remember { ChartObjectLayers(MemorySnapshotStore()) }
    val objectLayers = chrome.objectLayers ?: localObjectLayers
    val objectRanks = objectLayers.forSymbol(instrument.symbol)
    val layerScope = rememberCoroutineScope()
    val layerHandlerOwner = remember { Any() }
    val allIndicatorIds by rememberUpdatedState((chrome.allIndicators ?: indicators).map { it.id })
    val moveIndicator: (String, Int) -> Unit = { id, delta ->
        layerScope.launch {
            objectLayers.moveBy(instrument.symbol, indicatorLayerKey(id), allIndicatorIds,
                chrome.drawings?.drawings.orEmpty().map { it.id }, delta)
        }
    }
    DisposableEffect(chrome.drawings, objectLayers, instrument.symbol) {
        val controller = chrome.drawings
        val move: (String, Int) -> Unit = { id, delta ->
            if (controller != null) layerScope.launch { objectLayers.moveBy(instrument.symbol, drawingLayerKey(id), allIndicatorIds, controller.drawings.map { it.id }, delta) }
        }
        controller?.attachOrderHandler(layerHandlerOwner, move)
        onDispose { controller?.detachOrderHandler(layerHandlerOwner) }
    }
    val overlays = computedIndicators.filter { it.overlay }
    val splitPanes = computedIndicators.filterNot { it.overlay }.sortedByDescending { objectRanks[indicatorLayerKey(it.config.id)] ?: 0L }
    val toggleFocus by rememberUpdatedState(landscapePlot?.toggleFocus)
    val focusedPane: ChartPaneTarget? = if (priceMaximized) {
        ChartPaneTarget.Price.takeIf { splitPanes.isNotEmpty() || configuredIndicators.hasPaneCandidate(pineFrame) }
    } else {
        maximizedIndicator?.takeIf { pane -> splitPanes.any { it.config.id == pane.id } }
    }
    SideEffect { tabAxis?.priceOnlyChartId = layoutId.takeIf { focusedPane == ChartPaneTarget.Price } }
    // A second double-click can restore the split even before the new series' indicators arrive.
    val canMaximizePane by rememberUpdatedState(splitPanes.isNotEmpty() || focusedPane != null)
    LaunchedEffect(priceMaximized, maximizedIndicator, focusedPane) {
        if (focusedPane == null) {
            priceMaximized = false
            maximizedIndicator = null
        }
    }
    LaunchedEffect(chrome.onPineInputAnchor != null) {
        if (chrome.onPineInputAnchor != null) maximizedIndicator = null
    }
    val showPricePane = focusedPane !is ChartPaneTarget.Indicator
    val panes = when (focusedPane) {
        null -> splitPanes
        ChartPaneTarget.Price -> emptyList()
        is ChartPaneTarget.Indicator -> splitPanes.filter { it.config.id == focusedPane.id }
    }
    val pineOverlays = remember(computedIndicators) { overlays.mapNotNull { it.pine } }
    val pineCandleTints = remember(pineOverlays) { pineOverlays.asReversed().filter { pane -> pane.result.barColorSamples.hasColor } }
    val pineGeometryLimit = 16_000 / ((if (showPricePane) pineOverlays.size else 0) + panes.count { it.pine != null }).coerceAtLeast(1)
    val pineConfigs = remember(configuredIndicators) { configuredIndicators.filter { it.kind == IndicatorKind.PINE } }
    var showPinePerformance by remember(accountKey, viewKey, pineConfigs.isEmpty(), rangeBars != null) { mutableStateOf(false) }
    val openPerformance: (() -> Unit)? = if (rangeBars == null && pineConfigs.isNotEmpty())
        ({ showPinePerformance = true }) else null
    val hasPineLogs = pineFrame.values.any { it.result?.logs?.isNotEmpty() == true }
    var showPineLogs by remember(viewKey, hasPineLogs) { mutableStateOf(false) }
    val logsDismissed = LocalChartPineState.current?.logsDismissed ?: remember(viewKey) { mutableStateOf(false) }
    LaunchedEffect(pineConfigs.isEmpty()) { if (pineConfigs.isEmpty()) logsDismissed.value = false }
    val pineScaleValues = remember(pineOverlays, range, slots, candles, periodMs, priceFactor, axis.chartOnly) {
        if (axis.chartOnly) emptyList() else pineOverlayScaleValues(pineOverlays, range, slots, candles, periodMs, priceFactor)
    }
    var paneFractions by remember(indicatorPaneFractions) { mutableStateOf(indicatorPaneFractions) }
    val minimumPaneHeight = with(density) { 56.dp.toPx() }
    val canManageStudies = (nativeDesktop || chrome.tabletCompactAxis) && !chrome.phoneContextMenu
    val foldedIds = remember(tabAxis, marketDataSource, layoutId, replayRunKey) {
        androidx.compose.runtime.mutableStateMapOf<String, Boolean>().apply {
            initialStudyFolds.forEach { put(it, true) }
        }
    }
    if (canManageStudies) LaunchedEffect(foldedIds, configuredIndicators) {
        val before = foldedIds.toMap()
        foldedIds.syncStudyVisibility(configuredIndicators)
        if (before != foldedIds) onStudyFolds(foldedIds.keys.toSet())
    }
    fun folded(id: String) = canManageStudies && focusedPane == null && foldedIds[id] == true
    val foldedHeight = with(density) { studyBarHeight().toPx() }
    // Keep saved fractions and resize limits independent of the temporary fold state.
    val normalSplit = indicatorPaneLayout(top, bottom, splitPanes.map { it.config.id }, paneFractions, minimumPaneHeight)
    val splitLayout = if (foldedIds.isEmpty()) normalSplit else {
        var edge = bottom
        normalSplit.asReversed().map { pane ->
            val height = if (folded(pane.id)) minOf(pane.height, foldedHeight) else pane.height
            edge -= height
            IndicatorPaneBounds(pane.id, edge, height)
        }.asReversed()
    }
    val samplers = rememberChartSamplers(nativeDesktop, panes.size + if (showPricePane) 1 else 0)
    val paneLayout = when (focusedPane) {
        null -> splitLayout
        ChartPaneTarget.Price -> emptyList()
        is ChartPaneTarget.Indicator -> listOf(IndicatorPaneBounds(focusedPane.id, top, bottom - top))
    }
    // The price scale stays valid at its split height when only an indicator is displayed.
    val plotBottom = if (focusedPane == ChartPaneTarget.Price) bottom else splitLayout.firstOrNull()?.top ?: bottom
    val currentPlotBottom by rememberUpdatedState(plotBottom)
    val currentShowPricePane by rememberUpdatedState(showPricePane)
    val paneAt by rememberUpdatedState<(Offset) -> ChartPaneTarget?>({ point ->
        when {
            point.x !in left..right || point.y !in top..<bottom -> null
            showPricePane && point.y < plotBottom -> ChartPaneTarget.Price
            else -> paneLayout.firstOrNull { !folded(it.id) && point.y in it.top..<it.bottom }?.let { ChartPaneTarget.Indicator(it.id) }
        }
    })
    val selectedPosition = positions.firstOrNull { it.id == selectedPositionId } ?: positions.firstOrNull()
    val connectedAt = remember(marketDataSource, instrument.symbol, connected) { if (remote) Clock.System.now().toEpochMilliseconds() else quote?.timeMs ?: 0L }
    val marketState = marketSessionState(instrument, chrome.statusQuote ?: quote, connected, nowMs ?: 0L, connectedAt, chrome.sessionCalendar)
    val countdown = when {
        rangeBars != null || nowMs == null -> null
        remote && chrome.replayAxisSession == null && marketState == MarketSessionState.CLOSED -> null
        timeframe == Timeframe.W1 -> candles.lastOrNull()?.let { bar ->
            val week = remember(calendar, instrument.symbol, bar.timeMs, chrome.regularSession) {
                com.unitrading.chart.pine.pineSecurityWindow(bar, timeframe, instrument.symbol, chrome.regularSession, true)
            }
            barCountdown(week.start, week.end - week.start, nowMs)
        }
        environment.isRithmicChartSource && chrome.replayAxisSession == null && !timeframe.isDaily ->
            if (marketState == MarketSessionState.OPEN) rithmicIntradayCountdown(instrument.symbol, timeframe, chrome.regularSession, nowMs) else null
        chrome.replaySession != null -> candles.lastOrNull()?.let { bar ->
            val window = regularChartSession(instrument.symbol, bar.timeMs, chrome.replaySession) ?: return@let null
            val end = if (timeframe == Timeframe.D1) window.closeMs else window.bucketEnd(bar.timeMs, timeframe)
            barCountdown(bar.timeMs, end - bar.timeMs, nowMs)
        }
        else -> candles.lastOrNull()?.let { bar ->
            val hours = if (!chrome.regularSession && !timeframe.isDaily) calendar.schedule(instrument.symbol) else null
            if (hours != null && hours.covers(bar.timeMs)) {
                val segment = hours.at(bar.timeMs) ?: return@let null
                barCountdown(bar.timeMs, minOf(periodMs, segment.closeMs - bar.timeMs), nowMs)
            } else barCountdown(bar.timeMs, periodMs, nowMs)
        }
    }
    // This quote is only painted; order previews, gestures and trading still use `quote`.
    val displayQuote = quote ?: chrome.statusQuote
    val chartPrice = chartPriceDisplay(instrument.symbol, chrome.regularSession, nowMs, latestDisplay?.close,
        displayQuote, chrome.replaySession, axis.bidAskLines)
    // Desktop trade lines are annotations on the live view. Sample their extents when
    // opening/refitting the view, never on a fill, protection update or draft drop.
    // Quotes, bars and indicator values below must continue to update on every tick.
    val stableTradeAxis = nativeDesktop && remote && chrome.replayAxisSession == null
    var tradeFitRevision by remember { mutableIntStateOf(0) }
    fun tradeLevels(): List<Long> = buildList {
        if (showPositions) selectedPosition?.let { p -> add(p.entryPrice); p.stopLoss?.let(::add); p.takeProfit?.let(::add) }
        if (showOrders) orders.forEach { order ->
            order.request.entryPrice?.let(::add)
            if (order.role == OrderRole.ENTRY) { order.request.stopLoss?.let(::add); order.request.takeProfit?.let(::add) }
        }
        draft?.entryPrice?.let(::add)
        if (preview?.valid == true) preview.entryPrice?.let(::add)
        draft?.stopLoss?.let(::add)
        draft?.takeProfit?.let(::add)
    }
    val levels = if (stableTradeAxis) {
        remember(marketDataSource, accountKey, viewKey, instrument.executionSymbol, tradeFitRevision,
            axis.chartOnly, axis.fitAllBars, axis.mode, margins, showPositions, showOrders, plotViewport.count) {
            val initial = tradeLevels().filter { it > 0 }
            listOfNotNull(initial.minOrNull(), initial.maxOrNull()).distinct()
        }
    } else tradeLevels()
    val tradingPrices = buildList {
        // The candle already contributes its full range. Hidden quotes must not move the axis.
        if (axis.bidAskLines) chartPrice?.let { add(it.price); it.distinctAsk?.let(::add) }
        addAll(levels)
    }
    // A phone normally fits candles only. While editing, keep the editable ticket lines in view too.
    val ticketPrices = if (landscapePlot != null && draft != null) listOfNotNull(
        draft.entryPrice ?: preview?.entryPrice ?: quote?.let { if (draft.side == Side.BUY) it.ask else it.bid },
        draft.stopLoss, draft.takeProfit,
    ).filter { it > 0 } else emptyList()
    val extras = if (axis.chartOnly) ticketPrices else tradingPrices + overlayScaleValues(overlays, range) + pineScaleValues
    // Mobile and replay retain automatic reveal. On a live desktop chart the user's
    // manual range also survives adding the first SL or automatically calculating TP.
    if (!stableTradeAxis) LaunchedEffect(accountKey, instrument.symbol, draft?.side, draft?.kind, draft?.stopLoss != null, draft?.takeProfit != null) {
        val manual = manualScale
        val prices = ticketPrices.ifEmpty { listOfNotNull(draft?.stopLoss, draft?.takeProfit).filter { it > 0 } }
        if (manual != null && drag == null && prices.any { it < manual.low || it > manual.high }) {
            val low = minOf(manual.low, prices.min().toDouble())
            val high = maxOf(manual.high, prices.max().toDouble())
            val padding = (high - low) * .08
            manualScale = manual.copy(low = maxOf(0.0, low - padding), high = high + padding)
        }
    }
    val logarithmic = axis.mode == PriceScaleMode.LOGARITHMIC && visible.all { it.low > 0 }
    val fitted = if (margins == null) PriceScale.from(paintDisplay, extras, top, plotBottom)
        else PriceScale.fitMargins(paintDisplay, margins, top, plotBottom, logarithmic, axis.inverted, extras)
    // While the newest bar is on screen the automatic axis keeps the current price in the middle of the plot.
    val livePrice = chartPrice?.price ?: latestDisplay?.close
    val atReplayEdge = chrome.replayAxisSession != null && reconciledViewport.followsMargin(margins)
    val autoMiddle = livePrice?.takeIf { margins == null && !axis.chartOnly && !axis.fitAllBars && candles.isNotEmpty() && (range.last == candles.lastIndex || atReplayEdge) }
        ?.let { PriceScale.followedCenter(autoCenter[0].takeUnless { c -> c.isNaN() }, it, fitted.high - fitted.low) }
    SideEffect { autoCenter[0] = autoMiddle ?: Double.NaN }
    // Older bars far from the price may leave a centred axis; the newest fifth of the screen always stays in view.
    val requestedScale = autoMiddle?.let {
        val recent = paintDisplay.takeLast(maxOf(10, paintDisplay.size / 5)).flatMap { bar -> listOf(bar.low, bar.high) }
        PriceScale.centered(paintDisplay, tradingPrices + recent + pineScaleValues, it, top, plotBottom)
    } ?: fitted
    // A scrolling replay advances the first visible bar on every step. Keep both the grid and its percent/index
    // reference while following. Panning, zooming, switching session or restarting fits a fresh view.
    val firstOpen = visible.firstOrNull()?.open?.takeIf { it > 0 } ?: 1L
    val replayFit = if (chrome.replayAxisSession != null && visible.isNotEmpty() && (range.last == candles.lastIndex || atReplayEdge)) {
        key(marketDataSource, viewKey, chrome.replayAxisSession, viewport.count, viewport.offset.coerceAtLeast(0.0), axis.mode) {
            val reference = remember { firstOpen }
            val automaticScale = if (margins == null && manualScale == null && drag == null) {
                val previous = remember(axis.fitAllBars, axis.chartOnly, axis.lockRatio) { arrayOfNulls<ReplayAxisWindow>(1) }
                val next = replayAxisWindow(previous[0], requestedScale, visible.last().timeMs, instrument.tickSize)
                SideEffect { previous[0] = next }
                next.scale
            } else requestedScale
            automaticScale to reference
        }
    } else null
    val automatic = replayFit?.first ?: requestedScale
    // A kept axis that no longer suits the bars (the market moved away, other price units) gives way to the automatic one.
    LaunchedEffect(viewKey, manualChecked, candles.isEmpty()) {
        if (!manualChecked && candles.isNotEmpty()) {
            if (manualScale?.suits(fitted) == false) manualScale = null
            manualChecked = true
        }
    }
    // Only the axis text is rebased; broker prices stay absolute.
    val axisReference = replayFit?.second ?: firstOpen
    fun axisPrice(price: Long): String = when (axis.mode) {
        PriceScaleMode.PERCENT -> formatFixed((((price.toDouble() / axisReference) - 1.0) * 10_000).roundToLong(), 2) + "%"
        PriceScaleMode.INDEXED -> formatFixed((price.toDouble() / axisReference * 10_000).roundToLong(), 2)
        else -> instrument.formatPrice(price)
    }
    val baseScale = drag?.scale ?: manualScale?.takeIf { manualChecked || it.suits(fitted) }?.copy(top = top, bottom = plotBottom) ?: automatic
    val safeBase = if (logarithmic && baseScale.high <= 1.0) automatic else baseScale
    val configuredScale = if (drag != null) baseScale else safeBase.copy(
        low = if (logarithmic && (margins == null || safeBase.low <= 0.0)) safeBase.low.coerceAtLeast(1.0) else safeBase.low,
        logarithmic = logarithmic, inverted = axis.inverted)
    val ratio = remember(axis.lockRatio, axis.mode, viewKey, margins) { doubleArrayOf(Double.NaN) }
    fun resetView() {
        tradeFitRevision++
        restoring = null
        navigateTo(resetChartViewport(nativeDesktop, plotWidth, candles.size, margins))
        manualScale = null; ratio[0] = Double.NaN
        selectedTrade = null; selectedExecution = null
    }
    val scale = if (axis.lockRatio && drag == null) {
        if (!ratio[0].isFinite()) ratio[0] = configuredScale.barRatio(viewport.count, plotWidth)
        configuredScale.withBarRatio(ratio[0], viewport.count, plotWidth)
    } else configuredScale
    val isReference = chartPrice?.rthClose == true || marketState != MarketSessionState.OPEN ||
        (axis.bidAskLines && quote == null)
    val pricePrefix = if (chartPrice?.rthClose == true) language.render("收盘") else chartPrice?.side
    val showBarDetails = !axis.bidAskLines
    if (focusedPane == null) {
        val samples = buildList {
            add(axisPrice(scale.price(top, instrument.tickSize)))
            add(axisPrice(scale.price(plotBottom, instrument.tickSize)))
            if (axis.showLastPrice) chartPrice?.let { price ->
                if (showBarDetails && !phonePane) add(instrument.symbol)
                add((pricePrefix?.let { "$it " } ?: "") + axisPrice(price.price))
                price.distinctAsk?.let { add("Ask ${axisPrice(it)}") }
                if (showBarDetails && !isReference && axis.showCountdown) countdown?.let(::add)
            }
        }
        val desired = with(density) {
            if (mobilePlatform) maxOf(44.dp.toPx(),
                samples.maxOf { textMeasurer.measure(it, axisFont, softWrap = false).size.width } + 12.dp.toPx())
            else priceAxisPixels(textMeasurer, axisFont, samples)
        }
        // Prevent a label change from shifting a dragged order or moving the replay cursor.
        val width = if (chrome.replayAxisSession != null) maxOf(desired, normalPriceColumn) else desired
        SideEffect { if (drag == null && normalPriceColumn != width) normalPriceColumn = width }
    }
    var previousAxis by remember(viewKey) { mutableStateOf(Triple(axis.mode, axis.inverted, axis.left)) }
    var previousMargins by remember(viewKey) { mutableStateOf(margins) }
    LaunchedEffect(margins) {
        if (previousMargins != margins) {
            drag = null
            manualScale = null
            previousMargins = margins
        }
    }
    LaunchedEffect(axis.mode, axis.inverted, axis.left) {
        val next = Triple(axis.mode, axis.inverted, axis.left)
        if (next != previousAxis) { drag = null; manualScale = null; previousAxis = next }
    }

    val currentScale by rememberUpdatedState(scale)
    val renderedManualScale by rememberUpdatedState(manualScale)
    val drawingLayer = chrome.drawings?.takeIf { showPricePane }?.let {
        rememberDrawingLayer(it, instrument.symbol, instrument, indicatorTimeframe, candles, periodMs, plotViewport, scale,
            Rect(left, top, right, plotBottom), bottom, colors, chrome.chartTimeZone.zoneId, rangeBars, viewKey)
    }
    val currentVisible by rememberUpdatedState(visible)
    val currentCandles by rememberUpdatedState(candles)
    val currentRangeBars by rememberUpdatedState(rangeBars)
    val currentTrades by rememberUpdatedState(trades)
    val currentExecutions by rememberUpdatedState(executions)
    val currentActions by rememberUpdatedState(actions)
    val pickTicketPrice by rememberUpdatedState(landscapePlot?.pickEntry == true && chrome.ordering)
    val currentStopPosition by rememberUpdatedState(positions.firstOrNull { it.id == selectedPositionId } ?: positions.singleOrNull())
    fun moveStopToEntry(position: Position?): (() -> Unit)? {
        val move = actions.onMoveStopToEntry ?: return null
        if (position == null || !position.protectionEditable || position.stopLoss == null) return null
        val stop = actions.breakEvenPrice(position) ?: return null
        if (stop == position.stopLoss) return null
        return { move(position, stop) }
    }
    val currentQuote by rememberUpdatedState(quote)
    val currentDrawingLayer by rememberUpdatedState(drawingLayer)
    val currentTotal by rememberUpdatedState(candles.size)
    val currentEarlierHistory by rememberUpdatedState(chrome.onNeedEarlierHistory)
    val currentHistoryDrag by rememberUpdatedState(chrome.onEarlierHistoryDrag)
    val currentHistoryWheel by rememberUpdatedState(chrome.onEarlierHistoryWheel)
    val currentLocked by rememberUpdatedState(locked)
    val orderVersions = orders.map { listOf(it.id, it.version, it.role, it.positionId, it.editable, it.filledLotsHundredths, it.request, it.protectionEditable) }
    val movedDraft = drag?.let { edit ->
        when (val line = edit.line) {
            is EditableLine.Draft -> line.request.copy(entryPrice = edit.price)
            is EditableLine.DraftProtection -> line.request.withProtection(line.stop, edit.price)
            else -> null
        }
    }
    // An R target on a market ticket changes on each quote. That derived price must
    // neither restart pointer input nor be mistaken for a manually edited target.
    val draftGestureKey = actions.marketStopPreview?.ticketKey ?: draft
    val stopPreview = drag?.marketStop
    val draftDrag = if (stopPreview != null && movedDraft != null) {
        remember(stopPreview, movedDraft) { stopPreview.estimate(movedDraft) }
    } else movedDraft?.let(actions.estimateDraft)
    val activeDraft = draftDrag?.first ?: draft
    val dragEstimate = drag?.let { edit ->
        when (val line = edit.line) {
            is EditableLine.Draft, is EditableLine.DraftProtection -> draftDrag?.second
            is EditableLine.Pending -> actions.estimatePending(line.order.id, edit.price)
            is EditableLine.PendingProtection -> line.order.request.withProtection(line.stop, edit.price)
                .let { actions.estimatePendingProtection(line.order.id, it.stopLoss, it.takeProfit) }
            is EditableLine.Protection -> null
            is EditableLine.Standalone -> actions.estimateStandalone(line.order, edit.price)
        }
    }
    val activePreview = if (drag?.line is EditableLine.Draft || drag?.line is EditableLine.DraftProtection) dragEstimate else preview
    // A market draft enters at the side of the quote it trades against, so its lines show even while the estimate is invalid.
    val draftEntry = activeDraft?.let { it.entryPrice ?: activePreview?.entryPrice ?: quote?.let { q -> if (it.side == Side.BUY) q.ask else q.bid } }
    val floatingUnit = com.unitrading.ui.LocalFloatingUnit.current
    val lines = if (showPricePane) orderLines(instrument, positions, selectedPosition, orders, activeDraft, activePreview, draftEntry, drag,
        OrderLineOptions(showPositions, showOrders, actions.editPending, actions.editPendingProtection, actions.addProtection, actions.removeProtection,
            actions.addPositionProtection, actions.draftStopManaged, actions.draftTargetManaged, actions.directDraftSubmit, actions.inlineDraftQuantity), quote,
        actions.positionPnlOverride, actions.positionExitPnlOverride, floatingUnit, actions.positionGrossAtExit) else emptyList()
    val currentLines by rememberUpdatedState(lines)
    drawingLayer?.bindChart(
        orderLineAt = { point -> currentLines.any { it.edit != null && abs(currentScale.y(it.price) - point.y) <= 8 * density.density } },
        onZoomRange = { from, to -> navigateTo(zoomedViewport(from, to, currentTotal)); manualScale = null },
        indicatorValuesAt = { index -> overlays.flatMap { item -> item.series.mapNotNull { series -> series.values.getOrNull(index)?.takeUnless { it.isNaN() } } } },
    )
    val readout = drag?.let {
        dragReadout(instrument, it, dragEstimate, lines.firstOrNull { line -> line.moving },
            sizedLots = draftDrag?.first?.lotsHundredths.takeIf { actions.stopRequiredForSizing },
            floatingUnit = floatingUnit, draft = activeDraft)
    }
    // While a phone order panel is open the legend leaves the order lines' labels free, returning only for a drag's estimate.
    val legendShown = landscapePlot != null || !chrome.ordering || readout != null
    val labelStyle = axisFont.copy(color = colors.Muted)
    val chinese = language == com.unitrading.app.UiLanguage.CHINESE
    val tagTexts = HashMap<String, TextLayoutResult>()
    fun tagText(value: String) = tagTexts.getOrPut(value) { textMeasurer.measure(language.render(value), labelStyle) }
    val tagMetrics = with(density) {
        orderTagMetrics(compact, tagText("0").size.height)
    }
    val labelPlot = Rect(left + with(density) { 3.dp.toPx() }, top, right - with(density) { 8.dp.toPx() }, plotBottom)
    val reserved = listOfNotNull(legendArea?.takeIf { legendShown || configuredIndicators.isNotEmpty() })
    val orderTags = layoutOrderTags(lines, scale, labelPlot, reserved, tagMetrics) { tagText(it).size.width.toFloat() }
    val hideAlerts = chrome.drawings?.hideAlerts == true
    val priceLevels = if (hideAlerts || chrome.replayAxisSession != null) emptyList() else chrome.alertLevels
    val alertMarks = if (!showPricePane || priceLevels.isEmpty()) emptyList()
    else with(density) {
        placeAlertMarks(priceLevels, scale, labelPlot, reserved + orderTags.map { it.bounds },
            maxOf((if (compact) 28.dp else 23.dp).toPx(), tagText("0").size.height + 5.dp.toPx()),
            4.dp.toPx(), instrument::formatPrice) { tagText(it).size.width + 34.dp.toPx() }
    }
    val alertGestures = remember(accountKey, viewKey, instrument.symbol, instrument.executionSymbol, size, hideAlerts) { AlertGestures() }
    val currentMarks by rememberUpdatedState(alertMarks)
    val alertActions by rememberUpdatedState(chrome.alertActions)
    val editAlert by rememberUpdatedState(chrome.onEditAlert)
    val currentTags by rememberUpdatedState(orderTags)
    val toggleUnit by rememberUpdatedState(LocalToggleFloatingUnit.current)
    val unitHint = if (floatingUnit == com.unitrading.app.FloatingUnit.MONEY) "切换为 Ticks" else "切换为金额"
    // Only the exact P&L cell switches units. It stays draggable and is never a broker action.
    fun List<PlacedTag>.resultAt(point: Offset) = asReversed().firstNotNullOfOrNull { tag ->
        tag.cells.firstOrNull { it.cell.kind == CellKind.RESULT && it.bounds.contains(point) }
    }
    val hoveredButton = hoverPoint?.let { orderTags.buttonAt(it) ?: if (toggleUnit != null) orderTags.resultAt(it) else null }
    val chartCursor = when {
        hoveredButton?.cell?.action != null || hoveredButton?.cell?.kind == CellKind.RESULT -> PointerIcon.Hand
        drag != null || hoverPoint?.let { it.x in left..right && it.y in top..plotBottom && grabAt(it, orderTags, lines, scale, 22 * density.density) != null } == true -> panelResizeCursor(false)
        else -> PointerIcon.Default
    }
    val step = plotWidth / plotViewport.count.toFloat()
    val candleWidth = candleWidths(step, density.density)
    val currentViewport by rememberUpdatedState(plotViewport)
    /**
     * The bar slot under [x], counted from the first bar on screen. It does not stop at the loaded bars: in the empty space
     * before the oldest bar it is negative, after the newest one it exceeds the last index of [visible].
     */
    fun visibleIndex(x: Float, view: ChartViewport = currentViewport): Int =
        view.slotAt(((x - left) / plotWidth).toDouble(), currentTotal) - view.range(currentTotal).first
    val cursorContract = instrument.executionSymbol ?: instrument.symbol
    val publishCursor by rememberUpdatedState<(Int?, Float?, ChartViewport) -> Unit>({ index, y, view ->
        if (synchronization?.settings?.crosshair == true) {
            val slot = index?.let { view.range(candles.size).first + it }
            // Publish exactly the time shown by this pane's badge, including its empty margins.
            val time = slot?.let {
                if (rangeBars == null) slotTime(candles, it, periodMs) else rangeSlotTime(rangeBars, it)
            }
            val work = synchronization.workspace
            if (slot == null || time == null) work.clearCursor(synchronization.chart)
            else work.point(LinkedChartCursor(synchronization.chart, cursorContract, time,
                y?.takeIf { showPricePane && it in top..plotBottom }?.let { currentScale.price(it, instrument.tickSize) },
                rangeBars?.getOrNull(slot)?.key, instrument.priceDecimals))
        }
    })
    fun pointAt(index: Int?, y: Float?, view: ChartViewport = currentViewport) {
        crosshair = index
        crosshairY = y
        publishCursor(index, y, view)
    }
    fun maximizePane(pane: ChartPaneTarget?) {
        priceMaximized = pane == ChartPaneTarget.Price
        maximizedIndicator = pane as? ChartPaneTarget.Indicator
        chartTaps.reset()
        pineClickRequest = null
        pineTableTap = null
        pointAt(null, null)
        if (pane != null && nativeDesktop) chartFocus.requestFocus()
    }
    val togglePane by rememberUpdatedState<(ChartPaneTarget) -> Unit>({ pane ->
        if (focusedPane == pane) maximizePane(null)
        else if (focusedPane == null && splitPanes.isNotEmpty()) maximizePane(pane)
    })
    LaunchedEffect(pineClickRequest) {
        val request = pineClickRequest ?: return@LaunchedEffect
        val target = request.result.await()
        if (pineClickRequest === request) {
            pineClickRequest = null
            if (target != null && target.id in currentPineIds) currentEditIndicator?.invoke(target.id, target.title)
            else request.onMiss()
        }
    }
    DisposableEffect(synchronization?.workspace, synchronization?.chart, viewKey) {
        onDispose { synchronization?.workspace?.clearCursor(synchronization.chart) }
    }
    /** The first and last slot the crosshair can stand on, counted like [visibleIndex]. */
    val crosshairSlots = plotViewport.slots(candles.size).let { (it.first - range.first)..(it.last - range.first) }
    // A stationary pointer can acquire a new time or price after a bar closes, a history
    // page arrives or auto-scale changes. Only the pane owning the pointer may republish.
    if (synchronization?.settings?.crosshair == true) SideEffect {
        val owner = synchronization.workspace.cursor?.chart
        if (owner == synchronization.chart) {
            publishCursor(crosshair?.takeIf { it in crosshairSlots }, crosshairY, plotViewport)
        } else if (owner != null && crosshair != null) {
            // A previous tap must not reappear when the new owner leaves the chart.
            crosshair = null
            crosshairY = null
        }
    }
    /**
     * The bar the legend and the pane titles read: the one under the crosshair, the nearest one while the crosshair stands
     * past either end of the bars, the newest without a crosshair.
     */
    val lineCursorX = dragCursorX.takeIf { drag != null }
    val lockedTime = chrome.lockedCrosshairTime.takeIf { lineCursorX == null }
    val remoteCursor = synchronization?.remoteCursor.takeIf { lineCursorX == null }
    val linkedSlot = remoteCursor?.slotIn(candles, periodMs, rangeBars, cursorContract)
    // A time in the other pane's empty margin can be hours past this plot on a shorter
    // interval. Keep its time and price visible without scrolling or selecting a substitute bar.
    val projectedTime = remoteCursor?.time?.takeIf {
        lockedTime == null && rangeBars == null && linkedSlot != null && linkedSlot !in candles.indices
    }
    val edge = when {
        projectedTime == null || linkedSlot == null || linkedSlot in slots -> 0
        linkedSlot < slots.first -> -1
        else -> 1
    }
    val displayedCrosshair = when {
        lockedTime != null -> {
            val exact = lockedRangeBar?.let { key -> rangeBars?.indexOfFirst { it.key == key && it.timeMs == lockedTime } }
                ?.takeIf { it >= 0 }
            (exact ?: linkedCandleIndex(candles, lockedTime, periodMs, rangeBars != null))?.minus(range.first)
        }
        remoteCursor != null -> linkedSlot?.takeIf { it in slots }?.minus(range.first)
        else -> crosshair
    }
    val displayedCursorY = when {
        lockedTime != null -> null
        remoteCursor != null -> remoteCursor.priceFor(cursorContract, instrument.priceDecimals)?.takeIf { showPricePane }
            ?.let(scale::y)?.takeIf { it in top..plotBottom }
        else -> crosshairY
    }
    val readoutIndex = (displayedCrosshair ?: visible.lastIndex).coerceAtMost(visible.lastIndex).coerceAtLeast(0)

    val capture = LocalCapture.current
    val shareChart: (() -> Unit)? = capture?.let { (bridge, _) ->
        {
            val drawings = chrome.drawings?.takeUnless { it.hideDrawings }?.drawings.orEmpty()
            bridge.present(captureCard(instrument.symbol,timeframe,visible,range.last,drawings,
                overlays.filter { it.pine == null }.flatMap { plot -> plot.series.map { it.values } },
                if(showHistory) trades else emptyList()))
        }
    }
    if (capture != null && shareChart != null) {
        val (bridge, id) = capture
        val latest = rememberUpdatedState(shareChart)
        DisposableEffect(bridge,id) {
            val share = { latest.value.invoke() }
            bridge.charts[id] = share
            onDispose { if (bridge.charts[id] === share) bridge.charts.remove(id) }
        }
        val target = bridge.locate
        LaunchedEffect(target,viewKey,candles.isEmpty()) {
            if(target != null && target.symbol==instrument.symbol && target.seconds==timeframe.seconds && candles.isNotEmpty()) {
                val index=candles.indexOfLast { it.timeMs <= target.at*1000 }
                if(index>=0) navigateTo(viewport.copy(offset=candles.size-index-viewport.count/2).bounded(candles.size))
                if(bridge.locate==target)bridge.locate=null
            }
        }
    }
    LaunchedEffect(focusedTrade?.id, viewKey) {
        if (focusedTrade != null && focusedTrade.symbol == instrument.executionSymbol) {
            selectedTrade = focusedTrade
            selectedExecution = null
            val index = candles.indexOfLast { it.timeMs <= focusedTrade.closedAtMs }
            if (index >= 0) navigateTo(viewport.copy(offset = candles.size - index - viewport.count / 2).bounded(candles.size))
        }
    }
    LaunchedEffect(focusedExecution?.id, viewKey, candles.firstOrNull()?.timeMs) {
        if (focusedExecution != null && focusedExecution.symbol == instrument.executionSymbol) {
            selectedExecution = focusedExecution
            selectedTrade = null
            val index = candles.indexOfLast { it.timeMs <= focusedExecution.timeMs }
            if (index >= 0) navigateTo(viewport.copy(offset = candles.size - index - viewport.count / 2).bounded(candles.size))
        }
    }
    LaunchedEffect(actions.marketStopPreview?.ticketKey) {
        val key = drag?.marketStop?.ticketKey
        if (key != null && key !== actions.marketStopPreview?.ticketKey) drag = null
    }
    LaunchedEffect(selectedPosition?.id, selectedPosition?.version, positions.map { it.id }, orderVersions) { drag = null }
    LaunchedEffect(viewKey, replayRunKey, replayFocus, candles.size, candles.firstOrNull()?.timeMs, candles.lastOrNull()?.timeMs, rangeBars?.lastOrNull()?.key, sharedWindow, syncedDateRange) {
        if (refocus) {
            appliedFocus = replayFocus
            restoring = null
            manualScale = null
            ratio[0] = Double.NaN
        }
        viewport = reconciledViewport
        if (candles.isNotEmpty()) restoring = null
        previousCandles = candles
        previousRangeBars = rangeBars.orEmpty()
    }
    LaunchedEffect(chrome.lockedCrosshairTime) { if (chrome.lockedCrosshairTime == null) lockedRangeBar = null }
    // Kept as it changes, for when this series is shown again; a view still waiting for its bars is not replaced meanwhile.
    LaunchedEffect(viewKey, viewport, manualScale?.low, manualScale?.high) {
        if (views != null && candles.isNotEmpty() && restoring == null) views.keep(viewKey, SavedChartView.of(viewport, candles, manualScale, rangeBars))
    }
    SideEffect { shownCount[0] = viewport.count }

    // The symbol legend and the indicator list each fold without affecting the other.
    var collapsed by remember(chrome.legendCollapsed) { mutableStateOf(chrome.legendCollapsed) }
    var indicatorListCollapsed by remember(chrome.indicatorListCollapsed, smallPane) {
        mutableStateOf(chrome.indicatorListCollapsed ?: smallPane)
    }
    val toggleIndicatorList = {
        indicatorListCollapsed = !indicatorListCollapsed
        chrome.onIndicatorListCollapsed?.invoke(indicatorListCollapsed)
        Unit
    }
    val layers = layerState.toggles(chrome.drawings)
    val indicatorToggle = onIndicators?.let { open -> ChartToggle(if (indicators.isEmpty()) "指标" else "指标 ${indicators.size}", indicators.any { it.visible }, open) }
    val pickable = instruments.ifEmpty { listOf(instrument) }
    // Phones pin one toolbar row above the chart in every mode; wider layouts float the full toolbar over the plot.
    val phoneCloud = LocalCommunity.current?.takeIf {
        it.mobile && chrome.phoneContextMenu && !chrome.sharedToolbar && chrome.replayAxisSession == null
    }
    val toolbar: @Composable (Modifier) -> Unit = { m ->
        ChartToolbar(instrument, pickable, onSymbol, timeframe, onTimeframe, intervals, layers, indicatorToggle, m, compact, chrome.toolbarEnd,
            onShare = shareChart, onAlerts = chrome.onAlerts, phoneWheel = chrome.phoneContextMenu, phoneLayout = chrome.phoneLayout,
            chartStyleControl = {
                chrome.onChartStyle?.let { onStyle ->
                    ChartStyleMenu(chrome.chartStyle, framed = !chrome.phoneContextMenu, onStyle = onStyle)
                }
            },
            additionalControls = {
                if (phoneCloud != null) PhoneCommunityLayoutButton(phoneCloud, LocalAxisWorkspace.current)
            })
    }

    // Keep the canvas and its pointer handlers in their own composable lambda. Inlining the entire
    // chart, including its overlays, can exceed the JVM method size limit on desktop.
    val plotCanvas: @Composable () -> Unit = {
        val crosshairState = (if (edge != 0) linkedSlot?.minus(range.first) else displayedCrosshair)
            ?.takeIf { edge != 0 || it in crosshairSlots }?.let { index ->
            "$index@" + (displayedCursorY?.takeIf { showPricePane && it in top..plotBottom }
                ?.let { scale.price(it, instrument.tickSize).toString() } ?: "none")
        } ?: "none"
        Canvas(
            Modifier.fillMaxSize().background(colors.Chart).then(replayPlacement)
                .onSizeChanged { size = it; chartMeasured = true }.testTag("trading-chart")
                .pointerInput(accountKey, viewKey, size, priceColumn, axis.left, axis.mode, axis.lockRatio, fitVisibleBars) {
                    // Initial pass wins over drawing/order-line gestures. Once two fingers take
                    // ownership, consume through the LAST finger up: never commit a leftover drag.
                    awaitPointerEventScope {
                        var pinchOwned = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val fingers = event.changes.filter { it.pressed && it.type == PointerType.Touch }
                            if (!pinchOwned && fingers.size >= 2 && fingers.all {
                                it.position.x in left..right && it.position.y in top..(if (currentShowPricePane) currentPlotBottom else bottom)
                            }) {
                                pinchOwned = true
                                drag = null; pointAt(null, null); hoverPoint = null; lineMenu = null; plotMenu = null
                                currentDrawingLayer?.controller?.cancelPointerGesture()
                            }
                            if (!pinchOwned) continue
                            val stable = fingers.filter { it.previousPressed }.take(2)
                            if (stable.size == 2) {
                                val a = stable[0]; val b = stable[1]
                                val before = (a.previousPosition + b.previousPosition) / 2f
                                val after = (a.position + b.position) / 2f
                                val oldDistance = (a.previousPosition - b.previousPosition).getDistance()
                                val distance = (a.position - b.position).getDistance()
                                if (oldDistance > 8 * density.density && distance > 8 * density.density) {
                                    val factor = (distance / oldDistance).toDouble().coerceIn(.2, 5.0)
                                    navigateTo(viewport.pinch(factor, (before.x - left) / plotWidth, (after.x - left) / plotWidth,
                                        currentTotal, maxVisibleCandleCount(plotWidth)))
                                    // In auto-fit, two fingers change the time view only: the price axis
                                    // keeps fitting the newly visible bars rather than becoming manual.
                                    if (currentShowPricePane && !(fitVisibleBars && manualScale == null)) {
                                        val s = currentScale
                                        manualScale = s.pinch(factor, (before.y - top) / (currentPlotBottom - top),
                                            (after.y - top) / (currentPlotBottom - top), instrument.tickSize * 4.0)
                                        ratio[0] = Double.NaN
                                    }
                                }
                            }
                            event.changes.forEach { it.consume() }
                            if (event.changes.none { it.pressed }) pinchOwned = false
                        }
                    }
                }
                .onPreviewKeyEvent { event ->
                    chrome.drawings?.inlineText == null && saveLayout != null && chrome.onReplayKey == null &&
                        saveKey.handle(event, chrome.chartViewId, saveLayout)
                }
                .then(drawingLayer?.takeIf { chrome.onPineInputAnchor == null }?.let { Modifier.drawingCursor(it).drawingInput(it, tablet = chrome.compactContextMenu) } ?: Modifier)
                .semantics {
                    contentDescription = instrument.name + (if (chinese) "K线。" else " chart. ") + language.render("双指张合缩放，双指移动平移；拖动图表平移；" + (if (locked) "图表已锁定，滚轮前后移动图表；" else "滚轮缩放时间，在右侧价格轴上滚动缩放价格；") + "上下滑动右侧价格轴缩放价格，左右滑动底部时间轴缩放时间。拖动指标窗口上沿调整高度。订单线可拖动预览，线上按钮可平仓或撤单，右键或长按打开同样的操作，从 TP、SL 按钮拖动到目标价设置止盈止损。在空白处点右键或长按可选择订单并打开下单栏。" +
                        (actions.tradingKeys?.let {
                            if (actions.stopRequiredForSizing) "图表获得焦点后按 ${it.buy} 或 ${it.sell} 打开下单栏填写止损价。"
                            else "已开启键盘下单：图表获得焦点后按 ${it.buy} 市价买入，按 ${it.sell} 市价卖出。"
                        } ?: actions.shortcuts?.bindings?.entries?.joinToString(" · ") { "${it.value} ${it.key.title}" } ?: "") + (displayQuote?.let {
                            "${if (quote == null || marketState != MarketSessionState.OPEN) "最后报价" else "实时报价"} Bid ${instrument.formatPrice(it.bid)}，Ask ${instrument.formatPrice(it.ask)}。"
                        } ?: "暂无 Bid/Ask 报价。") + (watermark?.let { "水印 $it。" } ?: "") +
                        (if (canMaximizePane) "双击主图或副图放大，再次双击还原。" else ""))
                    stateDescription = "style:${chrome.chartStyle};bars:${viewport.count};offset:${viewport.offset};low:${scale.low};high:${scale.high};auto:${manualScale == null};locked:$locked;panes:${panes.size};overlays:${if (showPricePane) overlays.size else 0};pricePane:$showPricePane;cross:$crosshairState;plotBottom:$plotBottom;lockedTime:${chrome.lockedCrosshairTime ?: "none"};barStep:$step;barBody:${candleWidth.body};plotTop:$top;countdown:${countdown ?: "none"};history:${if (showPricePane && showHistory) trades.size + executions.size else 0};priceColumn:$priceColumn;timeColumn:$bottomMargin;windowStart:${plotViewport.start(candles.size)};priceLine:${chartPrice?.takeIf { showPricePane }?.description ?: "none"}"
                    val lineActions = lines.flatMap { it.cells }.mapNotNull { cell -> cell.action?.let { action -> CustomAccessibilityAction(language.render(cell.hint)) { currentActions.onLineAction(action); true } } }
                    val buttons = mutableMapOf<String, Rect>()
                    for (tag in orderTags) for (placed in tag.cells) {
                        val cell = placed.cell
                        if (cell.action != null || cell.drag != null) buttons[language.render(cell.hint)] = placed.bounds
                        if (cell.kind == CellKind.RESULT && toggleUnit != null)
                            buttons[tag.line.cells.first().text + " · " + language.render(unitHint)] = placed.bounds
                    }
                    customActions = if (toggleUnit != null && orderTags.any { tag -> tag.cells.any { it.cell.kind == CellKind.RESULT } })
                        lineActions + CustomAccessibilityAction(language.render(unitHint)) { toggleUnit?.invoke(); true }
                    else lineActions
                    set(OrderTagButtons, buttons)
                }
                .pointerHoverIcon(chartCursor)
                .pointerInput(accountKey, viewKey, size, priceColumn, axis.left, axis.mode, axis.lockRatio, alertGestures) {
                    /** The menu of the order line at [point], or else the plot's own; whether one opened. */
                    fun openChartMenu(point: Offset, touch: Boolean): Boolean {
                        if (!currentShowPricePane || inputAnchorPick != null) return false
                        if ((if (axis.left) point.x < left else point.x > right) && point.y in top..currentPlotBottom) {
                            axisPopup.open(currentScale.price(point.y, instrument.tickSize))
                            return true
                        }
                        if (point.x !in left..right || point.y !in top..currentPlotBottom) return false
                        val line = lineAt(point, currentTags, currentLines, currentScale, (if (touch) 14 else 8) * density.density)
                        if (line != null) {
                            val position = (line.edit as? EditableLine.Protection)?.position
                                ?: (line.cells.lastOrNull()?.action as? LineAction.ClosePosition)?.position
                            lineMenu = LineMenu(point, line.cells.filter { it.action != null }, position)
                        }
                        else {
                            val mark = currentMarks.atLine(point.y, (if (touch) 10 else 5) * density.density)
                            if (mark?.bounds != null) {
                                alertGestures.menu = mark.levels
                                return true
                            }
                            // Nothing under the pointer: the plot's own menu, at the price the crosshair shows there.
                            val price = currentScale.price(point.y, instrument.tickSize)
                            val orders = plotOrders(price, currentQuote, currentActions.entryKinds, desktop = !touch)
                            val index = currentViewport.slotAt(((point.x - left) / plotWidth).toDouble(), currentTotal)
                            val ranges = currentRangeBars
                            plotMenu = PlotMenu(point, price, orders, desktop = !touch,
                                timeMs = if (ranges == null) slotTime(currentCandles, index, periodMs) else rangeSlotTime(ranges, index),
                                longPress = touch, rangeBarKey = ranges?.getOrNull(index)?.key, position = currentStopPosition)
                        }
                        return true
                    }
                    // On the Initial pass, so the tap and drag detectors below never see the press that opens a menu.
                    // A right click and a finger held still on the plot open the same menus.
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type != PointerEventType.Press || inputAnchorPick != null) continue
                            // The drawing layer saw the press first: it opened a drawing's menu, ended a placement, or
                            // took a press on a drawing it holds, whose menu it opens itself when the finger stays.
                            if (event.changes.any { it.isConsumed }) continue
                            val down = event.changes.firstOrNull() ?: continue
                            if (event.buttons.isSecondaryPressed) {
                                if (openChartMenu(down.position, touch = false)) event.changes.forEach { it.consume() }
                                continue
                            }
                            if (down.type != PointerType.Touch || event.changes.count { it.pressed } != 1) continue
                            val point = down.position
                            // The finger has to stay down, alone and still, for the long-press time; a lift, a slide or a
                            // second finger leaves the gesture to the tap, pan and pinch detectors.
                            val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val next = awaitPointerEvent(PointerEventPass.Initial)
                                    val finger = next.changes.firstOrNull { it.id == down.id }
                                    if (next.changes.any { it.isConsumed } || next.changes.count { it.pressed } != 1 || finger == null || !finger.pressed ||
                                        (finger.position - point).getDistance() > viewConfiguration.touchSlop) break
                                }
                                true
                            }
                            if (released != null) continue
                            // A drawing under the finger first, as for a right click, then an order line, then the plot.
                            val layer = currentDrawingLayer
                            val ctx = layer?.ctx
                            val opened = (layer != null && ctx != null && layer.controller.openMenuAt(point, ctx, layer.orderLineAt)) ||
                                openChartMenu(point, touch = true)
                            if (!opened) { layer?.controller?.showTooltip(point); continue }
                            // The crosshair shows the price the menu names; the rest of the gesture belongs to the menu.
                            pointAt(visibleIndex(point.x), point.y)
                            do {
                                val next = awaitPointerEvent(PointerEventPass.Initial)
                                next.changes.forEach { it.consume() }
                            } while (next.changes.any { it.pressed })
                        }
                    }
                }
                .pointerInput(accountKey, marketDataSource, viewKey, replayRunKey, size, priceColumn, axis.left, axis.mode, axis.lockRatio, margins) {
                    awaitPointerEventScope {
                        var lastScroll: Long? = null
                        var scrollPage: ((Long) -> Unit)? = null
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Press) {
                                if (nativeDesktop && event.buttons.isPrimaryPressed) chartFocus.requestFocus()
                                lastChartPressWasTouch = event.changes.firstOrNull()?.type == PointerType.Touch
                                val down = event.changes.singleOrNull { it.pressed }
                                if (down != null && (down.type == PointerType.Touch || event.buttons.isPrimaryPressed))
                                    chartTaps.press(down.uptimeMillis, down.type == PointerType.Touch)
                                else chartTaps.reset()
                                pineTableTap = null
                                if (lastChartPressWasTouch) hoverPoint = null
                            }
                            else if (event.type == PointerEventType.Exit) { hoverPoint = null; chartTaps.reset() }
                            else if (event.type == PointerEventType.Scroll) {
                                val change = event.changes.firstOrNull() ?: continue
                                chartTaps.reset()
                                pineTableTap = null
                                val point = change.position
                                val ticks = change.scrollDelta
                                change.consume()
                                if (drag != null) continue
                                if (currentShowPricePane && (if (axis.left) point.x < left else point.x >= right) && point.y < currentPlotBottom && !currentLocked) {
                                    if (ticks.y == 0f || !ticks.y.isFinite()) continue
                                    // Several wheel events can arrive before Compose draws the next frame.
                                    // Accumulate on the last write, then resume from the displayed scale after layout.
                                    val pending = manualScale?.takeIf { it != renderedManualScale }
                                    manualScale = (pending ?: currentScale).zoomWheel(ticks.y, instrument.tickSize * 4.0, point.y)
                                    ratio[0] = Double.NaN
                                }
                                else {
                                    // Sideways scrolling (Shift + wheel, or a trackpad) moves through time; rolling zooms, or on a
                                    // locked chart moves through time too: rolling towards the user goes later, as Shift + wheel does.
                                    val sideways = abs(ticks.x) > abs(ticks.y)
                                    val next = if (sideways || currentLocked) viewport.pan(-(if (sideways) ticks.x else ticks.y) * plotWidth * .1f, plotWidth, currentTotal)
                                        else viewport.zoomAt(ticks.y, ((point.x - left) / plotWidth).coerceIn(0f, 1f), currentTotal, maxVisibleCandleCount(plotWidth))
                                    navigateTo(next)
                                    // Wheel / trackpad pans don't pass through detectDragGestures.
                                    // Snapshot one page action per scroll burst, never on a zoom.
                                    if ((sideways || currentLocked) && currentHistoryWheel != null) {
                                        if (lastScroll?.let { change.uptimeMillis - it > 350 } != false)
                                            scrollPage = currentHistoryWheel
                                        lastScroll = change.uptimeMillis
                                        if ((if (sideways) ticks.x else ticks.y) < 0 &&
                                            next.range(currentTotal).first <= maxOf(5, (next.count / 4).toInt())) {
                                            currentCandles.firstOrNull()?.let { scrollPage?.invoke(it.timeMs) }
                                            scrollPage = null
                                        }
                                    }
                                    if (crosshair != null) pointAt(visibleIndex(point.x, next), point.y, next)
                                }
                            }
                            else if ((event.type == PointerEventType.Move || event.type == PointerEventType.Enter) && event.changes.none { it.pressed }) {
                                val pointer = event.changes.firstOrNull()?.takeIf { it.type != PointerType.Touch }?.position ?: continue
                                pineTableTap = null
                                hoverPoint = pointer
                                if (drag == null) pointAt(visibleIndex(pointer.x), pointer.y)
                            }
                        }
                    }
                }
                .pointerInput(accountKey, viewKey, size, priceColumn, showHistory, alertGestures, panes.size, axis.left, axis.mode, axis.lockRatio) {
                    detectTapGestures(onTap = { point ->
                        inputAnchorPick?.let { choose ->
                            if (currentShowPricePane && point.x in left..right && point.y in top..currentPlotBottom) {
                                val candle = currentVisible.getOrNull(visibleIndex(point.x))
                                if (candle != null) choose(candle.timeMs, currentScale.price(point.y, instrument.tickSize) / priceFactor)
                            }
                            chartTaps.reset()
                            return@detectTapGestures
                        }
                        if (toggleUnit != null && currentTags.resultAt(point) != null) {
                            chartTaps.reset()
                            toggleUnit?.invoke()
                            return@detectTapGestures
                        }
                        val button = currentTags.buttonAt(point, if (compact) 8 * density.density else 0f)
                        if (button != null) {
                            chartTaps.reset()
                            if (button.cell.action == LineAction.EditDraftQuantity) quantityMenu = true
                            else button.cell.action?.let(currentActions.onLineAction)
                            return@detectTapGestures
                        }
                        if (point.x in left..right && point.y in top..currentPlotBottom &&
                            lineAt(point, currentTags, currentLines, currentScale, 8 * density.density) == null) {
                            val mark = currentMarks.atLine(point.y, 5 * density.density)
                            if (mark != null) {
                                val first = chartTaps.tap(point, viewConfiguration.doubleTapTimeoutMillis, 8.dp.toPx())
                                if (first != null) {
                                    if (mark.levels.size == 1) editAlert(mark.levels.first().id) else alertGestures.menu = mark.levels
                                }
                                return@detectTapGestures
                            }
                        }
                        val pane = paneAt(point)
                        // Buttons, editable lines and alert marks take precedence. A plain price
                        // tap only updates the active draft, using the same tick snap as a drag.
                        if (pickTicketPrice && pane == ChartPaneTarget.Price && point.x in left..right &&
                            point.y in top..currentPlotBottom &&
                            lineAt(point, currentTags, currentLines, currentScale, 8 * density.density) == null) {
                            chartTaps.reset()
                            currentActions.onDraftEntry(currentScale.price(point.y, instrument.tickSize))
                            return@detectTapGestures
                        }
                        val focus = toggleFocus.takeIf { pane == ChartPaneTarget.Price }
                        if (pane != null && (canEditDrawnPine || canMaximizePane || focus != null) &&
                            (pane != ChartPaneTarget.Price || lineAt(point, currentTags, currentLines, currentScale, 8 * density.density) == null)) {
                            val touch = lastChartPressWasTouch
                            val separation = (if (touch) 18 else 8).dp.toPx()
                            val first = chartTaps.tap(point, viewConfiguration.doubleTapTimeoutMillis, separation)
                            if (first != null && paneAt(first) == pane) {
                                fun expand() { if (focus != null) focus() else togglePane(pane) }
                                if (canEditDrawnPine) {
                                    val tolerance = (if (touch) 12 else 5).dp.toPx()
                                    pineClickRequest = PineClickRequest(first, point, tolerance) {
                                        if (paneAt(first) == pane && paneAt(point) == pane) expand()
                                    }
                                } else {
                                    expand()
                                    return@detectTapGestures
                                }
                            }
                        } else chartTaps.reset()
                        val bars = currentVisible
                        if (bars.isNotEmpty() && point.x in left..right && point.y < bottom) {
                            if (lastChartPressWasTouch) pineTableTap = point
                            val index = visibleIndex(point.x)
                            pointAt(index, point.y)
                            // A tap in the empty space beside the bars has no bar to pick trades from and clears the selection.
                            val barTime = if (currentRangeBars != null) rangeBarTimes(currentCandles, currentViewport.range(currentTotal).first + index)
                                else bars.getOrNull(index)?.let { it.timeMs until (it.timeMs + periodMs) } ?: LongRange.EMPTY
                            if (showHistory && currentShowPricePane) {
                                selectedTrade = currentTrades.firstOrNull { trade -> trade.closedAtMs in barTime }
                                selectedExecution = currentExecutions.filter { it.timeMs in barTime }
                                    .minByOrNull { abs(currentScale.y(it.price) - point.y) }?.takeIf { abs(currentScale.y(it.price) - point.y) <= 24 * density.density }
                                if (selectedExecution != null) selectedTrade = null
                            }
                        }
                    }, onLongPress = { point ->
                        chartTaps.reset()
                        pointAt(visibleIndex(point.x), point.y)
                    })
                }
                .pointerInput(accountKey, viewKey, size, priceColumn, alertGestures, selectedPosition?.id, selectedPosition?.version, orderVersions, draftGestureKey, panes.size, axis.left, axis.mode, axis.lockRatio, fitVisibleBars) {
                    var mode = ChartDragMode.NONE
                    var labelDragOffset = 0f
                    var requestedAtLeftEdge = false
                    var earlierThisDrag: ((Long) -> Unit)? = null
                    fun panHistory(amount: Float) {
                        val next = viewport.pan(amount, plotWidth, currentTotal)
                        navigateTo(next)
                        // At the clamp the viewport effect no longer fires. Consume at most one
                        // existing failure, never one that arrived while this same drag was held.
                        if (amount > 0f && earlierThisDrag != null &&
                            next.range(currentTotal).first <= maxOf(5, (next.count / 4).toInt())) {
                            val retry = earlierThisDrag
                            earlierThisDrag = null
                            currentCandles.firstOrNull()?.let { retry?.invoke(it.timeMs) }
                        }
                        // A short warmup can fit completely on screen, so its offset is clamped to zero.
                        if (chrome.replayAxisSession != null && amount > 0f && viewport.offset == 0.0 && !requestedAtLeftEdge) {
                            currentCandles.firstOrNull()?.let {
                                requestedAtLeftEdge = true
                                currentEarlierHistory?.invoke(it.timeMs)
                            }
                        }
                    }
                    detectDragGestures(
                        orientationLock = null,
                        onDragStart = { down, _, _ ->
                            chartTaps.reset()
                            val point = down.position
                            requestedAtLeftEdge = false
                            earlierThisDrag = currentHistoryDrag
                            dragCursorX = null
                            pointAt(null, null)
                            mode = when {
                                lineMenu != null || plotMenu != null -> ChartDragMode.NONE
                                currentShowPricePane && (if (axis.left) point.x < left else point.x >= right) && point.y < currentPlotBottom -> ChartDragMode.PRICE
                                point.y >= bottom && point.x < right -> ChartDragMode.TIME
                                point.x in left..right && point.y in top..bottom ->
                                    if (currentShowPricePane && point.y <= currentPlotBottom) ChartDragMode.PLOT else ChartDragMode.PANE
                                else -> ChartDragMode.NONE
                            }
                            val s = currentScale
                            val grab = if (mode == ChartDragMode.PLOT && inputAnchorPick == null)
                                grabAt(point, currentTags, currentLines, s, 22 * density.density, if (compact) 8 * density.density else 0f) else null
                            if (grab != null) {
                                labelDragOffset = if (grab.onTag) point.y - s.y(grab.line.price) else 0f
                                val marketStop = if ((grab.line as? EditableLine.DraftProtection)?.stop == true)
                                    currentActions.marketStopPreview else null
                                drag = LineDrag(grab.line, s, grab.line.price, marketStop)
                            } else if (mode == ChartDragMode.PLOT && inputAnchorPick == null && alertActions != null &&
                                lineAt(point, currentTags, currentLines, s, 8 * density.density) == null) {
                                val hit = currentMarks.atLine(point.y, 5 * density.density)?.levels?.singleOrNull()
                                if (hit?.movable == true) {
                                    labelDragOffset = point.y - s.y(hit.price)
                                    alertGestures.drag = AlertMove(hit, s)
                                    mode = ChartDragMode.NONE
                                }
                            }
                            if (mode == ChartDragMode.PRICE || mode == ChartDragMode.PLOT && drag == null && !(fitVisibleBars && manualScale == null)) manualScale = s
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            val active = drag
                            val move = alertGestures.drag
                            if (move != null) {
                                alertGestures.drag = move.copy(price = move.scale.price(change.position.y - labelDragOffset, instrument.tickSize))
                            } else if (active != null) {
                                val price = active.scale.price(change.position.y - labelDragOffset, instrument.tickSize)
                                drag = active.copy(price = price)
                                if (change.type == PointerType.Mouse) {
                                    val x = change.position.x.coerceIn(left, right)
                                    dragCursorX = x
                                    pointAt(visibleIndex(x), active.scale.y(price).coerceIn(active.scale.top, active.scale.bottom))
                                }
                            } else when (mode) {
                                ChartDragMode.PRICE -> { manualScale = (manualScale ?: currentScale).zoom(amount.y, instrument.tickSize * 4.0); ratio[0] = Double.NaN }
                                ChartDragMode.TIME -> navigateTo(viewport.zoom(amount.x, plotWidth, currentTotal))
                                ChartDragMode.PLOT -> {
                                    panHistory(amount.x)
                                    // Vertical finger/mouse drift while moving through time must not
                                    // cancel auto-fit. A manually set axis still pans in both directions.
                                    if (!(fitVisibleBars && manualScale == null)) manualScale = (manualScale ?: currentScale).pan(amount.y)
                                }
                                ChartDragMode.PANE -> panHistory(amount.x)
                                ChartDragMode.NONE -> Unit
                            }
                        },
                        onDragEnd = { _ ->
                            if (alertGestures.drag != null) alertGestures.finish()
                            drag?.takeIf { it.price != it.line.price }?.let { edit ->
                                val act = currentActions
                                if (edit.marketStop != null && edit.marketStop.ticketKey !== act.marketStopPreview?.ticketKey) return@let
                                when (val line = edit.line) {
                                    is EditableLine.Protection -> act.onProtection(line.position,
                                        if (line.stop) edit.price else line.position.stopLoss, if (line.stop) line.position.takeProfit else edit.price)
                                    is EditableLine.Pending -> act.onPendingEntry(line.order, edit.price)
                                    is EditableLine.PendingProtection -> line.order.request.withProtection(line.stop, edit.price)
                                        .let { act.onPendingProtection(line.order, it.stopLoss, it.takeProfit) }
                                    is EditableLine.Draft -> act.onDraftEntry(edit.price)
                                    is EditableLine.DraftProtection -> act.onDraftProtection(line.stop, edit.price)
                                    is EditableLine.Standalone -> act.onStandalone(line.order, edit.price)
                                }
                            }
                            drag = null
                        },
                        onDragCancel = {
                            if (dragCursorX != null) pointAt(null, null)
                            drag = null
                            alertGestures.drag = null
                        },
                    )
                }
                .focusRequester(chartFocus)
                .onFocusChanged { chartFocused = it.isFocused; if (!it.isFocused) {
                    saveKey.reset()
                    heldTradingKeys.clear()
                    chrome.onReplayBlur?.invoke()
                } }
                .onKeyEvent { event ->
                    if (chrome.drawings?.inlineText != null) return@onKeyEvent false
                    if (chrome.onReplayKey?.invoke(event) == true) return@onKeyEvent true
                    if (event.type == KeyEventType.KeyUp) heldTradingKeys.remove(event.key)
                    val side = actions.tradingKeys?.side(event.key, event.isCtrlPressed || event.isAltPressed || event.isMetaPressed || event.isShiftPressed)
                    val shortcut = if (event.type == KeyEventType.KeyDown)
                        actions.shortcuts?.actionFor(event.tradingChord()) else null
                    if (event.type != KeyEventType.KeyDown) false
                    // A key held down repeats its press, and an order that goes out at once must go out once: the repeats
                    // are swallowed until the key comes up. An order that asks first opens a dialog, which takes the keys.
                    else if (event.isAltPressed && !event.isShiftPressed && !event.isCtrlPressed && !event.isMetaPressed && event.key == Key.R) {
                        resetView(); true
                    }
                    else if (showPricePane && event.isShiftPressed && !event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed && event.key == Key.T && chrome.onOpenOrderAt != null) {
                        hoverPoint?.takeIf { it.x in left..right && it.y in top..plotBottom }?.let { chrome.onOpenOrderAt.invoke(scale.price(it.y, instrument.tickSize)) }; true
                    }
                    else if (shortcut != null) {
                        if (heldTradingKeys.add(event.key)) {
                            if (shortcut == TradingAction.LATEST) {
                                navigateTo(viewport.copy(offset = 0.0).bounded(candles.size))
                                tradeFitRevision++
                                manualScale = null
                            } else actions.onShortcut(shortcut)
                        }
                        true
                    }
                    else if (side != null) { if ((!actions.instantOrders && !actions.stopRequiredForSizing) || heldTradingKeys.add(event.key)) actions.onMarketOrder(side); true }
                    else when (event.key) {
                        Key.DirectionLeft -> { pointAt(((crosshair ?: visible.lastIndex) - 1).coerceAtLeast(crosshairSlots.first), null); true }
                        Key.DirectionRight -> { pointAt(((crosshair ?: 0) + 1).coerceAtMost(crosshairSlots.last), null); true }
                        Key.Escape -> { drag = null; maximizePane(null); true }
                        else -> false
                    }
                }.focusable()
        ) {
            fun text(value: String, x: Float, y: Float, color: Color = colors.Muted) {
                val layout = textMeasurer.measure(language.render(value), labelStyle.copy(color = color))
                drawText(layout, topLeft = pixelOrigin(x, y.coerceIn(0f, (size.height - layout.size.height).toFloat().coerceAtLeast(0f))))
            }
            val barStart = plotViewport.start(candles.size)
            val overlayTextBudget = PineTextBudget()
            val paneTextBudget = PineTextBudget()
            val pineClick = pineClickRequest?.takeUnless { it.result.isCompleted }
            val pineTooltip = hoverPoint?.takeIf { drag == null && hoveredButton == null }?.let { PineTooltipHover(it, chinese) }
            val pineTableTooltip = pineTooltip ?: pineTableTap?.takeIf { drag == null }?.let { PineTooltipHover(it, chinese) }
            fun barX(index: Double): Float = left + (index - barStart + .5).toFloat() * step
            fun x(time: Long): Float? {
                if (visible.isEmpty() || time < visible.first().timeMs) return null
                val index = visible.indexOfLast { it.timeMs <= time } + range.first
                if (rangeBars != null && time !in rangeBarTimes(candles, index)) return null
                if (rangeBars == null && time >= visible.last().timeMs + periodMs) return null
                return barX(index.toDouble())
            }
            val labelHeight = textMeasurer.measure("0", labelStyle).size.height.toFloat()
            val labelPadding = 3.dp.toPx()
            // Reserve the measured badge before drawing ticks, so a wider weekday never cuts a tick in half.
            val cursorIndex = displayedCrosshair?.takeIf { it in crosshairSlots && (lineCursorX != null || drawingLayer?.showsCrosshair != false) }
                ?.let { range.first + it }
            val cursorX = when {
                lineCursorX != null -> lineCursorX
                drawingLayer?.showsCrosshair == false -> null
                edge < 0 -> left + 1f
                edge > 0 -> right - 1f
                else -> cursorIndex?.let { cursorSlotX(barX(it.toDouble()), step, left, right) }
            }
            val badge = if (cursorX != null) {
                val stamp = projectedTime ?: cursorIndex?.let {
                    if (rangeBars == null) slotTime(candles, it, periodMs) else rangeSlotTime(rangeBars, it)
                }
                stamp?.let {
                    val full = crosshairTimeLabel(it, timeframe, chrome.chartTimeZone.zoneId, language, rangeBars != null)
                    fun measure(s: String) = textMeasurer.measure(
                        when { edge < 0 -> "← $s"; edge > 0 -> "$s →"; else -> s },
                        labelStyle.copy(color = colors.Surface), softWrap = false)
                    val room = plotWidth - 2 * labelPadding
                    val first = measure(full)
                    if (first.size.width <= room) first else {
                        val shorter = measure(full.substringAfter('-'))
                        if (shorter.size.width <= room) shorter else measure(full.substringAfter(' '))
                    }
                }
            } else null
            val badgeWidth = (badge?.size?.width ?: 0) + labelPadding * 2
            val badgeLeft = ((cursorX ?: left) - badgeWidth / 2).coerceIn(left, maxOf(left, right - badgeWidth))
            var nextTimeLabel = left
            fun timeTick(value: String, x: Float) {
                if (phonePane) {
                    val end = x + textMeasurer.measure(value, labelStyle).size.width
                    if (x < nextTimeLabel || end > right + .5f) return
                    nextTimeLabel = end + 6.dp.toPx()
                }
                if (badge != null && x < badgeLeft + badgeWidth + labelPadding &&
                    x + textMeasurer.measure(value, labelStyle).size.width > badgeLeft - labelPadding) return
                text(value, x, bottom + (bottomMargin - labelHeight).coerceAtLeast(0f) / 2f)
            }
            val priceTags = mutableListOf<PriceTag>()
            val priceIntervals = priceAxisIntervals(plotBottom - top, density.density, labelHeight)
            fun tickY(i: Int) = top + (plotBottom - top) * i / priceIntervals
            if (showPricePane) for (i in 0..priceIntervals) {
                val y = tickY(i)
                drawPixelRule(colors.Grid, Offset(left, y), Offset(right, y), 1f)
            }
            if (rangeBars != null) {
                var rightOfLabel = left - 8.dp.toPx()
                val stamps = mutableSetOf<Long>()
                for (i in 0..4) {
                    val index = range.first + (visible.size - 1) * i / 4
                    val at = rangeSlotTime(rangeBars, index) ?: continue
                    if (!stamps.add(at)) continue
                    val x = barX(index.toDouble())
                    val label = barDateTime(at).substringAfter(' ')
                    val width = textMeasurer.measure(label, labelStyle).size.width.toFloat()
                    val labelLeft = (x - width / 2).coerceIn(left, maxOf(left, right - width))
                    if (x !in left..right || labelLeft < rightOfLabel + 8.dp.toPx() || labelLeft + width > right) continue
                    drawPixelRule(colors.Grid, Offset(x, top), Offset(x, bottom), 1f)
                    timeTick(label, labelLeft)
                    rightOfLabel = labelLeft + width
                }
            } else if (chrome.replayAxisSession != null) {
                val widest = textMeasurer.measure(if (timeframe.isSeconds) "00:00:00" else "00:00", labelStyle).size.width.toFloat()
                val ticks = replayTimeAxisTicks(candles, slots, plotViewport.count, periodMs, plotWidth, widest + 20.dp.toPx())
                for (index in ticks) {
                    val x = barX(index.toDouble())
                    if (x !in left..right) continue
                    val stamp = slotTime(candles, index, periodMs) ?: continue
                    val label = axisTimeLabel(stamp, timeframe, chrome.chartTimeZone.zoneId)
                    val width = textMeasurer.measure(label, labelStyle).size.width.toFloat()
                    drawPixelRule(colors.Grid, Offset(x, top), Offset(x, bottom), 1f)
                    if (width <= plotWidth) timeTick(label, (x - width / 2).coerceIn(left, maxOf(left, right - width)))
                }
            } else for (i in 0..4) {
                if (visible.isEmpty()) break
                val index = ((visible.size - 1) * i / 4)
                val x = left + (range.first + index - plotViewport.start(candles.size) + .5).toFloat() * step
                drawPixelRule(colors.Grid, Offset(x, top), Offset(x, bottom), 1f)
                if (right - left >= 28f) {
                    val label = axisTimeLabel(visible[index].timeMs, timeframe, chrome.chartTimeZone.zoneId)
                    val width = if (phonePane) textMeasurer.measure(label, labelStyle).size.width.toFloat() else 28f
                    if (width <= plotWidth) timeTick(label, (x - width / 2).coerceIn(left, right - width))
                }
            }
            if (dividerSlots.isNotEmpty()) {
                val stroke = divider.line.width.dp.toPx()
                val effect = indicatorLineEffect(divider.line)
                val color = parseHexColor(divider.color) ?: colors.Muted
                clipRect(left, top, right, bottom) {
                    for (index in dividerSlots) {
                        val x = barX(index - .5)
                        drawPixelRule(color, Offset(x, top), Offset(x, bottom), strokeWidth = stroke, pathEffect = effect)
                    }
                }
            }
            val drawingFrame = drawingLayer?.let { prepareLayerFrame(it) { id -> objectRanks[drawingLayerKey(id)] ?: 0L } }
            val plotRect = Rect(left, top, right, plotBottom)
            val priceObjects = if (showPricePane) buildList<PriceObject> {
                overlays.forEach { indicator ->
                    val defaultRank = if (indicator.config.volumeOnPrice || indicator.pine?.result?.behindChart == true) -1L else 0L
                    add(PriceObject.Indicator(indicator, objectRanks[indicatorLayerKey(indicator.config.id)] ?: defaultRank))
                }
                drawingFrame?.scenes?.forEach { add(PriceObject.Drawing(it, objectRanks[drawingLayerKey(it.drawing.id)] ?: 0L)) }
            }.sortedBy { it.rank } else emptyList()
            fun androidx.compose.ui.graphics.drawscope.DrawScope.paintPriceObjects(behindCandles: Boolean) {
                priceObjects.forEach { item ->
                    if ((item.rank < 0L) == behindCandles) when (item) {
                        is PriceObject.Indicator -> {
                            if (item.item.config.volumeOnPrice)
                                drawVolumeOverlay(item.item, range, candles, plotRect, candleWidth.body, colors) { barX(it.toDouble()) }
                            else drawIndicatorOverlays(listOf(item.item), range, scale, colors) { index -> barX(index.toDouble()) }
                            item.item.pine?.let { pane ->
                                val hit = pineClick?.probe(plotRect)
                                val pineY = if (pane.independentScale) {
                                    pane.independentY(pane.bounds(range, slots, candles, periodMs), top, plotBottom)
                                } else { value: Double -> scale.yOf(value * priceFactor) }
                                drawPineVisuals(pane.result, pane.local(range), pane.local(slots), candles, periodMs,
                                    left, right, top, plotBottom, step, textMeasurer, priceFactor = priceFactor,
                                    barOrigin = pane.offset, textBudget = overlayTextBudget, geometryBudget = PineGeometryBudget(pineGeometryLimit),
                                    nonPositiveBaselineY = if (!pane.independentScale && scale.logarithmic) scale.yOf(scale.low) else Float.NaN,
                                    tooltip = pineTooltip, hit = hit, chinese = chinese, x = { barX(it + pane.offset) }, y = pineY)
                                pineClick?.record(item.item.config.id, pane.title, hit)
                            }
                        }
                        is PriceObject.Drawing -> if (drawingFrame != null) drawDrawingScene(item.scene, drawingFrame, plotRect, textMeasurer)
                    }
                }
            }
            if (showPricePane) clipRect(left, top, right, plotBottom) {
            pineOverlays.forEach { pane ->
                drawPineBackground(pane.result, pane.local(range), left, right, top, plotBottom, step) { barX(it + pane.offset) }
            }
            if (watermark != null) drawChartWatermark(watermark, plotRect, chrome.phoneContextMenu, colors, textMeasurer)
            if (activeDraft != null && draftEntry != null) {
                drawDraftZones(scale, left, plotWidth, draftEntry, activeDraft.stopLoss, activeDraft.takeProfit, colors)
            }
            drawChartContent(samplers.firstOrNull(), plotRect) {
                paintPriceObjects(true)
                paintBars(paintRows, paintDisplay, range.first, chrome.chartStyle, colors, scale, plotBottom, step,
                    candleWidth, ::barX) { index ->
                    if (index < candles.size) pineCandleTints.firstNotNullOfOrNull { it.candleColor(index) } else null
                }
                paintPriceObjects(false)
            }
            computedIndicators.forEach { indicator ->
                val pane = indicator.pine ?: return@forEach
                if (pane.result.priceTables.isEmpty()) return@forEach
                val hit = pineClick?.probe(plotRect)
                drawPineTables(pane.result.priceTables, left, right, top, plotBottom, textMeasurer, pineTableTooltip, hit, chinese)
                pineClick?.record(indicator.config.id, pane.title, hit)
            }
            drawAlertLines(alertMarks, plotRect, alertTint(colors.Chart))
            alertGestures.drag?.let { move ->
                val y = scale.y(move.price).coerceIn(top, plotBottom)
                val tint = alertTint(colors.Chart)
                drawPixelRule(tint, Offset(left, y), Offset(right, y), 2.dp.toPx())
                val previewText = textMeasurer.measure(instrument.formatPrice(move.price), labelStyle.copy(color = colors.Chart))
                val pos = pixelOrigin((left + right - previewText.size.width) / 2, y - previewText.size.height / 2)
                drawRoundRect(tint, pos - Offset(6.dp.toPx(), 3.dp.toPx()),
                    Size(previewText.size.width + 12.dp.toPx(), previewText.size.height + 6.dp.toPx()), CornerRadius(5.dp.toPx()))
                drawText(previewText, topLeft = pos)
            }
            drawingFrame?.let { drawDrawingControls(it, plotRect, textMeasurer, colors.Chart) }
            chartPrice?.let { guide ->
                val style = axisPopup.colors
                val ink = style.guideColors(colors, axis.bidAskLines, isReference)
                fun mark(price: Long, side: String?, line: Color, fill: Color, pattern: IndicatorLinePattern) {
                    val y = scale.y(price)
                    if (y !in top..plotBottom) return
                    drawPixelRule(line, Offset(left, y), Offset(right, y), 1f, pathEffect = linePatternEffect(pattern, 1f))
                    if (axis.showLastPrice) priceTags.add(PriceTag(price, contentOn(fill), fill, priority = 2,
                        reference = isReference, side = side))
                }
                mark(guide.price, pricePrefix, ink.line, ink.label, style.priceLinePattern)
                guide.distinctAsk?.let { mark(it, "Ask", ink.ask, ink.askLabel, style.askLinePattern) }
            }
            val compactHistory = !mobilePlatform && !chrome.phoneContextMenu
            if (showHistory) executions.forEach { execution ->
                val x = x(execution.timeMs) ?: return@forEach
                drawHistoryFill(x, scale.y(execution.price), execution.side == Side.BUY, step, colors,
                    compactHistory, execution.id == selectedExecution?.id)
            }
            if (showHistory) trades.forEach { trade ->
                fun marker(time: Long, price: Long, opening: Boolean) {
                    val x = x(time) ?: return
                    val upward = if (opening) trade.side == Side.BUY else trade.side == Side.SELL
                    drawHistoryFill(x, scale.y(price), upward, step, colors, compactHistory)
                }
                marker(trade.openedAtMs, trade.entryPrice, true)
                marker(trade.closedAtMs, trade.exitPrice, false)
                if (trade.id == selectedTrade?.id) {
                    val x1 = x(trade.openedAtMs)
                    val x2 = x(trade.closedAtMs)
                    if (x1 != null && x2 != null) drawLine(colors.Muted, Offset(x1, scale.y(trade.entryPrice)), Offset(x2, scale.y(trade.exitPrice)), 1.5f)
                }
            }
            lines.forEach { line ->
                val y = scale.y(line.price)
                if (y !in top..plotBottom) return@forEach
                val color = colors.lineColor(line.tone)
                drawTradingRule(line, color, left, right, y)
                priceTags.add(PriceTag(line.price, contentOn(color), color))
            }
            val tagStyle = OrderTagStyle(colors, 3.dp.toPx(), 13.dp.toPx(), closeIcon) { tagText(it) }
            orderTags.forEach { drawOrderTag(it, tagStyle, right, hoveredButton) }
            }
            panes.forEachIndexed { index, pane ->
                val bounds = paneLayout[index]
                if (folded(bounds.id)) return@forEachIndexed
                val paneRank = objectRanks[indicatorLayerKey(pane.config.id)] ?: 0L
                drawingFrame?.let { frame -> drawFullHeightScenes(frame.scenes.filter { (objectRanks[drawingLayerKey(it.drawing.id)] ?: 0L) < paneRank }, plotRect, bounds.top, bounds.bottom) }
                drawIndicatorPanes(listOf(pane), candles, range, range.first + readoutIndex, instrument, left, right, listOf(bounds), step,
                    textMeasurer, labelStyle, colors, axis.left, slots, periodMs, paneTextBudget, pineGeometryLimit,
                    pineTooltip, pineTableTooltip, pineClick, chinese, ::barX,
                    samplers.getOrNull(index + if (showPricePane) 1 else 0),
                    cornerButtonSize = if (canManageStudies) foldedHeight else 0f)
                drawingFrame?.let { frame -> drawFullHeightScenes(frame.scenes.filter { (objectRanks[drawingLayerKey(it.drawing.id)] ?: 0L) >= paneRank } + listOfNotNull(frame.draft), plotRect, bounds.top, bounds.bottom) }
            }
            drawPixelRule(colors.Border, Offset(if (axis.left) left else right, top), Offset(if (axis.left) left else right, bottom))
            drawPixelRule(colors.Border, Offset(left, bottom), Offset(right, bottom))
            drawingLayer?.let { drawLayerMarks(it, labelStyle, textMeasurer, if (axis.left) 0f else right + 4.dp.toPx(), if (axis.left) left - 4.dp.toPx() else this.size.width, bottom + 1f) { price -> axisPrice(price.roundToLong()) } }
            val tagGap = labelHeight + labelPadding * 2 + 2.dp.toPx()
            val capacity = ((plotBottom - top) / tagGap).toInt().coerceAtLeast(1)
            val tags = priceTags.filter { scale.y(it.price) in top..plotBottom }.sortedByDescending { it.priority }.distinctBy { it.price }.take(capacity).sortedBy { scale.y(it.price) }
            val firstCenter = top + labelHeight / 2 + labelPadding
            val lastCenter = maxOf(firstCenter, plotBottom - labelHeight / 2 - labelPadding)
            val lineHeight = labelHeight + labelPadding * 2
            // Reserve a line above the live price for the contract name and one below for the countdown, so a
            // position or order tag right next to the price moves aside instead of hiding them.
            val above = tags.map { if (showBarDetails && !phonePane && it.priority == 2) lineHeight else 0f }
            val below = tags.map {
                if (showBarDetails && it.priority == 2 && !it.reference && countdown != null && axis.showCountdown) lineHeight else 0f
            }
            val centers = spreadLabelCenters(tags.map { scale.y(it.price) }, firstCenter, lastCenter, tagGap, above, below)
            val extremeMarks = if (showPricePane && axis.showExtremes) {
                drawVisibleExtremes(paintDisplay, paintDisplay.indices, plotRect, scale, instrument, colors,
                    textMeasurer, chinese, { y0, y1 ->
                        val gap = 2.dp.toPx()
                        val badge = centers.indices.any { n ->
                            centers[n] + lineHeight / 2 + below[n] + gap > y0 &&
                                centers[n] - lineHeight / 2 - above[n] - gap < y1
                        }
                        var edge = if (axis.left || badge) right else this.size.width
                        orderTags.forEach { tag ->
                            if (tag.bounds.bottom + gap > y0 && tag.bounds.top - gap < y1)
                                edge = minOf(edge, tag.bounds.left - gap)
                        }
                        edge
                    }) { barX((range.first + it).toDouble()) }
            } else emptyList()
            // Place scale text after the badges are laid out so no partial digits peek out at their edges.
            val drawnPriceLabels = mutableSetOf<String>()
            if (showPricePane) for (i in 0..priceIntervals) {
                val y = tickY(i)
                val covered = centers.indices.any { index ->
                    val delta = y - centers[index]
                    delta >= -lineHeight - above[index] && delta <= lineHeight + below[index]
                }
                if (covered || !axis.left && extremeMarks.any { it.right > right &&
                    it.top < y + labelHeight / 2 && it.bottom > y - labelHeight / 2 }) continue
                val label = axisPrice(scale.price(y, instrument.tickSize))
                if (!drawnPriceLabels.add(label)) continue
                val labelX = if (axis.left) (left - textMeasurer.measure(label, labelStyle).size.width - 7.dp.toPx())
                    .coerceAtLeast(2.dp.toPx()) else right + 7.dp.toPx()
                drawAxisValue(textMeasurer, labelStyle, label, colors.Muted, labelX,
                    if (axis.left) left - 3.dp.toPx() else size.width - 3.dp.toPx(), y)
            }
            val tagLeft = if (axis.left) 0f else right + 4.dp.toPx()
            val tagWidth = (if (axis.left) left - 4.dp.toPx() else size.width - tagLeft).coerceAtLeast(1f)
            fun tagText(value: String, y: Float, color: Color) {
                drawAxisValue(textMeasurer, labelStyle, language.render(value), color,
                    tagLeft + labelPadding, tagLeft + tagWidth - labelPadding, y)
            }
            tags.zip(centers).forEachIndexed { index, (tag, center) ->
                drawTradingBadge(tag.background, colors.Muted, tagLeft, tagWidth, center, lineHeight,
                    if (axis.left) left else right, scale.y(tag.price), axis.left)
                tagText((tag.side?.let { "$it " } ?: "") + axisPrice(tag.price), center, tag.ink)
                if (showBarDetails && tag.priority == 2) {
                    // The live price tag also names the contract above and counts the bar down below, unless a neighbour needs the room.
                    val roomAbove = centers.getOrNull(index - 1)?.let { center - it } ?: Float.MAX_VALUE
                    val roomBelow = centers.getOrNull(index + 1)?.let { it - center } ?: Float.MAX_VALUE
                    if (!phonePane && roomAbove >= lineHeight * 2) {
                        drawRect(tag.background, Offset(tagLeft, center - lineHeight * 1.5f), Size(tagWidth, lineHeight))
                        tagText(instrument.symbol, center - lineHeight, tag.ink)
                    }
                    if (!tag.reference && axis.showCountdown && countdown != null && roomBelow >= lineHeight * 2) {
                        val timer = parseHexColor(axisPopup.colors.countdown)
                        drawRect(timer ?: tag.background, Offset(tagLeft, center + lineHeight / 2), Size(tagWidth, lineHeight))
                        tagText(countdown, center + lineHeight, timer?.let(::contentOn) ?: tag.ink)
                    }
                }
            }
            // A view that moved under a resting crosshair (zoom buttons, a jump to a trade) can leave its slot outside the plot.
            cursorX?.let { x ->
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))
                val line = colors.Ink.copy(alpha = if (drawingLayer?.showsCrosshairLines != false) .55f else 0f)
                drawPixelRule(line, Offset(x, top), Offset(x, bottom), 1f, pathEffect = dash)
                if (badge != null) {
                    val height = badge.size.height + labelPadding * 2
                    val preferred = minOf(bottom + 1f, size.height - height)
                    val controls = chrome.replayControlsBounds?.value?.translate(-replayChartOrigin.value)
                    val y = crosshairLabelTop(Rect(badgeLeft, preferred, badgeLeft + badgeWidth, preferred + height),
                        controls, 4.dp.toPx())
                    drawRect(colors.Ink, Offset(badgeLeft, y), Size(badgeWidth, height))
                    drawText(badge, topLeft = pixelOrigin(badgeLeft + labelPadding, y + labelPadding))
                }
                val y = displayedCursorY ?: return@let
                val value = when {
                    showPricePane && y in top..plotBottom -> axisPrice(scale.price(y, instrument.tickSize))
                    y in top..bottom -> paneValueLabel(panes, y, paneLayout, range, instrument, labelHeight, labelPadding, slots, periodMs, candles)
                    else -> null
                } ?: return@let
                drawPixelRule(line, Offset(left, y), Offset(right, y), 1f, pathEffect = dash)
                drawRect(colors.Ink, Offset(tagLeft, y - lineHeight / 2), Size(tagWidth, lineHeight))
                tagText(value, y, colors.Surface)
            }
            pineClick?.finish()
            pineTableTooltip?.draw(this, textMeasurer, colors.Ink, colors.Surface)
            hoveredButton?.let { button ->
                val tip = textMeasurer.measure(language.render(if (button.cell.kind == CellKind.RESULT) unitHint else button.cell.hint), labelStyle.copy(color = colors.Surface))
                val box = Size(tip.size.width + labelPadding * 2, tip.size.height + labelPadding * 2)
                val tipLeft = (button.bounds.center.x - box.width / 2).coerceIn(left, maxOf(left, right - box.width))
                val above = button.bounds.top - box.height - labelPadding
                val tipTop = if (above >= top) above else button.bounds.bottom + labelPadding
                drawRoundRect(colors.Ink, Offset(tipLeft, tipTop), box, CornerRadius(labelPadding, labelPadding))
                drawText(tip, topLeft = pixelOrigin(tipLeft + labelPadding, tipTop + labelPadding))
            }
        }
    }

    ChartWithNotices(modifier.background(colors.Surface), smallPane, notices = {
        key(viewKey) {
            if (openPerformance != null) PineChartNotice(pineConfigs, activePineIds, pineFrame, openPerformance)
            if (rangeBars != null && activePineIds.isNotEmpty()) {
                Surface(shape = MaterialTheme.shapes.small, color = colors.Surface, shadowElevation = 3.dp) {
                    Text("此图表的 Pine 指标需要时间周期", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelSmall, color = colors.Muted)
                }
            }
            if (hasPineLogs && !logsDismissed.value && !showPineLogs && chrome.onPineInputAnchor == null) {
                Surface(shape = MaterialTheme.shapes.small, color = colors.Surface, shadowElevation = 3.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ showPineLogs = true }, Modifier.testTag("chart-pine-logs")) { Text("Pine 日志") }
                        ActionIcon(AppIcons.Close, "关闭", "chart-pine-logs-dismiss", Modifier.size(36.dp),
                            iconSize = 17.dp, tint = colors.Muted) { logsDismissed.value = true }
                    }
                }
            }
        }
    }) {
        if (compact && !chrome.sharedToolbar) {
            toolbar(Modifier.fillMaxWidth())
            DividerLine()
        }
        if (openPerformance != null && showPinePerformance) PinePerformanceDialog(pineConfigs, activePineIds, pineFrame,
            onEdit = chrome.onEditIndicator,
            onLogs = if (hasPineLogs) ({ showPinePerformance = false; showPineLogs = true }) else null,
            onDismiss = { showPinePerformance = false })
        chrome.pineInputAnchorTitle?.let { title ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("点击图表设置 $title", Modifier.weight(1f).testTag("pine-anchor-prompt"),
                    style = MaterialTheme.typography.labelMedium)
                TextButton({ chrome.onCancelPineInputAnchor?.invoke() }, Modifier.testTag("pine-anchor-cancel")) { Text("取消") }
            }
        }
        if (showPineLogs && hasPineLogs) {
            val entries = remember(pineFrame) {
                pineFrame.values.asSequence().mapNotNull { it.result }.flatMap { result ->
                    result.logs.asReversed().asSequence().map { result.title to it }
                }.take(200).toList().sortedByDescending { it.second.timeMs }
            }
            val closeLogs = { showPineLogs = false; logsDismissed.value = true }
            TradingFormDialog(onDismissRequest = closeLogs, title = { Text("Pine 日志") },
                text = {
                    LazyColumn(Modifier.heightIn(max = 420.dp).testTag("chart-pine-log-entries")) {
                        itemsIndexed(entries) { _, (title, entry) ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                                Text("$title · ${entry.level.name} · ${barDateTime(entry.timeMs)}", style = MaterialTheme.typography.labelSmall)
                                Text(entry.message, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }, confirmButton = { DialogActionButton(closeLogs, Modifier.testTag("pine-logs-close")) { Text("关闭") } })
        }
        if (chrome.chartStyle == ChartStyle.VOLUME_CANDLES && candles.isNotEmpty() && candles.any { it.volume == null }) {
            Text("部分 K 线没有成交量，按默认宽度显示", Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("chart-volume-unavailable"), style = MaterialTheme.typography.labelSmall, color = colors.Muted)
        }
        if (chrome.chartStyle == ChartStyle.HEIKIN_ASHI) {
            Text("平均 K 线为合成价格 · 指标和交易使用原始行情", Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("chart-heikin-notice"), style = MaterialTheme.typography.labelSmall, color = colors.Muted)
        }
        if (landscapePlot != null && (showData || candles.isEmpty())) {
            Box(Modifier.padding(start = 8.dp)) {
                LandscapeLegend(instrument, instruments, onSymbol, timeframe, intervals, onTimeframe, landscapePlot.interactive)
            }
        }
        if (showData) {
            if (!compact && !chrome.sharedToolbar) {
                toolbar(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp))
                DividerLine()
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("${environment.label} · OHLC（${instrument.symbol}）", style = MaterialTheme.typography.labelMedium, color = colors.Muted)
            }
            LazyColumn(Modifier.weight(1f).testTag("ohlc-table")) {
                itemsIndexed(candles.asReversed(), key = { index, candle -> rangeBars?.get(candles.lastIndex - index)?.key ?: candle.timeMs }) { _, c ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(barDateTime(c.timeMs), style = MaterialTheme.typography.labelSmall, color = colors.Muted)
                        Text("开 ${instrument.formatPrice(c.open)}    高 ${instrument.formatPrice(c.high)}\n低 ${instrument.formatPrice(c.low)}    收 ${instrument.formatPrice(c.close)}" +
                            (c.volume?.let { "    量 ${formatVolume(it)}" } ?: ""), style = MaterialTheme.typography.bodySmall)
                    }
                    DividerLine()
                }
            }
        } else if (candles.isEmpty()) {
            if (!compact && !chrome.sharedToolbar) {
                toolbar(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp))
                DividerLine()
            }
            val waiting = chrome.sessionNotice ?: "等待交易商提供历史 K 线。"
            val message = if (axis.showCountdown && countdown != null) "$waiting 距离收线 $countdown" else waiting
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                // Keep unverified bars out of gestures, saved views, orders, history paging and Pine.
                var expired by remember(marketDataSource, viewKey) { mutableStateOf(false) }
                if (pendingMinute != null || paintPreview.isNotEmpty() && !expired) {
                    if (pendingMinute == null) LaunchedEffect(marketDataSource, viewKey) { delay(1500); expired = true }
                    val sample = if (pendingMinute != null) listOf(pendingMinute)
                        else paintPreview.takeLast(viewport.count.toInt().coerceAtLeast(2))
                    val painted = if (chrome.chartStyle == ChartStyle.HEIKIN_ASHI) HeikinAshiCache().update(sample) else sample
                    Canvas(Modifier.fillMaxSize().testTag("intraday-preview")) {
                        val floor = (size.height - bottomMargin).coerceAtLeast(top + 1f)
                        val fittedPreview = PriceScale.from(painted, emptyList(), top, floor)
                        val previewScale = fittedPreview.copy(inverted = axis.inverted,
                            logarithmic = axis.mode == PriceScaleMode.LOGARITHMIC && fittedPreview.low > 0)
                        val dx = (size.width - priceColumn).coerceAtLeast(1f) / viewport.count.toFloat().coerceAtLeast(2f)
                        val edge = size.width - if (axis.left) 0f else priceColumn
                        paintBars(sample, painted, 0, chrome.chartStyle, colors, previewScale, floor, dx, candleWidths(dx, density.density),
                            { i -> edge - (painted.size - i - .5).toFloat() * dx }) { null }
                    }
                    Text(if (chinese) "预览" else "Preview", Modifier.align(Alignment.TopEnd).padding(8.dp),
                        color = colors.Muted, style = MaterialTheme.typography.labelSmall)
                } else if (chrome.onHistoryRetry != null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        EmptyState("暂无行情", waiting, icon = com.unitrading.ui.AppIcons.Candlestick)
                        OutlinedButton(chrome.onHistoryRetry, Modifier.testTag("chart-history-retry")) { Text("重试") }
                    }
                } else EmptyState("暂无行情", message, icon = com.unitrading.ui.AppIcons.Candlestick)
                ChartIndicatorControls(configuredIndicators, emptyList(), 0, instrument, chrome, compact || chrome.tabletCompactAxis,
                    timeframe, indicatorListCollapsed, 80.dp, Modifier.align(Alignment.TopStart).padding(8.dp), moveIndicator, openPerformance, toggleIndicatorList)
            }
        } else {
            // The toolbar, legend and navigation float over the plot instead of taking their own banner above it.
            // The price-axis + button appears under the cursor. Entering it exits the canvas but
            // not the pane. Clearing the cursor there would repeatedly remove and recreate the button.
            Box(Modifier.weight(1f).fillMaxWidth().pointerInput(accountKey, viewKey, instrument.symbol) {
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Exit) pointAt(null, null)
                            if (event.type == PointerEventType.Press || event.type == PointerEventType.Release)
                                pinePointerPressed = event.changes.any { it.pressed }
                        }
                    }
                } finally {
                    pinePointerPressed = false
                }
            }) {
                plotCanvas()
                if (alertMarks.isNotEmpty()) AlertMarkLabels(alertMarks, labelStyle, chrome.onEditAlert, chrome.alertActions,
                    alertGestures, scale, instrument.tickSize, hoverPoint?.takeIf { it.x in left..right })
                AlertDialogs(alertGestures, chrome.alertActions)
                if (actions.inlineDraftQuantity) orderTags.firstOrNull { it.line.preview && it.cells.any { cell -> cell.cell.action == LineAction.EditDraftQuantity } }
                    ?.cells?.firstOrNull { it.cell.action == LineAction.EditDraftQuantity }?.let { placed ->
                        ChartDraftQuantityMenu(placed.bounds, instrument, actions, accountKey, quantityMenu) { quantityMenu = false }
                    }
                Box(Modifier.align(if (mobilePlatform) {
                    if (axis.left) Alignment.TopStart else Alignment.TopEnd
                } else {
                    if (axis.left) Alignment.BottomStart else Alignment.BottomEnd
                }).padding(horizontal = if (phoneCloud != null) 0.dp else if (mobilePlatform) 18.dp else with(density) { (priceColumn.toDp() - 48.dp).coerceAtLeast(0.dp) / 2 })) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (showPricePane && !smallPane) PriceAxisSettingsButton(axisPopup.expanded, mobilePlatform) {
                            axisPopup.open()
                        }
                        if (focusedPane != null && !nativeDesktop && (!canManageStudies || focusedPane == ChartPaneTarget.Price)) ActionIcon(AppIcons.FullscreenExit, "还原图表面板", "restore-chart-panes",
                            Modifier.size(if (smallPane) 34.dp else 44.dp).background(colors.Surface.copy(alpha = .94f), RoundedCornerShape(10.dp)),
                            tint = colors.Accent, iconSize = 22.dp) { maximizePane(null) }
                    }
                    if (showPricePane) {
                        val fitting = fitVisibleBars && manualScale == null
                        com.unitrading.ui.PhonePanelScale(chrome.phoneContextMenu, .84f) {
                            PriceAxisMenu(axisPopup.expanded, axisPopup.page, axis, fitting, logarithmic || visible.all { it.low > 0 },
                                onMargins = if (chrome.onMargins != null) ({ showMargins = true }) else null,
                                onPage = { axisPopup.page = it }, onDismiss = { axisPopup.expanded = false }, onColors = { axisPopup.editingColors = true },
                                onAlert = chrome.onPriceAlert?.let { open -> axisPopup.price?.let { price -> { open(price) } } },
                                onChange = chrome.onPriceAxis, onAuto = {
                                    // Keep the displayed bounds when switching to manual scaling.
                                    if (!fitting) tradeFitRevision++
                                    manualScale = if (fitting && visible.isNotEmpty()) scale else null
                                    chrome.onPriceAxis(axis.copy(fitAllBars = !fitting))
                                    ratio[0] = Double.NaN
                                    axisPopup.expanded = false
                                })
                        }
                    }
                }
                com.unitrading.ui.DesktopContextScale {
                    lineMenu?.let { menu ->
                        LineContextMenu(menu, { lineMenu = null }, moveStopToEntry(menu.position), chrome.phoneContextMenu,
                            chrome.compactContextMenu, actions.onLineAction)
                    }
                    plotMenu?.let { menu ->
                        val phoneMenu = chrome.phoneContextMenu && (menu.longPress || menu.desktop)
                        PlotContextMenu(menu, instrument, actions.entryLots, { plotMenu = null }, onReset = ::resetView,
                            onShare = shareChart, onAlert = chrome.onPriceAlert?.let { open -> { open(menu.price) } },
                            onLine = drawingLayer?.let { layer -> { layer.addHorizontalLine(menu.at, menu.price) } },
                            // A market order takes no price: it fills at the quote, as the trading keys' does.
                            onOrder = { order -> actions.onEntryOrder(order.side, order.kind, menu.price.takeUnless { order.kind == OrderKind.MARKET }) },
                            stopRequiredForSizing = actions.stopRequiredForSizing, attached = actions.attachedProtection, phone = phoneMenu,
                            compact = chrome.compactContextMenu,
                            moveStopToEntry = moveStopToEntry(menu.position),
                            desktopActions = if (!menu.desktop && !phoneMenu && !(chrome.compactContextMenu && menu.longPress)) null else PlotMenuActions(
                                copyPrice = { clipboard.setText(AnnotatedString(instrument.formatPrice(menu.price))) },
                                pasteDrawing = chrome.drawings?.takeIf { it.canPaste }?.let { drawings -> { drawings.paste() } },
                                openOrder = chrome.onOpenOrderAt?.let { open -> { open(menu.price) } },
                                toggleTimeLock = chrome.onLockedCrosshairTime?.takeIf { menu.timeMs != null || chrome.lockedCrosshairTime != null }?.let { change ->
                                    {
                                        val locking = chrome.lockedCrosshairTime == null
                                        lockedRangeBar = menu.rangeBarKey.takeIf { locking }
                                        change(menu.timeMs.takeIf { locking })
                                    }
                                }, timeLocked = chrome.lockedCrosshairTime != null,
                                showTable = { showData = true }, showObjects = chrome.drawings?.let { { showObjectTree = true } },
                                showTemplates = chrome.templates?.let { { showTemplates = true } },
                                removeIndicators = chrome.onIndicatorChanges?.let { change -> { change(emptyList()) } }, indicatorCount = (chrome.allIndicators ?: indicators).size,
                                removeDrawings = chrome.drawings?.let { drawings -> { drawings.removeAllDrawings() } },
                                drawingCount = chrome.drawings?.drawingCount() ?: 0,
                                settings = chrome.onOpenSettings,
                            ))
                    }
                }
                val bar = displayVisible.getOrNull(readoutIndex)
                val previous = if (bar == null) null else displayCandles.getOrNull(range.first + readoutIndex - 1)
                chrome.historyNotice?.let { message ->
                    Surface((if (chrome.phoneContextMenu) Modifier.align(Alignment.BottomCenter).padding(bottom = 56.dp, start = 8.dp, end = 8.dp)
                        else Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp)).testTag("older-history-notice"),
                        shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        if (chrome.onHistoryRetry == null) {
                            Text(message, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
                        } else Row(Modifier.widthIn(max = 320.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(message, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall)
                            TextButton(chrome.onHistoryRetry, Modifier.testTag("chart-history-retry")) { Text("重试") }
                        }
                    }
                }
                if (if (showPricePane) legendShown || configuredIndicators.isNotEmpty() else !compact && !chrome.sharedToolbar) {
                    Column(Modifier.align(Alignment.TopStart)
                        .padding(start = if (phonePane) 8.dp else if (smallPane) 4.dp else if (phoneCloud != null && axis.left) 48.dp else 8.dp,
                            top = if (landscapePlot != null) 0.dp else 6.dp, end = if (smallPane) 4.dp else if (phoneCloud != null && axis.left) 48.dp else 92.dp)
                        .onPlaced { legendArea = Rect(it.positionInParent(), it.size.toSize()) },
                        verticalArrangement = Arrangement.spacedBy(if (smallPane) 2.dp else 6.dp)) {
                        if (!showPricePane) {
                            toolbar(Modifier)
                        } else if (landscapePlot != null) {
                            LandscapeLegend(instrument, instruments, onSymbol, timeframe, intervals, onTimeframe, landscapePlot.interactive,
                                livePrice.takeIf { size.width > with(density) { 300.dp.toPx() } },
                                landscapePlot.toggleFocus.takeIf { size.width > with(density) { 195.dp.toPx() } })
                        } else if (legendShown && smallPane) {
                            Text("${instrument.symbol} · ${rangeTicks?.let { "${it}R" } ?: timeframe.label}",
                                style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else if (legendShown) {
                            if (!compact && !chrome.sharedToolbar) toolbar(Modifier)
                            val legendQuote = quote ?: chrome.statusQuote
                            ChartLegend(instrument, timeframe, bar, previous, legendQuote, connected, collapsed,
                                { collapsed = !collapsed; chrome.onLegendCollapsed(collapsed) }, onSide, readout, compact = compact, marketState = marketState,
                                keysHint = actions.tradingKeys?.let {
                                    tradingKeysHint(it, chartFocused, instrument, actions.entryLots, actions.instantOrders, actions.stopRequiredForSizing, actions.attachedProtection)
                                } ?: actions.shortcuts?.takeIf { it.bindings.isNotEmpty() }?.let {
                                    if (!chartFocused) "点击图表启用自定义快捷键"
                                    else "自定义快捷键 · ${it.bindings.size} · " + when {
                                        actions.stopRequiredForSizing -> "按风险计算数量"
                                        actions.instantOrders -> "跳过交易确认"
                                        else -> "按键后确认"
                                    }
                                }, keysLive = chartFocused, zoneId = chrome.chartTimeZone.zoneId,
                                calendarContext = if (remote && chrome.replayAxisSession == null && nowMs != null)
                                    com.unitrading.ui.CalendarContext(nowMs, chrome.marketDataSource?.descriptor?.environment ?: environment,
                                        chrome.sessionCalendar) else null,
                                rangeTicks = rangeTicks)
                        }
                        if (showPricePane) {
                            val listHeight = with(density) { (size.height * .36f).toDp() }
                                .coerceIn(42.dp, if (smallPane) 80.dp else 220.dp)
                            ChartIndicatorControls(configuredIndicators, computedIndicators, range.first + readoutIndex,
                                instrument, chrome, compact || chrome.tabletCompactAxis, timeframe, indicatorListCollapsed, listHeight,
                                onToggle = toggleIndicatorList, onLayer = moveIndicator, onPinePerformance = openPerformance)
                        }
                    }
                }
                val navigationBottom = 38.dp + if (showPricePane) with(density) { (bottom - plotBottom).toDp() } else 0.dp
                if (chrome.showNavigation && !smallPane) ChartNavigation(
                    // The buttons use the same newest-bar anchor as the mouse wheel, so
                    // zooming out fills the chart instead of creating empty future space.
                    onZoomIn = { navigateTo(viewport.zoomAt(-2.5f, .5f, candles.size, maxVisibleCandleCount(plotWidth))) },
                    onZoomOut = { navigateTo(viewport.zoomAt(2.5f, .5f, candles.size, maxVisibleCandleCount(plotWidth))) },
                    onEarlier = { navigateTo(viewport.copy(offset = viewport.offset + viewport.count / 2).bounded(candles.size)) },
                    onLater = { navigateTo(viewport.copy(offset = viewport.offset - viewport.count / 2).bounded(candles.size)) },
                    onReset = ::resetView,
                    locked = locked.takeIf { chrome.onLocked != null && !compact },
                    onLocked = { chrome.onLocked?.invoke(!locked) },
                    // On phones the small control sits bottom-left, away from the newest bars at the right edge.
                    modifier = if (compact || chrome.tabletCompactAxis) Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = navigationBottom)
                        else Modifier.align(Alignment.BottomCenter).padding(bottom = navigationBottom),
                    compact = compact,
                    resetOnly = chrome.tabletCompactAxis,
                )
                paneLayout.takeUnless { focusedPane != null || chrome.drawings?.lockIndicators == true }.orEmpty().forEachIndexed { index, pane ->
                    if (folded(pane.id)) return@forEachIndexed
                    key(pane.id) {
                        val chartHeight = bottom - top
                        val minimum = minimumPaneFraction(paneLayout.size, chartHeight, minimumPaneHeight)
                        val maximum = (MAX_PANE_AREA_FRACTION - normalSplit.filter { it.id != pane.id }.sumOf { (it.height / chartHeight).toDouble() }.toFloat()).coerceAtLeast(minimum)
                        IndicatorPaneResizeHandle(pane.id, panes[index].title, pane.height / chartHeight,
                            minimum, maximum, chartHeight,
                            onChange = { fraction ->
                                pointAt(null, null)
                                paneFractions = resizeIndicatorPane(normalSplit, pane.id, fraction, chartHeight, paneFractions, minimumPaneHeight)
                            },
                            onFinish = { onIndicatorPaneFractions(paneFractions) },
                            onReset = {
                                paneFractions = resizeIndicatorPane(normalSplit, pane.id, minOf(.2f, .5f / panes.size), chartHeight, paneFractions, minimumPaneHeight)
                                onIndicatorPaneFractions(paneFractions)
                            },
                            modifier = Modifier.offset(x = with(density) { left.toDp() }, y = with(density) { pane.top.toDp() } - 6.dp)
                                .width(with(density) { plotWidth.toDp() }),
                        )
                    }
                }
                if (canManageStudies) paneLayout.forEachIndexed { number, bounds ->
                    key("study", bounds.id) {
                        val pane = panes[number]
                        val id = bounds.id
                        val minimized = folded(id)
                        val tag = "chart-study-$id"
                        val title = if (chinese) pane.title else englishLabel(pane.title)
                        val solo = focusedPane is ChartPaneTarget.Indicator
                        val shape = with(density) {
                            Modifier.offset(y = bounds.top.toDp()).fillMaxWidth()
                                .height(bounds.height.toDp()).clipToBounds()
                        }
                        Box(shape) {
                            if (minimized) FoldedStudy(title, tag)
                            StudyButtons(title, tag, minimized, solo, Modifier.align(Alignment.TopEnd),
                                enabled = chrome.drawings?.lockIndicators != true,
                                fold = {
                                    if (solo) maximizePane(null)
                                    if (minimized) foldedIds.remove(id) else foldedIds[id] = true
                                    onStudyFolds(foldedIds.keys.toSet())
                                    pointAt(null, null)
                                },
                                maximize = {
                                    if (solo) maximizePane(null) else maximizePane(ChartPaneTarget.Indicator(id))
                                },
                                remove = chrome.onIndicatorChanges?.let { change -> {
                                    if (solo) maximizePane(null)
                                    foldedIds.remove(id)
                                    onStudyFolds(foldedIds.keys.toSet())
                                    change((chrome.allIndicators ?: indicators).filterNot { it.id == id })
                                } })
                        }
                    }
                }
                drawingLayer?.let { DrawingChartOverlays(it, instrument, compact && !chrome.tabletCompactAxis, chrome.showDrawingFavorites,
                    onObjects = { showObjectTree = true }, onPositionOrder = chrome.onDrawingPositionOrder, onAlert = chrome.onDrawingAlert,
                    phone = chrome.phoneContextMenu,
                    showToolbarToggle = if (chrome.tabletCompactAxis || phonePane) chrome.showDrawingToolbarToggle else compact) }
                drawingLayer?.let { layer ->
                    layer.controller.inlineText?.let { edit ->
                        layer.ctx?.let { ctx -> InlineDrawingText(layer, ctx, edit) }
                    }
                }
                if (showObjectTree && chrome.drawings != null) ChartObjectsDialog(instrument, chrome.drawings, chrome.allIndicators ?: indicators,
                    objectLayers, chrome.onIndicatorChanges, { showObjectTree = false }, phone = chrome.phoneContextMenu,
                    pineLibraries = chrome.pineLibraries)
                if (showTemplates && chrome.templates != null && chrome.onApplyTemplate != null) ChartTemplatesDialog(chrome.templates,
                    chrome.allIndicators ?: indicators, axis, { template ->
                        chrome.onApplyTemplate.invoke(template)
                        if (template.axis.fitAllBars) { manualScale = null; ratio[0] = Double.NaN }
                    }, { showTemplates = false }, phone = chrome.phoneContextMenu, transfer = chrome.templateTransfer)
                if (showMargins && chrome.onMargins != null)
                    com.unitrading.ui.ChartMarginsDialog(margins, { showMargins = false }, chrome.onMargins)
                if (showChartSettings) ChartSettingsDialog(axis, showHistory, chrome.onPriceAxis,
                    { visible -> setHistory(visible) },
                    { tradeFitRevision++; chrome.onPriceAxis(axis.copy(fitAllBars = true)); manualScale = null; ratio[0] = Double.NaN }, onIndicators,
                    { showChartSettings = false })
            }
            selectedPosition?.protectionNote?.takeIf { showPricePane }?.let { note ->
                Text(note, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = colors.Muted)
            }
            selectedTrade?.takeIf { showPricePane && showHistory }?.let { trade ->
                Text("选中历史  #${trade.id} · ${if (trade.directionKnown) trade.side.label() else "买卖配对"} ${instrument.formatQuantity(trade.lotsHundredths)} ${instrument.quantityUnit} · ${trade.netPnlMicros?.let { money(it, true) } ?: "毛 " + (trade.grossPnlMicros?.let { money(it, true) } ?: "—") + "（费用未知）"} USD · ${trade.reason}", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
            }
            selectedExecution?.takeIf { showPricePane && showHistory }?.let { fill ->
                Text("选中成交 #${fill.id} · ${chartDateTime(fill.timeMs, zoneId = chrome.chartTimeZone.zoneId)} ${chrome.chartTimeZoneLabel ?: chrome.chartTimeZone.label} · ${fill.side.label()} ${instrument.formatQuantity(fill.lotsHundredths)} ${instrument.quantityUnit} · ${instrument.formatPrice(fill.price)}",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("selected-execution"), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/**
 * Only the chart determines the size of the box. Notices never move its axes.
 * Keep this non-inline so both slots compile separately from TradingChart.
 */
@Composable
private fun ChartWithNotices(
    modifier: Modifier, smallPane: Boolean, notices: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier, propagateMinConstraints = true) {
        Column(content = content)
        Column(Modifier.matchParentSize().padding(horizontal = 8.dp).padding(bottom = if (smallPane) 30.dp else 84.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom), content = notices)
    }
}

/**
 * How [TradingChart] arranges its controls. [legendCollapsed] folds the symbol legend, and
 * [onLegendCollapsed] receives each toggle so the screen can remember it. [compact] (phones) pins one toolbar row above
 * the plot, closed by [toolbarEnd], instead of the floating toolbar, and the legend stays hidden while [ordering] (the
 * order panel is open). Grouped in one parameter because at 32 parameters D8 emitted a TradingChart that ART's verifier
 * rejected (VerifyError on Android); [ChartOrderActions] groups the order-line callbacks for the same reason.
 */
@androidx.compose.runtime.Stable
class ChartLayerState(initialHistory: Boolean = false) {
    var showPositions by mutableStateOf(true)
    var showOrders by mutableStateOf(true)
    var showHistory by mutableStateOf(initialHistory)
    var showData by mutableStateOf(false)

    internal fun positionsVisible(drawings: ChartDrawings?) = showPositions && drawings?.hideTrading != true
    internal fun ordersVisible(drawings: ChartDrawings?) = showOrders && drawings?.hideTrading != true

    internal fun toggles(drawings: ChartDrawings?): List<ChartToggle> {
        // Re-enabling just one line in the layer menu leaves the other line hidden.
        fun revealTrading() {
            if (drawings?.hideTrading == true) {
                showPositions = false
                showOrders = false
                drawings.hideTrading = false
            }
        }
        return listOf(
            ChartToggle("仓位", positionsVisible(drawings)) { revealTrading(); showPositions = !showPositions },
            ChartToggle("挂单", ordersVisible(drawings)) { revealTrading(); showOrders = !showOrders },
            ChartToggle("数据表", showData) { showData = !showData },
        )
    }
}

class ChartChrome(
    val compact: Boolean = false,
    val legendCollapsed: Boolean = false,
    val onLegendCollapsed: (Boolean) -> Unit = {},
    val ordering: Boolean = false,
    val toolbarEnd: @Composable () -> Unit = {},
    /** The left toolbar's drawings for this chart; null leaves the chart without them. */
    val drawings: ChartDrawings? = null,
    /** A split workspace shows one shared favorite bar on the currently selected chart. */
    val showDrawingFavorites: Boolean = true,
    /** Where the chart keeps how it showed each series, so it opens again as it was left; null starts every series afresh. */
    val views: ChartViewMemory? = null,
    /** Locked, the mouse wheel moves the chart through time instead of zooming it. */
    val locked: Boolean = false,
    /** Receives the lock button's choice; null leaves the button out (phones, which have no wheel). */
    val onLocked: ((Boolean) -> Unit)? = null,
    val showHistory: Boolean? = null,
    val onShowHistory: (Boolean) -> Unit = {},
    val priceAxis: PriceAxisSettings = PriceAxisSettings(),
    val onPriceAxis: (PriceAxisSettings) -> Unit = {},
    val margins: ChartMargins? = null,
    val onMargins: (suspend (ChartMargins, Boolean) -> Boolean)? = null,
    val lockedCrosshairTime: Long? = null,
    val onLockedCrosshairTime: ((Long?) -> Unit)? = null,
    val templates: com.unitrading.app.ChartTemplateController? = null,
    val templateTransfer: com.unitrading.app.ChartTransfer? = null,
    val onApplyTemplate: ((com.unitrading.app.ChartTemplate) -> Unit)? = null,
    val onIndicatorChanges: ((List<IndicatorConfig>) -> Unit)? = null,
    val allIndicators: List<IndicatorConfig>? = null,
    val indicatorListCollapsed: Boolean? = null,
    val onIndicatorListCollapsed: ((Boolean) -> Unit)? = null,
    val onIndicatorVisibility: ((String) -> Unit)? = null,
    val onEditIndicator: ((String, String) -> Unit)? = null,
    val onIndicatorAlert: ((IndicatorConfig, List<Pair<String, String>>) -> Unit)? = null,
    val pineInputAnchorTitle: String? = null,
    val onPineInputAnchor: ((Long, Double) -> Unit)? = null,
    val onCancelPineInputAnchor: (() -> Unit)? = null,
    val onDeleteIndicator: ((String) -> Unit)? = null,
    val onOpenOrderAt: ((Long) -> Unit)? = null,
    val onDrawingPositionOrder: ((com.unitrading.chart.drawing.Drawing) -> Unit)? = null,
    /** A phone uses a smaller plot menu for touch and mouse input alike. */
    val phoneContextMenu: Boolean = false,
    /** Compact menu sizing without changing the set of tablet or desktop actions. */
    val compactContextMenu: Boolean = false,
    /** Display-only quote for an unconfirmed continuous route; never used for placing orders. */
    val statusQuote: Quote? = null,
    val sessionCalendar: com.unitrading.broker.MarketSessionCalendar? = null,
    val sharedToolbar: Boolean = false,
    val phoneLayout: (@Composable () -> Unit)? = null,
    val layerState: ChartLayerState? = null,
    val chartStyle: ChartStyle = ChartStyle.CANDLES,
    val onChartStyle: ((ChartStyle) -> Unit)? = null,
    val rangeBars: List<RangeCandle>? = null,
    val rangeSeries: RangeSeries? = null,
    /** Tablets can use the desktop axis placement while retaining touch input. */
    val desktopAxisStyle: Boolean? = null,
    val tabletCompactAxis: Boolean = false,
    /** Show the phone-style drawing toolbar toggle on a tablet chart. */
    val showDrawingToolbarToggle: Boolean = true,
    val showNavigation: Boolean = true,
    val showWatermark: Boolean = false,
    val sessionNotice: String? = null,
    val historyNotice: String? = null,
    val onHistoryRetry: (() -> Unit)? = null,
    val regularSession: Boolean = false,
    val chartTimeZone: com.unitrading.app.ChartTimeZone = com.unitrading.app.ChartTimeZone.SHANGHAI,
    val chartTimeZoneLabel: String? = null,
    val onOpenSettings: (() -> Unit)? = null,
    val objectLayers: ChartObjectLayers? = null,
    /** Identifies the replay start and session whose automatically following price axis should stay stable. */
    val replayAxisSession: String? = null,
    val onReplayKey: ((KeyEvent) -> Boolean)? = null,
    val onReplayBlur: (() -> Unit)? = null,
    /** Root coordinates, sampled during drawing so dragging the controls does not recompose every pane. */
    val replayControlsBounds: State<Rect?>? = null,
    /** Replay has its own clock even when there is no quote for this chart. */
    val pineReplayTime: Long? = null,
    /** Higher-timeframe inputs are supplied by the current market or replay, never by the order account. */
    val pineSecurityFeeds: Map<Timeframe, List<Candle>> = emptyMap(),
    val onPineSecurityRequests: ((Set<Timeframe>) -> Unit)? = null,
    val pineElectronicSession: Boolean = false,
    val pineReplayPartialFrames: Set<Timeframe> = emptySet(),
    val pineUnavailableFrames: Map<Timeframe, String> = emptyMap(),
    val pineCrossInstruments: List<Instrument> = emptyList(),
    val pineCrossFeeds: Map<Pair<String, Timeframe>, List<Candle>> = emptyMap(),
    val pineCrossUnavailable: Map<Pair<String, Timeframe>, String> = emptyMap(),
    val onPineCrossRequests: ((Set<Pair<String, Timeframe>>) -> Unit)? = null,
    val pineWarmup: List<Candle> = emptyList(),
    val onPineWarmupRequest: ((Int) -> Unit)? = null,
    val pineFootprintTape: OrderFlowSnapshot? = null,
    val onPineFootprintRequest: ((Boolean) -> Unit)? = null,
    /** The live chart requests the next page when the user pans near the oldest loaded candle. */
    val onNeedEarlierHistory: ((Long) -> Unit)? = null,
    val onEarlierHistoryDrag: ((Long) -> Unit)? = null,
    val onEarlierHistoryWheel: ((Long) -> Unit)? = null,
    val tradingDayDivider: TradingDayDividerSettings = TradingDayDividerSettings(),
    val synchronization: ChartPaneSynchronization? = null,
    val pineLibraries: Map<String, String> = emptyMap(),
    val pineReplayCrossPartialFrames: Set<Pair<String, Timeframe>> = emptySet(),
    /** Order accounts can change while the chart uses the same market feed. */
    val marketDataSource: BrokerPlugin? = null,
    val pineHistoryRevision: Long = 0,
    /** Additional charts keep their viewport separate, even for the same instrument and interval. */
    val chartViewId: String? = null,
    val onAlerts: (() -> Unit)? = null,
    val alertLevels: List<ChartAlertLevel> = emptyList(),
    val alertActions: ChartAlertActions? = null,
    val onEditAlert: (String) -> Unit = {},
    val onPriceAlert: ((Long) -> Unit)? = null,
    val onDrawingAlert: ((com.unitrading.chart.drawing.Drawing) -> Unit)? = null,
    /** Only custom RTH panes use the replay's clock zone instead of the exchange calendar. */
    val replaySession: ReplaySession? = null,
    /** Transient price scale owned by this open chart, independent of the persisted series history. */
    val tabAxis: ChartTabAxis? = null,
)

/** `2026-11-10 09:30` in UTC, or `2026-11-10 09:30:05` with [seconds]. */
fun dateTime(timeMs: Long, seconds: Boolean = false): String =
    Instant.fromEpochMilliseconds(timeMs).toString().take(if (seconds) 19 else 16).replace('T', ' ')


/** Format an absolute instant as Beijing local time; stored timestamps remain UTC instants. */
fun beijingDateTime(timeMs: Long, seconds: Boolean = false): String = chartDateTime(timeMs, seconds)

fun chartDateTime(timeMs: Long, seconds: Boolean = false, zoneId: String = "Asia/Shanghai"): String {
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(TimeZone.of(zoneId))
    return "${local.date} ${local.chartClock(seconds)}"
}

private fun LocalDateTime.chartClock(seconds: Boolean): String {
    fun two(value: Int) = value.toString().padStart(2, '0')
    return "${two(hour)}:${two(minute)}" + if (seconds) ":${two(second)}" else ""
}

/** Daily-or-longer broker bars carry a trading date rather than an intraday instant. */
fun chartBarDateTime(timeMs: Long, timeframe: Timeframe, zoneId: String = "Asia/Shanghai"): String = when {
    timeframe.seconds >= Timeframe.DAY -> dateTime(timeMs).take(10)
    else -> chartDateTime(timeMs, seconds = timeframe.isSeconds, zoneId = zoneId)
}

/** Parse a chart drawing coordinate typed as Beijing local time into the underlying UTC instant. */
fun parseBeijingChartTime(text: String): Long? = parseChartTime(text, "Asia/Shanghai")

fun parseChartTime(text: String, zoneId: String): Long? = runCatching {
    val value = text.trim()
    require(value.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")))
    val local = LocalDateTime.parse(value.replace(' ', 'T') + ":00")
    val zone = TimeZone.of(zoneId)
    val instant = local.toInstant(zone)
    require(instant.toLocalDateTime(zone) == local)
    val ms = instant.toEpochMilliseconds()
    require(listOf(-7_200_000L, -3_600_000L, -1_800_000L, 1_800_000L, 3_600_000L, 7_200_000L).none { Instant.fromEpochMilliseconds(ms + it).toLocalDateTime(zone) == local })
    ms
}.getOrNull()

/** Move the time label only if the floating replay controls would obscure it. */
internal fun crosshairLabelTop(label: Rect, controls: Rect?, gap: Float): Float =
    if (controls != null && controls.overlaps(label)) (controls.top - gap - label.height).coerceAtLeast(0f)
    else label.top

/** The crosshair and replay clock share a localized weekday. A daily bar is stamped with its trading date in UTC. */
fun crosshairTimeLabel(timeMs: Long, timeframe: Timeframe, zoneId: String = "Asia/Shanghai",
    language: UiLanguage = UiLanguage.CHINESE, rangeBar: Boolean = false): String {
    val daily = !rangeBar && timeframe.seconds >= Timeframe.DAY
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(if (daily) TimeZone.UTC else TimeZone.of(zoneId))
    val weekday = language.render("周" + "一二三四五六日"[local.dayOfWeek.ordinal])
    val date = "${local.date} $weekday"
    if (daily) return date
    val millis = local.nanosecond / 1_000_000
    val fraction = if (rangeBar && millis != 0) "." + millis.toString().padStart(3, '0') else ""
    return "$date ${local.chartClock(rangeBar || timeframe.isSeconds)}$fraction"
}




// The pending preview uses exactly the same renderer. It has no interaction or indicator inputs.
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.paintBars(
    visible: List<Candle>, displayVisible: List<Candle>, first: Int, style: ChartStyle,
    colors: com.unitrading.ui.TradingPalette, scale: PriceScale, plotBottom: Float, step: Float,
    candleWidth: CandleWidths, barX: (Double) -> Float, tintAt: (Int) -> Color?,
) {
    val largestVolume = visible.mapNotNull { it.volume?.takeIf { amount -> amount > 0 } }.maxOrNull()
    val baseline = visible.firstOrNull()?.open
    displayVisible.forEachIndexed { index, candle ->
        val barIndex = first + index
        val center = barX(barIndex.toDouble())
        val tint = tintAt(barIndex)
        val volume = candle.volume
        val width = if (style == ChartStyle.VOLUME_CANDLES && largestVolume != null && volume != null) {
            candleWidth.body * (.2f + .8f * (volume.toDouble() / largestVolume).coerceIn(0.0, 1.0).toFloat())
        } else candleWidth.body
        val rising = candle.close >= candle.open
        val color = tint ?: if (rising) colors.UpBody else colors.DownBody
        val border = tint ?: if (rising) colors.UpBorder else colors.DownBorder
        val wick = tint ?: if (rising) colors.UpWick else colors.DownWick
        val y = minOf(scale.y(candle.open), scale.y(candle.close))
        val height = maxOf(abs(scale.y(candle.open) - scale.y(candle.close)), 1.6f)
        when (style) {
            ChartStyle.CANDLES, ChartStyle.HOLLOW, ChartStyle.VOLUME_CANDLES, ChartStyle.HEIKIN_ASHI -> {
                val hollow = style == ChartStyle.HOLLOW && rising && step >= 2f
                // Very dense bars or a fractional volume body need the original coverage.
                if (step >= 4f && width >= 1f) {
                    drawAlignedCandle(center, step, width, minOf(candleWidth.wick, width), y,
                        maxOf(scale.y(candle.open), scale.y(candle.close)), scale.y(candle.high),
                        scale.y(candle.low), color, border, wick, hollow)
                    return@forEachIndexed
                }
                drawLine(wick, Offset(center, scale.y(candle.high)), Offset(center, scale.y(candle.low)), candleWidth.wick)
                if (!hollow) drawRect(if (step < 2f) border else color, Offset(center - width / 2, y), Size(width, height))
                if (step >= 2f) drawRect(border, Offset(center - width / 2, y), Size(width, height),
                    style = Stroke(width = minOf(density, width, (step - width) * .5f)))
            }
            ChartStyle.BARS -> {
                drawPixelRule(wick, Offset(center, scale.y(candle.high)), Offset(center, scale.y(candle.low)), candleWidth.wick)
                drawPixelRule(border, Offset(center - width / 2, scale.y(candle.open)), Offset(center, scale.y(candle.open)), candleWidth.wick)
                drawPixelRule(border, Offset(center, scale.y(candle.close)), Offset(center + width / 2, scale.y(candle.close)), candleWidth.wick)
            }
            ChartStyle.HIGH_LOW -> drawPixelRule(wick, Offset(center, scale.y(candle.high)), Offset(center, scale.y(candle.low)), maxOf(candleWidth.wick, width * .35f))
            ChartStyle.COLUMNS -> {
                val closeY = scale.y(candle.close)
                drawRect(color, Offset(center - width / 2, closeY), Size(width, (plotBottom - closeY).coerceAtLeast(1f)))
            }
            else -> {
                val previous = visible.getOrNull(index - 1)
                if (previous != null) {
                    val previousX = barX((barIndex - 1).toDouble())
                    val previousY = scale.y(previous.close)
                    val closeY = scale.y(candle.close)
                    val lineColor = if (candle.close >= if (style == ChartStyle.BASELINE) (baseline ?: previous.close) else previous.close)
                        colors.UpBorder else colors.DownBorder
                    if (style == ChartStyle.STEP) {
                        drawPixelRule(lineColor, Offset(previousX, previousY), Offset(center, previousY), 1.5f)
                        drawPixelRule(lineColor, Offset(center, previousY), Offset(center, closeY), 1.5f)
                    } else {
                        if (style == ChartStyle.AREA || style == ChartStyle.BASELINE) {
                            val floor = if (style == ChartStyle.BASELINE && baseline != null) scale.y(baseline) else plotBottom
                            val area = Path().apply { moveTo(previousX, previousY); lineTo(center, closeY); lineTo(center, floor); lineTo(previousX, floor); close() }
                            drawPath(area, lineColor.copy(alpha = .14f))
                        }
                        if (style == ChartStyle.HLC_AREA) {
                            val area = Path().apply { moveTo(previousX, scale.y(previous.high)); lineTo(center, scale.y(candle.high)); lineTo(center, scale.y(candle.low)); lineTo(previousX, scale.y(previous.low)); close() }
                            drawPath(area, lineColor.copy(alpha = .14f))
                            drawLine(lineColor.copy(alpha = .65f), Offset(previousX, scale.y(previous.high)), Offset(center, scale.y(candle.high)), 1f)
                            drawLine(lineColor.copy(alpha = .65f), Offset(previousX, scale.y(previous.low)), Offset(center, scale.y(candle.low)), 1f)
                        }
                        drawLine(lineColor, Offset(previousX, previousY), Offset(center, closeY), 1.5f)
                    }
                }
                if (style == ChartStyle.MARKED_LINE) drawCircle(border, 2.5f, Offset(center, scale.y(candle.close)))
            }
        }
    }
}

@Composable
internal fun ChartDraftQuantityMenu(
    bounds: Rect, instrument: Instrument, actions: ChartOrderActions, accountKey: Any?, quantityMenu: Boolean,
    dismiss: () -> Unit,
) {
    val colors = TradingColors
    val density = LocalDensity.current
    Box(Modifier.offset(x = with(density) { bounds.left.toDp() }, y = with(density) { bounds.bottom.toDp() })) {
        DropdownMenu(expanded = quantityMenu, onDismissRequest = { dismiss() },
            shape = RoundedCornerShape(12.dp), containerColor = colors.Surface,
            border = BorderStroke(1.dp, colors.Border), shadowElevation = if (workspaceDialogs) 8.dp else 6.dp) {
            var value by remember(accountKey, instrument.symbol, quantityMenu) { mutableStateOf(actions.draftQuantity) }
            fun valid(text: String): Boolean {
                val n = instrument.parseQuantity(text) ?: return false
                return n > 0 && n in instrument.minLotsHundredths..instrument.maxLotsHundredths && instrument.lotStepHundredths > 0 && n % instrument.lotStepHundredths == 0L
            }
            fun update(text: String) { value = text; if (valid(text)) actions.onDraftQuantity(text) }
            fun step(up: Boolean) {
                val current = instrument.parseQuantity(value)?.takeIf { valid(value) } ?: instrument.minLotsHundredths
                val next = if (up) (current + instrument.lotStepHundredths).coerceAtMost(instrument.maxLotsHundredths)
                    else (current - instrument.lotStepHundredths).coerceAtLeast(instrument.minLotsHundredths)
                update(instrument.formatQuantity(next))
            }
            val stepQuantity by rememberUpdatedState<(Boolean) -> Unit>(::step)
            Column(Modifier.width(232.dp).padding(horizontal = 12.dp).pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type != PointerEventType.Scroll) continue
                        val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                        if (delta != 0f) { stepQuantity(delta < 0f); event.changes.forEach { it.consume() } }
                    }
                }
            }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                DraftQuantityEditor(
                    value = value, unit = instrument.quantityUnit, integer = instrument.quantityDecimals == 0,
                    invalid = !valid(value), onStep = ::step, onClose = { dismiss() },
                    onValueChange = { text ->
                        val allowed = text.length <= 12 && text.all { it in '0'..'9' || (instrument.quantityDecimals > 0 && it == '.') }
                        if (allowed) update(text)
                    },
                )
            }
        }
    }
}

@Composable
private fun DraftQuantityEditor(
    value: String, unit: String, integer: Boolean, invalid: Boolean,
    onStep: (Boolean) -> Unit, onClose: () -> Unit, onValueChange: (String) -> Unit,
) {
    val colors = TradingColors
    val shape = RoundedCornerShape(8.dp)
    val language = LocalLanguage.current
    val label = language.render("数量（$unit）")
    val message = if (invalid) language.render("请输入大于零且符合合约步长的数量") else null
    var focused by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("下单手数", color = colors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(4.dp))
        Text("（$unit）", Modifier.weight(1f), color = colors.Muted, style = MaterialTheme.typography.bodySmall)
        IconButton(onClose, Modifier.size(32.dp)) {
            Icon(AppIcons.Close, "关闭数量编辑", Modifier.size(17.dp), tint = colors.Muted)
        }
    }
    @Composable fun stepButton(up: Boolean) {
        FilledIconButton(
            onClick = { onStep(up) },
            modifier = Modifier.size(44.dp).testTag(if (up) "chart-quantity-up" else "chart-quantity-down"),
            shape = shape, colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.Raised, contentColor = colors.Accent),
        ) {
            Icon(if (up) AppIcons.Add else AppIcons.Remove, if (up) "增加数量" else "减少数量", Modifier.size(22.dp))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        stepButton(false)
        val outline = when {
            invalid -> colors.Loss
            focused -> colors.Accent
            else -> colors.Border
        }
        BasicTextField(
            value, onValueChange, Modifier.weight(1f).heightIn(min = 44.dp).testTag("chart-draft-quantity")
                .semantics {
                    contentDescription = label
                    if (message != null) fieldError(message)
                }
                .onFocusChanged { focused = it.isFocused }
                .border(if (focused) 2.dp else 1.dp, outline, shape),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal),
            textStyle = MaterialTheme.typography.titleMedium.copy(
                color = colors.Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            ),
            cursorBrush = SolidColor(colors.Accent),
            decorationBox = { input ->
                Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp), contentAlignment = Alignment.Center) { input() }
            },
        )
        stepButton(true)
    }
    if (message != null) Text(message, color = colors.Loss, style = MaterialTheme.typography.labelSmall)
}
