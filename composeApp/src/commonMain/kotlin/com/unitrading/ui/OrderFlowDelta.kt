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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.FootprintBar
import kotlin.math.roundToLong

// Both CVD displays use actual cumulative values. A missing interval breaks the stroke AND its fill.
private fun DrawScope.drawCvd(
    bars: List<FootprintBar>, period: Long, highlight: Int, color: Color, y: (Long) -> Float,
) {
    val step = size.width / bars.size
    fun x(i: Int) = (i + .5f) * step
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

@Composable
internal fun CvdLine(bars: List<FootprintBar>, modifier: Modifier, period: Long) {
    if (bars.isEmpty()) return
    val c = TradingColors
    val min = bars.minOf { it.cumulativeDelta }.toDouble()
    val max = bars.maxOf { it.cumulativeDelta }.toDouble()
    Canvas(modifier.clipToBounds()) {
        drawCvd(bars, period, bars.lastIndex, c.Accent) { v ->
            if (max == min) center.y else size.height * (.91 - .82 * (v - min) / (max - min)).toFloat()
        }
    }
}

private fun FlowScale.deltaRange(bars: List<FootprintBar>, cvd: Boolean): FlowRange {
    // Delta bars always include their zero baseline in auto mode. CVD can be far away from zero.
    val low = if (cvd) bars.minOf { it.cumulativeDelta } else minOf(0L, bars.minOf { it.delta })
    val high = if (cvd) bars.maxOf { it.cumulativeDelta } else maxOf(0L, bars.maxOf { it.delta })
    val pad = maxOf(2.0, (high.toDouble() - low) * .12)
    return range(low - pad, high + pad)
}

@Composable
private fun DeltaPane(
    modifier: Modifier, bars: List<FootprintBar>, period: Long, index: Int, timeTicks: List<Int>,
    window: FlowWindow, scale: FlowScale, axis: Dp, cvd: Boolean, select: (Long) -> Unit,
) {
    val c = TradingColors
    val name = if (cvd) "cvd" else "delta"
    val range = scale.deltaRange(bars, cvd)
    val tap by rememberUpdatedState<(Float) -> Unit> { fraction ->
        select(bars[(fraction * bars.size).toInt().coerceIn(bars.indices)].timeMs)
    }
    BoxWithConstraints(modifier.flowGestures(
        right = axis,
        onZoom = { factor, x, _ -> window.zoom(factor, x) },
        onValueZoom = range::zoom,
        onPan = { dx, dy, _ ->
            window.pan(dx)
            if (!scale.auto) range.pan(dy)
        },
        onReset = scale::reset,
    )) {
        val height = maxHeight
        val ticks = range.ticks((height / 42.dp).toInt().coerceIn(1, 20))
            .ifEmpty { listOf(((range.low + range.high) * .5).roundToLong()) }
        Row(Modifier.fillMaxSize()) {
            Canvas(Modifier.weight(1f).fillMaxHeight().clipToBounds().testTag("flow-$name-plot")
                .pointerInput(Unit) {
                    detectTapGestures { at -> if (size.width > 0) tap(at.x / size.width) }
                }) {
                fun y(v: Long) = size.height * range.fraction(v)
                val step = size.width / bars.size
                fun x(i: Int) = step * (i + .5f)
                for (v in ticks) drawLine(c.Grid, Offset(0f, y(v)), Offset(size.width, y(v)))
                for (i in timeTicks) drawLine(c.Grid, Offset(x(i), 0f), Offset(x(i), size.height))
                drawLine(c.Accent.copy(.55f), Offset(x(index), 0f), Offset(x(index), size.height), 1.dp.toPx())
                if (cvd) drawCvd(bars, period, index, c.Accent, ::y)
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
            Box(Modifier.width(axis - 1.dp).fillMaxHeight().clipToBounds().testTag("flow-$name-axis")) {
                for (v in ticks) {
                    val top = (height * range.fraction(v) - 8.dp).coerceIn(0.dp, maxOf(0.dp, height - 16.dp))
                    FlowText(v.toString(), Modifier.fillMaxWidth().offset(y = top), c.Muted, 11)
                }
            }
        }
    }
}

@Composable
internal fun DeltaChart(data: FlowView, indicators: FlowIndicators? = null) {
    val c = TradingColors
    val bars = data.analysis.bars
    val period = data.query.period.millis
    val nav = remember(period) { FlowTime() }
    val cvd = remember(period) { FlowScale() }
    val delta = remember(period) { FlowScale() }
    var time by remember(period) { mutableStateOf<Long?>(null) }
    val list = rememberLazyListState()
    fun select(t: Long) { time = if (time == t) null else t }
    fun fit() { cvd.reset(); delta.reset() }
    fun reset() { nav.reset(); time = null; fit() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = if (maxWidth > 625.dp) 224.dp else 0.dp
        val axis = if (maxWidth < 420.dp) 60.dp else 74.dp
        val width = maxOf(1.dp, maxWidth - side - axis)
        val window = nav.window(bars.map { it.timeMs }, (width / 12.dp).toInt().coerceAtLeast(6))
        val shown = bars.subList(window.start, window.end)
        indicators?.visible(shown.first().timeMs, shown.last().timeMs)
        val index = shown.indexOfFirst { it.timeMs == time }.takeIf { it >= 0 } ?: shown.lastIndex
        val focus = shown[index]
        val labels = (width / 80.dp).toInt().coerceIn(1, shown.size)
        val ticks = List(labels) { i -> ((i + .5f) * shown.size / labels).toInt() }
        val plotHeight = (maxHeight - 68.dp).coerceAtLeast(0.dp)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        FlowText(quoteTime(focus.timeMs) + " UTC", Modifier.testTag("flow-delta-focus"), c.Muted, 11)
                        FlowText("CVD  ${signedFlow(focus.cumulativeDelta)}", color = c.Accent, strong = true)
                        FlowText("Delta  ${signedFlow(focus.delta)}", color = c.flowColor(focus.delta), strong = true)
                        FlowText("成交量  ${focus.totalVolume}", color = c.Muted)
                    }
                    if (!window.following) FlowChip("最新", false, "flow-delta-latest") {
                        nav.latest()
                        time = null
                        fit()
                    }
                    FlowChip("自动", cvd.auto && delta.auto, "flow-delta-auto", ::fit)
                    FlowChip("重置", false, "flow-delta-reset", ::reset)
                }
                DividerLine()
                Column(Modifier.weight(1f).fillMaxWidth().testTag("flow-delta-chart")) {
                    DeltaPane(Modifier.weight(1.65f).fillMaxWidth(), shown, period, index, ticks, window, cvd, axis, true, ::select)
                    DividerLine()
                    DeltaPane(Modifier.weight(1f).fillMaxWidth(), shown, period, index, ticks, window, delta, axis, false, ::select)
                }
                if (indicators != null && indicators.panes.isNotEmpty()) {
                    indicators.indicesFor(shown, period)?.let { indices ->
                        val height = minOf(126.dp * indicators.panes.size, plotHeight * .50f, maxOf(72.dp, plotHeight * .4f))
                        FlowPanes(indicators, indices, Modifier.fillMaxWidth().height(height),
                            axis, window = window, readoutIndex = indices.first + index)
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
                            val left = (width * ((i + .5f) / shown.size) - labelWidth / 2).coerceIn(0.dp, width - labelWidth)
                            FlowText(quoteTime(shown[i].timeMs).take(if (period < 60_000) 8 else 5),
                                Modifier.offset(x = left).width(labelWidth), c.Muted, 11)
                        }
                    }
                    FlowText("UTC", Modifier.width(axis), c.Muted, 11)
                }
            }
            if (side > 0.dp) {
                LaunchedEffect(focus.timeMs) {
                    val row = bars.lastIndex - window.start - index
                    if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) list.scrollToItem(row)
                }
                Column(Modifier.width(side).fillMaxHeight().background(c.Surface)) {
                    Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (label in listOf("时间 UTC", "Delta", "CVD")) FlowText(label, Modifier.weight(1f), c.Muted, 11)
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
                                FlowText(quoteTime(b.timeMs), Modifier.weight(1f), c.Muted, 11)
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
