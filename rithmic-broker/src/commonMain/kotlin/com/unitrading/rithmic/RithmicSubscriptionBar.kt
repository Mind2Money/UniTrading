package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.Job

/** The one multi-minute candle already in progress when this contract was subscribed. */
internal class RithmicSubscriptionBar(val contract: String, val start: Long, val end: Long, subscribedAt: Long) {
    // Historical seconds end at this exclusive boundary. Trades at or after it belong to the live tail.
    val cutoff = minOf(end, (subscribedAt / 1_000 + 1) * 1_000)
    var job: Job? = null
    var confirmed = false
        private set
    val nextMinute = minOf(end, barStart(cutoff + Timeframe.M1.millis - 1, Timeframe.M1))
    private var prefix: Candle? = null
    private var includesJoinMinute = false
    private val joinMinuteTail = Trades(start)
    private val laterTail = Trades(start)
    val candle: Candle? get() {
        var result = prefix ?: return null
        if (!confirmed) {
            if (!includesJoinMinute) joinMinuteTail.candle?.let { result = combine(result, it) }
            laterTail.candle?.let { result = combine(result, it) }
        }
        return result
    }

    fun trade(time: Long, price: Long, size: Long) {
        if (confirmed || time !in cutoff until end) return
        val tail = if (time < nextMinute) joinMinuteTail else laterTail
        tail.add(time, price, size)
    }

    private class Trades(val start: Long) {
        var candle: Candle? = null
        private var first = Long.MAX_VALUE
        private var last = Long.MIN_VALUE

        fun add(time: Long, price: Long, size: Long) {
            val old = candle
            candle = old?.copy(
                open = if (time < first) price else old.open,
                high = maxOf(old.high, price), low = minOf(old.low, price),
                close = if (time >= last) price else old.close, volume = (old.volume ?: 0) + size,
            ) ?: Candle(start, price, price, price, price, size)
            first = minOf(first, time)
            last = maxOf(last, time)
        }
    }

    fun seed(minutes: List<Candle>, seconds: List<Candle>): Boolean {
        val minuteEnd = barStart(cutoff, Timeframe.M1)
        if (!completeMinutes(minutes, minuteEnd)) return false
        if (minuteEnd < cutoff && seconds.isEmpty()) return false
        val bars = minutes + seconds
        prefix = bars.reduceOrNull(::combine)?.copy(timeMs = start)
        return prefix != null
    }

    /** After the join minute closes, its official volume replaces both seconds and overlapping trades. */
    fun seedClosedMinutes(minutes: List<Candle>): Boolean {
        if (!completeMinutes(minutes, nextMinute) || minutes.isEmpty()) return false
        prefix = minutes.reduce(::combine)
        includesJoinMinute = true
        return true
    }

    fun finish(minutes: List<Candle>): Boolean {
        if (!completeMinutes(minutes, end)) return false
        finish(minutes.reduce(::combine))
        return true
    }

    fun finish(bar: Candle) {
        prefix = bar
        confirmed = true
    }

    private fun completeMinutes(minutes: List<Candle>, until: Long): Boolean =
        minutes.size.toLong() == (until - start) / Timeframe.M1.millis &&
            minutes.withIndex().all { (index, bar) -> bar.timeMs == start + index * Timeframe.M1.millis }

    private fun combine(first: Candle, last: Candle) = first.copy(
        high = maxOf(first.high, last.high), low = minOf(first.low, last.low), close = last.close,
        volume = first.volume?.let { a -> last.volume?.let { b -> a + b } },
    )
}
