package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.UiLanguage
import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.drawing.*
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

/** The normal chart's tools and callbacks, scoped to the currently displayed account and contract. */
internal class FlowChartActions(
    val accountKey: String, val symbol: String?, val tablet: Boolean, val tools: Boolean,
    val drawings: ChartDrawings, val layers: ChartObjectLayers, val indicators: IndicatorController,
    val quote: Quote?, val kinds: Set<OrderKind>, val quantity: Long?, val risk: Boolean, val attached: String?,
    val selected: Position?, val breakEven: (Position) -> Long?, val moveStop: (Position, Long) -> Unit,
    val prepare: (Side?, OrderKind, Long?) -> Unit, val settings: () -> Unit,
    val alert: (Long?, Drawing?) -> Unit, val drawingOrder: (Drawing) -> Unit,
    val alerts: List<ChartAlertLevel>,
    val legend: ChartChrome, val pickSide: ((Side) -> Unit)?,
)
internal val LocalFlowChart = compositionLocalOf<FlowChartActions?> { null }
internal data class FlowWatermark(val visible: Boolean = true, val phone: Boolean = false)
internal val LocalFlowWatermark = compositionLocalOf { FlowWatermark() }

@Composable
internal fun FlowDrawingTools(actions: FlowChartActions, modifier: Modifier = Modifier) {
    val stack by actions.indicators.settings.collectAsState()
    val scope = rememberCoroutineScope()
    DrawingToolbar(actions.drawings, stack.indicators.size, {
        scope.launch { actions.indicators.apply(IndicatorSettings()) }
    }, modifier.testTag("flow-drawing-toolbar"))
}

/** Convert the padded/fractional order-flow axis into the native viewport. This mapping
 * preserves empty slots, including after the visible range has panned beyond either edge. */
internal fun FlowAxis.chartViewport(total: Int, start: Int): ChartViewport {
    val width = 1.0 / step
    return ChartViewport(width, total - width - start + left * width)
}

private class FlowMenuState {
    var plot by mutableStateOf<PlotMenu?>(null)
    var line by mutableStateOf<LineMenu?>(null)
    var objects by mutableStateOf(false)
    var table by mutableStateOf(false)
}

/** The native drawing handler gets first refusal. Right-clicks must not also select bubbles,
 * and a long press that became a drag or a two-finger gesture must not open a trade menu. */
@Composable
private fun Modifier.flowMenuInput(key: Any, open: (Offset, Boolean) -> Boolean): Modifier {
    val show by rememberUpdatedState(open)
    return pointerInput(key) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press || event.changes.any { it.isConsumed }) continue
                val down = event.changes.firstOrNull() ?: continue
                if (event.buttons.isSecondaryPressed) {
                    if (show(down.position, false)) event.changes.forEach { it.consume() }
                    continue
                }
                if (down.type != PointerType.Touch || event.changes.count { it.pressed } != 1) continue
                val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val next = awaitPointerEvent(PointerEventPass.Initial)
                        val finger = next.changes.singleOrNull { it.pressed } ?: break
                        if (next.changes.any { it.isConsumed } || finger.id != down.id ||
                            (finger.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    }
                    true
                }
                if (released != null || !show(down.position, true)) continue
                do {
                    val next = awaitPointerEvent(PointerEventPass.Initial)
                    next.changes.forEach { it.consume() }
                } while (next.changes.any { it.pressed })
            }
        }
    }
}

@Composable
internal fun FlowPriceSurface(
    data: FlowView, spec: Instrument, range: FlowRange, window: FlowWindow?, axis: FlowAxis?,
    left: Dp = 0.dp, right: Dp = 0.dp, top: Dp = 0.dp, bottom: Dp = 0.dp,
    modifier: Modifier = Modifier.fillMaxSize(), reset: () -> Unit, content: @Composable BoxScope.() -> Unit,
) {
    val chart = LocalFlowChart.current
    // Only time-based price panes have an interval. Keep this independent of trading access
    // and behind the plot content, so the watermark never claims a gesture or covers a label.
    val watermark = LocalFlowWatermark.current
    val background = if (axis != null && watermark.visible) {
        val ticker = LocalFlowTicker.current ?: spec.symbol
        val text = LocalLanguage.current.render(chartWatermarkText(ticker, data.query.period, null, false))
        val colors = TradingColors
        val measure = rememberTextMeasurer(cacheSize = 2)
        modifier.drawBehind {
            val plot = Rect(left.toPx(), top.toPx(), size.width - right.toPx(), size.height - bottom.toPx())
            if (plot.width > 1f && plot.height > 1f) clipRect(plot.left, plot.top, plot.right, plot.bottom) {
                drawChartWatermark(text, plot, watermark.phone, colors, measure)
            }
        }
    } else modifier
    val surface = if (axis != null && window != null && LocalFlowAxisSettings.current.showExtremes) {
        val colors = TradingColors
        val measure = rememberTextMeasurer(cacheSize = 8)
        val chinese = LocalLanguage.current == UiLanguage.CHINESE
        background.drawWithContent {
            drawContent()
            val plot = Rect(left.toPx(), top.toPx(), size.width - right.toPx(), size.height - bottom.toPx())
            if (plot.width > 1f && plot.height > 1f) clipRect(plot.left, plot.top, plot.right, plot.bottom) {
                drawVisibleExtremes(data.candles, window.start until window.end, plot,
                    PriceScale(range.low, range.high, plot.top, plot.bottom), spec, colors, measure, chinese) { i ->
                    plot.left + axis.x(i - window.start) * plot.width
                }
            }
        }
    } else background
    if (chart == null || spec.executionSymbol != chart.symbol) {
        Box(surface, content = content)
        return
    }
    val trades = LocalFlowTrades.current
    val palette = TradingColors
    val zone = LocalOrderFlowTimeZone.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 72)
    val drawings = chart.drawings
    val candles = data.candles
    val scope = rememberCoroutineScope()
    val stack by chart.indicators.settings.collectAsState()
    val ids by rememberUpdatedState(stack.indicators.map { it.id })
    val menus = remember(chart.accountKey, spec.symbol, spec.executionSymbol, data.query.period) { FlowMenuState() }
    val owner = remember { Any() }
    DisposableEffect(drawings, chart.layers, spec.symbol) {
        drawings.attachOrderHandler(owner) { id, delta ->
            scope.launch { chart.layers.moveBy(spec.symbol, drawingLayerKey(id), ids, drawings.drawings.map { it.id }, delta) }
        }
        onDispose { drawings.detachOrderHandler(owner); drawings.cancelPointerGesture() }
    }
    BoxWithConstraints(surface.clipToBounds().testTag("flow-price-surface")) {
        val plot = with(density) { Rect(left.toPx(), top.toPx(),
            constraints.maxWidth - right.toPx(), constraints.maxHeight - bottom.toPx()) }
        if (plot.width <= 1f || plot.height <= 1f) return@BoxWithConstraints
        val scale = PriceScale(range.low, range.high, plot.top, plot.bottom)
        val viewport = if (window != null && axis != null && candles.isNotEmpty())
            axis.chartViewport(candles.size, window.start) else null
        val layer = if (viewport == null) null else rememberDrawingLayer(drawings, spec.symbol, spec,
            data.query.period, candles, data.query.period.millis, viewport, scale, plot, plot.bottom, palette, zone.zoneId)
        val ranks = chart.layers.forSymbol(spec.symbol)
        fun hit(at: Offset) = if (trades.onAction == null) null else lineAt(at - plot.topLeft, trades.tags, trades.lines,
            PriceScale(range.low, range.high, 0f, plot.height), with(density) { 8.dp.toPx() })
        layer?.bindChart({ point -> hit(point) != null }, { from, to ->
            if (window != null && axis != null) {
                val a = axis.left + (from - window.start).toFloat() * axis.step
                val b = axis.left + (to - window.start + 1).toFloat() * axis.step
                if (b > a) {
                    window.zoom((1f - 2 * axis.inset) / (b - a), 0f)
                    window.move(from.toInt())
                }
            }
        }, { emptyList() })
        val input = if (layer == null) Modifier else Modifier.drawingCursor(layer).drawingInput(layer, chart.tablet).focusable()
        val displayed = trades.displayed
        val entry = displayed.firstOrNull { it.preview && (it.tone == LineTone.BUY || it.tone == LineTone.SELL) }
        if (entry != null) Canvas(Modifier.fillMaxSize().testTag("flow-draft-zones")) {
            clipRect(plot.left, plot.top, plot.right, plot.bottom) {
                drawDraftZones(scale, plot.left, plot.width, entry.price,
                    displayed.firstOrNull { it.preview && it.tone == LineTone.STOP }?.price,
                    displayed.firstOrNull { it.preview && it.tone == LineTone.TARGET }?.price, palette)
            }
        }
        Box(Modifier.fillMaxSize().then(input)
            .flowLineInput(trades, plot, range, spec.tickSize, data.frame.contract)
            .flowMenuInput(menus) { point, touch ->
            if (!plot.contains(point)) return@flowMenuInput false
            val line = hit(point)
            if (line != null) {
                val position = (line.edit as? EditableLine.Protection)?.position
                    ?: line.cells.mapNotNull { (it.action as? LineAction.ClosePosition)?.position }.firstOrNull()
                menus.line = LineMenu(point, line.cells.filter { it.action != null }, position)
            } else {
                val price = scale.price(point.y, spec.tickSize)
                if (price <= 0L) return@flowMenuInput false
                menus.plot = PlotMenu(point, price, plotOrders(price, chart.quote, chart.kinds, desktop = !touch),
                    desktop = !touch, longPress = touch, position = chart.selected)
            }
            true
        }) { content() }
        Canvas(Modifier.fillMaxSize().testTag("flow-drawing-layer")) {
            if (layer != null) {
                val frame = prepareLayerFrame(layer) { id -> ranks[drawingLayerKey(id)] ?: 0L }
                if (frame != null) {
                    frame.scenes.forEach { drawDrawingScene(it, frame, plot, measurer) }
                    drawDrawingControls(frame, plot, measurer, palette.Chart)
                    drawLayerMarks(layer, TextStyle(fontSize = 11.sp, color = palette.Muted), measurer,
                        if (left > 0.dp) 0f else plot.right, if (left > 0.dp) plot.left else size.width, plot.bottom) {
                            spec.formatPrice(it.roundToLong())
                        }
                }
            }
            if (!drawings.hideAlerts && chart.alerts.isNotEmpty()) {
                val marks = placeAlertMarks(chart.alerts, scale, plot, emptyList(), 18.dp.toPx(), 3.dp.toPx(),
                    spec::formatPrice) { 62.dp.toPx() }
                drawAlertLines(marks, plot, alertTint(palette.Chart))
            }
        }
        // Footprint uses the left price axis. The bubble chart coordinates the right
        // axis with the live contract badge inside BubblePlot.
        if (left > 0.dp && displayed.isNotEmpty()) Canvas(Modifier.padding(top = top, bottom = bottom)
            .width(left).fillMaxHeight().clipToBounds().testTag("flow-footprint-order-prices")) {
            val prices = PriceScale(range.low, range.high, 0f, size.height)
            val row = minOf(measurer.measure("0", androidx.compose.ui.text.TextStyle(fontSize = 11.sp,
                fontFeatureSettings = "tnum")).size.height + 6.dp.toPx(), size.height)
            val tags = flowAxisTags(displayed, prices, size.height, row, 2.dp.toPx(), guide = null)
            drawOrderAxisLabels(tags, prices, spec, palette, measurer, 0f, size.width - 4.dp.toPx(), row, left = true)
        }
        FlowTradeOverlay(spec, range, Modifier.fillMaxSize().padding(start = left, end = right, top = top, bottom = bottom))
        if (layer != null) {
            DrawingChartOverlays(layer, spec, compact = false, showFavorites = chart.tools, onObjects = { menus.objects = true },
                onPositionOrder = chart.drawingOrder.takeIf { chart.kinds.isNotEmpty() },
                onAlert = { chart.alert(null, it) }, showToolbarToggle = false)
            drawings.inlineText?.let { edit -> layer.ctx?.let { InlineDrawingText(layer, it, edit) } }
        }
        FlowChartMenus(chart, trades, menus, layer, data, spec, reset)
    }
}

@Suppress("DEPRECATION")
@Composable
private fun FlowChartMenus(chart: FlowChartActions, trades: FlowTradeLayer, menus: FlowMenuState, layer: DrawingLayer?,
                           data: FlowView, spec: Instrument, reset: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val stack by chart.indicators.settings.collectAsState()
    val drawings = chart.drawings
    fun move(position: Position?): (() -> Unit)? {
        if (position == null || position.stopLoss == null || !position.protectionEditable) return null
        val stop = chart.breakEven(position) ?: return null
        if (stop == position.stopLoss) return null
        return { chart.moveStop(position, stop) }
    }
    DesktopContextScale {
        menus.line?.let { menu ->
            LineContextMenu(menu, { menus.line = null }, move(menu.position), false, chart.tablet) { action ->
                trades.onAction?.invoke(action)
            }
        }
        menus.plot?.let { menu ->
            PlotContextMenu(menu, spec, chart.quantity, { menus.plot = null }, onReset = reset,
                onAlert = { chart.alert(menu.price, null) },
                onLine = layer?.let { { it.addHorizontalLine(menu.at, menu.price) } },
                onOrder = { order -> chart.prepare(order.side, order.kind, menu.price.takeUnless { order.kind == OrderKind.MARKET }) },
                stopRequiredForSizing = chart.risk, attached = chart.attached, compact = chart.tablet,
                moveStopToEntry = move(menu.position),
                desktopActions = PlotMenuActions(
                    copyPrice = { clipboard.setText(AnnotatedString(spec.formatPrice(menu.price))) },
                    pasteDrawing = if (layer != null && drawings.canPaste) ({ drawings.paste() }) else null,
                    openOrder = if (OrderKind.LIMIT in chart.kinds) ({ chart.prepare(null, OrderKind.LIMIT, menu.price) }) else null,
                    toggleTimeLock = null, timeLocked = false, showTable = { menus.table = true },
                    showObjects = if (layer == null) null else ({ menus.objects = true }), showTemplates = null,
                    removeIndicators = { scope.launch { chart.indicators.apply(IndicatorSettings()) } },
                    indicatorCount = stack.indicators.size,
                    removeDrawings = if (layer == null) null else ({ drawings.removeAllDrawings() }),
                    drawingCount = if (layer == null) 0 else drawings.drawingCount(), settings = chart.settings))
        }
    }
    if (menus.objects) {
        val library by chart.indicators.pineLibrary.settings.collectAsState()
        ChartObjectsDialog(spec, drawings, stack.indicators, chart.layers,
            { list -> scope.launch { chart.indicators.apply(IndicatorSettings(list)) } },
            { menus.objects = false }, pineLibraries = library.pineLibraries)
    }
    if (menus.table) FlowBarTable(data, spec) { menus.table = false }
}

@Composable
private fun FlowBarTable(data: FlowView, spec: Instrument, close: () -> Unit) {
    val c = TradingColors
    val zone = LocalOrderFlowTimeZone.current
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.medium, color = c.Surface) {
            Column(Modifier.widthIn(max = 680.dp).heightIn(max = 520.dp).padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FlowText("${spec.symbol} · 数据表", Modifier.weight(1f), strong = true)
                    ActionIcon(AppIcons.Close, "关闭", "flow-table-close", onClick = close)
                }
                @Composable fun row(values: List<String>, title: Boolean = false) {
                    Row(Modifier.fillMaxWidth().height(29.dp), verticalAlignment = Alignment.CenterVertically) {
                        values.forEach { FlowText(it, Modifier.weight(1f), if (title) c.Accent else c.Ink, 11, title) }
                    }
                }
                row(listOf("时间", "开", "高", "低", "收", "成交量", "Delta"), true)
                DividerLine()
                LazyColumn(Modifier.weight(1f)) {
                    items(data.candles.size) { n ->
                        val i = data.candles.lastIndex - n
                        val bar = data.candles[i]
                        val stats = data.analysis.bars.getOrNull(i)?.takeIf { it.timeMs == bar.timeMs }
                        row(listOf(zone.flowClock(bar.timeMs, data.query.period.millis < 60_000)) +
                            listOf(bar.open, bar.high, bar.low, bar.close).map(spec::formatPrice) +
                            listOf(stats?.totalVolume?.let(::shortVolume) ?: "—", stats?.delta?.let(::signedFlow) ?: "—"))
                    }
                }
            }
        }
    }
}
