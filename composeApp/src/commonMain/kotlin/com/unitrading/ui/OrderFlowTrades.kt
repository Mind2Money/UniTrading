package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import com.unitrading.app.FloatingUnit
import com.unitrading.broker.*
import com.unitrading.chart.*
import kotlin.math.roundToInt

/** A projection of the current account, never a second book or an order event cache. */
internal fun flowTradeLines(
    spec: Instrument, account: AccountSnapshot, quote: Quote?, selectedId: String?,
    draft: OrderRequest?, preview: OrderPreview?, unit: FloatingUnit,
    actions: ChartOrderActions? = null, drag: LineDrag? = null, allowProtection: Boolean = true,
): List<OrderLine> {
    val contract = spec.executionSymbol ?: return emptyList()
    val positions = account.positions.filter { it.symbol == contract }
    val orders = account.orders.filter { it.request.symbol == contract }
    val selected = positions.firstOrNull { it.id == selectedId } ?: positions.firstOrNull()
    val request = draft?.takeIf { it.symbol == contract }
    val entry = request?.let { it.entryPrice ?: preview?.entryPrice ?: quote?.let { q -> if (it.side == Side.BUY) q.ask else q.bid } }
    // Use the normal chart's P&L, quantities, linked exits and order de-duplication.
    val options = OrderLineOptions(true, true, actions?.editPending == true, actions?.editPendingProtection == true,
        actions?.addProtection == true, actions?.removeProtection == true, actions?.addPositionProtection == true,
        actions?.draftStopManaged != false, actions?.draftTargetManaged != false,
        directDraftSubmit = actions?.directDraftSubmit == true, inlineDraftQuantity = actions?.inlineDraftQuantity == true)
    return orderLines(spec, positions, selected, orders, request, preview.takeIf { request != null }, entry, drag,
        options, quote, actions?.positionPnlOverride, actions?.positionExitPnlOverride, unit,
        actions?.positionGrossAtExit).map { line ->
        if (actions == null || !allowProtection && line.edit is EditableLine.Protection) line.copy(edit = null) else line
    }
}

internal class FlowTradeLayer(
    val lines: List<OrderLine> = emptyList(), val actions: ChartOrderActions? = null, val inputKey: Any? = null,
    val gesture: FlowLineGesture = FlowLineGesture(), val preview: ((LineDrag) -> FlowDragPreview)? = null,
) {
    val onAction get() = actions?.onLineAction
    // One estimate for the bands, price axis, handles and labels during a drag.
    val estimate by derivedStateOf { if (actions != null) gesture.drag?.let { preview?.invoke(it) } else null }
    val displayed get() = estimate?.lines ?: lines
    // Observed by the bubble summary, which must not cover an actionable price tag.
    var tags by mutableStateOf<List<PlacedTag>>(emptyList())
    val low = lines.minOfOrNull { it.price } ?: Long.MAX_VALUE
    val high = lines.maxOfOrNull { it.price } ?: Long.MIN_VALUE
}
internal val LocalFlowTrades = compositionLocalOf { FlowTradeLayer() }
internal val FlowTradeHandles = SemanticsPropertyKey<Map<String, Offset>>("FlowTradeHandles")

private fun EditableLine.handleKey(): String = when (this) {
    is EditableLine.Protection -> "position-${position.id}-" + if (stop) "sl" else "tp"
    is EditableLine.Pending -> "pending-${order.id}"
    is EditableLine.PendingProtection -> "pending-${order.id}-" + if (stop) "sl" else "tp"
    is EditableLine.Standalone -> "standalone-${order.id}"
    is EditableLine.Draft -> "draft"
    is EditableLine.DraftProtection -> if (stop) "draft-sl" else "draft-tp"
}

private fun LineAction.buttonKey() = when (this) {
    LineAction.SubmitDraft -> "flow-submit-draft"
    LineAction.EditDraftQuantity -> "flow-edit-quantity"
    is LineAction.ClosePosition -> "flow-close-position-${position.id}"
    is LineAction.CancelOrder -> "flow-cancel-order-${order.id}"
    is LineAction.RemoveProtection -> "flow-remove-position-${position.id}-$stop"
    is LineAction.RemovePendingProtection -> "flow-remove-pending-${order.id}-$stop"
    is LineAction.RemoveDraftProtection -> "flow-remove-draft-$stop"
    else -> "flow-line-$this"
}

@Composable
internal fun FlowTradeOverlay(spec: Instrument, range: FlowRange, modifier: Modifier) {
    val layer = LocalFlowTrades.current
    val result = layer.estimate
    val lines = layer.displayed
    if (lines.isEmpty()) return
    val palette = TradingColors
    val language = LocalLanguage.current
    val text = rememberTextMeasurer(cacheSize = 64)
    val label = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum", color = palette.Muted)
    val close = rememberVectorPainter(AppIcons.Close)
    val density = LocalDensity.current
    val tablet = LocalTabletWorkspace.current
    BoxWithConstraints(modifier.clipToBounds().testTag("flow-trades").semantics {
        contentDescription = lines.joinToString(" · ") { line ->
            listOf(spec.executionSymbol, if (line.preview) "预览" else if (line.dashed) "委托" else "持仓",
                spec.formatPrice(line.price), line.cells.joinToString(" ") { it.text }).joinToString(" ")
        }
    }) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        if (width < 60f || height < 16f) return@BoxWithConstraints
        val scale = PriceScale(range.low, range.high, 0f, height)
        val drawText = { value: String -> text.measure(language.render(value), label) }
        val metrics = with(density) {
            orderTagMetrics(tablet, drawText("0").size.height)
        }
        val plot = with(density) { Rect(3.dp.toPx(), 0f, width - 8.dp.toPx(), height) }
        val display = if (layer.onAction != null) lines else lines.map { line ->
            line.copy(cells = line.cells.filterNot { it.kind == CellKind.CLOSE })
        }
        val tags = layoutOrderTags(display, scale, plot, emptyList(), metrics) { drawText(it).size.width.toFloat() }
        SideEffect { layer.tags = tags }
        Canvas(Modifier.fillMaxSize().testTag("flow-line-handles").semantics {
            this[FlowTradeHandles] = buildMap {
                for (tag in tags) {
                    val handle = tag.cells.firstOrNull { it.cell.action == null && it.cell.drag == null && it.cell.kind != CellKind.RESULT }
                    if (handle != null) tag.line.edit?.let { put(it.handleKey(), handle.bounds.center) }
                    for (cell in tag.cells) cell.cell.drag?.let { put(it.handleKey(), cell.bounds.center) }
                }
            }
        }) {
            for (line in lines) {
                val y = scale.y(line.price)
                if (y !in 0f..height) continue
                drawTradingRule(line, palette.lineColor(line.tone), 0f, width, y)
            }
            val style = OrderTagStyle(palette, 3.dp.toPx(), 13.dp.toPx(), close, drawText)
            tags.forEach { drawOrderTag(it, style, width, null) }
        }
        if (result != null) {
            FlowText(result.readout, Modifier.align(Alignment.TopStart).testTag("flow-drag-readout")
                .background(palette.Surface.copy(alpha = .94f)).padding(horizontal = 6.dp, vertical = 3.dp),
                color = palette.Ink, size = 12, strong = true)
        }
        val unit = LocalFloatingUnit.current
        val toggle = LocalToggleFloatingUnit.current
        for ((index, tag) in tags.withIndex()) for (placed in tag.cells) {
            val isResult = placed.cell.kind == CellKind.RESULT && toggle != null
            val action = placed.cell.action
            if (!isResult && (action == null || layer.onAction == null)) continue
            val bounds = placed.bounds
            val hint = language.render(if (isResult) {
                if (unit == FloatingUnit.MONEY) "切换为 Ticks" else "切换为金额"
            } else placed.cell.hint)
            val id = action?.buttonKey() ?: "flow-result-$index"
            key(layer.gesture, spec.symbol, id) {
                var quantityMenu by remember { mutableStateOf(false) }
                Box(Modifier.offset { IntOffset(bounds.left.roundToInt(), bounds.top.roundToInt()) }
                    .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
                    .testTag(id).semantics { contentDescription = hint }.clickable(role = Role.Button) {
                        when {
                            isResult -> toggle?.invoke()
                            action == LineAction.EditDraftQuantity -> quantityMenu = true
                            action != null -> layer.onAction?.invoke(action)
                        }
                    })
                if (action == LineAction.EditDraftQuantity && layer.actions != null)
                    ChartDraftQuantityMenu(bounds, spec, layer.actions, layer.gesture, quantityMenu) { quantityMenu = false }
            }
        }
    }
}

internal data class FlowAxisTag(val price: Long, val center: Float, val tone: LineTone?)

// The live price owns the extra title/countdown rows, even when a draft is just one tick away.
internal fun flowAxisTags(
    lines: List<OrderLine>, scale: PriceScale, height: Float, row: Float, gap: Float,
    guide: ChartPriceDisplay? = null, countdown: Boolean = false,
): List<FlowAxisTag> {
    if (lines.isEmpty() && guide == null) return emptyList()
    val candle = guide?.takeIf { it.ask == null && scale.y(it.price) in 0f..height }?.price
    val extra = if (candle == null) 0f else if (countdown) 2 * row else row
    val capacity = (1 + ((height - row - extra) / (row + gap)).toInt()).coerceAtLeast(1)
    val tags = buildList {
        fun addGuide(price: Long) {
            val y = scale.y(price)
            if (y in 0f..height) add(FlowAxisTag(price, y, null))
        }
        if (guide != null) {
            addGuide(guide.price)
            guide.distinctAsk?.let(::addGuide)
        }
        for (line in lines.sortedByDescending { it.preview }) {
            val y = scale.y(line.price)
            if (y in 0f..height) add(FlowAxisTag(line.price, y, line.tone))
        }
    }.distinctBy { it.price }.take(capacity).sortedBy { it.center }
    if (tags.isEmpty()) return tags
    val ys = spreadLabelCenters(tags.map { it.center }, row / 2, height - row / 2, row + gap,
        tags.map { if (it.price == candle) row else 0f },
        tags.map { if (it.price == candle && countdown) row else 0f })
    return tags.mapIndexed { i, tag -> tag.copy(center = ys[i]) }
}

internal fun DrawScope.drawOrderAxisLabels(
    tags: List<FlowAxisTag>, scale: PriceScale, spec: Instrument, palette: TradingPalette,
    meter: TextMeasurer, start: Float, width: Float, row: Float, left: Boolean = false,
) {
    val pad = 3.dp.toPx()
    for (tag in tags) {
        val fill = palette.lineColor(tag.tone ?: continue)
        val from = if (left) start + width + 4.dp.toPx() else start - 4.dp.toPx()
        drawTradingBadge(fill, palette.Muted, start, width, tag.center, row, from, scale.y(tag.price), left)
        val label = spec.formatPrice(tag.price)
        val style = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum")
        val value = meter.measure(label, style)
        val fit = minOf(1f, (width - 2 * pad) / value.size.width.coerceAtLeast(1),
            (row - 1f) / value.size.height.coerceAtLeast(1)).coerceAtLeast(.01f)
        val layout = if (fit == 1f) value else meter.measure(label, style.copy(fontSize = (11 * fit).sp))
        drawText(layout, contentOn(fill), Offset(start + pad, tag.center - layout.size.height / 2f))
    }
}
