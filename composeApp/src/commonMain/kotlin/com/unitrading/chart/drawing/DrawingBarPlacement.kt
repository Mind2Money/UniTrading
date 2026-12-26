package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** The painted geometry already includes the price scale, zoom, extended lines and TP/SL labels. */
internal fun DrawingFrame.selectedBounds(plot: Rect): Rect? {
    if (selectedIds.isEmpty()) return null
    var bounds: Rect? = null
    for (scene in scenes) {
        if (scene.drawing.id !in selectedIds) continue
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        fun include(point: Offset) {
            if (!point.x.isFinite() || !point.y.isFinite()) return
            left = minOf(left, point.x)
            right = maxOf(right, point.x)
            top = minOf(top, point.y)
            bottom = maxOf(bottom, point.y)
        }
        scene.handles.forEach { include(it.position) }
        for (part in scene.parts) when (part) {
            is PolyPart -> part.points.forEach { include(it) }
            is TextPart -> { include(part.box.topLeft); include(part.box.bottomRight) }
            is ImagePart -> { include(part.box.topLeft); include(part.box.bottomRight) }
        }
        // Clip each member before combining them. Offscreen members must not pull the
        // bar away from the visible members. Horizontal lines and dots have zero area.
        if (right < plot.left || left > plot.right || bottom < plot.top || top > plot.bottom) continue
        val visible = Rect(left, top, right, bottom).intersect(plot)
        val prior = bounds
        bounds = if (prior == null) visible else Rect(minOf(prior.left, visible.left), minOf(prior.top, visible.top),
            maxOf(prior.right, visible.right), maxOf(prior.bottom, visible.bottom))
    }
    return bounds
}

internal data class DrawingBarAnchor(val plot: Rect, val selection: Rect?)

internal fun drawingBarPosition(area: Rect, selection: Rect?, size: IntSize, gap: Float, drag: IntOffset): IntOffset {
    val maxX = maxOf(area.left, area.right - size.width)
    val maxY = maxOf(area.top, area.bottom - size.height)
    val target = selection ?: Rect(area.center.x, area.bottom, area.center.x, area.bottom)
    val centered = target.center.x - size.width / 2f
    val below = target.bottom + gap
    val above = target.top - gap - size.height
    val x = when {
        below <= maxY || above >= area.top -> centered
        target.right + gap <= maxX -> target.right + gap
        target.left - gap - size.width >= area.left -> target.left - gap - size.width
        else -> centered
    }
    val y = when {
        below <= maxY -> below
        above >= area.top -> above
        else -> maxY
    }
    return IntOffset((x.coerceIn(area.left, maxX) + drag.x).coerceIn(area.left, maxX).roundToInt(),
        (y + drag.y).coerceIn(area.top, maxY).roundToInt())
}
