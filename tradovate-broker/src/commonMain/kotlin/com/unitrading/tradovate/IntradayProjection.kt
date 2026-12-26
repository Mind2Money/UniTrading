package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Timeframe

internal typealias IntradayKey = Pair<String, Timeframe>

// Only whole minutes dividing an hour. Other intervals can drift across session breaks.
internal fun Timeframe.canProjectMinutes() =
    seconds in 120..Timeframe.HOUR && !isSeconds && Timeframe.HOUR % seconds == 0

/** A single, continuous native M1 stream owns the tail, never the backfilled native prefix.
 * Fail closed on sparse bars: we can't distinguish a lost minute from a no-trade minute.
 * The caller serializes changes with its existing market-event lock.
 */
internal class IntradayProjection private constructor(
    private val width: Long,
    private val first: Long,
    private val limit: Int,
    var bars: List<Candle>,
    private var lastMinute: Long,
    private val symbol: String,
) {
    var changedClosed = false
        private set

    companion object {
        private const val STEP = 60_000L

        internal fun fold(minutes: List<Candle>, start: Long, end: Long): Candle? {
            val at = minutes.binarySearchBy(start) { it.timeMs }
            if (at < 0 || end < start || (end - start) % STEP != 0L) return null
            val count = ((end - start) / STEP).toInt() + 1
            if (at + count > minutes.size) return null
            val open = minutes[at].open
            var high = open
            var low = open
            var size = 0L
            for (j in 0 until count) {
                val m = minutes[at + j]
                if (m.timeMs != start + j * STEP) return null
                val volume = m.volume ?: return null
                if (volume < 0 || volume > Long.MAX_VALUE - size) return null
                size += volume
                high = maxOf(high, m.high)
                low = minOf(low, m.low)
            }
            return Candle(start, open, high, low, minutes[at + count - 1].close, size)
        }

        fun attach(frame: Timeframe, native: List<Candle>, minutes: List<Candle>, limit: Int, symbol: String = ""): IntradayProjection? {
            if (!frame.canProjectMinutes() || native.size < 2) return null
            val end = minutes.lastOrNull()?.timeMs ?: return null
            val current = native.last()
            val start = current.timeMs
            val width = frame.millis
            if (CmeTradingCalendars.schedule(symbol)?.permits(start, start + width) == false) return null
            if (start % width != 0L || end !in start until start + width) return null
            // Require an exact closed-bar cross-check and equality of the in-progress snapshot.
            // This also checks that a mid-minute subscription included the earlier prints.
            if (native[native.lastIndex - 1] != fold(minutes, start - width, start - STEP)) return null
            if (current != fold(minutes, start, end)) return null
            return IntradayProjection(width, start, limit, native, end, symbol)
        }
    }

    /** Recalculate only affected buckets from replacement snapshots, including late corrections. */
    fun update(minutes: List<Candle>, changes: List<Candle>): Boolean {
        changedClosed = false
        val end = minutes.lastOrNull()?.timeMs ?: return false
        if (end < lastMinute || end - lastMinute > width || end % STEP != 0L) return false
        val latest = end - end % width
        val previous = bars.last().timeMs
        val affected = mutableSetOf<Long>()
        if (latest > previous) {
            affected += previous
            affected += latest
        }
        for (m in changes) {
            if (m.timeMs < first) continue
            if (m.timeMs % STEP != 0L) return false
            affected += m.timeMs - m.timeMs % width
        }
        val revised = mutableListOf<Candle>()
        val schedule = CmeTradingCalendars.schedule(symbol)
        for (start in affected) {
            if (schedule?.permits(start, start + width) == false) return false
            val value = fold(minutes, start, minOf(end, start + width - STEP)) ?: return false
            val i = bars.binarySearchBy(start) { it.timeMs }
            if (i < 0 && start != previous + width) return false
            if (i < 0 || bars[i] != value) {
                revised += value
                if (start < latest) changedClosed = true
            }
        }
        bars = mergeCandles(bars, revised, limit)
        changedClosed = changedClosed || latest > previous
        lastMinute = end
        return true
    }
}

internal fun joinedPreview(native: List<Candle>, tail: List<Candle>, frame: Timeframe, now: Long, limit: Int): List<Candle>? {
    if (native.isEmpty() || tail.isEmpty() || tail.last().timeMs > now - frame.millis) return null
    val anchor = native.last()
    val i = tail.binarySearchBy(anchor.timeMs) { it.timeMs }
    if (i < 0 || i == tail.lastIndex || anchor != tail[i]) return null
    for (j in i + 1..tail.lastIndex) if (tail[j].timeMs - tail[j - 1].timeMs != frame.millis) return null
    return mergeCandles(native, tail.subList(i + 1, tail.size), limit)
}

// A display-only cache. Never feed these bars to ChartLoad, history(), Pine or alerts.
internal class MinutePreview private constructor(
    val contract: String,
    val end: Long,
    val series: Map<Timeframe, List<Candle>>,
) {
    companion object {
        // Limit speculative work only. Other aligned periods still support on-demand handoff.
        val frames = listOf(2, 3, 5, 10, 15, 30, 60).map { Timeframe.ofMinutes(it) }

        // Immutable minute snapshots can be read without holding the market-event lock.
        // A live update replaces one bucket. A correction reseeds the affected suffix.
        fun build(contract: String, minutes: List<Candle>, limit: Int, previous: MinutePreview?,
                  latestOnly: Boolean): MinutePreview {
            val end = minutes.last().timeMs
            val reuse = previous?.takeIf { latestOnly && it.contract == contract && it.end == end }
            val result = mutableMapOf<Timeframe, List<Candle>>()
            for (frame in frames) {
                val width = frame.millis
                val start = end - end % width
                val current = IntradayProjection.fold(minutes, start, end) ?: continue
                val old = reuse?.series?.get(frame)
                if (old != null) {
                    result[frame] = if (old.last() == current) old else old.dropLast(1) + current
                    continue
                }
                val bars = arrayListOf(current)
                var until = start
                while (bars.size < limit) {
                    // Stop at a session break or a missing minute. Never fill the gap synthetically.
                    bars.add(IntradayProjection.fold(minutes, until - width, until - 60_000L) ?: break)
                    until -= width
                }
                if (bars.size >= 2) result[frame] = bars.asReversed()
            }
            return MinutePreview(contract, end, result)
        }
    }
}
