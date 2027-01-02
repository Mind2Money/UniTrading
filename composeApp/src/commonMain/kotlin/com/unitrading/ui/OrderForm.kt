package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.AccountBrackets
import com.unitrading.app.ORDER_SIZE_LIMIT
import com.unitrading.broker.*

internal data class OrderMessages(val error: String?, val closed: Boolean, val visibleErrors: List<String>)

internal fun orderMessages(instrument: Instrument, quote: Quote?, preview: OrderPreview?, marketSession: MarketSessionState?): OrderMessages {
    val unresolvedContract = instrument.isContinuous && instrument.executionSymbol == null
    // Presentation only. Never change the broker preview or hide a non-quote rejection.
    val closed = marketSession == MarketSessionState.CLOSED
    val errors = preview?.errors.orEmpty()
    val visibleErrors = if (!closed) errors else errors.filterNot {
        it == "买价或卖价超过 15 秒未更新，请检查行情连接和系统时间" ||
            it == "正在等待匹配月份的双边报价" || it == "无可用实时 Bid/Ask 或报价超过 15 秒"
    }
    // The market status has its own line, even with a matched month and a cached bid/ask.
    val error = when {
        closed && (unresolvedContract || quote == null) -> visibleErrors.firstOrNull()
        unresolvedContract -> "${instrument.executionLabel}，暂不可下单"
        preview == null -> "请输入有效数量与价格"
        else -> visibleErrors.firstOrNull()
    }
    return OrderMessages(error, closed, visibleErrors)
}

/**
 * The order form of every layout: its fields scroll and the review button stays below them. The phone sheet and dock
 * show the order kind in their own header, so only the desktop ticket and the popup ask for [showKinds]. The dock
 * passes [onDockAdvanced]: its form is denser, and the quantity slider, the reference SL / TP, the estimates and the
 * entry summary wait behind "更多设置" until [dockAdvanced].
 */
@Composable
internal fun OrderForm(
    instrument: Instrument,
    quote: Quote?,
    capabilities: BrokerCapabilities,
    draft: OrderDraft,
    onDraft: (OrderDraft) -> Unit,
    preview: OrderPreview?,
    busy: Boolean,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    environment: BrokerEnvironment = BrokerEnvironment.LOCAL_DEMO,
    capacity: QuantityCapacityState = QuantityCapacityState(instrument.maxLotsHundredths),
    onRefreshCapacity: (() -> Unit)? = null,
    skipConfirmation: Boolean = false,
    showKinds: Boolean = false,
    detailsOpen: Boolean = false,
    dockAdvanced: Boolean = false,
    onDockAdvanced: ((Boolean) -> Unit)? = null,
    brackets: AccountBrackets = AccountBrackets(),
    bracketOrder: OrderRequest? = null,
    orderNotice: @Composable () -> Unit = {},
    showPriceExplanation: Boolean = true,
    showEstimates: Boolean = true,
    quoteFirst: Boolean = false,
    marketSession: MarketSessionState? = null,
    riskBlocked: Boolean = false,
) {
    capacity.panels?.let { panels ->
        DisposableEffect(panels) {
            panels.count++
            onDispose { panels.count-- }
        }
    }
    val colors = TradingColors
    val type = MaterialTheme.typography
    val focus = LocalFocusManager.current
    val editor = LocalTicketEditor.current
    var details by remember(instrument.symbol) { mutableStateOf(detailsOpen && editor == null) }
    val (error, closed, visibleErrors) = orderMessages(instrument, quote, preview, marketSession)
    val sizingRisk = brackets.sizingRisk
    val docked = onDockAdvanced != null
    val landscape = LocalLandscapeTicket.current
    // Prefer the actual draft sent to preview, including account-managed protection.
    val entryPrice = if (draft.kind == OrderKind.MARKET) {
        preview?.entryPrice ?: quote?.let { if (draft.side == Side.BUY) it.ask else it.bid }
    } else bracketOrder?.entryPrice ?: instrument.parsePrice(draft.entry)
    val protection = protectionDisplay(instrument, draft.side, entryPrice)
    val stopPrice = if (bracketOrder != null) bracketOrder.stopLoss
        else if (draft.stopLossEnabled || sizingRisk != null) instrument.parsePrice(draft.stopLoss) else null
    val targetPrice = if (bracketOrder != null) bracketOrder.takeProfit
        else if (draft.takeProfitEnabled) instrument.parsePrice(draft.takeProfit) else null
    Column(modifier) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).testTag("order-fields")
            .padding(horizontal = if (landscape) 10.dp else if (docked) 12.dp else 16.dp, vertical = if (docked) 2.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (docked && !dockAdvanced) 2.dp else if (docked) 4.dp else 8.dp)) {
            if (instrument.isContinuous && !docked) Text("图表 / 指标 ${instrument.symbol} · 下单 / 报价 ${instrument.executionLabel}", color = colors.Accent, style = type.bodySmall)
            if (showKinds && !quoteFirst) OrderKindChoice(instrument, quote, capabilities, draft, onDraft, !busy, Modifier.fillMaxWidth())
            // An account with automatic sizing can only type a quantity for a reduction.
            val reducible = capacity.reducible
            val editableQuantity = sizingRisk == null || reducible != null
            val sell = quote?.let { instrument.formatPrice(it.bid) } ?: "—"
            val buy = quote?.let { instrument.formatPrice(it.ask) } ?: "—"
            @Composable fun RowScope.sideButton(side: Side, inline: Boolean? = null) {
                OrderSideButton(side, if (side == Side.SELL) sell else buy, draft.side == side,
                    Modifier.weight(1f).testTag("order-side-${side.name}"), enabled = !busy,
                    dense = docked && !landscape, phoneSingleLine = inline) { onDraft(draft.withSide(side, instrument, quote)) }
            }
            @Composable fun RowScope.quantity(compact: Boolean) {
                val less = draft.steppedQuantity(instrument, false)
                // A current local estimate can guide the picker. A historic hint cannot.
                val more = draft.steppedQuantity(instrument, true,
                    listOfNotNull(capacity.pickerMaximum?.takeIf { it > 0 || capacity.localMaximum != null }, reducible).minOrNull() ?: instrument.maxLotsHundredths)
                val label = "${if (reducible != null) "减仓数量" else "数量"}（${instrument.quantityUnit}）"
                val change = { value: String -> onDraft(draft.copy(quantity = value)) }
                QuantityStep(false, !busy && less != null) { less?.let { onDraft(draft.copy(quantity = it)) } }
                if (compact) PhoneQuantityInput(label, instrument.quantityUnit, draft.quantity, change, Modifier.weight(1f),
                    enabled = !busy, integer = instrument.quantityDecimals == 0)
                else PriceInput(label, draft.quantity, change, "order-quantity", Modifier.weight(1f),
                    enabled = !busy, integer = instrument.quantityDecimals == 0, centered = true)
                QuantityStep(true, !busy && more != null) { more?.let { onDraft(draft.copy(quantity = it)) } }
            }
            @Composable fun separateRows() {
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sideButton(Side.SELL)
                    sideButton(Side.BUY)
                }
                OrderSpread(instrument, quote, marketSession, editor?.replay == true)
                if (showKinds && quoteFirst) OrderKindChoice(instrument, quote, capabilities, draft, onDraft, !busy, Modifier.fillMaxWidth())
                if (editableQuantity) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) { quantity(false) }
            }
            if (landscape) {
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sideButton(Side.SELL)
                    sideButton(Side.BUY)
                }
                OrderSpread(instrument, quote, marketSession, editor?.replay == true)
                if (draft.kind != OrderKind.MARKET) PriceInput(draft.kind.label(), draft.entry,
                    { onDraft(draft.copy(entry = it)) }, "order-entry", enabled = !busy, centered = true)
                if (editableQuantity) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    quantity(false)
                    if (editor != null && !editor.saved.enabled && reducible == null && editor.terms.risk == null)
                        TicketMode(editor, instrument, draft, bracketOrder, onDraft, busy)
                }
            } else if (LocalPhoneTicket.current && editableQuantity && !(showKinds && quoteFirst)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val measurer = rememberTextMeasurer()
                    val density = LocalDensity.current
                    val language = LocalLanguage.current
                    val gap = if (maxWidth >= 360.dp) 12.dp else 8.dp
                    val centerWidth = (maxWidth * .49f).coerceIn(164.dp, 196.dp)
                    val sideWidth = (maxWidth - centerWidth) / 2 - gap
                    fun width(text: String) = with(density) {
                        measurer.measure(text, type.titleSmall.copy(fontSize = 12.sp), maxLines = 1).size.width.toDp()
                    }
                    val priceWidth = maxOf(width(sell), width(buy))
                    // Keep complete bid/ask digits and a separate 48dp target for each quantity step.
                    if (sideWidth < maxOf(56.dp, priceWidth + 10.dp) || density.fontScale > 1.3f) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { separateRows() }
                    } else {
                        val labelWidth = maxOf(width(language.render(Side.SELL.label())), width(language.render(Side.BUY.label())))
                        val inline = sideWidth >= labelWidth + priceWidth + 18.dp
                        Column {
                            Row(Modifier.fillMaxWidth().testTag("phone-order-row"), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(gap)) {
                                sideButton(Side.SELL, inline)
                                Row(Modifier.width(centerWidth), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)) { quantity(true) }
                                sideButton(Side.BUY, inline)
                            }
                            OrderSpread(instrument, quote, marketSession, editor?.replay == true)
                        }
                    }
                }
            } else separateRows()
            if (editor != null && reducible == null) {
                if (!editor.saved.enabled) TicketSizing(editor, instrument, draft, onDraft, capacity, busy, bracketOrder, quote)
            }
            if (editor != null) RithmicRatioControl(editor, instrument, draft.side, busy)
            if (capacity.onDemand && reducible == null) {
                if (capacity.reference?.status != "EMPTY") Text(capacity.reference?.message ?: "等待风险配置",
                    Modifier.testTag("capacity-reference"), color = colors.Muted, style = type.bodySmall)
                val confirmed = capacity.checkedMaximum
                val status = listOfNotNull(
                    confirmed?.let { "当前最多 ${instrument.formatQuantity(it)} ${instrument.quantityUnit}" }
                        ?: capacity.localMaximum?.let { "本地估算 ${instrument.formatQuantity(it)} ${instrument.quantityUnit}" }
                        ?: capacity.maximum?.let { "历史参考 ${instrument.formatQuantity(it)} ${instrument.quantityUnit}" },
                    capacity.message, capacity.countdown?.text()
                ).joinToString(" · ")
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(status, Modifier.weight(1f).testTag("capacity-confirm-status"),
                        style = type.bodySmall, color = colors.Muted)
                    if (sizingRisk == null && onRefreshCapacity != null) {
                        TextButton(onRefreshCapacity, enabled = !busy && !capacity.loading && capacity.available,
                            modifier = Modifier.testTag("capacity-refresh")) {
                            Text(if (capacity.loading) "计算中…" else "刷新")
                        }
                    }
                }
            }
            if (sizingRisk != null && reducible == null && capacity.onDemand && onRefreshCapacity != null) {
                OutlinedButton(onClick = onRefreshCapacity, enabled = !busy && !capacity.loading && capacity.available,
                    modifier = Modifier.fillMaxWidth().testTag("capacity-confirm")) {
                    Text(if (capacity.loading) "正在确认可下单数量…" else "重新确认可下单数量")
                }
            }
            if (editor == null && !docked && sizingRisk == null) OrderQuantitySlider(instrument, draft, onDraft, enabled = !busy, capacity = capacity, onRefresh = onRefreshCapacity.takeUnless { capacity.onDemand })
            if (!landscape && draft.kind != OrderKind.MARKET) PriceInput(if (draft.kind == OrderKind.LIMIT) "限价" else "突破触发价",
                draft.entry, { onDraft(draft.copy(entry = it)) }, "order-entry", enabled = !busy, centered = true)
            if (reducible != null) {
                Text("减仓单 · 最多 ${instrument.formatQuantity(reducible)} ${instrument.quantityUnit}，按输入数量下单，不附加止损",
                    Modifier.testTag("order-reduction"), color = colors.Accent, style = type.bodySmall)
            } else if (sizingRisk != null) {
                if (editor == null) PriceInput("止损价 SL（可在图表拖动）", draft.stopLoss, { onDraft(draft.withProtectionPrice(true, it)) },
                    "order-risk-sizing-sl", enabled = !busy)
                val lots = bracketOrder?.lotsHundredths?.let { "${instrument.formatQuantity(it)} ${instrument.quantityUnit}" } ?: "—"
                val limit = capacity.sizedUnder?.takeUnless { editor?.terms?.risk != null && it == ORDER_SIZE_LIMIT }
                Text("自动手数 $lots · 风险 ${money(sizingRisk)} ${instrument.currency}" + (limit?.let { " · 受${it}限制" } ?: ""),
                    Modifier.testTag("order-risk-sized-quantity"), color = colors.Accent, style = type.bodySmall)
            } else if (brackets.enabled) {
                // A built order that came back without the prices the amounts set is one against the position: it goes as it is.
                val reduction = bracketOrder != null && (!brackets.controls(true) || bracketOrder.stopLoss == null) &&
                    (!brackets.controls(false) || bracketOrder.takeProfit == null)
                val prices = listOfNotNull(
                    "SL ${protection.price(bracketOrder?.stopLoss)}".takeIf { brackets.controls(true) },
                    "TP ${protection.price(bracketOrder?.takeProfit)}".takeIf { brackets.controls(false) },
                )
                Text(if (reduction) "减仓单 · 不附加子账户止损止盈" else "子账户自动保护 · ${prices.joinToString(" · ")}",
                    Modifier.testTag("order-account-brackets"), color = colors.Accent, style = type.bodySmall)
            }
            // Stop loss and take profit belong to every order: the docked form shows them without unfolding anything.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (stop in listOf(true, false)) {
                    if (editor != null && reducible == null && !brackets.controls(stop)) {
                        TicketLeg(stop, editor, instrument, draft, quote, onDraft, stop && sizingRisk != null, !busy, Modifier.weight(1f))
                    } else if (editor == null && !brackets.controls(stop) && (!stop || sizingRisk == null)) OrderProtectionControl(stop, instrument, quote, draft, onDraft, !busy, Modifier.weight(1f))
                }
            }
            if (editor != null && reducible == null && (!landscape || dockAdvanced)) SaveTicketSettings(editor, instrument, draft, busy)
            if (editor != null && bracketOrder != null && (stopPrice != null || targetPrice != null)) {
                // Landscape already shows the editable prices on the chart and inside the legs.
                if (!landscape || dockAdvanced) TicketTotals(instrument, bracketOrder, entryPrice)
            } else if (protection.ticks && (!showEstimates || !details || (docked && !dockAdvanced)) &&
                (stopPrice != null || targetPrice != null)) {
                protection.Estimates(stopPrice, targetPrice, "", "")
            }
            if (onDockAdvanced != null) TextButton({ onDockAdvanced(!dockAdvanced) }, modifier = Modifier.fillMaxWidth().testTag("order-more")
                .then(if (landscape) Modifier.height(28.dp) else Modifier), contentPadding = if (landscape) PaddingValues(0.dp) else ButtonDefaults.TextButtonContentPadding) {
                Text(if (dockAdvanced) "收起更多设置" else "更多设置")
                if (landscape) Icon(if (dockAdvanced) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(16.dp))
            }
            if (!docked || dockAdvanced) {
                if (docked && sizingRisk == null) OrderQuantitySlider(instrument, draft, onDraft, enabled = !busy, capacity = capacity, onRefresh = onRefreshCapacity.takeUnless { capacity.onDemand })
                if ((editor == null || docked) && !brackets.enabled) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ quote?.let { editor?.terms = com.unitrading.app.TicketTerms(); onDraft(draft.withReferenceProtection(instrument, it)) } },
                        enabled = quote != null && !busy, modifier = Modifier.testTag("reference-protection")) { Text("设置参考 SL / TP") }
                    Spacer(Modifier.weight(1f))
                    TextButton({ editor?.terms = com.unitrading.app.TicketTerms(); onDraft(draft.clearProtection()) },
                        enabled = !busy && (draft.stopLossEnabled || draft.takeProfitEnabled || draft.stopLoss.isNotBlank() || draft.takeProfit.isNotBlank()),
                        modifier = Modifier.testTag("clear-protection")) { Text("清除") }
                }
                if (showEstimates) {
                    DividerLine()
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { details = !details }
                        .testTag("order-estimates-toggle"), verticalAlignment = Alignment.CenterVertically) {
                        Text("预估与合约信息", Modifier.weight(1f), style = type.titleSmall)
                        Icon(if (details) AppIcons.ExpandLess else AppIcons.ExpandMore, contentDescription = if (details) "收起" else "展开", tint = colors.Muted)
                    }
                    if (details) Column(Modifier.testTag("order-estimates"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val currency = instrument.currency
                        EstimateRow(if (capacity.localMaximum != null) "本地估算 / 步长" else "可下单上限 / 步长",
                            "${capacity.pickerMaximum?.let(instrument::formatQuantity) ?: "未知"} / ${instrument.formatQuantity(instrument.lotStepHundredths)} ${instrument.quantityUnit}")
                        protection.Estimates(stopPrice, targetPrice,
                            preview?.stopLossPnlMicros?.let { "${money(it, true)} $currency" } ?: "未设置",
                            preview?.takeProfitPnlMicros?.let { "${money(it, true)} $currency" } ?: "未设置")
                        val risk = preview?.stopLossPnlMicros
                        val reward = preview?.takeProfitPnlMicros
                        EstimateRow("收益 / 风险", if (risk != null && reward != null && risk < 0 && reward > 0)
                            formatFixed((reward.toDouble() / -risk * 100).toLong(), 2) else "—")
                        EstimateRow("预计保证金", preview?.takeIf { it.marginKnown }?.let { "${money(it.marginMicros)} $currency" } ?: "未知 / 服务器校验")
                        EstimateRow("双边手续费", preview?.takeIf { it.feesKnown }?.let { "${money(it.feesMicros)} $currency" } ?: "未知")
                        if (showPriceExplanation) Text(when (draft.kind) {
                            OrderKind.MARKET -> "按当前报价估算，成交价可能变化。"
                            OrderKind.LIMIT -> "限价是最高买入价或最低卖出价，不是突破触发价；若当前报价已满足限价，可能立即成交。"
                            OrderKind.STOP -> "按当前报价估算；挂单不预占保证金，触发时重新校验资金与止损/止盈。"
                        }, color = colors.Muted, style = type.bodySmall)
                    }
                }
            }
            preview?.warnings?.forEach { Text(it, color = colors.Muted, style = type.bodySmall) }
            visibleErrors.drop(1).forEach { Text(it, color = colors.Loss, style = type.bodySmall) }
        }
        orderNotice()
        DividerLine()
        Column(Modifier.fillMaxWidth().testTag("order-actions").padding(horizontal = if (landscape) 10.dp else 16.dp, vertical = if (docked) 2.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (closed) Text(MarketSessionState.CLOSED.label, Modifier.fillMaxWidth().testTag("order-market-closed"),
                color = colors.Loss, style = type.bodySmall, textAlign = TextAlign.Center)
            if (error != null) Text(error, Modifier.testTag("order-error"), color = colors.Loss, style = type.bodySmall)
            else if ((!closed || preview?.valid == true) && (!docked || dockAdvanced)) Row(Modifier.fillMaxWidth().testTag("order-summary"), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("${draft.side.label()} · ${draft.kind.label()} · ${if (sizingRisk == null) draft.quantity else bracketOrder?.lotsHundredths?.let(instrument::formatQuantity) ?: "—"} ${instrument.quantityUnit}", style = type.bodySmall, color = colors.Muted)
                Text(preview?.entryPrice?.let(instrument::formatPrice) ?: "—", style = type.titleSmall)
            }
            val sideColor = actionFill(if (draft.side == Side.BUY) colors.Up else colors.Down)
            Button({ focus.clearFocus(); onSubmit() }, Modifier.fillMaxWidth()
                .then(if (landscape && LocalDensity.current.fontScale <= 1.1f) Modifier.height(42.dp) else Modifier.heightIn(min = 48.dp))
                .testTag("review-order"),
                enabled = !riskBlocked && preview?.valid == true && !busy,
                shape = if (desktopPanel || landscape) MaterialTheme.shapes.small else ButtonDefaults.shape,
                colors = ButtonDefaults.buttonColors(containerColor = sideColor, contentColor = contentOn(sideColor))) {
                Text(if (riskBlocked) blockedOrderLabel() else if (busy) "处理中…" else (if (skipConfirmation) "" else "检查并") + (if (environment == BrokerEnvironment.LOCAL_DEMO) "模拟" else "") + draft.side.label() +
                    (if (editor != null && bracketOrder != null) " · ${instrument.formatQuantity(bracketOrder.lotsHundredths)} ${instrument.quantityUnit}" else ""))
            }
        }
    }
}

/** Market, limit or stop: one control for every layout, offering the kinds the broker supports. */
@Composable
internal fun OrderKindChoice(instrument: Instrument, quote: Quote?, capabilities: BrokerCapabilities, draft: OrderDraft, onDraft: (OrderDraft) -> Unit,
    enabled: Boolean, modifier: Modifier = Modifier, height: androidx.compose.ui.unit.Dp = 40.dp) {
    SegmentedChoice(OrderKind.entries.filter { it in capabilities.orderKinds }, draft.kind, { it.label() }, { "order-kind-${it.name}" },
        { onDraft(draft.withKind(instrument, quote, it)) }, modifier, enabled, height)
}

/** Side with its live price: picks the order side and never submits by itself. */
@Composable
internal fun OrderSideButton(side: Side, price: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, dense: Boolean = false,
    phoneSingleLine: Boolean? = null, onClick: () -> Unit) {
    val colors = TradingColors
    val color = if (side == Side.SELL) colors.Down else colors.Up
    val shape = if (desktopPanel || LocalLandscapeTicket.current) MaterialTheme.shapes.small else MaterialTheme.shapes.medium
    Surface(modifier.clip(shape).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = shape, color = color.copy(alpha = if (selected) .18f else .06f),
        border = BorderStroke(if (selected) 2.dp else 1.dp, color.copy(alpha = if (selected) 1f else .4f))) {
        if (phoneSingleLine != null) {
            val ink = if (side == Side.SELL) colors.DownText else colors.UpText
            @Composable fun label() = Text(side.label(), color = ink, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            @Composable fun amount() = androidx.compose.material3.Text(price, color = ink, maxLines = 1,
                style = MaterialTheme.typography.titleSmall,
                autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 13.sp))
            val space = Modifier.heightIn(min = 52.dp).padding(horizontal = 4.dp)
            if (phoneSingleLine) Row(space, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                label()
                amount()
            } else Column(space, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                label()
                amount()
            }
        } else if (dense) Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(side.label(), color = if (side == Side.SELL) colors.DownText else colors.UpText, style = MaterialTheme.typography.labelLarge)
            Text(price, color = colors.Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            val largeText = LocalDensity.current.fontScale >= 1.1f && (LocalChartPlatform.current == ChartPlatform.DESKTOP || LocalCompactMenuDensity.current != null)
            val landscape = LocalLandscapeTicket.current
            Column(Modifier.heightIn(min = if (landscape) 44.dp else 60.dp)
                .padding(horizontal = if (largeText || landscape) 8.dp else 12.dp, vertical = if (landscape) 2.dp else 8.dp),
                verticalArrangement = Arrangement.Center) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(side.label(), color = if (side == Side.SELL) colors.DownText else colors.UpText, style = MaterialTheme.typography.labelLarge)
                    Text(if (side == Side.SELL) "BID" else "ASK", color = colors.Muted, style = MaterialTheme.typography.labelSmall)
                }
                val style = MaterialTheme.typography.titleLarge.let { if (landscape) it.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) else it }
                // A price must keep its fractional digits when the ticket is narrow.
                androidx.compose.material3.Text(price, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (!desktopPanel) colors.Ink else if (side == Side.SELL) colors.DownText else colors.UpText,
                    autoSize = if (largeText || LocalPhoneTicket.current) TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = style.fontSize) else null)
            }
        }
    }
}

@Composable
private fun PhoneQuantityInput(label: String, unit: String, value: String, change: (String) -> Unit,
    modifier: Modifier, enabled: Boolean, integer: Boolean) {
    val focus = LocalFocusManager.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = TradingColors
    val description = LocalLanguage.current.render(label)
    val caption = if (description.length <= 9) label else unit
    BasicTextField(value, change, modifier.heightIn(min = 52.dp).testTag("order-quantity")
        .semantics { contentDescription = description }
        .border(if (focused) 2.dp else 1.dp, if (focused) colors.Accent else MaterialTheme.colorScheme.outline,
            MaterialTheme.shapes.small),
        interactionSource = interaction, enabled = enabled, singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center,
            color = if (enabled) colors.Ink else colors.Muted),
        cursorBrush = SolidColor(colors.Accent),
        keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal,
            imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() })) { input ->
        Column(Modifier.padding(3.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(caption, color = if (focused) colors.Accent else colors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { input() }
        }
    }
}

@Composable
private fun QuantityStep(increase: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick, Modifier.size(if (LocalLandscapeTicket.current) 34.dp else 48.dp).testTag(if (increase) "quantity-increase" else "quantity-decrease"), enabled = enabled,
        shape = if (desktopPanel) MaterialTheme.shapes.small else MaterialTheme.shapes.medium) {
        Icon(if (increase) AppIcons.Add else AppIcons.Remove, contentDescription = if (increase) "增加数量" else "减少数量")
    }
}

/** Numeric field for quantities and prices; the Done key just dismisses the keyboard. */
@Composable
internal fun PriceInput(label: String, value: String, onValue: (String) -> Unit, tag: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, integer: Boolean = false, centered: Boolean = false) {
    val focus = LocalFocusManager.current
    if (LocalLandscapeTicket.current && centered) {
        val colors = TradingColors
        val description = LocalLanguage.current.render(label)
        BasicTextField(value, onValue, modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = description }
            .border(1.dp, colors.Border, MaterialTheme.shapes.small), enabled = enabled, singleLine = true,
            textStyle = MaterialTheme.typography.titleMedium.copy(color = colors.Ink, textAlign = TextAlign.Center),
            cursorBrush = SolidColor(colors.Accent),
            keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = 33.dp).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                    val entry = tag == "order-entry"
                    if (entry) Text(label, Modifier.align(Alignment.CenterStart), style = MaterialTheme.typography.labelMedium, color = colors.Muted)
                    Box(if (entry) Modifier.padding(horizontal = 44.dp) else Modifier, contentAlignment = Alignment.Center) { inner() }
                }
            })
        return
    }
    OutlinedTextField(value, onValue, modifier.fillMaxWidth().testTag(tag), enabled = enabled, label = { Text(label) }, singleLine = true,
        textStyle = LocalTextStyle.current.copy(textAlign = if (centered) TextAlign.Center else TextAlign.Start),
        keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
}

@Composable
internal fun blockedOrderLabel() = reviewText("风控已禁止下单", "Order blocked by risk controls")
