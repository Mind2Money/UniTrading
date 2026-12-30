package com.unitrading.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*

/**
 * New stop loss / take profit prices for a pending entry, each with its estimated result from the entry price. Nothing
 * reaches the broker before [onConfirm]; [current] is the order as the account shows it now.
 */
@Composable
internal fun PendingProtectionDialog(
    edit: PendingProtectionEdit,
    spec: Instrument,
    current: PendingOrder?,
    capabilities: BrokerCapabilities,
    estimate: (stopLoss: Long?, takeProfit: Long?) -> OrderPreview,
    busy: Boolean,
    onEdit: (PendingProtectionEdit) -> Unit,
    onConfirm: (stopLoss: Long?, takeProfit: Long?) -> Unit,
    onDismiss: () -> Unit,
    skipConfirmation: Boolean = false,
) {
    val colors = TradingColors
    val request = edit.order.request
    val sl = if (edit.stopLoss.isBlank()) null else spec.parsePrice(edit.stopLoss)
    val tp = if (edit.takeProfit.isBlank()) null else spec.parsePrice(edit.takeProfit)
    val desktop = desktopReview
    var removeSL by remember(edit.order) { mutableStateOf(false) }
    var removeTP by remember(edit.order) { mutableStateOf(false) }
    val explicit = !desktop || ((request.stopLoss == null || edit.stopLoss.isNotBlank() || removeSL && capabilities.removeProtection) &&
        (request.takeProfit == null || edit.takeProfit.isNotBlank() || removeTP && capabilities.removeProtection))
    val validInput = explicit && (edit.stopLoss.isBlank() || sl != null && sl > 0 && sl % spec.tickSize == 0L) &&
        (edit.takeProfit.isBlank() || tp != null && tp > 0 && tp % spec.tickSize == 0L)
    // Brackets the broker keeps as separate orders do not bump the entry's version, so the prices are compared too.
    val validVersion = current != null && current.version == edit.order.version && current.request == request
    val capabilityError = pendingProtectionEditError(capabilities, current ?: edit.order, sl, tp)
    val preview = if (validInput) estimate(sl, tp) else null
    // The broker's estimate when it has one; the same arithmetic otherwise, so a rejected price still shows its result.
    fun result(price: Long?, pnl: Long?): String = price?.let { exit ->
        (pnl ?: request.entryPrice?.let { estimatedExitPnl(spec, request.side, request.lotsHundredths, it, exit) })?.let { "${money(it, true)} USD" } ?: "—"
    } ?: "未设置"
    TradingFormDialog(
        modifier = Modifier.testTag("pending-protection-dialog"),
        onDismissRequest = onDismiss,
        title = { Text("修改挂单止损 / 止盈") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("${request.symbol} · ${request.side.label()}${request.kind.label()} · ${spec.formatQuantity(request.lotsHundredths)} ${spec.quantityUnit} · " +
                "入场 ${request.entryPrice?.let(spec::formatPrice) ?: "—"}", style = MaterialTheme.typography.bodySmall)
            if (desktop) {
                @Composable fun priceRow(label: String, original: Long?, value: String, price: Long?,
                    removing: Boolean, tag: String, change: (String, Boolean) -> Unit) {
                    val invalid = value.isNotBlank() && (price == null || price <= 0 || price % spec.tickSize != 0L)
                    val incomplete = original != null && value.isBlank() && !removing
                    val status = when {
                        invalid || incomplete -> reviewText("请补填", "Check price")
                        removing -> reviewText("移除", "Remove")
                        price == original -> reviewText("保持", "Keep")
                        else -> reviewText("修改", "Change")
                    }
                    val delta = if (price != null && original != null && !invalid && price != original)
                        (price - original) / spec.tickSize else null
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            Text(reviewText("原价  ", "Current  ") + (original?.let(spec::formatPrice) ?: "—"),
                                style = MaterialTheme.typography.bodyMedium, color = colors.Muted)
                        }
                        if (delta != null) Text((if (delta > 0) "+" else "") + delta + " ticks", color = colors.Accent)
                        ReviewLabel(status, when {
                            invalid || incomplete || removing -> colors.Loss
                            price == original -> colors.Muted
                            else -> colors.Accent
                        })
                    }
                    if (!removing) PriceInput(label, value, { change(it, false) }, tag)
                    if (original != null && capabilities.removeProtection) {
                        TextButton({ change(if (removing) spec.formatPrice(original) else "", !removing) },
                            Modifier.testTag("$tag-remove"), enabled = !busy) {
                            Text(if (removing) reviewText("恢复原价", "Restore price")
                                else reviewText("移除 $label", "Remove $label"), color = if (removing) colors.Accent else colors.Loss)
                        }
                    }
                    if (invalid) ReviewNote(reviewText("最小变动单位 ", "Tick size ") + spec.formatPrice(spec.tickSize), colors.Loss)
                }
                priceRow(reviewText("止损 SL", "Stop loss"), request.stopLoss, edit.stopLoss, sl, removeSL, "pending-protect-sl") { v,r ->
                    removeSL = r
                    onEdit(edit.copy(stopLoss = v))
                }
                androidx.compose.material3.HorizontalDivider(color = colors.Border)
                priceRow(reviewText("止盈 TP", "Take profit"), request.takeProfit, edit.takeProfit, tp, removeTP, "pending-protect-tp") { v,r ->
                    removeTP = r
                    onEdit(edit.copy(takeProfit = v))
                }
            } else {
                Text("原 SL ${request.stopLoss?.let(spec::formatPrice) ?: "—"} / TP ${request.takeProfit?.let(spec::formatPrice) ?: "—"}", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                PriceInput(if (capabilities.removeProtection) "新止损 SL（留空移除）" else "新止损 SL（保留原价或修改）", edit.stopLoss, { onEdit(edit.copy(stopLoss = it)) }, "pending-protect-sl")
                PriceInput(if (capabilities.removeProtection) "新止盈 TP（留空移除）" else "新止盈 TP（保留原价或修改）", edit.takeProfit, { onEdit(edit.copy(takeProfit = it)) }, "pending-protect-tp")
            }
            if (!capabilities.atomicProtectionEdit) Text("每次只能修改一条保护线。请等服务器确认后再修改另一条。", style = MaterialTheme.typography.bodySmall)
            capabilityError?.let { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
            protectionDisplay(spec, request.side, request.entryPrice).Estimates(sl, tp,
                result(sl, preview?.stopLossPnlMicros), result(tp, preview?.takeProfitPnlMicros))
            Text("盈亏按挂单入场价估算，新的止损/止盈在入场成交后生效。确认后由交易商校验并更新。", color = colors.Muted, style = MaterialTheme.typography.bodySmall)
            if (!validVersion) Text("挂单已成交、已撤销或止损/止盈已更新，请取消后重新选择。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
            if (!explicit) ReviewNote(reviewText("请补填价格或明确选择移除。", "Enter a price or choose Remove."), colors.Loss)
            else if (!validInput) Text("价格须大于零，并符合该品种的最小变动单位。", color = colors.Loss, style = MaterialTheme.typography.bodySmall)
            preview?.errors?.forEach { Text(it, color = colors.Loss, style = MaterialTheme.typography.bodySmall) }
        } },
        confirmButton = { Button({ onConfirm(sl, tp) }, Modifier.testTag("confirm-pending-protection").reviewConfirmation(removeSL || removeTP).dialogButtonSize(), shape = dialogButtonShape,
            enabled = validInput && validVersion && capabilityError == null && preview?.valid == true && !busy, colors = brandButtonColors()) { Text(when {
                desktop && removeSL && removeTP -> reviewText("移除止损和止盈", "Remove stop and target")
                desktop && removeSL && tp == request.takeProfit -> reviewText("确认移除止损", "Remove stop")
                desktop && removeTP && sl == request.stopLoss -> reviewText("确认移除止盈", "Remove target")
                desktop && removeSL -> reviewText("移除止损并修改止盈", "Remove stop and change target")
                desktop && removeTP -> reviewText("移除止盈并修改止损", "Remove target and change stop")
                desktop && sl != request.stopLoss && tp == request.takeProfit -> reviewText("确认修改止损", "Change stop")
                desktop && tp != request.takeProfit && sl == request.stopLoss -> reviewText("确认修改止盈", "Change target")
                skipConfirmation -> "应用修改"
                else -> "确认修改"
            }) } },
        dismissButton = { DialogCancelButton(onDismiss, enabled = !busy) { Text("取消") } },
    )
}
