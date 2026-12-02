package com.unitrading.broker

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.roundToLong
import kotlin.time.Instant

enum class BubbleBasis(val label: String) {
    ORDER("主动方订单号"), TIME("交易所时间聚合（估算）"), PRINT("单笔成交")
}

data class TradeBubble(
    val timeMs: Long, val side: Side, val size: Long, val averagePrice: Long,
    val low: Long, val high: Long, val usSession: Boolean, val percentile: Int?,
    val basis: BubbleBasis,
)

private class PriorSizes {
    private val queue = ArrayDeque<Long>()
    private val sorted = mutableListOf<Long>()

    fun add(size: Long) {
        if (queue.size == 500) sorted.removeAt(sorted.binarySearch(queue.removeFirst()))
        queue.addLast(size)
        val at = sorted.binarySearch(size)
        sorted.add(if (at < 0) -at - 1 else at, size)
    }

    // Highest nearest-rank percentile whose historical cutoff this size reaches.
    fun percentile(size: Long): Int? {
        if (sorted.size < 50) return null
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (sorted[mid] <= size) lo = mid + 1 else hi = mid
        }
        return lo * 100 / sorted.size
    }
}

/** One instance per contiguous subscription. Gateway time aligns markers with the broker's candles.
 * An exchange timestamp without an aggressor ID is only evidence for an estimated group. */
class TradeBubbleTape {
    private val zone = TimeZone.of("America/New_York")
    private val regular = PriorSizes()
    private val extended = PriorSizes()
    private val events = ArrayDeque<TradeBubble>()
    private var open: TradeBubble? = null
    private var orderId: String? = null
    private var sourceNanos: Long? = null
    private var firstMs = 0L
    private var average = 0.0
    private var minute = Long.MIN_VALUE
    private var us = false

    fun add(timeMs: Long, price: Long, size: Long, side: Side?, id: String?, stamp: Long?) {
        if (size <= 0 || price <= 0) return
        if (side == null) {
            finish()
            return
        }
        if (timeMs / 60_000 != minute) {
            minute = timeMs / 60_000
            val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone)
            us = local.hour * 60 + local.minute in 570 until 960
        }
        val prev = open
        val matches = if (id != null || orderId != null) id != null && id == orderId
            else stamp != null && stamp == sourceNanos
        val sameEvent = prev != null && side == prev.side && us == prev.usSession &&
            timeMs - firstMs in 0L..25L && matches
        if (!sameEvent || prev == null || size > Long.MAX_VALUE - prev.size) {
            finish()
            firstMs = timeMs
            orderId = id
            sourceNanos = stamp
            average = price.toDouble()
            val basis = when {
                id != null -> BubbleBasis.ORDER
                stamp != null -> BubbleBasis.TIME
                else -> BubbleBasis.PRINT
            }
            open = TradeBubble(timeMs, side, size, price, price, price, us, rank(size), basis)
        } else {
            val total = prev.size + size
            average += (price - average) * (size.toDouble() / total)
            open = prev.copy(timeMs = timeMs, size = total, averagePrice = average.roundToLong(),
                low = minOf(price, prev.low), high = maxOf(price, prev.high), percentile = rank(total))
        }
    }

    private fun rank(size: Long) = (if (us) regular else extended).percentile(size)

    private fun finish() {
        val event = open ?: return
        (if (event.usSession) regular else extended).add(event.size)
        events.addLast(event)
        if (events.size >= 4096) events.removeFirst()
        open = null
    }

    fun snapshot(): List<TradeBubble> = buildList(events.size + 1) {
        addAll(events)
        open?.let { add(it) }
    }
}
