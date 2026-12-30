package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.chart.PriceScale
import com.unitrading.chart.ChartViewport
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

/** Compare opening times so gaps consume elapsed time without creating placeholder bars. */
internal enum class FlowPreset(private val hours: Int) {
    HOUR(1), FOUR_HOURS(4), SESSION(0);

    fun count(times: List<Long>): Int {
        if (this == SESSION) return times.size
        val before = times.binarySearch(times.last() - hours * 3_600_000L)
        return times.size - if (before < 0) before.inv() else before + 1
    }
}

/** Use occupied time slots, just as the main chart does. Unloaded intervals are not bars.
 * A historical view is pinned to the opening time of its first bar, not its index in a batch. */
internal class FlowTime(private val continuous: Boolean = false) {
    // Fractional position of a real bar, anchored to its timestamp across prepends and live appends.
    private data class Anchor(val time: Long, val slot: Double)
    private var anchor by mutableStateOf<Anchor?>(null)
    private var requested by mutableStateOf<Double?>(null)
    private var pinned by mutableStateOf<Long?>(null)
    private var remainder = 0.0
    var preset by mutableStateOf<FlowPreset?>(null)
        private set

    fun show(value: FlowPreset) {
        preset = value
        latest()
    }

    var interaction by mutableStateOf(0L)
        private set

    fun adopt(bars: List<com.unitrading.broker.Candle>, view: ChartViewport) {
        preset = null
        requested = view.count
        val start = view.start(bars.size)
        val i = floor(start).toInt().coerceIn(0, bars.lastIndex)
        anchor = if (view.offset == 0.0) null else Anchor(bars[i].timeMs, i - start)
        pinned = anchor?.time
        remainder = 0.0
        interaction++
    }

    fun latest() {
        interaction++
        anchor = null
        pinned = null
        if (preset != null) requested = null
        remainder = 0.0
    }

    fun reset() {
        preset = null
        requested = null
        latest()
    }

    fun window(times: List<Long>, initial: Int, minimum: Int = 3, maximum: Int = times.size): FlowWindow {
        require(times.isNotEmpty())
        // A continuous price chart may have unoccupied slots to the left of the session.
        // The footprint table, by contrast, only scrolls through real rows and columns.
        val limit = if (continuous && times.size > 1) maximum.coerceAtLeast(1) else maximum.coerceIn(1, times.size)
        val tail = preset?.count(times)
        // A coarse interval may have just one candle in an hour, even on a wide monitor.
        val floor = if (tail == null) minimum else minOf(minimum, requested?.roundToInt() ?: tail)
        val bounds = floor.coerceIn(1, minOf(limit, times.size)).toDouble()..limit.toDouble()
        fun width() = (requested ?: minOf(times.size, tail ?: initial).toDouble()).coerceIn(bounds)
        if (continuous) {
            val total = times.size
            fun camera(n: Int): ChartViewport {
                val fixed = anchor ?: return ChartViewport(n.toDouble())
                val found = times.binarySearch(fixed.time)
                val i = if (found < 0) found.inv().coerceAtMost(total - 1) else found
                return ChartViewport(n.toDouble(), total - n - i + fixed.slot).bounded(total)
            }
            fun place(view: ChartViewport) {
                if (kotlin.math.abs(view.offset) < .00001) {
                    latest()
                    return
                }
                interaction++
                val first = view.start(total)
                val i = kotlin.math.floor(first).toInt().coerceIn(0, total - 1)
                anchor = Anchor(times[i], i - first)
                if (preset != null) requested = view.count
            }
            val view = camera(width().roundToInt())
            val range = view.range(total)
            return FlowWindow(range.first, range.last - range.first + 1, anchor == null,
                applyZoom = { factor, x ->
                    if (factor.isFinite() && factor > 0f && factor != 1f) {
                        val current = width()
                        val next = (current / factor).coerceIn(bounds)
                        if (next != current) {
                            val old = camera(current.roundToInt())
                            val nextSlots = next.roundToInt().toDouble()
                            val offset = if (old.offset <= 0.0) old.offset else
                                (old.offset + (1.0 - x.coerceIn(0f, 1f)) * (old.count - nextSlots)).coerceAtLeast(0.0)
                            preset = null
                            requested = next
                            place(ChartViewport(nextSlots, offset).bounded(total))
                        }
                    }
                },
                applyPan = { dx ->
                    // ChartViewport.pan accepts pixels and width. dx is already normalized by plot width.
                    if (dx.isFinite() && dx != 0f) place(camera(width().roundToInt()).pan(dx, 1f, total))
                },
                applyMove = { i ->
                    val n = width().roundToInt()
                    val last = (total - n).coerceAtLeast(0)
                    place(ChartViewport(n.toDouble(), (last - i.coerceIn(0, last)).toDouble()))
                },
                slots = view.count.toInt(), lead = (range.first - view.start(total)).toFloat())
        }
        fun first(count: Int): Int {
            val latest = times.size - count
            val anchor = pinned ?: return latest
            val pos = times.binarySearch(anchor)
            return (if (pos < 0) pos.inv() else pos).coerceAtMost(latest)
        }
        fun place(position: Double, count: Int) {
            interaction++
            val latest = times.size - count
            val bounded = position.coerceIn(0.0, latest.toDouble())
            val start = bounded.roundToInt()
            remainder = bounded - start
            pinned = if (start == latest) null else times[start]
            // Freeze the number of occupied columns while browsing history. At the live edge
            // derive it again from timestamps as backfill and new candles arrive.
            if (preset != null) requested = if (pinned == null) null else count.toDouble()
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
                        preset = null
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
    val slots: Int = count, private val lead: Float = 0f, val linkedAxis: FlowAxis? = null,
) {
    val end get() = start + count
    fun axis(inset: Float = 0f) = linkedAxis ?: FlowAxis(count, inset, slots, lead)
    fun zoom(factor: Float, x: Float) = applyZoom(factor, x)
    fun pan(dx: Float) = applyPan(dx)
    fun move(start: Int) = applyMove(start)
    fun center(index: Int) = move(index - slots / 2)
}

/** Shared plot projection. Empty time slots are space, never synthetic quotes or trades. */
internal data class FlowAxis(val count: Int, val inset: Float = 0f, val slots: Int = count, val lead: Float = 0f, val width: Float = slots.toFloat()) {
    val step = (1f - 2f * inset) / width.coerceAtLeast(.0001f)
    val left = inset + lead * step
    fun x(i: Int) = left + (i + .5f) * step
    // Cursor time can extend into the margins. Hit testing, studies and trading still require real bars.
    fun slot(x: Float) = floor((x - left) / step).toInt()
    fun index(x: Float): Int? = slot(x).takeIf { it in 0 until count }
}

/** Use the occupied width, not empty slots or the price gutter, to choose one set of
 * candle indices for the price grid, both order flow studies and the time labels. */
internal fun FlowAxis.timeTicks(plotWidthDp: Float): List<Int> {
    if (count <= 0 || plotWidthDp <= 0f) return emptyList()
    val occupied = plotWidthDp * (step * count).coerceIn(0f, 1f)
    val labels = (occupied / 84f).toInt().coerceIn(1, count)
    return List(labels) { (it.toLong() * (count - 1) / maxOf(1, labels - 1)).toInt() }
        .filter { x(it) in 0f..1f }
}

/** Fit every new visible window until the user takes control of its value axis.
 * The main chart's PriceScale works in normalized coordinates here, including for signed Delta. */
internal class FlowScale {
    private var manual by mutableStateOf<PriceScale?>(null)
    private var locked by mutableStateOf<PriceScale?>(null)
    val auto get() = manual == null && locked == null
    fun reset() {
        manual = null
        locked = null
    }

    fun toggleAuto(visible: FlowRange) {
        if (auto) locked = PriceScale(visible.low, visible.high, 0f, 1f) else reset()
    }

    fun range(low: Double, high: Double, minimum: Double = 1.0): FlowRange {
        require(high >= low && minimum > 0.0)
        val span = locked?.let { it.high - it.low } ?: maxOf(high - low, minimum)
        val middle = (low + high) / 2
        val fit = locked ?: PriceScale(middle - span / 2, middle + span / 2, 0f, 1f)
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

    internal var intervals: FlowTickInterval? = null

    /** Label only valid ticks, with a 1/2/5 interval and a bounded number of labels. */
    fun ticks(target: Int, step: Long = 1L): List<Long> {
        val unit = step.coerceAtLeast(1L)
        val desired = (span / target.coerceIn(1, 100) / unit).coerceAtLeast(1.0)
        val power = 10.0.pow(floor(log10(desired)))
        val candidate = when {
            desired <= power -> power
            desired <= power * 2 -> power * 2
            desired <= power * 5 -> power * 5
            else -> power * 10
        } * unit
        val stride = intervals?.choose(desired * unit, candidate) ?: candidate
        val first = ceil(low / stride)
        val last = floor(high / stride)
        return List((last - first + 1).toInt().coerceIn(0, 101)) { ((first + it) * stride).toLong() }
    }
}
