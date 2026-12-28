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

/** Use the exact same RISE / FALL swatches as the settings preview. Marker
 * overrides apply to the shape only, never to these direction labels. */
internal fun TradingPalette.bubbleText(side: Side?) = when (side) {
    Side.BUY -> Up
    Side.SELL -> Down
    null -> Muted
}

internal data class ZoneRule(
    val shape: BubbleShape,
    val enabled: Boolean = true,
    val minimum: Long? = null,
    val buy: Color? = null,
    val sell: Color? = null,
    val scale: Float = 1f,
    val labels: Boolean = true,
    val labelMinimum: Long? = null,
) {
    init {
        require(minimum == null || minimum > 0)
        require(labelMinimum == null || labelMinimum > 0)
        require(scale.isFinite() && scale > 0)
    }

    fun showsSize(volume: Long) = labels && volume >= (labelMinimum ?: 5L)

    fun color(c: TradingPalette, side: Side?) = when (side) {
        Side.BUY -> buy ?: c.Up
        Side.SELL -> sell ?: c.Down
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

    // Appearance stays in Compose. Only a change in eligibility needs a new filter query.
    fun filters(): BubbleZones {
        fun ZoneRule.filter() = ZoneRule(BubbleShape.CIRCLE, enabled, minimum)
        return BubbleZones(upper.filter(), lower.filter(), body.filter())
    }

    fun styled(style: BubbleStyle): BubbleZones {
        if (style.labels && style.scale == 1f) return this
        fun ZoneRule.applyStyle() = copy(labels = labels && style.labels, scale = scale * style.scale)
        return BubbleZones(upper.applyStyle(), lower.applyStyle(), body.applyStyle())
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
    SweepPrice.MID -> "首末中价"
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
    return candles.getOrNull(i)?.bubbleZone(item.zonePrice) ?: BubbleZone.BODY
}

// Adjacent sweeps can skip the midpoint entirely. Anchor to the final execution's
// candle and classify its wick/body separately from the displayed price. Same-price
// groups at 5 ms also terminate at their displayed price. Legacy sweeps use the last
// execution at the selected price, including across a candle boundary.
internal val TradeBubble.markerMs: Long
    get() = if (window == BubbleWindow.MS_5) lastMs else parts.last { it.trade.price == price }.trade.timeMs

internal val TradeBubble.zonePrice: Long
    get() = if (window == BubbleWindow.MS_5) parts.last().trade.price else price

private data class StreamKey(val settings: BubbleSettings, val price: SweepPrice?, val gapMs: Long)

private class BubbleStream(key: StreamKey) {
    private val sweeps = key.price?.let { SweepBubbles(key.settings, it, key.gapMs) }
    private val other = if (sweeps == null) BubbleEngine(key.settings) else null
    var candidates = emptyList<TradeBubble>()
        private set

    fun apply(batch: TradeBatch) {
        candidates = sweeps?.apply(batch) ?: checkNotNull(other).apply(batch)
    }
}

/** One stream per distinct sliding threshold, at most three. The threshold affects when
 * a window closes, so filtering just the smallest threshold's groups would lose events
 * in zones with a larger threshold. Fixed windows, adjacent sweeps and single prints can share one index.
 */
internal class LocatedBubbles {
    private val streams = mutableMapOf<StreamKey, BubbleStream>()

    fun update(query: FlowQuery, replay: TradeBatch, delta: TradeBatch?, candles: List<Candle>,
               gapMs: Long = query.adjacentMs ?: 5L): List<TradeBubble> {
        val settings = query.bubble
        val minima = if (settings == null) emptySet() else BubbleZone.entries
            .map { query.zones[it] }.filter { it.enabled }.map { it.minimum ?: settings.minimumSize }.toSet()
        if (settings == null || minima.isEmpty()) {
            streams.clear()
            return emptyList()
        }
        val price = query.placement.takeIf { query.sweep && settings.window != BubbleWindow.SINGLE }
        val sliding = settings.sliding && settings.window != BubbleWindow.SINGLE &&
            !(price != null && settings.window == BubbleWindow.MS_5)
        val keys = (if (sliding) minima else setOf(minima.min())).map { StreamKey(settings.copy(minimumSize = it), price, gapMs) }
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
                val rule = query.zones[candle.bubbleZone(item.zonePrice)]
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
