package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import com.unitrading.chart.IndicatorPaneResizeHandle
import com.unitrading.chart.priceAxisPixels
import com.unitrading.chart.drawAxisValue
import androidx.compose.ui.unit.sp
import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import com.unitrading.app.ChartStyle
import com.unitrading.chart.PriceScale
import com.unitrading.chart.candleWidths
import com.unitrading.chart.paintBars
import com.unitrading.chart.priceAxisIntervals
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.abs
import kotlin.math.sqrt
import com.unitrading.app.AxisColors
import com.unitrading.broker.marketdata.TapeStatus
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.ChartPriceDisplay
import com.unitrading.chart.chartGuide
import com.unitrading.chart.drawTradingBadge
import com.unitrading.chart.barCountdown
import com.unitrading.chart.linePatternEffect
import com.unitrading.chart.parseHexColor
import androidx.compose.ui.semantics.*
import kotlinx.coroutines.delay

internal val LocalFlowAxisColors = compositionLocalOf { AxisColors() }
internal val LocalFlowAxisSettings = compositionLocalOf { PriceAxisSettings() }
internal val LocalFlowTicker = compositionLocalOf<String?> { null }
internal val FlowAxisReadout = SemanticsPropertyKey<List<String>>("FlowAxisReadout")
internal val FlowAutoScale = SemanticsPropertyKey<Boolean>("FlowAutoScale")
internal val FlowFollowing = SemanticsPropertyKey<Boolean>("FlowFollowing")
internal val FlowSessionRange = SemanticsPropertyKey<Boolean>("FlowSessionRange")
internal val FlowAxisWidth = SemanticsPropertyKey<Float>("FlowAxisWidth")
private val timeAxisHeight = 24.dp

private val TradeBubble.id get() = parts.first().sequence

@Composable
internal fun BubbleChart(
    data: FlowView, spec: Instrument, style: BubbleStyle, details: Boolean, bySize: Boolean,
    sort: (Boolean) -> Unit, closeList: () -> Unit, indicators: FlowIndicators? = null,
    legend: (@Composable (Int, Dp) -> Unit)? = null,
    setDeltaFraction: ((Float) -> Unit)? = null,
) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    val axisStyle = LocalFlowAxisSettings.current
    // A tab may have rolled to a new contract before the tape has switched.
    val quote = if (axisStyle.bidAskLines) LocalFlowChart.current
        ?.takeIf { it.symbol != null && it.symbol == spec.executionSymbol }?.quote else null
    val guide = chartGuide(axisStyle.bidAskLines, data.candles.lastOrNull()?.close, quote)
    val axisMeter = rememberTextMeasurer(cacheSize = 32)
    val ticker = LocalFlowTicker.current ?: spec.symbol
    val priceAxisWidth = with(LocalDensity.current) {
        priceAxisPixels(axisMeter, TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum"), buildList {
            data.candles.lastOrNull()?.let { add(spec.formatPrice(it.close)) }
            if (axisStyle.bidAskLines) {
                quote?.let { add("Bid " + spec.formatPrice(it.bid)); add("Ask " + spec.formatPrice(it.ask)) }
            } else add(ticker)
        }).toDp()
    }
    val zones = data.query.zones.styled(style)
    val cursor = remember(data.query.period) { FlowCursor() }
    val list = key(data.query.bubble, data.query.side, bySize) { rememberLazyListState() }
    var selection by remember(data.query.bubble, data.query.side, data.query.sweep, data.query.placement, data.gapMs) {
        mutableStateOf<Long?>(null)
    }
    var overlaps by remember(data.query.period) { mutableIntStateOf(0) }
    val active = selection?.let { id -> data.large.firstOrNull { it.id == id } }
    var sheet by remember(details) { mutableStateOf(false) }
    val studies = flowStudies()
    val maximized = studies.solo?.takeIf { style.delta || it == FlowPane.PRICE }
    fun togglePane(pane: FlowPane) {
        studies.solo = if (studies.solo == pane) null else pane
        cursor.point = null
    }
    val nav = LocalFlowNavigation.current?.bubble ?: remember(data.query.period) { FlowTime(continuous = true).apply { show(FlowPreset.SESSION) } }
    val scale = LocalFlowNavigation.current?.priceScale ?: remember(data.query.period) { FlowScale() }
    val period = data.query.period.millis
    fun select(item: TradeBubble?) {
        selection = if (selection == item?.id) null else item?.id
        sheet = false
    }
    fun show(preset: FlowPreset) {
        cursor.point = null
        selection = null
        nav.show(preset)
        scale.reset()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val chartWidth = bubbleChartWidth(maxWidth, details)
        val inline = chartWidth < maxWidth
        val narrow = details && !inline
        val rows = data.large
        val plotWidth = (chartWidth - priceAxisWidth).coerceAtLeast(1.dp)
        val history = data.candles
        val times = remember(history) { history.map { it.timeMs } }
        val layout = BubbleColumns(plotWidth.value)
        val maxSlots = com.unitrading.chart.maxVisibleCandleCount(with(androidx.compose.ui.platform.LocalDensity.current) { plotWidth.toPx() }).toInt()
        val raw = nav.window(times, (plotWidth / 16.dp).toInt().coerceIn(8, 70), minimum = layout.minimum, maximum = maxSlots)
        val win = linkedFlowWindow(data, nav, cursor, raw, layout.inset(raw.slots)) ?: return@BoxWithConstraints
        val padX = win.linkedAxis?.inset ?: layout.inset(win.slots)
        val axis = win.axis(padX)
        val timeTicks = remember(axis, plotWidth) { axis.timeTicks(plotWidth.value) }
        val expanded = style.candle && layout.expanded(win.slots)
        val step = spec.tickSize * data.query.ticks
        val shown = history.subList(win.start, win.end)
        val first = shown.first().timeMs
        indicators?.visible(first, shown.last().timeMs)
        val end = shown.last().timeMs + period
        val points = data.frame.bubbles
        val beginIndex = points.lowerBound(first)
        val endIndex = points.lowerBound(end)
        val visible = points.subList(beginIndex, endIndex)
        fun page(direction: Int) {
            selection = null
            win.move(win.start + direction * win.slots)
        }
        LaunchedEffect(active?.id, active?.markerMs?.floorDiv(period), bySize, inline) {
            if (active != null) {
                if (active.markerMs !in first until end) win.center(history.indexOfLast { it.timeMs <= active.markerMs })
                if (inline) list.scrollToItem(rows.indexOf(active).coerceAtLeast(0))
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (!sheet || !narrow) Box(Modifier.fillMaxHeight().weight(1f)) {
                BubbleTimeAxis(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(timeAxisHeight),
                    axis, timeTicks, shown, data.query.period, priceAxisWidth, win, padX, cursor) { show(FlowPreset.SESSION) }
                BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = timeAxisHeight)) {
                    val indices = win.start until win.end
                    // Size Pine separately so its height cannot move the handle during a Delta drag.
                    if (indicators != null && studies.isSolo(indicators)) {
                        FlowPanes(indicators, indices, Modifier.fillMaxSize(), priceAxisWidth, inset = padX, window = win, cursor = cursor)
                        return@BoxWithConstraints
                    }
                    val row = studyBarHeight()
                    val paneHeight = if (maximized != null) 0.dp else studies.height(indicators, maxHeight * .25f, row)
                    val available = maxHeight - paneHeight
                    val soloStudy = maximized == FlowPane.CVD || maximized == FlowPane.DELTA
                    val showDelta = soloStudy || (maximized == null && style.delta && studies.count > 0 && available >= 186.dp)
                    val resizable = !soloStudy && showDelta && !studies.allFolded && setDeltaFraction != null
                    val minDelta = minOf(96.dp, available * .35f)
                    val maxDelta = maxOf(minDelta, minOf(available * .62f, available - 106.dp))
                    val deltaHeight = when {
                        soloStudy -> available
                        !showDelta -> 0.dp
                        studies.allFolded -> row * studies.count
                        else -> (available * style.deltaFraction).coerceIn(minDelta, maxDelta)
                    }
                    if (!soloStudy) BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = paneHeight + deltaHeight)) {
                        val inspector = remember { BubbleInspector() }
                        val height = maxHeight.coerceAtLeast(1.dp)
                        val padY = (68.dp / height).coerceAtMost(.23f)
                        val values = remember(indicators, indices) { indicators?.scaleValues(indices).orEmpty() }
                        val trades = LocalFlowTrades.current
                        val quotes = guide?.takeIf { it.ask != null && win.end == history.size }
                        val low = minOf(trades.low, shown.minOf { if (expanded) it.low.floorDiv(step) * step else it.low },
                            values.minOrNull() ?: Long.MAX_VALUE, quotes?.price ?: Long.MAX_VALUE).toDouble()
                        val high = maxOf(trades.high, shown.maxOf { it.high }, values.maxOrNull() ?: Long.MIN_VALUE,
                            quotes?.ask ?: Long.MIN_VALUE).toDouble()
                        val pad = maxOf((high - low) * padY / (1 - 2 * padY), if (expanded) step * .55 else 0.0)
                        val range = liveFlowRange(scale, FlowBounds(low, high), pad, spec.tickSize, win.following,
                            trades.gesture.frozen, Triple(spec.symbol, period, nav), win.slots, height.value)
                        androidx.compose.runtime.SideEffect { cursor.priceRange = range }
                        // Leave room for the outer bubbles, and invert that same inset for gesture anchors.
                        val inner = 1f - 2 * padX
                        val gestures = Modifier.fillMaxSize().clipToBounds().testTag("flow-bubble-plot")
                            .semantics {
                                this[FlowAutoScale] = scale.auto
                                this[FlowFollowing] = win.following
                                this[FlowSessionRange] = nav.preset == FlowPreset.SESSION && win.following
                                customActions = listOf(
                                    CustomAccessibilityAction("返回最新成交") {
                                        cursor.point = null; selection = null; nav.latest(); scale.reset(); true
                                    },
                                    CustomAccessibilityAction("恢复全时段") { show(FlowPreset.SESSION); true },
                                    CustomAccessibilityAction("显示最近一小时") { show(FlowPreset.HOUR); true },
                                )
                            }
                            .flowCrosshair(cursor, "price", axis, right = priceAxisWidth,
                                yLabel = { spec.formatPrice(range.valueAt(it, spec.tickSize)) })
                            .flowGestures(
                            right = priceAxisWidth,
                            onPaneToggle = if (showDelta || paneHeight > 0.dp || maximized == FlowPane.PRICE)
                                ({ togglePane(FlowPane.PRICE) }) else null,
                            onZoom = { factor, x, y ->
                                selection = null
                                // Once horizontal spacing is full, wheel/pinch into individual prices.
                                // The time gutter remains an exclusively horizontal transform.
                                val atLimit = expanded && win.slots <= layout.minimum && y < 1f
                                if (!atLimit || !range.zoomLevels(factor, y)) win.zoom(factor, (x - padX) / inner)
                            },
                            onValueZoom = range::zoom,
                            onPan = { dx, dy, _ ->
                                selection = null
                                win.pan(dx / inner)
                                if (!scale.auto) range.pan(dy)
                            },
                            onReset = { if (scale.auto) show(FlowPreset.SESSION) else scale.reset() },
                        )
                        FlowPriceSurface(data, spec, range, win, axis, right = priceAxisWidth, bottom = 0.dp,
                            reset = { show(FlowPreset.SESSION) }) {
                            val markers = if (style.profile) profileMarkers(data) else emptyList()
                            if (style.profile) BubbleProfile(data, range, step,
                                Modifier.fillMaxSize().padding(end = priceAxisWidth), style, markers)
                            if (indicators != null) FlowOverlays(indicators, indices, range,
                                Modifier.fillMaxSize().padding(end = priceAxisWidth), axis = axis)
                            val levels = if (expanded) data.analysis.bars else emptyList()
                            BubblePlot(shown, period, levels, step, visible, spec, style, zones, active, history.last(), guide, data.frame,
                                axis, range, gestures, priceAxisWidth, indicators, win.start, markers, data.analysis.poc, timeTicks, inspector, ::select) { overlaps = it }
                        }
                        if (maximized == FlowPane.PRICE) RestoreFlowPane(Modifier.align(Alignment.BottomStart)
                            .padding(start = 4.dp, bottom = 4.dp)) { togglePane(FlowPane.PRICE) }
                        if (legend != null) {
                            // Only the title shares a row with the statistics. OHLC can use the space below.
                            Box(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 12.dp, end = priceAxisWidth + 8.dp)) {
                                val slot = cursor.point?.barIndex(axis) ?: shown.lastIndex
                                legend(win.start + slot, (bubbleLegendWidth(chartWidth, priceAxisWidth) - 8.dp).coerceAtLeast(0.dp))
                            }
                        }
                        // Statistics stay inside the plot, above the separate study panes.
                        if (active == null || height >= 180.dp) {
                            BubbleStats(data, expanded, overlaps, win, legend != null, narrow, priceAxisWidth,
                                Modifier.align(Alignment.TopEnd),
                                openDetails = { sheet = true }, page = ::page)
                        }
                        if (expanded && height.value * step / range.span < LADDER_ROW_DP && active == null && height >= 135.dp) {
                            FlowText("缩放价格轴查看每档",
                                Modifier.align(Alignment.BottomStart).padding(start = 6.dp, bottom = 6.dp)
                                    .background(c.Surface.copy(.9f), RoundedCornerShape(4.dp)).padding(4.dp), c.Muted, 11)
                        }
                        if (active != null) {
                            key(active.id) {
                                // Keep the selected trade visible when it is near a corner.
                                val left = active.markerMs < shown[shown.size / 2].timeMs
                                val top = range.fraction(active.price) < .5f
                                val corner = when {
                                    left && top -> Alignment.BottomEnd
                                    left -> Alignment.TopEnd
                                    top -> Alignment.BottomStart
                                    else -> Alignment.TopStart
                                }
                                val margin = if (height >= 180.dp) 38.dp else 0.dp
                                BubbleDetail(active, spec, data, zones,
                                    Modifier.align(corner).padding(top = margin, bottom = margin)) { selection = null }
                            }
                        } else if (visible.isEmpty()) {
                            FlowText(if (rows.isEmpty()) "暂无达标成交，可降低门槛" else "此时段暂无达标成交",
                                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp, end = priceAxisWidth).background(c.Surface.copy(.9f), RoundedCornerShape(5.dp))
                                    .padding(6.dp), c.Muted, 11)
                        }
                        if (active == null && visible.isNotEmpty()) {
                            BubbleHoverCard(inspector, spec, Modifier.padding(end = priceAxisWidth))
                        }
                    }
                    if (deltaHeight > 0.dp) BubbleDelta(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = paneHeight).height(deltaHeight),
                        data, win, padX, priceAxisWidth, timeTicks, active?.markerMs, style.cvdCandles, cursor, maximized, ::togglePane)
                    if (indicators != null && paneHeight > 0.dp) FlowPanes(indicators, indices,
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(paneHeight),
                        priceAxisWidth, inset = padX, window = win, cursor = cursor)
                    if (resizable && setDeltaFraction != null) {
                        IndicatorPaneResizeHandle("flow-delta", "Delta", deltaHeight / available,
                            minDelta / available, maxDelta / available, with(LocalDensity.current) { available.toPx() },
                            onChange = setDeltaFraction, onFinish = {}, onReset = { setDeltaFraction(BubbleStyle().deltaFraction) },
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                .offset(y = 6.dp - paneHeight - deltaHeight), tag = "flow-delta-resize")
                    }
                }
            }
            if (inline || (sheet && narrow)) {
                Column((if (inline) Modifier.width(bubbleDetailsWidth) else Modifier.weight(1f)).fillMaxHeight()
                    .background(c.Surface).testTag("flow-bubble-details")) {
                    Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (narrow) {
                            FlowChip("返回主图", true, "flow-detail-sheet") { sheet = false }
                            Spacer(Modifier.weight(1f))
                        } else FlowText("大单明细", Modifier.weight(1f), size = 13, strong = true)
                        FlowChip("时间", !bySize, "flow-sort-time") { sort(false) }
                        FlowChip("张数", bySize, "flow-sort-size") { sort(true) }
                        Icon(AppIcons.Close, "收起明细", Modifier.size(26.dp).clickable { if (narrow) sheet = false else closeList() }, c.Muted)
                    }
                    DividerLine()
                    if (rows.isEmpty()) FlowText("暂无达标成交", Modifier.padding(16.dp), c.Muted)
                    LazyColumn(Modifier.fillMaxSize(), state = list) {
                        // Keep the first visible position at the head as new trades arrive.
                        itemsIndexed(rows) { i, item ->
                            val zone = data.zoneOf(item)
                            val rule = zones[zone]
                            val selected = active?.id == item.id
                            Row(Modifier.fillMaxWidth().height(54.dp).background(if (selected) c.Selection else c.Surface)
                                .testTag("flow-large-$i").clickable {
                                    if (!selected) scale.reset()
                                    select(item)
                                }.padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                BubbleBadge(rule, item.side, item.size, Modifier.testTag("flow-marker-$zone-$i"))
                                Column(Modifier.weight(1f)) {
                                    FlowText(spec.formatPrice(item.price), size = 13, strong = true)
                                    FlowText(timeZone.printTime(item.lastMs), color = c.Muted, size = 11)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    FlowText("${item.size} 张", color = c.bubbleText(item.side), size = 14, strong = true)
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        FlowText(zone.label, color = c.Muted, size = 11)
                                        FlowText(sideName(item.side), color = c.bubbleText(item.side), size = 11)
                                        if (item.count > 1) FlowText("${item.count} 笔", color = c.Muted, size = 11)
                                    }
                                }
                            }
                            DividerLine()
                        }
                    }
                }
            }
        }
    }
}

internal fun List<TradeBubble>.lowerBound(time: Long): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].markerMs < time) lo = mid + 1 else hi = mid
    }
    return lo
}

@Composable
private fun BubbleDetail(item: TradeBubble, spec: Instrument, data: FlowView, zones: BubbleZones,
                         modifier: Modifier, dismiss: () -> Unit) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    val zone = data.zoneOf(item)
    val rule = zones[zone]
    val tint = rule.color(c, item.side)
    LazyColumn(modifier.padding(10.dp).widthIn(max = 292.dp).heightIn(max = 236.dp)
        .background(c.Surface.copy(.97f), RoundedCornerShape(10.dp)).border(1.dp, tint.copy(.68f), RoundedCornerShape(10.dp))
        .testTag("flow-bubble-detail").clickable(onClick = dismiss).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BubbleBadge(rule, item.side, item.size, Modifier.testTag("flow-detail-marker"))
                FlowText(zone.label, color = c.Muted, size = 11)
                FlowText(sideName(item.side), color = c.bubbleText(item.side), strong = true)
                FlowText("${item.size} 张", color = c.bubbleText(item.side), size = 14, strong = true)
                FlowText(spec.formatPrice(item.price), Modifier.weight(1f), strong = true)
                FlowText("×", color = c.Muted, size = 15)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowText("${timeZone.printTime(item.lastMs)} ${timeZone.flowOffset(item.lastMs)}", color = c.Muted)
                if (data.query.sweep && item.window != BubbleWindow.SINGLE) {
                    FlowText(data.query.placement.label(), color = c.Muted)
                }
            }
        }
        item { BubbleRangeRows(item, spec) }
        if (item.window != BubbleWindow.SINGLE) {
            item {
                val ms = if (data.query.sweep && item.window == BubbleWindow.MS_5) data.gapMs else item.window.millis
                FlowText("$ms ms   ·   ${item.count} 笔  ")
                DividerLine()
            }
            itemsIndexed(item.parts) { _, part ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    FlowText(timeZone.printTime(part.trade.timeMs), color = c.Muted, size = 11)
                    FlowText(spec.formatPrice(part.trade.price), size = 11)
                    FlowText("${part.trade.size} 张", color = c.bubbleText(item.side), size = 11, strong = true)
                }
            }
        }
    }
}

@Composable
private fun BubblePlot(
    bars: List<Candle>, period: Long, levels: List<FootprintBar>, step: Long,
    points: List<TradeBubble>, spec: Instrument,
    style: BubbleStyle, zones: BubbleZones, active: TradeBubble?, current: Candle, guide: ChartPriceDisplay?, frame: OrderFlowFrame, axis: FlowAxis, range: FlowRange,
    modifier: Modifier, priceAxisWidth: Dp, indicators: FlowIndicators?, firstBar: Int, markers: List<Pair<Long, String>>, poc: Long?,
    timeTicks: List<Int>, inspector: BubbleInspector, select: (TradeBubble?) -> Unit,
    onOverlap: (Int) -> Unit,
) {
    val c = TradingColors
    val measure = rememberTextMeasurer(cacheSize = 96)
    val selectNow by rememberUpdatedState(select)
    val hits = inspector.dots
    val text = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum")
    val label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) }
    val axisStyle = LocalFlowAxisSettings.current
    val palette = LocalFlowAxisColors.current
    val ticker = LocalFlowTicker.current ?: spec.symbol
    val candle = guide?.takeIf { it.ask == null }
    val quotes = guide?.takeIf { it.ask != null }
    val day = frame.contract?.tradingDay
    val clock = LocalChartSessionClock.current
    val live = candle != null && frame.status == TapeStatus.LIVE && axisStyle.showLastPrice && axisStyle.showCountdown
    val close = minOf(current.timeMs + period, day?.closeMs ?: Long.MAX_VALUE)
    // Only this label reads the wall clock. A pan never substitutes a historical bar for the latest trade.
    fun left(now: Long): String? = if (!live || now >= close || (day != null && now < day.openMs)) null
        else barCountdown(current.timeMs, close - current.timeMs, now)
    val timer = key(current.timeMs, close, live, clock) {
        val remaining by produceState(left(clock())) {
            while (value != null) {
                delay(1_000L)
                value = left(clock())
            }
        }
        remaining
    }
    val tradeLayer = LocalFlowTrades.current
    val ink = palette.guideColors(c, axisStyle.bidAskLines, quotes != null && frame.status != TapeStatus.LIVE)
    val timerFill = parseHexColor(palette.countdown) ?: ink.label
    val rows = when {
        !axisStyle.showLastPrice || guide == null -> emptyList()
        quotes != null -> listOfNotNull("${quotes.side} ${spec.formatPrice(quotes.price)}",
            quotes.distinctAsk?.let { "Ask ${spec.formatPrice(it)}" })
        else -> listOfNotNull(ticker, spec.formatPrice(guide.price), timer)
    }
    Canvas(modifier.bubbleHover(inspector).refreshBubbles(inspector).semantics { this[FlowAxisReadout] = rows; this[FlowAxisWidth] = priceAxisWidth.value }.pointerInput(priceAxisWidth) {
        detectTapGestures { tap ->
            if (tap.x >= size.width - priceAxisWidth.toPx() || tap.y >= size.height) return@detectTapGestures
            val minimum = 12.dp.toPx()
            var hit: BubbleDot? = null
            var nearest = Float.POSITIVE_INFINITY
            for (i in hits.indices) {
                val dot = hits[i]
                val radius = maxOf(minimum, dot.radius)
                val distance = (dot.center - tap).getDistanceSquared()
                if (distance <= radius * radius && distance < nearest) {
                    hit = dot
                    nearest = distance
                }
            }
            selectNow(hit?.bubble)
        }
    }) {
        val right = size.width - priceAxisWidth.roundToPx()
        val bottom = size.height
        inspector.plotWidth = right
        inspector.plotHeight = bottom
        if (right < 30.dp.toPx() || bottom < 15.dp.toPx()) {
            onOverlap(0)
            return@Canvas
        }
        val slot = right * axis.step
        fun x(index: Int) = right * axis.x(index)
        fun y(p: Long) = bottom * range.fraction(p)
        fun DrawScope.caption(value: String, at: Offset, color: Color, bold: Boolean = false) {
            val layout = measure.measure(value, if (bold) label else text)
            drawText(layout, color, Offset(at.x - layout.size.width / 2f, at.y - layout.size.height / 2f))
        }
        for (index in timeTicks) {
            val px = x(index)
            drawLine(c.Grid, Offset(px, 0f), Offset(px, bottom))
        }
        val axisX = (right + size.width) / 2f
        val lastY = candle?.let { y(it.price) } ?: Float.NaN
        val markLast = lastY in 0f..bottom && rows.isNotEmpty()
        val half = minOf(10.dp.toPx(), bottom / 2)
        val line = minOf(measure.measure("0", text).size.height + 6.dp.toPx(), bottom / rows.size.coerceAtLeast(1))
        val axisScale = PriceScale(range.low, range.high, 0f, bottom)
        val tags = flowAxisTags(tradeLayer.displayed, axisScale, bottom, line, 2.dp.toPx(),
            guide.takeIf { axisStyle.showLastPrice }, timer != null)
        val labelY = tags.firstOrNull { it.tone == null }?.center ?: lastY
        val badgeTop = (labelY - 1.5f * line).coerceIn(0f, (bottom - line * rows.size).coerceAtLeast(0f))
        val badgeEnd = badgeTop + line * rows.size
        val intervals = priceAxisIntervals(bottom, density, 15.sp.toPx())
        for (price in range.ticks(intervals, spec.tickSize)) {
            val py = y(price)
            if (py < half || py > bottom - half) continue
            drawLine(c.Grid.copy(alpha = c.Grid.alpha * .62f), Offset(0f, py), Offset(right, py))
            if (tags.none { abs(it.center - py) < line } &&
                (!markLast || py < badgeTop - half || py > badgeEnd + half)) caption(spec.formatPrice(price), Offset(axisX, py), c.Muted)
        }
        drawLine(c.Border, Offset(right, 0f), Offset(right, bottom))
        drawLine(c.Border, Offset(0f, bottom), Offset(right, bottom))
        guide?.let {
            val py = y(it.price)
            if (py in 0f..bottom) drawLine(ink.line, Offset(0f, py), Offset(right, py), 1f,
                pathEffect = linePatternEffect(palette.priceLinePattern, 1f))
            it.distinctAsk?.let { ask ->
                val ay = y(ask)
                if (ay in 0f..bottom) drawLine(ink.ask, Offset(0f, ay), Offset(right, ay), 1f,
                    pathEffect = linePatternEffect(palette.askLinePattern, 1f))
            }
        }
        val start = right + 4.dp.toPx()
        drawOrderAxisLabels(tags, axisScale, spec, c, measure, start, size.width - start, line)
        if (quotes != null) for (tag in tags) {
            if (tag.tone != null) continue
            val bid = tag.price == quotes.price
            val fill = if (bid) ink.label else ink.askLabel
            drawTradingBadge(fill, c.Muted, start, size.width - start, tag.center, line,
                right, y(tag.price), false)
            drawAxisValue(measure, text, if (bid) rows.first() else rows.last(), contentOn(fill),
                start + 3.dp.toPx(), size.width - 3.dp.toPx(), tag.center, centered = true)
        }
        if (markLast) {
            val x0 = right + 4.dp.toPx()
            val width = size.width - x0
            val pad = 3.dp.toPx()
            val tagY = badgeTop + 1.5f * line
            if (abs(tagY - lastY) > 1f) drawLine(c.Muted, Offset(right, lastY), Offset(x0, tagY))
            for ((n, value) in rows.withIndex()) {
                val fill = if (n == 2) timerFill else ink.label
                val y0 = badgeTop + n * line
                drawRect(fill, Offset(x0, y0), Size(width, line))
                if (n > 0) drawLine(Color.White.copy(.32f), Offset(x0, y0), Offset(size.width, y0), 1f)
                val natural = measure.measure(value, text)
                val fit = minOf(1f, (width - pad * 2) / natural.size.width.coerceAtLeast(1),
                    (line - 1f) / natural.size.height.coerceAtLeast(1)).coerceAtLeast(.01f)
                val shaped = if (fit == 1f) natural else measure.measure(value, text.copy(fontSize = (11f * fit).sp))
                drawText(shaped, contentOn(fill), Offset(x0 + pad, y0 + (line - shaped.size.height) / 2f))
            }
        }

        // The manually scaled view can exclude candles and bubbles. Keep all ink off both axes.
        clipRect(right = right, bottom = bottom) {
            fun DrawScope.drawCandles() {
                if (!style.candle) return
                val prices = PriceScale(range.low, range.high, 0f, bottom)
                if (levels.isEmpty()) {
                    // Share pixel alignment, body geometry, wicks and theme colours with TradingChart.
                    paintBars(bars, bars, firstBar, ChartStyle.CANDLES, c, prices, bottom, slot,
                        candleWidths(slot, density), { x(it.toInt() - firstBar) }) { indicators?.candleTint(it) }
                } else {
                    drawBubbleLadders(bars, levels, step, slot, prices, c, measure, ::x,
                        tint = { indicators?.candleTint(firstBar + it) },
                        markerRadius = { px, py, halfHeight ->
                            var radius = 0f
                            for (dot in hits) {
                                if (dot.center.x == px && abs(dot.center.y - py) <= dot.radius + halfHeight) {
                                    radius = maxOf(radius, dot.radius)
                                }
                            }
                            radius
                        })
                }
            }
            fun DrawScope.priceTags() {
                drawProfilePrices(markers, poc, c, measure, right, bottom, range, spec) { top, end, block ->
                    for (d in hits) {
                        if (d.center.y + d.radius >= top && d.center.y - d.radius <= end)
                            block(d.center.x - d.radius, d.center.x + d.radius)
                    }
                    if (style.candle) {
                        val half = slot * (if (levels.isEmpty()) .4f else .5f)
                        for (i in bars.indices) {
                            if (y(bars[i].low) >= top && y(bars[i].high) <= end) block(x(i) - half, x(i) + half)
                        }
                    }
                }
            }
            if (points.isEmpty()) {
                drawCandles()
                priceTags()
                onOverlap(0)
                return@clipRect
            }
            // Time chooses a candle, never a fractional x within it. The wick, marker
            // and hit target use one x coordinate. The marker y is the execution price.
            val pitch = 6.dp.toPx()
            val columns = (right / pitch).toInt() + 1
            val clusters = if (style.hideOverlaps) arrayOfNulls<BubbleDot>(columns * ((bottom / pitch).toInt() + 1)) else null
            val candidates = mutableListOf<BubbleDot>()
            var index = 0
            var inView = 0
            for (b in points) {
                val candleTime = b.markerMs.floorDiv(period) * period
                while (index < bars.lastIndex && bars[index].timeMs < candleTime) index++
                val bar = bars[index]
                if (bar.timeMs != candleTime) continue
                val py = y(b.price)
                if (py !in 0f..bottom) continue
                val px = x(index)
                if (px !in 0f..right) continue
                inView++
                if (clusters == null) {
                    candidates.add(BubbleDot(b, Offset(px, py), bar.bubbleZone(b.zonePrice)))
                    continue
                }
                val cell = (py / pitch).toInt() * columns + (px / pitch).toInt()
                val previous = clusters[cell]
                if (previous == null) {
                    val dot = BubbleDot(b, Offset(px, py), bar.bubbleZone(b.zonePrice))
                    clusters[cell] = dot
                    candidates.add(dot)
                } else if (active?.id == b.id || (previous.bubble.id != active?.id && previous.bubble.size < b.size)) {
                    previous.bubble = b
                    previous.center = Offset(px, py)
                    previous.zone = bar.bubbleZone(b.zonePrice)
                }
            }
            // The selection always owns the first slot, then larger trades take priority. The
            // overlap count only covers hidden markers in the viewport, never filtered trades.
            candidates.sortWith(compareByDescending<BubbleDot> { it.bubble.id == active?.id }.thenByDescending { it.bubble.size })
            val slots = if (style.hideOverlaps) FlowMarkerSlots(right, bottom, density) else null
            // At ladder zoom the right part of the row must still fit its Bid × Ask figures.
            val maxRadius = minOf(34.dp.toPx(), minOf(right, bottom) * .49f,
                if (levels.isEmpty()) Float.MAX_VALUE else slot * .18f)
            for (dot in candidates) {
                val volume = dot.bubble.size
                val rule = zones[dot.zone]
                val shape = rule.shape
                dot.shape = shape
                val natural = sqrt(volume.toFloat()) * 2.3f * density
                val minimum = if (rule.showsSize(volume)) {
                    val digits = when { volume < 10 -> 1; volume < 100 -> 2; volume < 1000 -> 3; else -> 4 }
                    val wide = shape == BubbleShape.CIRCLE || shape == BubbleShape.SQUARE
                    (if (wide) maxOf(9f, 3.2f * digits + 3) else 4f * digits + 6).sp.toPx()
                } else 4.dp.toPx()
                // One final radius controls collisions, selection, ladder clearance and paint.
                dot.radius = minOf(maxRadius, maxOf(4.dp.toPx(), maxOf(natural, minimum) * rule.scale))
                if (slots?.claim(dot.center, dot.radius) != false) hits.add(dot)
            }
            drawCandles()
            onOverlap(inView - hits.size)
            val chosen = hits.firstOrNull()?.takeIf { it.bubble.id == active?.id }
            if (chosen != null) {
                drawLine(c.Muted, Offset(chosen.center.x, 0f), Offset(chosen.center.x, bottom), pathEffect = dash)
                drawLine(c.Muted, Offset(0f, chosen.center.y), Offset(right, chosen.center.y), pathEffect = dash)
            }
            for (d in hits.asReversed()) {
                val rule = zones[d.zone]
                val tint = rule.color(c, d.bubble.side)
                drawZoneMarker(rule, d.center, d.radius, tint, d.bubble.size, measure, c.bubbleText(d.bubble.side), c.Chart, style.opacity)
            }
            priceTags()
        }
    }
}

internal val FlowCursorTime = SemanticsPropertyKey<Long>("FlowCursorTime")

/** One horizontal axis for the complete stack, using exactly the price pane's time transform. */
@Composable
private fun BubbleTimeAxis(
    modifier: Modifier, track: FlowAxis, timeTicks: List<Int>, bars: List<Candle>, frame: Timeframe, axis: Dp,
    window: FlowWindow, inset: Float, cursor: FlowCursor, reset: () -> Unit,
) {
    val colors = TradingColors
    val zone = LocalOrderFlowTimeZone.current
    val language = LocalLanguage.current
    val measure = rememberTextMeasurer(cacheSize = 64)
    val font = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum")
    val inner = 1f - 2 * inset
    fun stamp(point: FlowPointer) = point.timeOn(track, frame.millis) { bars[it].timeMs }
    Canvas(modifier.background(colors.Chart).clipToBounds().testTag("flow-study-time-axis")
        .semantics { if (bars.isNotEmpty()) cursor.point?.let { this[FlowCursorTime] = stamp(it) } }
        .flowGestures(right = axis, bottom = timeAxisHeight,
            onZoom = { factor, x, _ -> window.zoom(factor, ((x - inset) / inner).coerceIn(0f, 1f)) },
            onValueZoom = { _, _ -> }, onPan = { dx, _, _ -> window.pan(dx / inner) }, onReset = reset)) {
        val w = size.width - axis.roundToPx()
        if (w <= 0f || bars.isEmpty()) return@Canvas
        drawLine(colors.Border, Offset.Zero, Offset(size.width, 0f), 1f)
        fun label(time: Long, fx: Float, pointer: FlowPointer? = null) {
            val active = pointer != null
            val long = pointer?.let {
                measure.measure(it.withDirection(com.unitrading.chart.crosshairTimeLabel(time, frame, zone.zoneId, language)),
                    font, softWrap = false)
            }
            val layout = long?.takeIf { it.size.width + 8.dp.toPx() <= w } ?: run {
                val short = zone.flowClock(time, frame.isSeconds)
                measure.measure(pointer?.withDirection(short) ?: short, font, softWrap = false)
            }
            val width = layout.size.width + 8.dp.toPx()
            val x = w * fx - width / 2
            if (!active && (x < 0f || x + width > w)) return
            val left = x.coerceIn(0f, (w - width).coerceAtLeast(0f))
            if (active) drawRect(colors.Ink, Offset(left, 0f), Size(width, size.height))
            drawText(layout, if (active) colors.Chart else colors.Muted,
                Offset(left + 4.dp.toPx(), (size.height - layout.size.height) / 2))
        }
        for (i in timeTicks) label(bars[i].timeMs, track.x(i))
        cursor.point?.let { label(stamp(it), it.plotX(track), it) }
    }
}
