package com.unitrading.chart

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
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
    spec: Instrument, palette: TradingPalette, measure: TextMeasurer, barX: (Int) -> Float,
) {
    if (plot.width <= 0f || plot.height <= 0f) return
    val extremes = visibleExtremes(bars, indices) { barX(it) in plot.left..plot.right } ?: return
    val pad = 4.dp.toPx()
    val dot = 2.dp.toPx()
    val line = 26.dp.toPx()
    var occupied: Rect? = null
    fun mark(i: Int, price: Long, high: Boolean) {
        val x = barX(i)
        val y = scale.y(price)
        if (y !in plot.top..plot.bottom) return
        val ink = palette.Ink
        val label = measure.measure(spec.formatPrice(price), markerStyle)
        val w = label.size.width + pad * 2
        val h = label.size.height + pad
        if (plot.height < h || plot.width < w + pad * 2) return
        val right = plot.right - x
        val left = x - plot.left
        val preferRight = if (high) right >= w + line || left < w + line && right >= left
            else left < w + line && right > left
        val room = if (preferRight) right else left
        val length = minOf(line, room - w - dot)
        val anchor = Offset(x, y)
        drawCircle(ink, dot, anchor)
        if (length < pad) return
        val end = if (preferRight) x + length else x - length
        val start = if (preferRight) end else end - w
        var top = (y - h / 2).coerceIn(plot.top, plot.bottom - h)
        val other = occupied
        if (other != null && other.overlaps(Rect(start, top, start + w, top + h))) {
            top = if (other.bottom + dot + h <= plot.bottom) other.bottom + dot else other.top - dot - h
            if (top < plot.top) return
        }
        occupied = Rect(start, top, start + w, top + h)
        drawLine(ink.copy(alpha = .85f), anchor, Offset(end, top + h / 2), 1.dp.toPx())
        drawRoundRect(palette.Chart.copy(alpha = .94f), Offset(start, top), Size(w, h), CornerRadius(pad))
        drawText(label, color = ink, topLeft = pixelOrigin(start + pad, top + pad / 2))
    }
    mark(extremes.high, bars[extremes.high].high, true)
    if (bars[extremes.high].high != bars[extremes.low].low)
        mark(extremes.low, bars[extremes.low].low, false)
}
