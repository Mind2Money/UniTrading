package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.TicketUnit
import com.unitrading.app.UiLanguage
import com.unitrading.broker.*
import kotlin.math.abs
import kotlin.math.roundToLong

internal class TicketChartControl(val visible: Boolean, val available: Boolean, val display: (Boolean) -> Unit)

/** Positive movement lowers the price. A click, a drag through entry or a bad tick grid has no effect. */
internal fun draggedTicketStop(spec: Instrument, side: Side, entry: Long, initial: Long?, ticksDown: Long): Long? {
    val tick = spec.tickSize
    if (ticksDown == 0L || tick <= 0 || entry <= 0 || entry % tick != 0L) return null
    return try {
        val price = checkedAdd(initial ?: entry, checkedMultiply(-tick, ticksDown))
        if (price <= 0L || price % tick != 0L) return null
        val distance = if (side == Side.BUY) entry - price else price - entry
        val minimum = maxOf(1L, spec.minStopTicks)
        if (distance <= 0L) return null
        if (distance / tick >= minimum) price
        else checkedAdd(entry, checkedMultiply(if (side == Side.BUY) -tick else tick, minimum)).takeIf { it > 0 }
    } catch (_: IllegalArgumentException) { null }
}

/** The ticket and the chart edit the same draft. A gesture has no access to order placement. */
@Composable
internal fun TicketTradePreview(control: TicketChartControl, editor: TicketEditor, spec: Instrument, draft: OrderDraft,
    entry: Long?, priced: OrderRequest?, busy: Boolean, change: (OrderDraft) -> Unit) {
    val terms = editor.terms
    val c = TradingColors
    val ui = LocalDesktopUi.current
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, en: String) = if (english) en else zh
    val buy = draft.side == Side.BUY
    val start = (priced?.stopLoss ?: if (draft.stopLossEnabled && terms.sl == TicketUnit.PRICE)
        spec.parsePrice(draft.stopLoss) else null)?.takeIf { it > 0 }
    val ready = !busy && spec.executionSymbol != null && entry != null && entry > 0 &&
        spec.tickSize > 0 && entry % spec.tickSize == 0L
    // Freeze the origin, not the quote stream. A changing ticket cancels an in-flight gesture.
    val currentEntry by rememberUpdatedState(entry)
    val currentStop by rememberUpdatedState(start)
    val update by rememberUpdatedState(change)
    var moving by remember(editor, spec, draft, terms, ready) { mutableStateOf<Long?>(null) }
    var dragEntry by remember(editor, spec, draft, terms, ready) { mutableStateOf<Long?>(null) }
    val gesture = if (!ready) Modifier else Modifier.pointerHoverIcon(PointerIcon.Hand)
        .pointerInput(editor, spec, draft, terms, ready) {
            var origin = 0L
            var stop: Long? = null
            var distance = 0f
            detectVerticalDragGestures(
                onDragStart = {
                    origin = currentEntry ?: 0L
                    if (draft.kind == OrderKind.MARKET && terms.tp == TicketUnit.R) dragEntry = origin
                    stop = currentStop
                    distance = 0f
                },
                onVerticalDrag = { event, amount ->
                    event.consume()
                    distance += amount
                    moving = draggedTicketStop(spec, draft.side, origin, stop, (distance / 4.dp.toPx()).roundToLong())
                },
                onDragCancel = {
                    moving = null
                    dragEntry = null
                },
                onDragEnd = {
                    val price = moving
                    moving = null
                    dragEntry = null
                    val now = currentEntry
                    if (price != null && now != null && price != stop &&
                        (if (buy) now - price else price - now) / spec.tickSize >= maxOf(1L, spec.minStopTicks)) {
                        editor.terms = terms.copy(sl = TicketUnit.PRICE, stop = "")
                        update(draft.withProtectionPrice(true, spec.formatPrice(price)))
                    }
                },
            )
        }
    val shownEntry = dragEntry ?: entry
    val shown = moving ?: start
    val hint = if (buy) t("向下拖动设置止损", "Drag down to set stop") else t("向上拖动设置止损", "Drag up to set stop")
    val shape = RoundedCornerShape(10.dp)
    val cell = RoundedCornerShape(7.dp)
    val sideColor = if (buy) c.Profit else c.Loss
    val stopColor = if (!ready || shown == null) c.Muted else c.Loss
    val target = priced?.takeProfit?.takeIf { moving == null && dragEntry == null }?.let(spec::formatPrice)
        ?: if (terms.tp == TicketUnit.R && terms.target.isNotBlank()) "${terms.target}R" else "—"
    val description = when {
        !ready -> if (busy) t("处理中", "Busy") else t("等待有效入场价", "Waiting for entry")
        shown == null -> hint
        shownEntry == null -> "—"
        else -> (abs(shownEntry - shown) / spec.tickSize).toString() + t(" 跳 · 上下拖动", " ticks · Drag")
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 7.dp).testTag("ticket-trade-preview")
        .border(1.dp, c.Border, shape).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t("交易预览", "Trade preview"), Modifier.weight(1f), color = c.Ink,
                fontWeight = FontWeight.SemiBold, fontSize = (ui.bodySp + 1).sp)
            val tone = if (control.visible && control.available) c.Accent else c.Muted
            Row(Modifier.clip(cell).background(if (control.visible && control.available) c.Selection else c.Raised)
                .testTag("ticket-preview-visibility")
                .clickable(enabled = control.available && !busy, role = Role.Button) { control.display(!control.visible) }
                .padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(if (control.visible) AppIcons.Visibility else AppIcons.VisibilityOff, null, Modifier.size(16.dp), tint = tone)
                Text(when {
                    !control.available -> t("图表不可用", "Chart unavailable")
                    control.visible -> t("图表已显示", "On chart")
                    else -> t("显示到图表", "Show on chart")
                }, color = tone, fontSize = (ui.bodySp - 1).sp)
            }
        }
        // Keep both prices aligned and the drag surface stationary as quotes change.
        Row(Modifier.fillMaxWidth().heightIn(min = 26.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val label = if (buy) t("买入", "Buy") else t("卖出", "Sell")
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = sideColor, fontSize = ui.bodySp.sp)) { append("$label  ") }
                append(shownEntry?.let(spec::formatPrice) ?: "—")
            }, Modifier.weight(1f).testTag("ticket-preview-entry"), color = c.Ink, fontSize = ui.numberSp.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.padding(horizontal = 6.dp).width(1.dp).height(17.dp).background(c.Border))
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = c.Muted, fontSize = ui.bodySp.sp)) { append("TP  ") }
                append(target)
            }, Modifier.weight(1f).testTag("ticket-preview-tp"), color = if (target == "—") c.Muted else c.Profit,
                fontSize = ui.numberSp.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val dragging = moving != null
        val fill = if (ready && shown != null) c.Loss.copy(alpha = if (dragging) .11f else .055f) else c.Raised
        val edge = when {
            dragging -> c.Loss
            ready && shown != null -> c.Loss.copy(alpha = .22f)
            else -> c.Border
        }
        Row(Modifier.fillMaxWidth().heightIn(min = (ui.fieldDp + 4).dp).clip(cell).background(fill)
            .border(1.dp, edge, cell).testTag("ticket-preview-sl").semantics { contentDescription = description }
            .then(gesture).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(AppIcons.DragIndicator, null, Modifier.size(18.dp), tint = if (ready) c.Accent else c.Muted)
            Text("SL", color = if (ready) c.Loss else c.Muted, fontSize = ui.bodySp.sp, fontWeight = FontWeight.SemiBold)
            Text(shown?.let(spec::formatPrice) ?: "—", Modifier.testTag("ticket-preview-sl-price"),
                color = stopColor, fontSize = ui.numberSp.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(description, Modifier.weight(1f), color = if (dragging) c.Loss else c.Muted,
                fontSize = (ui.bodySp - 1).sp, maxLines = 2, textAlign = TextAlign.End, overflow = TextOverflow.Ellipsis)
            if (ready && shown == null) Icon(if (buy) AppIcons.ExpandMore else AppIcons.ExpandLess, null,
                Modifier.size(16.dp), tint = c.Accent)
        }
    }
}
