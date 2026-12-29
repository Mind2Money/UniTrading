package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathHitTester
import androidx.compose.ui.graphics.PathMeasure
import com.unitrading.chart.drawing.distanceToSegment
import kotlinx.coroutines.CompletableDeferred
import kotlin.math.ceil

internal data class PineSettingsTarget(val id: String, val title: String)

/** Uses pointer event times so a single tap can be dispatched immediately. */
internal class ChartTapSequence {
    private data class Tap(val point: Offset, val time: Long, val touch: Boolean)

    private var pressTime: Long? = null
    private var touch = false
    private var previous: Tap? = null

    fun press(time: Long, touch: Boolean) {
        pressTime = time
        this.touch = touch
    }

    fun reset() {
        pressTime = null
        previous = null
    }

    fun tap(point: Offset, timeout: Long, distance: Float): Offset? {
        val time = pressTime ?: return null
        val first = previous
        previous = Tap(point, time, touch)
        if (first == null || first.touch != touch || time - first.time !in 1L..timeout ||
            (first.point - point).getDistance() > distance) return null
        reset()
        return first.point
    }
}

/** The next paint resolves both taps using the displayed objects' actual order and clip. */
internal class PineClickRequest(private val first: Offset, private val second: Offset, private val tolerance: Float, val onMiss: () -> Unit) {
    val result = CompletableDeferred<PineSettingsTarget?>()
    private var firstTarget: PineSettingsTarget? = null
    private var secondTarget: PineSettingsTarget? = null

    fun probe(clip: Rect): PineVisualHit? {
        val firstPoint = first.takeIf(clip::contains)
        val secondPoint = second.takeIf(clip::contains)
        if (firstPoint == null && secondPoint == null) return null
        return PineVisualHit(firstPoint, secondPoint, tolerance)
    }

    fun record(id: String, title: String, hit: PineVisualHit?) {
        if (hit == null || (!hit.firstHit && !hit.secondHit)) return
        val target = PineSettingsTarget(id, title)
        if (hit.firstHit) firstTarget = target
        if (hit.secondHit) secondTarget = target
    }

    fun finish() {
        result.complete(secondTarget?.takeIf { it.id == firstTarget?.id })
    }
}

/** Exists only for a pending double-click. Nothing is collected on ordinary chart frames. */
internal class PineVisualHit(private val first: Offset?, private val second: Offset?, private val tolerance: Float) {
    var firstHit = false
        private set
    var secondHit = false
        private set

    private val complete: Boolean get() = (first == null || firstHit) && (second == null || secondHit)

    private inline fun test(contains: (Offset) -> Boolean) {
        if (!firstHit && first != null && contains(first)) firstHit = true
        if (!secondHit && second != null && contains(second)) secondHit = true
    }

    private fun near(bounds: Rect): Boolean =
        (!firstHit && first != null && bounds.contains(first)) ||
            (!secondHit && second != null && bounds.contains(second))

    fun rect(bounds: Rect, padded: Boolean = false) {
        if (complete) return
        val area = if (padded) bounds.inflate(tolerance) else bounds
        test(area::contains)
    }

    fun circle(center: Offset, radius: Float) = test { (it - center).getDistance() <= radius + tolerance }

    fun border(bounds: Rect, width: Float) {
        if (complete) return
        segment(bounds.topLeft, bounds.topRight, width)
        segment(bounds.topRight, bounds.bottomRight, width)
        segment(bounds.bottomRight, bounds.bottomLeft, width)
        segment(bounds.bottomLeft, bounds.topLeft, width)
    }

    fun segment(start: Offset, end: Offset, width: Float) {
        val radius = tolerance + width / 2f
        test { point ->
            point.x in minOf(start.x, end.x) - radius..maxOf(start.x, end.x) + radius &&
                point.y in minOf(start.y, end.y) - radius..maxOf(start.y, end.y) + radius &&
                distanceToSegment(point, start, end) <= radius
        }
    }

    fun path(path: Path, filled: Boolean, strokeWidth: Float = 0f) {
        if (complete) return
        val bounds = path.getBounds().inflate(tolerance + strokeWidth / 2f)
        if (!near(bounds)) return
        if (filled) {
            val tester = PathHitTester()
            tester.updatePath(path)
            test { it in tester }
        }
        if (strokeWidth <= 0f || !near(bounds)) return
        val measure = PathMeasure()
        measure.setPath(path, false)
        val length = measure.length
        if (!length.isFinite() || length <= 0f) return
        // Sample only for a hit query and bound the work even for a curve crossing the viewport.
        val count = ceil(length / 3f).toInt().coerceIn(1, 1024)
        var start = measure.getPosition(0f)
        for (index in 1..count) {
            val end = measure.getPosition(length * (index.toFloat() / count))
            segment(start, end, strokeWidth)
            start = end
            if (complete) break
        }
    }
}
