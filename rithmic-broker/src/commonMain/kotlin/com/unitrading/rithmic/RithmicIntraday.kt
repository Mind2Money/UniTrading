package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex

internal val ONE_SECOND = Timeframe.ofSeconds(1)

// Use the same whole-hour grid as the TDV projections. Longer CME periods already consume H1.
// Keep native feeds for daily bars and odd intervals that can straddle a session boundary.
internal fun Timeframe.localIntraday(): Boolean = if (isSeconds)
    seconds < Timeframe.MINUTE && Timeframe.MINUTE % seconds == 0
else seconds <= Timeframe.HOUR && Timeframe.HOUR % seconds == 0

internal fun Timeframe.closeSource() = if (localIntraday()) Timeframe.M1 else this

internal fun Timeframe.composedFromMinutes() = seconds > Timeframe.MINUTE && localIntraday()

internal fun Candle.addLater(next: Candle): Candle {
    val a = volume
    val b = next.volume
    return copy(high = maxOf(high, next.high), low = minOf(low, next.low), close = next.close,
        volume = if (a == null || b == null || a > Long.MAX_VALUE - b) null else a + b)
}

/** Sparse ring: a quiet watch-list product pays for observed buckets only. */
private class IntradayRing(private val step: Long, private val capacity: Int) {
    private val slots = mutableMapOf<Int, Candle>()
    private fun slot(start: Long) = (start / step % capacity).toInt()
    var oldest = 0L
        private set

    operator fun get(start: Long): Candle? = slots[slot(start)]?.takeIf { it.timeMs == start && start >= oldest }

    fun put(bar: Candle) {
        if (bar.timeMs < oldest) return
        oldest = maxOf(oldest, bar.timeMs - (capacity - 1) * step)
        slots[slot(bar.timeMs)] = bar
    }

    fun append(start: Long, trade: MarketTrade) {
        val p = trade.price
        val next = Candle(start, p, p, p, p, trade.size.takeIf { it > 0 })
        put(get(start)?.addLater(next) ?: next)
    }
}

internal data class LocalBucket(val candle: Candle?, val confirmed: Boolean)

/**
 * One per execution contract and uninterrupted ticker subscription, including watch-list only.
 * The broker lock protects all access. The replay mutex serializes only cold prefix requests,
 * never tick intake. No synthetic prices are inserted for known quiet seconds or minutes.
 */
internal class RithmicIntraday(private val subscribedAt: Long) {
    val replay = Mutex()
    val liveFrom = barStart(subscribedAt, ONE_SECOND) + 1_000L
    private val firstMinute = barStart(subscribedAt, Timeframe.M1)
    // Paint only. Never seed the verified rings, replay witnesses or later frames from this value.
    private var minutePreview: Candle? = null
    // Allow a fast response to paint the complete minute first. At :59 there is no time to join.
    val previewAfter = if (liveFrom == firstMinute + Timeframe.M1.millis) subscribedAt else liveFrom + 500L
    fun previewAt(at: Long) = minutePreview?.takeIf { at in previewAfter until firstMinute + Timeframe.M1.millis }
    private var secondsFrom = liveFrom
    private val seconds = IntradayRing(1_000L, 3_600)
    private val minutes = IntradayRing(60_000L, 10_000)
    private val official = IntradayRing(60_000L, 10_000)
    private val tape = ArrayDeque<MarketTrade>()
    private var lastTrade = Long.MIN_VALUE
    val firstLive = CompletableDeferred<Unit>()
    private data class Prefix(val through: Long, val candle: Candle?)
    private val prefixes = mutableMapOf<Timeframe, Prefix>()

    // A completed deep read can be reused only during this exact ticker subscription.
    val loaded = mutableSetOf<Pair<String, Timeframe>>()
    var retrySecondsAt = 0L

    // Only accessed under replay. A growing end is still the same missing
    // prefix. A different gap or a new ticker subscription starts immediately.
    private var gapStart = Long.MIN_VALUE
    private var retryMinuteAt = 0L
    private var misses = 0
    fun requestPrefix(from: Long, at: Long): Boolean = gapStart != from || at >= retryMinuteAt

    fun prefixResult(from: Long, at: Long, received: Boolean) {
        if (received || from != gapStart) misses = 0
        gapStart = from
        if (received) {
            retryMinuteAt = 0L
            return
        }
        val wait = when (misses++) {
            0 -> 5_000L
            1 -> 15_000L
            2 -> 30_000L
            3 -> 60_000L
            else -> 120_000L
        }
        retryMinuteAt = at + wait
    }

    fun trade(tick: MarketTrade) {
        if (tick.timeMs < lastTrade) return
        lastTrade = tick.timeMs
        while (tape.isNotEmpty() && (tape.size >= ORDER_FLOW_TRADE_LIMIT ||
                tape.first().timeMs <= tick.timeMs - 120_000L)) tape.removeFirst()
        tape.addLast(tick)
        if (tick.timeMs >= firstMinute + Timeframe.M1.millis) {
            minutePreview = null
        } else if (tick.timeMs >= subscribedAt && secondsFrom > firstMinute && official[firstMinute] == null) {
            val p = tick.price
            val print = Candle(firstMinute, p, p, p, p, tick.size.takeIf { it > 0 })
            minutePreview = minutePreview?.addLater(print) ?: print
        }
        // The partial subscription second is owned entirely by replay.
        if (tick.timeMs < liveFrom) return
        firstLive.complete(Unit)
        val second = barStart(tick.timeMs, ONE_SECOND)
        val minute = barStart(tick.timeMs, Timeframe.M1)
        seconds.append(second, tick)
        if (minute >= secondsFrom && official[minute] == null) minutes.append(minute, tick)
    }

    fun recent(at: Long): List<MarketTrade> = tape.filter { it.timeMs > at - 120_000L && it.timeMs <= at }

    /** Fold the closed part once per source boundary. Normal ticks only replace the open second
     * or minute. A late correction invalidates the cached prefix, including its extrema. */
    fun forming(frame: Timeframe, at: Long): Candle? {
        if (at < liveFrom) return null
        val bySecond = frame.isSeconds
        val start = barStart(at, frame)
        val edge = barStart(at, if (bySecond) ONE_SECOND else Timeframe.M1)
        val tip = (if (bySecond) seconds[edge] else minutes[edge]) ?: return null
        if (start == edge) return tip
        val prior = prefixes[frame]?.takeIf { it.through == edge } ?: run {
            val closed = bucket(frame, start, edge - 1) ?: return null
            Prefix(edge, closed.candle).also { prefixes[frame] = it }
        }
        return prior.candle?.addLater(tip) ?: tip.copy(timeMs = start)
    }

    /** Install the closed part only. Any post-cut trades arrived through trade() while we awaited the server. */
    fun seedSeconds(start: Long, cutoff: Long, rows: List<Candle>) {
        if (cutoff != liveFrom || start >= secondsFrom || start < seconds.oldest) return
        check(start == barStart(cutoff - 1, Timeframe.M1))
        for (row in rows) {
            require(row.timeMs in start until cutoff && row.timeMs % 1_000 == 0L)
            seconds.put(row)
        }
        prefixes.clear()
        secondsFrom = start
        minutePreview = null
        if (official[start] == null) {
            var minute: Candle? = null
            for (time in start until start + 60_000L step 1_000L) {
                val bar = seconds[time] ?: continue
                minute = minute?.addLater(bar) ?: bar.copy(timeMs = start)
            }
            minute?.let(minutes::put)
        }
    }

    /** Authoritative corrections replace, rather than add to, the local minute. */
    fun close(bar: Candle, replace: Boolean = true) {
        if (bar.timeMs % 60_000L != 0L || !replace && official[bar.timeMs] != null) return
        prefixes.clear()
        if (bar.timeMs == firstMinute) minutePreview = null
        official.put(bar)
        minutes.put(bar)
    }

    /** Build the witness solely from seconds. Neither the minute ring nor a
     * native close is an independent observation of its own OHLCV. */
    fun observedMinute(start: Long): Candle? {
        if (start < secondsFrom || start < seconds.oldest) return null
        var result: Candle? = null
        for (t in start until start + 60_000L step 1_000L) {
            val print = seconds[t] ?: continue
            result = result?.addLater(print) ?: print.copy(timeMs = start)
        }
        return result
    }

    fun officialMinute(start: Long): Candle? = official[start]
    fun isClosed(start: Long): Boolean = officialMinute(start) != null

    fun needsSeconds(at: Long): Boolean {
        val start = barStart(at, Timeframe.M1)
        return start < secondsFrom && official[start] == null
    }

    fun minutesMissing(start: Long, end: Long): Boolean {
        for (t in start until end step 60_000L) {
            if (t < minutes.oldest || t < secondsFrom && official[t] == null) return true
        }
        return false
    }

    /** Null means unknown coverage. A covered window without prints has no candle. */
    fun bucket(frame: Timeframe, start: Long, at: Long): LocalBucket? {
        val bySecond = frame.isSeconds
        val step = if (bySecond) 1_000L else 60_000L
        val source = if (bySecond) seconds else minutes
        if (start < source.oldest || start > at || bySecond && start < secondsFrom) return null
        var value: Candle? = null
        var confirmed = !bySecond
        for (t in start..minOf(start + frame.millis - 1, at) step step) {
            if (!bySecond && official[t] == null) {
                if (t < secondsFrom) return null
                confirmed = false
            }
            val row = source[t] ?: continue
            value = value?.addLater(row) ?: row.copy(timeMs = start)
        }
        return LocalBucket(value, confirmed && at >= start + frame.millis - 1)
    }

    /** Short in-memory gap only. Native history still owns the earlier, possibly very deep prefix. */
    fun tail(frame: Timeframe, start: Long, at: Long, limit: Int): List<Candle>? {
        if (start > at || (at - start) / frame.millis >= limit) return null
        val bars = mutableListOf<Candle>()
        for (t in start..at step frame.millis) {
            val result = bucket(frame, t, at) ?: return null
            result.candle?.let(bars::add)
        }
        return bars
    }
}
