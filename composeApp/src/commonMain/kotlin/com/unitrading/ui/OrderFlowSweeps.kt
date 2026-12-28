package com.unitrading.ui

import com.unitrading.broker.Side
import com.unitrading.broker.marketdata.TapePrint
import com.unitrading.broker.marketdata.TradeBatch
import com.unitrading.broker.marketdata.TradeContract
import com.unitrading.broker.orderflow.BubbleSettings
import com.unitrading.broker.orderflow.BubbleWindow
import com.unitrading.broker.orderflow.TradeBubble
import kotlin.math.roundToLong

internal enum class SweepPrice { LAST, FIRST, VWAP }

internal val sweepOrder = compareBy<TapePrint>({ it.trade.timeMs }, { it.trade.tradeId }, { it.sequence })

/**
 * A chronological, non-overlapping estimate of sweeps from prints. A trade ID identifies an
 * execution, not its parent market order. Never jump over an intervening opposite or unknown print.
 * The order-flow collector owns this index. Published bubbles and their parts are immutable.
 */
internal class SweepBubbles(private val settings: BubbleSettings, private val placement: SweepPrice) {
    init { require(settings.window != BubbleWindow.SINGLE) }

    private val width = settings.window.millis
    private var contract: TradeContract? = null
    private val rows = ArrayDeque<TapePrint>()
    private var visible = emptyList<TradeBubble>()
    private var pending = 0

    private fun contiguous(left: TapePrint, right: TapePrint, tick: Long): Boolean {
        val a = left.trade
        val b = right.trade
        val side = a.aggressor ?: return false
        if (side != b.aggressor || b.timeMs - a.timeMs >= width) return false
        if (!settings.sliding && a.timeMs.floorDiv(width) != b.timeMs.floorDiv(width)) return false
        if (a.price == b.price) return true
        return if (side == Side.BUY) b.price > a.price && b.price - a.price == tick
        else b.price < a.price && a.price - b.price == tick
    }

    private fun makeBubble(source: TradeContract, start: Int, end: Int, volume: Long): TradeBubble {
        val parts = rows.subList(start, end).toList()
        val first = parts.first().trade
        val price = when (placement) {
            SweepPrice.LAST -> parts.last().trade.price
            SweepPrice.FIRST -> first.price
            SweepPrice.VWAP -> {
                // Weight offsets in ticks, avoiding the much larger price * quantity product.
                val tick = source.instrument.tickSize
                val weighted = parts.sumOf { ((it.trade.price - first.price) / tick).toDouble() * it.trade.size }
                first.price + (weighted / volume).roundToLong() * tick
            }
        }
        val windowStart = if (settings.sliding) first.timeMs else first.timeMs.floorDiv(width) * width
        return TradeBubble(source, settings.window, windowStart, price, first.aggressor, volume,
            parts.maxOf { it.trade.size }, parts)
    }

    private fun scan(source: TradeContract, start: Int, end: Int): List<TradeBubble> = buildList {
        var first = start
        var volume = 0L
        for (i in start until end) {
            val trade = rows[i].trade
            if (i > first) {
                val continues = contiguous(rows[i - 1], rows[i], source.instrument.tickSize)
                if (!continues || trade.timeMs - rows[first].trade.timeMs >= width) {
                    // Below threshold, slide past only the expired prints. A qualifying group
                    // has already claimed its executions and cannot feed another window.
                    if (continues && volume < settings.minimumSize) {
                        while (first < i && trade.timeMs - rows[first].trade.timeMs >= width) {
                            volume -= rows[first++].trade.size
                        }
                    } else {
                        if (volume >= settings.minimumSize) add(makeBubble(source, first, i, volume))
                        first = i
                        volume = 0L
                    }
                }
            }
            require(trade.size <= Long.MAX_VALUE - volume) { "Sweep volume overflow" }
            volume += trade.size
        }
        if (volume >= settings.minimumSize) add(makeBubble(source, first, end, volume))
        if (end == rows.size) pending = first
    }

    /** Find the first affected marker before editing the tape. A hard break cannot split a marker. */
    private fun markerAt(index: Int): Int {
        if (index == rows.size) return visible.size
        val key = rows[index]
        val found = visible.binarySearch { sweepOrder.compare(it.parts.first(), key) }
        return if (found < 0) found.inv() else found
    }

    fun apply(batch: TradeBatch): List<TradeBubble> {
        val reset = batch.reset || contract != batch.contract
        if (reset) {
            rows.clear()
            visible = emptyList()
            pending = 0
            contract = batch.contract
        }
        val source = batch.contract ?: return emptyList()
        val removed = if (reset) emptyList() else batch.removed
        val added = batch.added
        if (added.isEmpty() && removed.isEmpty()) return visible

        // Live append: only the final candidate can grow. Historical pages and corrections
        // may join or split runs. Rebuild from the preceding hard break to the next one.
        val start: Int
        val end: Int
        val prefix: Int
        val suffix: Int
        if (removed.isEmpty() && (rows.isEmpty() || added.all { sweepOrder.compare(rows.last(), it) < 0 })) {
            start = pending
            prefix = markerAt(start)
            suffix = visible.size
            rows.addAll(added.sortedWith(sweepOrder))
            end = rows.size
        } else {
            val minMs = minOf(added.minOfOrNull { it.trade.timeMs } ?: Long.MAX_VALUE,
                removed.minOfOrNull { it.trade.timeMs } ?: Long.MAX_VALUE)
            val maxMs = maxOf(added.maxOfOrNull { it.trade.timeMs } ?: Long.MIN_VALUE,
                removed.maxOfOrNull { it.trade.timeMs } ?: Long.MIN_VALUE)
            val from = rows.binarySearch { if (it.trade.timeMs < minMs) -1 else 1 }.inv()
            val until = rows.binarySearch { if (it.trade.timeMs <= maxMs) -1 else 1 }.inv()
            var left = maxOf(0, from - 1)
            var right = minOf(rows.size, until + 1)
            val tick = source.instrument.tickSize
            while (left > 0 && contiguous(rows[left - 1], rows[left], tick)) left--
            while (right < rows.size && contiguous(rows[right - 1], rows[right], tick)) right++
            start = left
            prefix = markerAt(left)
            suffix = markerAt(right)
            val ids = removed.mapTo(mutableSetOf()) { it.sequence }
            val replacement = rows.subList(from, until).filterNotTo(ArrayList()) { it.sequence in ids }
            replacement.addAll(added)
            replacement.sortWith(sweepOrder)
            rows.subList(from, until).clear()
            rows.addAll(from, replacement)
            val shift = replacement.size - (until - from)
            end = right + shift
            if (end < rows.size) pending += shift
        }
        val rebuilt = scan(source, start, end)
        if (prefix != suffix || rebuilt.isNotEmpty()) {
            visible = buildList(prefix + rebuilt.size + visible.size - suffix) {
                addAll(visible.subList(0, prefix))
                addAll(rebuilt)
                addAll(visible.subList(suffix, visible.size))
            }
        }
        return visible
    }
}
