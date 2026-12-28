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

/**
 * Allow a marker to move only within a small neighbourhood. Reserve its entire bounding box so
 * subsequent shapes and labels cannot paint over it. A displaced marker keeps a leader to the print.
 */
internal class FlowMarkerSlots(private val width: Float, private val height: Float, private val density: Float) {
    private val step = 3f * density
    private val columns = (width / step).toInt() + 1
    private val occupied = BooleanArray(columns * ((height / step).toInt() + 1))

    private fun claim(x: Float, y: Float, r: Float): Boolean {
        if (x < r || y < r || x > width - r || y > height - r) return false
        val left = ((x - r) / step).toInt()
        val right = ((x + r) / step).toInt().coerceAtMost(columns - 1)
        val top = ((y - r) / step).toInt()
        val bottom = ((y + r) / step).toInt().coerceAtMost(occupied.size / columns - 1)
        for (row in top..bottom) {
            for (i in row * columns + left..row * columns + right) if (occupied[i]) return false
        }
        for (row in top..bottom) occupied.fill(true, row * columns + left, row * columns + right + 1)
        return true
    }

    fun place(anchor: Offset, radius: Float, zone: BubbleZone): Offset {
        val x = anchor.x.coerceIn(radius, width - radius)
        val y = anchor.y.coerceIn(radius, height - radius)
        if (claim(x, y, radius)) return Offset(x, y)
        val reach = minOf(40f * density, radius + maxOf(radius, 14f * density) + step)
        val dy = if (zone == BubbleZone.LOWER) reach else -reach
        for (i in 0..7) {
            val px = when (i) { 0, 1 -> x; 2, 4, 6 -> x + reach; else -> x - reach }
            val py = when (i) { 2, 3 -> y; 0, 4, 5 -> y + dy; else -> y - dy }
            if (claim(px, py, radius)) return Offset(px, py)
        }
        return Offset.Unspecified
    }
}
