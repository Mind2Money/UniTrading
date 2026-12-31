package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.chart.cursorSlotX
import kotlin.math.roundToLong

// Normalized coordinates keep the panels aligned across different axes and DPI settings.
internal data class FlowPointer(val origin: String, val x: Float, val y: Float, val projectedTime: Long? = null,
    val draggingLine: Boolean = false) {
    // An off-screen time belongs to neither the first nor the last visible candle.
    fun barIndex(axis: FlowAxis): Int? = if (projectedTime == null) axis.index(x) else null
    fun plotX(axis: FlowAxis): Float = if (projectedTime != null || draggingLine) x
        else cursorSlotX(axis.x(axis.slot(x)), axis.step, 0f, 1f) ?: x
    fun timeOn(axis: FlowAxis, period: Long, barTime: (Int) -> Long): Long {
        projectedTime?.let { return it }
        val slot = axis.slot(x)
        val nearest = slot.coerceIn(0, axis.count - 1)
        return barTime(nearest) + (slot - nearest) * period
    }
    fun withDirection(text: String) = when {
        projectedTime == null -> text
        x <= 0f -> "← $text"
        x >= 1f -> "$text →"
        else -> text
    }
}

@Stable
internal class FlowCursor {
    var publish: ((FlowPointer?) -> Unit)? = null
    var remote by mutableStateOf<FlowPointer?>(null)
    var priceRange by mutableStateOf<FlowRange?>(null, object : SnapshotMutationPolicy<FlowRange?> {
        override fun equivalent(a: FlowRange?, b: FlowRange?) = a?.low == b?.low && a?.high == b?.high
    })
    private var local by mutableStateOf<FlowPointer?>(null)
    var point: FlowPointer?
        get() = local ?: remote
        set(value) {
            local = value
            publish?.invoke(value)
        }
    fun synchronize(incoming: FlowPointer?, otherOwner: Boolean, republish: Boolean) {
        if (otherOwner) local = null
        remote = incoming
        // A stationary mouse must follow new bars, backfills, zoom and price-scale changes too.
        if (republish) local?.let { publish?.invoke(it) }
    }
    fun clear(origin: String) { if (local?.origin == origin) point = null }
}

internal fun FlowRange.valueAt(fraction: Float, step: Long = 1) =
    ((high - fraction * span) / step).roundToLong() * step

@Composable
internal fun Modifier.flowCrosshair(
    cursor: FlowCursor?, origin: String, axis: FlowAxis?,
    left: Dp = 0.dp, right: Dp = 0.dp, top: Dp = 0.dp, bottom: Dp = 0.dp,
    leftAxis: Boolean = false, timeOnTop: Boolean = false,
    xLabel: ((FlowPointer) -> String)? = null, yLabel: ((Float) -> String)? = null,
): Modifier {
    if (cursor == null) return this
    val lineGesture = if (origin == "price" || origin == "ladder" || origin == "profile") LocalFlowTrades.current.gesture else null
    val c = TradingColors
    val meter = rememberTextMeasurer(cacheSize = 24)
    val font = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 4f)) }
    DisposableEffect(cursor, origin) { onDispose { cursor.clear(origin) } }
    return pointerInput(cursor, origin, left, right, top, bottom, lineGesture) {
        val x0 = left.toPx()
        val y0 = top.toPx()
        val end = right.toPx()
        val base = bottom.toPx()
        awaitPointerEventScope {
            var start = Offset.Zero
            var panning = false
            while (true) {
                // Observe before child gestures. Never consume a click, pan, pinch, or wheel.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val p = event.changes.firstOrNull() ?: continue
                val w = size.width - x0 - end
                val h = size.height - y0 - base
                val pos = p.position
                val touch = p.type == PointerType.Touch
                if (p.changedToDownIgnoreConsumed()) {
                    start = pos
                    panning = false
                }
                if (touch && (event.changes.size > 1 || (pos - start).getDistance() > viewConfiguration.touchSlop)) {
                    panning = true
                }
                // The line handler runs inside the plot in Initial. Read its tick-rounded
                // preview in Final, after it has accounted for any label-to-line offset.
                val line = if (lineGesture != null && p.type == PointerType.Mouse && p.pressed) {
                    awaitPointerEvent(PointerEventPass.Final)
                    lineGesture.drag
                } else null
                if (line != null && w > 0 && h > 0) {
                    cursor.point = FlowPointer(origin, ((pos.x - x0) / w).coerceIn(0f, 1f),
                        (line.scale.y(line.price) / h).coerceIn(0f, 1f), draggingLine = true)
                } else if (event.type == PointerEventType.Exit || (touch && p.changedToUpIgnoreConsumed())) {
                    cursor.clear(origin)
                } else if (w <= 0f || h <= 0f || pos.x !in x0..(x0 + w) || pos.y !in y0..(y0 + h) ||
                    (touch && panning)) {
                    cursor.clear(origin)
                } else {
                    cursor.point = FlowPointer(origin, (pos.x - x0) / w, (pos.y - y0) / h)
                }
            }
        }
    }.drawWithContent {
        drawContent()
        val point = cursor.point ?: return@drawWithContent
        val x0 = left.toPx()
        val end = size.width - right.toPx()
        val y0 = top.toPx()
        val base = size.height - bottom.toPx()
        if (end <= x0 || base <= y0) return@drawWithContent
        val fx = if (axis != null) point.plotX(axis) else point.x
        val x = when {
            point.projectedTime != null && fx <= 0f -> x0 + 1f
            point.projectedTime != null && fx >= 1f -> end - 1f
            else -> x0 + fx * (end - x0)
        }
        val y = y0 + point.y * (base - y0)
        val color = c.Ink.copy(alpha = .67f)
        val stroke = 1.dp.toPx().coerceAtLeast(1f)
        fun badge(label: String, cx: Float, cy: Float) {
            val text = meter.measure(label, font)
            val width = text.size.width + 8.dp.toPx()
            val height = text.size.height + 4.dp.toPx()
            val at = Offset((cx - width * .5f).coerceIn(0f, (size.width - width).coerceAtLeast(0f)),
                (cy - height * .5f).coerceIn(0f, (size.height - height).coerceAtLeast(0f)))
            drawRect(c.Ink, at, Size(width, height))
            drawText(text, c.Chart, at + Offset(4.dp.toPx(), 2.dp.toPx()))
        }
        drawLine(color, Offset(x, y0), Offset(x, base), stroke, pathEffect = dash)
        if (origin == point.origin) {
            drawLine(color, Offset(x0, y), Offset(end, y), stroke, pathEffect = dash)
            if (yLabel != null) badge(yLabel(point.y), if (leftAxis) x0 / 2 else (end + size.width) / 2, y)
        }
        if (xLabel != null) badge(point.withDirection(xLabel(point)), x, if (timeOnTop) y0 * .5f else (base + size.height) * .5f)
    }.graphicsLayer() // Retain the underlying chart when the cursor alone moves.
}
