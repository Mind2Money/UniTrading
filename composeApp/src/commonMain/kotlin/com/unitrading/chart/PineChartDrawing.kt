package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.Candle
import com.unitrading.chart.pine.PineDrawing
import com.unitrading.chart.pine.PineCandlePlot
import com.unitrading.chart.pine.withPineRgb
import com.unitrading.chart.pine.PineFill
import com.unitrading.chart.pine.PineExtend
import com.unitrading.chart.pine.PineLevel
import com.unitrading.chart.pine.PineLineArrows
import com.unitrading.chart.pine.PineLocation
import com.unitrading.chart.pine.PineMark
import com.unitrading.chart.pine.PinePlot
import com.unitrading.chart.pine.PinePlotStyle
import com.unitrading.chart.pine.PinePolylineVertex
import com.unitrading.chart.pine.PineResult
import com.unitrading.chart.pine.PineShape
import com.unitrading.chart.pine.PineStroke
import com.unitrading.chart.pine.PineTextAlign
import com.unitrading.chart.pine.PineTextVertical
import com.unitrading.chart.pine.pineChineseDrawingText
import com.unitrading.chart.pine.pineChineseHelp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Like DrawingCoordinates.index: time advances one bar per period, collapsing the untraded part of a session gap. */
internal fun pineBarIndex(value: Double, byTime: Boolean, candles: List<Candle>, periodMs: Long): Double? {
    if (!value.isFinite()) return null
    if (!byTime) return value
    if (candles.isEmpty() || periodMs <= 0L || value < Long.MIN_VALUE.toDouble() || value >= Long.MAX_VALUE.toDouble()) return null
    val time = value.roundToLong()
    fun periodsSince(earlier: Long): Double {
        val delta = time - earlier
        // Prefer exact integer subtraction for neighboring timestamps; fall back if it overflowed.
        val ms = if ((time xor earlier) and (time xor delta) < 0L) time.toDouble() - earlier.toDouble() else delta.toDouble()
        return ms / periodMs
    }
    if (time < candles.first().timeMs) return periodsSince(candles.first().timeMs)
    if (time >= candles.last().timeMs) return candles.lastIndex + periodsSince(candles.last().timeMs)
    val found = candles.binarySearchBy(time) { it.timeMs }
    if (found >= 0) return found.toDouble()
    val bar = -found - 2
    return bar + periodsSince(candles[bar].timeMs).coerceAtMost(1.0)
}

private fun Int?.visibleColor(): Int? = this?.takeIf { it ushr 24 != 0 }
private fun IntRange.intersect(other: IntRange) = maxOf(first, other.first)..minOf(last, other.last)
private fun PineExtend.leftward() = this == PineExtend.LEFT || this == PineExtend.BOTH
private fun PineExtend.rightward() = this == PineExtend.RIGHT || this == PineExtend.BOTH
private fun Float.validSize() = isFinite() && this > 0f
private fun PinePlot.isArea() = style == PinePlotStyle.AREA || style == PinePlotStyle.AREA_BREAK
private fun PinePlot.isStep() = style == PinePlotStyle.STEPLINE || style == PinePlotStyle.STEPLINE_BREAK ||
    style == PinePlotStyle.STEPLINE_DIAMOND
private fun PinePlot.isLine() = style == PinePlotStyle.LINE || style == PinePlotStyle.LINE_BREAK || isStep()
private fun PinePlot.joinsMarkers() = join && (style == PinePlotStyle.CIRCLES || style == PinePlotStyle.CROSS)
private fun PinePlot.hasBaseline() = style == PinePlotStyle.COLUMNS || style == PinePlotStyle.HISTOGRAM || isArea()

/** Invert the offset without wrapping at the ends of Int. The source index may be outside the visible loaded range. */
private fun PinePlot.sourceSlots(targets: IntRange): IntRange {
    if (targets.isEmpty() || samples.size == 0) return IntRange.EMPTY
    val first = maxOf(samples.firstVisible.toLong(), targets.first.toLong() - offset)
    val last = minOf(samples.lastIndex.toLong(), targets.last.toLong() - offset)
    return if (first > last) IntRange.EMPTY else first.toInt()..last.toInt()
}

private inline fun PinePlot.forEachSegment(slots: IntRange, work: PineGeometryBudget? = null, emit: (Double, Double, Double, Double, Int) -> Unit) {
    if (slots.isEmpty() || samples.size < 2 || slots.last < offset || slots.first.toLong() > samples.lastIndex.toLong() + offset) return
    val first = (slots.first.toLong() - offset).coerceIn(0, samples.size.toLong()).toInt()
    val last = (slots.last.toLong() - offset).coerceIn(-1, samples.lastIndex.toLong()).toInt()
    val stepped = isStep()
    val bridge = style == PinePlotStyle.LINE || style == PinePlotStyle.AREA ||
        style == PinePlotStyle.STEPLINE || style == PinePlotStyle.STEPLINE_DIAMOND || joinsMarkers()
    // Plain lines and areas bridge missing values. Jump to the two finite neighbors instead
    // of walking the same empty history twice. Steps must still inspect colors inside gaps.
    if (bridge && !stepped) {
        val before = samples.lastFinite(first - 1)
        val after = samples.firstFinite(last + 1)
        var previous = -1
        val start = maxOf(first, samples.firstVisible)
        for (slot in (start - 1)..(last + 1)) {
            val index = when (slot) {
                start - 1 -> before
                last + 1 -> after
                else -> slot
            }
            if (index < 0) continue
            if (work?.take() == false) return
            val value = samples[index]
            if (!value.isFinite()) continue
            val ink = colorAt(index).visibleColor()
            if (ink != null && previous >= 0)
                emit(previous.toDouble() + offset, samples[previous], index.toDouble() + offset, value, ink)
            previous = if (ink == null) -1 else index
        }
        return
    }
    var before = first - 1
    while (bridge && before >= samples.firstVisible && !samples[before].isFinite()) {
        if (work?.take() == false) return
        before--
    }
    var after = last + 1
    while (bridge && after < samples.size && !samples[after].isFinite()) {
        if (work?.take() == false) return
        after++
    }
    var previous = -1
    for (index in maxOf(samples.firstVisible, before)..minOf(samples.lastIndex, after)) {
        if (work?.take() == false) return
        val value = samples[index]
        val color = colorAt(index).visibleColor()
        if (!value.isFinite()) {
            if (!bridge || stepped && color == null) previous = -1
            continue
        }
        if (color == null) {
            previous = -1
            continue
        }
        if (previous >= 0) {
            val left = previous.toDouble() + offset
            val right = index.toDouble() + offset
            val prior = samples[previous]
            if (stepped && prior != value) {
                if (work?.take(2) == false) return
                val middle = (left + right) / 2
                emit(left, prior, middle, prior, colorAt(previous).visibleColor() ?: color)
                emit(middle, prior, middle, value, color)
                emit(middle, value, right, value, color)
            } else emit(left, prior, right, value, color)
        }
        previous = index
    }
}

private fun mix(a: Double, b: Double, t: Double): Double = when {
    t == 0.0 || a == b -> a
    t == 1.0 -> b
    t in 0.0..1.0 -> a * (1.0 - t) + b * t
    else -> a + (b - a) * t
}

/** Fill colors belong to destination bars; plot values are independently unshifted. */
private inline fun PineResult.forEachBand(
    slots: IntRange, work: PineGeometryBudget? = null,
    emit: (Int, Double, Double, Double, Double, Double, Double, Int, Int) -> Unit,
) {
    if (fills.isEmpty() || slots.isEmpty() || work?.exhausted == true) return
    val plotsById = plots.associateBy { it.id }
    val levelsById = levels.associateBy { it.id }
    for ((fillIndex, fill) in fills.withIndex()) {
        if (work?.exhausted == true) break
        val first = fillEndpoint(plotsById[fill.first], levelsById[fill.first], fill.fillGaps) ?: continue
        val second = fillEndpoint(plotsById[fill.second], levelsById[fill.second], fill.fillGaps) ?: continue
        val from = maxOf(-1L, slots.first.toLong() - 1).toInt()
        val until = minOf(fill.colors.lastIndex, slots.last)
        for (index in from..until) {
            if (work?.take() == false) return
            val leftColor = fill.colors.getOrNull(index).visibleColor()
            val rightColor = fill.colors.getOrNull(index + 1).visibleColor()
            if (leftColor == null && rightColor == null) continue
            val a1 = first(index)
            val a2 = first(index + 1)
            val b1 = second(index)
            val b2 = second(index + 1)
            if (!a1.isFinite() || !a2.isFinite() || !b1.isFinite() || !b2.isFinite()) continue
            val a = index.toDouble()
            val b = a + 1.0
            if (leftColor != null && leftColor == rightColor && fill.gradient == null) {
                if (work?.take() == false) return
                emit(fillIndex, a, a1, b1, b, a2, b2, leftColor, index)
            } else {
                val midA = mix(a1, a2, .5)
                val midB = mix(b1, b2, .5)
                if (leftColor != null) {
                    if (work?.take() == false) return
                    emit(fillIndex, a, a1, b1, a + .5, midA, midB, leftColor, index)
                }
                if (rightColor != null) {
                    if (work?.take() == false) return
                    emit(fillIndex, a + .5, midA, midB, b, a2, b2, rightColor, index + 1)
                }
            }
        }
    }
}

private fun fillEndpoint(plot: PinePlot?, level: PineLevel?, fillGaps: Boolean): ((Int) -> Double)? = when {
    plot != null -> {
        // Band endpoints arrive in ascending pairs. Search only as far back as the
        // previous lookup, including gaps that started before the visible window.
        val samples = plot.samples
        var previous = -1
        var carried = Double.NaN
        val endpoint: (Int) -> Double = { target ->
            val source = target.toLong() - plot.offset
            if (source < samples.firstVisible || source >= samples.size) Double.NaN
            else if (!fillGaps) samples[source.toInt()]
            else {
                val index = source.toInt()
                for (i in index downTo maxOf(samples.firstVisible, previous + 1)) {
                    val value = samples[i]
                    if (value.isFinite()) {
                        carried = value
                        break
                    }
                }
                previous = index
                carried
            }
        }
        endpoint
    }
    level != null -> { _ -> level.value }
    else -> null
}

private data class IndexWindow(val left: Double, val right: Double) {
    fun contains(index: Double) = index in left..right
    fun overlaps(start: Double, end: Double) = start <= right && end >= left
}

/** Return the values of the visible part, not the values at offscreen anchors. */
private fun visibleLineValues(
    x1: Double, y1: Double, x2: Double, y2: Double, extend: PineExtend, window: IndexWindow,
): Pair<Double, Double>? {
    if (!y1.isFinite() || !y2.isFinite()) return null
    if (x1 == x2) return if (window.contains(x1)) y1 to y2 else null
    val start = minOf(x1, x2)
    val end = maxOf(x1, x2)
    val startValue = if (x1 < x2) y1 else y2
    val endValue = if (x1 < x2) y2 else y1
    val lo = if (extend.leftward()) window.left else maxOf(start, window.left)
    val hi = if (extend.rightward()) window.right else minOf(end, window.right)
    if (lo > hi) return null
    val distance = end - start
    if (!distance.isFinite()) return null
    return mix(startValue, endValue, (lo - start) / distance) to mix(startValue, endValue, (hi - start) / distance)
}

private fun lineFillPolygon(
    drawing: PineDrawing.LineFill, window: IndexWindow,
    x: (Double, Boolean) -> Double?, y: (Double) -> Double,
): List<PinePolylineVertex> {
    fun endpoints(line: PineDrawing.Line): Pair<PinePolylineVertex, PinePolylineVertex>? {
        val first = PinePolylineVertex(x(line.x1, line.byTime) ?: return null, y(line.y1))
        val second = PinePolylineVertex(x(line.x2, line.byTime) ?: return null, y(line.y2))
        if (!first.x.isFinite() || !first.y.isFinite() || !second.x.isFinite() || !second.y.isFinite()) return null
        return if (first.x <= second.x) first to second else second to first
    }
    val (a, b) = endpoints(drawing.first) ?: return emptyList()
    val (c, d) = endpoints(drawing.second) ?: return emptyList()
    fun at(first: PinePolylineVertex, second: PinePolylineVertex, x: Double) =
        PinePolylineVertex(x, mix(first.y, second.y, (x - first.x) / (second.x - first.x)))

    val canExtend = a.x < b.x && c.x < d.x
    val extendLeft = canExtend && drawing.first.extend.leftward() && drawing.second.extend.leftward()
    val extendRight = canExtend && drawing.first.extend.rightward() && drawing.second.extend.rightward()
    val left = minOf(window.left, a.x, c.x)
    val right = maxOf(window.right, b.x, d.x)
    val vertices = listOf(
        if (extendLeft) at(a, b, left) else a,
        if (extendRight) at(a, b, right) else b,
        if (extendRight) at(c, d, right) else d,
        if (extendLeft) at(c, d, left) else c,
    )
    fun List<PinePolylineVertex>.clip(edge: Double, minimum: Boolean): List<PinePolylineVertex> = buildList {
        fun inside(point: PinePolylineVertex) = if (minimum) point.x >= edge else point.x <= edge
        for (index in this@clip.indices) {
            val first = this@clip[(index + this@clip.size - 1) % this@clip.size]
            val second = this@clip[index]
            if (inside(first) != inside(second)) add(at(first, second, edge))
            if (inside(second)) add(second)
        }
    }
    return vertices.clip(window.left, true).clip(window.right, false)
}

private fun hasMarker(shape: PineShape, color: Int?) = shape != PineShape.TEXT && shape != PineShape.TEXT_OUTLINE && color.visibleColor() != null
private fun hasText(text: String, color: Int?) = text.isNotEmpty() && color.visibleColor() != null

private fun pineLocalIndex(value: Double, byTime: Boolean, candles: List<Candle>, periodMs: Long, barOrigin: Int): Double? =
    pineBarIndex(value, byTime, candles, periodMs)?.let { if (byTime) it - barOrigin else it }

/** Only price-pane relative labels derive a value from a broker candle. All other values are already Pine units. */
internal fun pineLabelValue(
    label: PineDrawing.Label, index: Double, candles: List<Candle>, priceFactor: Double, barOrigin: Int = 0,
): Double {
    val above = label.location == PineLocation.ABOVE_BAR
    if (!label.onPrice || !above && label.location != PineLocation.BELOW_BAR) return label.y
    val anchor = index + barOrigin
    if (!anchor.isFinite() || !priceFactor.isFinite() || priceFactor <= 0.0) return Double.NaN
    val candle = candles.getOrNull(anchor.roundToInt()) ?: return Double.NaN
    return (if (above) candle.high else candle.low).toDouble() / priceFactor
}

/** The interpreter emits marks sorted by target index. Binary search avoids scanning older offscreen marks. */
private fun List<PineMark>.markSlots(slots: IntRange): IntRange {
    fun bound(target: Long): Int {
        var left = 0
        var right = size
        while (left < right) {
            val mid = left + (right - left) / 2
            if (this[mid].index < target) left = mid + 1 else right = mid
        }
        return left
    }
    return bound(slots.first.toLong()) until bound(slots.last.toLong() + 1L)
}

/** Raw Pine values, independent of pixel scale and broker price units. Fractional scrolling is approximated by
 * the outer half-slot edges; rendering below uses the exact pixel viewport. */
internal fun pineValueBounds(
    result: PineResult, range: IntRange, slots: IntRange, candles: List<Candle>, periodMs: Long, barOrigin: Int = 0,
): ClosedFloatingPointRange<Double>? {
    if (slots.isEmpty()) return null
    val window = IndexWindow(slots.first - .5, slots.last + .5)
    var low = Double.POSITIVE_INFINITY
    var high = Double.NEGATIVE_INFINITY
    fun include(value: Double) {
        if (value.isFinite()) {
            low = minOf(low, value)
            high = maxOf(high, value)
        }
    }
    fun includeLine(x1: Double, y1: Double, x2: Double, y2: Double, extend: PineExtend = PineExtend.NONE) {
        if (extend == PineExtend.NONE && window.contains(x1) && window.contains(x2)) {
            if (y1.isFinite() && y2.isFinite()) {
                include(y1)
                include(y2)
            }
            return
        }
        visibleLineValues(x1, y1, x2, y2, extend, window)?.let { (a, b) -> include(a); include(b) }
    }
    for (plot in result.plots) {
        if (!plot.displayed || !plot.width.validSize() || plot.hasBaseline() && !plot.baseline.isFinite()) continue
        val targets = if (plot.offset == 0) slots.intersect(range) else slots
        for (index in plot.sourceSlots(targets)) {
            val value = plot.samples[index]
            if (!value.isFinite() || plot.colorAt(index).visibleColor() == null) continue
            include(value)
            if (plot.hasBaseline() && plot.style != PinePlotStyle.AREA_BREAK) include(plot.baseline)
        }
        val trackIndex = plot.trackIndex
        if (trackIndex >= 0 && plot.colorAt(trackIndex).visibleColor() != null) include(plot.samples[trackIndex])
        if (plot.isLine() || plot.isArea() || plot.joinsMarkers()) plot.forEachSegment(slots) { x1, y1, x2, y2, _ ->
            includeLine(x1, y1, x2, y2)
            if (plot.style == PinePlotStyle.AREA && x1 <= window.right && x2 >= window.left) include(plot.baseline)
        }
    }
    for (level in result.levels) {
        if (level.displayed && level.color.visibleColor() != null && level.width.validSize()) include(level.value)
    }
    result.forEachBand(slots) { _, x1, a1, b1, x2, a2, b2, _, _ ->
        if (x1 < window.right && x2 > window.left) {
            includeLine(x1, a1, x2, a2)
            includeLine(x1, b1, x2, b2)
        }
    }
    for (plot in result.candlePlots) {
        if (!plot.displayed) continue
        for (index in slots.intersect(range)) {
            if (plot.colors.getOrNull(index).visibleColor() == null && plot.wickColors.getOrNull(index).visibleColor() == null &&
                plot.borderColors.getOrNull(index).visibleColor() == null) continue
            include(plot.lows.getOrNull(index) ?: Double.NaN)
            include(plot.highs.getOrNull(index) ?: Double.NaN)
        }
    }
    for (i in result.marks.markSlots(slots)) {
        val mark = result.marks[i]
        if (mark.location == PineLocation.ABSOLUTE && mark.size.validSize() &&
            (hasMarker(mark.shape, mark.color) || hasText(mark.text, mark.textColor))) include(mark.value)
    }
    for (drawing in result.drawings) {
        fun index(x: Double, byTime: Boolean) = pineLocalIndex(x, byTime, candles, periodMs, barOrigin)
        when (drawing) {
            is PineDrawing.LineFill -> {
                if (drawing.color.visibleColor() == null) continue
                lineFillPolygon(drawing, window, ::index) { it }.forEach { include(it.y) }
            }
            is PineDrawing.Line -> {
                if (drawing.color.visibleColor() == null || !drawing.width.validSize()) continue
                val a = index(drawing.x1, drawing.byTime) ?: continue
                val b = index(drawing.x2, drawing.byTime) ?: continue
                if (a != b || drawing.y1 != drawing.y2) includeLine(a, drawing.y1, b, drawing.y2, drawing.extend)
            }
            is PineDrawing.Box -> {
                if (!drawing.top.isFinite() || !drawing.bottom.isFinite()) continue
                val a = index(drawing.left, drawing.byTime) ?: continue
                val b = index(drawing.right, drawing.byTime) ?: continue
                val start = minOf(a, b)
                val end = maxOf(a, b)
                val border = drawing.border.visibleColor() != null && drawing.borderWidth.validSize()
                val body = start < end && drawing.top != drawing.bottom &&
                    (drawing.background.visibleColor() != null || hasText(drawing.text, drawing.textColor))
                if (body && window.overlaps(start, end) || border && window.overlaps(
                        if (drawing.extend.leftward()) window.left else start,
                        if (drawing.extend.rightward()) window.right else end,
                    )) {
                    include(drawing.top)
                    include(drawing.bottom)
                }
            }
            is PineDrawing.Label -> {
                if (drawing.location != PineLocation.ABSOLUTE || !drawing.size.validSize() ||
                    !hasMarker(drawing.shape, drawing.color) && !hasText(drawing.text, drawing.textColor)) continue
                val anchor = index(drawing.x, drawing.byTime) ?: continue
                if (window.contains(anchor)) include(drawing.y)
            }
            is PineDrawing.Polyline -> {
                if (drawing.color.visibleColor() == null && drawing.fill.visibleColor() == null) continue
                val points = if (drawing.orderedBars) drawing.visibleVertices(window.left, window.right) { it }
                else drawing.vertices.mapNotNull { point ->
                    index(point.x, drawing.byTime)?.let { PinePolylineVertex(it, point.y) }
                }
                points.polylineEdges(drawing.closed) { previous, a, b, next ->
                    if (drawing.curved) {
                        val c1 = polylineControl(a, b, previous)
                        val c2 = polylineControl(b, a, next)
                        if (window.overlaps(minOf(a.x, b.x, c1.x, c2.x), maxOf(a.x, b.x, c1.x, c2.x))) {
                            include(minOf(a.y, b.y, c1.y, c2.y))
                            include(maxOf(a.y, b.y, c1.y, c2.y))
                        }
                    } else includeLine(a.x, a.y, b.x, b.y)
                }
            }
        }
    }
    return if (low <= high) low..high else null
}

// Stroke adjacent, same-color segments together. This avoids antialiased seams at
// bends. Keep original floating point samples, clipping and individual hit segments.
private class PineLineRun(private val canvas: DrawScope, width: Float) {
    private val stroke = Stroke(width, join = StrokeJoin.Round)
    private val path = Path()
    private var last = Offset.Unspecified
    private var ink = Color.Unspecified

    fun append(start: Offset, end: Offset, color: Color) {
        if (color != ink) flush()
        if (last != start) path.moveTo(start.x, start.y)
        path.lineTo(end.x, end.y)
        last = end
        ink = color
    }

    fun flush() {
        if (last == Offset.Unspecified) return
        canvas.drawPath(path, ink, style = stroke)
        path.reset()
        last = Offset.Unspecified
    }
}

private class PineWindow(val left: Float, val right: Float, val top: Float, val bottom: Float, val hit: PineVisualHit? = null,
    val chinese: Boolean = true) {
    val valid = left.isFinite() && right.isFinite() && top.isFinite() && bottom.isFinite() &&
        (right - left).validSize() && (bottom - top).validSize()

    fun DrawScope.rect(color: Color, x1: Float, y1: Float, x2: Float, y2: Float) {
        if (!x1.isFinite() || !x2.isFinite() || !y1.isFinite() || !y2.isFinite()) return
        val a = maxOf(left, minOf(x1, x2))
        val b = minOf(right, maxOf(x1, x2))
        val c = maxOf(top, minOf(y1, y2))
        val d = minOf(bottom, maxOf(y1, y2))
        if (a < b && c < d) {
            drawRect(color, Offset(a, c), Size(b - a, d - c))
            hit?.rect(Rect(a, c, b, d))
        }
    }

    /** Bound actual coordinates before submitting paths/strokes to Skia, including vertical rays. */
    fun DrawScope.segment(
        x1: Float, y1: Float, x2: Float, y2: Float, color: Color, width: Float,
        effect: PathEffect? = null, extend: PineExtend = PineExtend.NONE,
        run: PineLineRun? = null, alignRule: Boolean = false,
    ) {
        if (!x1.isFinite() || !x2.isFinite() || !y1.isFinite() || !y2.isFinite() || !width.validSize()) return
        val a = minOf(x1, x2).toDouble()
        val c = (if (x1 <= x2) y1 else y2).toDouble()
        val dx = maxOf(x1, x2).toDouble() - a
        val dy = (if (x1 <= x2) y2 else y1).toDouble() - c
        if (dx == 0.0 && dy == 0.0) return
        var enter = if (extend.leftward()) Double.NEGATIVE_INFINITY else 0.0
        var exit = if (extend.rightward()) Double.POSITIVE_INFINITY else 1.0
        fun clip(p: Double, delta: Double, min: Double, max: Double): Boolean {
            if (delta == 0.0) return p in min..max
            val t1 = (min - p) / delta
            val t2 = (max - p) / delta
            enter = maxOf(enter, minOf(t1, t2))
            exit = minOf(exit, maxOf(t1, t2))
            return enter < exit
        }
        val pad = width.toDouble() / 2
        if (!clip(a, dx, left - pad, right + pad) || !clip(c, dy, top - pad, bottom + pad)) return
        val start = Offset((a + dx * enter).toFloat(), (c + dy * enter).toFloat())
        val end = Offset((a + dx * exit).toFloat(), (c + dy * exit).toFloat())
        if (start.x.isFinite() && start.y.isFinite() && end.x.isFinite() && end.y.isFinite()) {
            when {
                run != null -> run.append(start, end, color)
                alignRule -> drawPixelRule(color, start, end, width, effect)
                else -> drawLine(color, start, end, strokeWidth = width, pathEffect = effect)
            }
            hit?.segment(start, end, width)
        }
    }
}

/** One full-height color strip per loaded bar; backgrounds are intentionally a separate paint pass. */
internal fun DrawScope.drawPineBackground(
    result: PineResult, range: IntRange, left: Float, right: Float, top: Float, bottom: Float, step: Float, x: (Double) -> Float,
) {
    val window = PineWindow(left, right, top, bottom)
    if (!window.valid || !step.validSize()) return
    val indices = range.intersect(result.backgrounds.indices)
    var start = indices.first
    var current: Int? = null
    fun DrawScope.paint(first: Int, last: Int, argb: Int?) {
        if (argb == null) return
        with(window) { rect(Color(argb), x(first.toDouble()) - step / 2f, top, x(last.toDouble()) + step / 2f, bottom) }
    }
    for (index in indices) {
        val color = result.backgrounds[index].visibleColor()
        if (current != color) {
            paint(start, index - 1, current)
            start = index
            current = color
        }
    }
    paint(start, indices.last, current)
}

private fun DrawScope.pineStrokeWidth(width: Float): Float =
    if (width.validSize()) width.coerceAtMost(100f).dp.toPx().takeIf { it.validSize() } ?: 0f else 0f

private fun DrawScope.pineEffect(pattern: PineStroke, width: Float, distance: Double = 0.0): PathEffect? = when (pattern) {
    PineStroke.SOLID -> null
    PineStroke.DASHED, PineStroke.DOTTED -> {
        val dash = if (pattern == PineStroke.DASHED) maxOf(width * 4, 6.dp.toPx()) else width
        val gap = if (pattern == PineStroke.DASHED) maxOf(width * 3, 4.dp.toPx()) else width * 3
        PathEffect.dashPathEffect(floatArrayOf(dash, gap), (distance % (dash + gap)).toFloat())
    }
}

/** Share one of these across scripts in a pane on each paint pass. Shapes do not consume this text-only budget. */
internal class PineTextBudget(maxLayouts: Int = 80) {
    private var remaining = maxLayouts.coerceAtLeast(0)
    val exhausted: Boolean get() = remaining == 0

    fun take(): Boolean {
        if (exhausted) return false
        remaining--
        return true
    }
}

/** Per-paint candidate budget: even invalid/offscreen output must not permit an unbounded amount of work.
 * A simple plot point takes one unit; compound marks/objects reserve their maximum strokes in advance. */
internal class PineGeometryBudget(limit: Int = 16_000) {
    var remaining: Int = limit.coerceAtLeast(0)
        private set
    val exhausted: Boolean get() = remaining == 0

    fun take(units: Int = 1): Boolean {
        if (units <= 0 || units > remaining) return false
        remaining -= units
        return true
    }
}

private fun PineShape.geometryCost() = when (this) {
    PineShape.ARROW_UP, PineShape.ARROW_DOWN -> 4
    PineShape.CROSS, PineShape.X_CROSS, PineShape.LABEL_UP, PineShape.LABEL_DOWN, PineShape.LABEL_LEFT, PineShape.LABEL_RIGHT,
    PineShape.LABEL_UPPER_LEFT, PineShape.LABEL_UPPER_RIGHT, PineShape.LABEL_LOWER_LEFT, PineShape.LABEL_LOWER_RIGHT, PineShape.FLAG -> 3
    PineShape.TEXT -> 1
    else -> 2
}

/** A finite nonpositive baseline outside a log scale maps to its low edge, not necessarily the pixel bottom. */
internal fun pineBaselineY(baseline: Double, nonPositiveBaselineY: Float, y: (Double) -> Float): Float {
    if (!baseline.isFinite()) return Float.NaN
    val row = y(baseline)
    return when {
        row.isFinite() -> row
        baseline <= 0.0 && nonPositiveBaselineY.isFinite() -> nonPositiveBaselineY
        else -> Float.NaN
    }
}

/** The caller selects one panel and owns its clip, axes and legend. x and y are the replay's bar index and raw Pine value.
 * [barOrigin] is the global index of replay bar zero in the full [candles] list. */
internal fun DrawScope.drawPineVisuals(
    result: PineResult, range: IntRange, slots: IntRange, candles: List<Candle>, periodMs: Long,
    left: Float, right: Float, top: Float, bottom: Float, step: Float, textMeasurer: TextMeasurer,
    priceFactor: Double = 1.0, barOrigin: Int = 0, textBudget: PineTextBudget = PineTextBudget(),
    geometryBudget: PineGeometryBudget = PineGeometryBudget(), nonPositiveBaselineY: Float = Float.NaN,
    tooltip: PineTooltipHover? = null, hit: PineVisualHit? = null, chinese: Boolean = true,
    x: (Double) -> Float, y: (Double) -> Float,
) {
    val window = PineWindow(left, right, top, bottom, hit, chinese)
    if (!window.valid || !step.validSize() || slots.isEmpty() || geometryBudget.exhausted) return
    with(window) {
        // Reserve recent objects before spending the rest on dense data, but preserve the original z-order.
        val drawings = result.drawings
        var firstDrawing = drawings.size
        while (firstDrawing > 0) {
            val cost = when (val drawing = drawings[firstDrawing - 1]) {
                is PineDrawing.Line -> 1 + drawing.arrows.count
                is PineDrawing.LineFill -> 1
                is PineDrawing.Box -> 6 // four edges, fill, text
                is PineDrawing.Label -> drawing.shape.geometryCost()
                is PineDrawing.Polyline -> drawing.vertices.size + 1 + drawing.arrows.count
            }
            if (!geometryBudget.take(cost)) break
            firstDrawing--
        }
        val levels = result.levels
        var levelCount = 0
        while (levelCount < levels.size && geometryBudget.take()) levelCount++

        val visibleMarks = result.marks.markSlots(slots)
        var firstMark = visibleMarks.last + 1
        // Do not let a run of markers crowd out all plot data. The newest marks get the available space.
        val hasPlots = result.plots.any { it.displayed } || result.candlePlots.any { it.displayed }
        val markLimit = if (!hasPlots && result.fills.isEmpty()) geometryBudget.remaining else geometryBudget.remaining / 3
        var markWork = 0
        while (firstMark > visibleMarks.first) {
            val cost = result.marks[firstMark - 1].shape.geometryCost()
            if (cost > markLimit - markWork || !geometryBudget.take(cost)) break
            markWork += cost
            firstMark--
        }
        val fillBudget = PineGeometryBudget(if (hasPlots) geometryBudget.remaining / 2 else geometryBudget.remaining)
        fun paintFill(fill: PineFill) {
            if (geometryBudget.exhausted || fillBudget.exhausted) return
            val before = fillBudget.remaining
            drawPineBands(this@drawPineVisuals, result.copy(fills = listOf(fill)), slots, fillBudget, x, y)
            geometryBudget.take(before - fillBudget.remaining)
        }
        fun paintLevel(level: PineLevel) {
            val color = level.color.visibleColor() ?: return
            val width = pineStrokeWidth(level.width)
            if (!level.displayed || !width.validSize() || !level.value.isFinite()) return
            val row = y(level.value)
            segment(left, row, right, row, Color(color), width, pineEffect(level.pattern, width), alignRule = true)
        }
        fun paintPlot(plot: PinePlot) {
            if (geometryBudget.exhausted || !plot.displayed) return
            val width = pineStrokeWidth(plot.width)
            if (!width.validSize()) return
            val trackIndex = plot.trackIndex
            if (trackIndex >= 0 && geometryBudget.take()) plot.colorAt(trackIndex).visibleColor()?.let {
                val row = y(plot.samples[trackIndex])
                segment(left, row, right, row, Color(it), width, pineEffect(PineStroke.DOTTED, width), alignRule = true)
            }
            val baseline = if (plot.hasBaseline()) pineBaselineY(plot.baseline, nonPositiveBaselineY, y) else Float.NaN
            if (plot.hasBaseline() && !baseline.isFinite()) return
            if (plot.isArea()) {
                plot.forEachSegment(slots, geometryBudget) { a, av, b, bv, color ->
                    val x1 = x(a)
                    val x2 = x(b)
                    val y1 = y(av)
                    val y2 = y(bv)
                    if (x1.isFinite() && x2.isFinite() && y1.isFinite() && y2.isFinite()) {
                        val outline = Color(color)
                        drawPinePolygon(outline, Offset(x1, y1), Offset(x2, y2), Offset(x2, baseline), Offset(x1, baseline))
                        if (geometryBudget.take()) segment(x1, y1, x2, y2, outline, width, pineEffect(plot.pattern, width))
                    }
                }
                return
            }
            if (plot.isLine() || plot.joinsMarkers()) {
                val lineWidth = if (plot.joinsMarkers()) 1f else width
                val joined = if (plot.isLine() && !plot.isStep() && plot.pattern == PineStroke.SOLID)
                    PineLineRun(this@drawPineVisuals, lineWidth) else null
                var distance = 0.0
                var previous = Offset.Unspecified
                plot.forEachSegment(slots, geometryBudget) { x1, y1, x2, y2, color ->
                    val start = Offset(x(x1), y(y1))
                    val end = Offset(x(x2), y(y2))
                    if (previous != start) distance = 0.0
                    segment(start.x, start.y, end.x, end.y, Color(color), lineWidth, pineEffect(plot.pattern, lineWidth, distance),
                        run = joined, alignRule = plot.isStep())
                    if (plot.pattern != PineStroke.SOLID && start.x.isFinite() && start.y.isFinite() && end.x.isFinite() && end.y.isFinite())
                        distance += kotlin.math.hypot(end.x.toDouble() - start.x, end.y.toDouble() - start.y)
                    previous = end
                }
                joined?.flush()
                if (plot.isLine() && plot.style != PinePlotStyle.STEPLINE_DIAMOND) return
            }
            val targets = if (plot.offset == 0) slots.intersect(range) else slots
            val cost = if (plot.style == PinePlotStyle.CROSS) 2 else 1
            for (index in plot.sourceSlots(targets)) {
                if (!geometryBudget.take(cost)) break
                val color = Color(plot.colorAt(index).visibleColor() ?: continue)
                val value = plot.samples[index]
                if (!value.isFinite()) continue
                val px = x(index.toDouble() + plot.offset)
                val py = y(value)
                if (!px.isFinite() || !py.isFinite()) continue
                when (plot.style) {
                    PinePlotStyle.HISTOGRAM, PinePlotStyle.COLUMNS -> {
                        val half = (if (plot.style == PinePlotStyle.COLUMNS) step * plot.columnFraction / 2f else minOf(step, width) / 2f)
                        rect(color, px - half, py, px + half, if (py == baseline) py + 1f else baseline)
                    }
                    PinePlotStyle.CIRCLES -> if (inMarkerWindow(px, py, width)) {
                        val center = Offset(px, py)
                        drawCircle(color, width / 2f, center)
                        hit?.circle(center, width / 2f)
                    }
                    PinePlotStyle.STEPLINE_DIAMOND -> {
                        val previous = plot.samples[index - 1]
                        if (previous.isFinite() && previous != value && inMarkerWindow(px, py, width * 2f)) {
                            drawGlyph(px, py, maxOf(2f, width * 1.4f), PineShape.DIAMOND, color)
                            hit?.circle(Offset(px, py), width * 1.4f)
                        }
                    }
                    PinePlotStyle.CROSS -> {
                        segment(px - width, py, px + width, py, color, width / 2f)
                        segment(px, py - width, px, py + width, color, width / 2f)
                    }
                    else -> Unit
                }
            }
        }
        fun paintCandles(plot: PineCandlePlot) {
            if (!plot.displayed) return
            val half = maxOf(0.5f, step * .35f)
            val width = plot.strokeWidth ?: maxOf(1f, minOf(step * .12f, 2f))
            for (index in slots.intersect(range)) {
                val open = plot.opens.getOrNull(index) ?: continue
                val high = plot.highs.getOrNull(index) ?: continue
                val low = plot.lows.getOrNull(index) ?: continue
                val close = plot.closes.getOrNull(index) ?: continue
                if (!open.isFinite() || !high.isFinite() || !low.isFinite() || !close.isFinite()) continue
                val fill = plot.colorAt(index).visibleColor()
                val wick = plot.wickColors.getOrNull(index)?.withPineRgb(plot.overrideRgb, plot.overrideOpacity).visibleColor()
                val border = plot.borderColors.getOrNull(index)?.withPineRgb(plot.overrideRgb, plot.overrideOpacity).visibleColor()
                if (fill == null && wick == null && border == null) continue
                if (!geometryBudget.take(if (plot.ohlcBar) 3 else 6)) break
                val px = x(index.toDouble()); val openY = y(open); val closeY = y(close)
                if (!px.isFinite() || !openY.isFinite() || !closeY.isFinite()) continue
                if (plot.ohlcBar) {
                    val color = Color(fill ?: continue)
                    segment(px, y(high), px, y(low), color, width)
                    segment(px - half, openY, px, openY, color, width)
                    segment(px, closeY, px + half, closeY, color, width)
                    continue
                }
                wick?.let { segment(px, y(high), px, y(low), Color(it), width) }
                val a = minOf(openY, closeY); val b = maxOf(maxOf(openY, closeY), a + 1f)
                fill?.let { rect(Color(it), px - half, a, px + half, b) }
                border?.let {
                    val color = Color(it)
                    segment(px - half, a, px + half, a, color, width); segment(px - half, b, px + half, b, color, width)
                    segment(px - half, a, px - half, b, color, width); segment(px + half, a, px + half, b, color, width)
                }
            }
        }
        // Measure newest visible object text first, then newest plot marks. Replay the original paint order below.
        fun index(value: Double, byTime: Boolean) = pineLocalIndex(value, byTime, candles, periodMs, barOrigin)
        val layouts = HashMap<Int, TextLayoutResult>()
        for (i in drawings.lastIndex downTo firstDrawing) {
            if (textBudget.exhausted) break
            val drawing = drawings[i]
            val layout = when (drawing) {
                is PineDrawing.Box -> {
                    if (!hasText(drawing.text, drawing.textColor) || !drawing.top.isFinite() || !drawing.bottom.isFinite()) continue
                    val a = index(drawing.left, drawing.byTime) ?: continue
                    val b = index(drawing.right, drawing.byTime) ?: continue
                    measureBoxText(this@drawPineVisuals, x(a), y(drawing.top), x(b), y(drawing.bottom), drawing, textMeasurer, textBudget)
                }
                is PineDrawing.Label -> {
                    if (!hasText(drawing.text, drawing.textColor)) continue
                    val anchor = index(drawing.x, drawing.byTime) ?: continue
                    val value = pineLabelValue(drawing, anchor, candles, priceFactor, barOrigin)
                    measureMarkerText(this@drawPineVisuals, x(anchor), value, drawing.location, drawing.size, drawing.onPrice,
                        drawing.text, drawing.textColor, textMeasurer, textBudget, y, drawing.textAlign, drawing.monospace, drawing.textFormatting)
                }
                else -> null
            }
            if (layout != null) layouts[i] = layout
            if (textBudget.exhausted) break
        }
        val markLayouts = HashMap<Int, TextLayoutResult>()
        for (i in visibleMarks.last downTo firstMark) {
            if (textBudget.exhausted) break
            val mark = result.marks[i]
            val layout = measureMarkerText(this@drawPineVisuals, x(mark.index.toDouble()), mark.value, mark.location, mark.size,
                mark.onPrice, mark.text, mark.textColor, textMeasurer, textBudget, y)
            if (layout != null) markLayouts[i] = layout
        }
        val hitBounds: ((Rect) -> Unit)? = hit?.let { probe -> { bounds -> probe.rect(bounds, padded = true) } }
        fun paintMarks(site: Int? = null) {
            for (i in firstMark..visibleMarks.last) {
                val mark = result.marks[i]
                if (site != null && mark.siteId != site) continue
                if (mark.arrow != null) {
                    val ink = mark.color.visibleColor()?.let(::Color) ?: continue
                    val px = x(mark.index.toDouble())
                    val up = mark.shape == PineShape.ARROW_UP
                    val direction = if (up) 1f else -1f
                    val height = mark.size
                    val gap = 2.dp.toPx()
                    val tip = if (mark.onPrice) y(mark.value) + direction * gap
                        else if (up) bottom - height - gap else top + height + gap
                    if (!inMarkerWindow(px, tip, height + gap)) continue
                    val stem = tip + direction * height
                    val head = minOf(8f, height * .6f)
                    val shoulder = tip + direction * head
                    segment(px, tip, px, stem, ink, 1.5f)
                    segment(px, tip, px - head * .55f, shoulder, ink, 1.5f)
                    segment(px, tip, px + head * .55f, shoulder, ink, 1.5f)
                    continue
                }
                drawMarkerIn(this@drawPineVisuals, x(mark.index.toDouble()), mark.value, mark.location, mark.shape,
                    mark.color, mark.size, mark.onPrice, markLayouts[i], y, hitBounds)
            }
        }
        if (result.explicitPlotZorder && result.visualOrder.isNotEmpty()) {
            val plots = result.plots.associateBy { it.id }
            val candlesById = result.candlePlots.associateBy { it.id }
            val fills = result.fills.associateBy { it.id }
            val displayedLevels = levels.take(levelCount).associateBy { it.id }
            for (id in result.visualOrder) {
                fills[id]?.let(::paintFill)
                displayedLevels[id]?.let(::paintLevel)
                plots[id]?.let(::paintPlot)
                candlesById[id]?.let(::paintCandles)
                paintMarks(id)
            }
        } else {
            result.fills.forEach(::paintFill)
            levels.take(levelCount).forEach(::paintLevel)
            result.plots.forEach(::paintPlot)
            result.candlePlots.forEach(::paintCandles)
            paintMarks()
        }
        for (i in firstDrawing..drawings.lastIndex) {
            when (val drawing = drawings[i]) {
                is PineDrawing.LineFill -> {
                    val color = drawing.color.visibleColor() ?: continue
                    val vertices = lineFillPolygon(drawing, IndexWindow(left.toDouble(), right.toDouble()),
                        { value, byTime -> index(value, byTime)?.let(x)?.toDouble() }, { value -> y(value).toDouble() })
                    if (vertices.size < 3 || vertices.any { !it.y.isFinite() }) continue
                    val limit = 8.0 * (bottom - top)
                    val path = Path().apply {
                        for ((vertex, point) in vertices.withIndex()) {
                            val row = point.y.coerceIn(top - limit, bottom + limit).toFloat()
                            if (vertex == 0) moveTo(point.x.toFloat(), row) else lineTo(point.x.toFloat(), row)
                        }
                        close()
                    }
                    drawPath(path, Color(color))
                    hit?.path(path, filled = true)
                }
                is PineDrawing.Line -> {
                    val color = drawing.color.visibleColor() ?: continue
                    val width = pineStrokeWidth(drawing.width)
                    if (!width.validSize() || !drawing.y1.isFinite() || !drawing.y2.isFinite()) continue
                    val a = index(drawing.x1, drawing.byTime) ?: continue
                    val b = index(drawing.x2, drawing.byTime) ?: continue
                    val from = Offset(x(a), y(drawing.y1))
                    val to = Offset(x(b), y(drawing.y2))
                    segment(from.x, from.y, to.x, to.y, Color(color), width, pineEffect(drawing.pattern, width), drawing.extend)
                    if (drawing.arrows.first) drawPineArrow(from, to, Color(color), width, hit)
                    if (drawing.arrows.last) drawPineArrow(to, from, Color(color), width, hit)
                }
                is PineDrawing.Box -> {
                    val a = index(drawing.left, drawing.byTime) ?: continue
                    val b = index(drawing.right, drawing.byTime) ?: continue
                    if (!drawing.top.isFinite() || !drawing.bottom.isFinite()) continue
                    drawBoxIn(this@drawPineVisuals, x(a), y(drawing.top), x(b), y(drawing.bottom), drawing, layouts[i])
                }
                is PineDrawing.Label -> {
                    val anchor = index(drawing.x, drawing.byTime) ?: continue
                    val value = pineLabelValue(drawing, anchor, candles, priceFactor, barOrigin)
                    val hover: ((Rect) -> Unit)? = if (tooltip != null && drawing.tooltip.isNotBlank()) {
                        { bounds ->
                            tooltip.hit(bounds, Rect(left, top, right, bottom), drawing.tooltip)
                            hitBounds?.invoke(bounds)
                        }
                    } else hitBounds
                    drawMarkerIn(this@drawPineVisuals, x(anchor), value, drawing.location, drawing.shape, drawing.color,
                        drawing.size, drawing.onPrice, layouts[i], y, hover)
                }
                is PineDrawing.Polyline -> drawPinePolyline(drawing, { index(it, drawing.byTime)?.let(x) }, y, hit, left, right)
            }
        }
    }
}

private inline fun List<PinePolylineVertex>.polylineEdges(
    closed: Boolean, edge: (PinePolylineVertex, PinePolylineVertex, PinePolylineVertex, PinePolylineVertex) -> Unit,
) {
    if (size < 2) return
    val wrap = closed && size > 2
    for (i in 0 until if (wrap) size else lastIndex) {
        val next = (i + 1) % size
        val previous = if (i > 0) i - 1 else if (wrap) lastIndex else 0
        val following = if (next < lastIndex) next + 1 else if (wrap) 0 else lastIndex
        edge(this[previous], this[i], this[next], this[following])
    }
}

/** Tangents at each vertex are shared by its incoming and outgoing cubic segments. */
private fun polylineControl(point: PinePolylineVertex, toward: PinePolylineVertex, away: PinePolylineVertex) =
    PinePolylineVertex(point.x + toward.x / 6 - away.x / 6, point.y + toward.y / 6 - away.y / 6)

// Keep the segment crossing each edge, including repeated x coordinates at the edge itself.
// Called only for ordered bar indices with an increasing horizontal chart transform.
private inline fun PineDrawing.Polyline.visibleVertices(
    left: Double, right: Double, project: (Double) -> Double,
): List<PinePolylineVertex> {
    if (vertices.size < 2) return vertices
    var lo = 0
    var hi = vertices.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (project(vertices[mid].x) < left) lo = mid + 1 else hi = mid
    }
    val first = maxOf(0, lo - 1)
    hi = vertices.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (project(vertices[mid].x) <= right) lo = mid + 1 else hi = mid
    }
    return vertices.subList(first, minOf(vertices.size, lo + 1))
}

private fun DrawScope.drawPinePolyline(
    drawing: PineDrawing.Polyline, x: (Double) -> Float?, y: (Double) -> Float, hit: PineVisualHit?,
    left: Float, right: Float,
) {
    val outline = drawing.color.visibleColor()
    val fill = drawing.fill.visibleColor()
    if (outline == null && fill == null) return
    val width = pineStrokeWidth(drawing.width)
    // Keep full geometry for fills, hit testing, arrows and dash phase. Clipping an ordinary
    // stroke needs one adjacent vertex per side plus a margin for thick strokes and AA.
    if (drawing.orderedBars && fill == null && hit == null && drawing.pattern == PineStroke.SOLID &&
        drawing.arrows == PineLineArrows.NONE && outline != null && width.validSize()) {
        val margin = width.toDouble() + 2.0
        val visible = drawing.visibleVertices(left - margin, right + margin) { x(it)?.toDouble() ?: Double.NaN }
        if (visible.size < 2) return
        // Log axes may discard nonpositive endpoints. In that case let the full path find
        // the next valid neighbor so clipping cannot change which vertices are connected.
        fun valid(point: PinePolylineVertex) = x(point.x)?.isFinite() == true && y(point.y).isFinite()
        if (valid(visible.first()) && valid(visible.last())) {
            val path = Path()
            for (i in visible.indices) {
                val point = visible[i]
                val px = x(point.x) ?: continue
                val py = y(point.y)
                if (!px.isFinite() || !py.isFinite()) continue
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path, Color(outline), style = Stroke(width, join = StrokeJoin.Round))
            return
        }
    }
    val points = drawing.vertices.mapNotNull { vertex ->
        val px = x(vertex.x) ?: return@mapNotNull null
        val py = y(vertex.y)
        if (px.isFinite() && py.isFinite()) PinePolylineVertex(px.toDouble(), py.toDouble()) else null
    }
    if (points.size < 2) return
    val path = Path().apply {
        val start = points.first()
        moveTo(start.x.toFloat(), start.y.toFloat())
        points.polylineEdges(drawing.closed) { previous, a, b, next ->
            if (drawing.curved) {
                val c1 = polylineControl(a, b, previous)
                val c2 = polylineControl(b, a, next)
                cubicTo(c1.x.toFloat(), c1.y.toFloat(), c2.x.toFloat(), c2.y.toFloat(), b.x.toFloat(), b.y.toFloat())
            } else lineTo(b.x.toFloat(), b.y.toFloat())
        }
        if (drawing.closed) close()
    }
    if (fill != null && points.size >= 3) {
        drawPath(path, Color(fill))
        hit?.path(path, filled = true)
    }
    if (outline != null && width.validSize()) {
        val ink = Color(outline)
        drawPath(path, ink, style = Stroke(width, join = StrokeJoin.Round, pathEffect = pineEffect(drawing.pattern, width)))
        if (hit != null) {
            if (drawing.curved) hit.path(path, filled = false, strokeWidth = width)
            else points.polylineEdges(drawing.closed) { _, a, b, _ -> hit.segment(a.offset(), b.offset(), width) }
        }
        if (!drawing.closed) {
            if (drawing.arrows.first) drawPineArrow(points[0].offset(), points[1].offset(), ink, width, hit)
            if (drawing.arrows.last) drawPineArrow(points.last().offset(), points[points.lastIndex - 1].offset(), ink, width, hit)
        }
    }
}

private fun PinePolylineVertex.offset() = Offset(x.toFloat(), y.toFloat())

private fun DrawScope.drawPineArrow(tip: Offset, away: Offset, color: Color, width: Float, hit: PineVisualHit?) {
    val length = maxOf(7.dp.toPx(), width * 3f)
    if (tip.x !in -length..size.width + length || tip.y !in -length..size.height + length) return
    val arrow = pineArrowBase(tip, away, length) ?: return
    drawPinePolygon(color, tip, arrow.first, arrow.second, hit = hit)
}

private fun pineArrowBase(tip: Offset, away: Offset, length: Float): Pair<Offset, Offset>? {
    // Normalize in Double so a long, mostly offscreen line keeps its direction.
    val dx = away.x.toDouble() - tip.x
    val dy = away.y.toDouble() - tip.y
    val distance = kotlin.math.hypot(dx, dy)
    if (distance == 0.0 || !distance.isFinite()) return null
    val along = minOf(distance, length.toDouble())
    val base = Offset((tip.x + dx / distance * along).toFloat(), (tip.y + dy / distance * along).toFloat())
    val normal = Offset((-dy / distance * along * .45).toFloat(), (dx / distance * along * .45).toFloat())
    return (base + normal) to (base - normal)
}

internal class PineTooltipHover(private val pointer: Offset, private val chinese: Boolean = true) {
    private var content: String? = null

    fun hit(bounds: Rect, clip: Rect, text: String) {
        if (bounds.contains(pointer) && clip.contains(pointer)) content = if (chinese) pineChineseHelp(text) else text
    }

    fun draw(scope: DrawScope, measurer: TextMeasurer, fill: Color, ink: Color) = with(scope) {
        val text = content ?: return@with
        val padding = 6.dp.toPx()
        val maxWidth = (minOf(size.width, 320.dp.toPx()) - 2 * padding).toInt()
        val maxHeight = (size.height - 2 * padding).toInt()
        if (maxWidth < 1 || maxHeight < 1) return@with
        val layout = measurer.measure(text, TextStyle(color = ink, fontSize = 12.sp),
            overflow = TextOverflow.Ellipsis, constraints = Constraints(maxWidth = maxWidth, maxHeight = maxHeight))
        val box = Size(layout.size.width + 2 * padding, layout.size.height + 2 * padding)
        val left = (pointer.x + padding).coerceIn(0f, (size.width - box.width).coerceAtLeast(0f))
        val above = pointer.y - box.height - padding
        val top = (if (above >= 0f) above else pointer.y + padding).coerceIn(0f, (size.height - box.height).coerceAtLeast(0f))
        drawRoundRect(fill, Offset(left, top), box, CornerRadius(padding / 2))
        drawText(layout, topLeft = Offset(left + padding, top + padding))
    }
}

/** The normal chart clip does the final clipping. Clamp only extreme rows before feeding a polygon to the backend. */
private fun Path.addPinePolygon(a: Offset, b: Offset, c: Offset, d: Offset = Offset.Unspecified) {
    moveTo(a.x, a.y)
    lineTo(b.x, b.y)
    lineTo(c.x, c.y)
    if (d != Offset.Unspecified) lineTo(d.x, d.y)
    close()
}

private fun DrawScope.drawPinePolygon(color: Color, a: Offset, b: Offset, c: Offset, d: Offset = Offset.Unspecified,
    hit: PineVisualHit? = null) {
    val path = Path().apply { addPinePolygon(a, b, c, d) }
    drawPath(path, color)
    hit?.path(path, filled = true)
}

private fun PineWindow.inMarkerWindow(x: Float, y: Float, pad: Float) =
    x.isFinite() && y.isFinite() && x in left - pad..right + pad && y in top - pad..bottom + pad

internal fun pineObjectTextStyle(color: Int, size: Float, monospace: Boolean, formatting: Int,
    align: TextAlign = TextAlign.Unspecified): TextStyle = TextStyle(
    color = Color(color), fontSize = size.sp, textAlign = align,
    fontFamily = FontFamily.Monospace.takeIf { monospace },
    fontWeight = FontWeight.Bold.takeIf { formatting and 1 != 0 },
    fontStyle = FontStyle.Italic.takeIf { formatting and 2 != 0 },
)

private fun pineText(textMeasurer: TextMeasurer, text: String, color: Int, size: Float, maxWidth: Int,
    align: TextAlign = TextAlign.Unspecified, monospace: Boolean = false, formatting: Int = 0): TextLayoutResult =
    textMeasurer.measure(text.take(512), pineObjectTextStyle(color, size, monospace, formatting, align),
        overflow = TextOverflow.Ellipsis,
        maxLines = 4, constraints = Constraints(maxWidth = maxWidth.coerceIn(1, 2048)))

private fun PineWindow.measureBoxText(
    scope: DrawScope, x1: Float, y1: Float, x2: Float, y2: Float, box: PineDrawing.Box,
    textMeasurer: TextMeasurer, budget: PineTextBudget,
): TextLayoutResult? {
    val ink = box.textColor.visibleColor() ?: return null
    if (!x1.isFinite() || !x2.isFinite() || !y1.isFinite() || !y2.isFinite()) return null
    val a = minOf(x1, x2)
    val b = maxOf(x1, x2)
    val c = minOf(y1, y2)
    val d = maxOf(y1, y2)
    if (box.text.isEmpty() || a >= b || c >= d || b <= left || a >= right || d <= top || c >= bottom) return null
    val padding = with(scope) { 3.dp.toPx() }
    val available = (b.toDouble() - a - 2 * padding).coerceAtMost(2048.0).toInt()
    if (box.wrapText && available < 1 || !budget.take()) return null
    val height = (d.toDouble() - c - 2 * padding).coerceIn(1.0, 2048.0).toInt()
    return textMeasurer.measure(if (chinese) pineChineseDrawingText(box.text) else box.text,
        pineObjectTextStyle(ink, box.textSize, box.monospace, box.textFormatting, TextAlign.Unspecified),
        softWrap = box.wrapText, overflow = TextOverflow.Clip,
        constraints = if (box.wrapText) Constraints(maxWidth = available, maxHeight = height) else Constraints())
}

private fun PineWindow.markerRow(
    value: Double, location: PineLocation, radius: Float, gap: Float, onPrice: Boolean, y: (Double) -> Float,
): Float = when {
    location == PineLocation.TOP || location == PineLocation.ABOVE_BAR && !onPrice -> minOf(bottom, top + radius + gap)
    location == PineLocation.BOTTOM || location == PineLocation.BELOW_BAR && !onPrice -> maxOf(top, bottom - radius - gap)
    !value.isFinite() -> Float.NaN
    location == PineLocation.ABOVE_BAR -> y(value) - radius - gap
    location == PineLocation.BELOW_BAR -> y(value) + radius + gap
    else -> y(value)
}

private fun PineWindow.measureMarkerText(
    scope: DrawScope, px: Float, value: Double, location: PineLocation, size: Float, onPrice: Boolean,
    text: String, textColor: Int?, textMeasurer: TextMeasurer, budget: PineTextBudget, y: (Double) -> Float,
    align: PineTextAlign? = null, monospace: Boolean = false, formatting: Int = 0,
): TextLayoutResult? {
    val ink = textColor.visibleColor() ?: return null
    if (text.isEmpty() || !size.validSize()) return null
    val unit = size.coerceAtMost(100f)
    val radius = with(scope) { unit.dp.toPx() / 2f }
    val gap = with(scope) { 2.dp.toPx() }
    if (!radius.validSize()) return null
    val row = markerRow(value, location, radius, gap, onPrice, y)
    val available = (right - left).coerceAtMost(512f).toInt()
    if (!inMarkerWindow(px, row, maxOf(radius * 6, available / 2f)) || !budget.take()) return null
    val textAlign = when (align) {
        PineTextAlign.LEFT -> TextAlign.Left
        PineTextAlign.CENTER -> TextAlign.Center
        PineTextAlign.RIGHT -> TextAlign.Right
        null -> TextAlign.Unspecified
    }
    return pineText(textMeasurer, if (chinese) pineChineseDrawingText(text) else text, ink, unit, available, textAlign, monospace, formatting)
}

private fun PineWindow.drawPineBands(
    scope: DrawScope, result: PineResult, slots: IntRange, budget: PineGeometryBudget, x: (Double) -> Float, y: (Double) -> Float,
) = with(scope) {
    val paths = linkedMapOf<Int, Path>()
    var activeFill = -1
    var contours = 0
    fun flush() {
        for ((argb, path) in paths) {
            drawPath(path, Color(argb))
            hit?.path(path, filled = true)
        }
        paths.clear()
        contours = 0
    }
    val lo = top - 1_000_000f
    val hi = bottom + 1_000_000f
    result.forEachBand(slots, budget) { fill, i1, v1, w1, i2, v2, w2, argb, sourceIndex ->
        val x1 = x(i1)
        val x2 = x(i2)
        if (!x1.isFinite() || !x2.isFinite() || x1 == x2 || maxOf(x1, x2) <= left || minOf(x1, x2) >= right) return@forEachBand
        val a1 = y(v1)
        val b1 = y(w1)
        val a2 = y(v2)
        val b2 = y(w2)
        if (!a1.isFinite() || !b1.isFinite() || !a2.isFinite() || !b2.isFinite() ||
            maxOf(a1, b1, a2, b2) <= top || minOf(a1, b1, a2, b2) >= bottom) return@forEachBand
        val gradient = result.fills[fill].gradient
        if (gradient != null) {
            flush()
            val topValue = gradient.top.getOrNull(sourceIndex) ?: return@forEachBand
            val bottomValue = gradient.bottom.getOrNull(sourceIndex) ?: return@forEachBand
            val topColor = gradient.topColors.getOrNull(sourceIndex) ?: return@forEachBand
            val bottomColor = gradient.bottomColors.getOrNull(sourceIndex) ?: return@forEachBand
            val topY = y(topValue); val bottomY = y(bottomValue)
            if (!topY.isFinite() || !bottomY.isFinite()) return@forEachBand
            val path = Path().apply { addPinePolygon(Offset(x1, a1.coerceIn(lo, hi)), Offset(x2, a2.coerceIn(lo, hi)),
                Offset(x2, b2.coerceIn(lo, hi)), Offset(x1, b1.coerceIn(lo, hi))) }
            if (topY == bottomY) drawPath(path, Color(bottomColor)) else {
                val colors = if (topY < bottomY) listOf(Color(topColor), Color(bottomColor)) else listOf(Color(bottomColor), Color(topColor))
                drawPath(path, Brush.verticalGradient(colors, minOf(topY, bottomY), maxOf(topY, bottomY)))
            }
            if (topColor ushr 24 != 0 || bottomColor ushr 24 != 0) hit?.path(path, filled = true)
            return@forEachBand
        }
        // One fill's slices occupy disjoint x intervals. Batch their colors, but never reorder different fills.
        if (fill != activeFill || contours == 128 || paths.size == 8 && argb !in paths) flush()
        activeFill = fill
        contours++
        paths.getOrPut(argb) { Path() }.addPinePolygon(Offset(x1, a1.coerceIn(lo, hi)), Offset(x2, a2.coerceIn(lo, hi)),
            Offset(x2, b2.coerceIn(lo, hi)), Offset(x1, b1.coerceIn(lo, hi)))
    }
    flush()
}

private fun PineWindow.drawBoxIn(
    scope: DrawScope, x1: Float, y1: Float, x2: Float, y2: Float, box: PineDrawing.Box, text: TextLayoutResult?,
) = with(scope) {
    if (!x1.isFinite() || !x2.isFinite() || !y1.isFinite() || !y2.isFinite()) return@with
    val a = minOf(x1, x2)
    val b = maxOf(x1, x2)
    val c = minOf(y1, y2)
    val d = maxOf(y1, y2)
    box.background.visibleColor()?.let { rect(Color(it), a, c, b, d) }
    val edge = box.border.visibleColor()
    val width = pineStrokeWidth(box.borderWidth)
    if (edge != null && width.validSize()) {
        val color = Color(edge)
        val effect = pineEffect(box.borderPattern, width)
        // Pine extends the horizontal borders only, rather than stretching the box or moving its vertical edges.
        val from = if (box.extend.leftward()) minOf(a, left) else a
        val to = if (box.extend.rightward()) maxOf(b, right) else b
        segment(from, c, to, c, color, width, effect)
        if (d != c) segment(from, d, to, d, color, width, effect)
        segment(a, c, a, d, color, width, effect)
        if (a != b) segment(b, c, b, d, color, width, effect)
    }
    if (text == null || a >= b || c >= d || b <= left || a >= right || d <= top || c >= bottom) return@with
    val centerX = a / 2f + b / 2f
    val centerY = c / 2f + d / 2f
    val padding = 3.dp.toPx()
    val originX = when (box.textAlign) {
        PineTextAlign.LEFT -> a + padding
        PineTextAlign.CENTER -> centerX - text.size.width / 2f
        PineTextAlign.RIGHT -> b - padding - text.size.width
    }
    val originY = when (box.textVertical) {
        PineTextVertical.TOP -> c + padding
        PineTextVertical.CENTER -> centerY - text.size.height / 2f
        PineTextVertical.BOTTOM -> d - padding - text.size.height
    }
    val origin = Offset(originX, originY)
    if (!inMarkerWindow(centerX, centerY, maxOf(text.size.width, text.size.height).toFloat())) return@with
    val textClip = if (box.wrapText) Rect(maxOf(left, a), maxOf(top, c), minOf(right, b), minOf(bottom, d))
        else Rect(left, top, right, bottom)
    clipRect(textClip.left, textClip.top, textClip.right, textClip.bottom) { drawText(text, topLeft = origin) }
    if (hit != null) {
        val textBounds = Rect(origin, Size(text.size.width.toFloat(), text.size.height.toFloat())).intersect(textClip)
        if (!textBounds.isEmpty) hit.rect(textBounds)
    }
}

private fun PineWindow.drawMarkerIn(
    scope: DrawScope, px: Float, value: Double, location: PineLocation, shape: PineShape, argb: Int?,
    size: Float, onPrice: Boolean, layout: TextLayoutResult?, y: (Double) -> Float,
    onBounds: ((Rect) -> Unit)? = null,
) = with(scope) {
    val outline = shape == PineShape.TEXT_OUTLINE
    val color = argb.visibleColor()?.let { Color(it) }?.takeUnless { shape == PineShape.TEXT || outline }
    if (!size.validSize() || color == null && layout == null || !px.isFinite()) return@with
    val radius = size.coerceAtMost(100f).dp.toPx() / 2f
    val gap = 2.dp.toPx()
    if (!radius.validSize()) return@with
    val above = location == PineLocation.ABOVE_BAR
    val below = location == PineLocation.BELOW_BAR
    val row = markerRow(value, location, radius, gap, onPrice, y)
    val horizontal = shape.isSideLabel
    val pad = maxOf(radius * 4, (layout?.size?.width ?: 0) / if (horizontal) 1f else 2f, (layout?.size?.height ?: 0) + radius)
    if (!inMarkerWindow(px, row, pad)) return@with
    if (shape.isLabel) {
        if (horizontal) {
            val right = shape == PineShape.LABEL_LEFT || shape == PineShape.LABEL_UPPER_LEFT || shape == PineShape.LABEL_LOWER_LEFT
            val width = maxOf(radius * 2, (layout?.size?.width ?: 0) + gap * 2)
            val height = maxOf(radius * 2, (layout?.size?.height ?: 0) + gap * 2)
            val edge = px + (if (right) 1f else -1f) * radius * .65f
            val left = if (right) edge else edge - width
            val top = when (shape) {
                PineShape.LABEL_UPPER_LEFT, PineShape.LABEL_UPPER_RIGHT -> row
                PineShape.LABEL_LOWER_LEFT, PineShape.LABEL_LOWER_RIGHT -> row - height
                else -> row - height / 2
            }
            onBounds?.invoke(Rect(minOf(left, px), top, maxOf(left + width, px), top + height))
            if (color != null) {
                rect(color, left, top, left + width, top + height)
                val pointerY = row.coerceIn(top + radius / 2, top + height - radius / 2)
                drawPinePolygon(color, Offset(edge, pointerY - radius / 2), Offset(edge, pointerY + radius / 2), Offset(px, row))
            }
            if (layout != null) drawText(layout, topLeft = Offset(left + (width - layout.size.width) / 2, top + (height - layout.size.height) / 2))
            return@with
        }
        val up = shape == PineShape.LABEL_UP
        val height = maxOf(radius * 2f, (layout?.size?.height ?: 0) + gap * 2f)
        val half = maxOf(radius, (layout?.size?.width ?: 0) / 2f + gap)
        // Preserve the orientation of the pointer but keep a relative marker's body away from its bar or pane edge.
        val center = if (shape == PineShape.LABEL_CENTER) row else when (location) {
            PineLocation.TOP -> row + height / 2f
            PineLocation.BOTTOM -> row - height / 2f
            PineLocation.ABOVE_BAR -> row + if (onPrice) -height / 2f else height / 2f
            PineLocation.BELOW_BAR -> row + if (onPrice) height / 2f else -height / 2f
            PineLocation.ABSOLUTE -> row + (if (up) 1f else -1f) * (height / 2f + radius * .65f)
        }
        onBounds?.invoke(Rect(px - half, minOf(center - height / 2f, row), px + half, maxOf(center + height / 2f, row)))
        if (color != null) {
            val topEdge = center - height / 2f
            val bottomEdge = center + height / 2f
            rect(color, px - half, topEdge, px + half, bottomEdge)
            if (shape != PineShape.LABEL_CENTER) {
                val edge = if (up) topEdge else bottomEdge
                drawPinePolygon(color, Offset(px - radius / 2f, edge), Offset(px + radius / 2f, edge),
                    Offset(px, edge + (if (up) -1f else 1f) * radius * .65f))
            }
        }
        if (layout != null) drawText(layout, topLeft = Offset(px - layout.size.width / 2f, center - layout.size.height / 2f))
        return@with
    }
    if (color != null && inMarkerWindow(px, row, radius * 2)) {
        onBounds?.invoke(Rect(px - radius, row - radius, px + radius, row + radius))
        drawGlyph(px, row, radius, shape, color)
    }
    if (layout != null) {
        val dy = when {
            color == null -> -layout.size.height / 2f
            above && onPrice || location == PineLocation.BOTTOM || below && !onPrice -> -radius - gap - layout.size.height
            else -> radius + gap
        }
        val origin = Offset(px - layout.size.width / 2f, row + dy)
        onBounds?.invoke(Rect(origin, Size(layout.size.width.toFloat(), layout.size.height.toFloat())))
        if (outline) argb.visibleColor()?.let {
            drawText(layout, color = Color(it), topLeft = origin, drawStyle = Stroke(2.dp.toPx()))
        }
        drawText(layout, topLeft = origin)
    }
}

private fun DrawScope.drawGlyph(x: Float, y: Float, r: Float, shape: PineShape, color: Color) {
    val stroke = maxOf(1f, r / 3f)
    fun point(dx: Float, dy: Float) = Offset(x + r * dx, y + r * dy)
    fun line(dx1: Float, dy1: Float, dx2: Float, dy2: Float) = drawLine(color, point(dx1, dy1), point(dx2, dy2), stroke)
    when (shape) {
        PineShape.CIRCLE -> drawCircle(color, r, Offset(x, y))
        PineShape.SQUARE -> drawRect(color, point(-1f, -1f), Size(r * 2, r * 2))
        PineShape.DIAMOND -> drawPinePolygon(color, point(0f, -1f), point(1f, 0f), point(0f, 1f), point(-1f, 0f))
        PineShape.TRIANGLE_UP, PineShape.TRIANGLE_DOWN -> {
            val dir = if (shape == PineShape.TRIANGLE_UP) 1f else -1f
            drawPinePolygon(color, point(0f, -dir), point(1f, dir), point(-1f, dir))
        }
        PineShape.ARROW_UP, PineShape.ARROW_DOWN -> {
            val dir = if (shape == PineShape.ARROW_UP) 1f else -1f
            line(0f, -.85f * dir, 0f, dir)
            line(-.72f, -.15f * dir, 0f, -.85f * dir)
            line(.72f, -.15f * dir, 0f, -.85f * dir)
        }
        PineShape.CROSS -> { line(-1f, 0f, 1f, 0f); line(0f, -1f, 0f, 1f) }
        PineShape.X_CROSS -> { line(-.75f, -.75f, .75f, .75f); line(-.75f, .75f, .75f, -.75f) }
        PineShape.FLAG -> {
            line(-.75f, 1f, -.75f, -1f)
            drawPinePolygon(color, point(-.75f, -1f), point(.95f, -.7f), point(.35f, -.33f), point(-.75f, -.18f))
        }
        PineShape.LABEL_UP, PineShape.LABEL_DOWN, PineShape.LABEL_CENTER, PineShape.LABEL_LEFT, PineShape.LABEL_RIGHT,
        PineShape.LABEL_UPPER_LEFT, PineShape.LABEL_UPPER_RIGHT, PineShape.LABEL_LOWER_LEFT, PineShape.LABEL_LOWER_RIGHT,
        PineShape.TEXT, PineShape.TEXT_OUTLINE -> Unit
    }
}
