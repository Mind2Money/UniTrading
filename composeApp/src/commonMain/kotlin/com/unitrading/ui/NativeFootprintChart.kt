package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.*
import com.unitrading.chart.dateTime
import com.unitrading.ui.LocalizedText as Text
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private data class Pick(val start: Long, val price: Long)
private fun percent(value: Double): String {
    val n = (value * 10).roundToLong()
    return (if (n > 0) "+" else "") + formatFixed(n, 1) + "%"
}

private fun FootprintBar.label(frame: Timeframe) = when {
    frame.isDaily -> dateTime(timeMs).take(10)
    frame.isSeconds -> quoteTime(timeMs)
    else -> quoteTime(timeMs).take(5)
}

/** A single scroll position for the time axis, tape-derived candles, footprint and statistics.
 * Draw only visible columns and use lazy price rows so a thin market never creates a dense matrix. */
@Composable
internal fun NativeFootprintChart(
    bars: List<FootprintBar>, instrument: Instrument, frame: Timeframe, mode: ImbalanceMode, modifier: Modifier,
) {
    if (bars.isEmpty()) return
    val colors = TradingColors
    val language = LocalLanguage.current
    val prices = remember(bars) { bars.flatMap { bar -> bar.levels.map { it.price } }.distinct().sortedDescending() }
    val scroll = rememberScrollState()
    val measurer = rememberTextMeasurer(cacheSize = 512)
    val textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    var picked by remember { mutableStateOf<Pick?>(null) }
    val selectedBar = bars.find { it.timeMs == picked?.start }
    val selectedLevel = selectedBar?.levels?.indexOfFirst { it.price == picked?.price } ?: -1
    val times = remember(bars) { bars.map { it.label(frame) } }
    BoxWithConstraints(modifier.testTag("orderflow-footprint")) {
        val compact = maxHeight < 218.dp
        val axis = if (maxWidth < 360.dp) 76.dp else 90.dp
        val available = (maxWidth - axis).coerceAtLeast(120.dp)
        val visible = (available / 160.dp).roundToInt().coerceIn(1, (available / 120.dp).toInt())
        val column = available / visible
        val stats = when {
            maxHeight < 150.dp -> listOf("Delta")
            compact -> listOf("Delta", "CVD")
            else -> listOf("成交量", "Delta", "CVD", "Delta %")
        }
        val bodyHeight = maxHeight - (if (compact) 24.dp else 62.dp) - 23.dp * stats.size - 1.dp
        val rowHeight = (bodyHeight / prices.size).coerceIn(26.dp, 46.dp)
        val columns = ChartColumns(column, scroll, bars.size, measurer, textStyle)
        Column(Modifier.fillMaxSize().background(colors.Chart)) {
            if (!compact || selectedLevel >= 0) {
                Row(Modifier.fillMaxWidth().height(32.dp).horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (selectedBar != null && selectedLevel >= 0) {
                        val level = selectedBar.levels[selectedLevel]
                        val ratio = percent(100 * selectedBar.imbalance(selectedLevel, mode))
                        TextButton({ picked = null }, Modifier.testTag("flow-clear-pick"), contentPadding = PaddingValues(0.dp)) {
                            Text("收起详情", style = MaterialTheme.typography.labelSmall)
                        }
                        Text("${selectedBar.label(frame)}  ${instrument.formatPrice(level.price)}   " +
                            "${level.sellVolume} × ${level.buyVolume}  ·  ${language.render("失衡")} $ratio  ·  " +
                            "${language.render("成交量")} ${level.totalVolume}  ·  ? ${level.unknownVolume}",
                            Modifier.testTag("flow-cell-details"), style = MaterialTheme.typography.labelSmall)
                    } else {
                        Text("Bid × Ask", style = MaterialTheme.typography.labelMedium, color = colors.Ink)
                        Text("● " + language.render("卖方占优"), color = colors.Loss, style = MaterialTheme.typography.labelSmall)
                        Text("● " + language.render("买方占优"), color = colors.Profit, style = MaterialTheme.typography.labelSmall)
                        Text("━ POC", color = colors.Caution, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            with(columns) {
                Row(Modifier.fillMaxWidth().height(if (compact) 24.dp else 30.dp).background(colors.Raised)) {
                    AxisLabel("价格", axis, Modifier.testTag("orderflow-price-header"))
                    strip(Modifier.weight(1f).testTag("orderflow-footprint-bars")) { index, x, width ->
                        label(times[index], x + width / 2, size.height / 2, width, colors.Muted)
                    }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("orderflow-footprint-prices")) {
                    items(prices.size, key = { prices[it] }) { i ->
                        val price = prices[i]
                        val gap = i > 0 && prices[i - 1] - bars.first().levelWidth != price
                        Row(Modifier.fillMaxWidth().height(rowHeight)) {
                            AxisLabel(instrument.formatPrice(price), axis, Modifier.testTag("orderflow-footprint-price-$price"))
                            strip(Modifier.weight(1f).testTag("flow-cells-$price"), onTap = { index ->
                                val bar = bars[index]
                                val next = Pick(bar.timeMs, price)
                                picked = next.takeIf { it != picked && bar.levels.binarySearchBy(price) { level -> level.price } >= 0 }
                            }) { index, x, width ->
                                val bar = bars[index]
                                val chosen = picked?.let { it.price == price && it.start == bar.timeMs } == true
                                drawLadder(bar, price, mode, colors, x, width, chosen, gap)
                            }
                        }
                    }
                }
                DividerLine()
                for (metric in stats) {
                    val values = remember(bars, metric) { bars.map { bar ->
                        when (metric) {
                            "成交量" -> bar.totalVolume.toString()
                            "Delta" -> signedFlow(bar.delta)
                            "CVD" -> signedFlow(bar.cumulativeDelta)
                            else -> percent(bar.deltaPercent)
                        }
                    } }
                    Row(Modifier.fillMaxWidth().height(23.dp).background(colors.Raised)) {
                        AxisLabel(metric, axis)
                        strip(Modifier.weight(1f).semantics {
                            contentDescription = "${language.render(metric)} ${values.last()}"
                        }) { index, x, width ->
                            val bar = bars[index]
                            val ink = when (metric) {
                                "成交量" -> colors.Ink
                                "CVD" -> colors.pnl(bar.cumulativeDelta)
                                else -> colors.pnl(bar.delta)
                            }
                            drawRect(ink.copy(alpha = .075f), Offset(x + 1, 1f), Size(width - 2, size.height - 2))
                            label(values[index], x + width / 2, size.height / 2, width - 8, ink)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AxisLabel(value: String, width: Dp, modifier: Modifier = Modifier) {
    Box(modifier.width(width).fillMaxHeight().background(TradingColors.Raised), contentAlignment = Alignment.Center) {
        Text(value, color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1,
            fontFamily = FontFamily.Monospace)
    }
}

private class ChartColumns(
    val column: Dp, val scroll: ScrollState, val count: Int, val measurer: TextMeasurer, val style: TextStyle,
) {
    @Composable
    fun strip(modifier: Modifier, onTap: ((Int) -> Unit)? = null, draw: DrawScope.(Int, Float, Float) -> Unit) {
        val currentTap by rememberUpdatedState(onTap)
        Canvas(modifier.fillMaxHeight().horizontalScroll(scroll, reverseScrolling = true).width(column * count)
            .then(if (onTap != null) Modifier.pointerInput(column, count) {
                detectTapGestures { point ->
                    val index = (point.x * count / size.width).toInt()
                    if (index in 0 until count) currentTap?.invoke(index)
                }
            } else Modifier)) {
            val width = size.width / count
            val start = (scroll.maxValue - scroll.value).coerceAtLeast(0)
            val first = (start / width).toInt()
            val last = minOf(count - 1, ((start + scroll.viewportSize) / width).toInt())
            for (i in first..last) draw(i, i * width, width)
        }
    }

    fun DrawScope.label(text: String, x: Float, y: Float, maxWidth: Float, color: Color) {
        val layout = measurer.measure(text, style, softWrap = false)
        val factor = minOf(1f, maxWidth / layout.size.width, (size.height - 2) / layout.size.height)
        scale(factor, pivot = Offset(x, y)) {
            drawText(layout, color = color, topLeft = Offset(x - layout.size.width / 2f, y - layout.size.height / 2f))
        }
    }

    fun DrawScope.drawLadder(bar: FootprintBar, price: Long, mode: ImbalanceMode, colors: TradingPalette,
        x: Float, width: Float, chosen: Boolean, gap: Boolean) {
        val height = size.height
        val middle = height / 2
        val candle = bar.candle
        val bodyTop = maxOf(candle.open, candle.close)
        val bodyBottom = minOf(candle.open, candle.close)
        fun above(value: Long) = price <= Long.MAX_VALUE - bar.levelWidth && value >= price + bar.levelWidth
        val cx = x + width * .07f
        val tint = if (candle.close >= candle.open) colors.Up else colors.Down
        if (candle.high >= price && !above(candle.low)) {
            drawLine(tint, Offset(cx, if (above(candle.high)) 0f else middle),
                Offset(cx, if (candle.low < price) height else middle), 1.dp.toPx())
        }
        if (bodyTop >= price && !above(bodyBottom)) {
            val from = if (above(bodyTop)) 0f else middle - 1.dp.toPx()
            val to = if (bodyBottom < price) height else middle + 1.dp.toPx()
            drawRect(tint, Offset(cx - width * .022f, from), Size(width * .044f, to - from))
        }
        val edge = x + width
        drawLine(colors.Border, Offset(edge, 0f), Offset(edge, height))
        if (gap) drawLine(colors.Muted.copy(alpha = .5f), Offset(x, 0f), Offset(edge, 0f))
        val row = bar.levels.binarySearchBy(price) { it.price }
        if (row < 0) return
        val level = bar.levels[row]
        val ratio = bar.imbalance(row, mode)
        val fill = when {
            ratio > 0 -> colors.Loss
            ratio < 0 -> colors.Profit
            else -> colors.Muted
        }
        val cell = Offset(x + width * .13f, 1f)
        val area = Size(width * .59f, height - 2)
        drawRect(fill.copy(alpha = .065f + .32f * abs(ratio).toFloat()), cell, area)
        val poc = level.price == bar.pointOfControl.price
        if (poc || chosen) drawRect(if (chosen) colors.Accent else colors.Caution, cell, area, style = Stroke(1.5.dp.toPx()))
        val center = cell.x + area.width / 2
        val unknown = if (level.unknownVolume > 0) " ?" else ""
        label("${level.sellVolume} × ${level.buyVolume}$unknown", center, middle, area.width - 4.dp.toPx(), colors.Ink)
        val length = width * .235f * bar.profileFraction(row).toFloat()
        drawRect(if (poc) colors.Caution else colors.Muted.copy(alpha = .48f), Offset(x + width * .74f, height * .22f),
            Size(length.coerceAtLeast(1f), height * .56f))
    }
}
