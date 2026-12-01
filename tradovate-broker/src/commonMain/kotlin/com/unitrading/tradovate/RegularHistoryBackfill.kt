package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.supportsRegularHistory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val DAY_MS = 86_400_000L

/**
 * Read verified half-open source ranges newest first. UTC midnight falls outside the shared
 * regular session, so two adjacent reads never split a target candle. Only the newest range
 * can contain a still-open bucket: the live series owns it until its close.
 *
 * [publish] receives a contiguous, bounded history. Its flag is true when depth reaches
 * [CHART_BARS]. An empty set of weeks is a reason to stop this pass, not a permanent
 * assertion that the provider will never supply older bars.
 */
internal suspend fun readRegularHistory(symbol: String, timeframe: Timeframe, now: Long, cached: List<Candle>,
    readRange: suspend (start: Long, end: Long) -> List<Candle>,
    targetBars: Int = CHART_BARS,
    publishUnjoined: suspend (bars: List<Candle>) -> Unit = {},
    publish: suspend (bars: List<Candle>, complete: Boolean) -> Unit): Boolean {
    require(supportsRegularHistory(symbol, timeframe))
    val context = currentCoroutineContext()
    var end = now
    val windowDays = if (timeframe.isSeconds) 1 else 14
    var start = ((now / DAY_MS - if (timeframe.isSeconds) 2 else 3) * DAY_MS).coerceAtLeast(0L)
    var history = emptyList<Candle>()
    var rejoin = cached.isNotEmpty()
    var emptyRanges = 0

    while (start < end) {
        context.ensureActive()
        val minutes = readRange(start, end).filter { it.timeMs in start until end }
        val candles = aggregateRegularMinutes(symbol, timeframe, minutes, start, context::ensureActive)
        // All preceding buckets closed before the next one opened.
        val closed = if (candles.isNotEmpty() && regularBucketEnd(candles.last().timeMs, timeframe) > end)
            candles.dropLast(1) else candles
        history = mergeCandles(history, closed, targetBars)
        var olderEdge = start
        if (rejoin && start <= cached.last().timeMs) {
            // Check an actual timestamp before using cached bars to bridge across an old session.
            // A temporarily empty provider response cannot validate or erase a saved checkpoint.
            val overlaps = closed.any { bar -> cached.binarySearchBy(bar.timeMs, selector = Candle::timeMs) >= 0 }
            if (overlaps) {
                history = mergeCandles(cached.takeWhile { it.timeMs < start }, history, targetBars)
                // Validate the entire day at the old left edge if the cache was still shallow.
                olderEdge = minOf(start, (cached.first().timeMs / DAY_MS + 1) * DAY_MS)
                rejoin = false
            }
        }

        // Keep an older verified on-disk range while a reconnect traverses the gap.
        // A full recent tail is useful for display, but it does not prove the old cache joined.
        val full = history.size >= targetBars
        if (closed.isNotEmpty() && !rejoin) {
            publish(history, full)
            if (full) return true
        }
        if (closed.isNotEmpty() && rejoin && full) {
            publishUnjoined(history)
            return true
        }
        emptyRanges = if (closed.isEmpty()) emptyRanges + 1 else 0
        // A holiday weekend can empty the small opening read. Two additional two-week ranges
        // protect against treating a single blank response as the start of this instrument.
        if (emptyRanges >= if (timeframe.isSeconds) 7 else 3) break
        end = olderEdge
        start = (end - windowDays * DAY_MS).coerceAtLeast(0)
    }
    return false
}
