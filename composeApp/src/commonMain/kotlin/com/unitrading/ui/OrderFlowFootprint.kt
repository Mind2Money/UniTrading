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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

private data class Cell(val time: Long, val price: Long)

private class FootColumn(
    val bar: FootprintBar, candle: FlowCandle?, val step: Long,
    settings: ImbalanceSettings?, val showAuctions: Boolean,
) {
    val levels = bar.levels.associateBy { it.price }
    val poc = bar.levels.maxByOrNull { it.totalVolume }
    val open = candle?.open?.floorDiv(step)?.times(step)
    val close = candle?.close?.floorDiv(step)?.times(step)
    val signals = settings?.let { bar.footprintSignals(step, it) }
    // Only ungrouped rows describe the actual high and low ticks.
    val auctions = if (showAuctions && candle != null)
        auctionSignals(bar, candle.high, candle.low, candle.close, step).associateBy { it.price } else emptyMap()
}

private fun deltaPercent(delta: Long, volume: Long): String {
    if (volume == 0L) return "—"
    return signedPercent(delta.toDouble() / volume)
}

private fun signedPercent(delta: Double): String {
    val tenths = (1_000.0 * abs(delta)).roundToInt()
    val sign = when { tenths == 0 -> ""; delta > 0 -> "+"; else -> "−" }
    return "$sign${tenths / 10}.${tenths % 10}%"
}

@Composable
internal fun Footprint(data: FlowView, spec: Instrument, metric: FlowMetric, style: FootprintStyle, bubbles: Boolean) {
    val c = TradingColors
    val a = data.analysis
    val step = spec.tickSize * data.query.ticks
    val last = data.last?.floorDiv(step)?.times(step)
    val period = data.query.period.millis
    val pair = bubbles || metric == FlowMetric.PAIR
    val auctions = style.patterns && data.query.ticks == 1L && !data.frame.gap && !data.frame.truncated
    val dots = remember(data.frame.bubbles, period, step) {
        data.frame.bubbles.groupBy { Cell(it.firstMs.floorDiv(period) * period, it.price.floorDiv(step) * step) }
    }
    var selected by remember { mutableStateOf<Cell?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < 220.dp
        val profile = if (maxWidth >= 890.dp && style.profile && !bubbles) 188.dp else 0.dp
        val priceWidth = if (maxWidth < 520.dp) 75.dp else 91.dp
        val minCell = (if (pair) 90.dp else 68.dp) + (if (auctions) 14.dp else 0.dp) + (if (bubbles) 18.dp else 0.dp)
        val n = ((maxWidth - profile - priceWidth) / minCell).toInt().coerceIn(1, minOf(12, a.bars.size))
        val pages = a.bars.size - n
        var offset by remember { mutableIntStateOf(0) }
        val start = (pages - offset).coerceAtLeast(0)
        val displayed = a.bars.subList(start, start + n)
        val candles = data.candles.takeLast(120).associateBy { it.time }
        val cols = displayed.map { bar ->
            val candle = candles[bar.timeMs]
            remember(bar, candle, step, style.imbalance, auctions) {
                FootColumn(bar, candle, step, style.imbalance, auctions)
            }
        }
        val peak = if (style.imbalance == null)
            displayed.maxOf { bar -> bar.levels.maxOf { abs(it.delta) } }.coerceAtLeast(1L) else 1L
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
                            else FootCell(Modifier.weight(1f).fillMaxHeight().testTag("flow-cell-${cell.time}-$price"),
                                col, item, if (pair) FlowMetric.PAIR else metric,
                                style, peak, bubbles, dots[cell]?.maxByOrNull { it.size }, selected == cell) {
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
                if (style.deltaPercent) Row(Modifier.fillMaxWidth().height(22.dp).background(c.Surface)
                    .testTag("flow-delta-percent"), verticalAlignment = Alignment.CenterVertically) {
                    FlowText("Delta %", Modifier.width(priceWidth), c.Muted, 11)
                    displayed.forEach { bar ->
                        FlowText(deltaPercent(bar.delta, bar.totalVolume), Modifier.weight(1f), c.flowColor(bar.delta), 11)
                    }
                    if (profile > 0.dp) FlowText(deltaPercent(a.delta, a.totalVolume),
                        Modifier.width(profile), c.flowColor(a.delta), 11)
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
            val column = cols.firstOrNull { it.bar.timeMs == cell.time }
            val level = column?.levels?.get(cell.price)
            if (column != null && level != null) {
                val group = dots[cell].orEmpty()
                val lead = group.maxByOrNull { it.size }
                Column(Modifier.align(Alignment.BottomCenter).padding(6.dp).widthIn(max = 370.dp)
                    .background(c.Surface, RoundedCornerShape(9.dp)).border(1.dp, c.Border, RoundedCornerShape(9.dp))
                    .testTag("flow-cell-detail").clickable { selected = null }
                    .verticalScroll(rememberScrollState()).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowText("${quoteTime(cell.time)} UTC   ·   ${spec.formatPrice(cell.price)}    ×", strong = true)
                    FlowText("卖 ${level.sellVolume}    买 ${level.buyVolume}    未知 ${level.unknownVolume}    Δ ${signedFlow(level.delta)}",
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        color = c.flowColor(level.delta))
                    if (short && style.deltaPercent) FlowText("单柱 Delta %   ${deltaPercent(column.bar.delta, column.bar.totalVolume)}",
                        color = c.flowColor(column.bar.delta))
                    style.imbalance?.let { settings ->
                        ComparisonLine(column, cell.price, Side.SELL, settings.mode)
                        ComparisonLine(column, cell.price, Side.BUY, settings.mode)
                    }
                    column.auctions[cell.price]?.let { AuctionDetail(it) }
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
private fun ComparisonLine(col: FootColumn, price: Long, side: Side, mode: ImbalanceMode) {
    val c = TradingColors
    val buy = side == Side.BUY
    val diagonal = mode == ImbalanceMode.DIAGONAL
    val label = when {
        buy && diagonal -> "本档买 ÷ 下档卖"
        diagonal -> "本档卖 ÷ 上档买"
        buy -> "本档买 ÷ 本档卖"
        else -> "本档卖 ÷ 本档买"
    }
    val raw = col.bar.imbalanceAt(price, side, col.step, mode)
    val hit = col.signals?.cells?.get(price)
    val qualified = (if (buy) hit?.buy else hit?.sell) != null
    val stack = col.signals?.stacks?.firstOrNull { it.side == side && price in it.low..it.high }
    val tint = if (qualified) c.sideColor(side) else c.Muted
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        FlowText(label, color = c.Muted, size = 11)
        if (raw == null) FlowText("缺档", color = c.Muted, size = 11)
        else {
            // Truncate to avoid displaying a ratio rounded up to a threshold it did not meet.
            val ratio = if (raw.opposite == 0L) "—" else {
                val fraction = ((raw.volume % raw.opposite) * 100.0 / raw.opposite).toInt().coerceAtMost(99)
                "${raw.volume / raw.opposite}.${fraction.toString().padStart(2, '0')}×"
            }
            FlowText("${raw.volume} ÷ ${raw.opposite}   $ratio", color = tint, size = 11, strong = qualified)
            if (raw.opposite > 0L && raw.volume > 0L)
                FlowText(signedPercent(raw.strength), color = tint, size = 11)
            if (qualified) FlowText(if (stack == null) "失衡" else "连续失衡 ×${stack.count}",
                color = tint, size = 11, strong = true)
        }
    }
}

private val AuctionKind.mark get() = when (this) {
    AuctionKind.ABSORPTION -> "A"
    AuctionKind.EXHAUSTION -> "E"
    AuctionKind.UNFINISHED -> "U"
}

@Composable
private fun AuctionDetail(signal: AuctionSignal) {
    val c = TradingColors
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowText(signal.kind.mark, color = c.Accent, strong = true)
        FlowText(if (signal.atHigh) "高点" else "低点", color = c.Muted)
        FlowText(when (signal.kind) {
            AuctionKind.ABSORPTION -> "吸收候选"
            AuctionKind.EXHAUSTION -> "衰竭候选"
            AuctionKind.UNFINISHED -> "未完成拍卖"
        }, strong = true)
    }
    FlowText(when (signal.kind) {
        AuctionKind.ABSORPTION -> "单侧放量后价格回撤"
        AuctionKind.EXHAUSTION -> "单侧缩量后价格回撤"
        AuctionKind.UNFINISHED -> "极端价双向成交"
    }, color = c.Muted, size = 11)
}

private fun Modifier.signalTag(side: Side, hit: Imbalance?, stacked: Boolean) = when {
    stacked -> testTag("flow-stack-$side")
    hit != null -> testTag("flow-signal-$side")
    else -> this
}

@Composable
private fun FootCell(
    modifier: Modifier, col: FootColumn, item: ProfileLevel, mode: FlowMetric, style: FootprintStyle,
    peak: Long, bubbles: Boolean, dot: TradeBubble?, selected: Boolean, click: () -> Unit,
) {
    val c = TradingColors
    val color = c.flowColor(item.delta)
    val poc = style.poc && col.poc?.price == item.price
    val hit = col.signals?.cells?.get(item.price)
    val auction = col.auctions[item.price]
    val open = col.open
    val close = col.close
    val candle = style.candle && open != null && close != null
    val bg = when {
        selected -> c.Selection
        style.imbalance != null -> Color.Transparent
        item.delta == 0L -> color.copy(.025f)
        else -> color.copy((.045f + .24f * abs(item.delta).toFloat() / peak) * style.heat)
    }
    Row(modifier.background(bg).border(if (selected || poc) 1.5.dp else .5.dp,
        if (selected) c.Accent else if (poc) c.Accent else c.Grid).clickable(onClick = click)
        .drawBehind {
            // The two sides can qualify independently, each against a different diagonal neighbor.
            if (hit != null) {
                val inset = (if (candle) 5 else 0) + (if (col.showAuctions) 14 else 0) - (if (bubbles) 18 else 0)
                val split = ((size.width + inset.dp.toPx()) / 2).coerceIn(0f, size.width)
                fun shade(signal: Imbalance?, stacked: Boolean, buy: Boolean) {
                    if (signal == null) return
                    val tint = if (buy) c.Up else c.Down
                    val alpha = (.06f + .18f * abs(signal.strength).toFloat()) * style.heat
                    drawRect(tint.copy(alpha), Offset(if (buy) split else 0f, 0f),
                        Size(if (buy) size.width - split else split, size.height))
                    if (stacked) {
                        val band = 3.dp.toPx()
                        drawRect(tint, Offset(if (buy) size.width - band else 0f, 0f), Size(band, size.height))
                    }
                }
                shade(hit.sell, hit.sellStack, false)
                shade(hit.buy, hit.buyStack, true)
            }
            if (style.volumeBars && col.poc != null) {
                val fraction = item.totalVolume.toFloat() / col.poc.totalVolume
                val barWidth = (size.width - 10.dp.toPx()).coerceAtLeast(0f) * fraction
                drawRect(if (poc) c.Accent else c.Muted.copy(.5f), Offset(5.dp.toPx(), size.height - 4.dp.toPx()),
                    Size(barWidth, 2.dp.toPx()))
            }
        }
        .padding(horizontal = 4.dp).padding(bottom = if (style.volumeBars) 2.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (candle) {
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
        if (auction != null) {
            FlowText(auction.kind.mark, Modifier.width(14.dp).testTag("flow-auction-${auction.kind}"),
                if (auction.kind == AuctionKind.UNFINISHED) c.Caution else c.Accent, 11, true)
        } else if (col.showAuctions) Spacer(Modifier.width(14.dp))
        when (mode) {
            FlowMetric.PAIR -> {
                val sell = shortVolume(item.sellVolume)
                val buy = shortVolume(item.buyVolume)
                FlowText(sell, Modifier.weight(1f).signalTag(Side.SELL, hit?.sell, hit?.sellStack == true),
                    if (item.sellVolume == 0L) c.Muted else c.DownText, if (sell.length > 4) 10 else 12, true)
                FlowText("×", color = c.Muted.copy(.7f), size = 10)
                FlowText(buy, Modifier.weight(1f).signalTag(Side.BUY, hit?.buy, hit?.buyStack == true),
                    if (item.buyVolume == 0L) c.Muted else c.UpText, if (buy.length > 4) 10 else 12, true)
            }
            FlowMetric.NET -> FlowText(signedFlow(item.delta), Modifier.weight(1f), color, strong = true)
            FlowMetric.TOTAL -> FlowText(shortVolume(item.totalVolume), Modifier.weight(1f), strong = true)
        }
        if (dot != null) Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size((sqrt(dot.size.toFloat()) * 2f).coerceIn(6f, 17f).dp)
                .background(c.sideColor(dot.side), RoundedCornerShape(50)).testTag("flow-footprint-dot"))
        } else if (bubbles) Spacer(Modifier.width(18.dp))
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
