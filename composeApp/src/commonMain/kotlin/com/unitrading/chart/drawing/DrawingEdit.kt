package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

internal const val POSITION_ENTRY_LINE = 4
internal val DrawingTool.isPosition: Boolean get() = this == DrawingTool.LONG_POSITION || this == DrawingTool.SHORT_POSITION
internal val DrawingTool.supportsAngleLock: Boolean get() = when (this) {
    DrawingTool.TREND_LINE, DrawingTool.RAY, DrawingTool.INFO_LINE, DrawingTool.EXTENDED_LINE -> true
    else -> false
}

// Unit vectors in screen coordinates, counterclockwise from the positive x axis.
private val lineDirections = listOf(
    Offset(1f, 0f), Offset(1f, -1f), Offset(0f, -1f), Offset(-1f, -1f),
    Offset(-1f, 0f), Offset(-1f, 1f), Offset(0f, 1f), Offset(1f, 1f),
).map { it / it.getDistance() }

internal fun nearestLineDirection(delta: Offset): Offset =
    lineDirections.maxBy { it.x * delta.x + it.y * delta.y }

/** Keep the screen angle exact even when the endpoint falls between ticks or between bar centres. */
internal fun DrawingCoordinates.lockedEndpoint(fixed: DrawingPoint, direction: Offset, length: Float): DrawingPoint {
    val origin = offset(fixed)
    val end = origin + direction * length
    if (direction.x == 0f) return fixed.copy(price = priceAt(end.y))
    val point = pointAt(end, snapToBar = false)
    if (direction.y == 0f) return point.copy(price = fixed.price)
    // Time is stored in whole milliseconds. Use the actual horizontal distance after conversion.
    return point.copy(price = priceAt(origin.y + abs(x(point) - origin.x) * direction.y.sign))
}

private fun DrawingPoint.withPrice(price: Double) = copy(price = price)
private fun DrawingPoint.withTime(point: DrawingPoint) = copy(timeMs = point.timeMs, rangeAnchor = point.rangeAnchor)

private fun Drawing.setPoint(index: Int, value: DrawingPoint): Drawing =
    if (index in points.indices) copy(points = points.toMutableList().also { it[index] = value }) else this

/** Keeps a Gann square's second anchor on the price-per-bar ratio it was drawn with. */
private fun Drawing.squared(ctx: DrawingContext): Drawing {
    if (tool != DrawingTool.GANN_SQUARE || points.size < 2) return this
    val ratio = param("scaleRatio", 0.0)
    if (ratio == 0.0) return this
    val c = ctx.coords
    val bars = c.index(points[1]) - c.index(points[0])
    val direction = if (points[1].price >= points[0].price) 1 else -1
    return setPoint(1, points[1].withPrice(points[0].price + direction * abs(bars) * ratio))
}

/**
 * Adds the points a tool works out by itself once its clicks are done: a position's width and levels, the control points
 * of curves, where a copied bar pattern lands, and the fixed ratio of a Gann square.
 */
internal fun completeAnchors(d: Drawing, ctx: DrawingContext): Drawing {
    val c = ctx.coords
    return when (d.tool) {
        DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION -> {
            if (d.points.size != 1) return d
            val entry = d.points[0]
            val distance = ctx.snapToTick(((c.scale.high - c.scale.low) * .08).coerceAtLeast(ctx.instrument.tickSize.toDouble()))
            val sign = if (d.tool == DrawingTool.LONG_POSITION) 1 else -1
            val right = c.pointAtIndex(c.index(entry) + 24, entry.price)
            d.copy(points = listOf(entry, right, entry.withPrice(entry.price + sign * distance), entry.withPrice(entry.price - sign * distance)))
        }
        DrawingTool.CURVE -> {
            if (d.points.size != 2) return d
            val a = c.offset(d.points[0])
            val b = c.offset(d.points[1])
            val normal = Offset(-(b.y - a.y), b.x - a.x) * .35f
            d.copy(points = d.points + c.pointAt(mid(a, b) + normal, snapToBar = false))
        }
        DrawingTool.DOUBLE_CURVE -> {
            if (d.points.size != 2) return d
            val a = c.offset(d.points[0])
            val b = c.offset(d.points[1])
            val normal = Offset(-(b.y - a.y), b.x - a.x) * .35f
            val one = a + (b - a) * .33f + normal
            val two = a + (b - a) * .66f - normal
            d.copy(points = d.points + c.pointAt(one, snapToBar = false) + c.pointAt(two, snapToBar = false))
        }
        DrawingTool.BARS_PATTERN -> {
            if (d.points.size != 2 || c.candles.isEmpty()) return d
            val end = maxOf(c.index(d.points[0]), c.index(d.points[1])).roundToInt()
            val bar = c.candles[end.coerceIn(0, c.candles.lastIndex)]
            d.copy(points = d.points + c.pointAtIndex(end + 1.0, bar.close.toDouble()))
        }
        DrawingTool.GANN_SQUARE -> {
            if (d.points.size != 2) return d
            val bars = abs(c.index(d.points[1]) - c.index(d.points[0])).coerceAtLeast(1.0)
            val ratio = abs(d.points[1].price - d.points[0].price) / bars
            d.copy(params = d.params + ("scaleRatio" to ratio.coerceAtLeast(1e-9)))
        }
        else -> d
    }
}

/** [d] after handle [id] was dragged to [target]. */
internal fun moveHandle(d: Drawing, id: Int, target: DrawingPoint, ctx: DrawingContext): Drawing {
    val p = d.points
    val c = ctx.coords
    return when (d.tool) {
        DrawingTool.PARALLEL_CHANNEL, DrawingTool.FIB_CHANNEL -> when (id) {
            0, 1 -> d.setPoint(id, target)
            4 -> {
                val shift = target.price - (p[0].price + p[1].price) / 2
                d.copy(points = listOf(p[0].withPrice(p[0].price + shift), p[1].withPrice(p[1].price + shift)) + p.drop(2))
            }
            else -> d.setPoint(2, target)
        }
        DrawingTool.FLAT_TOP_BOTTOM -> if (id <= 1) d.setPoint(id, target) else d.setPoint(2, p[2].withPrice(target.price))
        DrawingTool.DISJOINT_CHANNEL -> when (id) {
            0, 1 -> d.setPoint(id, target)
            3 -> d.setPoint(2, p[2].withPrice(target.price - (p[0].price - p[1].price)))
            else -> d.setPoint(2, target)
        }
        DrawingTool.RECTANGLE -> when (id) {
            0, 1 -> d.setPoint(id, target)
            2 -> d.copy(points = listOf(p[0].withPrice(target.price), p[1].withTime(target)))
            3 -> d.copy(points = listOf(p[0].withTime(target), p[1].withPrice(target.price)))
            4 -> d.setPoint(0, p[0].withPrice(target.price))
            5 -> d.setPoint(1, p[1].withPrice(target.price))
            6 -> d.setPoint(0, p[0].withTime(target))
            else -> d.setPoint(1, p[1].withTime(target))
        }
        DrawingTool.ROTATED_RECTANGLE, DrawingTool.ELLIPSE -> if (id <= 1) d.setPoint(id, target) else d.setPoint(2, target)
        DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION -> {
            if (p.size < 4) return d.setPoint(id, target)
            val long = d.tool == DrawingTool.LONG_POSITION
            when (id) {
                0, 1, POSITION_ENTRY_LINE -> {
                    // Keep risk levels fixed and leave at least one tick on either side of the entry.
                    val tick = ctx.instrument.tickSize.toDouble()
                    val lower = (floor((if (long) p[3].price else p[2].price) / tick) + 1) * tick
                    val upper = (ceil((if (long) p[2].price else p[3].price) / tick) - 1) * tick
                    val price = if (lower <= upper) ctx.snapToTick(target.price).coerceIn(lower, upper) else p[0].price
                    val start = (if (id == 0) p[0].withTime(target) else p[0]).withPrice(price)
                    val end = (if (id == 1) p[1].withTime(target) else p[1]).withPrice(price)
                    val levels = if (id == 0) p.drop(2).map { it.withTime(start) } else p.drop(2)
                    d.copy(points = listOf(start, end) + levels)
                }
                2 -> d.setPoint(2, p[2].withPrice(if (long) maxOf(target.price, p[0].price) else minOf(target.price, p[0].price)))
                else -> d.setPoint(3, p[3].withPrice(if (long) minOf(target.price, p[0].price) else maxOf(target.price, p[0].price)))
            }
        }
        DrawingTool.SIGNPOST, DrawingTool.POST, DrawingTool.IDEA -> if (id == 0) d.setPoint(0, target) else {
            val percent = (c.y(p[0].price) - c.y(target.price)) / c.plot.height * 100
            d.copy(params = d.params + ("position" to percent.toDouble().coerceAtLeast(2.0)))
        }
        DrawingTool.IMAGE -> if (id == 0) d.setPoint(0, target) else d.copy(params = d.params + ("width" to ((c.x(target) - c.x(p[0])) / ctx.density).toDouble().coerceAtLeast(24.0)))
        DrawingTool.ICON -> when (id) {
            0 -> d.setPoint(0, target)
            1 -> {
                val center = c.offset(p[0])
                val reach = distance(center, c.offset(target)) / ctx.density
                d.copy(params = d.params + ("size" to (reach * 1.2f).toDouble().coerceIn(16.0, 320.0)))
            }
            else -> {
                val center = c.offset(p[0])
                val at = c.offset(target)
                d.copy(params = d.params + ("angle" to atan2((at.x - center.x).toDouble(), (center.y - at.y).toDouble()) * 180 / kotlin.math.PI))
            }
        }
        DrawingTool.TABLE -> d.copy(params = d.params + ("screenX" to ((c.x(target) - c.plot.left) / c.plot.width).toDouble().coerceIn(0.0, .95)) +
            ("screenY" to ((c.y(target.price) - c.plot.top) / c.plot.height).toDouble().coerceIn(0.0, .95)))
        DrawingTool.GANN_SQUARE -> d.setPoint(id, target).squared(ctx)
        DrawingTool.BRUSH, DrawingTool.HIGHLIGHTER, DrawingTool.PATH, DrawingTool.POLYLINE, DrawingTool.GHOST_FEED -> d.setPoint(id.coerceIn(0, p.lastIndex), target)
        else -> d.setPoint(id, target)
    }
}

/** [d] moved as a whole by whole [bars] and [price] units. Screen annotations move in plot pixels. */
internal fun translate(d: Drawing, bars: Double, price: Double, pixels: Offset, ctx: DrawingContext): Drawing {
    val c = ctx.coords
    if (d.tool == DrawingTool.ANCHORED_TEXT) {
        val box = d.textBounds(ctx, d.captionFor(ctx)).box
        val at = box.topLeft + pixels
        return d.pinText(Offset(minOf(at.x, c.plot.right - box.width - 6f * ctx.density),
            minOf(at.y, c.plot.bottom - box.height)), c.plot)
    }
    if (d.tool.screenAnchored) return d.copy(params = d.params +
        ("screenX" to (d.param("screenX", .25) + pixels.x / c.plot.width).coerceIn(0.0, .95)) +
        ("screenY" to (d.param("screenY", .25) + pixels.y / c.plot.height).coerceIn(0.0, .95)))
    return d.copy(points = d.points.map { c.pointAtIndex(c.index(it) + bars, it.price + price) })
}
