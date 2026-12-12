package com.unitrading.tradovate

import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.NATIVE_HISTORY_PAGE_BARS
import com.unitrading.broker.NativeChartDemand
import com.unitrading.broker.Timeframe
import com.unitrading.broker.nativeSourceFrame
import com.unitrading.broker.nativeBucketStart
import com.unitrading.broker.nativeDateStamp
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

internal const val NATIVE_DEFAULT_WINDOWS = 18
internal const val NATIVE_REPLY_BARS = 2048

/** A logical chart demand shares this allowance across all dated months, reference checks and wire pages. */
internal class NativeChartBudget(val demand: NativeChartDemand, val targetBars: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NativeChartBudget>

    private val started = TimeSource.Monotonic.markNow()
    val maxRequests = when (demand) {
        NativeChartDemand.FIRST_VISIBLE -> 3
        NativeChartDemand.VISIBLE_WINDOW -> 8
        NativeChartDemand.DEFAULT_HISTORY -> 28
        NativeChartDemand.LIVE_GAP -> 4
        NativeChartDemand.VIEWPORT_RESTORE -> 0
        NativeChartDemand.LEFT_PAGE, NativeChartDemand.PRICE_REPAIR -> 8
        NativeChartDemand.PINE_WARMUP -> 10
    }
    private val totalRawBars = if (demand == NativeChartDemand.DEFAULT_HISTORY) 24_576 else 8_192
    val localOnly = demand == NativeChartDemand.VIEWPORT_RESTORE
    var pages = 0
        private set
    private var received = 0
    val remainingMs: Long get() = (if (demand == NativeChartDemand.DEFAULT_HISTORY) 45_000L else 18_000L) -
        started.elapsedNow().inWholeMilliseconds
    val exhausted get() = pages >= maxRequests || received >= totalRawBars || remainingMs <= 0

    fun claim(): Int? {
        if (exhausted) return null
        pages++
        return minOf(NATIVE_REPLY_BARS, totalRawBars - received)
    }

    fun record(count: Int) { received += count }
}

/** Measure chart demand in target candles. Raw cache capacity does not participate in duration or wire limits. */
internal fun nativeChartWindow(frame: Timeframe, bars: Int): Long {
    val source = nativeSourceFrame(frame)
    val target = bars.coerceIn(1, NATIVE_HISTORY_PAGE_BARS)
    val maxDays = if (frame.isDaily) 366L else 60L
    val likely = minOf(target * frame.millis * 2, (NATIVE_REPLY_BARS * source.millis * 2))
    val minWindow = minOf(Timeframe.D1.millis * 3, target * frame.millis * 4)
    return likely.coerceIn(minWindow, maxDays * Timeframe.D1.millis)
}

internal fun chartPageSpan(frame: Timeframe, from: Long, end: Long, target: Int): CandleHistorySpan {
    val a = maxOf(from, (end - nativeChartWindow(frame, target)).coerceAtLeast(0L))
    if (a == from || !(frame.isDaily && frame != Timeframe.D1)) return CandleHistorySpan(a, end)
    val bucket = com.unitrading.broker.nativeBucketStart(frame, a, historicalTradingDate(a, daily = true), a)
    return CandleHistorySpan(maxOf(from, bucket), end)
}

/** Count actual session slots backward. The first request does not budget calendar hours during closed markets. */
internal fun recentVisibleStart(directory: NativeTradovateDirectory, frame: Timeframe, since: Long, end: Long, target: Int): Long {
    val firstDate = historicalTradingDate(since, frame.isDaily).minus(1, DateTimeUnit.DAY)
    val finalDate = historicalTradingDate(end, frame.isDaily)
    val sessions = scopedNativeSessions(directory.registry.product, directory.calendar, firstDate, finalDate).sessions
    var remaining = target
    if (frame.isDaily) {
        val buckets = sessions.filter { it.closesAt <= end && nativeDateStamp(it.tradingDate) >= since }
            .map { nativeBucketStart(frame, nativeDateStamp(it.tradingDate), it.tradingDate, it.opensAt) }
            .distinct()
        return maxOf(since, buckets.takeLast(target).firstOrNull() ?: since)
    }
    for (session in sessions.asReversed()) {
        val intervals = (listOf(session.opensAt) + session.pauses.map { it.end })
            .zip(session.pauses.map { it.start } + session.closesAt)
        for ((open, close) in intervals.asReversed()) {
            val from = maxOf(since, open)
            val until = minOf(end, close)
            if (from >= until) continue
            val complete = (until - from) / frame.millis
            if (complete >= remaining) {
                val edge = session.opensAt + (until - session.opensAt) / frame.millis * frame.millis
                return maxOf(from, edge - remaining * frame.millis)
            }
            remaining -= complete.toInt()
        }
    }
    return since
}
