package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.FootprintBar
import kotlin.math.abs

@Composable
internal fun CvdLine(bars: List<FootprintBar>, modifier: Modifier, highlight: Int = -1) {
    val c = TradingColors
    val min = bars.minOf { it.cumulativeDelta }
    val max = bars.maxOf { it.cumulativeDelta }
    Canvas(modifier) {
        val w = size.width / bars.size
        fun x(i: Int) = (i + .5f) * w
        fun y(v: Long) = if (max == min) center.y else size.height * (.91f - .82f * (v - min) / (max - min))
        val line = Path()
        bars.forEachIndexed { i, bar ->
            if (i == 0) line.moveTo(x(i), y(bar.cumulativeDelta)) else line.lineTo(x(i), y(bar.cumulativeDelta))
        }
        drawPath(line, c.Accent, style = Stroke(2.dp.toPx()))
        line.lineTo(x(bars.lastIndex), size.height)
        line.lineTo(x(0), size.height)
        line.close()
        drawPath(line, Brush.verticalGradient(listOf(c.Accent.copy(.26f), Color.Transparent)))
        val i = if (highlight in bars.indices) highlight else bars.lastIndex
        drawCircle(c.Accent, 3.dp.toPx(), Offset(x(i), y(bars[i].cumulativeDelta)))
    }
}

@Composable
internal fun DeltaChart(data: FlowView) {
    val c = TradingColors
    val bars = data.analysis.bars
    var time by remember { mutableStateOf<Long?>(null) }
    val index = bars.indexOfFirst { it.timeMs == time }.takeIf { it >= 0 } ?: bars.lastIndex
    val focus = bars[index]
    val latest by rememberUpdatedState(bars)
    val list = rememberLazyListState()
    val peak = bars.maxOf { abs(it.delta) }.coerceAtLeast(1L)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > 625.dp
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Row(Modifier.fillMaxWidth().height(32.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    FlowText(quoteTime(focus.timeMs) + " UTC", color = c.Muted, size = 11)
                    FlowText("CVD  ${signedFlow(focus.cumulativeDelta)}", color = c.Accent, strong = true)
                    FlowText("Delta  ${signedFlow(focus.delta)}", color = c.flowColor(focus.delta), strong = true)
                    FlowText("成交量  ${focus.totalVolume}", color = c.Muted)
                }
                Box(Modifier.weight(1f).fillMaxWidth().testTag("flow-delta-chart").pointerInput(Unit) {
                    detectTapGestures { p ->
                        val rows = latest
                        val i = (p.x * rows.size / size.width).toInt().coerceIn(rows.indices)
                        time = if (time == rows[i].timeMs) null else rows[i].timeMs
                    }
                }) {
                    Canvas(Modifier.fillMaxSize()) {
                        for (i in 0..6) {
                            val y = size.height * i / 6
                            drawLine(c.Grid, Offset(0f, y), Offset(size.width, y))
                            val x = size.width * i / 6
                            drawLine(c.Grid, Offset(x, 0f), Offset(x, size.height))
                        }
                        val x = (index + .5f) * size.width / bars.size
                        drawLine(c.Accent.copy(.55f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    }
                    Column {
                        CvdLine(bars, Modifier.fillMaxWidth().weight(1.65f), index)
                        DividerLine()
                        Canvas(Modifier.fillMaxWidth().weight(1f)) {
                            drawLine(c.Border, Offset(0f, center.y), Offset(size.width, center.y))
                            val step = size.width / bars.size
                            bars.forEachIndexed { i, b ->
                                val x = step * (i + .5f)
                                val y = center.y * (1f - .9f * b.delta / peak)
                                drawLine(c.flowColor(b.delta).copy(if (index == i) 1f else .77f), Offset(x, center.y),
                                    Offset(x, y), (step * .65f).coerceAtMost(30.dp.toPx()))
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().height(27.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    val count = minOf(bars.size, if (this@BoxWithConstraints.maxWidth < 420.dp) 3 else 5)
                    repeat(count) { i ->
                        FlowText(quoteTime(bars[i * bars.lastIndex / maxOf(1, count - 1)].timeMs), color = c.Muted, size = 11)
                    }
                }
            }
            if (wide) {
                LaunchedEffect(time) { list.scrollToItem(bars.lastIndex - index) }
                Column(Modifier.width(224.dp).fillMaxHeight().background(c.Surface)) {
                    Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (label in listOf("时间 UTC", "Delta", "CVD")) FlowText(label, Modifier.weight(1f), c.Muted, 11)
                    }
                    LazyColumn(state = list) {
                        items(bars.asReversed(), key = { it.timeMs }) { b ->
                            Row(Modifier.fillMaxWidth().height(32.dp).background(if (b.timeMs == focus.timeMs) c.Selection else c.Surface)
                                .clickable { time = if (time == b.timeMs) null else b.timeMs }, verticalAlignment = Alignment.CenterVertically) {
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
