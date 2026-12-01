package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe

/**
 * A new subscription starts part-way through a bar.  Rebuild its prefix from closed, finer bars,
 * and retain only live trades from the next fine-bar boundary onward.  The two ranges do not
 * overlap, so neither prices nor volume are lost or counted twice.
 *
 * All access is serialized by the broker's lock. A missing first source bar is not evidence that
 * the period had no trades: until the server can supply it the forming bar must remain hidden.
 */
internal class FormingBarJoin(val frame: Timeframe, startedAt: Long, fastBoundary: Boolean = false) {
    val sourceFrame = if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
    val start = barStart(startedAt, frame)
    private val boundaryFrame = if (fastBoundary) Timeframe.ofSeconds(1) else sourceFrame
    val boundary = barStart(startedAt, boundaryFrame) + boundaryFrame.millis
    private val live = mutableMapOf<Long, Candle>()
    private var lastTradeTime = Long.MIN_VALUE
    var overflow = false
        private set

    fun trade(time: Long, price: Long, size: Long) {
        if (time < boundary || time < lastTradeTime || overflow) return
        lastTradeTime = time
        val bucket = barStart(time, frame)
        val old = live[bucket]
        if (old == null && live.size >= 1024) { overflow = true; live.clear(); return }
        live[bucket] = if (old == null) Candle(bucket, price, price, price, price, size)
        else append(old, Candle(bucket, price, price, price, price, size))
    }

    /** Null means the prefix has not been verified and must not be displayed or cached. */
    fun finish(source: List<Candle>, expectedLastSource: Long = boundary - sourceFrame.millis): List<Candle>? {
        if (overflow) return null
        val prefix = source.filter { it.timeMs >= start && it.timeMs < boundary }
            .distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
        if (prefix.firstOrNull()?.timeMs != start || prefix.lastOrNull()?.timeMs != expectedLastSource) return null
        val result = mutableMapOf<Long, Candle>()
        for (bar in prefix) {
            val bucket = barStart(bar.timeMs, frame)
            val value = bar.copy(timeMs = bucket)
            result[bucket] = result[bucket]?.let { append(it, value) } ?: value
        }
        for ((bucket, bar) in live.toList().sortedBy { it.first })
            result[bucket] = result[bucket]?.let { append(it, bar) } ?: bar
        return result.values.sortedBy(Candle::timeMs)
    }

    private fun append(first: Candle, last: Candle): Candle {
        val firstVolume = first.volume
        val lastVolume = last.volume
        val volume = if (firstVolume == null || lastVolume == null || Long.MAX_VALUE - firstVolume < lastVolume) null
            else firstVolume + lastVolume
        return first.copy(high = maxOf(first.high, last.high), low = minOf(first.low, last.low), close = last.close, volume = volume)
    }
}

/** Attempt a quick second-level join; if unavailable keep a separate minute-boundary fallback. */
internal class FormingBarBootstrap(frame: Timeframe, startedAt: Long) {
    val fast = FormingBarJoin(frame, startedAt, fastBoundary = true)
    val fallback = FormingBarJoin(frame, startedAt)
    fun trade(time: Long, price: Long, size: Long) {
        fast.trade(time, price, size)
        fallback.trade(time, price, size)
    }
}
