package com.unitrading.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.Candle
import com.unitrading.broker.FootprintBar
import com.unitrading.chart.PriceScale
import com.unitrading.chart.candleWidths
import kotlin.math.abs

internal const val LADDER_ROW_DP = 11f

/** Draw the unfiltered Bid × Ask ladder in the candle's own slot. The histogram scales by
 * each bar's peak volume. Missing prices stay blank even on sparse historical candles. */
internal fun DrawScope.drawBubbleLadders(
    bars: List<Candle>, footprints: List<FootprintBar>, step: Long, slot: Float,
    prices: PriceScale, colors: TradingPalette, measure: TextMeasurer,
    x: (Int) -> Float, tint: (Int) -> Color?,
    markerRadius: (x: Float, y: Float, halfHeight: Float) -> Float,
) {
    val row = (step * prices.bottom / (prices.high - prices.low)).toFloat()
    val showText = row >= LADDER_ROW_DP.dp.toPx()
    val font = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    val widths = candleWidths(slot, density)
    val rail = minOf(6.dp.toPx(), slot * .072f)
    val width = widths.body - rail
    val stroke = Stroke(1.dp.toPx())
    val outline = colors.Ink.copy(.68f)
    val rowStroke = Stroke(.6.dp.toPx())
    val rowEdge = colors.Ink.copy(.48f)
    fun level(price: Long) = prices.y(price.floorDiv(step) * step)
    for ((index, candle) in bars.withIndex()) {
        val i = footprints.binarySearchBy(candle.timeMs) { it.timeMs }
        val levels = footprints.getOrNull(i)?.levels ?: continue
        if (levels.isEmpty()) continue
        val px = x(index)
        val left = px - widths.body * .5f
        val start = left + rail
        val top = level(maxOf(candle.open, candle.close)) - row / 2
        val bottom = level(minOf(candle.open, candle.close)) + row / 2
        val rising = candle.close >= candle.open
        val custom = tint(index)
        val edge = custom ?: if (rising) colors.UpBorder else colors.DownBorder
        val body = custom ?: if (rising) colors.UpBody else colors.DownBody
        val wick = custom ?: if (rising) colors.UpWick else colors.DownWick
        // A narrow candle on the left keeps the body and wick legible under wide price rows.
        val spine = left + rail / 2
        drawLine(wick, Offset(spine, level(candle.high)), Offset(spine, level(candle.low)), widths.wick)
        drawRect(body, Offset(left, top), Size(rail, bottom - top))
        drawRect(edge, Offset(left, top), Size(rail, bottom - top), style = stroke)
        drawRect(edge.copy(.06f), Offset(start, top), Size(width, bottom - top))
        val peak = levels.maxOf { it.totalVolume }.coerceAtLeast(1L)
        for (item in levels) {
            val y = prices.y(item.price)
            if (y + row / 2 < 0f) continue
            if (y - row / 2 > prices.bottom) continue
            val fill = when {
                item.delta > 0 -> colors.Up
                item.delta < 0 -> colors.Down
                else -> colors.Muted
            }
            val share = item.totalVolume.toFloat() / peak
            val intensity = abs(item.delta.toFloat()) / item.totalVolume.coerceAtLeast(1L)
            val origin = Offset(start, y - row / 2)
            val band = Size(maxOf(1f, share * width), row)
            drawRect(fill.copy(.25f + .34f * intensity), origin, band)
            if (row >= 5.dp.toPx()) drawRect(rowEdge, origin, band, style = rowStroke)
            if (!showText) continue
            // Markers stay anchored to the candle center. Move only the figures beside them.
            val radius = markerRadius(px, y, minOf(row / 2, 8.dp.toPx()))
            val labelLeft = if (radius > 0f) px + radius + 1.dp.toPx() else start
            val labelWidth = start + width - labelLeft
            val separator = if (radius > 0f) "×" else " × "
            val volumes = shortVolume(item.sellVolume) + separator + shortVolume(item.buyVolume)
            val text = if (item.unknownVolume > 0L) volumes + "  ?" + shortVolume(item.unknownVolume) else volumes
            val label = measure.measure(text, font)
            val center = Offset(labelLeft + labelWidth / 2, y)
            val factor = minOf(1f, (labelWidth - 2.dp.toPx()) / label.size.width, row * 1.08f / label.size.height)
            scale(factor, factor, center) {
                drawText(label, colors.Ink, center - Offset(label.size.width / 2f, label.size.height / 2f))
            }
        }
        drawRect(outline, Offset(start, top), Size(width, bottom - top), style = stroke)
    }
}
