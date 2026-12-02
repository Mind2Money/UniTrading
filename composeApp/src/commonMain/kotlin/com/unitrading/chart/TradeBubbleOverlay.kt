package com.unitrading.chart

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.BubbleThresholds
import com.unitrading.app.TradeBubbleSettings
import com.unitrading.broker.*
import kotlin.math.sqrt

internal data class PlottedBubble(val slot: Int, val event: TradeBubble)

internal fun positionTradeBubbles(
    bars: List<Candle>, events: List<TradeBubble>, settings: TradeBubbleSettings,
    limits: BubbleThresholds, frame: Timeframe, regular: Boolean,
): List<PlottedBubble> {
    if (bars.isEmpty() || events.isEmpty() || !settings.enabled) return emptyList()
    val first = bars.first().timeMs
    val end = bars.last().timeMs + frame.millis
    return buildList {
        val regularEnds = mutableMapOf<Int, Long>()
        for (event in events) {
            if (event.timeMs !in first until end || !settings.accepts(event, limits)) continue
            val match = bars.binarySearchBy(event.timeMs) { it.timeMs }
            val slot = if (match >= 0) match else -match - 2
            val start = bars[slot].timeMs
            if (event.timeMs >= start + frame.millis) continue
            if (regular && event.timeMs >= regularEnds.getOrPut(slot) { regularBucketEnd(start, frame) }) continue
            add(PlottedBubble(slot, event))
        }
    }
}

/** Returns the nearest hit so the tooltip can be painted above the crosshair and order lines. */
internal fun DrawScope.drawTradeBubbles(
    bubbles: List<PlottedBubble>, x: (Int) -> Float, scale: PriceScale, bounds: Rect,
    pointer: Offset?, settings: TradeBubbleSettings, measure: TextMeasurer, background: Color,
): TradeBubble? {
    var nearest: TradeBubble? = null
    var distance = Float.POSITIVE_INFINITY
    val hit = pointer?.takeIf { bounds.contains(it) }
    val light = background.luminance() > .4f
    for ((slot, event) in bubbles) {
        val center = Offset(x(slot), scale.y(event.averagePrice))
        if (!bounds.contains(center)) continue
        val buy = event.side == Side.BUY
        val color = if (buy) Color(0xff00c578) else Color(0xffef3951)
        val radius = (sqrt(event.size.toDouble()).toFloat() * 1.6f).coerceIn(8f, 34f).dp.toPx()
        drawCircle(color.copy(alpha = (100 - settings.transparency) / 100f), radius, center)
        drawCircle(color.copy(alpha = .55f), radius, center, style = Stroke(1.dp.toPx()))
        if (settings.showSize) {
            val ink = if (!light) Color.White else if (buy) Color(0xff00623e) else Color(0xff9a1030)
            val text = measure.measure(event.size.toString(), TextStyle(color = ink, fontSize = 10.sp))
            drawText(text, topLeft = center - Offset(text.size.width / 2f, text.size.height / 2f))
        }
        if (hit != null) {
            val d = (hit - center).getDistanceSquared()
            if (d <= radius * radius && d <= distance) {
                nearest = event
                distance = d
            }
        }
    }
    return nearest
}

internal fun DrawScope.drawBubbleTip(
    event: TradeBubble, pointer: Offset, bounds: Rect, instrument: Instrument, measure: TextMeasurer,
) {
    val side = if (event.side == Side.BUY) "主动买单 (Ask)" else "主动卖单 (Bid)"
    val ticks = (event.high - event.low) / instrument.tickSize.coerceAtLeast(1L)
    val caption = "$side · ${event.basis.label}\n成交均价  ${instrument.formatPrice(event.averagePrice)}\n" +
        "主动手数  ${event.size}\n扫穿幅度  $ticks ticks"
    val text = measure.measure(caption, TextStyle(color = Color.White, fontSize = 12.sp))
    val pad = 6.dp.toPx()
    val box = Size(text.size.width + 2 * pad, text.size.height + 2 * pad)
    val x = (pointer.x + 2 * pad).coerceIn(bounds.left, maxOf(bounds.left, bounds.right - box.width))
    val y = (pointer.y - box.height - pad).coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - box.height))
    drawRoundRect(Color(0xff20252a), Offset(x, y), box, CornerRadius(pad))
    drawText(text, topLeft = Offset(x + pad, y + pad))
}
