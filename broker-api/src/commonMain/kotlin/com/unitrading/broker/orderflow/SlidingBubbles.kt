package com.unitrading.broker.orderflow

import com.unitrading.broker.Side
import com.unitrading.broker.checkedAdd
import com.unitrading.broker.marketdata.*

/**
 * Non-overlapping, event-time sliding windows. Discard only the oldest pending print when
 * a window expires below threshold. Once qualified, keep the whole group until its first
 * print + width. This prevents both double counting and indefinite chains of small trades.
 */
internal class SlidingBubbles(private val settings: BubbleSettings) {
    private data class LaneKey(val price: Long, val side: Side?)
    private val lanes = mutableMapOf<LaneKey, Lane>()
    private var contract: TradeContract? = null
    private val width = settings.window.millis

    private inner class Lane {
        val rows = ArrayList<TapePrint>()
        val ready = ArrayList<TradeBubble>()
        var active: TradeBubble? = null
        var rebuild = false
        private var first = 0
        private var processed = 0
        private var total = 0L

        fun add(print: TapePrint) {
            if (!rebuild && rows.isNotEmpty() && printOrder.compare(rows.last(), print) > 0) rebuild = true
            rows.add(print)
        }

        private fun bubble(source: TradeContract, end: Int): TradeBubble {
            val parts = rows.subList(first, end).toList()
            val t = parts.first().trade
            return TradeBubble(source, settings.window, t.timeMs, t.price, t.aggressor,
                total, parts.maxOf { it.trade.size }, parts)
        }

        fun refresh(source: TradeContract) {
            // Late pages and corrections may change group boundaries. Replay only this price and side.
            if (rebuild) {
                rows.sortWith(printOrder)
                ready.clear()
                processed = 0
                first = 0
                total = 0
                rebuild = false
            }
            for (i in processed until rows.size) {
                val trade = rows[i].trade
                while (first < i && trade.timeMs - rows[first].trade.timeMs >= width) {
                    if (total >= settings.minimumSize) {
                        ready.add(bubble(source, i))
                        total = 0
                        first = i
                    } else {
                        total -= rows[first++].trade.size
                    }
                }
                total = checkedAdd(total, trade.size)
            }
            processed = rows.size
            active = if (total >= settings.minimumSize) bubble(source, processed) else null
        }
    }

    fun apply(batch: TradeBatch): List<TradeBubble> {
        if (batch.reset || contract != batch.contract) {
            lanes.clear()
            contract = batch.contract
        }
        val source = batch.contract ?: return emptyList()
        fun key(p: TapePrint) = LaneKey(p.trade.price, p.trade.aggressor)
        val touched = mutableSetOf<Lane>()
        if (batch.removed.isNotEmpty()) {
            for ((k, expired) in batch.removed.groupBy(::key)) {
                val lane = lanes[k] ?: continue
                val ids = expired.mapTo(mutableSetOf()) { it.sequence }
                lane.rows.removeAll { it.sequence in ids }
                if (lane.rows.isEmpty()) lanes.remove(k) else {
                    lane.rebuild = true
                    touched.add(lane)
                }
            }
        }
        for (p in batch.added) {
            val lane = lanes.getOrPut(key(p)) { Lane() }
            lane.add(p)
            touched.add(lane)
        }
        touched.forEach { it.refresh(source) }
        return buildList {
            for (lane in lanes.values) {
                addAll(lane.ready)
                lane.active?.let { add(it) }
            }
        }.sortedWith(compareBy({ it.firstMs }, { it.parts.first().sequence }))
    }
}
