package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import com.unitrading.app.FloatingUnit
import com.unitrading.broker.*
import com.unitrading.chart.*
import kotlin.math.abs

internal class FlowLineGesture {
    var frozen by mutableStateOf<FlowRange?>(null)
    var drag by mutableStateOf<LineDrag?>(null)
    var cancelled = false
    fun reset() { drag = null; frozen = null }
    fun cancelDrag(): Boolean {
        if (drag == null) return false
        cancelled = true
        reset()
        return true
    }
}

internal class FlowDragPreview(val lines: List<OrderLine>, val readout: String)

internal fun flowDragPreview(
    spec: Instrument, account: AccountSnapshot, quote: Quote?, selectedId: String?, draft: OrderRequest?,
    preview: OrderPreview?, unit: FloatingUnit, act: ChartOrderActions, drag: LineDrag,
): FlowDragPreview {
    val price = drag.price
    val moved = when (val line = drag.line) {
        is EditableLine.Draft -> line.request.copy(entryPrice = price)
        is EditableLine.DraftProtection -> line.request.withProtection(line.stop, price)
        else -> null
    }?.let(act.estimateDraft)
    val estimate = when (val line = drag.line) {
        is EditableLine.Draft, is EditableLine.DraftProtection -> moved?.second
        is EditableLine.Pending -> act.estimatePending(line.order.id, price)
        is EditableLine.PendingProtection -> line.order.request.withProtection(line.stop, price).let {
            act.estimatePendingProtection(line.order.id, it.stopLoss, it.takeProfit)
        }
        is EditableLine.Protection -> null
        is EditableLine.Standalone -> act.estimateStandalone(line.order, price)
    }
    val lines = flowTradeLines(spec, account, quote, selectedId, moved?.first ?: draft, moved?.second ?: preview, unit, act, drag)
    val quantity = moved?.first?.lotsHundredths?.takeIf { act.stopRequiredForSizing }
    return FlowDragPreview(lines, dragReadout(spec, drag, estimate, lines.firstOrNull { it.moving }, quantity, unit, moved?.first))
}

internal fun FlowTradeLayer.grab(point: Offset, scale: PriceScale, tolerance: Float, slop: Float): LineGrab? {
    if (actions == null || tags.buttonAt(point, slop)?.cell?.action != null) return null
    // A static entry tag must never redirect a drag to another order behind it.
    val tag = tags.lastOrNull { it.bounds.contains(point) }
    if (tag?.cells?.any { it.cell.kind == CellKind.RESULT && it.bounds.contains(point) } == true) return null
    if (tag != null && tag.line.edit == null && tags.buttonAt(point, slop)?.cell?.drag == null) return null
    return grabAt(point, tags, lines, scale, tolerance, slop)
}

/** Check the original snapshot, including order id, version and linked legs. A quote
 * may change an automatically sized draft without the user having edited the ticket. */
internal fun FlowTradeLayer.canMove(line: EditableLine, originalKey: Any?): Boolean {
    if (actions == null) return false
    fun same(now: EditableLine?): Boolean = when (line) {
        is EditableLine.Draft -> inputKey === originalKey && now is EditableLine.Draft
        is EditableLine.DraftProtection -> inputKey === originalKey && now is EditableLine.DraftProtection && line.stop == now.stop
        else -> line == now
    }
    return lines.any { same(it.edit) || it.cells.any { cell -> same(cell.drag) } }
}

internal fun FlowTradeLayer.drop(edit: LineDrag, originalKey: Any?) {
    val act = actions ?: return
    val line = edit.line
    if (line.price == edit.price || !canMove(line, originalKey)) return
    when (line) {
        is EditableLine.Draft -> act.onDraftEntry(edit.price)
        is EditableLine.DraftProtection -> act.onDraftProtection(line.stop, edit.price)
        is EditableLine.Pending -> act.onPendingEntry(line.order, edit.price)
        is EditableLine.PendingProtection -> line.order.request.withProtection(line.stop, edit.price).let {
            act.onPendingProtection(line.order, it.stopLoss, it.takeProfit)
        }
        is EditableLine.Protection -> act.onProtection(line.position, if (line.stop) edit.price else line.position.stopLoss,
            if (line.stop) line.position.takeProfit else edit.price)
        is EditableLine.Standalone -> act.onStandalone(line.order, edit.price)
    }
}

/** Drawing tools have first priority. Leave taps, long-press and horizontal motion to
 * the chart until vertical motion crosses the drag threshold. Never submit on cancel. */
@Composable
internal fun Modifier.flowLineInput(
    layer: FlowTradeLayer, bounds: Rect, range: FlowRange, tick: Long, contract: Any?,
): Modifier {
    val now by rememberUpdatedState(layer)
    val axis by rememberUpdatedState(range)
    val gesture = layer.gesture
    if (layer.actions == null || layer.lines.isEmpty()) return this
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { if (!focused) gesture.cancelDrag() }
    var hover by remember(gesture) { mutableStateOf(false) }
    // Keep the modifier in place across hover/enter changes to preserve pointer capture.
    val resizing = hover || gesture.drag != null
    val cursor = pointerHoverIcon(if (resizing) panelResizeCursor(false) else PointerIcon.Default,
        overrideDescendants = resizing)
    return cursor.pointerInput(gesture, bounds, tick, contract) {
        val mouseSlop = 2.dp.toPx()
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Exit) hover = false
                    val mouse = event.changes.firstOrNull()
                    if ((event.type == PointerEventType.Move || event.type == PointerEventType.Enter) && mouse?.type == PointerType.Mouse && !mouse.pressed) {
                        val scale = PriceScale(axis.low, axis.high, 0f, bounds.height)
                        hover = bounds.contains(mouse.position) && now.grab(mouse.position - bounds.topLeft,
                            scale, 8.dp.toPx(), 0f) != null
                    }
                    if (event.type != PointerEventType.Press || event.buttons.isSecondaryPressed) continue
                    val down = event.changes.singleOrNull()?.takeIf { it.pressed && !it.isConsumed && bounds.contains(it.position) } ?: continue
                    if (down.type == PointerType.Mouse && !event.buttons.isPrimaryPressed) continue
                    val touch = down.type != PointerType.Mouse
                    val original = axis
                    val scale = PriceScale(original.low, original.high, 0f, bounds.height)
                    val point = down.position - bounds.topLeft
                    val key = now.inputKey
                    val grab = now.grab(point, scale, if (touch) 20.dp.toPx() else 8.dp.toPx(), if (touch) 6.dp.toPx() else 0f) ?: continue
                    val offset = if (grab.onTag) point.y - scale.y(grab.line.price) else 0f
                    val threshold = if (touch) viewConfiguration.touchSlop else mouseSlop
                    gesture.cancelled = false
                    try {
                        while (!gesture.cancelled) {
                            val next = awaitPointerEvent(PointerEventPass.Initial)
                            if (gesture.cancelled) break
                            val change = next.changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed || next.buttons.isSecondaryPressed ||
                                next.type == PointerEventType.Scroll || !now.canMove(grab.line, key)) break
                            val delta = change.position - down.position
                            if (gesture.drag == null) {
                                if (!change.pressed || (touch && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis)) break
                                if (abs(delta.x) > threshold && abs(delta.x) > abs(delta.y)) break
                                if (abs(delta.y) < threshold) continue
                                gesture.frozen = original
                            }
                            val price = scale.price(change.position.y - bounds.top - offset, tick)
                            val edit = LineDrag(grab.line, scale, price)
                            gesture.drag = edit
                            val up = change.changedToUp()
                            change.consume()
                            if (!change.pressed) {
                                if (up && !gesture.cancelled && next.type == PointerEventType.Release && bounds.contains(change.position))
                                    now.drop(edit, key)
                                break
                            }
                        }
                    } finally { gesture.reset() }
                }
            }
        } finally { gesture.reset() }
    }
}
