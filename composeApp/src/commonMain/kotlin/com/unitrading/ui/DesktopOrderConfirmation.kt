package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.UiLanguage
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderKind
import com.unitrading.broker.OrderPreview
import com.unitrading.broker.OrderRequest
import com.unitrading.broker.Side
import com.unitrading.broker.money

/** Explain what will be rechecked without changing the order or weakening the broker's checks. */
internal fun placeConfirmationDisclosure(order: OrderRequest, bracketsApply: Boolean, bracketsEnabled: Boolean, sizeByRisk: Boolean): String = when {
    order.fromPositionDrawing -> "绘图手数按合约步长向下取整。提交时会重新校验报价、账户状态和订单风控。"
    sizeByRisk && bracketsApply && order.kind == OrderKind.MARKET -> "提交时按最新报价复核风险，必要时减少手数。"
    bracketsApply && order.kind == OrderKind.MARKET -> "提交时按最新报价重算自动止损止盈，实际成交价可能与预估不同。"
    bracketsEnabled && !bracketsApply -> (if (sizeByRisk) "减仓单按输入的数量提交，不按风险计算手数。" else "减仓单不附加子账户止损止盈。") +
        "提交时会按最新报价和账户状态重新校验。"
    else -> "提交时会按最新报价和账户状态重新校验，实际成交价可能与预估不同。"
}

@Composable
internal fun DesktopOrderConfirmation(
    title: String, loginName: String, accountName: String, environment: String,
    instrument: Instrument, order: OrderRequest, preview: OrderPreview?, disclosure: String,
    keyboard: Boolean, busy: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit,
    phone: Boolean = false, reduction: Boolean = false, special: Boolean = false,
) {
    OrderReviewCard(phone, instrument, order.side, order.kind, order.lotsHundredths, order.entryPrice,
        preview?.entryPrice, order.stopLoss, order.takeProfit, accountName, loginName, environment, order.sourceSymbol,
        keyboard, busy, onCancel, onConfirm, preview, disclosure, reduction, if (special) title else null, contract = order.symbol)
}

/** Only presentation is shared. The caller owns the validation and execution path. */
@Composable
internal fun OrderReviewCard(
    phone: Boolean, spec: Instrument, side: Side, kind: OrderKind, quantity: Long, price: Long?,
    estimate: Long?, stop: Long?, target: Long?, account: String, login: String, environment: String,
    source: String?, keyboard: Boolean, busy: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit,
    preview: OrderPreview? = null, disclosure: String = "", reduction: Boolean = false,
    warning: String? = null, replay: Boolean = false, contract: String = spec.symbol,
) {
    val colors = TradingColors
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, english: String) = if (en) english else zh
    val focus = remember { FocusRequester() }
    val action = actionFill(if (side == Side.BUY) colors.Up else colors.Down)
    val lots = spec.formatQuantity(quantity) + " " + spec.quantityUnit
    val base = price ?: estimate
    val buy = side == Side.BUY
    val sideName = if (buy) t("买入", "Buy") else t("卖出", "Sell")
    var details by remember { mutableStateOf(false) }
    val buttonShape = RoundedCornerShape(9.dp)
    val type = MaterialTheme.typography
    Dialog({ if (!busy) onCancel() }, DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            contentAlignment = if (phone) Alignment.BottomCenter else Alignment.Center) {
            val narrow = maxWidth < 380.dp
            val short = maxHeight < 420.dp
            val pad = if (narrow) 12.dp else 20.dp
            Surface(Modifier.widthIn(max = 464.dp).fillMaxWidth(if (phone) 1f else .96f)
                .heightIn(max = minOf(720.dp, maxHeight * if (phone) .97f else .95f))
                .testTag(if (replay) "replay-order-confirmation" else if (phone) "mobile-order-confirmation" else "desktop-order-confirmation"),
                shape = if (phone) RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp) else RoundedCornerShape(16.dp),
                color = colors.Surface, shadowElevation = 10.dp, border = BorderStroke(1.dp, colors.Border)) {
                Column(Modifier.padding(horizontal = pad, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (replay) t("确认模拟订单","Confirm simulated order") else t("确认订单","Confirm order"),
                            Modifier.weight(1f), style = type.titleMedium, fontWeight = FontWeight.Bold, color = colors.Ink)
                        ActionIcon(AppIcons.Close, "关闭下单确认", "cancel-order-confirmation", enabled = !busy) { onCancel() }
                    }
                    Column(Modifier.weight(1f, false).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(account, style = type.labelLarge, color = colors.Ink, fontWeight = FontWeight.Bold)
                                if (login.isNotEmpty() && login != account) Text(login, color = colors.Muted, style = type.bodySmall)
                            }
                            Text(environment, Modifier.widthIn(max = 165.dp).background(colors.Selection, buttonShape).padding(7.dp),
                                color = colors.Accent, style = type.labelMedium)
                        }
                        HorizontalDivider(color = colors.Border)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(sideName, Modifier.background(action, buttonShape).padding(7.dp, 4.dp),
                                color = contentOn(action), style = type.labelLarge)
                            Column(Modifier.weight(1f)) {
                                source?.takeIf { it != contract }?.let { Text("$it →", style = type.bodySmall, color = colors.Muted) }
                                Text(contract, style = type.titleMedium, fontWeight = FontWeight.Bold)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(kind.label(), style = type.bodySmall, color = colors.Muted)
                                Text(lots, style = type.titleMedium, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (price != null) EstimateRow(t("委托价","Order price"), spec.formatPrice(price))
                        if (price == null || estimate != null && estimate != price) {
                            val difference = if (price != null && estimate != null && spec.tickSize > 0)
                                " (" + (if (estimate > price) "+" else "") + ((estimate - price) / spec.tickSize) + " ticks)" else ""
                            EstimateRow(t("预估入场价","Est. entry"), (estimate?.let(spec::formatPrice) ?: "—") + difference)
                        }
                        @Composable fun leg(loss: Boolean, value: Long?, modifier: Modifier) {
                            val caution = loss && value == null
                            val color = if (caution) colors.Caution else colors.Border
                            Column(modifier.border(1.dp, color.copy(alpha = .75f), buttonShape)
                                .background(color.copy(alpha = .06f), buttonShape).padding(10.dp)) {
                                val label = if (loss) t("止损","Stop") else t("止盈","Target")
                                Text(label + if (kind == OrderKind.MARKET && value != null) t(" · 预估"," · est.") else "",
                                    color = colors.Muted, style = type.bodySmall)
                                Text(value?.let(spec::formatPrice) ?: t("未设置","Not set"), style = type.titleMedium,
                                    color = colors.Ink, fontWeight = FontWeight.SemiBold)
                                if (base != null && value != null && spec.tickSize > 0) {
                                    val ticks = (if (buy) value - base else base - value) / spec.tickSize
                                    Text((if (ticks > 0) "+" else "") + "$ticks ticks",
                                        color = if (ticks < 0) colors.Down else colors.Up, style = type.bodySmall)
                                }
                            }
                        }
                        if (!reduction) {
                            if (this@BoxWithConstraints.maxWidth < 335.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f) {
                                leg(true, stop, Modifier.fillMaxWidth())
                                leg(false, target, Modifier.fillMaxWidth())
                            } else Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                leg(true, stop, Modifier.weight(1f))
                                leg(false, target, Modifier.weight(1f))
                            }
                        }
                        if (!replay) {
                            EstimateRow(t("预计保证金 USD", "Est. margin USD"),
                                preview?.takeIf { it.marginKnown }?.let { money(it.marginMicros) } ?: t("券商待核验","Broker check pending"))
                            HorizontalDivider(color = colors.Border)
                            TextButton({ details = !details }, Modifier.fillMaxWidth().testTag("review-fees"), shape = buttonShape) {
                                Text(t("费用与成交说明","Fees and execution"), Modifier.weight(1f), color = colors.Muted)
                                Icon(if (details) AppIcons.ExpandLess else AppIcons.ExpandMore, null)
                            }
                            if (details) {
                                Text(disclosure, style = type.bodySmall, color = colors.Muted)
                                Text(t("预估盈亏未扣费用，费用、保证金和成交以券商为准。",
                                    "Estimates exclude fees. The broker determines fees, margin and fills."), style = type.bodySmall)
                            }
                        }
                        if (keyboard) Text("键盘下单：按 Enter 确认，按 Esc 取消。", Modifier.testTag("confirm-keys-hint"), style = type.bodySmall)
                        if (reduction) Text(t("减仓单不附加保护单。","No new brackets on a reduction."), color = colors.Caution)
                        else if (stop == null && !short) Text(t("未设置止损，成交后需自行管理风险。","No stop set. Manage risk after the fill."),
                            Modifier.fillMaxWidth().background(colors.Caution.copy(alpha = .09f), buttonShape).padding(10.dp),
                            color = colors.Caution, style = type.bodySmall)
                        warning?.let { Text(it, color = colors.Caution, fontWeight = FontWeight.SemiBold) }
                        preview?.errors?.forEach { Text(it, Modifier.testTag("confirm-error"), color = colors.Loss, style = type.bodySmall) }
                        preview?.warnings?.forEach { Text(it, Modifier.testTag("confirm-warning"), color = colors.Caution, style = type.bodySmall) }
                    }
                    if (short && stop == null && !reduction) {
                        Text(t("未设置止损", "No stop set"), style = type.labelMedium, color = colors.Caution)
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onCancel, Modifier.heightIn(min = 48.dp).testTag(if (replay) "replay-cancel-order" else "cancel-order-review"),
                            enabled = !busy, shape = buttonShape) { Text("取消") }
                        Button(onConfirm, Modifier.weight(1f).heightIn(min = 48.dp)
                            .testTag(if (replay) "replay-confirm-order" else "confirm-action").focusRequester(focus),
                            enabled = !busy && (preview == null || preview.valid), shape = buttonShape,
                            colors = ButtonDefaults.buttonColors(containerColor = action, contentColor = contentOn(action))) {
                            Text((if (replay) t("模拟","Simulate ") else t("确认","Confirm ")) + sideName + " " + lots)
                        }
                    }
                    if (keyboard) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                }
            }
        }
    }
}
