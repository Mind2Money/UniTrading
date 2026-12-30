package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlin.math.abs
import kotlin.math.round

internal val DrawingTool.isTextBlock: Boolean
    get() = this == DrawingTool.TEXT || this == DrawingTool.TEXT_BOX || this == DrawingTool.ANCHORED_TEXT

// Width is the outside dimension in dp. Absence means fit the content, including legacy TEXT.
internal const val TEXT_WIDTH = "textWidth"
internal const val DEFAULT_TEXT_WIDTH = 220.0
internal const val TEXT_RESIZE = 1
private const val MIN_WIDTH = 36.0
private const val MAX_WIDTH = 8192.0

internal val Drawing.textWidth: Double?
    get() = params[TEXT_WIDTH]?.takeIf { it.isFinite() }?.coerceIn(MIN_WIDTH, MAX_WIDTH)

internal fun Drawing.withTextWidth(width: Double?): Drawing =
    copy(params = if (width == null) params - TEXT_WIDTH else params + (TEXT_WIDTH to width.coerceIn(MIN_WIDTH, MAX_WIDTH)))

/** The fraction is relative to the drawable price pane, excluding scales, tabs and indicator panes. */
internal fun Drawing.pinText(at: Offset, plot: Rect): Drawing {
    if (plot.width <= 0f || plot.height <= 0f) return this
    return copy(params = params + mapOf(
        "screenX" to ((at.x - plot.left) / plot.width).toDouble().coerceIn(0.0, 1.0),
        "screenY" to ((at.y - plot.top) / plot.height).toDouble().coerceIn(0.0, 1.0),
    ))
}

internal data class TextBlockBounds(val box: Rect, val padding: Float) {
    val handle get() = Offset(box.right, box.center.y)
    val contentWidth get() = (box.width - 2 * padding).coerceAtLeast(1f)
}

/** Measure the same soft wraps as the renderer. Keep manual newlines in the source, never insert
 * soft breaks there. Only the anchored variant fits itself back into a resized pane. */
internal fun Drawing.textBounds(ctx: DrawingContext, value: String, editing: Boolean = false): TextBlockBounds {
    val plot = ctx.coords.plot
    val dp = ctx.density
    val fixed = textWidth
    val padding = if (fixed != null || style.fill != null || style.textBorder) round(4 * dp) else 0f
    val anchored = tool.screenAnchored
    val edge = if (anchored) 6f * dp else 0f
    val available = if (anchored) plot.width - edge else Float.MAX_VALUE
    val limit = round(minOf(available, (fixed?.toFloat() ?: 320f) * dp) - 2 * padding).coerceAtLeast(1f)
    val measured = ctx.measureCaption(value.ifEmpty { " " }, style.fontSize.toFloat(), style.bold, style.italic,
        limit, style.paragraph)
    val min = if (editing) 86f * dp else 0f
    val width = (if (fixed != null) limit else measured.width.coerceAtLeast(min).coerceAtMost(limit)) + 2 * padding
    val height = measured.height + 2 * padding
    val at = if (anchored) {
        val x = plot.left + param("screenX", .25).toFloat().coerceIn(0f, 1f) * plot.width
        val y = plot.top + param("screenY", .25).toFloat().coerceIn(0f, 1f) * plot.height
        Offset(minOf(x, plot.right - width - edge).coerceAtLeast(plot.left),
            minOf(y, plot.bottom - height).coerceAtLeast(plot.top))
    } else points.firstOrNull()?.let(ctx.coords::offset) ?: plot.center
    return TextBlockBounds(Rect(at, Size(width, height)), padding)
}

/** Use the initial visual edge and the gesture delta. A grab off the handle centre must not jump. */
internal fun textResizeWidth(start: Rect, delta: Float, ctx: DrawingContext): Double {
    val room = (ctx.coords.plot.right - start.left - 6f * ctx.density).coerceAtLeast(0f)
    return (minOf(room, start.width + delta) / ctx.density).toDouble().coerceIn(MIN_WIDTH, MAX_WIDTH)
}

internal fun Drawing.dragTextBox(start: Offset, end: Offset, ctx: DrawingContext): Drawing {
    val plot = ctx.coords.plot
    val right = end.x.coerceIn(plot.left, maxOf(plot.left, plot.right - 6f * ctx.density))
    if (abs(end.x - start.x) <= 6f * ctx.density) return this
    val left = start.copy(x = minOf(start.x, right))
    val placed = when {
        tool.screenAnchored -> pinText(left, plot)
        left.x == start.x -> this
        else -> copy(points = listOf(ctx.coords.pointAt(left, snapToBar = false)))
    }
    return placed.withTextWidth((abs(right - start.x) / ctx.density).toDouble())
}
