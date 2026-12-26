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
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.abs
import kotlin.math.sqrt

private val TradeBubble.id get() = parts.first().sequence

@Composable
internal fun BubbleChart(
    data: FlowView, spec: Instrument, style: BubbleStyle, details: Boolean, bySize: Boolean,
    sort: (Boolean) -> Unit, closeList: () -> Unit,
) {
    val c = TradingColors
    val list = key(data.query.bubble, data.query.side, bySize) { rememberLazyListState() }
    var selection by remember(data.query.bubble, data.query.side) { mutableStateOf<Long?>(null) }
    val active = selection?.let { id -> data.large.firstOrNull { it.id == id } }
    var sheet by remember(details) { mutableStateOf(false) }
    var pin by remember { mutableStateOf<Long?>(null) }
    val period = data.query.period.millis
    fun select(item: TradeBubble?) {
        selection = if (selection == item?.id) null else item?.id
        sheet = false
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val narrow = maxWidth < 670.dp
        val inline = details && !narrow
        val rows = data.large
        val count = ((maxWidth.value - (if (inline) 248 else 0) - 60) / 16f).toInt().coerceIn(8, 70)
        val history = data.candles
        val latest = (history.size - count).coerceAtLeast(0)
        val start = (pin?.let { t -> history.indexOfFirst { it.time >= t } } ?: latest).coerceIn(0, latest)
        val shown = history.subList(start, minOf(history.size, start + count))
        val first = shown.first().time
        val end = shown.last().time + period
        val points = data.frame.bubbles
        val beginIndex = points.lowerBound(first)
        val endIndex = points.lowerBound(end)
        val visible = points.subList(beginIndex, endIndex)
        fun pan(index: Int) {
            selection = null
            pin = if (index >= latest) null else history[index.coerceAtLeast(0)].time
        }
        LaunchedEffect(active?.id, count, bySize, inline) {
            if (active != null) {
                if (active.firstMs !in first until end) {
                    val index = history.indexOfLast { it.time <= active.firstMs }
                    pin = history[(index - count / 2).coerceIn(0, latest)].time
                }
                if (inline) list.scrollToItem(rows.indexOf(active).coerceAtLeast(0))
            }
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(36.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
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
                if (latest > 0 && !sheet) {
                    Icon(AppIcons.ChevronLeft, "上一段", Modifier.size(30.dp).clickable(start > 0) { pan(start - count) },
                        if (start > 0) c.Accent else c.Border)
                    if (pin != null) FlowChip("最新", false, "flow-bubble-latest") { pan(latest) }
                    Icon(AppIcons.ChevronRight, "下一段", Modifier.size(30.dp).clickable(start < latest) { pan(start + count) },
                        if (start < latest) c.Accent else c.Border)
                }
            }
            DividerLine()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (!sheet || !narrow) Box(Modifier.fillMaxHeight().weight(1f)) {
                    BubblePlot(shown, period, visible, spec, style, active, ::select)
                    if (active != null) {
                        BubbleDetail(active, spec, Modifier.align(Alignment.BottomStart)) { selection = null }
                    } else if (visible.isEmpty()) {
                        FlowText(if (rows.isEmpty()) "暂无达标成交，可降低门槛" else "此时段暂无达标成交",
                            Modifier.align(Alignment.TopCenter).padding(6.dp).background(c.Surface.copy(.9f), RoundedCornerShape(5.dp))
                                .padding(6.dp), c.Muted, 11)
                    }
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
                                    .testTag("flow-large-$i").clickable { select(item) }.padding(horizontal = 10.dp),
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

private fun List<TradeBubble>.lowerBound(time: Long): Int {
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

private class Dot(val bubble: TradeBubble, val center: Offset, val radius: Float)

@Composable
private fun BubblePlot(
    bars: List<FlowCandle>, period: Long, points: List<TradeBubble>, spec: Instrument,
    style: BubbleStyle, active: TradeBubble?, select: (TradeBubble?) -> Unit,
) {
    val c = TradingColors
    val measure = rememberTextMeasurer(cacheSize = 96)
    val selectNow by rememberUpdatedState(select)
    val hits = remember { mutableListOf<Dot>() }
    val text = TextStyle(fontSize = 11.sp)
    val label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) }
    val low = bars.minOf { it.low }
    val high = bars.maxOf { it.high }
    val span = maxOf(high - low, spec.tickSize)
    val from = bars.first().time
    val duration = bars.last().time - from + period
    val last = bars.last().close
    Canvas(Modifier.fillMaxSize().clipToBounds().testTag("flow-bubble-plot").pointerInput(Unit) {
        detectTapGestures { tap ->
            val hit = hits.asReversed().filter { (it.center - tap).getDistance() <= maxOf(12.dp.toPx(), it.radius) }
                .minByOrNull { (it.center - tap).getDistance() }
            selectNow(hit?.bubble)
        }
    }) {
        hits.clear()
        val right = size.width - 68.dp.toPx()
        val bottom = size.height - 24.dp.toPx()
        if (right < 30.dp.toPx() || bottom < 15.dp.toPx()) return@Canvas
        val padX = minOf(29.dp.toPx(), right * .12f)
        val padY = minOf(36.dp.toPx(), bottom * .18f)
        fun x(t: Long) = padX + (right - padX * 2) * (t - from).toFloat() / duration
        fun y(p: Long) = if (high == low) bottom / 2 else padY + (bottom - 2 * padY) * (high - p).toFloat() / span
        fun DrawScope.caption(value: String, at: Offset, color: Color, bold: Boolean = false) {
            val layout = measure.measure(value, if (bold) label else text)
            drawText(layout, color, Offset(at.x - layout.size.width / 2f, at.y - layout.size.height / 2f))
        }
        val times = minOf(bars.size, (right / 84.dp.toPx()).toInt().coerceAtLeast(1))
        repeat(times) { i ->
            val time = bars[i * bars.lastIndex / maxOf(1, times - 1)].time
            val px = x(time)
            drawLine(c.Grid, Offset(px, 0f), Offset(px, bottom))
            caption(quoteTime(time).take(if (period < 60_000) 8 else 5), Offset(px, bottom + 12.dp.toPx()), c.Muted)
        }
        val ticks = (high - low) / spec.tickSize
        val levels = minOf((bottom / 44.dp.toPx()).toInt().coerceAtLeast(1), ticks.coerceAtMost(24L).toInt())
        for (i in 0..levels) {
            val price = low + (ticks * i / maxOf(1, levels)) * spec.tickSize
            val py = y(price)
            drawLine(c.Grid, Offset(0f, py), Offset(right, py))
            if (abs(py - y(last)) > 17.dp.toPx()) caption(spec.formatPrice(price), Offset(right + 33.dp.toPx(), py), c.Muted)
        }
        drawLine(c.Border, Offset(right, 0f), Offset(right, bottom))
        drawLine(c.Border, Offset(0f, bottom), Offset(right, bottom))
        val bodyWidth = ((right - 2 * padX) * period / duration * .57f).coerceIn(1f, 23.dp.toPx())
        if (style.candle) bars.forEach { bar ->
            val px = x(bar.time + period / 2)
            val up = bar.close >= bar.open
            val wick = if (up) c.UpWick else c.DownWick
            val body = if (up) c.UpBody else c.DownBody
            val border = if (up) c.UpBorder else c.DownBorder
            drawLine(wick.copy(alpha = wick.alpha * .6f), Offset(px, y(bar.high)), Offset(px, y(bar.low)), 1.dp.toPx())
            val corner = Offset(px - bodyWidth / 2, minOf(y(bar.open), y(bar.close)))
            val box = Size(bodyWidth, abs(y(bar.open) - y(bar.close)).coerceAtLeast(1.dp.toPx()))
            drawRect(body.copy(alpha = body.alpha * .22f), corner, box)
            drawRect(border.copy(alpha = border.alpha * .64f), corner, box, style = Stroke(1.dp.toPx()))
        }
        if (style.trace) {
            val path = Path()
            var first = true
            bars.forEach { bar -> bar.trace.forEach { t ->
                if (first) path.moveTo(x(t.timeMs), y(t.price)) else path.lineTo(x(t.timeMs), y(t.price))
                first = false
            } }
            drawPath(path, c.Muted.copy(.52f), style = Stroke(1.2.dp.toPx()))
        }
        drawLine(c.Accent.copy(.78f), Offset(0f, y(last)), Offset(right, y(last)), 1.dp.toPx(), pathEffect = dash)
        drawRect(c.Selection, Offset(right, y(last) - 10.dp.toPx()), Size(size.width - right, 20.dp.toPx()))
        caption(spec.formatPrice(last), Offset(right + 33.dp.toPx(), y(last)), c.Accent, true)

        // A dense cluster gets one label. The list still exposes every qualifying group.
        val clusters = mutableMapOf<Pair<Int, Int>, Dot>()
        val crowded = mutableSetOf<Dot>()
        val labelWidth = 19.dp.toPx()
        val labelHeight = 13.dp.toPx()
        var selection: Dot? = null
        for (b in points) {
            val radius = (sqrt(b.size.toFloat()) * 2.3f * style.scale).coerceIn(4f, 34f).dp.toPx()
            val center = Offset(x(b.firstMs + (b.lastMs - b.firstMs) / 2), y(b.price))
            val key = (center.x / labelWidth).toInt() to (center.y / labelHeight).toInt()
            val previous = clusters[key]
            val selected = b.id == active?.id
            if (!selected && previous != null && (previous === selection || previous.bubble.size >= b.size)) {
                crowded.add(previous)
                continue
            }
            val dot = Dot(b, center, radius)
            if (previous != null) {
                crowded.remove(previous)
                crowded.add(dot)
            }
            if (selected) selection = dot
            clusters[key] = dot
        }
        hits.addAll(clusters.values)
        hits.sortBy { it.radius }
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
            if (d in crowded) drawCircle(tint, d.radius + 2.5.dp.toPx(), d.center,
                style = Stroke(1.dp.toPx(), pathEffect = dash))
            if (d === chosen) drawCircle(c.Ink, d.radius + 3.dp.toPx(), d.center, style = Stroke(1.5.dp.toPx()))
        }
        if (style.labels) {
            val labels = mutableListOf<Offset>()
            for (d in hits.asReversed()) {
                if (d.radius < 10.dp.toPx()) continue
                val value = shortVolume(d.bubble.size)
                if (value.length * 3.5.dp.toPx() > d.radius) continue
                if (labels.any { abs(it.x - d.center.x) < labelWidth && abs(it.y - d.center.y) < labelHeight }) continue
                caption(value, d.center, contentOn(c.sideColor(d.bubble.side)), true)
                labels.add(d.center)
            }
        }
    }
}
