package com.unitrading.rithmic

import com.unitrading.broker.*

/** Use the largest native interval that divides both the display interval and the hour at which ETH opens. */
internal fun chartSource(frame: Timeframe): Timeframe {
    if (!usesExtendedSessionBuckets(frame)) return frame
    var a = Timeframe.HOUR
    var b = frame.seconds % a
    while (b != 0) {
        val remainder = a % b
        a = b
        b = remainder
    }
    return Timeframe.ofSeconds(a)
}

/** For the newest candles only. Each official source bar replaces its provisional trade-built snapshot. */
internal class RithmicSessionBars(private val frame: Timeframe) {
    private val source = chartSource(frame)
    private val bars = mutableMapOf<Long, Candle>()
    private val provisional = mutableSetOf<Long>()
    private val updated = mutableSetOf<Long>()

    fun seed(closed: List<Candle>, now: Long) {
        val cutoff = extendedChartHistoryStart(now - 2 * Timeframe.DAY * 1_000L, frame)
        for (bar in closed) {
            if (bar.timeMs < cutoff) continue
            if (bar.timeMs in provisional || bar.timeMs !in bars) bars[bar.timeMs] = bar
            provisional.remove(bar.timeMs)
        }
        prune(cutoff)
    }

    fun official(bar: Candle, now: Long): Candle? {
        val bucket = extendedChartBucket(bar.timeMs, frame) ?: return null
        if (now - bucket > 2 * Timeframe.DAY * 1_000L) return null
        bars[bar.timeMs] = bar
        provisional.remove(bar.timeMs)
        updated.add(bucket)
        return bucket(bucket)
    }

    fun trade(time: Long, price: Long, size: Long): Long? {
        val bucket = extendedChartBucket(time, frame) ?: return null
        val start = barStart(time, source)
        val previous = bars[start]
        if (previous != null && start !in provisional) return null
        bars[start] = previous?.copy(high = maxOf(previous.high, price), low = minOf(previous.low, price),
            close = price, volume = (previous.volume ?: 0) + size) ?: Candle(start, price, price, price, price, size)
        provisional.add(start)
        updated.add(bucket)
        prune(bucket - 2 * Timeframe.DAY * 1_000L)
        return bucket
    }

    private fun prune(cutoff: Long) {
        bars.keys.removeAll { it < cutoff }
        provisional.retainAll(bars.keys)
        updated.removeAll { it < cutoff }
    }

    fun bucket(start: Long): Candle? = aggregateExtendedChartBars(
        frame, bars.values.filter { it.timeMs in start until extendedChartBucketEnd(start, frame) }.sortedBy(Candle::timeMs), start,
    ).singleOrNull()

    fun updatedBuckets(): List<Candle> = updated.sorted().mapNotNull(::bucket)
}
