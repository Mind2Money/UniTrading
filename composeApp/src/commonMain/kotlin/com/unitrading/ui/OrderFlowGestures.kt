package com.unitrading.ui

import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.chart.PRICE_DRAG_GAIN
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

private enum class FlowRegion { PLOT, TIME, VALUE }

/**
 * Gutters belong to their axis. Keep the down region through the drag and leave normal
 * taps for cells and large trades. Recomposition on a new tape batch must not cancel a drag.
 */
@Composable
internal fun Modifier.flowGestures(
    left: Dp = 0.dp, right: Dp = 0.dp, top: Dp = 0.dp, bottom: Dp = 0.dp, vertical: Boolean = false,
    onZoom: (factor: Float, x: Float, y: Float) -> Unit,
    onValueZoom: (factor: Float, y: Float) -> Unit,
    onPan: (dx: Float, dy: Float, y: Float) -> Unit,
    onPaneToggle: (() -> Unit)? = null,
    onReset: () -> Unit,
): Modifier {
    val focus by rememberUpdatedState(onPaneToggle)
    val zoom by rememberUpdatedState(onZoom)
    val valueZoom by rememberUpdatedState(onValueZoom)
    val pan by rememberUpdatedState(onPan)
    val reset by rememberUpdatedState(onReset)
    return pointerInput(left, right, top, bottom, vertical) {
        val x0 = left.toPx()
        val y0 = top.toPx()
        val end = right.toPx()
        val base = bottom.toPx()
        awaitPointerEventScope {
            fun region(p: Offset) = when {
                p.y < y0 || p.y >= size.height - base -> FlowRegion.TIME
                p.x < x0 || p.x >= size.width - end -> FlowRegion.VALUE
                else -> FlowRegion.PLOT
            }
            fun valueAxis(r: FlowRegion) = r == FlowRegion.VALUE || (vertical && r == FlowRegion.PLOT)
            var origin = Offset.Zero
            var mode = FlowRegion.PLOT
            var dragging = false
            var pinching = false
            var primary = false
            var lastTap: PointerInputChange? = null
            while (true) {
                // Take transforms before clickable children, without consuming the initial press.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val first = event.changes.firstOrNull() ?: continue
                // A drawing, menu or order control owns this pointer stream.
                if (first.isConsumed) {
                    primary = false
                    dragging = false
                    pinching = false
                    lastTap = null
                    continue
                }
                val width = (size.width - x0 - end).coerceAtLeast(1f)
                val height = (size.height - y0 - base).coerceAtLeast(1f)
                fun x(p: Offset) = ((p.x - x0) / width).coerceIn(0f, 1f)
                fun y(p: Offset) = ((p.y - y0) / height).coerceIn(0f, 1f)
                if (event.type == PointerEventType.Scroll) {
                    if (first.isConsumed) continue
                    val delta = first.scrollDelta
                    val at = first.position
                    val axis = region(at)
                    if (!delta.x.isFinite() || !delta.y.isFinite() || delta == Offset.Zero) continue
                    // Match TradingChart's wheel factors, including precision trackpad deltas.
                    when {
                        abs(delta.x) > abs(delta.y) -> pan(-delta.x * .1f, 0f, y(at))
                        valueAxis(axis) -> valueZoom(1.2f.pow(-delta.y.coerceIn(-64f, 64f)), y(at))
                        else -> zoom(exp(-.12f * delta.y.coerceIn(-64f, 64f)), x(at), y(at))
                    }
                    first.consume()
                    lastTap = null
                    continue
                }
                if (first.changedToDownIgnoreConsumed() && event.changes.none { it.previousPressed }) {
                    primary = first.type != PointerType.Mouse || event.buttons.isPrimaryPressed
                    origin = first.position
                    mode = region(origin)
                    dragging = false
                    pinching = false
                }
                if (!primary) continue
                if (event.changes.count { it.pressed } >= 2) {
                    pinching = true
                    lastTap = null
                    val at = event.calculateCentroid(useCurrent = false)
                    if (at != Offset.Unspecified) {
                        val factor = event.calculateZoom()
                        if (factor.isFinite() && factor > 0f && factor != 1f) {
                            when {
                                valueAxis(mode) -> valueZoom(factor, y(at))
                                mode == FlowRegion.TIME -> zoom(factor, x(at), 1f)
                                else -> zoom(factor, x(at), y(at))
                            }
                        }
                        val delta = event.calculatePan()
                        if (mode == FlowRegion.PLOT && delta != Offset.Zero) pan(delta.x / width, delta.y / height, y(at))
                    }
                } else if (first.pressed && first.previousPressed && !pinching) {
                    val distance = first.position - origin
                    val threshold = if (first.type == PointerType.Mouse) 2.dp.toPx() else viewConfiguration.touchSlop
                    if (!dragging && distance.getDistance() < threshold) continue
                    val d = if (dragging) first.position - first.previousPosition else distance
                    dragging = true
                    lastTap = null
                    when (mode) {
                        FlowRegion.VALUE -> if (d.y != 0f) valueZoom(exp(-PRICE_DRAG_GAIN * d.y / height), .5f)
                        FlowRegion.TIME -> if (d.x != 0f) zoom(exp(3f * d.x / width), .5f, 1f)
                        FlowRegion.PLOT -> pan(d.x / width, d.y / height, y(origin))
                    }
                } else if (first.changedToUpIgnoreConsumed() && !dragging && !pinching && (mode != FlowRegion.PLOT || focus != null)) {
                    val previous = lastTap
                    if (previous != null && (mode != FlowRegion.TIME || first.position.x in x0..(size.width - end)) &&
                        first.uptimeMillis - previous.uptimeMillis <= viewConfiguration.doubleTapTimeoutMillis &&
                        previous.type == first.type && region(previous.position) == mode &&
                        (previous.position - first.position).getDistance() <=
                            (if (first.type == PointerType.Mouse) 8.dp else 18.dp).toPx()) {
                        if (mode == FlowRegion.PLOT) focus?.invoke() else reset()
                        lastTap = null
                        first.consume()
                    } else lastTap = first
                }
                if (pinching || dragging) event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) {
                    primary = false
                    pinching = false
                    dragging = false
                }
            }
        }
    }
}
