package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.floor

@Composable
internal fun profileMarkers(data: FlowView): List<Pair<Long, String>> {
    val high = data.analysis.valueAreaHigh
    val poc = data.analysis.poc ?: return emptyList()
    val low = data.analysis.valueAreaLow
    return remember(high, poc, low) {
        // At the open the same tick can be the POC and either or both value area boundaries.
        listOfNotNull(high?.let { "VAH" to it }, "vPOC" to poc, low?.let { "VAL" to it })
            .groupBy({ it.second }, { it.first }).map { (price, names) -> price to names.joinToString(" · ") }
    }
}

/** The profile and its scale belong to the loaded session. Only its projection changes with the chart. */
@Composable
internal fun BubbleProfile(data: FlowView, range: FlowRange, step: Long, modifier: Modifier, style: BubbleStyle, markers: List<Pair<Long, String>>) {
    val analysis = data.analysis
    val levels = analysis.levels
    val poc = analysis.poc ?: return
    val peak = levels.getOrNull(levels.binarySearchBy(poc) { it.price })?.totalVolume ?: return
    if (peak <= 0 || step <= 0) return
    val high = analysis.valueAreaHigh
    val low = analysis.valueAreaLow
    val instrument = data.frame.contract?.instrument
    val description = remember(markers, instrument) {
        markers.joinToString { (price, name) -> instrument?.let { "$name ${it.formatPrice(price)}" } ?: name }
    }
    val c = TradingColors
    Canvas(modifier.clipToBounds().testTag("flow-bubble-profile").semantics { contentDescription = description }) {
        if (size.width < 30.dp.toPx() || size.height < 15.dp.toPx()) return@Canvas
        fun y(price: Long) = range.fraction(price) * size.height
        fun indexAt(price: Double): Int {
            val i = levels.binarySearch { it.price.toDouble().compareTo(price) }
            return if (i < 0) i.inv() else i
        }
        val width = size.width * (style.profileWidth.coerceIn(5, 50) / 100f)
        val pitch = (size.height * step.toDouble() / range.span).toFloat()
        val height = (pitch * .94f).coerceIn(1f, 32.dp.toPx())
        val alpha = (100 - style.profileTransparency.coerceIn(0, 100)) / 100f
        val area = c.Brand.copy(alpha = alpha)
        val tail = c.Brand.copy(alpha = alpha * .59f)
        val end = indexAt(range.high + step * .5)
        var index = indexAt(range.low - step * .5)
        while (index < end) {
            val level = levels[index++]
            val center = y(level.price)
            var volume = level.totalVolume
            var price = level.price
            // Draw a dense pixel row once, retaining its widest bar without accumulating opacity.
            if (pitch < 1f) {
                while (index < end && floor(y(levels[index].price)) == floor(center)) {
                    val next = levels[index++]
                    if (next.totalVolume > volume) {
                        volume = next.totalVolume
                        price = next.price
                    }
                }
            }
            val top = if (pitch < 1f) floor(center) else center - height / 2
            val inside = low != null && high != null && price in low..high
            drawRect(if (inside) area else tail, Offset(0f, top), Size(width * (volume.toFloat() / peak), height))
        }

        for ((price, _) in markers) {
            val at = y(price)
            if (at !in 0f..size.height) continue
            val primary = price == poc
            drawLine(if (primary) c.Ink.copy(.42f) else c.Muted.copy(.34f),
                Offset(0f, at), Offset(size.width, at), if (primary) 1.dp.toPx() else .75.dp.toPx())
        }
    }
}

// Keep the price level at the true y. Only move the tag along its line. Prefer the
// right edge, using the next free interval when an execution or a candle covers it.
private val profileLabel = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

internal fun DrawScope.drawProfilePrices(
    markers: List<Pair<Long, String>>, poc: Long?, c: TradingPalette, measure: TextMeasurer,
    right: Float, bottom: Float, range: FlowRange, spec: com.unitrading.broker.Instrument,
    blockers: (top: Float, bottom: Float, reserve: (Float, Float) -> Unit) -> Unit,
) {
    if (markers.isEmpty()) return
    val gap = 3.dp.toPx()
    var lastBottom = 0f
    var lastLeft = right
    val blocked = mutableListOf<Pair<Float, Float>>()
    for ((price, name) in markers) {
        val at = range.fraction(price) * bottom
        if (at !in 0f..bottom) continue
        val label = measure.measure("$name  ${spec.formatPrice(price)}", profileLabel)
        val w = label.size.width + gap * 2
        val h = label.size.height.toFloat()
        if (h > bottom || w > right) continue
        val top = (at - h / 2f).coerceIn(0f, bottom - h)
        val end = if (top < lastBottom) lastLeft else right
        blocked.clear()
        blockers(top, top + h) { a, b -> if (b > 0f && a < end) blocked.add(a - gap to b + gap) }
        // Leave the floating summary and range controls readable near the plot edges.
        if (top < 48.dp.toPx()) blocked.add(right - 464.dp.toPx() to right)
        if (top + h > bottom - 50.dp.toPx()) blocked.add(right - 356.dp.toPx() to right)
        var left = end - w
        for ((a, b) in blocked.sortedByDescending { it.second }) {
            if (b <= left) break
            if (a < left + w) left = a - w
        }
        if (left < 0f) left = (end - w).coerceAtLeast(0f)
        drawRect(c.Chart.copy(.93f), Offset(left, top), Size(w, h))
        drawText(label, if (price == poc) c.Accent else c.Muted, Offset(left + gap, top))
        lastBottom = top + h
        lastLeft = left
    }
}
