package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*

internal fun reviewedDemoSize(spec: Instrument, held: Long, text: String): Long? {
    val lots = spec.parseQuantity(text) ?: return null
    fun valid(size: Long) = size > 0 && size in spec.minLotsHundredths..spec.maxLotsHundredths &&
        spec.lotStepHundredths > 0 && size % spec.lotStepHundredths == 0L
    return lots.takeIf { valid(lots) && lots <= held && (lots == held || valid(held - lots)) }
}

@Composable
internal fun DemoCloseReview(p: Position, spec: Instrument, quote: Quote?, account: String, busy: Boolean,
    onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    var text by remember(account, p) { mutableStateOf(spec.formatQuantity(p.lotsHundredths)) }
    val qty = reviewedDemoSize(spec, p.lotsHundredths, text)
    val exit = quote?.let { if (p.side == Side.BUY) it.bid else it.ask }
    val estimate = if (exit != null && qty != null) estimatedExitPnl(spec, p, qty, exit) else null
    val unit = LocalLanguage.current.render(spec.quantityUnit)
    val colors = TradingColors
    DesktopPanelTheme {
        TradingFormDialog(onDismissRequest = { if (!busy) onDismiss() }, modifier = Modifier.testTag("demo-close-dialog"),
            title = { Text(reviewText("确认模拟平仓", "Confirm demo close")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("$account   ·   ${p.symbol}   #${shortId(p.id)}")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DirectionPill(p.side, true)
                        Text("${spec.formatQuantity(p.lotsHundredths)} $unit   @   ${spec.formatPrice(p.entryPrice)}")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(text, { text = it.take(22) }, Modifier.weight(1f).testTag("demo-close-size"),
                            label = { Text(reviewText("平仓数量", "Close size")) }, singleLine = true, isError = qty == null, enabled = !busy)
                        val half = (p.lotsHundredths / 2 / spec.lotStepHundredths) * spec.lotStepHundredths
                        val size = spec.formatQuantity(half)
                        TerminalButton("½", "demo-close-half", !busy && reviewedDemoSize(spec, p.lotsHundredths, size) != null) { text = size }
                        TerminalButton(reviewText("全部", "All"), "demo-close-full", !busy) { text = spec.formatQuantity(p.lotsHundredths) }
                    }
                    if (qty == null) TerminalNote(reviewText("请检查平仓数量、剩余数量和最小步长。", "Check the quantity, remainder and step size."))
                    else {
                        val left = p.lotsHundredths - qty
                        Text(reviewText("剩余持仓  ", "Remaining  ") + spec.formatQuantity(left) + " $unit")
                        if (left > 0L) Text(reviewText("剩余持仓保留原止盈止损价位。", "Existing stops and targets stay with the remainder."),
                            style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                    }
                    Text(reviewText("预计净盈亏  ", "Estimated net P&L  ") + (estimate?.let { money(it, true) } ?: "—") + " USD",
                        color = colors.pnl(estimate))
                    Text(reviewText("按提交时可成交报价模拟执行。", "Fills at the executable demo quote when submitted."),
                        style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                }
            },
            confirmButton = {
                Button(onClick = { if (qty != null) onConfirm(qty) }, enabled = !busy && qty != null && exit != null,
                    modifier = Modifier.testTag("confirm-action").reviewConfirmation().dialogButtonSize(), shape = dialogButtonShape,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text(reviewText("确认平仓", "Close position"))
                }
            },
            dismissButton = { DialogCancelButton(onDismiss, enabled = !busy) { Text(reviewText("取消", "Cancel")) } })
    }
}
