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
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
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

private val priceAxisWidth = 68.dp
private val timeAxisHeight = 24.dp

private val TradeBubble.id get() = parts.first().sequence

@Composable
internal fun BubbleChart(
    data: FlowView, spec: Instrument, style: BubbleStyle, details: Boolean, bySize: Boolean,
    sort: (Boolean) -> Unit, closeList: () -> Unit, indicators: FlowIndicators? = null,
) {
    val c = TradingColors
    val list = key(data.query.bubble, data.query.side, bySize) { rememberLazyListState() }
    var selection by remember(data.query.bubble, data.query.side, data.query.sweep, data.query.placement) {
        mutableStateOf<Long?>(null)
    }
    var overlaps by remember(data.query.period) { mutableIntStateOf(0) }
    val active = selection?.let { id -> data.large.firstOrNull { it.id == id } }
    var sheet by remember(details) { mutableStateOf(false) }
    val nav = remember(data.query.period) { FlowTime() }
    val scale = remember(data.query.period) { FlowScale() }
    val period = data.query.period.millis
    fun select(item: TradeBubble?) {
        selection = if (selection == item?.id) null else item?.id
        sheet = false
    }
    fun reset() {
        selection = null
        nav.reset()
        scale.reset()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val narrow = maxWidth < 670.dp
        val inline = details && !narrow
        val rows = data.large
        val plotWidth = (maxWidth - (if (inline) 248.dp else 0.dp) - priceAxisWidth).coerceAtLeast(1.dp)
        val history = data.candles
        val times = remember(history) { history.map { it.timeMs } }
        val layout = BubbleColumns(plotWidth.value)
        val win = nav.window(times, (plotWidth / 16.dp).toInt().coerceIn(8, 70), minimum = layout.minimum)
        val padX = layout.inset(win.count)
        val expanded = style.candle && layout.expanded(win.count)
        val step = spec.tickSize * data.query.ticks
        val showReset = maxWidth >= 320.dp
        val arrows = win.count < history.size && maxWidth >= 420.dp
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
            win.move(win.start + direction * win.count)
        }
        LaunchedEffect(active?.id, active?.markerMs?.floorDiv(period), bySize, inline) {
            if (active != null) {
                if (active.markerMs !in first until end) win.center(history.indexOfLast { it.timeMs <= active.markerMs })
                if (inline) list.scrollToItem(rows.indexOf(active).coerceAtLeast(0))
            }
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (narrow && details) FlowChip(if (sheet) "返回主图" else "明细 ${rows.size}", sheet, "flow-detail-sheet") { sheet = !sheet }
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FlowText("  达标 ${rows.size} " + if (data.query.bubble?.window == BubbleWindow.SINGLE) "笔" else "组", color = c.Ink, strong = true)
                    if (expanded) FlowText("逐价", Modifier.testTag("flow-bubble-ladder"), c.Accent, 11, true)
                    if (overlaps > 0 && (!sheet || inline)) {
                        Row(Modifier.testTag("flow-bubble-overlap"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FlowText("重叠", color = c.Muted, size = 11)
                            FlowText("+$overlaps", color = c.Muted, size = 11, strong = true)
                        }
                    }
                    FlowText("卖 ${shortVolume(data.sell)}", color = c.DownText)
                    VolumeTrack(data.buy, data.sell, data.unknown, Modifier.width(74.dp).height(5.dp))
                    FlowText("买 ${shortVolume(data.buy)}", color = c.UpText)
                    if (data.unknown > 0L) FlowText("未知 ${shortVolume(data.unknown)}", color = c.Muted)
                    FlowText("Δ ${signedFlow(data.buy - data.sell)}", color = c.flowColor(data.buy - data.sell), strong = true)
                }
                if (inline || !sheet) {
                    if (arrows) Icon(AppIcons.ChevronLeft, "上一段", Modifier.size(30.dp)
                        .clickable(win.start > 0) { page(-1) }, if (win.start > 0) c.Accent else c.Border)
                    if (!win.following) FlowChip("最新", false, "flow-bubble-latest") {
                        selection = null
                        nav.latest()
                        scale.reset()
                    }
                    if (arrows) Icon(AppIcons.ChevronRight, "下一段", Modifier.size(30.dp)
                        .clickable(!win.following) { page(1) }, if (!win.following) c.Accent else c.Border)
                    FlowChip("自动", scale.auto, "flow-bubble-auto", scale::reset)
                    if (showReset) FlowChip("重置", false, "flow-bubble-reset", ::reset)
                }
            }
            DividerLine()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (!sheet || !narrow) BoxWithConstraints(Modifier.fillMaxHeight().weight(1f)) {
                    val indices = win.start until win.end
                    val paneHeight = minOf(maxHeight * .36f, 126.dp * (indicators?.panes?.size ?: 0))
                    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = paneHeight)) {
                        val height = (maxHeight - timeAxisHeight).coerceAtLeast(1.dp)
                        val padY = (36.dp / height).coerceAtMost(.18f)
                        val values = remember(indicators, indices) { indicators?.scaleValues(indices).orEmpty() }
                        val low = minOf(shown.minOf { if (expanded) it.low.floorDiv(step) * step else it.low },
                            values.minOrNull() ?: Long.MAX_VALUE).toDouble()
                        val high = maxOf(shown.maxOf { it.high }, values.maxOrNull() ?: Long.MIN_VALUE).toDouble()
                        val pad = maxOf((high - low) * padY / (1 - 2 * padY), if (expanded) step * .55 else 0.0)
                        val range = scale.range(low - pad, high + pad, spec.tickSize * 4.0)
                        // Leave room for the outer bubbles, and invert that same inset for gesture anchors.
                        val inner = 1f - 2 * padX
                        val gestures = Modifier.fillMaxSize().clipToBounds().testTag("flow-bubble-plot").flowGestures(
                            right = priceAxisWidth, bottom = timeAxisHeight,
                            onZoom = { factor, x, y ->
                                selection = null
                                // Once horizontal spacing is full, wheel/pinch into individual prices.
                                // The time gutter remains an exclusively horizontal transform.
                                val atLimit = expanded && win.count <= layout.minimum && y < 1f
                                if (!atLimit || !range.zoomLevels(factor, y)) win.zoom(factor, (x - padX) / inner)
                            },
                            onValueZoom = range::zoom,
                            onPan = { dx, dy, _ ->
                                selection = null
                                win.pan(dx / inner)
                                if (!scale.auto) range.pan(dy)
                            },
                            onReset = ::reset,
                        )
                        if (indicators != null) FlowOverlays(indicators, indices, range,
                            Modifier.fillMaxSize().padding(end = priceAxisWidth, bottom = timeAxisHeight), inset = padX)
                        val levels = if (expanded) data.analysis.bars else emptyList()
                        BubblePlot(shown, period, levels, step, visible, spec, style, data.query.zones, active, history.last().close,
                            padX, range, gestures, indicators, win.start, ::select) { overlaps = it }
                        if (expanded && height.value * step / range.span < LADDER_ROW_DP && active == null) {
                            FlowText("缩放价格轴查看每档",
                                Modifier.align(Alignment.BottomStart).padding(start = 4.dp, bottom = timeAxisHeight + 4.dp)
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
                                BubbleDetail(active, spec, data, Modifier.align(corner)) { selection = null }
                            }
                        } else if (visible.isEmpty()) {
                            FlowText(if (rows.isEmpty()) "暂无达标成交，可降低门槛" else "此时段暂无达标成交",
                                Modifier.align(Alignment.TopCenter).padding(6.dp).background(c.Surface.copy(.9f), RoundedCornerShape(5.dp))
                                    .padding(6.dp), c.Muted, 11)
                        }
                    }
                    if (indicators != null && paneHeight > 0.dp) FlowPanes(indicators, indices,
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(paneHeight),
                        priceAxisWidth, inset = padX, window = win)
                }
                if (inline || (sheet && narrow)) {
                    Column((if (inline) Modifier.width(248.dp) else Modifier.weight(1f)).fillMaxHeight()
                        .background(c.Surface).testTag("flow-bubble-details")) {
                        Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            FlowText("大单明细", Modifier.weight(1f), size = 13, strong = true)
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
                                val rule = data.query.zones[zone]
                                val tint = rule.color(c, item.side)
                                val selected = active?.id == item.id
                                Row(Modifier.fillMaxWidth().height(54.dp).background(if (selected) c.Selection else c.Surface)
                                    .testTag("flow-large-$i").clickable {
                                        if (!selected) scale.reset()
                                        select(item)
                                    }.padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    Canvas(Modifier.size(22.dp).testTag("flow-marker-$zone-$i")) {
                                        drawFlowMarker(rule.shape, center, size.minDimension * .45f, tint)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        FlowText(spec.formatPrice(item.price), size = 13, strong = true)
                                        FlowText(printTime(item.lastMs), color = c.Muted, size = 11)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        FlowText("${item.size} 张", color = tint, size = 14, strong = true)
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            FlowText(zone.label, color = c.Muted, size = 11)
                                            FlowText(sideName(item.side), color = tint, size = 11)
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
private fun BubbleDetail(item: TradeBubble, spec: Instrument, data: FlowView, modifier: Modifier, dismiss: () -> Unit) {
    val c = TradingColors
    val zone = data.zoneOf(item)
    val rule = data.query.zones[zone]
    val tint = rule.color(c, item.side)
    LazyColumn(modifier.padding(10.dp).widthIn(max = 292.dp).heightIn(max = 236.dp)
        .background(c.Surface.copy(.97f), RoundedCornerShape(10.dp)).border(1.dp, tint.copy(.68f), RoundedCornerShape(10.dp))
        .testTag("flow-bubble-detail").clickable(onClick = dismiss).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Canvas(Modifier.size(18.dp)) { drawFlowMarker(rule.shape, center, size.minDimension * .5f, tint) }
                FlowText(zone.label, color = c.Muted, size = 11)
                FlowText(sideName(item.side), color = tint, strong = true)
                FlowText("${item.size} 张", color = c.Ink, size = 14, strong = true)
                FlowText(spec.formatPrice(item.price), Modifier.weight(1f), strong = true)
                FlowText("×", color = c.Muted, size = 15)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowText("${printTime(item.lastMs)} UTC", color = c.Muted)
                if (data.query.sweep && item.window != BubbleWindow.SINGLE) {
                    FlowText(data.query.placement.label(), color = c.Muted)
                }
            }
        }
        if (item.window != BubbleWindow.SINGLE) {
            item {
                FlowText("${item.window.millis} ms   ·   ${item.count} 笔   ·   最大 ${item.largestPrint} 张")
                DividerLine()
            }
            itemsIndexed(item.parts) { _, part ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    FlowText(printTime(part.trade.timeMs), color = c.Muted, size = 11)
                    FlowText(spec.formatPrice(part.trade.price), size = 11)
                    FlowText("${part.trade.size} 张", color = tint, size = 11, strong = true)
                }
            }
        }
    }
}

private class Dot(
    var bubble: TradeBubble, var center: Offset, var zone: BubbleZone,
) {
    var radius = 0f
}

@Composable
private fun BubblePlot(
    bars: List<Candle>, period: Long, levels: List<FootprintBar>, step: Long,
    points: List<TradeBubble>, spec: Instrument,
    style: BubbleStyle, zones: BubbleZones, active: TradeBubble?, last: Long, padX: Float, range: FlowRange,
    modifier: Modifier, indicators: FlowIndicators?, firstBar: Int, select: (TradeBubble?) -> Unit,
    onOverlap: (Int) -> Unit,
) {
    val c = TradingColors
    val measure = rememberTextMeasurer(cacheSize = 96)
    val selectNow by rememberUpdatedState(select)
    val hits = remember { mutableListOf<Dot>() }
    val text = TextStyle(fontSize = 11.sp)
    val label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
    val number = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) }
    Canvas(modifier.pointerInput(Unit) {
        detectTapGestures { tap ->
            if (tap.x >= size.width - priceAxisWidth.toPx() || tap.y >= size.height - timeAxisHeight.toPx()) return@detectTapGestures
            val minimum = 12.dp.toPx()
            var hit: Dot? = null
            var nearest = Float.POSITIVE_INFINITY
            for (i in hits.indices.reversed()) {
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
        hits.clear()
        val right = size.width - priceAxisWidth.toPx()
        val bottom = size.height - timeAxisHeight.toPx()
        if (right < 30.dp.toPx() || bottom < 15.dp.toPx()) {
            onOverlap(0)
            return@Canvas
        }
        val slot = right * (1f - 2 * padX) / bars.size
        fun x(index: Int) = right * padX + (index + .5f) * slot
        fun y(p: Long) = bottom * range.fraction(p)
        fun DrawScope.caption(value: String, at: Offset, color: Color, bold: Boolean = false) {
            val layout = measure.measure(value, if (bold) label else text)
            drawText(layout, color, Offset(at.x - layout.size.width / 2f, at.y - layout.size.height / 2f))
        }
        val times = minOf(bars.size, (right / 84.dp.toPx()).toInt().coerceAtLeast(1))
        repeat(times) { i ->
            val index = i * bars.lastIndex / maxOf(1, times - 1)
            val px = x(index)
            drawLine(c.Grid, Offset(px, 0f), Offset(px, bottom))
            val time = quoteTime(bars[index].timeMs).take(if (period < 60_000) 8 else 5)
            caption(time, Offset(px, bottom + timeAxisHeight.toPx() / 2), c.Muted)
        }
        val axisX = (right + size.width) / 2f
        val lastY = y(last)
        val markLast = lastY in 0f..bottom
        val half = minOf(10.dp.toPx(), bottom / 2)
        val markY = lastY.coerceIn(half, bottom - half)
        val intervals = priceAxisIntervals(bottom, density, 15.sp.toPx())
        for (price in range.ticks(intervals, spec.tickSize)) {
            val py = y(price)
            if (py < half || py > bottom - half) continue
            drawLine(c.Grid, Offset(0f, py), Offset(right, py))
            if (!markLast || abs(py - markY) > 18.dp.toPx()) caption(spec.formatPrice(price), Offset(axisX, py), c.Muted)
        }
        drawLine(c.Border, Offset(right, 0f), Offset(right, bottom))
        drawLine(c.Border, Offset(0f, bottom), Offset(right, bottom))
        if (markLast) {
            drawLine(c.Accent.copy(.78f), Offset(0f, lastY), Offset(right, lastY), 1.dp.toPx(), pathEffect = dash)
            drawRect(c.Selection, Offset(right, markY - half), Size(size.width - right, 2 * half))
            caption(spec.formatPrice(last), Offset(axisX, markY), c.Accent, true)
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
            if (points.isEmpty()) {
                drawCandles()
                onOverlap(0)
                return@clipRect
            }
            // Time chooses a candle, never a fractional x within it. The wick, marker
            // and hit target use one x coordinate. The marker y is the execution price.
            val pitch = 6.dp.toPx()
            val columns = (right / pitch).toInt() + 1
            val clusters = arrayOfNulls<Dot>(columns * ((bottom / pitch).toInt() + 1))
            val candidates = mutableListOf<Dot>()
            var index = 0
            var inView = 0
            for (b in points) {
                val candleTime = b.markerMs.floorDiv(period) * period
                while (index < bars.lastIndex && bars[index].timeMs < candleTime) index++
                val bar = bars[index]
                if (bar.timeMs != candleTime) continue
                val py = y(b.price)
                if (py !in 0f..bottom) continue
                inView++
                val px = x(index)
                val cell = (py / pitch).toInt() * columns + (px / pitch).toInt()
                val previous = clusters[cell]
                if (previous == null) {
                    val dot = Dot(b, Offset(px, py), bar.bubbleZone(b.zonePrice))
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
            candidates.sortWith(compareByDescending<Dot> { it.bubble.id == active?.id }.thenByDescending { it.bubble.size })
            val slots = FlowMarkerSlots(right, bottom, density)
            // At ladder zoom the right part of the row must still fit its Bid × Ask figures.
            val maxRadius = minOf(34.dp.toPx(), minOf(right, bottom) * .49f,
                if (levels.isEmpty()) Float.MAX_VALUE else slot * .18f)
            for (dot in candidates) {
                val volume = dot.bubble.size
                val shape = zones[dot.zone].shape
                val natural = sqrt(volume.toFloat()) * 2.3f * density * style.scale
                val minimum = if (style.labels) {
                    val digits = when { volume < 10 -> 1; volume < 100 -> 2; volume < 1000 -> 3; else -> 4 }
                    val wide = shape == BubbleShape.CIRCLE || shape == BubbleShape.SQUARE
                    (if (wide) maxOf(9f, 3.2f * digits + 3) else 4f * digits + 6).sp.toPx()
                } else 4.dp.toPx()
                dot.radius = minOf(maxRadius, maxOf(natural, minimum))
                if (slots.claim(dot.center, dot.radius)) hits.add(dot)
            }
            drawCandles()
            onOverlap(inView - hits.size)
            val chosen = hits.firstOrNull()?.takeIf { it.bubble.id == active?.id }
            if (chosen != null) {
                drawLine(c.Muted, Offset(chosen.center.x, 0f), Offset(chosen.center.x, bottom), pathEffect = dash)
                drawLine(c.Muted, Offset(0f, chosen.center.y), Offset(right, chosen.center.y), pathEffect = dash)
            }
            for (d in hits) {
                val rule = zones[d.zone]
                val tint = rule.color(c, d.bubble.side)
                if (d === chosen) drawFlowMarker(rule.shape, d.center, d.radius, c.Ink)
                val r = if (d === chosen) d.radius - 1.5.dp.toPx() else d.radius
                drawFlowMarker(rule.shape, d.center, r, tint)
                if (style.labels) {
                    // A 5-lot trade gets a readable minimum size too. Scale only unusually
                    // wide text to the interior of the chosen shape instead of dropping it.
                    val layout = measure.measure(shortVolume(d.bubble.size), number)
                    val wide = rule.shape == BubbleShape.CIRCLE || rule.shape == BubbleShape.SQUARE
                    val fit = minOf(1f, r * (if (wide) 1.62f else 1.02f) / layout.size.width, 1.45f * r / layout.size.height)
                    val at = d.center + Offset(0f, rule.shape.labelOffset(r))
                    scale(fit, fit, at) {
                        drawText(layout, contentOn(tint), at - Offset(layout.size.width / 2f, layout.size.height / 2f))
                    }
                }
            }
        }
    }
}
