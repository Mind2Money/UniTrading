package com.unitrading.broker

/** Identifies a broker's range subscription separately from a time-based chart. */
data class RangeSeries(val symbol: String, val ticks: Int) {
    init {
        require(symbol.isNotBlank())
        require(ticks > 0)
    }
}

/**
 * [key] identifies the bar within its subscription, not its timestamp. A broker adapter is responsible for
 * ensuring its keys remain stable across updates; bars can have the same timestamp, even at microsecond precision.
 */
data class RangeCandle(val key: String, val timeMs: Long, val open: Long, val high: Long, val low: Long,
    val close: Long, val volume: Long? = null) {
    internal fun valid() = key.isNotBlank() && low <= minOf(open, close) && high >= maxOf(open, close) &&
        (volume == null || volume >= 0)
}

/** Distinct subscriptions needed after a set of tabs changes. Duplicate tabs share one subscription. */
data class RangeSubscriptionChange(val subscribe: Set<RangeSeries>, val unsubscribe: Set<RangeSeries>)

fun rangeSubscriptionChange(old: Collection<RangeSeries>, next: Collection<RangeSeries>): RangeSubscriptionChange {
    val previous = old.toSet()
    val requested = next.toSet()
    return RangeSubscriptionChange(requested - previous, previous - requested)
}

/**
 * Bounded ordered series. Snapshots are in broker order; an update changes a known key or appends a new bar.
 * A bad batch is rejected as a whole, leaving the last valid data visible. History paging is a separate snapshot.
 */
class RangeCandleBook(private val capacity: Int = 50_000) {
    init { require(capacity > 0) }
    var candles: List<RangeCandle> = emptyList()
        private set

    fun replace(snapshot: List<RangeCandle>): Boolean {
        if (!valid(snapshot)) return false
        candles = snapshot.takeLast(capacity)
        return true
    }

    fun update(batch: List<RangeCandle>): Boolean {
        if (!valid(batch)) return false
        val next = candles.toMutableList()
        val positions = next.mapIndexed { index, candle -> candle.key to index }.toMap()
        for (candle in batch) {
            val position = positions[candle.key]
            if (position == null) next.add(candle) else next[position] = candle
        }
        if (!valid(next)) return false
        candles = next.takeLast(capacity)
        return true
    }

    private fun valid(bars: List<RangeCandle>) = bars.all { it.valid() } &&
        bars.map { it.key }.toSet().size == bars.size && bars.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs }
}
