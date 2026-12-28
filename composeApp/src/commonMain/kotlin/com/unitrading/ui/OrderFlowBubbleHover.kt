package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.broker.*
import com.unitrading.broker.orderflow.TradeBubble
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class BubbleExtreme(val price: Long, val last: Long, val total: Long)
internal data class BubbleRange(val high: BubbleExtreme, val low: BubbleExtreme, val ticks: Long)

// Parts are in tape order. A sweep can revisit either extreme. Its marker price,
// candle high/low and the footprint's row increment must never enter this calculation.
internal fun TradeBubble.tradeRange(): BubbleRange {
    var high = Long.MIN_VALUE
    var low = Long.MAX_VALUE
    var highLast = 0L
    var lowLast = 0L
    var highTotal = 0L
    var lowTotal = 0L
    for (part in parts) {
        val trade = part.trade
        if (trade.price >= high) {
            if (trade.price > high) highTotal = 0
            high = trade.price
            highLast = trade.size
            highTotal += trade.size
        }
        if (trade.price <= low) {
            if (trade.price < low) lowTotal = 0
            low = trade.price
            lowLast = trade.size
            lowTotal += trade.size
        }
    }
    return BubbleRange(BubbleExtreme(high, highLast, highTotal), BubbleExtreme(low, lowLast, lowTotal),
        (high - low) / contract.instrument.tickSize)
}

internal class BubbleDot(var bubble: TradeBubble, var center: Offset, var zone: BubbleZone) {
    var radius = 0f
    var shape = BubbleShape.CIRCLE
    fun contains(point: Offset): Boolean {
        val x = abs(point.x - center.x)
        val y = point.y - center.y
        if (x > radius || abs(y) > radius) return false
        return when (shape) {
            BubbleShape.CIRCLE -> x * x + y * y <= radius * radius
            BubbleShape.SQUARE -> true
            BubbleShape.DIAMOND -> x + abs(y) <= radius
            BubbleShape.UP -> 2 * x <= radius + y
            BubbleShape.DOWN -> 2 * x <= radius - y
        }
    }
}

internal data class BubbleHit(val item: TradeBubble, val zone: BubbleZone, val center: Offset, val radius: Float)

internal class BubbleInspector(private val lastOnTop: Boolean = false) {
    // Only the painted markers in the current viewport. No tape scan on cursor movement.
    val dots = mutableListOf<BubbleDot>()
    private var pointer: Offset? = null
    var plotWidth = Float.POSITIVE_INFINITY
    var plotHeight = Float.POSITIVE_INFINITY
    var hit by mutableStateOf<BubbleHit?>(null)
        private set

    fun move(point: Offset?) {
        pointer = point
        if (point == null) hit = null else refresh()
    }

    fun refresh() {
        val pos = pointer ?: return
        if (pos.x < 0 || pos.y < 0 || pos.x > plotWidth || pos.y > plotHeight) {
            hit = null
            return
        }
        var best: BubbleDot? = null
        var nearest = Float.POSITIVE_INFINITY
        for (i in dots.indices) {
            val dot = dots[i]
            if (!dot.contains(pos)) continue
            val distance = (pos - dot.center).getDistanceSquared()
            if (distance < nearest || lastOnTop && distance == nearest) {
                nearest = distance
                best = dot
            }
        }
        hit = best?.let { BubbleHit(it.bubble, it.zone, it.center, it.radius) }
    }
}

// Observe without consuming presses, drawing gestures, crosshairs, or touch-cell taps.
internal fun Modifier.bubbleHover(inspector: BubbleInspector) = pointerInput(inspector) {
    try {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val mouse = event.changes.firstOrNull()
                inspector.move(if ((event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                    mouse?.type == PointerType.Mouse && !mouse.pressed && !event.buttons.areAnyPressed
                ) mouse.position else null)
            }
        }
    } finally {
        inspector.move(null)
    }
}

internal fun Modifier.refreshBubbles(inspector: BubbleInspector) = drawWithContent {
    inspector.dots.clear()
    inspector.plotWidth = size.width
    inspector.plotHeight = size.height
    drawContent()
    inspector.refresh()
}

@Composable
internal fun BubbleRangeRows(item: TradeBubble, spec: Instrument) {
    val range = remember(item) { item.tradeRange() }
    val c = TradingColors
    val zh = LocalLanguage.current == UiLanguage.CHINESE
    val lots = if (zh) " 张" else ""
    @Composable fun line(name: String, price: String, last: String, total: String, header: Boolean = false) {
        val ink = if (header) c.Muted else c.Ink
        val size = if (header) 11 else 12
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlowText(name, Modifier.weight(1.25f), c.Muted, size, header, TextAlign.Start)
            FlowText(price, Modifier.weight(1.25f), ink, size, !header, TextAlign.End)
            FlowText(last, Modifier.weight(1f), ink, size, align = TextAlign.End)
            FlowText(total, Modifier.weight(1.12f), ink, size, align = TextAlign.End)
        }
    }
    @Composable fun level(name: String, value: BubbleExtreme) {
        line(name, spec.formatPrice(value.price), "${value.last}$lots", "${value.total}$lots")
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FlowText(if (zh) "幅度  ${range.ticks} ticks" else "Range  ${range.ticks} ticks", color = c.Accent, strong = true)
            FlowText(if (zh) "最大单笔  ${item.largestPrint} 张" else "Largest  ${item.largestPrint}", color = c.Muted, size = 11)
        }
        line("", if (zh) "成交价" else "Price", if (zh) "末笔" else "Last", if (zh) "该价合计" else "At price", true)
        if (range.high.price == range.low.price) level(if (zh) "最高／最低" else "High / low", range.high)
        else {
            level(if (zh) "最高" else "High", range.high)
            level(if (zh) "最低" else "Low", range.low)
        }
    }
}

@Composable
internal fun BubbleHoverCard(inspector: BubbleInspector, spec: Instrument, modifier: Modifier = Modifier) {
    val hit = inspector.hit ?: return
    val item = hit.item
    val zone = LocalOrderFlowTimeZone.current
    val c = TradingColors
    val zh = LocalLanguage.current == UiLanguage.CHINESE
    val tint = c.bubbleText(item.side)
    val shape = RoundedCornerShape(8.dp)
    Layout(modifier = modifier.fillMaxSize(), content = {
        Column(Modifier.width(286.dp).background(c.Surface.copy(.98f), shape)
            .border(1.dp, c.Border, shape).testTag("flow-bubble-hover").padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FlowText(LocalLanguage.current.render(sideName(item.side)), color = tint, strong = true)
                FlowText(if (zh) "${item.size} 张  ·  ${item.count} 笔" else "${item.size} lots  ·  ${item.count} trades",
                    Modifier.weight(1f).padding(start = 7.dp), tint, 13, true, TextAlign.Start)
                FlowText(LocalLanguage.current.render(hit.zone.label), color = c.Muted, size = 11)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                FlowText(zone.printTime(item.lastMs), color = c.Muted, size = 11)
                val value = spec.formatPrice(item.price)
                FlowText(if (zh) "标记价  $value" else "Marker  $value", color = c.Muted, size = 11)
            }
            DividerLine()
            BubbleRangeRows(item, spec)
        }
    }) { children, limits ->
        val card = children.single().measure(limits.copy(minWidth = 0, minHeight = 0))
        val xMax = limits.maxWidth - card.width
        val yMax = limits.maxHeight - card.height
        val gap = hit.radius + 10.dp.toPx()
        val right = hit.center.x + gap
        val left = hit.center.x - gap - card.width
        val x = when {
            right <= xMax -> right
            left >= 0f -> left
            else -> hit.center.x - card.width / 2f
        }
        val y = when {
            right <= xMax || left >= 0f -> hit.center.y - card.height / 2f
            hit.center.y + gap <= yMax -> hit.center.y + gap
            else -> hit.center.y - gap - card.height
        }
        layout(limits.maxWidth, limits.maxHeight) {
            card.place(x.roundToInt().coerceIn(0, xMax), y.roundToInt().coerceIn(0, yMax))
        }
    }
}
