package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private data class Cell(val time: Long, val price: Long)

private class FootColumn(
    val bar: FootprintBar, candle: Candle?, val step: Long,
    settings: ImbalanceSettings?, val showAuctions: Boolean, val candleTint: Color?,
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

// Both ladders use real tick distances. Missing ticks remain empty, even in a sparse backfill.
// Never allocate intermediate rows across a gap or re-bucket prints to make them fit.
private class PriceGrid(
    scale: FlowScale, low: Long, high: Long, val step: Long, val height: Dp, levels: List<ProfileLevel>, frozen: FlowRange?,
) {
    private val padding = maxOf(.5 * step, ((height / 46.dp) * step - (high.toDouble() - low)) / 2)
    val range = frozen ?: scale.range(low - padding, high + padding, minimum = step * 1.5)
    val row = height * (step / range.span).toFloat()
    val visible: List<ProfileLevel>
    init {
        fun indexAt(price: Double): Int {
            val index = levels.binarySearch { it.price.toDouble().compareTo(price) }
            return if (index < 0) -index - 1 else index
        }
        visible = levels.subList(indexAt(range.low - step * .5), indexAt(range.high + step * .5))
    }

    fun top(price: Long) = height * range.fraction(price) - row / 2

    fun price(y: Float) = ((range.high - range.span * y) / step).roundToLong() * step

    // Thin the labels, not the plotted price levels. Give the market/selected price priority.
    fun labels(focus: Long?, spacing: Dp): List<ProfileLevel> {
        val primary = focus?.takeIf { it.toDouble() in range.low..range.high }
        val primaryTop = primary?.let { labelTop(it, spacing) }
        var previous = -spacing
        return visible.asReversed().filter { level ->
            if (level.price.toDouble() !in range.low..range.high) return@filter false
            val y = labelTop(level.price, spacing)
            val keep = level.price == primary || (y - previous >= spacing - .25.dp &&
                (primaryTop == null || abs((primaryTop - y).value) >= spacing.value - .25f))
            if (keep) previous = y
            keep
        }
    }

    fun labelTop(price: Long, labelHeight: Dp) =
        (height * range.fraction(price) - labelHeight / 2).coerceIn(0.dp, maxOf(0.dp, height - labelHeight))
}

@Composable
private fun Modifier.priceTap(grid: PriceGrid, tap: (Float, Long) -> Unit): Modifier {
    val onTap by rememberUpdatedState(tap)
    val current by rememberUpdatedState(grid)
    return pointerInput(Unit) {
        detectTapGestures { p -> onTap(p.x / size.width, current.price(p.y / size.height)) }
    }
}

@Composable
internal fun Footprint(
    data: FlowView, spec: Instrument, metric: FlowMetric, style: FootprintStyle, bubbles: Boolean,
    indicators: FlowIndicators? = null, bubbleStyle: BubbleStyle = BubbleStyle(),
    legend: (@Composable (Int, Dp) -> Unit)? = null,
) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    val language = LocalLanguage.current
    val zones = data.query.zones.styled(bubbleStyle)
    val markerWidth = if (bubbles) (4.dp + 28.dp * BubbleZone.entries.maxOf { zones[it].scale })
        .coerceIn(32.dp, 52.dp) else 0.dp
    val a = data.analysis
    val step = spec.tickSize * data.query.ticks
    val last = data.last?.floorDiv(step)?.times(step)
    val period = data.query.period.millis
    val pair = bubbles || metric == FlowMetric.PAIR
    val auctions = style.patterns && data.query.ticks == 1L && !data.frame.gap && !data.frame.truncated
    var selected by remember { mutableStateOf<Cell?>(null) }
    val cursor = remember(period) { FlowCursor() }
    val nav = LocalFlowNavigation.current?.footprint ?: remember { FlowTime() }
    val scale = LocalFlowNavigation.current?.footprintScale ?: remember { FlowScale() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val header = 34.dp
        val profile = if (maxWidth >= 890.dp && style.profile && !bubbles) 188.dp else 0.dp
        val priceWidth = if (maxWidth < 520.dp) 92.dp else 102.dp
        val width = (maxWidth - priceWidth - profile).coerceAtLeast(1.dp)
        val minCell = (if (pair) 90.dp else 68.dp) + (if (auctions) 14.dp else 0.dp) + markerWidth
        val raw = nav.window(a.bars.map { it.timeMs }, (width / minCell).toInt().coerceIn(1, 12), minimum = 1,
            maximum = (width / 45.dp).toInt().coerceIn(1, a.bars.size))
        val win = linkedFlowWindow(data, nav, cursor, raw, columns = true) ?: return@BoxWithConstraints
        val displayed = a.bars.subList(win.start, win.end)
        indicators?.visible(displayed.first().timeMs, displayed.last().timeMs)
        val points = data.frame.bubbles
        val dots = remember(points, displayed.first().timeMs, displayed.last().timeMs, period, step) {
            points.subList(points.lowerBound(displayed.first().timeMs), points.lowerBound(displayed.last().timeMs + period))
                .groupBy { Cell(it.markerMs.floorDiv(period) * period, it.price.floorDiv(step) * step) }
        }
        // Never shift a stale calculation over newer bars while a backfill is arriving.
        val indices = indicators?.indicesFor(displayed, period) ?: IntRange.EMPTY
        val active = indicators?.takeUnless { indices.isEmpty() }
        val studies = flowStudies()
        if (active != null && studies.isSolo(active)) {
            FlowPanes(active, indices, Modifier.fillMaxSize(), priceWidth, axisLeft = true, window = win, cursor = cursor)
            return@BoxWithConstraints
        }
        val priceSolo = studies.solo == FlowPane.PRICE
        fun togglePrice() {
            studies.solo = if (studies.solo == FlowPane.PRICE) null else FlowPane.PRICE
            cursor.point = null
        }
        val showLegend = legend != null && data.candles.isNotEmpty() && studies.solo != FlowPane.CVD
        FootprintFrame(maxHeight, if (showLegend) legend else null, {
            val slot = cursor.point?.barIndex(win.axis()) ?: displayed.lastIndex
            val time = displayed[slot].timeMs
            data.candles.binarySearchBy(time) { it.timeMs }
        }) {
            val paneHeight = if (priceSolo) 0.dp else studies.height(active, minOf(maxHeight * .36f, (maxHeight - header - 48.dp).coerceAtLeast(0.dp)), studyBarHeight())
            val plotHeight = maxHeight - paneHeight
            val short = plotHeight < 220.dp
            val cvd = !priceSolo && style.cvd && studies.cvd && plotHeight > 285.dp
            val maximized = studies.solo == FlowPane.CVD && style.cvd && studies.cvd
            val folded = !maximized && studies.isFolded(FlowPane.CVD)
            val cvdHeight = if (folded) studyBarHeight() else 48.dp
            @Composable fun FootprintCvd(modifier: Modifier) {
                val tag = "flow-footprint-cvd"
                fun toggle() { studies.solo = if (maximized) null else FlowPane.CVD; cursor.point = null }
                Box(modifier) {
                    if (folded) FoldedStudy("CVD", tag, displayed.last().cumulativeDelta)
                    else Row(Modifier.fillMaxSize().flowGestures(
                        onZoom = { factor, x, _ -> win.zoom(factor, x) }, onPan = { dx, _, _ -> win.pan(dx) },
                        onValueZoom = { _, _ -> }, onPaneToggle = ::toggle, onReset = { nav.reset() }),
                        verticalAlignment = Alignment.CenterVertically) {
                        FlowText("CVD", Modifier.width(priceWidth), c.Accent, 11, true)
                        CvdLine(displayed, Modifier.weight(1f).fillMaxHeight().padding(vertical = 6.dp), period = period,
                            candles = if (bubbleStyle.cvdCandles && data.cvd.size == a.bars.size)
                                data.cvd.subList(win.start, win.end) else emptyList())
                        if (profile > 0.dp) FlowText(signedFlow(displayed.last().cumulativeDelta), Modifier.width(profile).padding(end = studyBarHeight()), c.Accent, strong = true)
                    }
                    StudyButtons("CVD", tag, folded, maximized, Modifier.align(Alignment.TopEnd),
                        fold = {
                            if (maximized) { toggle(); studies.collapsed["CVD"] = true } else studies.toggle("CVD")
                        }, maximize = ::toggle, remove = { studies.visible(FlowPane.CVD, false) })
                }
            }
            if (maximized) { FootprintCvd(Modifier.fillMaxSize()); return@FootprintFrame }
            val footer = if (short) 0.dp else 47.dp + (if (style.deltaPercent) 22.dp else 0.dp) + (if (cvd) cvdHeight else 0.dp)
            val cols = displayed.mapIndexed { index, bar ->
                val candle = data.candles.getOrNull(data.candles.binarySearchBy(bar.timeMs) { it.timeMs })
                val tint = active?.candleTint(indices.first + index)
                remember(bar, candle, step, style.imbalance, auctions, tint) {
                    FootColumn(bar, candle, step, style.imbalance, auctions, tint)
                }
            }
            val overlay = remember(active, indices) { active?.scaleValues(indices).orEmpty() }
            val trades = LocalFlowTrades.current
            val low = minOf(trades.low, displayed.minOf { it.levels.first().price }, overlay.minOrNull() ?: Long.MAX_VALUE)
            val high = maxOf(trades.high, displayed.maxOf { it.levels.last().price }, overlay.maxOrNull() ?: Long.MIN_VALUE)
            val grid = PriceGrid(scale, low, high, step, (plotHeight - header - footer).coerceAtLeast(1.dp), a.levels, trades.gesture.frozen)
            androidx.compose.runtime.SideEffect { cursor.priceRange = grid.range }
            val peak = if (style.imbalance == null)
                displayed.maxOf { bar -> bar.levels.maxOf { abs(it.delta) } }.coerceAtLeast(1L) else 1L
            val compact = grid.row < 16.dp || width / win.count < minCell * .9f
            val mode = if (pair) FlowMetric.PAIR else metric
            fun reset() {
                selected = null
                nav.reset()
                scale.reset()
            }
            fun move(delta: Int) {
                win.move(win.start + delta)
                selected = null
            }
            FlowPriceSurface(data, spec, grid.range, win, win.axis(), priceWidth, profile, header, footer,
                Modifier.fillMaxSize().padding(bottom = paneHeight), ::reset) {
                Column(Modifier.fillMaxSize().testTag("orderflow-footprint-bars")
                    .flowCrosshair(cursor, "ladder", win.axis(), left = priceWidth, right = profile, top = header,
                        bottom = footer, leftAxis = true, timeOnTop = true,
                        xLabel = { point ->
                            val stamp = point.timeOn(win.axis(), period) { displayed[it].timeMs }
                            if (width >= 170.dp) com.unitrading.chart.crosshairTimeLabel(stamp, data.query.period, timeZone.zoneId, language)
                            else timeZone.flowClock(stamp, period < 60_000)
                        },
                        yLabel = { spec.formatPrice(grid.range.valueAt(it, step)) })
                    .flowGestures(left = priceWidth, right = profile, top = header, bottom = footer,
                        onPaneToggle = if (priceSolo || paneHeight > 0.dp || cvd) ({ togglePrice() }) else null,
                        onZoom = { factor, x, _ -> selected = null; win.zoom(factor, x) },
                        onValueZoom = { factor, y -> selected = null; grid.range.zoom(factor, y) },
                        onPan = { dx, dy, _ ->
                            selected = null
                            win.pan(dx)
                            if (!scale.auto) grid.range.pan(dy)
                        }, onReset = ::reset)) {
                    Row(Modifier.fillMaxWidth().height(header).background(c.Surface), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.width(priceWidth).testTag("orderflow-price-header"), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Icon(AppIcons.ChevronLeft, "更早一柱", Modifier.size(23.dp).clickable(win.start > 0) { move(-1) },
                                if (win.start > 0) c.Accent else c.Border)
                            FlowChip("自动", scale.auto, "flow-footprint-auto") { scale.reset() }
                            Icon(AppIcons.ChevronRight, "更新一柱", Modifier.size(23.dp).clickable(win.end < a.bars.size) { move(1) },
                                if (win.end < a.bars.size) c.Accent else c.Border)
                        }
                        Row(Modifier.weight(1f).fillMaxHeight().testTag("flow-footprint-time"), verticalAlignment = Alignment.CenterVertically) {
                            displayed.forEach { bar ->
                                FlowText(timeZone.flowClock(bar.timeMs, seconds = period < 60_000),
                                    Modifier.weight(1f).testTag("flow-footprint-time-${bar.timeMs}"),
                                    if (bar.timeMs == a.bars.last().timeMs) c.Accent else c.Muted, if (width / win.count < 56.dp) 10 else 11, true)
                            }
                        }
                        if (profile > 0.dp) FlowText("成交量分布  ·  张", Modifier.width(profile), c.Muted, 11)
                    }
                    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().testTag("orderflow-footprint-prices")) {
                        val labelHeight = grid.row.coerceIn(16.dp, 18.dp)
                        val prices = grid.labels(last, labelHeight)
                        // A Pine overlay or a gap may extend past the occupied ladder. Keep the axis
                        // readable there without adding cells or inferring zero-volume trades.
                        for (tick in grid.range.ticks((grid.height / 42.dp).toInt(), step)) {
                            if (scale.auto && tick !in low..high) continue
                            val y = grid.labelTop(tick, labelHeight)
                            if (prices.none { abs((grid.labelTop(it.price, labelHeight) - y).value) < labelHeight.value })
                                FlowText(spec.formatPrice(tick), Modifier.width(priceWidth).offset(y = y), c.Muted, 11)
                        }
                        prices.forEach { level ->
                            val price = level.price
                            val here = price == last
                            Box(Modifier.offset(y = grid.labelTop(price, labelHeight)).fillMaxWidth().height(labelHeight)
                                .background(if (here) c.Selection.copy(.55f) else Color.Transparent), contentAlignment = Alignment.CenterStart) {
                                FlowText(spec.formatPrice(price), Modifier.width(priceWidth).testTag("orderflow-footprint-price-$price"),
                                    if (here) c.Accent else c.Muted, 12, here)
                            }
                        }
                        val inspector = if (bubbles && dots.isNotEmpty()) remember { BubbleInspector(lastOnTop = true) } else null
                        Box(Modifier.fillMaxSize().padding(start = priceWidth, end = profile).clipToBounds()
                            .then(if (inspector != null) Modifier.bubbleHover(inspector) else Modifier)) {
                            if (compact) {
                                CompactFootprint(grid, cols, style, mode, selected) { cell ->
                                    selected = if (selected == cell) null else cell
                                }
                            } else grid.visible.forEach { level ->
                                val price = level.price
                                Row(Modifier.offset(y = grid.top(price)).fillMaxWidth().height(grid.row),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    cols.forEach { col ->
                                        val cell = Cell(col.bar.timeMs, price)
                                        val item = col.levels[price]
                                        if (item == null) Spacer(Modifier.weight(1f).fillMaxHeight().border(.5.dp, c.Grid))
                                        else FootCell(Modifier.weight(1f).fillMaxHeight().testTag("flow-cell-${cell.time}-$price"),
                                            col, item, mode, style, peak, markerWidth, selected == cell) {
                                            selected = if (selected == cell) null else cell
                                        }
                                    }
                                }
                            }
                            if (active != null) FlowOverlays(active, indices, grid.range, Modifier.fillMaxSize())
                            if (inspector != null) {
                                FootprintMarkers(grid, cols, dots, data, zones, markerWidth, bubbleStyle, inspector)
                                if (selected == null) BubbleHoverCard(inspector, spec)
                            }
                        }
                        if (profile > 0.dp) {
                            val max = a.levels.maxOf { it.totalVolume }.coerceAtLeast(1L)
                            Box(Modifier.align(Alignment.CenterEnd).width(profile).fillMaxHeight().padding(horizontal = 8.dp)) {
                                ProfileBars(grid, false, max, Modifier.fillMaxHeight().fillMaxWidth().padding(end = 54.dp))
                                prices.forEach { level ->
                                    FlowText(shortVolume(level.totalVolume), Modifier.align(Alignment.TopEnd)
                                        .offset(y = grid.labelTop(level.price, labelHeight)).width(54.dp),
                                        if (level.price == a.poc) c.Accent else c.Ink, 11)
                                }
                            }
                        }
                        if (!win.following) Box(Modifier.align(Alignment.BottomEnd).padding(4.dp)) {
                            FlowChip("最新", false, "flow-footprint-latest") { nav.latest(); scale.reset(); selected = null }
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
                        if (cvd) FootprintCvd(Modifier.fillMaxWidth().height(cvdHeight))
                    }
                }
            }
            if (priceSolo) RestoreFlowPane(Modifier.align(Alignment.BottomStart)
                .padding(start = priceWidth, bottom = footer), ::togglePrice)
            if (active != null && paneHeight > 0.dp) {
                val selectedColumn = displayed.indexOfFirst { it.timeMs == selected?.time }
                FlowPanes(active, indices, Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(end = profile)
                    .height(paneHeight), axis = priceWidth, axisLeft = true, window = win, cursor = cursor,
                    readoutIndex = if (selectedColumn < 0) indices.last else indices.first + selectedColumn)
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
                        FlowText("${timeZone.flowClock(cell.time)} ${timeZone.flowOffset(cell.time)}   ·   ${spec.formatPrice(cell.price)}    ×", strong = true)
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
                            if (lead != null) {
                                val zone = data.zoneOf(lead)
                                val rule = zones[zone]
                                val tint = c.bubbleText(lead.side)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    BubbleBadge(rule, lead.side, lead.size)
                                    Column {
                                        FlowText("最大 ${sideName(lead.side)} ${lead.size} 张 · ${timeZone.printTime(lead.lastMs)}", color = tint)
                                        FlowText(zone.label, color = c.Muted, size = 11)
                                    }
                                }
                                BubbleRangeRows(lead, spec)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The ladder has numbers in every row. Reserve the header in layout so hit testing,
 * scale, cursor and study panes all use exactly the remaining height. */
@Composable
private fun FootprintFrame(
    height: Dp, legend: (@Composable (Int, Dp) -> Unit)?, readout: () -> Int,
    plot: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        if (legend != null && height >= 158.dp) {
            Box(Modifier.fillMaxWidth().heightIn(max = minOf(224.dp, height * .38f)).clipToBounds()) {
                legend(readout(), Dp.Infinity)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(TradingColors.Border))
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), content = plot)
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
    peak: Long, markerWidth: Dp, selected: Boolean, click: () -> Unit,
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
                val inset = (if (candle) 5 else 0) + (if (col.showAuctions) 14 else 0) - markerWidth.value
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
                val tint = col.candleTint ?: if (body) {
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
        if (markerWidth > 0.dp) Spacer(Modifier.width(markerWidth))
    }
}

// An overview keeps the original grid and single-cell drill-down, without fitting illegible
// numbers to subpixel rows. Encode bid/ask volume from the centre of each column.
@Composable
private fun CompactFootprint(
    grid: PriceGrid, cols: List<FootColumn>, style: FootprintStyle, mode: FlowMetric,
    selected: Cell?, select: (Cell?) -> Unit,
) {
    val c = TradingColors
    Canvas(Modifier.fillMaxSize().testTag("flow-footprint-overview").priceTap(grid) { x, price ->
        val col = cols[(x * cols.size).toInt().coerceIn(cols.indices)]
        select(if (price in col.levels) Cell(col.bar.timeMs, price) else null)
    }) {
        val width = size.width / cols.size
        val h = (grid.row.toPx() * .9f).coerceAtLeast(1f)
        cols.forEachIndexed { i, col ->
            val left = width * i
            val mid = left + width / 2
            drawLine(c.Grid, Offset(left, 0f), Offset(left, size.height))
            if (style.candle && col.open != null && col.close != null) {
                val up = col.close >= col.open
                val x = left + 3.dp.toPx()
                fun y(price: Long) = (grid.range.fraction(price) * size.height).coerceIn(-h, size.height + h)
                drawLine(col.candleTint ?: if (up) c.UpWick else c.DownWick,
                    Offset(x, y(col.bar.levels.last().price) - h / 2),
                    Offset(x, y(col.bar.levels.first().price) + h / 2), 1.dp.toPx())
                drawLine(col.candleTint ?: if (up) c.UpBody else c.DownBody,
                    Offset(x, y(maxOf(col.open, col.close)) - h / 2),
                    Offset(x, y(minOf(col.open, col.close)) + h / 2), 3.dp.toPx())
            }
            val max = col.poc?.totalVolume?.coerceAtLeast(1L) ?: 1L
            for (item in col.bar.levels) {
                val y = grid.range.fraction(item.price) * size.height
                if (y < -h || y > size.height + h) continue
                val top = y - h / 2
                val hit = col.signals?.cells?.get(item.price)
                fun bar(amount: Long, sell: Boolean, color: Color, signal: Boolean = false, stacked: Boolean = false) {
                    if (amount == 0L) return
                    val w = (width * .45f * amount / max).coerceAtLeast(1f)
                    val alpha = if (signal) 1f else .58f
                    drawRect(color.copy(alpha * style.heat.coerceAtMost(1f)), Offset(if (sell) mid - w else mid, top), Size(w, h))
                    if (stacked) drawRect(color, Offset(if (sell) left else left + width - 2.dp.toPx(), top), Size(2.dp.toPx(), h))
                }
                when (mode) {
                    FlowMetric.PAIR -> {
                        bar(item.sellVolume, true, c.Down, hit?.sell != null, hit?.sellStack == true)
                        bar(item.buyVolume, false, c.Up, hit?.buy != null, hit?.buyStack == true)
                        if (item.unknownVolume > 0) drawRect(c.Muted,
                            Offset(mid - 1.dp.toPx(), top), Size(2.dp.toPx(), h))
                    }
                    FlowMetric.NET -> bar(abs(item.delta), item.delta < 0, c.flowColor(item.delta))
                    FlowMetric.TOTAL -> {
                        val w = width * .9f * item.totalVolume / max
                        drawRect(c.Muted, Offset(mid - w / 2, top), Size(w, h))
                    }
                }
                if ((style.poc && item == col.poc) || (selected?.time == col.bar.timeMs && selected.price == item.price))
                    drawRect(c.Accent, Offset(left, top), Size(width, h), style = Stroke(1.dp.toPx()))
            }
        }
    }
}

// The reserved column keeps all markers off the Bid × Ask figures. Packing is opt-in.
@Composable
private fun FootprintMarkers(
    grid: PriceGrid, cols: List<FootColumn>, dots: Map<Cell, List<TradeBubble>>, data: FlowView,
    zones: BubbleZones, markerWidth: Dp, style: BubbleStyle, inspector: BubbleInspector,
) {
    val c = TradingColors
    val meter = rememberTextMeasurer(cacheSize = 128)
    val byTime = cols.withIndex().associate { it.value.bar.timeMs to it.index }
    Canvas(Modifier.fillMaxSize().refreshBubbles(inspector).testTag("flow-footprint-dot")) {
        val width = size.width / cols.size
        val base = minOf(14.dp.toPx(), grid.row.toPx().coerceAtLeast(21.dp.toPx()) * .48f)
        val inset = minOf(width * .4f, markerWidth.toPx() / 2)
        val occupied = if (style.hideOverlaps) Array(cols.size) { mutableListOf<Pair<Float, Float>>() } else null
        val markers = if (occupied != null) {
            dots.entries.map { (cell, group) -> cell to group.maxBy { it.size } }.sortedByDescending { it.second.size }
        } else dots.flatMap { (cell, group) -> group.map { cell to it } }.sortedBy { it.second.size }
        for ((cell, dot) in markers) {
            val i = byTime[cell.time] ?: continue
            val y = grid.range.fraction(cell.price) * size.height
            if (y !in 0f..size.height) continue
            val zone = data.zoneOf(dot)
            val rule = zones[zone]
            val radius = minOf(base * rule.scale, inset - 1.dp.toPx(), width * .32f, size.height / 2)
            if (radius <= 0f) continue
            val centerY = y.coerceIn(radius, size.height - radius)
            if (occupied != null) {
                if (occupied[i].any { (cy, r) -> abs(cy - centerY) < radius + r }) continue
                occupied[i].add(centerY to radius)
            }
            val at = Offset(width * (i + 1) - inset, centerY)
            inspector.dots.add(BubbleDot(dot, at, zone).also { it.radius = radius; it.shape = rule.shape })
            drawZoneMarker(rule, at, radius, rule.color(c, dot.side), dot.size, meter, c.bubbleText(dot.side), c.Chart, style.opacity)
        }
    }
}

@Composable
private fun ProfileBars(grid: PriceGrid, net: Boolean, peak: Long, modifier: Modifier, volume: FlowRange? = null) {
    val c = TradingColors
    Canvas(modifier.clipToBounds()) {
        fun x(value: Long) = size.width * (if (volume == null) value.toFloat() / peak else 1f - volume.fraction(value))
        val h = (grid.row.toPx() * .72f).coerceIn(1f, 20.dp.toPx())
        val zero = x(0)
        drawLine(c.Border, Offset(zero, 0f), Offset(zero, size.height))
        for (level in grid.visible) {
            val top = grid.range.fraction(level.price) * size.height - h / 2
            fun segment(start: Long, end: Long, color: Color) {
                val a = x(start).coerceIn(0f, size.width)
                val b = x(end).coerceIn(0f, size.width)
                if (a != b) drawRect(color, Offset(minOf(a, b), top), Size(abs(b - a), h))
            }
            if (net) segment(0, level.delta, c.flowColor(level.delta).copy(.8f))
            else {
                val startBuy = level.sellVolume + level.unknownVolume
                segment(0, level.sellVolume, c.Down)
                segment(level.sellVolume, startBuy, c.Muted.copy(.55f))
                segment(startBuy, level.totalVolume, c.Up)
            }
        }
    }
}

@Composable
internal fun VolumeProfile(data: FlowView, spec: Instrument, net: Boolean) {
    val c = TradingColors
    val a = data.analysis
    val step = spec.tickSize * data.query.ticks
    val scale = LocalFlowNavigation.current?.profileScale ?: remember { FlowScale() }
    val cursor = remember(net) { FlowCursor() }
    val amount = remember(net) { FlowScale() }
    var focus by remember { mutableStateOf<Long?>(null) }
    val peak = a.levels.maxOf { if (net) abs(it.delta) else it.totalVolume }.coerceAtLeast(1L)
    val volume = amount.range(if (net) -peak.toDouble() else 0.0, peak.toDouble())
    fun reset() {
        focus = null
        scale.reset()
        amount.reset()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 570.dp
        val axis = if (wide) 100.dp else 76.dp
        val number = if (wide) 78.dp else 55.dp
        val left = axis + (if (wide) number else 0.dp)
        val right = number * (if (wide) 3 else 2)
        val header = 34.dp
        val footer = 26.dp
        val trades = LocalFlowTrades.current
        val grid = PriceGrid(scale, minOf(trades.low, a.levels.first().price), maxOf(trades.high, a.levels.last().price), step,
            (maxHeight - header - footer).coerceAtLeast(1.dp), a.levels, trades.gesture.frozen)
        val width = (maxWidth - left - right).coerceAtLeast(1.dp)
        val ticks = volume.ticks((width / 74.dp).toInt().coerceAtLeast(1)).filter { net || it >= 0 }.let {
            if (it.size >= 2) it else listOf(if (net) volume.low.roundToLong() else maxOf(0L, volume.low.roundToLong()),
                volume.high.roundToLong()).distinct()
        }
        val textHeight = if (grid.row >= 32.dp) 32.dp else 18.dp
        val labels = grid.labels(focus ?: a.poc, textHeight)
        Column {
            Row(Modifier.fillMaxWidth().height(header).background(c.Surface), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.width(axis), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    if (wide) FlowText("价格", color = c.Muted, size = 11)
                    FlowChip("自动", scale.auto && amount.auto, "flow-profile-auto", ::reset)
                }
                if (wide) FlowText("主动卖", Modifier.width(number), c.DownText, 11)
                FlowText(if (net) "净卖   ·   净买" else "成交量分布", Modifier.weight(1f), c.Muted, 11)
                if (wide) FlowText("主动买", Modifier.width(number), c.UpText, 11)
                FlowText("总量", Modifier.width(number), c.Muted, 11)
                FlowText("Delta", Modifier.width(number), c.Muted, 11)
            }
            FlowPriceSurface(data, spec, grid.range, null, null, left = left, right = right, bottom = footer,
                modifier = Modifier.weight(1f).fillMaxWidth(), reset = ::reset) {
                Column(Modifier.fillMaxSize()
                    .flowCrosshair(cursor, "profile", null, left = left, right = right, bottom = footer, leftAxis = true,
                        xLabel = { volume.valueAt(1f - it.x).toString() },
                        yLabel = { spec.formatPrice(grid.range.valueAt(it, step)) })
                    .flowGestures(left = left, right = right, bottom = footer, vertical = true,
                        onValueZoom = { factor, y -> grid.range.zoom(factor, y) },
                        onZoom = { factor, x, _ -> volume.zoom(factor, 1f - x) },
                        onPan = { dx, dy, _ ->
                            if (!amount.auto) volume.pan(-dx)
                            if (!scale.auto) grid.range.pan(dy)
                        }, onReset = ::reset)) {
                    Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().testTag("flow-profile-rows")
                        .priceTap(grid) { _, price ->
                            focus = price.takeIf { it != focus && a.levels.binarySearchBy(it) { l -> l.price } >= 0 }
                        }) {
                        Canvas(Modifier.fillMaxSize()) {
                            val h = grid.row.toPx().coerceAtLeast(1f)
                            for (level in grid.visible) {
                                val bg = when {
                                    level.price == focus -> c.Accent.copy(.18f)
                                    level.price == a.poc -> c.Selection
                                    level.price in (a.valueAreaLow ?: Long.MIN_VALUE)..(a.valueAreaHigh ?: Long.MAX_VALUE) -> c.Brand.copy(.055f)
                                    else -> continue
                                }
                                drawRect(bg, Offset(0f, grid.top(level.price).toPx()), Size(size.width, h))
                            }
                            for (tick in ticks) {
                                val x = left.toPx() + width.toPx() * (1f - volume.fraction(tick))
                                drawLine(c.Grid, Offset(x, 0f), Offset(x, size.height))
                            }
                        }
                        ProfileBars(grid, net, peak, Modifier.fillMaxSize().padding(start = left, end = right), volume)
                        labels.forEach { l ->
                            val poc = l.price == a.poc
                            val mark = when (l.price) { a.poc -> "POC"; a.valueAreaHigh -> "VAH"; a.valueAreaLow -> "VAL"; else -> "" }
                            Row(Modifier.offset(y = grid.labelTop(l.price, textHeight)).fillMaxWidth().height(textHeight),
                                verticalAlignment = Alignment.CenterVertically) {
                                FlowText(spec.formatPrice(l.price), Modifier.width(axis).testTag("flow-profile-price-${l.price}"),
                                    if (poc || focus == l.price) c.Accent else c.Ink, strong = poc)
                                if (wide) FlowText(shortVolume(l.sellVolume), Modifier.width(number), c.DownText)
                                Spacer(Modifier.weight(1f))
                                if (wide) FlowText(shortVolume(l.buyVolume), Modifier.width(number), c.UpText)
                                Column(Modifier.width(number), horizontalAlignment = Alignment.CenterHorizontally) {
                                    FlowText(shortVolume(l.totalVolume), strong = poc)
                                    if (textHeight >= 32.dp && mark.isNotBlank()) FlowText(mark, color = c.Accent, size = 10, strong = true)
                                }
                                FlowText(signedFlow(l.delta), Modifier.width(number), c.flowColor(l.delta))
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(footer).background(c.Surface).testTag("flow-profile-volume-axis"),
                        contentAlignment = Alignment.CenterStart) {
                        ticks.forEach { tick ->
                            val x = left + width * (1f - volume.fraction(tick))
                            FlowText(shortVolume(tick), Modifier.offset(x = x - 33.dp).width(66.dp), c.Muted, 11)
                        }
                    }
                }
            }
        }
    }
}
