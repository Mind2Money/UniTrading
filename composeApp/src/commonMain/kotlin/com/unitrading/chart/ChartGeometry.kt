package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.RangeCandle
import kotlin.math.roundToLong
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlinx.serialization.Serializable

/** Keep the time zoom independent of price-axis wheel sensitivity. */
private const val WHEEL_ZOOM = .12
private const val PRICE_WHEEL_FACTOR = 1.20
// Drag sensitivity is measured in plot heights. The wheel and pinch retain their own scales.
internal const val PRICE_DRAG_GAIN = 6f
internal const val MAX_VISIBLE_CANDLES = 2400.0

/** Body and wick remain within one bar slot, with extra separation at high zoom. */
internal data class CandleWidths(val body: Float, val wick: Float)
internal fun candleWidths(slot: Float, density: Float): CandleWidths {
    if (!slot.isFinite() || !density.isFinite() || slot <= 0f || density <= 0f) return CandleWidths(0f, 0f)
    // Keep a proportional gap at every zoom, plus a bounded extra gap for compact candles.
    // Both terms vary continuously with the slot, so zooming never makes the body jump.
    val gap = slot * .12f + minOf(slot * .16f, 1.5f * density)
    val body = slot - gap
    val wick = minOf(body, maxOf(minOf(density, body), minOf(body * .12f, 2f * density)))
    return CandleWidths(body, wick)
}
internal fun maxVisibleCandleCount(width: Float): Double =
    if (!width.isFinite() || width <= 0f) MAX_VISIBLE_CANDLES else floor(width * 2.0).coerceIn(12.0, MAX_VISIBLE_CANDLES)

/** Rendering uses floating coordinates; account arithmetic remains integer-only. */
@Serializable
enum class PriceScaleMode { REGULAR, PERCENT, INDEXED, LOGARITHMIC }

// Older local templates use strict JSON and can still contain the retired "+" control.
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@kotlinx.serialization.json.JsonIgnoreUnknownKeys
@Serializable
data class PriceAxisSettings(
    val mode: PriceScaleMode = PriceScaleMode.REGULAR,
    val inverted: Boolean = false,
    val left: Boolean = false,
    val chartOnly: Boolean = false,
    val showLastPrice: Boolean = true,
    // One source for both the horizontal guides and their labels. Old templates
    // used separate showPriceLine/showBidAsk flags for the Bid and Ask lines.
    val bidAskLines: Boolean = false,
    val showCountdown: Boolean = true,
    val lockRatio: Boolean = false,
    val fitAllBars: Boolean = false,
    val showExtremes: Boolean = false,
)

/** Percentages are of the full price pane, not of the high-low range. */
@Serializable
data class ChartMargins(val topPercent: Int = 10, val bottomPercent: Int = 8, val rightBars: Int = 10) {
    init {
        require(topPercent in 0..80 && bottomPercent in 0..80 && topPercent + bottomPercent <= 80)
        require(rightBars in 0..500)
    }
}

data class PriceScale(val low: Double, val high: Double, val top: Float, val bottom: Float,
    val logarithmic: Boolean = false, val inverted: Boolean = false) {
    init { require(high > low && bottom > top) }
    private fun transform(value: Double) = if (logarithmic) ln(value.coerceAtLeast(1e-10)) else value
    private fun untransform(value: Double) = if (logarithmic) exp(value.coerceIn(-23.0, 36.0)) else value
    fun y(price: Long): Float = yOf(price.toDouble())
    fun yOf(value: Double): Float {
        if (logarithmic && value <= 0) return Float.NaN
        val part = (transform(value) - transform(low)) / (transform(high) - transform(low))
        return if (inverted) top + (part * (bottom - top)).toFloat() else bottom - (part * (bottom - top)).toFloat()
    }
    fun valueAt(y: Float): Double {
        val position = if (inverted) (y - top) / (bottom - top) else (bottom - y) / (bottom - top)
        return untransform(transform(low) + position * (transform(high) - transform(low)))
    }
    fun price(y: Float, tickSize: Long): Long {
        require(tickSize > 0)
        val raw = valueAt(y.coerceIn(top, bottom))
        return ((raw / tickSize).roundToLong() * tickSize).coerceAtLeast(tickSize)
    }
    fun pan(pixels: Float): PriceScale {
        val a = transform(low); val b = transform(high)
        val shift = pixels / (bottom - top) * (b - a) * if (inverted) -1 else 1
        return copy(low = untransform(a + shift), high = untransform(b + shift))
    }
    fun zoom(pixels: Float, minimumSpan: Double): PriceScale {
        if (logarithmic) {
            val a = transform(low); val b = transform(high)
            val span = ((b - a) * exp(pixels / (bottom - top).toDouble() * PRICE_DRAG_GAIN)).coerceIn(1e-8, 30.0)
            val center = (a + b) / 2
            return copy(low = untransform(center - span / 2), high = untransform(center + span / 2))
        }
        val span = ((high - low) * exp(pixels / (bottom - top).toDouble() * PRICE_DRAG_GAIN)).coerceIn(minimumSpan, 1e16)
        val center = (low + high) / 2
        return copy(low = center - span / 2, high = center + span / 2)
    }
    /** Keep the price under the fingers' previous centroid beneath their new centroid. */
    fun pinch(factor: Double, previousAnchor: Float, anchor: Float, minimumSpan: Double): PriceScale {
        if (!factor.isFinite() || factor <= 0.0) return this
        val a = transform(low); val b = transform(high)
        val span = ((b - a) / factor).coerceIn(if (logarithmic) 1e-8 else minimumSpan, if (logarithmic) 30.0 else 1e16)
        val oldFraction = if (inverted) previousAnchor.coerceIn(0f, 1f) else 1f - previousAnchor.coerceIn(0f, 1f)
        val nextFraction = if (inverted) anchor.coerceIn(0f, 1f) else 1f - anchor.coerceIn(0f, 1f)
        val nextLow = a + oldFraction * (b - a) - nextFraction * span
        val lower = untransform(nextLow)
        val upper = untransform(nextLow + span)
        // At the numeric limits two distinct transformed prices may round to the same value.
        return if (lower.isFinite() && upper.isFinite() && lower < upper) copy(low = lower, high = upper) else this
    }
    /** One notch away magnifies prices by 20%. Keep fractional trackpad deltas and the price under the pointer. */
    fun zoomWheel(ticks: Float, minimumSpan: Double, y: Float = (top + bottom) * .5f): PriceScale {
        if (!ticks.isFinite() || ticks == 0f || !y.isFinite()) return this
        val anchor = ((y - top) / (bottom - top)).coerceIn(0f, 1f)
        val factor = PRICE_WHEEL_FACTOR.pow(-ticks.toDouble().coerceIn(-256.0, 256.0))
        return pinch(factor, anchor, anchor, minimumSpan)
    }
    /** Price-axis units per bar, accounting for plot shape; logarithmic charts use log-price units. */
    fun barRatio(barCount: Double, width: Float): Double =
        (transform(high) - transform(low)) * width.coerceAtLeast(1f) / ((bottom - top) * barCount.coerceAtLeast(1.0))

    fun withBarRatio(ratio: Double, barCount: Double, width: Float): PriceScale {
        if (!ratio.isFinite() || ratio <= 0.0) return this
        val a = transform(low); val b = transform(high)
        val span = (ratio * (bottom - top) * barCount.coerceAtLeast(1.0) / width.coerceAtLeast(1f)).coerceIn(1e-8, if (logarithmic) 30.0 else 1e16)
        return copy(low = untransform((a + b - span) / 2), high = untransform((a + b + span) / 2))
    }
    companion object {
        /** Fit all values sharing the automatic price scale in screen coordinates. */
        internal fun fitMargins(
            bars: List<Candle>, margins: ChartMargins, top: Float, bottom: Float, logarithmic: Boolean,
            inverted: Boolean, extras: List<Long> = emptyList(),
        ): PriceScale {
            if (bars.isEmpty()) return from(bars, extras, top, bottom)
            var min = bars.minOf { it.low }.toDouble()
            var max = bars.maxOf { it.high }.toDouble()
            for (price in extras) if (price > 0) {
                min = minOf(min, price.toDouble())
                max = maxOf(max, price.toDouble())
            }
            if (max <= min) return from(bars, extras, top, bottom)
            val log = logarithmic && min > 0
            val lo = if (log) ln(min) else min
            val hi = if (log) ln(max) else max
            val unit = (hi - lo) / (100 - margins.topPercent - margins.bottomPercent)
            val lower = lo - unit * (if (inverted) margins.topPercent else margins.bottomPercent)
            val upper = hi + unit * (if (inverted) margins.bottomPercent else margins.topPercent)
            if (upper <= lower) return from(bars, extras, top, bottom)
            return PriceScale(if (log) exp(lower) else lower, if (log) exp(upper) else upper,
                top, bottom, logarithmic = log, inverted = inverted)
        }

        fun from(candles: List<Candle>, extras: List<Long>, top: Float, bottom: Float): PriceScale {
            val points = candles.flatMap { listOf(it.low, it.high) } + extras.filter { it > 0 }
            val min = (points.minOrNull() ?: 1).toDouble()
            val max = (points.maxOrNull() ?: 2).toDouble()
            val padding = maxOf((max - min) * 0.16, 8.0)
            return PriceScale(maxOf(0.0, min - padding), max + padding, top, bottom)
        }

        /**
         * The automatic axis while the newest bar is on screen: as tall as [candles] need, centred on [center], the current
         * price. Bars far from the price may leave it; prices in [keep] (a position, its protection, orders, a draft) do not,
         * and one further away widens the axis evenly on both sides, so the price stays in the middle.
         */
        fun centered(candles: List<Candle>, keep: List<Long>, center: Double, top: Float, bottom: Float): PriceScale {
            val fitted = from(candles, listOf(center.roundToLong()), top, bottom)
            val half = maxOf((fitted.high - fitted.low) / 2, keep.filter { it > 0 }.maxOfOrNull { kotlin.math.abs(it - center) * KEEP_MARGIN } ?: 0.0, 4.0)
            return PriceScale(maxOf(0.0, center - half), center + half, top, bottom)
        }

        /**
         * Where [centered] puts the middle of the axis: at [price], and it stays at [previous] while the price moves no more
         * than [FOLLOW_SHARE] of the axis height [span] away from it, so the bars do not jump at every tick.
         */
        fun followedCenter(previous: Double?, price: Long, span: Double): Double =
            previous?.takeIf { kotlin.math.abs(price - it) <= span * FOLLOW_SHARE } ?: price.toDouble()

        /** A quarter of the height: the price stays between a quarter and three quarters of the way up. */
        const val FOLLOW_SHARE = .25
        /**
         * How far past the farthest price [centered] keeps, as a multiple of its distance from the middle: it stays about 12%
         * of the height from the edge, as [from] pads the bars, clear of the zoom buttons that float over the bottom.
         */
        private const val KEEP_MARGIN = 1.3
    }
    /**
     * Whether this axis, set by hand and kept, still suits the bars it opens on: it must overlap the [fitted] axis they need
     * and be at most 20 times taller or shorter. A kept axis fails this after the market moved away from it, or when it was
     * kept for the same symbol at a broker that counts prices in other units.
     */
    fun suits(fitted: PriceScale): Boolean {
        val ratio = (high - low) / (fitted.high - fitted.low)
        return ratio.isFinite() && ratio in 1.0 / 20..20.0 && high > fitted.low && low < fitted.high
    }
}

/** The last replay axis and the number of consecutive bars that need less than one third of its height. */
internal data class ReplayAxisWindow(val scale: PriceScale, val barTime: Long, val narrowBars: Int = 0)

/** Keep a replay's grid still across updates to a bar as well as new bars. A breakout gets headroom immediately.
 * After a large move leaves the viewport, 16 consecutive quieter bars may tighten the scale again.
 */
internal fun replayAxisWindow(previous: ReplayAxisWindow?, requested: PriceScale, barTime: Long, tickSize: Long): ReplayAxisWindow {
    val needed = maxOf(requested.high - requested.low, tickSize * 24.0)
    if (previous != null && barTime >= previous.barTime) {
        val held = previous.scale
        val fits = requested.low >= held.low && requested.high <= held.high
        val quiet = needed * 3 < held.high - held.low
        val narrowBars = when {
            !quiet -> 0
            barTime > previous.barTime -> previous.narrowBars + 1
            else -> previous.narrowBars
        }
        if (fits && narrowBars < 16) {
            return ReplayAxisWindow(requested.copy(low = held.low, high = held.high), barTime, narrowBars)
        }
    }
    val middle = (requested.high + requested.low) / 2
    val span = needed * 1.4
    val low = maxOf(minOf(0.0, requested.low), middle - span / 2)
    return ReplayAxisWindow(requested.copy(low = low, high = low + span), barTime)
}

/** Leave whole empty slots after the last candle. Widen a dense reset before clamping to the screen limit. */
internal fun resetChartViewport(desktop: Boolean, width: Float, total: Int, margins: ChartMargins?): ChartViewport {
    val bars = margins?.rightBars?.toDouble() ?: 0.0
    val count = maxOf(if (desktop) 120.0 else ChartViewport().count, ceil(bars / .8))
    return ChartViewport(count, if (bars == 0.0) 0.0 else -bars).fitPixelWidth(width, total).bounded(total)
}

/** Continuous bar coordinates preserve fractional movement and allow space after the latest bar. */
data class ChartViewport(val count: Double = 80.0, val offset: Double = 0.0) {
    internal fun followsMargin(margins: ChartMargins?) =
        offset == 0.0 || margins != null && offset == -minOf(margins.rightBars.toDouble(), count * .8)

    /** Allow dense views down to half a device pixel per bar while capping the total. */
    fun fitPixelWidth(width: Float, total: Int): ChartViewport {
        if (!width.isFinite() || width <= 0f) return this
        val limit = maxVisibleCandleCount(width)
        if (count <= limit) return this
        // Follow the newest edge when following; otherwise keep the center of the historical view.
        val nextOffset = if (offset <= 0.0) offset else offset + (count - limit) / 2
        return copy(count = limit, offset = nextOffset).bounded(total)
    }
    fun start(total: Int) = total - offset - count
    fun range(total: Int): IntRange {
        if (total == 0) return IntRange.EMPTY
        return floor(start(total)).toInt().coerceIn(0, total) until ceil(total - offset).toInt().coerceIn(0, total)
    }
    /**
     * Bar slots at least partly inside the view, as bar indices. Unlike [range] they do not stop at the loaded bars: the
     * view may hold empty slots before the oldest bar (negative indices) and after the newest one ([total] and up).
     */
    fun slots(total: Int): IntRange = floor(start(total)).toInt()..(ceil(total - offset).toInt() - 1)
    /** The slot at [across], the share of the plot width from its left edge; a point outside the plot takes the nearest of [slots]. */
    fun slotAt(across: Double, total: Int): Int {
        val inside = slots(total)
        return floor(start(total) + across * count).toInt().coerceAtMost(inside.last).coerceAtLeast(inside.first)
    }
    fun pan(pixels: Float, width: Float, total: Int): ChartViewport =
        copy(offset = offset + pixels / width.coerceAtLeast(1f) * count).bounded(total)
    fun zoom(pixels: Float, width: Float, total: Int): ChartViewport {
        val next = (count * exp(-pixels / width.coerceAtLeast(1f) * 3.0)).coerceIn(12.0, maxVisibleCandleCount(width))
        return copy(count = next, offset = offset + (count - next) / 2).bounded(total)
    }
    /**
     * The wheel over the plot; [ticks] are notches, positive when rolling towards the user, which shows more bars. The bar
     * at [anchor] (0 the left edge, 1 the right) stays under the pointer, except on a chart following the newest bar, which
     * keeps its right edge. Zooming out of the past stops at the newest bar instead of opening empty space after it.
     */
    fun zoomAt(ticks: Float, anchor: Float, total: Int, maxCount: Double = MAX_VISIBLE_CANDLES): ChartViewport {
        val next = (count * exp(ticks * WHEEL_ZOOM)).coerceIn(12.0, maxCount.coerceIn(12.0, MAX_VISIBLE_CANDLES))
        val moved = if (offset <= 0.0) offset else (offset + (1 - anchor) * (count - next)).coerceAtLeast(0.0)
        return copy(count = next, offset = moved).bounded(total)
    }
    /** Continuous pinch scaling and panning, anchored to the two-finger centroid. */
    fun pinch(factor: Double, previousAnchor: Float, anchor: Float, total: Int, maxCount: Double = MAX_VISIBLE_CANDLES): ChartViewport {
        if (!factor.isFinite() || factor <= 0.0) return this
        val next = (count / factor).coerceIn(12.0, maxCount.coerceIn(12.0, MAX_VISIBLE_CANDLES))
        return copy(count = next, offset = offset + (1 - previousAnchor.coerceIn(0f, 1f)) * count -
            (1 - anchor.coerceIn(0f, 1f)) * next).bounded(total)
    }
    fun bounded(total: Int) = copy(offset = offset.coerceIn(-count * .8, (total - count * .2).coerceAtLeast(0.0)))
    /**
     * The view once the series changes from [previous] to [next]: offset 0 stays on the newest bar, any other keeps its
     * bars on screen. Only bars added right of the view move it, because [offset] counts from the newest bar; older
     * history lands on the left and changes nothing.
     */
    fun following(previous: List<Candle>, next: List<Candle>): ChartViewport {
        if (offset == 0.0 || previous.isEmpty()) return bounded(next.size)
        val edge = previous[(ceil(previous.size - offset).toInt() - 1).coerceIn(0, previous.lastIndex)].timeMs
        return copy(offset = offset + next.count { it.timeMs > edge } - previous.count { it.timeMs > edge }).bounded(next.size)
    }
}

/** Keep the same range bar on screen by identity, even when several bars share a timestamp. */
internal fun ChartViewport.followingRange(previous: List<RangeCandle>, next: List<RangeCandle>): ChartViewport {
    if (offset == 0.0 || previous.isEmpty()) return bounded(next.size)
    val oldIndex = (ceil(previous.size - offset).toInt() - 1).coerceIn(0, previous.lastIndex)
    val newIndex = next.indexOfFirst { it.key == previous[oldIndex].key }
    if (newIndex < 0) return bounded(next.size)
    return copy(offset = offset + next.size - previous.size - (newIndex - oldIndex)).bounded(next.size)
}

/** Range bars have no fixed period, so empty future slots must not invent a timestamp. */
internal fun rangeSlotTime(candles: List<RangeCandle>, index: Int): Long? = candles.getOrNull(index)?.timeMs

/** The time interval of a real bar. Do not extend the last bar by an assumed duration. */
internal fun rangeBarTimes(candles: List<Candle>, index: Int): LongRange {
    val here = candles.getOrNull(index)?.timeMs ?: return LongRange.EMPTY
    val next = candles.getOrNull(index + 1)?.timeMs
    return if (next != null) here until next else here..here
}

/**
 * Opening time of bar slot [index]; null without bars. Slots past either end of [candles] continue at one [periodMs] per
 * slot, as drawing anchors do, so the market's closed hours are not skipped there.
 */
fun slotTime(candles: List<Candle>, index: Int, periodMs: Long): Long? = when {
    candles.isEmpty() -> null
    index < 0 -> candles.first().timeMs + index * periodMs
    index > candles.lastIndex -> candles.last().timeMs + (index - candles.lastIndex) * periodMs
    else -> candles[index].timeMs
}

fun visibleRange(total: Int, count: Int, offset: Int): IntRange {
    if (total <= 0) return IntRange.EMPTY
    val size = count.coerceIn(1, total)
    val end = (total - offset.coerceAtLeast(0)).coerceIn(size, total)
    return (end - size) until end
}

/** Anchor replay ticks to time buckets, including empty slots using the same clock as the crosshair.
 * Only labels we actually accept can suppress the next label across a gap in market data.
 */
internal fun replayTimeAxisTicks(candles: List<Candle>, slots: IntRange, visibleCount: Double,
    periodMs: Long, plotWidth: Float, labelSpacing: Float): List<Int> {
    if (candles.isEmpty() || slots.isEmpty() || periodMs <= 0 || !visibleCount.isFinite() ||
        visibleCount <= 0 || !plotWidth.isFinite() || plotWidth <= 0 || !labelSpacing.isFinite() || labelSpacing <= 0) return emptyList()
    val divisions = (plotWidth / labelSpacing).toInt().coerceIn(1, 4)
    val stride = ceil(visibleCount / divisions).toInt().coerceAtLeast(1)
    if (periodMs > Long.MAX_VALUE / stride) return emptyList()
    val bucketSize = periodMs * stride
    fun bucket(index: Int): Long = slotTime(candles, index, periodMs)!!.floorDiv(bucketSize)
    val result = ArrayList<Int>(divisions)
    // Look back one stride so a boundary just off screen still participates in spacing.
    // A linked date range can span many empty slots. Jump to each next boundary by bisection.
    var start = (slots.first.toLong() - stride).coerceAtLeast(Int.MIN_VALUE + 1L).toInt()
    while (start <= slots.last) {
        val previous = bucket(start - 1)
        if (bucket(slots.last) == previous) break
        var end = slots.last
        while (start < end) {
            val mid = start + ((end - start) ushr 1)
            if (bucket(mid) == previous) start = mid + 1 else end = mid
        }
        if (start >= slots.first) result.add(start)
        if (start.toLong() + stride > slots.last) break
        start += stride
    }
    return result
}

fun candleIndex(x: Float, left: Float, plotWidth: Float, count: Int): Int =
    if (count <= 0 || plotWidth <= 0) 0 else (((x - left) / plotWidth) * count).toInt().coerceIn(0, count - 1)

/** Separate nearby labels without moving their price lines; the renderer adds leaders. */
fun spreadLabelCenters(desired: List<Float>, top: Float, bottom: Float, minimumGap: Float): List<Float> {
    require(bottom >= top && minimumGap > 0)
    if (desired.isEmpty()) return emptyList()
    require(desired.zipWithNext().all { (a, b) -> a <= b })
    val gap = if (desired.size == 1) 0f else minOf(minimumGap, (bottom - top) / (desired.size - 1))
    val result = desired.map { it.coerceIn(top, bottom) }.toMutableList()
    for (i in 1..result.lastIndex) result[i] = maxOf(result[i], result[i - 1] + gap)
    result[result.lastIndex] = minOf(result.last(), bottom)
    for (i in result.lastIndex - 1 downTo 0) result[i] = minOf(result[i], result[i + 1] - gap)
    return result
}

/**
 * Like [spreadLabelCenters], but label `i` may reserve [extraAbove]/[extraBelow] pixels around its centre for
 * stacked lines (the live price tag carries the contract name above and the bar countdown below). When the
 * reservations cannot fit between [top] and [bottom], they are dropped and the uniform spacing is used instead.
 */
fun spreadLabelCenters(desired: List<Float>, top: Float, bottom: Float, minimumGap: Float, extraAbove: List<Float>, extraBelow: List<Float>): List<Float> {
    require(extraAbove.size == desired.size && extraBelow.size == desired.size)
    require(extraAbove.all { it >= 0 } && extraBelow.all { it >= 0 })
    if (desired.isEmpty()) return emptyList()
    require(desired.zipWithNext().all { (a, b) -> a <= b })
    fun gap(i: Int) = minimumGap + extraBelow[i - 1] + extraAbove[i]
    val needed = extraAbove.first() + extraBelow.last() + (1..desired.lastIndex).fold(0f) { sum, i -> sum + gap(i) }
    if (needed > bottom - top) return spreadLabelCenters(desired, top, bottom, minimumGap)
    val result = desired.mapIndexed { i, y -> y.coerceIn(top + extraAbove[i], bottom - extraBelow[i]) }.toMutableList()
    for (i in 1..result.lastIndex) result[i] = maxOf(result[i], result[i - 1] + gap(i))
    result[result.lastIndex] = minOf(result.last(), bottom - extraBelow.last())
    for (i in result.lastIndex - 1 downTo 0) result[i] = minOf(result[i], result[i + 1] - gap(i + 1))
    return result
}

/** Price grid density grows with available height while keeping labels legible in short split panes. */
internal fun priceAxisIntervals(heightPx: Float, density: Float, labelHeightPx: Float): Int {
    if (!heightPx.isFinite() || heightPx <= 0f || !density.isFinite() || density <= 0f) return 1
    val minimumSpacing = maxOf(64f * density, labelHeightPx.coerceAtLeast(0f) * 2.5f)
    return (heightPx / minimumSpacing).toInt().coerceIn(1, 10)
}

