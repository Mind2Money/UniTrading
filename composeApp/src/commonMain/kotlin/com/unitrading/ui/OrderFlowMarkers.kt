package com.unitrading.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
internal fun DrawScope.drawFlowMarker(shape: BubbleShape, center: Offset, radius: Float, tint: Color) {
    if (radius <= 0f) return
    val fill = tint.copy(alpha = tint.alpha * .92f)
    val edge = Stroke(minOf(radius * .16f, 1.dp.toPx()))
    val r = radius - edge.width / 2
    if (shape == BubbleShape.CIRCLE) {
        drawCircle(fill, r, center)
        drawCircle(tint, r, center, style = edge)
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
    drawPath(path, tint, style = edge)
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
