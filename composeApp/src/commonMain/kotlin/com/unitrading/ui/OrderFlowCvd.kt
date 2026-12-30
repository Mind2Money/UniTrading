package com.unitrading.ui

import com.unitrading.broker.Candle
import com.unitrading.broker.FootprintBar
import com.unitrading.broker.Side
import com.unitrading.broker.marketdata.TapePrint

/**
 * The endpoints come from the unfiltered footprint, never from the large trade list.
 * Keep the intrabar extrema relative to each open. A history page inserted before the
 * live tail then only changes the baseline of later candles. The tape is shared by
 * reference, with one index for the active chart period, independent of Pine periods.
 */
internal class FlowCvd(private val period: Long) {
    private class Bucket {
        private val prints = ArrayList<TapePrint>()
        private var dirty = false
        private var value = 0L
        private var low = 0L
        private var high = 0L
        private var cached: Candle? = null

        private fun accumulate(print: TapePrint) {
            val trade = print.trade
            value += if (trade.aggressor == Side.BUY) trade.size else -trade.size
            low = minOf(low, value)
            high = maxOf(high, value)
        }

        fun add(print: TapePrint) {
            if (!dirty && prints.isNotEmpty() && sweepOrder.compare(prints.last(), print) > 0) dirty = true
            prints.add(print)
            if (!dirty) accumulate(print)
            cached = null
        }

        fun read(bar: FootprintBar): Candle {
            val open = bar.cumulativeDelta - bar.delta
            cached?.takeIf { it.open == open && it.close == bar.cumulativeDelta }?.let { return it }
            if (dirty) {
                prints.sortWith(sweepOrder)
                low = 0L
                high = 0L
                value = 0L
                prints.forEach(::accumulate)
                dirty = false
            }
            return Candle(bar.timeMs, open, open + high, open + low, bar.cumulativeDelta, bar.totalVolume)
                .also { cached = it }
        }
    }

    private val buckets = mutableMapOf<Long, Bucket>()
    fun apply(added: List<TapePrint>, bars: List<FootprintBar>): List<Candle> {
        for (p in added) {
            if (p.trade.size <= 0L || p.trade.aggressor == null) continue
            val start = p.trade.timeMs.floorDiv(period) * period
            buckets.getOrPut(start) { Bucket() }.add(p)
        }
        return bars.map { b -> buckets[b.timeMs]?.read(b)
            ?: Candle(b.timeMs, b.cumulativeDelta, b.cumulativeDelta, b.cumulativeDelta, b.cumulativeDelta, b.totalVolume) }
    }
}
