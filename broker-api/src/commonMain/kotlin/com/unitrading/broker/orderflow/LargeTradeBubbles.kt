package com.unitrading.broker.orderflow

import com.unitrading.broker.Side
import com.unitrading.broker.checkedAdd
import com.unitrading.broker.marketdata.*

enum class BubbleWindow(val millis: Long) {
    SINGLE(0), MS_100(100), MS_250(250), MS_500(500), SECOND(1_000), MS_5(5)
}

data class BubbleSettings(
    val minimumSize: Long = 30,
    val window: BubbleWindow = BubbleWindow.SINGLE,
    val sliding: Boolean = false,
) {
    init { require(minimumSize > 0) }
}

/** Parts retain per-print IDs, bid/ask and native/inferred/unknown attribution for inspection. */
data class TradeBubble(
    val contract: TradeContract,
    val window: BubbleWindow,
    val startMs: Long,
    val price: Long,
    val side: Side?,
    val size: Long,
    val largestPrint: Long,
    val parts: List<TapePrint>,
) {
    val firstMs get() = parts.first().trade.timeMs
    val lastMs get() = parts.last().trade.timeMs
    val count get() = parts.size
}

/** Exact trade prices are independent of the footprint rows. Existing callers keep fixed windows. */
class BubbleEngine(private val settings: BubbleSettings = BubbleSettings()) {
    private data class Key(val start: Long, val price: Long, val side: Side?, val single: Long?)
    private class Group {
        val parts = mutableMapOf<Long, TapePrint>()
        var size = 0L
    }

    private val sliding = if (settings.sliding && settings.window != BubbleWindow.SINGLE)
        SlidingBubbles(settings) else null
    private var contract: TradeContract? = null
    private val groups = mutableMapOf<Key, Group>()
    private val visible = mutableMapOf<Key, TradeBubble>()

    fun apply(batch: TradeBatch): List<TradeBubble> {
        sliding?.let { return it.apply(batch) }
        if (batch.reset || contract != batch.contract) {
            groups.clear()
            visible.clear()
            contract = batch.contract
        }
        val source = batch.contract ?: return emptyList()
        val changed = mutableSetOf<Key>()
        val width = settings.window.millis
        fun change(print: TapePrint, remove: Boolean) {
            val trade = print.trade
            val single = width == 0L
            if (single && trade.size < settings.minimumSize) return
            val start = if (single) trade.timeMs else trade.timeMs / width * width
            val key = Key(start, trade.price, trade.aggressor, if (single) print.sequence else null)
            val group = groups.getOrPut(key, ::Group)
            if (remove) {
                group.parts.remove(print.sequence)
                group.size -= trade.size
                if (group.parts.isEmpty()) groups.remove(key)
            } else {
                group.parts[print.sequence] = print
                group.size = checkedAdd(group.size, trade.size)
            }
            changed.add(key)
        }
        for (print in batch.removed) change(print, true)
        for (print in batch.added) change(print, false)
        for (key in changed) {
            val group = groups[key]
            if (group == null || group.size < settings.minimumSize) {
                visible.remove(key)
                continue
            }
            val parts = group.parts.values.sortedWith(printOrder)
            visible[key] = TradeBubble(source, settings.window, key.start, key.price, key.side,
                group.size, parts.maxOf { it.trade.size }, parts)
        }
        return visible.values.sortedWith(compareBy({ it.firstMs }, { it.parts.first().sequence }))
    }
}
