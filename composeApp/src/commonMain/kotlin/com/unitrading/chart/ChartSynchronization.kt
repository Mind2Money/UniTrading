package com.unitrading.chart

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.app.ChartSyncSettings
import com.unitrading.broker.cmeFuturesProduct
import com.unitrading.broker.Candle
import com.unitrading.broker.RangeCandle
import com.unitrading.broker.lowerBound
import kotlin.math.floor
import kotlin.math.roundToLong

internal data class ChartTimeWindow(val start: Long, val end: Long, val followsLatest: Boolean)
internal data class LinkedChartView(val chart: String, val time: ChartTimeWindow)
internal data class LinkedChartCursor(
    val chart: String, val symbol: String, val time: Long, val price: Long?,
    val rangeKey: String? = null, val priceDecimals: Int? = null,
)

// Display-only equivalence for mini and micro contracts with the same underlying and expiry.
// Never infer it from overlapping prices or strip an arbitrary leading M from another product.
private fun cursorSeries(symbol: String): String? {
    val product = cmeFuturesProduct(symbol) ?: return null
    val root = when (product.code) {
        "MES", "ES" -> "ES"
        "MNQ", "NQ" -> "NQ"
        "MYM", "YM" -> "YM"
        "M2K", "RTY" -> "RTY"
        "MCL", "CL" -> "CL"
        "MGC", "GC" -> "GC"
        "SIL", "SI" -> "SI"
        else -> return null
    }
    val suffix = symbol.substringAfter(':').trim().uppercase().removePrefix("@").removePrefix(product.code)
    return root + "/" + suffix
}

internal fun LinkedChartCursor.priceFor(contract: String, decimals: Int?): Long? {
    val raw = price ?: return null
    if (symbol != contract && (cursorSeries(symbol) ?: return null) != cursorSeries(contract)) return null
    if (decimals == null || priceDecimals == null || decimals == priceDecimals) return raw
    if (decimals !in 0..12 || priceDecimals !in 0..12) return null
    var factor = 1L
    repeat(kotlin.math.abs(decimals - priceDecimals)) { factor *= 10L }
    return if (decimals > priceDecimals) {
        if (raw !in Long.MIN_VALUE / factor..Long.MAX_VALUE / factor) null else raw * factor
    } else (raw.toDouble() / factor).roundToLong()
}

@Stable
internal class ChartSyncWorkspace {
    var view by mutableStateOf<LinkedChartView?>(null)
        private set
    var alignmentSource by mutableStateOf<String?>(null)
        private set
    var cursor by mutableStateOf<LinkedChartCursor?>(null)
        private set

    fun alignFrom(chart: String?) {
        view = null
        alignmentSource = chart
    }

    fun move(chart: String, time: ChartTimeWindow) {
        alignmentSource = null
        view = LinkedChartView(chart, time)
    }

    fun point(cursor: LinkedChartCursor) {
        this.cursor = cursor
    }

    fun clearCursor(chart: String? = null) {
        if (chart == null || cursor?.chart == chart) cursor = null
    }
}

/** Links one chart to the other panes in the same live or replay workspace. */
@Stable
class ChartPaneSynchronization internal constructor(
    internal val workspace: ChartSyncWorkspace,
    internal val chart: String,
    internal val settings: ChartSyncSettings,
) {
    internal val syncView get() = settings.time || settings.dateRange
    internal val remoteView get() = workspace.view?.takeIf { syncView && it.chart != chart }?.time
    internal val remoteCursor get() = workspace.cursor?.takeIf { settings.crosshair && it.chart != chart }
    internal val requestedSource get() = syncView && workspace.alignmentSource == chart
    internal val followingSource get() = syncView && workspace.view?.let { it.chart == chart && it.time.followsLatest } == true
}

/** Converts a fractional bar boundary to wall time. Bar slots between sessions use their actual spacing. */
private fun timeAtBoundary(candles: List<Candle>, index: Double, period: Long): Long {
    val whole = floor(index).toInt()
    val start = checkNotNull(slotTime(candles, whole, period))
    val next = checkNotNull(slotTime(candles, whole + 1, period))
    return start + ((next - start) * (index - whole)).roundToLong()
}

private fun boundaryAtTime(candles: List<Candle>, time: Long, period: Long): Double {
    val next = lowerBound(candles, time)
    if (next == 0) return (time - candles.first().timeMs).toDouble() / period
    if (next == candles.size) return candles.lastIndex + (time - candles.last().timeMs).toDouble() / period
    val start = candles[next - 1].timeMs
    return next - 1 + (time - start).toDouble() / (candles[next].timeMs - start)
}

internal fun ChartViewport.timeWindow(candles: List<Candle>, period: Long): ChartTimeWindow? {
    if (candles.isEmpty()) return null
    val left = timeAtBoundary(candles, start(candles.size), period)
    val right = timeAtBoundary(candles, candles.size - offset, period)
    return ChartTimeWindow(left, maxOf(left + 1, right), offset == 0.0)
}

internal fun ChartViewport.alignedWith(window: ChartTimeWindow, candles: List<Candle>, period: Long, dateRange: Boolean): ChartViewport {
    if (candles.isEmpty()) return this
    val right = boundaryAtTime(candles, window.end, period)
    val width = if (dateRange) right - boundaryAtTime(candles, window.start, period) else count
    return ChartViewport(width, candles.size - right)
}

internal fun linkedCandleIndex(candles: List<Candle>, time: Long, period: Long, rangeBars: Boolean): Int? {
    val index = lowerBound(candles, time + 1) - 1
    val bar = candles.getOrNull(index) ?: return null
    return index.takeIf { if (rangeBars) time <= candles.last().timeMs else time - bar.timeMs < period }
}

/** Inverse of slotTime for hover only. Keep gaps inside the series empty and never
 * invent a duration for a Range bar. The caller clips the result to its own viewport. */
internal fun LinkedChartCursor.slotIn(
    candles: List<Candle>, period: Long, ranges: List<RangeCandle>?, contract: String,
): Int? {
    if (candles.isEmpty() || period <= 0L) return null
    if (ranges != null) {
        if (rangeKey != null && contract == symbol) {
            var i = lowerBound(candles, time)
            while (i < ranges.size && ranges[i].timeMs == time) {
                if (ranges[i].key == rangeKey) return i
                i++
            }
        }
        return linkedCandleIndex(candles, time, period, true)
    }
    val slot = when {
        time < candles.first().timeMs -> (time - candles.first().timeMs).floorDiv(period)
        time >= candles.last().timeMs -> candles.lastIndex + (time - candles.last().timeMs) / period
        else -> return linkedCandleIndex(candles, time, period, false)
    }
    return slot.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
}

/** A partially visible slot may have its centre outside the plot after date-range sync. */
internal fun cursorSlotX(center: Float, step: Float, left: Float, right: Float): Float? {
    if (center in left..right) return center
    val start = maxOf(left, center - step / 2)
    val end = minOf(right, center + step / 2)
    return if (start < end) (start + end) / 2 else null
}
