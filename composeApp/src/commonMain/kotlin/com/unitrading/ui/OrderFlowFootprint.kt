package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.broker.orderflow.TradeBubble
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.abs
import kotlin.math.sqrt

private data class Cell(val time: Long, val price: Long)

private class FootColumn(val bar: FootprintBar, candle: FlowCandle?, step: Long) {
    val levels = bar.levels.associateBy { it.price }
    val poc = bar.levels.maxByOrNull { it.totalVolume }?.price
    val open = candle?.open?.floorDiv(step)?.times(step)
    val close = candle?.close?.floorDiv(step)?.times(step)
}

@Composable
internal fun Footprint(data: FlowView, spec: Instrument, metric: FlowMetric, style: FootprintStyle, bubbles: Boolean) {
    val c = TradingColors
    val a = data.analysis
    val step = spec.tickSize * data.query.ticks
    val last = data.last?.floorDiv(step)?.times(step)
    val period = data.query.period.millis
    val pair = bubbles || metric == FlowMetric.PAIR
    val dots = remember(data.frame.bubbles, period, step) {
        data.frame.bubbles.groupBy { Cell(it.firstMs.floorDiv(period) * period, it.price.floorDiv(step) * step) }
    }
    var selected by remember { mutableStateOf<Cell?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < 220.dp
        val profile = if (maxWidth >= 890.dp && style.profile && !bubbles) 188.dp else 0.dp
        val priceWidth = if (maxWidth < 520.dp) 75.dp else 91.dp
        val minCell = when { bubbles -> 108.dp; !pair -> 65.dp; maxWidth < 500.dp -> 77.dp; else -> 92.dp }
        val n = ((maxWidth - profile - priceWidth) / minCell).toInt().coerceIn(1, minOf(12, a.bars.size))
        val pages = a.bars.size - n
        var offset by remember { mutableIntStateOf(0) }
        val start = (pages - offset).coerceAtLeast(0)
        val displayed = a.bars.subList(start, start + n)
        val cols = remember(displayed, data.candles, step) {
            val prices = data.candles.takeLast(120).associateBy { it.time }
            displayed.map { FootColumn(it, prices[it.timeMs], step) }
        }
        val peak = displayed.maxOf { bar -> bar.levels.maxOf { abs(it.delta) } }.coerceAtLeast(1L)
        val maxVolume = a.levels.maxOf { it.totalVolume }.coerceAtLeast(1L)
        val prices = a.levels.asReversed()
        val rowHeight = if (short) 26.dp else 31.dp
        val rows = rememberLazyListState()
        val initial = prices.indexOfFirst { it.price == last }
        LaunchedEffect(rows) {
            val half = ((maxHeight - 110.dp) / rowHeight / 2).toInt().coerceAtLeast(1)
            if (initial > half) rows.scrollToItem(initial - half)
        }
        fun move(change: Int) {
            offset = (offset.coerceAtMost(pages) + change).coerceIn(0, pages)
            selected = null
        }
        Column(Modifier.fillMaxSize().testTag("orderflow-footprint-bars").pointerInput(pages, n) {
            var drag = 0f
            detectHorizontalDragGestures(onDragStart = { drag = 0f }, onDragEnd = {
                if (abs(drag) > 25.dp.toPx()) move(if (drag > 0) n else -n)
            }) { _, distance -> drag += distance }
        }) {
            Row(Modifier.fillMaxWidth().height(31.dp).background(c.Surface), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.width(priceWidth).testTag("orderflow-price-header"), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Icon(AppIcons.ChevronLeft, "更早一柱", Modifier.size(24.dp).clickable(start > 0) { move(1) },
                        if (start > 0) c.Accent else c.Border)
                    FlowText("价格", color = c.Muted, size = 11)
                    Icon(AppIcons.ChevronRight, "更新一柱", Modifier.size(24.dp).clickable(start < pages) { move(-1) },
                        if (start < pages) c.Accent else c.Border)
                }
                displayed.forEach { bar ->
                    FlowText(quoteTime(bar.timeMs).take(if (period < 60_000) 8 else 5), Modifier.weight(1f),
                        if (bar.timeMs == a.bars.last().timeMs) c.Accent else c.Muted, 11, true)
                }
                if (profile > 0.dp) FlowText("成交量分布  ·  张", Modifier.width(profile), c.Muted, 11)
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("orderflow-footprint-prices"), state = rows) {
                items(prices, key = { it.price }) { level ->
                    val price = level.price
                    val here = price == last
                    Row(Modifier.fillMaxWidth().height(rowHeight).background(if (here) c.Selection.copy(.55f) else c.Chart),
                        verticalAlignment = Alignment.CenterVertically) {
                        FlowText(spec.formatPrice(price), Modifier.width(priceWidth).testTag("orderflow-footprint-price-$price"),
                            if (here) c.Accent else c.Muted, 12, here)
                        cols.forEach { col ->
                            val cell = Cell(col.bar.timeMs, price)
                            val item = col.levels[price]
                            if (item == null) Spacer(Modifier.weight(1f).fillMaxHeight().border(.5.dp, c.Grid))
                            else FootCell(Modifier.weight(1f).fillMaxHeight(), col, item, if (pair) FlowMetric.PAIR else metric,
                                style, peak, dots[cell]?.maxByOrNull { it.size }, selected == cell) {
                                selected = if (selected == cell) null else cell
                            }
                        }
                        if (profile > 0.dp) {
                            Row(Modifier.width(profile).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    VolumeTrack(level.buyVolume, level.sellVolume, level.unknownVolume,
                                        Modifier.fillMaxWidth(level.totalVolume.toFloat() / maxVolume).height(10.dp))
                                }
                                FlowText(shortVolume(level.totalVolume), Modifier.width(54.dp), if (price == a.poc) c.Accent else c.Ink, 11)
                            }
                        }
                    }
                }
            }
            if (!short) {
                DividerLine()
                for (net in listOf(false, true)) Row(Modifier.fillMaxWidth().height(23.dp).background(c.Surface),
                    verticalAlignment = Alignment.CenterVertically) {
                    FlowText(if (net) "Delta" else "成交量", Modifier.width(priceWidth), c.Muted, 11)
                    displayed.forEach { bar ->
                        FlowText(if (net) signedFlow(bar.delta) else shortVolume(bar.totalVolume), Modifier.weight(1f),
                            if (net) c.flowColor(bar.delta) else c.Ink, 12, true)
                    }
                    if (profile > 0.dp) FlowText(if (net) "Delta  ${signedFlow(a.delta)}" else "全日  ${a.totalVolume}",
                        Modifier.width(profile), if (net) c.flowColor(a.delta) else c.Muted, 12)
                }
                if (style.cvd && this@BoxWithConstraints.maxHeight > 285.dp) Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                    FlowText("CVD", Modifier.width(priceWidth), c.Accent, 11, true)
                    CvdLine(displayed, Modifier.weight(1f).fillMaxHeight().padding(vertical = 6.dp))
                    if (profile > 0.dp) FlowText(signedFlow(displayed.last().cumulativeDelta), Modifier.width(profile), c.Accent, strong = true)
                }
            }
        }
        val cell = selected
        if (cell != null) {
            val level = cols.firstOrNull { it.bar.timeMs == cell.time }?.levels?.get(cell.price)
            if (level != null) {
                val group = dots[cell].orEmpty()
                val lead = group.maxByOrNull { it.size }
                Column(Modifier.align(Alignment.BottomCenter).padding(6.dp).widthIn(max = 326.dp)
                    .background(c.Surface, RoundedCornerShape(9.dp)).border(1.dp, c.Border, RoundedCornerShape(9.dp))
                    .testTag("flow-cell-detail").clickable { selected = null }.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowText("${quoteTime(cell.time)} UTC   ·   ${spec.formatPrice(cell.price)}    ×", strong = true)
                    FlowText("卖 ${level.sellVolume}    买 ${level.buyVolume}    未知 ${level.unknownVolume}    Δ ${signedFlow(level.delta)}",
                        color = c.flowColor(level.delta))
                    if (bubbles) {
                        FlowText("达标 ${group.size} 组    共 ${group.sumOf { it.size }} 张", color = c.Muted)
                        if (lead != null) FlowText("最大 ${sideName(lead.side)} ${lead.size} 张 · ${printTime(lead.firstMs)}", color = c.sideColor(lead.side))
                    }
                }
            }
        }
    }
}

@Composable
private fun FootCell(
    modifier: Modifier, col: FootColumn, item: ProfileLevel, mode: FlowMetric, style: FootprintStyle,
    peak: Long, dot: TradeBubble?, selected: Boolean, click: () -> Unit,
) {
    val c = TradingColors
    val strength = abs(item.delta).toFloat() / peak
    val color = c.flowColor(item.delta)
    val poc = style.poc && col.poc == item.price
    val bg = if (selected) c.Selection else color.copy(if (item.delta == 0L) .025f else (.045f + .24f * strength) * style.heat)
    Row(modifier.background(bg).border(if (selected || poc) 1.5.dp else .5.dp,
        if (selected) c.Accent else if (poc) c.Accent else c.Grid).clickable(onClick = click)
        .padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        val open = col.open
        val close = col.close
        if (style.candle && open != null && close != null) {
            val body = item.price in minOf(open, close)..maxOf(open, close)
            Box(Modifier.width(5.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                val up = close >= open
                val tint = if (body) {
                    if (up) c.UpBody else c.DownBody
                } else {
                    if (up) c.UpWick else c.DownWick
                }
                Box(Modifier.width(if (body) 4.dp else 1.dp).fillMaxHeight().background(tint))
            }
        }
        when (mode) {
            FlowMetric.PAIR -> {
                FlowText(shortVolume(item.sellVolume), Modifier.weight(1f), if (item.sellVolume == 0L) c.Muted else c.DownText, 12, true)
                FlowText("×", color = c.Muted.copy(.7f), size = 10)
                FlowText(shortVolume(item.buyVolume), Modifier.weight(1f), if (item.buyVolume == 0L) c.Muted else c.UpText, 12, true)
            }
            FlowMetric.NET -> FlowText(signedFlow(item.delta), Modifier.weight(1f), color, strong = true)
            FlowMetric.TOTAL -> FlowText(shortVolume(item.totalVolume), Modifier.weight(1f), strong = true)
        }
        if (dot != null) Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size((sqrt(dot.size.toFloat()) * 2f).coerceIn(6f, 17f).dp)
                .background(c.sideColor(dot.side), RoundedCornerShape(50)).testTag("flow-footprint-dot"))
        }
    }
}

@Composable
internal fun VolumeProfile(data: FlowView, spec: Instrument, net: Boolean) {
    val c = TradingColors
    val a = data.analysis
    val max = a.levels.maxOf { if (net) abs(it.delta) else it.totalVolume }.coerceAtLeast(1L)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 570.dp
        val axis = if (wide) 100.dp else 76.dp
        val number = if (wide) 78.dp else 55.dp
        Column {
            Row(Modifier.fillMaxWidth().height(33.dp).background(c.Surface), verticalAlignment = Alignment.CenterVertically) {
                FlowText("价格", Modifier.width(axis), c.Muted, 11)
                if (wide) FlowText("主动卖", Modifier.width(number), c.DownText, 11)
                FlowText(if (net) "净卖   ·   净买" else "成交量分布", Modifier.weight(1f), c.Muted, 11)
                if (wide) FlowText("主动买", Modifier.width(number), c.UpText, 11)
                FlowText("总量", Modifier.width(number), c.Muted, 11)
                FlowText("Delta", Modifier.width(number), c.Muted, 11)
            }
            LazyColumn(Modifier.fillMaxSize().testTag("flow-profile-rows")) {
                items(a.levels.asReversed(), key = { it.price }) { l ->
                    val poc = l.price == a.poc
                    val mark = when (l.price) { a.poc -> "POC"; a.valueAreaHigh -> "VAH"; a.valueAreaLow -> "VAL"; else -> "" }
                    val valueArea = l.price in (a.valueAreaLow ?: Long.MIN_VALUE)..(a.valueAreaHigh ?: Long.MAX_VALUE)
                    Row(Modifier.fillMaxWidth().height(35.dp).background(when {
                        poc -> c.Selection
                        valueArea -> c.Brand.copy(.055f)
                        else -> c.Chart
                    }), verticalAlignment = Alignment.CenterVertically) {
                        FlowText(spec.formatPrice(l.price), Modifier.width(axis), if (poc) c.Accent else c.Ink, strong = poc)
                        if (wide) FlowText(l.sellVolume.toString(), Modifier.width(number), c.DownText)
                        Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                            if (net) Canvas(Modifier.fillMaxWidth().height(22.dp)) {
                                val w = center.x * l.delta / max
                                drawLine(c.Border, Offset(center.x, 0f), Offset(center.x, size.height))
                                drawRect(c.flowColor(l.delta).copy(.8f), Offset(center.x + minOf(w, 0f), 3f), Size(abs(w), (size.height - 6f).coerceAtLeast(1f)))
                            } else VolumeTrack(l.buyVolume, l.sellVolume, l.unknownVolume,
                                Modifier.fillMaxWidth(l.totalVolume.toFloat() / max).height(15.dp))
                        }
                        if (wide) FlowText(l.buyVolume.toString(), Modifier.width(number), c.UpText)
                        Column(Modifier.width(number), horizontalAlignment = Alignment.CenterHorizontally) {
                            FlowText(shortVolume(l.totalVolume), strong = poc)
                            if (mark.isNotBlank()) FlowText(mark, color = c.Accent, size = 10, strong = true)
                        }
                        FlowText(signedFlow(l.delta), Modifier.width(number), c.flowColor(l.delta))
                    }
                    DividerLine()
                }
            }
        }
    }
}
