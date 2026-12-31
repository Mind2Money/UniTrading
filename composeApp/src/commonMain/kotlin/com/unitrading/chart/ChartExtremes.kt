package com.unitrading.chart

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.ui.TradingPalette

internal data class VisibleExtremes(val high: Int, val low: Int)

/** The last matching wick wins ties. Partial edge columns without a visible wick do not count. */
internal inline fun visibleExtremes(bars: List<Candle>, indices: IntRange, inPlot: (Int) -> Boolean): VisibleExtremes? {
    var high = -1
    var low = -1
    for (i in indices) {
        if (i !in bars.indices || !inPlot(i)) continue
        if (high == -1 || bars[i].high >= bars[high].high) high = i
        if (low == -1 || bars[i].low <= bars[low].low) low = i
    }
    return if (high < 0) null else VisibleExtremes(high, low)
}

private val markerStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")

/** A read-only annotation. It never extends the price range or installs pointer handlers. */
internal fun DrawScope.drawVisibleExtremes(
    bars: List<Candle>, indices: IntRange, plot: Rect, scale: PriceScale,
    spec: Instrument, palette: TradingPalette, measure: TextMeasurer, chinese: Boolean,
    rightEdge: (Float, Float) -> Float = { _, _ -> plot.right }, barX: (Int) -> Float,
): List<Rect> {
    val marks = mutableListOf<Rect>()
    if (plot.width <= 0f || plot.height <= 0f) return marks
    val extremes = visibleExtremes(bars, indices) { barX(it) in plot.left..plot.right } ?: return marks
    val pad = 5.dp.toPx()
    val stroke = 1.dp.toPx()
    val dots = PathEffect.dashPathEffect(floatArrayOf(stroke, 3 * stroke))
    fun mark(price: Long, high: Boolean) {
        val y = scale.y(price)
        if (y !in plot.top..plot.bottom) return
        val tone = if (high) Color(0xff008878) else Color(0xffd32e63)
        val label = measure.measure(if (high) (if (chinese) "最高价" else "High") else (if (chinese) "最低价" else "Low"), markerStyle)
        val raw = spec.formatPrice(price)
        val whole = raw.substringBefore('.')
        val grouped = whole.removePrefix("-").reversed().chunked(3).joinToString(",").reversed()
        val value = measure.measure((if (whole.startsWith('-')) "-" else "") + grouped + raw.drop(whole.length), markerStyle)
        val width = label.size.width + value.size.width + 4 * pad + stroke
        val height = maxOf(label.size.height, value.size.height) + 4.dp.toPx()
        if (plot.height < height || plot.width < width + 2 * pad) return
        val top = (y - height / 2).coerceIn(plot.top, plot.bottom - height)
        var end = minOf(size.width, rightEdge(top, top + height)) - pad
        for (other in marks) if (other.bottom > top && other.top < top + height) end = minOf(end, other.left - pad)
        if (end - width < plot.left) return
        val box = Rect(end - width, top, end, top + height)
        marks.add(box)
        drawLine(palette.Muted.copy(alpha = .68f), Offset(plot.left, y), Offset(box.left, y), stroke, pathEffect = dots)
        val split = box.left + label.size.width + 2 * pad
        drawRoundRect(tone, box.topLeft, Size(split - box.left, height), CornerRadius(stroke * 3))
        drawRoundRect(tone, Offset(split + stroke, top), Size(end - split - stroke, height), CornerRadius(stroke * 3))
        drawText(label, color = Color.White, topLeft = pixelOrigin(box.left + pad, top + (height - label.size.height) / 2))
        drawText(value, color = Color.White, topLeft = pixelOrigin(split + pad + stroke, top + (height - value.size.height) / 2))
    }
    mark(bars[extremes.high].high, true)
    if (bars[extremes.low].low != bars[extremes.high].high) mark(bars[extremes.low].low, false)
    return marks
}
