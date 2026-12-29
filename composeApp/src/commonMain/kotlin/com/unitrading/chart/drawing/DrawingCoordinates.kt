package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.unitrading.broker.Candle
import com.unitrading.broker.RangeCandle
import com.unitrading.chart.ChartViewport
import com.unitrading.chart.PriceScale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Maps anchors to plot pixels and back. Time runs through the bar index, so sessions without bars take no room; times past
 * either end of the loaded bars continue at one [periodMs] per bar.
 */
internal class DrawingCoordinates(
    val candles: List<Candle>,
    val periodMs: Long,
    val viewport: ChartViewport,
    val plot: Rect,
    /** Bottom of the indicator panes, where full-height lines stop. */
    val chartBottom: Float,
    val scale: PriceScale,
    private val rangeBars: List<RangeCandle>? = null,
    private val rangeSeriesKey: String = "",
) {
    val total: Int get() = candles.size
    val isRange: Boolean get() = rangeBars != null
    // Range panes pass a view key ending in |<ticks>r, while their indicator timeframe is a 1m surrogate.
    val rangeIntervalLabel: String?
        get() = if (isRange) rangeSeriesKey.substringAfterLast('|')
            .takeIf { it.endsWith('r') && it.dropLast(1).toIntOrNull() != null } ?: "Range" else null
    val step: Float = plot.width / viewport.count.toFloat()
    private val start = viewport.start(total)
    private val rangeIndices by lazy { rangeBars.orEmpty().mapIndexed { i, bar -> bar.key to i }.toMap() }

    /** Fractional bar index of [timeMs]; a time inside a bar lies between its centre and the next one. */
    fun index(timeMs: Long): Double {
        if (candles.isEmpty()) return 0.0
        if (rangeBars != null) {
            // An absolute time can still locate a drawing from a different series. Range anchors
            // use their bar key because different bars can have exactly the same absolute time.
            val bar = candles.indexOfLast { it.timeMs <= timeMs }.coerceAtLeast(0)
            val following = candles.getOrNull(bar + 1)?.timeMs ?: return bar.toDouble()
            val gap = following - candles[bar].timeMs
            return if (gap <= 0) bar.toDouble() else bar + ((timeMs - candles[bar].timeMs).toDouble() / gap).coerceIn(0.0, 1.0)
        }
        return timeBarIndex(candles, periodMs, timeMs)
    }

    fun timeAt(index: Double): Long {
        if (candles.isEmpty()) return 0
        if (rangeBars != null) return candles[index.roundToInt().coerceIn(0, candles.lastIndex)].timeMs
        if (index <= 0.0) return candles.first().timeMs + (index * periodMs).toLong()
        if (index >= candles.lastIndex) return candles.last().timeMs + ((index - candles.lastIndex) * periodMs).toLong()
        val bar = floor(index).toInt()
        val gap = minOf(periodMs, candles[bar + 1].timeMs - candles[bar].timeMs)
        return candles[bar].timeMs + ((index - bar) * gap).toLong()
    }

    fun xOfIndex(index: Double): Float = plot.left + ((index - start + .5) * step).toFloat()
    fun indexAt(x: Float): Double = (x - plot.left).toDouble() / step + start - .5
    fun x(timeMs: Long): Float = xOfIndex(index(timeMs))
    fun index(point: DrawingPoint): Double {
        val anchor = point.rangeAnchor
        if (rangeBars == null || anchor == null || anchor.seriesKey != rangeSeriesKey || !anchor.offset.isFinite()) return index(point.timeMs)
        val found = rangeIndices[anchor.barKey]?.takeIf { rangeBars[it].timeMs == point.timeMs }
        return (found?.toDouble() ?: index(point.timeMs)) + anchor.offset
    }
    fun x(point: DrawingPoint): Float = xOfIndex(index(point))
    fun y(price: Double): Float = scale.yOf(price)
    fun priceAt(y: Float): Double = scale.valueAt(y)
    fun offset(point: DrawingPoint): Offset = Offset(x(point), y(point.price))

    fun pointAtIndex(index: Double, price: Double): DrawingPoint {
        val bars = rangeBars
        if (bars.isNullOrEmpty()) return DrawingPoint(timeAt(index), price)
        val i = index.roundToInt().coerceIn(0, bars.lastIndex)
        val bar = bars[i]
        return DrawingPoint(bar.timeMs, price, RangeDrawingAnchor(rangeSeriesKey, bar.key, index - i))
    }

    /** The anchor under [position]; [snapToBar] centres it on the nearest bar, as every tool but the freehand ones does. */
    fun pointAt(position: Offset, snapToBar: Boolean = true): DrawingPoint {
        val raw = indexAt(position.x)
        return pointAtIndex(if (snapToBar) raw.roundToInt().toDouble() else raw, priceAt(position.y))
    }

    /** Nearest whole bar inside the loaded data; null when no bars are loaded. */
    fun candleIndexAt(x: Float): Int? = if (candles.isEmpty()) null else indexAt(x).roundToInt().coerceIn(0, candles.lastIndex)
}

/**
 * Moves [point] onto the nearest open, high, low, close or [extraValues] of the bar under it when the magnet applies. Weak
 * mode needs the pointer within [weakPixels] of the value; strong mode always takes the nearest.
 */
internal fun DrawingCoordinates.magnetize(point: DrawingPoint, mode: MagnetMode, weakPixels: Float, extraValues: List<Double> = emptyList()): DrawingPoint {
    if (mode == MagnetMode.OFF || candles.isEmpty()) return point
    val bar = candles.getOrNull(index(point).roundToInt()) ?: return point
    val y = y(point.price)
    val nearest = (listOf(bar.open, bar.high, bar.low, bar.close).map(Long::toDouble) + extraValues).minByOrNull { kotlin.math.abs(y(it) - y) } ?: return point
    return if (mode == MagnetMode.STRONG || kotlin.math.abs(y(nearest) - y) <= weakPixels) point.copy(price = nearest) else point
}

/** Continuous bar coordinate shared with live line alerts, excluding gaps between trading sessions. */
internal fun timeBarIndex(candles: List<Candle>, periodMs: Long, timeMs: Long): Double {
    val first = candles.first().timeMs
    val last = candles.last().timeMs
    if (timeMs < first) return (timeMs - first).toDouble() / periodMs
    if (timeMs >= last) return candles.lastIndex + (timeMs - last).toDouble() / periodMs
    val found = candles.binarySearchBy(timeMs) { it.timeMs }
    if (found >= 0) return found.toDouble()
    val bar = -found - 2
    return bar + ((timeMs - candles[bar].timeMs).toDouble() / periodMs).coerceAtMost(1.0)
}
