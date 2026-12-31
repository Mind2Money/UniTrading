package com.unitrading.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.*
import com.unitrading.chart.dateTime

private fun RowScope.cell(weight: Float) = Modifier.weight(weight).padding(horizontal = 4.dp)

@Composable
internal fun RecordHead(tab: TerminalSection, width: Float) {
    TerminalHead {
        HeadCell(reviewText("合约", "Contract"), cell(17f))
        HeadCell(reviewText("方向", "Side"), cell(9f))
        HeadCell(reviewText("数量", "Qty"), cell(8f))
        when (tab) {
            TerminalSection.ORDERS -> {
                HeadCell(reviewText("类型", "Type"), cell(12f))
                HeadCell(reviewText("委托价", "Price"), cell(12f))
                if (width >= 930f) HeadCell(reviewText("最新价", "Last"), cell(12f))
                HeadCell(reviewText("委托时间 UTC", "Placed UTC"), cell(20f))
                if (width >= 930f) HeadCell(reviewText("操作", "Actions"), Modifier.width(228.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)))
            }
            TerminalSection.EXECUTIONS -> {
                HeadCell(reviewText("成交价", "Fill price"), cell(14f))
                HeadCell(reviewText("委托号", "Order ID"), cell(20f))
                HeadCell(reviewText("成交时间 UTC", "Filled UTC"), cell(22f))
            }
            TerminalSection.CLOSED_TRADES -> {
                HeadCell(reviewText("开仓均价", "Entry"), cell(12f))
                HeadCell(reviewText("平仓均价", "Exit"), cell(12f))
                HeadCell(reviewText("平仓时间 UTC", "Closed UTC"), cell(22f))
                HeadCell(reviewText("已实现盈亏 USD", "Realized USD"), cell(20f))
            }
            TerminalSection.POSITIONS -> Unit
        }
    }
}

private fun Instrument?.priceLabel(price: Long?) = if (this != null && price != null) formatPrice(price) else "—"
private fun Instrument?.volumeLabel(lots: Long) = this?.formatQuantity(lots) ?: formatFixed(lots, 2)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TerminalOrder(order: PendingOrder, spec: Instrument?, brackets: List<PendingOrder>, quote: Quote?,
    caps: BrokerCapabilities, selected: Boolean, width: Float, compact: Boolean, busy: Boolean, actions: TerminalActions) {
    val r = order.request
    val wide = width >= 930f
    val colors = TradingColors
    val entry = order.role == OrderRole.ENTRY
    val enabled = spec != null && !busy
    val allowEdit = order.standaloneEditable || order.editable && when {
        entry -> caps.modifyPendingOrders
        order.isProtection -> caps.modifyProtection
        else -> false
    }
    val allowBracket = entry && caps.modifyPendingProtection && (r.stopLoss != null || r.takeProfit != null || caps.addProtection)
    val buttons: @Composable RowScope.() -> Unit = {
        TerminalButton(if (order.standaloneEditable) reviewText("单独改单", "Edit single") else reviewText("改单", "Edit"),
            "edit-order-${order.id}", enabled && allowEdit) { actions.edit(order) }
        if (allowBracket) TerminalButton(reviewText("止盈止损", "SL / TP"), "protect-order-${order.id}",
            enabled && order.editable && order.protectionEditable) { actions.bracket(order) }
        TerminalButton(reviewText("撤单", "Cancel"), "cancel-order-${order.id}", enabled, danger = true) { actions.cancel(order) }
    }
    val type = LocalLanguage.current.render(if (entry) r.kind.label() else order.role.label())
    TerminalLine(selected, compact, Modifier.testTag("pending-order-${order.id}"),
        if (spec == null) null else ({ actions.navigate(r.symbol, null) })) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ContractCell(r.symbol, spec, cell(17f),
                compact, caption = if (compact) null else ({ TerminalValue("#${shortId(order.id)}", color = colors.Muted, size = 11) }))
            DirectionPill(r.side, false, cell(9f))
            TerminalValue(spec.volumeLabel(r.lotsHundredths), cell(8f))
            Box(cell(12f).testTag("order-role-${order.id}"), contentAlignment = Alignment.Center) {
                TerminalValue(type, color = if (entry) colors.Ink else colors.Caution)
            }
            TerminalValue(spec.priceLabel(r.entryPrice), cell(12f))
            if (wide) {
                val last = when {
                    spec == null || quote == null -> "—"
                    quote.lastTrade != null -> spec.priceLabel(quote.lastTrade)
                    r.side == Side.BUY -> spec.formatPrice(quote.ask) + " A"
                    else -> spec.formatPrice(quote.bid) + " B"
                }
                TerminalValue(last, cell(12f))
            }
            if (width >= 680f) TerminalValue(dateTime(order.createdAtMs, true), cell(20f), colors.Muted, 12)
            if (wide) Row(Modifier.width(228.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically, content = buttons)
        }
        if (width < 680f) TerminalValue(dateTime(order.createdAtMs, true) + " UTC", color = colors.Muted, size = 12)
        if (!wide) Row(Modifier.padding(top = 4.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = buttons)
        if (spec != null) {
            val levels = protectionDisplay(spec, r.side, r.entryPrice)
            if (entry && brackets.isEmpty() && (r.stopLoss != null || r.takeProfit != null))
                TerminalValue("SL  ${levels.price(r.stopLoss)}    TP  ${levels.price(r.takeProfit)}", color = colors.Muted, size = 12)
            if (brackets.isNotEmpty()) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                brackets.forEach { bracket ->
                    val pnl = r.entryPrice?.let { value -> bracket.request.entryPrice?.let { exit ->
                        estimatedExitPnl(spec, r.side, bracket.request.lotsHundredths, value, exit)
                    } }
                    ProtectionChip(bracket, spec, levels, pnl, !spec.estimatesIncludeFees, busy, actions.cancel, actions.edit)
                }
            }
            if (order.filledLotsHundredths > 0) TerminalValue((if (order.filledLotsHundredths < r.lotsHundredths)
                reviewText("部分成交 ", "Partially filled ") else reviewText("已成交 ", "Filled ")) +
                spec.formatQuantity(order.filledLotsHundredths) + " " + LocalLanguage.current.render(spec.quantityUnit), color = colors.Caution)
        } else TerminalNote(reviewText("缺少合约规格，交易操作不可用。", "Missing contract specifications. Actions unavailable."))
        (listOfNotNull(order.note) + brackets.mapNotNull { it.note }).distinct().forEach { TerminalNote(LocalLanguage.current.render(it)) }
    }
}

@Composable
internal fun TerminalExecution(fill: Execution, spec: Instrument?, selected: Boolean, width: Float, compact: Boolean, actions: TerminalActions) {
    TerminalLine(selected, compact, Modifier.testTag("terminal-execution-${fill.id}"),
        if (spec == null) null else ({ actions.navigate(fill.symbol, fill) })) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ContractCell(fill.symbol, spec, cell(17f), compact)
            DirectionPill(fill.side, false, cell(9f))
            TerminalValue(spec.volumeLabel(fill.lotsHundredths), cell(8f))
            TerminalValue(spec.priceLabel(fill.price), cell(14f))
            if (width >= 680f) {
                TerminalValue(fill.orderId.ifBlank { "—" }, cell(20f), TradingColors.Muted, 12)
                TerminalValue(dateTime(fill.timeMs, true), cell(22f), TradingColors.Muted, 12)
            }
        }
        if (width < 680f) TerminalValue("${dateTime(fill.timeMs, true)} UTC  ·  #${fill.orderId}", color = TradingColors.Muted, size = 12)
    }
}

@Composable
internal fun TerminalClosed(t: ClosedTrade, spec: Instrument?, selected: Boolean, view: TerminalView,
    width: Float, compact: Boolean, actions: TerminalActions) {
    val expanded = view.expanded == t.id
    val colors = TradingColors
    val amount = t.netPnlMicros?.let { money(it, true) + " USD" }
        ?: t.grossPnlMicros?.let { reviewText("毛 ", "Gross ") + money(it, true) + " USD" } ?: "—"
    TerminalLine(selected, compact, Modifier.testTag("paired-trade-${t.id}"), { view.toggle(t.id) }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ContractCell(t.symbol, spec, cell(17f), compact, expanded, "terminal-expand-trade-${t.id}", { view.toggle(t.id) })
            DirectionPill(t.side.takeIf { t.directionKnown }, true, cell(9f))
            TerminalValue(spec.volumeLabel(t.lotsHundredths), cell(8f))
            if (width >= 680f) {
                TerminalValue(spec.priceLabel(t.entryPrice), cell(12f))
                TerminalValue(spec.priceLabel(t.exitPrice), cell(12f))
                TerminalValue(dateTime(t.closedAtMs, true), cell(22f), colors.Muted, 12)
            }
            TerminalValue(amount, cell(20f), colors.pnl(t.netPnlMicros ?: t.grossPnlMicros), bold = true)
        }
        if (width < 680f) TerminalValue("${spec.priceLabel(t.entryPrice)} / ${spec.priceLabel(t.exitPrice)}    ${dateTime(t.closedAtMs, true)} UTC",
            color = colors.Muted, size = 12)
        if (t.netPnlMicros == null) TerminalNote(reviewText("费用未知，净盈亏待确认", "Fees unknown. Net P&L unconfirmed."))
        if (!t.directionKnown) TerminalNote(reviewText("同时间买卖配对，开平顺序未知", "Simultaneous fills, direction unknown."))
    }
    if (expanded) Column(Modifier.fillMaxWidth().testTag("paired-trade-details-${t.id}")
        .padding(horizontal = 16.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(LocalLanguage.current.render(t.reason), color = colors.Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
        if (spec != null) {
            val opposite = if (t.side == Side.BUY) Side.SELL else Side.BUY
            PairedTradeLeg(if (t.directionKnown) "入场 · ${t.side.label()}" else t.side.label(), spec, t.lotsHundredths, t.entryPrice, t.openedAtMs, centered = true)
            PairedTradeLeg(if (t.directionKnown) "出场 · ${opposite.label()}" else opposite.label(), spec, t.lotsHundredths, t.exitPrice, t.closedAtMs, centered = true)
            actions.review?.let { review ->
                TerminalButton(reviewText("发布复盘", "Share review"), "review-trade-${t.id}", true) { review(t,spec) }
            }
            TerminalButton(reviewText("定位图表", "Locate on chart"), "locate-trade-${t.id}", true) { actions.locate(t) }
        } else TerminalNote(reviewText("合约规格暂不可用", "Contract specifications unavailable"))
    }
    if (expanded) DividerLine()
}
