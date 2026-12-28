package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.chart.PriceScale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/** Same plot inset for transforms, candles, bubble hits and Pine. On a very short session
 * keep the occupied columns together rather than stretching three candles across a monitor. */
internal class BubbleColumns(private val widthDp: Float) {
    private val edge = minOf(29f, widthDp * .12f)
    private val available = widthDp - 2f * edge
    // On narrow tablet panes two columns can be too narrow for text. A single centered
    // column at the same spacing cap still lets the user zoom in to read prices.
    val minimum = minOf(ceil(available / MAX_SLOT), floor(available / LADDER_SLOT)).toInt().coerceAtLeast(1)
    fun inset(count: Int) = maxOf(edge, (widthDp - count * MAX_SLOT) * .5f) / widthDp
    fun expanded(count: Int) = available / count >= LADDER_SLOT

    private companion object {
        const val MAX_SLOT = 104f
        const val LADDER_SLOT = 64f
    }
}

/** Use occupied time slots, just as the main chart does. Unloaded intervals are not bars.
 * A historical view is pinned to the opening time of its first bar, not its index in a batch. */
internal class FlowTime {
    private var requested by mutableStateOf<Double?>(null)
    private var pinned by mutableStateOf<Long?>(null)
    private var remainder = 0.0

    fun latest() {
        pinned = null
        remainder = 0.0
    }

    fun reset() {
        requested = null
        latest()
    }

    fun window(times: List<Long>, initial: Int, minimum: Int = 3, maximum: Int = times.size): FlowWindow {
        require(times.isNotEmpty())
        val limit = maximum.coerceIn(1, times.size)
        val bounds = minimum.coerceIn(1, limit).toDouble()..limit.toDouble()
        fun width() = (requested ?: initial.toDouble()).coerceIn(bounds)
        fun first(count: Int): Int {
            val latest = times.size - count
            val anchor = pinned ?: return latest
            val pos = times.binarySearch(anchor)
            return (if (pos < 0) pos.inv() else pos).coerceAtMost(latest)
        }
        fun place(position: Double, count: Int) {
            val latest = times.size - count
            val bounded = position.coerceIn(0.0, latest.toDouble())
            val start = bounded.roundToInt()
            remainder = bounded - start
            pinned = if (start == latest) null else times[start]
        }
        val count = width().roundToInt()
        val start = first(count)
        return FlowWindow(start, count, start + count == times.size,
            applyZoom = { factor, x ->
                if (factor.isFinite() && factor > 0f && factor != 1f) {
                    // Re-read the pending width: trackpads deliver multiple deltas between frames.
                    val current = width()
                    val old = current.roundToInt()
                    val left = first(old)
                    val next = (current / factor).coerceIn(bounds)
                    // A wheel event while only the live bar exists must not lock the
                    // viewport to its temporary width when historical pages arrive.
                    if (next != current) {
                        requested = next
                        if (left + old == times.size) latest()
                        else place(left + remainder + (old - next.roundToInt()) * x.coerceIn(0f, 1f), next.roundToInt())
                    }
                }
            },
            applyPan = { dx ->
                if (dx.isFinite() && dx != 0f) {
                    val n = width().roundToInt()
                    place(first(n) + remainder - dx * n, n)
                }
            },
            applyMove = { index -> place(index.toDouble(), width().roundToInt()) },
        )
    }
}

internal class FlowWindow(
    val start: Int, val count: Int, val following: Boolean,
    private val applyZoom: (Float, Float) -> Unit, private val applyPan: (Float) -> Unit, private val applyMove: (Int) -> Unit,
) {
    val end get() = start + count
    fun zoom(factor: Float, x: Float) = applyZoom(factor, x)
    fun pan(dx: Float) = applyPan(dx)
    fun move(start: Int) = applyMove(start)
    fun center(index: Int) = move(index - count / 2)
}

/** Fit every new visible window until the user takes control of its value axis.
 * The main chart's PriceScale works in normalized coordinates here, including for signed Delta. */
internal class FlowScale {
    private var manual by mutableStateOf<PriceScale?>(null)
    val auto get() = manual == null
    fun reset() { manual = null }

    fun range(low: Double, high: Double, minimum: Double = 1.0): FlowRange {
        require(high >= low && minimum > 0.0)
        val span = maxOf(high - low, minimum)
        val middle = (low + high) / 2
        val fit = PriceScale(middle - span / 2, middle + span / 2, 0f, 1f)
        fun bound(s: PriceScale): PriceScale {
            val half = (s.high - s.low).coerceIn(minimum, span * 8) / 2
            val center = ((s.high + s.low) / 2).coerceIn(fit.low, fit.high)
            return PriceScale(center - half, center + half, 0f, 1f)
        }
        fun current() = manual?.let(::bound) ?: fit
        return FlowRange(current(), fit.high - fit.low, ::reset,
            applyZoom = { factor, y ->
                if (factor.isFinite() && factor > 0f && factor != 1f && y.isFinite()) {
                    manual = bound(current().pinch(factor.toDouble(), y, y, minimum))
                }
            },
            applyPan = { dy -> if (dy.isFinite() && dy != 0f) manual = bound(current().pan(dy)) },
        )
    }
}

internal class FlowRange(
    private val scale: PriceScale,
    private val fitSpan: Double, private val reset: () -> Unit,
    private val applyZoom: (Float, Float) -> Unit, private val applyPan: (Float) -> Unit,
) {
    val low get() = scale.low
    val high get() = scale.high
    val span get() = high - low
    fun zoom(factor: Float, y: Float) = applyZoom(factor, y)
    fun pan(dy: Float) = applyPan(dy)
    fun fraction(value: Long) = scale.y(value)

    /** Unwind vertical magnification before widening the visible time window again. */
    fun zoomLevels(factor: Float, y: Float): Boolean {
        if (factor < 1f && span >= fitSpan) return false
        if (factor < 1f && span / factor >= fitSpan * .99999) reset() else zoom(factor, y)
        return true
    }

    /** Label only valid ticks, with a 1/2/5 interval and a bounded number of labels. */
    fun ticks(target: Int, step: Long = 1L): List<Long> {
        val unit = step.coerceAtLeast(1L)
        val desired = (span / target.coerceIn(1, 100) / unit).coerceAtLeast(1.0)
        val power = 10.0.pow(floor(log10(desired)))
        val stride = when {
            desired <= power -> power
            desired <= power * 2 -> power * 2
            desired <= power * 5 -> power * 5
            else -> power * 10
        } * unit
        val first = ceil(low / stride)
        val last = floor(high / stride)
        return List((last - first + 1).toInt().coerceIn(0, 101)) { ((first + it) * stride).toLong() }
    }
}
