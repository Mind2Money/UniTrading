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

@Composable
internal fun DemoCloseReview(p: Position, spec: Instrument, quote: Quote?, account: String, busy: Boolean,
    onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val qty = p.lotsHundredths
    val exit = quote?.let { if (p.side == Side.BUY) it.bid else it.ask }
    val estimate = if (exit != null && qty > 0L) estimatedExitPnl(spec, p, qty, exit) else null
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
                    Text(reviewText("预计净盈亏  ", "Estimated net P&L  ") + (estimate?.let { money(it, true) } ?: "—") + " USD",
                        color = colors.pnl(estimate))
                    Text(reviewText("按提交时可成交报价模拟执行。", "Fills at the executable demo quote when submitted."),
                        style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                }
            },
            confirmButton = {
                Button(onClick = { if (!busy && qty > 0L && exit != null) onConfirm() }, enabled = !busy && qty > 0L && exit != null,
                    modifier = Modifier.testTag("confirm-action").reviewConfirmation().dialogButtonSize(), shape = dialogButtonShape,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text(reviewText("确认平仓", "Close position"))
                }
            },
            dismissButton = { DialogCancelButton(onDismiss, enabled = !busy) { Text(reviewText("取消", "Cancel")) } })
    }
}
