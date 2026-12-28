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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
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
import com.unitrading.chart.candleWidths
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
    var selection by remember(data.query.bubble, data.query.side) { mutableStateOf<Long?>(null) }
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
        val win = nav.window(times, (plotWidth / 16.dp).toInt().coerceIn(8, 70))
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
        LaunchedEffect(active?.id, bySize, inline) {
            if (active != null) {
                if (active.firstMs !in first until end) win.center(history.indexOfLast { it.timeMs <= active.firstMs })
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
                    val padX = (29.dp / plotWidth).coerceAtMost(.12f)
                    val paneHeight = minOf(maxHeight * .36f, 126.dp * (indicators?.panes?.size ?: 0))
                    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = paneHeight)) {
                        val height = (maxHeight - timeAxisHeight).coerceAtLeast(1.dp)
                        val padY = (36.dp / height).coerceAtMost(.18f)
                        val values = remember(indicators, indices) { indicators?.scaleValues(indices).orEmpty() }
                        val low = minOf(shown.minOf { it.low }, values.minOrNull() ?: Long.MAX_VALUE).toDouble()
                        val high = maxOf(shown.maxOf { it.high }, values.maxOrNull() ?: Long.MIN_VALUE).toDouble()
                        val pad = (high - low) * padY / (1 - 2 * padY)
                        val range = scale.range(low - pad, high + pad, spec.tickSize * 4.0)
                        // Leave room for the outer bubbles, and invert that same inset for gesture anchors.
                        val inner = 1f - 2 * padX
                        val gestures = Modifier.fillMaxSize().clipToBounds().testTag("flow-bubble-plot").flowGestures(
                            right = priceAxisWidth, bottom = timeAxisHeight,
                            onZoom = { factor, x, _ ->
                                selection = null
                                win.zoom(factor, (x - padX) / inner)
                            },
                            onValueZoom = range::zoom,
                            onPan = { dx, dy, _ ->
                                selection = null
                                win.pan(dx / inner)
                                if (!scale.auto) range.pan(dy)
                            },
                            onReset = ::reset,
                        )
                        BubblePlot(shown, period, visible, spec, style, active, history.last().close, padX, range, gestures, indicators, win.start, ::select)
                        if (indicators != null) FlowOverlays(indicators, indices, range,
                            Modifier.fillMaxSize().padding(end = priceAxisWidth, bottom = timeAxisHeight), inset = padX)
                        if (active != null) {
                            BubbleDetail(active, spec, Modifier.align(Alignment.BottomStart)) { selection = null }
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
                                val tint = c.sideColor(item.side)
                                val selected = active?.id == item.id
                                Row(Modifier.fillMaxWidth().height(54.dp).background(if (selected) c.Selection else c.Surface)
                                    .testTag("flow-large-$i").clickable {
                                        if (!selected) scale.reset()
                                        select(item)
                                    }.padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    Box(Modifier.size(23.dp), contentAlignment = Alignment.Center) {
                                        Box(Modifier.size((sqrt(item.size.toFloat()) * 1.8f).coerceIn(7f, 22f).dp)
                                            .background(tint.copy(.30f), RoundedCornerShape(50)).border(1.dp, tint, RoundedCornerShape(50)))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        FlowText(spec.formatPrice(item.price), size = 13, strong = true)
                                        FlowText(printTime(item.firstMs), color = c.Muted, size = 11)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        FlowText("${item.size} 张", color = tint, size = 14, strong = true)
                                        FlowText(sideName(item.side) + if (item.count > 1) " · ${item.count} 笔" else "", color = tint, size = 11)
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
        if (this[mid].firstMs < time) lo = mid + 1 else hi = mid
    }
    return lo
}

@Composable
private fun BubbleDetail(item: TradeBubble, spec: Instrument, modifier: Modifier, dismiss: () -> Unit) {
    val c = TradingColors
    val tint = c.sideColor(item.side)
    Column(modifier.padding(10.dp).widthIn(max = 270.dp).heightIn(max = 210.dp)
        .background(c.Surface.copy(.97f), RoundedCornerShape(10.dp)).border(1.dp, tint.copy(.68f), RoundedCornerShape(10.dp))
        .testTag("flow-bubble-detail").clickable(onClick = dismiss).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowText("${sideName(item.side)}   ${item.size} 张    ${spec.formatPrice(item.price)}     ×", color = tint, size = 14, strong = true)
        FlowText("${printTime(item.firstMs)} UTC", color = c.Muted)
        if (item.window != BubbleWindow.SINGLE) {
            FlowText("${item.window.millis} ms   ·   ${item.count} 笔   ·   最大 ${item.largestPrint} 张")
            for (part in item.parts.take(8)) {
                FlowText("${printTime(part.trade.timeMs)}     ${part.trade.size} 张", color = c.Muted, size = 11)
            }
            if (item.count > 8) FlowText("另有 ${item.count - 8} 笔", color = c.Muted, size = 11)
        }
    }
}

private class Dot(var bubble: TradeBubble, var center: Offset, var radius: Float, val cell: Int) {
    var crowded = false
    var labeled = false
}

@Composable
private fun BubblePlot(
    bars: List<Candle>, period: Long, points: List<TradeBubble>, spec: Instrument,
    style: BubbleStyle, active: TradeBubble?, last: Long, padX: Float, range: FlowRange,
    modifier: Modifier, indicators: FlowIndicators?, firstBar: Int, select: (TradeBubble?) -> Unit,
) {
    val c = TradingColors
    val measure = rememberTextMeasurer(cacheSize = 96)
    val selectNow by rememberUpdatedState(select)
    val hits = remember { mutableListOf<Dot>() }
    val text = TextStyle(fontSize = 11.sp)
    val label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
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
        if (right < 30.dp.toPx() || bottom < 15.dp.toPx()) return@Canvas
        val slot = right * (1f - 2 * padX) / bars.size
        fun x(index: Int, part: Float = .5f) = right * padX + (index + part) * slot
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
            val widths = candleWidths(slot, density)
            val bodyWidth = widths.body.coerceAtMost(23.dp.toPx())
            if (style.candle) bars.forEachIndexed { index, bar ->
                val px = x(index)
                val up = bar.close >= bar.open
                val tint = indicators?.candleTint(firstBar + index)
                val wick = tint ?: if (up) c.UpWick else c.DownWick
                val body = tint ?: if (up) c.UpBody else c.DownBody
                val border = tint ?: if (up) c.UpBorder else c.DownBorder
                drawLine(wick.copy(alpha = wick.alpha * .6f), Offset(px, y(bar.high)), Offset(px, y(bar.low)), widths.wick)
                val corner = Offset(px - bodyWidth / 2, minOf(y(bar.open), y(bar.close)))
                val box = Size(bodyWidth, abs(y(bar.open) - y(bar.close)).coerceAtLeast(1.dp.toPx()))
                drawRect(body.copy(alpha = body.alpha * .22f), corner, box)
                drawRect(border.copy(alpha = border.alpha * .64f), corner, box, style = Stroke(1.dp.toPx()))
            }
            // A dense cluster gets one label. The list still exposes every qualifying group.
            if (points.isEmpty()) return@clipRect
            val labelWidth = 19.dp.toPx()
            val labelHeight = 13.dp.toPx()
            // One mutable representative per occupied screen cell, with an empty border
            // for neighbor lookups. The grid's size is independent of the session's print count.
            val columns = (right / labelWidth).toInt() + 3
            val rows = (bottom / labelHeight).toInt() + 3
            val clusters = arrayOfNulls<Dot>(columns * rows)
            var selection: Dot? = null
            // Both lists are time-sorted. Only actual bars own slots, even during backfill.
            // A group spanning a boundary belongs to the bar of its first trade, as on the footprint.
            var index = 0
            for (b in points) {
                while (index < bars.lastIndex && bars[index + 1].timeMs <= b.firstMs) index++
                val part = (b.firstMs - bars[index].timeMs).toFloat() / period
                val center = Offset(x(index, part), y(b.price))
                if (center.y !in 0f..bottom) continue
                val col = (center.x / labelWidth).toInt().coerceIn(0, columns - 3)
                val cell = ((center.y / labelHeight).toInt() + 1) * columns + col + 1
                val previous = clusters[cell]
                val selected = active != null && b.id == active.id
                if (previous != null) {
                    previous.crowded = true
                    if (!selected && (previous === selection || previous.bubble.size >= b.size)) continue
                }
                val radius = (sqrt(b.size.toFloat()) * 2.3f * style.scale).coerceIn(4f, 34f).dp.toPx()
                val dot = if (previous == null) {
                    Dot(b, center, radius, cell).also { clusters[cell] = it; hits.add(it) }
                } else {
                    previous.bubble = b
                    previous.center = center
                    previous.radius = radius
                    previous
                }
                if (selected) selection = dot
            }
            hits.sortWith { a, b -> a.radius.compareTo(b.radius) }
            val chosen = selection
            if (chosen != null) {
                drawLine(c.Muted, Offset(chosen.center.x, 0f), Offset(chosen.center.x, bottom), pathEffect = dash)
                drawLine(c.Muted, Offset(0f, chosen.center.y), Offset(right, chosen.center.y), pathEffect = dash)
                hits.remove(chosen)
                hits.add(chosen)
            }
            hits.forEach { d ->
                val tint = c.sideColor(d.bubble.side)
                drawCircle(Brush.radialGradient(listOf(tint.copy(.88f), tint.copy(.34f)), d.center, d.radius), d.radius, d.center)
                drawCircle(tint, d.radius, d.center, style = Stroke(1.2.dp.toPx()))
                if (d.crowded) drawCircle(tint, d.radius + 2.5.dp.toPx(), d.center,
                    style = Stroke(1.dp.toPx(), pathEffect = dash))
                if (d === chosen) drawCircle(c.Ink, d.radius + 3.dp.toPx(), d.center, style = Stroke(1.5.dp.toPx()))
            }
            if (style.labels) {
                labels@ for (d in hits.asReversed()) {
                    if (d.radius < 10.dp.toPx()) continue
                    val value = shortVolume(d.bubble.size)
                    if (value.length * 3.5.dp.toPx() > d.radius) continue
                    // Labels cannot collide farther than one cell away.
                    for (dy in -1..1) for (dx in -1..1) {
                        val other = clusters[d.cell + dy * columns + dx] ?: continue
                        if (other.labeled && abs(other.center.x - d.center.x) < labelWidth &&
                            abs(other.center.y - d.center.y) < labelHeight) continue@labels
                    }
                    caption(value, d.center, contentOn(c.sideColor(d.bubble.side)), true)
                    d.labeled = true
                }
            }
        }
    }
}
