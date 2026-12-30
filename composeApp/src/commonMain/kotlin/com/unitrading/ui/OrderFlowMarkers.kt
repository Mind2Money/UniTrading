package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import com.unitrading.broker.Side
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** The wide part of a triangle, where the volume label stays legible. */
internal fun BubbleShape.labelOffset(radius: Float) = when (this) {
    BubbleShape.UP -> radius * .22f
    BubbleShape.DOWN -> -radius * .22f
    else -> 0f
}

/** Shared by the trade chart, the footprint, settings previews and the large-trade list. */
internal fun DrawScope.drawFlowMarker(shape: BubbleShape, center: Offset, radius: Float, tint: Color, opacity: Float = .92f) {
    if (radius <= 0f) return
    val fill = tint.copy(alpha = tint.alpha * opacity)
    val outline = tint.copy(alpha = minOf(tint.alpha, fill.alpha * 1.45f))
    val edge = Stroke(minOf(radius * .16f, 1.dp.toPx()))
    val r = radius - edge.width / 2
    if (shape == BubbleShape.CIRCLE) {
        drawCircle(fill, r, center)
        drawCircle(outline, r, center, style = edge)
        return
    }
    val x = center.x
    val y = center.y
    val path = Path()
    when (shape) {
        BubbleShape.UP, BubbleShape.DOWN -> {
            val h = if (shape == BubbleShape.UP) r else -r
            path.moveTo(x, y - h)
            path.lineTo(x + r, y + h)
            path.lineTo(x - r, y + h)
        }
        BubbleShape.DIAMOND -> {
            path.moveTo(x, y - r)
            path.lineTo(x + r, y)
            path.lineTo(x, y + r)
            path.lineTo(x - r, y)
        }
        BubbleShape.SQUARE -> {
            path.moveTo(x - r, y - r)
            path.lineTo(x + r, y - r)
            path.lineTo(x + r, y + r)
            path.lineTo(x - r, y + r)
        }
        BubbleShape.CIRCLE -> return
    }
    path.close()
    drawPath(path, fill)
    drawPath(path, outline, style = edge)
}

private val sizeLabel = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")

internal fun DrawScope.drawZoneMarker(
    rule: ZoneRule, center: Offset, radius: Float, tint: Color, lots: Long, meter: TextMeasurer,
    textColor: Color, background: Color, opacity: Float = .92f,
) {
    drawFlowMarker(rule.shape, center, radius, tint, opacity)
    if (radius <= 0f || !rule.showsSize(lots)) return
    val label = meter.measure(shortVolume(lots), sizeLabel)
    val wide = rule.shape == BubbleShape.CIRCLE || rule.shape == BubbleShape.SQUARE
    val fit = minOf(1f, radius * (if (wide) 1.62f else 1.02f) / label.size.width, 1.45f * radius / label.size.height)
    val at = center + Offset(0f, rule.shape.labelOffset(radius))
    scale(fit, fit, at) {
        val origin = at - Offset(label.size.width / 2f, label.size.height / 2f)
        // A narrow halo separates theme text from a same-colour or fully opaque marker.
        drawText(label, background, origin, drawStyle = Stroke(2.dp.toPx()))
        drawText(label, textColor, origin)
    }
}

/** Only the badge follows label visibility. The execution size remains readable in the list. */
@Composable
internal fun BubbleBadge(rule: ZoneRule, side: Side?, lots: Long, modifier: Modifier = Modifier) {
    val c = TradingColors
    val meter = rememberTextMeasurer(cacheSize = 2)
    Canvas(modifier.size((22.dp * rule.scale).coerceIn(12.dp, 32.dp))) {
        drawZoneMarker(rule, center, size.minDimension * .45f, rule.color(c, side), lots, meter, c.bubbleText(side), c.Surface)
    }
}

/** Reserve only the visible part of a centered marker, including markers on plot edges.
 * The caller visits the selection first, then larger groups. A collision hides a lower
 * priority group on the chart without changing its execution price or candle.
 */
internal class FlowMarkerSlots(width: Float, height: Float, density: Float) {
    private val step = 3f * density
    private val columns = (width / step).toInt() + 1
    private val rows = (height / step).toInt() + 1
    private val occupied = BooleanArray(columns * rows)

    fun claim(center: Offset, radius: Float): Boolean {
        val left = ((center.x - radius) / step).toInt().coerceAtLeast(0)
        val right = ((center.x + radius) / step).toInt().coerceAtMost(columns - 1)
        val top = ((center.y - radius) / step).toInt().coerceAtLeast(0)
        val bottom = ((center.y + radius) / step).toInt().coerceAtMost(rows - 1)
        for (row in top..bottom) {
            for (i in row * columns + left..row * columns + right) if (occupied[i]) return false
        }
        for (row in top..bottom) occupied.fill(true, row * columns + left, row * columns + right + 1)
        return true
    }
}
