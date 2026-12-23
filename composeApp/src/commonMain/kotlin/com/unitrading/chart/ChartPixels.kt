package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.floor

// All inputs here are already physical canvas pixels. Never feed snapped coordinates
// back into the viewport, price scale, order drag or the indicator's source series.
internal fun pixelEdge(value: Float): Float = floor(value + .5f)
internal fun pixelOrigin(x: Float, y: Float) = Offset(pixelEdge(x), pixelEdge(y))
internal fun pixelWeight(width: Float) = pixelEdge(width).coerceAtLeast(1f)

// Align both stroke boundaries. Odd widths sit on half pixels, even widths on integers.
internal fun pixelCenter(value: Float, weight: Float): Float =
    pixelEdge(value - weight * .5f) + weight * .5f

internal fun DrawScope.drawPixelRule(
    color: Color, start: Offset, end: Offset, strokeWidth: Float = 1f, pathEffect: PathEffect? = null,
) {
    if (strokeWidth < 1f || start.x != end.x && start.y != end.y) {
        drawLine(color, start, end, strokeWidth, pathEffect = pathEffect)
        return
    }
    val weight = pixelWeight(strokeWidth)
    if (start.y == end.y) {
        val y = pixelCenter(start.y, weight)
        drawLine(color, Offset(start.x, y), Offset(end.x, y), weight, pathEffect = pathEffect)
    } else {
        val x = pixelCenter(start.x, weight)
        drawLine(color, Offset(x, start.y), Offset(x, end.y), weight, pathEffect = pathEffect)
    }
}

// Match wick and body parity so both share a center. Leave a gap even at fractional zoom.
internal fun candleSpan(step: Float, desired: Float, wick: Float): Float {
    val limit = floor(step) - 1f
    val pairs = floor(((limit - wick) * .5f).coerceAtLeast(0f))
    return wick + 2f * pixelEdge((desired - wick) * .5f).coerceIn(0f, pairs)
}

internal fun DrawScope.drawAlignedCandle(
    center: Float, step: Float, bodyWidth: Float, wickWidth: Float, top: Float, bottom: Float,
    high: Float, low: Float, body: Color, edge: Color, wick: Color, hollow: Boolean,
) {
    val weight = pixelWeight(wickWidth).coerceAtMost(floor(step) - 1f)
    val x = pixelCenter(center, weight)
    val span = candleSpan(step, bodyWidth, weight)
    val first = pixelEdge(top)
    val last = maxOf(first + 2f, pixelEdge(bottom))
    val h = last - first
    drawLine(wick, Offset(x, pixelEdge(high)), Offset(x, pixelEdge(low)), weight)
    val left = x - span * .5f
    val outline = minOf(pixelWeight(density), floor((span - 1f) / 2f), floor((h - 1f) / 2f))
    if (!hollow) drawRect(body, Offset(left, first), Size(span, h))
    if (outline >= 1f) {
        val inset = outline * .5f
        drawRect(edge, Offset(left + inset, first + inset), Size(span - outline, h - outline),
            style = Stroke(outline))
    } else if (hollow || edge != body) {
        // A doji or a narrow volume candle has no room for a hollow interior.
        drawRect(edge, Offset(left, first), Size(span, h))
    }
}
