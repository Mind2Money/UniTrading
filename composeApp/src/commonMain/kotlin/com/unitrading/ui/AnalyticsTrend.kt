package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.formatFixed
import kotlinx.datetime.LocalDate
import kotlin.math.*

/** The input is the same ordered, daily net in micros used by AccountAnalyticsPage. */
@Composable
internal fun AnalyticsTrend(
    days: List<Pair<LocalDate, Long?>>,
    cumulative: Boolean,
    onCumulative: (Boolean) -> Unit,
    currency: String,
    modifier: Modifier = Modifier,
) {
    val colors = TradingColors
    val values = remember(days, cumulative) {
        // Keep PnlPlot's known-only running total. Null days break the curve and never add zero.
        val daily = days.map { it.second?.div(1_000_000.0) }
        var running = 0.0
        if (cumulative) listOf<Double?>(0.0) + daily.map { value -> value?.let { running += it; running } }
        else daily
    }
    Surface(modifier.fillMaxWidth().testTag("analytics-trend"), shape = RoundedCornerShape(10.dp),
        color = colors.Surface, border = BorderStroke(1.dp, colors.Border)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(reviewText("盈亏走势", "P&L trend") + " · " + currency, Modifier.weight(1f),
                    color = colors.Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(Modifier.background(colors.Shell, RoundedCornerShape(7.dp)).padding(3.dp).selectableGroup()) {
                    for (total in listOf(true, false)) {
                        val selected = cumulative == total
                        Box(Modifier.clip(RoundedCornerShape(5.dp))
                            .background(if (selected) colors.Selection else colors.Shell)
                            .testTag(if (total) "analytics-cumulative" else "analytics-daily")
                            .selectable(selected, role = Role.Tab, onClick = { onCumulative(total) })
                            .heightIn(min = 28.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                            Text(if (total) reviewText("累计", "Total") else reviewText("每日", "Daily"),
                                color = if (selected) colors.Accent else colors.Muted,
                                fontSize = 12.sp, maxLines = 1, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            val plot = Modifier.fillMaxWidth().weight(1f)
            if (days.none { it.second != null }) {
                Box(plot, contentAlignment = Alignment.Center) {
                    Text(reviewText("暂无已知盈亏数据", "No known P&L yet"), color = colors.Muted, fontSize = 13.sp)
                }
            } else {
                TrendPlot(days, values, cumulative, plot)
            }
        }
    }
}

@Composable
private fun TrendPlot(
    days: List<Pair<LocalDate, Long?>>,
    values: List<Double?>,
    cumulative: Boolean,
    modifier: Modifier,
) {
    val colors = TradingColors
    val measurer = rememberTextMeasurer()
    val axis = TextStyle(color = colors.Muted, fontSize = 10.sp, fontFeatureSettings = "tnum")
    val description = if (cumulative) reviewText("已知平仓累计盈亏曲线", "Cumulative known closed P&L")
        else reviewText("已知每日净盈亏柱状图", "Known daily net P&L")
    Canvas(modifier.semantics { contentDescription = description }) {
        val dateHeight = measurer.measure("00/00", axis).size.height.toFloat()
        val top = dateHeight / 2 + 1.dp.toPx()
        val bottom = size.height - dateHeight - 12.dp.toPx()
        val right = size.width - 7.dp.toPx()
        if (bottom - top < dateHeight || right <= 0f) return@Canvas

        // Round only the grid boundaries. The plotted points always use the original daily values.
        val min = minOf(0.0, values.filterNotNull().min())
        val max = maxOf(0.0, values.filterNotNull().max())
        val tickCount = ((bottom - top) / (dateHeight * 2.2f)).toInt().coerceIn(2, 5)
        val rawStep = (max - min).coerceAtLeast(1.0) / tickCount
        val unit = 10.0.pow(floor(log10(rawStep)))
        val step = listOf(1.0, 1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0)
            .firstOrNull { it * unit >= rawStep }?.times(unit) ?: unit * 10
        val lo = floor(min / step).toInt()
        val hi = maxOf(lo + 1, ceil(max / step).toInt())
        val labels = (lo..hi).map { measurer.measure(trendTick(it * step), axis) }
        val left = labels.maxOf { it.size.width } + 10.dp.toPx()
        val width = right - left
        if (width <= 0f) return@Canvas
        fun y(v: Double) = top + ((hi - v / step) * (bottom - top) / (hi - lo)).toFloat()
        val zero = y(0.0)
        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()))
        val dense = (bottom - top) / (hi - lo) < dateHeight
        (lo..hi).forEach { index ->
            val lineY = y(index * step)
            val label = labels[index - lo]
            if (!dense || index == lo || index == hi) {
                drawText(label, topLeft = Offset(left - 9.dp.toPx() - label.size.width, lineY - label.size.height / 2f))
            }
            drawLine(if (index == 0) colors.Muted.copy(alpha = .48f) else colors.Border,
                Offset(left, lineY), Offset(right, lineY), pathEffect = if (index == 0) null else dash)
        }

        val slot = width / days.size
        fun dayX(i: Int) = left + (i + if (cumulative) 1f else .5f) * slot
        if (cumulative) {
            val points = values.mapIndexed { i, value -> value?.let { Offset(left + slot * i, y(it)) } }
            drawTrendLine(points, zero, top, bottom, colors)
        } else {
            val barWidth = (slot * .59f).coerceIn(1f, 34.dp.toPx().coerceAtLeast(1f))
            values.forEachIndexed { index, value ->
                if (value != null) {
                    val end = y(value)
                    drawRect(if (value >= 0) colors.Profit else colors.Loss,
                        Offset(dayX(index) - barWidth / 2, minOf(zero, end)), Size(barWidth, abs(end - zero)))
                }
            }
        }

        val oneYear = days.first().first.year == days.last().first.year
        val sample = if (oneYear) "00/00" else "0000-00-00"
        val spacing = measurer.measure(sample, axis).size.width + 16.dp.toPx()
        val count = ((width - slot) / spacing).toInt().plus(1).coerceIn(1, minOf(days.size, 7))
        repeat(count) { tick ->
            val index = if (count == 1) days.lastIndex else (tick.toDouble() * days.lastIndex / (count - 1)).roundToInt()
            val date = days[index].first.toString()
            val text = measurer.measure(if (oneYear) date.takeLast(5).replace('-', '/') else date, axis)
            val x = (dayX(index) - text.size.width / 2f).coerceIn(0f, (size.width - text.size.width).coerceAtLeast(0f))
            drawText(text, topLeft = Offset(x, size.height - text.size.height))
        }
    }
}

private fun trendTick(value: Double): String {
    val (scale, suffix) = when {
        abs(value) >= 1e12 -> 1e12 to "T"
        abs(value) >= 1e9 -> 1e9 to "B"
        abs(value) >= 1e6 -> 1e6 to "M"
        abs(value) >= 1e3 -> 1e3 to "k"
        else -> 1.0 to ""
    }
    return formatFixed((value / scale * 100).roundToLong(), 2).trimEnd('0').trimEnd('.') + suffix
}

private fun DrawScope.drawTrendLine(
    points: List<Offset?>, zero: Float, top: Float, bottom: Float, colors: TradingPalette,
) {
    val accent = colors.Accent
    val wash = Brush.verticalGradient(
        listOf(accent.copy(alpha = .28f), accent.copy(alpha = .025f)), startY = top, endY = bottom)
    val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val path = Path()
    var start: Offset? = null
    points.forEachIndexed { i, point ->
        if (point == null) return@forEachIndexed
        if (start == null) {
            start = point
            path.moveTo(point.x, point.y)
        } else path.lineTo(point.x, point.y)
        if (points.getOrNull(i + 1) == null) {
            val first = start
            if (first == point) drawCircle(accent, 2.dp.toPx(), point) else {
                drawPath(path, accent, style = stroke)
                path.lineTo(point.x, zero)
                path.lineTo(first.x, zero)
                path.close()
                drawPath(path, wash)
            }
            start = null
            path.reset()
        }
    }
    points.lastOrNull()?.let { last ->
        drawCircle(accent.copy(alpha = .18f), 7.dp.toPx(), last)
        drawCircle(colors.Surface, 4.dp.toPx(), last)
        drawCircle(accent, 3.dp.toPx(), last)
    }
}
