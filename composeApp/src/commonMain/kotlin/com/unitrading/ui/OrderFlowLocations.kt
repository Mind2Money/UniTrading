package com.unitrading.ui

import androidx.compose.ui.graphics.Color
import com.unitrading.broker.Candle
import com.unitrading.broker.Side
import com.unitrading.broker.marketdata.TapePrint
import com.unitrading.broker.marketdata.TradeBatch
import com.unitrading.broker.orderflow.BubbleEngine
import com.unitrading.broker.orderflow.BubbleSettings
import com.unitrading.broker.orderflow.BubbleWindow
import com.unitrading.broker.orderflow.TradeBubble

internal enum class BubbleZone(val label: String) {
    UPPER("上针尖"), LOWER("下针尖"), BODY("实体 Body"),
}

internal enum class BubbleShape(val label: String) {
    CIRCLE("圆形"), UP("上三角"), DOWN("下三角"), DIAMOND("菱形"), SQUARE("方形"),
}

internal data class ZoneRule(
    val shape: BubbleShape,
    val enabled: Boolean = true,
    val minimum: Long? = null,
    val buy: Color? = null,
    val sell: Color? = null,
) {
    init { require(minimum == null || minimum > 0) }

    fun color(c: TradingPalette, side: Side?) = when (side) {
        Side.BUY -> buy ?: c.UpText
        Side.SELL -> sell ?: c.DownText
        null -> c.Muted
    }
}

internal data class BubbleZones(
    val upper: ZoneRule = ZoneRule(BubbleShape.DOWN),
    val lower: ZoneRule = ZoneRule(BubbleShape.UP),
    val body: ZoneRule = ZoneRule(BubbleShape.CIRCLE),
) {
    operator fun get(zone: BubbleZone) = when (zone) {
        BubbleZone.UPPER -> upper
        BubbleZone.LOWER -> lower
        BubbleZone.BODY -> body
    }

    fun withRule(zone: BubbleZone, rule: ZoneRule) = when (zone) {
        BubbleZone.UPPER -> copy(upper = rule)
        BubbleZone.LOWER -> copy(lower = rule)
        BubbleZone.BODY -> copy(body = rule)
    }
}

internal fun SweepPrice.label() = when (this) {
    SweepPrice.LAST -> "末笔价"
    SweepPrice.FIRST -> "首笔价"
    SweepPrice.VWAP -> "加权均价"
}

// The open and close belong to the body, including a doji's single body price.
// Re-evaluate against the current candle on every snapshot so backfill can change the open.
internal fun Candle.bubbleZone(price: Long) = when {
    price > maxOf(open, close) -> BubbleZone.UPPER
    price < minOf(open, close) -> BubbleZone.LOWER
    else -> BubbleZone.BODY
}

internal fun FlowView.zoneOf(item: TradeBubble): BubbleZone {
    val width = query.period.millis
    val time = item.markerMs.floorDiv(width) * width
    val i = candles.binarySearchBy(time) { it.timeMs }
    return candles.getOrNull(i)?.bubbleZone(item.price) ?: BubbleZone.BODY
}

// Select the last real fill at the chosen price. A sweep crossing a minute boundary must
// never place its first price in a candle which never traded there. Sweeps are contiguous
// in ticks, so the rounded VWAP is also a traded price. Same-price groups use their last fill.
internal val TradeBubble.markerMs: Long get() = parts.last { it.trade.price == price }.trade.timeMs

private data class StreamKey(val settings: BubbleSettings, val price: SweepPrice?)

private class BubbleStream(key: StreamKey) {
    private val sweeps = key.price?.let { SweepBubbles(key.settings, it) }
    private val other = if (sweeps == null) BubbleEngine(key.settings) else null
    var candidates = emptyList<TradeBubble>()
        private set

    fun apply(batch: TradeBatch) {
        candidates = sweeps?.apply(batch) ?: checkNotNull(other).apply(batch)
    }
}

/** One stream per distinct sliding threshold, at most three. The threshold affects when
 * a window closes, so filtering just the smallest threshold's groups would lose events
 * in zones with a larger threshold. Fixed windows and single prints can share one index.
 */
internal class LocatedBubbles {
    private val streams = mutableMapOf<StreamKey, BubbleStream>()

    fun update(query: FlowQuery, replay: TradeBatch, delta: TradeBatch?, candles: List<Candle>): List<TradeBubble> {
        val settings = query.bubble
        val minima = if (settings == null) emptySet() else BubbleZone.entries
            .map { query.zones[it] }.filter { it.enabled }.map { it.minimum ?: settings.minimumSize }.toSet()
        if (settings == null || minima.isEmpty()) {
            streams.clear()
            return emptyList()
        }
        val sliding = settings.sliding && settings.window != BubbleWindow.SINGLE
        val price = query.placement.takeIf { query.sweep && settings.window != BubbleWindow.SINGLE }
        val keys = (if (sliding) minima else setOf(minima.min())).map { StreamKey(settings.copy(minimumSize = it), price) }
        streams.keys.retainAll(keys)
        val result = ArrayList<TradeBubble>()
        val period = query.period.millis
        for (key in keys) {
            val previous = streams[key]
            val stream = previous ?: BubbleStream(key).also { streams[key] = it }
            if (previous == null) stream.apply(replay) else if (delta != null) stream.apply(delta)
            if (candles.isEmpty()) continue
            var i = 0
            // Same-price lanes can overlap in time, so sort them by completion, not start.
            val items = if (settings.window == BubbleWindow.SINGLE || price != null) stream.candidates
                else stream.candidates.sortedWith(completionOrder)
            for (item in items) {
                if (!query.side.matches(item.side)) continue
                val time = item.markerMs.floorDiv(period) * period
                while (i < candles.lastIndex && candles[i].timeMs < time) i++
                val candle = candles[i]
                if (candle.timeMs != time) continue
                val rule = query.zones[candle.bubbleZone(item.price)]
                val minimum = rule.minimum ?: settings.minimumSize
                if (rule.enabled && item.size >= minimum && (!sliding || key.settings.minimumSize == minimum)) result.add(item)
            }
        }
        if (keys.size <= 1) return result
        // Different thresholds can identify overlapping groups across a wick/body boundary.
        // The first completed group wins. Each execution belongs to at most one visible group.
        result.sortWith(completionOrder)
        var end: TapePrint? = null
        val lanes = mutableMapOf<Pair<Long, Side?>, TapePrint>()
        return result.filter { item ->
            val lane = if (price == null) item.price to item.side else null
            val previous = if (lane == null) end else lanes[lane]
            if (previous != null && sweepOrder.compare(previous, item.parts.first()) >= 0) false
            else {
                if (lane == null) end = item.parts.last() else lanes[lane] = item.parts.last()
                true
            }
        }
    }
}

private val completionOrder = Comparator<TradeBubble> { a, b -> sweepOrder.compare(a.parts.last(), b.parts.last()) }
