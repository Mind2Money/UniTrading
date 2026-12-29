package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.FootprintBar
import com.unitrading.broker.Candle
import com.unitrading.app.ChartStyle
import com.unitrading.chart.PriceScale
import com.unitrading.chart.candleWidths
import com.unitrading.chart.paintBars
import kotlin.math.roundToLong

// Plot actual cumulative values. A missing interval breaks both the stroke and its fill.
private fun DrawScope.drawCvd(
    bars: List<FootprintBar>, period: Long, highlight: Int, color: Color, track: FlowAxis = FlowAxis(bars.size), y: (Long) -> Float,
) {
    fun x(i: Int) = size.width * track.x(i)
    val brush = Brush.verticalGradient(listOf(color.copy(.26f), Color.Transparent))
    val line = Path()
    var start = 0
    bars.forEachIndexed { i, bar ->
        val py = y(bar.cumulativeDelta)
        if (i == start) line.moveTo(x(i), py) else line.lineTo(x(i), py)
        if (i == bars.lastIndex || bars[i + 1].timeMs - bar.timeMs != period) {
            if (i == start) drawCircle(color, 2.dp.toPx(), Offset(x(i), py))
            else {
                drawPath(line, color, style = Stroke(2.dp.toPx()))
                line.lineTo(x(i), size.height)
                line.lineTo(x(start), size.height)
                line.close()
                drawPath(line, brush)
                line.reset()
            }
            start = i + 1
        }
    }
    drawCircle(color, 3.dp.toPx(), Offset(x(highlight), y(bars[highlight].cumulativeDelta)))
}

private fun DrawScope.cvdCandles(candles: List<Candle>, c: TradingPalette, low: Double, high: Double, track: FlowAxis) {
    val slot = size.width * track.step
    val scale = PriceScale(low, high, 0f, size.height)
    paintBars(candles, candles, 0, ChartStyle.CANDLES, c, scale, size.height, slot,
        candleWidths(slot, density), { size.width * track.x(it.toInt()) }) { null }
}

@Composable
internal fun CvdLine(bars: List<FootprintBar>, modifier: Modifier, period: Long, candles: List<Candle> = emptyList()) {
    if (bars.isEmpty()) return
    val c = TradingColors
    if (candles.isNotEmpty()) {
        val range = remember(period) { FlowScale() }.deltaRange(bars, true, candles)
        Canvas(modifier.clipToBounds().testTag("flow-footprint-cvd-k")) {
            cvdCandles(candles, c, range.low, range.high, FlowAxis(candles.size))
        }
        return
    }
    val min = bars.minOf { it.cumulativeDelta }.toDouble()
    val max = bars.maxOf { it.cumulativeDelta }.toDouble()
    Canvas(modifier.clipToBounds()) {
        drawCvd(bars, period, bars.lastIndex, c.Accent) { v ->
            if (max == min) center.y else size.height * (.91 - .82 * (v - min) / (max - min)).toFloat()
        }
    }
}

private fun FlowScale.deltaRange(bars: List<FootprintBar>, cvd: Boolean, candles: List<Candle>): FlowRange {
    // Delta bars always include their zero baseline in auto mode. CVD can be far away from zero.
    val low = if (cvd) candles.minOfOrNull { it.low } ?: bars.minOf { it.cumulativeDelta } else minOf(0L, bars.minOf { it.delta })
    val high = if (cvd) candles.maxOfOrNull { it.high } ?: bars.maxOf { it.cumulativeDelta } else maxOf(0L, bars.maxOf { it.delta })
    val pad = maxOf(2.0, (high.toDouble() - low) * .12)
    return range(low - pad, high + pad)
}

@Composable
private fun DeltaPane(
    modifier: Modifier, bars: List<FootprintBar>, period: Long, index: Int, timeTicks: List<Int>,
    window: FlowWindow, scale: FlowScale, axis: Dp, cvd: Boolean, select: (Long) -> Unit,
    inset: Float = 0f, tagPrefix: String = "flow", candles: List<Candle> = emptyList(),
    cursor: FlowCursor, toggle: () -> Unit,
) {
    val c = TradingColors
    val name = if (cvd) "cvd" else "delta"
    val range = scale.deltaRange(bars, cvd, candles)
    val inner = 1f - 2 * inset
    val track = window.axis(inset)
    fun plotX(x: Float) = ((x - inset) / inner).coerceIn(0f, 1f)
    val zone = LocalOrderFlowTimeZone.current
    val tap by rememberUpdatedState<(Float) -> Unit> { fraction ->
        track.index(fraction)?.let { select(bars[it].timeMs) }
    }
    BoxWithConstraints(modifier.flowCrosshair(cursor, name, track, right = axis,
        xLabel = { i, _ -> zone.flowClock(bars[i].timeMs, period < 60_000) },
        yLabel = { range.valueAt(it).toString() }).flowGestures(
        right = axis, onPaneToggle = toggle,
        onZoom = { factor, x, _ -> window.zoom(factor, plotX(x)) },
        onValueZoom = range::zoom,
        onPan = { dx, dy, _ ->
            window.pan(dx / inner)
            if (!scale.auto) range.pan(dy)
        },
        onReset = scale::reset,
    )) {
        val height = maxHeight
        val controls = studyBarHeight()
        val ticks = range.ticks((height / 42.dp).toInt().coerceIn(1, 20))
            .ifEmpty { listOf(((range.low + range.high) * .5).roundToLong()) }
        Row(Modifier.fillMaxSize()) {
            Canvas(Modifier.weight(1f).fillMaxHeight().clipToBounds().testTag("$tagPrefix-$name-plot")
                .pointerInput(Unit) {
                    detectTapGestures { at -> if (size.width > 0) tap(at.x / size.width) }
                }) {
                fun y(v: Long) = size.height * range.fraction(v)
                val step = size.width * track.step
                fun x(i: Int) = size.width * track.x(i)
                for (v in ticks) drawLine(c.Grid, Offset(0f, y(v)), Offset(size.width, y(v)))
                for (i in timeTicks) drawLine(c.Grid, Offset(x(i), 0f), Offset(x(i), size.height))
                if (cursor.point == null) drawLine(c.Accent.copy(.55f), Offset(x(index), 0f),
                    Offset(x(index), size.height), 1.dp.toPx())
                if (candles.isNotEmpty()) cvdCandles(candles, c, range.low, range.high, track)
                else if (cvd) drawCvd(bars, period, index, c.Accent, track, ::y)
                else {
                    val zero = y(0L)
                    drawLine(c.Border, Offset(0f, zero), Offset(size.width, zero))
                    bars.forEachIndexed { i, b ->
                        drawLine(c.flowColor(b.delta).copy(if (index == i) 1f else .77f),
                            Offset(x(i), zero), Offset(x(i), y(b.delta)), (step * .65f).coerceAtMost(40.dp.toPx()))
                    }
                }
            }
            Spacer(Modifier.width(1.dp).fillMaxHeight().background(c.Border))
            Box(Modifier.width(axis - 1.dp).fillMaxHeight().clipToBounds().testTag("$tagPrefix-$name-axis")) {
                for (v in ticks) {
                    val top = (height * range.fraction(v) - 8.dp).coerceIn(0.dp, maxOf(0.dp, height - 16.dp))
                    val end = if (top < controls) controls else 6.dp
                    FlowText(v.toString(), Modifier.fillMaxWidth().offset(y = top).padding(end = end),
                        c.Muted, 11, align = TextAlign.End)
                }
            }
        }
    }
}

@Composable
private fun DeltaReadout(focus: FootprintBar, modifier: Modifier, tag: String) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    Row(modifier.horizontalScroll(rememberScrollState()).padding(start = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowText("${timeZone.flowClock(focus.timeMs)} ${timeZone.flowOffset(focus.timeMs)}",
            Modifier.testTag(tag), c.Muted, 11)
        FlowText("CVD  ${signedFlow(focus.cumulativeDelta)}", color = c.Accent, strong = true)
        FlowText("Delta  ${signedFlow(focus.delta)}", color = c.flowColor(focus.delta), strong = true)
        FlowText("成交量  ${focus.totalVolume}", color = c.Muted)
    }
}

/** Reuse the bubble plot's occupied slots, including its margins on a sparse tape. */
@Composable
internal fun BubbleDelta(
    modifier: Modifier, data: FlowView, win: FlowWindow, padX: Float, axis: Dp, markerMs: Long?, candleMode: Boolean = false,
    cursor: FlowCursor = remember { FlowCursor() },
    maximized: FlowPane? = null, toggle: (FlowPane) -> Unit = {},
) {
    val bars = data.analysis.bars
    if (win.count == 0 || win.end > bars.size) return
    val shown = bars.subList(win.start, win.end)
    val period = data.query.period.millis
    val c = TradingColors
    val cvd = LocalFlowNavigation.current?.bubbleCvd ?: remember(period, candleMode) { FlowScale() }
    val delta = LocalFlowNavigation.current?.bubbleDelta ?: remember(period) { FlowScale() }
    // Anchor by bar time so an earlier page can be inserted without moving the selected trade.
    var selected by remember(period, markerMs) { mutableStateOf(markerMs?.let { it.floorDiv(period) * period }) }
    fun select(time: Long) { selected = if (selected == time) null else time }
    val pinned = shown.indexOfFirst { it.timeMs == selected }.takeIf { it >= 0 }
    val track = win.axis(padX)
    val hovered by remember(cursor, track) { derivedStateOf { cursor.point?.let { track.index(it.x) } } }
    // A deliberate selection survives a backfill, toolbar hover and a return to the live edge.
    // Tapping the same slot again releases it and restores pointer tracking.
    val index = pinned ?: hovered ?: shown.lastIndex
    val focus = shown[index]
    BoxWithConstraints(modifier.clipToBounds().background(c.Chart).testTag("flow-bubble-delta")) {
        val labels = ((maxWidth - axis) / 84.dp).toInt().coerceIn(1, shown.size)
        val ticks = List(labels) { it * shown.lastIndex / maxOf(1, labels - 1) }
        Column(Modifier.fillMaxSize()) {
            if (maximized != null || !flowStudies().allFolded) {
                DividerLine()
                Row(Modifier.fillMaxWidth().height(26.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    DeltaReadout(focus, Modifier.weight(1f), "flow-bubble-delta-focus")
                    if (!cvd.auto || !delta.auto) {
                        FlowText("自动", Modifier.testTag("flow-bubble-delta-auto").clickable {
                            cvd.reset()
                            delta.reset()
                        }.padding(horizontal = 10.dp, vertical = 4.dp), c.Accent, 11, true)
                    }
                }
                DividerLine()
            }
            DeltaPanels(Modifier.weight(1f).fillMaxWidth(), shown, period, index, ticks, win, cvd, delta,
                axis, ::select, padX, "flow-bubble", cursor, maximized, toggle,
                if (candleMode && data.cvd.size == bars.size) data.cvd.subList(win.start, win.end) else emptyList())
            if (maximized != null) {
                val zone = LocalOrderFlowTimeZone.current
                Box(Modifier.fillMaxWidth().padding(end = axis).height(24.dp).testTag("flow-study-time-axis")
                    .flowGestures(bottom = 24.dp,
                        onZoom = { factor, x, _ -> win.zoom(factor, ((x - padX) / (1f - padX * 2)).coerceIn(0f, 1f)) },
                        onValueZoom = { _, _ -> }, onPan = { _, _, _ -> }, onReset = { cvd.reset(); delta.reset() })) {
                    val w = (this@BoxWithConstraints.maxWidth - axis).coerceAtLeast(1.dp)
                    val label = minOf(w, 70.dp)
                    var edge = -label
                    for (i in ticks.distinct()) {
                        val x = (w * track.x(i) - label / 2).coerceIn(0.dp, w - label)
                        if (x < edge) continue
                        FlowText(zone.flowClock(shown[i].timeMs, period < 60_000),
                            Modifier.offset(x = x).width(label), c.Muted, 11)
                        edge = x + label
                    }
                }
            }
        }
    }
}

@Composable
internal fun DeltaChart(data: FlowView, indicators: FlowIndicators? = null, candleMode: Boolean = false) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    val bars = data.analysis.bars
    val period = data.query.period.millis
    val nav = LocalFlowNavigation.current?.delta ?: remember(period) { FlowTime(continuous = true) }
    val cvd = LocalFlowNavigation.current?.cvdScale ?: remember(period, candleMode) { FlowScale() }
    val delta = LocalFlowNavigation.current?.deltaScale ?: remember(period) { FlowScale() }
    val cursor = remember(period) { FlowCursor() }
    val studies = flowStudies()
    val maximized = studies.solo
    fun toggle(pane: FlowPane) {
        studies.solo = if (studies.solo == pane) null else pane
        cursor.point = null
    }
    var time by remember(period) { mutableStateOf<Long?>(null) }
    val list = rememberLazyListState()
    fun select(t: Long) { time = if (time == t) null else t }
    fun fit() { cvd.reset(); delta.reset() }
    fun reset() { nav.reset(); time = null; fit() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = if (maxWidth > 625.dp && maximized == null && !studies.isSolo(indicators)) 224.dp else 0.dp
        val axis = if (maxWidth < 420.dp) 60.dp else 74.dp
        val width = maxOf(1.dp, maxWidth - side - axis)
        val window = nav.window(bars.map { it.timeMs }, (width / 12.dp).toInt().coerceAtLeast(6),
            maximum = com.unitrading.chart.maxVisibleCandleCount(with(androidx.compose.ui.platform.LocalDensity.current) { width.toPx() }).toInt())
        val shown = bars.subList(window.start, window.end)
        indicators?.visible(shown.first().timeMs, shown.last().timeMs)
        if (indicators != null && studies.isSolo(indicators)) {
            indicators.indicesFor(shown, period)?.let { indices ->
                FlowPanes(indicators, indices, Modifier.fillMaxSize(), axis, window = window, cursor = cursor)
                return@BoxWithConstraints
            }
        }
        val pinned = shown.indexOfFirst { it.timeMs == time }.takeIf { it >= 0 }
        val index = pinned ?: shown.lastIndex
        val track = window.axis()
        val hovered by remember(cursor, track) { derivedStateOf { cursor.point?.let { track.index(it.x) } } }
        val focus = shown[index]
        val readoutIndex = pinned ?: hovered ?: index
        val labels = (width * (track.step * shown.size) / 80.dp).toInt().coerceIn(1, shown.size)
        val ticks = List(labels) { i -> ((i + .5f) * shown.size / labels).toInt() }
        val plotHeight = (maxHeight - 68.dp).coerceAtLeast(0.dp)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    DeltaReadout(shown[readoutIndex], Modifier.weight(1f), "flow-delta-focus")
                    if (!studies.cvd) FlowChip("+ CVD", false, "flow-reopen-cvd") { studies.visible(FlowPane.CVD, true) }
                    if (!studies.delta) FlowChip("+ Delta", false, "flow-reopen-delta") { studies.visible(FlowPane.DELTA, true) }
                    if (!window.following) FlowChip("最新", false, "flow-delta-latest") {
                        nav.latest()
                        time = null
                        fit()
                    }
                    FlowChip("自动", cvd.auto && delta.auto, "flow-delta-auto", ::fit)
                    FlowChip("重置", false, "flow-delta-reset", ::reset)
                }
                DividerLine()
                DeltaPanels(Modifier.weight(1f).fillMaxWidth().testTag("flow-delta-chart"), shown, period, readoutIndex,
                    ticks, window, cvd, delta, axis, ::select, 0f, "flow", cursor, maximized, ::toggle,
                    if (candleMode && data.cvd.size == bars.size) data.cvd.subList(window.start, window.end) else emptyList())
                if (maximized == null && indicators != null && indicators.panes.isNotEmpty()) {
                    indicators.indicesFor(shown, period)?.let { indices ->
                        val height = studies.height(indicators, minOf(plotHeight * .50f, maxOf(72.dp, plotHeight * .4f)), studyBarHeight())
                        FlowPanes(indicators, indices, Modifier.fillMaxWidth().height(height),
                            axis, window = window, readoutIndex = indices.first + index, cursor = cursor)
                    }
                }
                DividerLine()
                Row(Modifier.fillMaxWidth().height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).fillMaxHeight().testTag("flow-delta-time-axis").flowGestures(
                        bottom = 28.dp,
                        onZoom = { factor, x, _ -> window.zoom(factor, x) },
                        onValueZoom = { _, _ -> },
                        onPan = { dx, _, _ -> window.pan(dx) },
                        onReset = ::reset,
                    ), contentAlignment = Alignment.CenterStart) {
                        val labelWidth = minOf(width, 66.dp)
                        for (i in ticks) {
                            val left = (width * track.x(i) - labelWidth / 2).coerceIn(0.dp, width - labelWidth)
                            FlowText(timeZone.flowClock(shown[i].timeMs, seconds = period < 60_000),
                                Modifier.offset(x = left).width(labelWidth), c.Muted, 11)
                        }
                        hovered?.let { i ->
                            val w = minOf(76.dp, width)
                            val x = (width * track.x(i) - w / 2).coerceIn(0.dp, width - w)
                            FlowText(timeZone.flowClock(shown[i].timeMs, seconds = period < 60_000),
                                Modifier.offset(x = x).width(w).background(c.Ink).padding(vertical = 3.dp), c.Chart, 11)
                        }
                    }
                    FlowText(timeZone.flowOffset(focus.timeMs), Modifier.width(axis), c.Muted, 11)
                }
            }
            if (side > 0.dp) {
                LaunchedEffect(focus.timeMs) {
                    val row = bars.lastIndex - window.start - index
                    if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) list.scrollToItem(row)
                }
                Column(Modifier.width(side).fillMaxHeight().background(c.Surface)) {
                    Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (label in listOf("时间", "Delta", "CVD")) FlowText(label, Modifier.weight(1f), c.Muted, 11)
                    }
                    DividerLine()
                    LazyColumn(state = list) {
                        itemsIndexed(bars.asReversed(), key = { _, b -> b.timeMs }) { row, b ->
                            Row(Modifier.fillMaxWidth().height(32.dp).background(if (b.timeMs == focus.timeMs) c.Selection else c.Surface)
                                .testTag("flow-delta-row-$row").clickable {
                                    val i = bars.lastIndex - row
                                    if (i !in window.start until window.end) {
                                        window.center(i)
                                        time = b.timeMs
                                    } else select(b.timeMs)
                                }, verticalAlignment = Alignment.CenterVertically) {
                                FlowText(timeZone.flowClock(b.timeMs), Modifier.weight(1f), c.Muted, 11)
                                FlowText(signedFlow(b.delta), Modifier.weight(1f), c.flowColor(b.delta))
                                FlowText(signedFlow(b.cumulativeDelta), Modifier.weight(1f), c.Accent)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal enum class FlowPane { PRICE, CVD, DELTA }

@Composable
internal fun RestoreFlowPane(modifier: Modifier, restore: () -> Unit) {
    ActionIcon(AppIcons.FullscreenExit, "还原图表面板", "flow-restore-pane",
        modifier.size(28.dp).background(TradingColors.Surface), iconSize = 18.dp, onClick = restore)
}

/** Both studies keep their own value scale and share the price chart's live viewport. */
@Composable
private fun DeltaPanels(
    modifier: Modifier, shown: List<FootprintBar>, period: Long, index: Int, ticks: List<Int>,
    window: FlowWindow, cvd: FlowScale, delta: FlowScale, axis: Dp, select: (Long) -> Unit,
    pad: Float, tag: String, cursor: FlowCursor, maximized: FlowPane?, toggle: (FlowPane) -> Unit,
    candles: List<Candle>,
) {
    val studies = flowStudies()
    val compact = studyBarHeight()
    BoxWithConstraints(modifier) {
        val showCvd = studies.cvd && maximized != FlowPane.DELTA
        val showDelta = studies.delta && maximized != FlowPane.CVD
        val foldCvd = maximized == null && studies.isFolded(FlowPane.CVD)
        val foldDelta = maximized == null && studies.isFolded(FlowPane.DELTA)
        val both = showCvd && showDelta
        val handle = if (both && !foldCvd && !foldDelta && maxHeight >= 94.dp) PANEL_DIVIDER.dp else 0.dp
        val free = (maxHeight - handle).coerceAtLeast(1.dp)
        val minimum = minOf(40.dp, free * .33f)
        val row = minOf(compact, if (both) free * .5f else free)
        val top = when {
            !showCvd -> 0.dp
            foldCvd -> row
            !showDelta -> free
            foldDelta -> free - row
            else -> (free * studies.split).coerceIn(minimum, free - minimum)
        }
        @Composable fun panel(kind: FlowPane, height: Dp) {
            val isCvd = kind == FlowPane.CVD
            val folded = if (isCvd) foldCvd else foldDelta
            val name = if (isCvd) "CVD" else "Delta"
            val prefix = "$tag-${name.lowercase()}"
            Box(Modifier.fillMaxWidth().height(height).clipToBounds()) {
                val value = if (isCvd) shown[index].cumulativeDelta else shown[index].delta
                val valueColor = if (isCvd) TradingColors.Accent else TradingColors.flowColor(value)
                if (folded) FoldedStudy(name, prefix, value, valueColor)
                else {
                    DeltaPane(Modifier.fillMaxSize(), shown, period, index, ticks, window,
                        if (isCvd) cvd else delta, axis, isCvd, select, pad, tag,
                        if (isCvd) candles else emptyList(), cursor) { toggle(kind) }
                    StudyReadout(name, prefix, value, valueColor, Modifier.align(Alignment.TopStart)
                        .padding(top = 4.dp, end = axis).background(TradingColors.Chart.copy(alpha = .88f))
                        .padding(horizontal = 4.dp))
                }
                StudyButtons(name, prefix, folded, maximized == kind, Modifier.align(Alignment.TopEnd),
                    restoreTag = "flow-restore-pane",
                    fold = {
                        if (maximized != null) { toggle(kind); studies.collapsed[kind.name] = true }
                        else studies.toggle(kind.name)
                        cursor.point = null
                    }, maximize = { toggle(kind) }, remove = {
                        studies.visible(kind, false)
                        cursor.point = null
                    })
            }
        }
        Column(Modifier.fillMaxSize()) {
            if (showCvd) panel(FlowPane.CVD, top)
            if (handle > 0.dp) PanelResizeHandle("CVD 高度", "$tag-cvd-resize", horizontal = false,
                dimension = PanelDimension(top.value, minimum.value, (free - minimum).value), direction = 1f,
                onChange = { studies.split = it / free.value }, onFinish = {}, onReset = { studies.split = .623f })
            if (showDelta) panel(FlowPane.DELTA, if (foldDelta) row else free - top)
            if (!showCvd && !showDelta) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                FlowChip("恢复 CVD 和 Delta", false, "flow-restore-delta") { studies.restore() }
            }
        }
    }
}
