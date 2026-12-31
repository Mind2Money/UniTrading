package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.unitrading.rithmic.RithmicApiUsage
import com.unitrading.tradovate.ApiUsage
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.DesktopPanel
import com.unitrading.app.AccountBrackets
import com.unitrading.broker.*
import com.unitrading.chart.dateTime
import com.unitrading.chart.resultLabel

@Composable
internal fun BrokerAccountChooser(
    registry: BrokerRegistry,
    plugin: BrokerPlugin,
    accountId: String,
    onBroker: (String) -> Unit,
    onAccount: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val type = MaterialTheme.typography
    val names = LocalAccountAliases.current
    Column(Modifier.padding(bottom = 8.dp)) {
        ListSubheader("交易商与账户")
        Box(Modifier.padding(horizontal = 16.dp)) {
            OutlinedButton({ expanded = true }, Modifier.fillMaxWidth().testTag("broker-picker"), shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
                androidx.compose.material3.Text(names.login(plugin.descriptor), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(AppIcons.ExpandMore, contentDescription = "选择交易商")
            }
            WorkspaceDropdown(expanded, { expanded = false }) {
                registry.plugins.forEach { broker ->
                    WorkspaceMenuItem(checked = broker === plugin, text = { androidx.compose.material3.Text(names.login(broker.descriptor)) }, onClick = { expanded = false; onBroker(broker.descriptor.id) })
                }
            }
        }
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).selectableGroup()) {
            plugin.accounts.forEach { account ->
                val selected = account.id == accountId
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                    .selectable(selected, role = Role.RadioButton) { onAccount(account.id) }.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    RadioButton(selected, onClick = null)
                    Column(Modifier.weight(1f)) {
                        val label = names.account(plugin.descriptor.id, account)
                        androidx.compose.material3.Text(label, style = type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(account.name.takeIf { it != label }, account.id, account.currency).joinToString(" · "), color = TradingColors.Muted, style = type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/**
 * Desktop order column, and its dialog on windows too narrow to keep the column open. The phone's popup order page is
 * the same dialog: there the close button only hides it, [onChartAdjust] says so in words, [onDiscard] is the one
 * control that drops the draft, and the header names the account ([accountName]) that the dialog dims behind it.
 */
@Composable
internal fun OrderTicket(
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
    onClose: (() -> Unit)? = null,
    closeLabel: String = "返回图表",
    closeTag: String = "close-order-dialog",
    brackets: AccountBrackets = AccountBrackets(),
    bracketOrder: OrderRequest? = null,
    onChartAdjust: (() -> Unit)? = null,
    orderNotice: @Composable () -> Unit = {},
    onDiscard: (() -> Unit)? = null,
    accountName: String? = null,
    showPriceExplanation: Boolean = true,
    showEstimates: Boolean = true,
    floating: Boolean = false,
    compactFloating: Boolean = false,
    market: MarketSnapshot? = null,
    platformName: String? = null,
    chartControl: TicketChartControl? = null,
    riskBlocked: Boolean = false,
) = DesktopPanelTheme {
    val editor = LocalTicketEditor.current
    if (floating && (LocalTouchTicket.current || desktopPanel && !compactFloating) && editor != null && !editor.saved.enabled) {
        DesktopTicket(editor, instrument, quote, capabilities, draft, onDraft, preview, busy, onSubmit, modifier,
            environment, capacity, onRefreshCapacity, skipConfirmation, onClose, bracketOrder, accountName, platformName,
            rememberOrderMarketSession(instrument, market, environment), chartControl, riskBlocked)
        return@DesktopPanelTheme
    }
    var advanced by remember(instrument.symbol) { mutableStateOf(false) }
    Column(if (desktopPanel) modifier.background(TradingColors.Surface) else modifier) {
        val managedDesktop = desktopPanel && !LocalTouchTicket.current && editor != null && !editor.replay && editor.saved.enabled
        if (!floating) PanelHeader("新建订单", subtitle = listOfNotNull(accountName.takeUnless { managedDesktop },
            instrument.symbol, "${instrument.currency} 结算").joinToString(" · ")) {
            EnvironmentBadge(environment, Modifier.widthIn(max = 140.dp).testTag("order-platform"), displayName = platformName)
            if (onClose != null) ActionIcon(AppIcons.Close, closeLabel, closeTag, onClick = onClose) else Spacer(Modifier.width(12.dp))
        }
        // Managed brackets use OrderForm instead of DesktopTicket. Keep the same order context visible.
        if (managedDesktop) {
            val ui = LocalDesktopUi.current
            Column(Modifier.fillMaxWidth().padding(horizontal = ui.gapDp.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(instrument.executionLabel, Modifier.testTag("order-execution-contract"),
                        fontSize = ui.numberSp.sp, color = if (instrument.executionSymbol == null) TradingColors.Loss else TradingColors.Ink)
                    Text(accountName ?: editor.account.name, Modifier.weight(1f).testTag("order-account-name"),
                        color = TradingColors.Muted, fontSize = ui.bodySp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                LocalTicketCopyLabel.current?.let {
                    Text(it, Modifier.testTag("order-copy-status"), color = TradingColors.Accent, fontSize = ui.bodySp.sp)
                }
            }
        }
        if (onChartAdjust != null || onDiscard != null) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            if (onChartAdjust != null) TextButton(onChartAdjust, Modifier.testTag("popup-adjust-on-chart"), enabled = !busy) { Text("到图表调整") }
            Spacer(Modifier.weight(1f))
            if (onDiscard != null) TextButton(onDiscard, Modifier.testTag("popup-discard-order"), enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("取消订单") }
        }
        OrderForm(instrument, quote, capabilities, draft, onDraft, preview, busy, onSubmit, Modifier.weight(1f), environment, capacity, onRefreshCapacity,
            skipConfirmation, showKinds = true, detailsOpen = !compactFloating, brackets = brackets, bracketOrder = bracketOrder, orderNotice = orderNotice,
            dockAdvanced = advanced, onDockAdvanced = if (compactFloating) ({ advanced = it }) else null,
            showPriceExplanation = showPriceExplanation, showEstimates = showEstimates, quoteFirst = floating,
            marketSession = rememberOrderMarketSession(instrument, market, environment), riskBlocked = riskBlocked)
    }
}

@Composable
internal fun EstimateRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End,
            color = when { value.startsWith("+") -> TradingColors.Profit; value.startsWith("-") -> TradingColors.Loss; else -> TradingColors.Ink })
    }
}

/** The account's figures, each with its label; a value the broker has not reported stays "—". */
internal class AccountFigures(account: AccountSnapshot, colors: TradingPalette) {
    val daily = account.dailyPnl?.let { money(it.totalMicros, true) } ?: "—"
    val dailyColor = colors.pnl(account.dailyPnl?.totalMicros)
    val dailySource = account.dailyPnl?.let { daily ->
        "${daily.tradingDay?.let { "$it 交易日 · " } ?: ""}快照 ${clockLabel(daily.updatedAtMs, true)} UTC"
    } ?: "等待券商数据"
    private val level = if (account.marginKnown && account.equityKnown && account.marginMicros > 0)
        "${account.equityMicros.toDouble().div(account.marginMicros).times(100).toInt()}%" else "—"
    private val floatingKnown = account.equityKnown && account.balanceKnown
    val funds = listOf(
        Triple("余额 USD", if (account.balanceKnown) money(account.balanceMicros) else "—", Color.Unspecified),
        Triple(if (account.equityEstimated) "净值 USD（估算）" else "净值 USD", if (account.equityKnown) money(account.equityMicros) else "—", Color.Unspecified),
    )
    val others = listOf(
        Triple(if (account.equityEstimated) "浮动盈亏（估算）" else "浮动盈亏", if (floatingKnown) money(account.floatingPnlMicros, true) else "—", if (floatingKnown) colors.pnl(account.floatingPnlMicros) else Color.Unspecified),
        Triple("已用保证金", if (account.marginKnown) money(account.marginMicros) else "—", Color.Unspecified),
        Triple("可用保证金", if (account.equityKnown && account.marginKnown) money(account.freeMarginMicros) else "—", Color.Unspecified),
        Triple("保证金比例", level, Color.Unspecified),
    )
}

@Composable
internal fun MainFundsBar(controller: DesktopLayoutController, tablet: Boolean = false, content: @Composable () -> Unit) {
    if (!desktopReview && !tablet) {
        DividerLine()
        Box(Modifier.fillMaxWidth().background(TradingColors.Surface)) { content() }
        return
    }
    val layout by controller.preferences.collectAsState()
    val scope = rememberCoroutineScope()
    if (layout.fundsOpen) DesktopFundsBar("desktop-funds", onFold = {
        controller.setOpen(DesktopPanel.FUNDS, false)
        scope.launch { controller.save() }
    }, content = content)
}

/** The fold action stays visible even if the metrics have to scroll sideways. */
@Composable
internal fun DesktopFundsBar(tag: String, onFold: () -> Unit, content: @Composable () -> Unit) {
    DividerLine()
    Row(Modifier.fillMaxWidth().background(TradingColors.Surface).testTag(tag).padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { content() }
        ActionIcon(AppIcons.ExpandMore, reviewText("收起资金栏", "Collapse funds bar"), "$tag-fold",
            Modifier.size(32.dp), tint = TradingColors.Muted, iconSize = 20.dp, onClick = onFold)
    }
}

/** The compact terminal keeps its scrollable strip; desktop exposes secondary values in a popover. */
@Composable
internal fun AccountStrip(account: AccountSnapshot, modifier: Modifier = Modifier, note: String? = null, connected: Boolean = true, compact: Boolean = false,
    realizedOnly: Boolean = false, apiUsage: StateFlow<ApiUsage>? = null,
    environment: BrokerEnvironment? = null, currency: String = "USD", rithmicUsage: StateFlow<RithmicApiUsage>? = null) {
    val figures = AccountFigures(account, TradingColors)
    if (!compact) {
        DesktopFundsStrip(account, figures, modifier, note, connected, realizedOnly, apiUsage, environment, currency, rithmicUsage)
        return
    }
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Metric(if (realizedOnly) "今日已实现盈亏 USD（券商）" else "今日盈亏 USD（券商）", figures.daily,
            color = figures.dailyColor, valueTag = "daily-pnl-value")
        figures.funds.forEach { (label, value, color) -> Metric(label, value, color = color) }
        DrawdownStrip(account.drawdown, connected)
        if (LocalTabletWorkspace.current) figures.others.first().let { (label, value, color) -> Metric(label, value, color = color) }
        if (apiUsage != null) {
            figures.others.last().let { (label, value, color) -> Metric(label, value, color = color) }
            ApiPercent(apiUsage)
        } else if (rithmicUsage != null) {
            RithmicApiCount(rithmicUsage)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(figures.dailySource, Modifier.testTag("daily-pnl-source"), color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            if (note != null) Text(note, color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

/** Account overview funds and drawdown, grouped for phone and desktop widths. */
@Composable
internal fun AccountSummary(
    account: AccountSnapshot, modifier: Modifier = Modifier, connected: Boolean = true, currency: String = "USD", realizedOnly: Boolean = false,
) {
    val figures = AccountFigures(account, TradingColors)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = MaterialTheme.shapes.large, color = TradingColors.Surface) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Metric(if (account.equityEstimated) "净值 $currency（估算）" else "净值 $currency",
                        figures.funds[1].second, Modifier.weight(1f), valueTag = "overview-equity-$currency")
                    Metric("余额 $currency", figures.funds[0].second, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Metric(if (realizedOnly) "今日已实现盈亏（券商）" else "今日盈亏（券商）", figures.daily, Modifier.weight(1f), figures.dailyColor, "daily-pnl-value")
                    val floating = figures.others.first()
                    Metric(floating.first, floating.second, Modifier.weight(1f), floating.third)
                }
                Text(figures.dailySource, Modifier.testTag("daily-pnl-source"),
                    color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall)
                DividerLine()
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = if (maxWidth < 280.dp) 2 else 3
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        figures.others.drop(1).chunked(columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { (label, value, color) -> Metric(label, value, Modifier.weight(1f), color) }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
        Surface(shape = MaterialTheme.shapes.large, color = TradingColors.Surface) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("回撤与风险", style = MaterialTheme.typography.titleMedium)
                DrawdownSummary(account.drawdown, connected)
            }
        }
    }
}

/** Where the trade list shows each working order: a stop or target on the position or unfilled entry it belongs to, anything else in [rows]. */
internal class TerminalOrders(val onPosition: Map<String, List<PendingOrder>>, val onEntry: Map<String, List<PendingOrder>>, val rows: List<PendingOrder>)

internal fun terminalOrders(account: AccountSnapshot): TerminalOrders {
    val exits = account.orders.filter { it.isProtection }.sortedBy { it.role }
    val onPosition = exits.filter { exit -> account.positions.any { it.id == exit.positionId } }
    val entries = account.orders.filter { it.role == OrderRole.ENTRY }
    // A bracket already protecting the filled part of its entry stays with the position.
    val onEntry = (exits - onPosition.toSet()).mapNotNull { exit -> entries.firstOrNull { exit.id in listOf(it.stopLossOrderId, it.takeProfitOrderId) }?.let { it.id to exit } }
    val placed = (onPosition + onEntry.map { it.second }).toSet()
    return TerminalOrders(onPosition.groupBy { it.positionId!! }, onEntry.groupBy({ it.first }, { it.second }), account.orders - placed)
}

internal enum class ProtectionCheck { MATCH, MISMATCH, UNVERIFIED, NONE }

// Compare only broker-linked, unambiguous working exits. Do not infer links from prices.
internal fun protectionCheck(p: Position, exits: List<PendingOrder>, reliable: Boolean): ProtectionCheck {
    if (!reliable || p.lotsHundredths <= 0 || !p.protectionNote.isNullOrBlank()) return ProtectionCheck.UNVERIFIED
    val stops = exits.filter { it.role == OrderRole.STOP_LOSS }
    val targets = exits.filter { it.role == OrderRole.TAKE_PROFIT }
    if (stops.size > 1 || targets.size > 1 || stops.size + targets.size != exits.size ||
        exits.any { it.positionId != p.id || it.request.symbol != p.symbol || it.request.side == p.side ||
            it.filledLotsHundredths != 0L || it.request.lotsHundredths <= 0 || !it.note.isNullOrBlank() } ||
        exits.map { it.ocoGroup }.distinct().size > 1 ||
        (p.stopLoss != null && stops.isEmpty()) || (p.takeProfit != null && targets.isEmpty()) ||
        (p.stopLossOrderId != null && stops.singleOrNull()?.id != p.stopLossOrderId) ||
        (p.takeProfitOrderId != null && targets.singleOrNull()?.id != p.takeProfitOrderId))
        return ProtectionCheck.UNVERIFIED
    if (exits.isEmpty()) return ProtectionCheck.NONE
    return if (exits.all { it.request.lotsHundredths == p.lotsHundredths }) ProtectionCheck.MATCH
        else ProtectionCheck.MISMATCH
}

@Composable
private fun ProtectionState(check: ProtectionCheck) {
    when (check) {
        ProtectionCheck.NONE -> ReviewLabel(reviewText("无保护","No exits"), TradingColors.Muted)
        ProtectionCheck.UNVERIFIED -> ReviewLabel(reviewText("待核对","Check"), TradingColors.Caution)
        ProtectionCheck.MISMATCH -> ReviewLabel(reviewText("数量不符","Size mismatch"), TradingColors.Caution)
        ProtectionCheck.MATCH -> ReviewLabel(reviewText("数量一致","Size matches"), TradingColors.Profit)
    }
}

@Composable
private fun PositionColumns(values: List<String>, ink: Color, pnlColor: Color, check: ProtectionCheck?,
    actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        values.forEachIndexed { i,value ->
            Text(value, Modifier.weight(if (i == 0 || i == 2 || i == 5) 1.35f else 1f),
                style = if (check == null) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleSmall,
                color = if (i == 5) pnlColor else ink, textAlign = if (i == 0) TextAlign.Start else TextAlign.End)
        }
        Box(Modifier.width(126.dp), contentAlignment = Alignment.Center) {
            if (check == null) Text(reviewText("核对状态","Status"), style = MaterialTheme.typography.labelMedium, color = ink)
            else ProtectionState(check)
        }
        Row(Modifier.width(214.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (check == null) Text(reviewText("操作","Actions"), color = ink, style = MaterialTheme.typography.labelMedium)
            else actions()
        }
    }
}

internal enum class TerminalSection { POSITIONS, ORDERS, EXECUTIONS, CLOSED_TRADES }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TradeTerminal(
    plugin: BrokerPlugin,
    account: AccountSnapshot,
    market: MarketSnapshot,
    selectedPosition: String?,
    compact: Boolean,
    onSelectPosition: (Position) -> Unit,
    onSelectTrade: (ClosedTrade) -> Unit,
    onClose: (Position) -> Unit,
    onProtect: (Position) -> Unit,
    onCancel: (PendingOrder) -> Unit,
    onEditOrder: (PendingOrder) -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onProtectOrder: (PendingOrder) -> Unit = {},
    header: (@Composable () -> Unit)? = null,
    section: TerminalSection? = null,
    historyTrades: List<ClosedTrade> = account.trades,
) {
    val language = LocalLanguage.current
    var expandedTrades by remember(plugin.descriptor.id, account.accountId) { mutableStateOf(emptySet<String>()) }
    val instruments = plugin.instruments.associateBy { it.symbol }
    val listState = key(plugin.descriptor.id, account.accountId) { rememberLazyListState() }
    val colors = TradingColors
    val type = MaterialTheme.typography
    val missing = "合约规格暂不可用，目录恢复后才能操作。"
    val orderGroups = terminalOrders(account)
    BoxWithConstraints(modifier.background(colors.Surface)) {
        val desktop = desktopReview
        val wide = desktop && !compact && maxWidth >= (1080 * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceAtLeast(1f)).dp
        val inlineActions = desktop && !wide && maxWidth >= 520.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceAtLeast(1f)
        val uncertainSymbols = if (desktop) orderGroups.rows.asSequence()
            .filter { it.role == OrderRole.UNRESOLVED || it.isProtection }
            .map { it.request.symbol }.toSet() else emptySet()
        val ticks = LocalFloatingUnit.current == com.unitrading.app.FloatingUnit.TICKS
        LazyColumn(Modifier.fillMaxSize().testTag("trade-terminal"), state = listState) {
            if (header != null) item(key = "header", contentType = "header") { header() }
            if (section == null || section == TerminalSection.POSITIONS) {
            item(key = "section-positions", contentType = "section") { TerminalSectionHeader("持仓", account.positions.size, "terminal-section-positions") }
            if (wide && account.positions.isNotEmpty()) item(key = "position-columns") {
                Box(Modifier.background(colors.Raised).padding(horizontal = 16.dp, vertical = 9.dp)) {
                    PositionColumns(listOf(reviewText("合约","Contract"), reviewText("方向 / 持仓","Side / qty"),
                        reviewText("均价","Entry"), "SL", "TP", if (ticks) "Ticks" else reviewText("浮动盈亏","Open P&L")),
                        colors.Muted, colors.Muted, null)
                }
            }
            if (account.positions.isEmpty()) item(key = "empty-positions") { EmptyState("暂无持仓", "选择品种，在订单面板检查当前环境和账户后提交。", icon = AppIcons.Candlestick) }
            items(account.positions, key = { "position-${it.id}" }, contentType = { "position" }) { p ->
                val instrument = instruments[p.symbol] ?: run { EmptyState(p.symbol, missing); return@items }
                val q = market.quotes[p.symbol]
                val pnl = q?.let { positionPnl(instrument, p, it) }
                val levels = protectionDisplay(instrument, p.side, p.entryPrice)
                val protection = "SL ${levels.price(p.stopLoss)} · TP ${levels.price(p.takeProfit)}"
                val orders = orderGroups.onPosition[p.id].orEmpty()
                val check = if (desktop) protectionCheck(p, orders,
                    market.connected && account.holdingsComplete && p.symbol !in uncertainSymbols)
                    else ProtectionCheck.NONE
                val actions: @Composable RowScope.() -> Unit = {
                    TextButton({ onProtect(p) }, Modifier.testTag("protect-position-${p.id}"), enabled = !busy && plugin.capabilities.modifyProtection && p.protectionEditable) { Text("止损/止盈") }
                    OutlinedButton({ onClose(p) }, enabled = !busy, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("平仓") }
                }
                Column(Modifier.fillMaxWidth().testTag("position-${p.id}")
                    .background(if (selectedPosition == p.id) colors.Selection else if (check == ProtectionCheck.MISMATCH) colors.Caution.copy(alpha = .07f) else Color.Transparent)
                    .clickable { onSelectPosition(p) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (desktop) {
                        fun quantity(role: OrderRole): String {
                            val matches = orders.filter { it.role == role }
                            return when {
                                matches.isEmpty() -> "—"
                                matches.size > 1 -> "×${matches.size}"
                                else -> instrument.formatQuantity(matches.single().request.lotsHundredths) + " " + instrument.quantityUnit
                            }
                        }
                        val positionSize = instrument.formatQuantity(p.lotsHundredths) + " " + instrument.quantityUnit
                        val stop = quantity(OrderRole.STOP_LOSS)
                        val target = quantity(OrderRole.TAKE_PROFIT)
                        val result = if (ticks) com.unitrading.chart.positionTicks(instrument, p, q) else pnl?.let { money(it,true) } ?: "—"
                        if (wide) {
                            PositionColumns(listOf(p.symbol, "${p.side.label()} $positionSize", instrument.formatPrice(p.entryPrice),
                                stop, target, result), colors.Ink, colors.pnl(pnl), check, actions)
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(p.symbol, Modifier.weight(1f), style = type.titleMedium)
                                Text("${p.side.label()}  $positionSize", style = type.titleSmall)
                                if (inlineActions) {
                                    Spacer(Modifier.width(12.dp))
                                    actions()
                                }
                            }
                            Row {
                                Text("${instrument.formatPrice(p.entryPrice)}  ·  #${shortId(p.id)}", Modifier.weight(1f),
                                    color = colors.Muted, style = type.bodySmall)
                                Text(result, color = colors.pnl(pnl), style = type.titleSmall)
                            }
                            if (!inlineActions) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically) { actions() }
                            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                ProtectionState(check)
                                Text("SL  $stop     TP  $target", style = type.bodyMedium)
                            }
                        }
                        if (check == ProtectionCheck.MISMATCH) ReviewNote(reviewText(
                            "持仓 $positionSize，止损 $stop，止盈 $target。请核对券商挂单。",
                            "Position $positionSize, SL $stop, TP $target. Verify working orders with the broker."), colors.Caution)
                        if (orders.isEmpty()) Text(protection, color = colors.Muted, style = type.bodySmall)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusBadge(p.side.label(), if (p.side == Side.BUY) colors.UpText else colors.DownText)
                            Column(Modifier.weight(1f)) {
                                Text("${p.symbol} · ${instrument.formatQuantity(p.lotsHundredths)} ${instrument.quantityUnit}", style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("入场 ${instrument.formatPrice(p.entryPrice)} · #${shortId(p.id)}", color = colors.Muted, style = type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (!compact && orders.isEmpty()) Text(protection, color = colors.Muted, style = type.bodySmall)
                            val result = if (LocalFloatingUnit.current == com.unitrading.app.FloatingUnit.TICKS)
                                com.unitrading.chart.positionTicks(instrument, p, q) else pnl?.let { money(it, true) } ?: "—"
                            Text(result, style = type.titleMedium, color = colors.pnl(pnl))
                            if (!compact) actions()
                        }
                    }
                    if (orders.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        orders.forEach { order ->
                            ProtectionChip(order, instrument, levels, order.request.entryPrice?.let { estimatedExitPnl(instrument, p, order.request.lotsHundredths, it) }, !p.feesKnown, busy, onCancel, onEditOrder)
                        }
                    }
                    (listOfNotNull(p.protectionNote) + orders.mapNotNull { it.note }).distinct().forEach { Text(it, color = colors.Muted, style = type.bodySmall) }
                    if (!desktop && compact) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (orders.isEmpty()) Text(protection, Modifier.weight(1f), color = colors.Muted, style = type.bodySmall) else Spacer(Modifier.weight(1f))
                        actions()
                    }
                }
                DividerLine()
            }
            }
            if (section == null || section == TerminalSection.ORDERS) {
            item(key = "section-orders", contentType = "section") { TerminalSectionHeader("挂单", orderGroups.rows.size, "terminal-section-orders") }
            if (orderGroups.rows.isEmpty()) item(key = "empty-orders") { EmptyState("暂无挂单", "选择限价或突破订单；资金会在触发时重新校验。", icon = AppIcons.ReceiptLong) }
            items(orderGroups.rows, key = { "order-${it.id}" }, contentType = { "order" }) { order ->
                val r = order.request
                val instrument = instruments[r.symbol] ?: run { EmptyState(r.symbol, missing); return@items }
                val brackets = orderGroups.onEntry[order.id].orEmpty()
                val levels = protectionDisplay(instrument, r.side, r.entryPrice)
                Column(Modifier.fillMaxWidth().testTag("pending-order-${order.id}").padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.testTag("order-role-${order.id}")) {
                            StatusBadge(order.role.label(), when (order.role) {
                                OrderRole.STOP_LOSS -> colors.Stop
                                OrderRole.TAKE_PROFIT -> colors.Target
                                OrderRole.UNRESOLVED -> colors.Muted
                                OrderRole.ENTRY -> colors.Accent
                            })
                        }
                        Text("${r.symbol} · ${r.side.label()}${r.kind.label()} · ${instrument.formatQuantity(r.lotsHundredths)} ${instrument.quantityUnit}",
                            Modifier.weight(1f), style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text("${order.role.editLabel()} ${r.entryPrice?.let(instrument::formatPrice)}" +
                        (if (order.role == OrderRole.ENTRY && brackets.isEmpty() && (r.stopLoss != null || r.takeProfit != null))
                            " · SL ${levels.price(r.stopLoss)} · TP ${levels.price(r.takeProfit)}" else "") +
                        (if (plugin.descriptor.environment == BrokerEnvironment.LOCAL_DEMO) " · 未占用保证金" else " · 服务器委托"), color = colors.Muted, style = type.bodySmall)
                    if (brackets.isNotEmpty()) FlowRow(Modifier.padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        brackets.forEach { bracket ->
                            val pnl = r.entryPrice?.let { entry -> bracket.request.entryPrice?.let { exit -> estimatedExitPnl(instrument, r.side, bracket.request.lotsHundredths, entry, exit) } }
                            ProtectionChip(bracket, instrument, levels, pnl, !instrument.estimatesIncludeFees, busy, onCancel, onEditOrder)
                        }
                    }
                    if (order.filledLotsHundredths > 0) Text("已成交 ${instrument.formatQuantity(order.filledLotsHundredths)} ${instrument.quantityUnit}", color = colors.Muted, style = type.bodySmall)
                    (listOfNotNull(order.note) + brackets.mapNotNull { it.note }).distinct().forEach { Text(it, color = colors.Muted, style = type.bodySmall) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ onEditOrder(order) }, enabled = !busy && (order.standaloneEditable || order.editable &&
                            (if (order.isProtection) plugin.capabilities.modifyProtection else plugin.capabilities.modifyPendingOrders)),
                            modifier = Modifier.testTag("edit-order-${order.id}")) { Text(if (order.standaloneEditable) "单独改单" else order.role.editLabel()) }
                        if (order.role == OrderRole.ENTRY && plugin.capabilities.modifyPendingProtection &&
                            (r.stopLoss != null || r.takeProfit != null || plugin.capabilities.addProtection)) {
                            TextButton({ onProtectOrder(order) }, enabled = !busy && order.editable && order.protectionEditable, modifier = Modifier.testTag("protect-order-${order.id}")) { Text("止损/止盈") }
                        }
                        OutlinedButton({ onCancel(order) }, enabled = !busy, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("撤单") }
                    }
                }
                DividerLine()
            }
            }
            if (section == TerminalSection.EXECUTIONS) {
                item(key = "section-executions", contentType = "section") { TerminalSectionHeader("成交", account.executions.size, "terminal-section-executions") }
                if (account.executions.isEmpty()) item(key = "empty-executions") { EmptyState("暂无成交", "券商同步的成交记录会显示在这里。", icon = AppIcons.History) }
                items(account.executions.sortedWith(compareByDescending<Execution> { it.timeMs }.thenBy { it.id }), key = { "execution-${it.id}" }) { fill ->
                    val spec = instruments[fill.symbol]
                    Row(Modifier.fillMaxWidth().testTag("terminal-execution-${fill.id}").padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusBadge(fill.side.label(), if (fill.side == Side.BUY) colors.UpText else colors.DownText)
                        Column(Modifier.weight(1f)) {
                            Text(fill.symbol, style = type.titleSmall)
                            Text(dateTime(fill.timeMs), color = colors.Muted, style = type.bodySmall)
                        }
                        Text(spec?.let { "${it.formatQuantity(fill.lotsHundredths)} ${it.quantityUnit} · ${it.formatPrice(fill.price)}" } ?: "合约规格暂不可用", style = type.bodySmall)
                    }
                    DividerLine()
                }
            }
            if (section == null || section == TerminalSection.CLOSED_TRADES) {
            item(key = "section-history", contentType = "section") { TerminalSectionHeader(if (section == null) "历史" else "平仓记录", historyTrades.size, "terminal-section-history") }
            if (historyTrades.isEmpty()) item(key = "empty-history") { EmptyState("暂无已配对交易", "完成配对后可在这里展开入场和出场明细。", icon = AppIcons.History) }
            items(historyTrades.asReversed(), key = { "trade-${it.id}" }, contentType = { "trade" }) { t ->
                val instrument = instruments[t.symbol] ?: run { EmptyState(t.symbol, missing); return@items }
                val expanded = t.id in expandedTrades
                Row(Modifier.fillMaxWidth().testTag("paired-trade-${t.id}")
                    .semantics { stateDescription = language.render(if (expanded) "已展开" else "已收起") }
                    .clickable(onClickLabel = language.render(if (expanded) "收起成交明细" else "展开成交明细")) {
                        expandedTrades = if (expanded) expandedTrades - t.id else expandedTrades + t.id
                    }.padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (t.directionKnown) StatusBadge(t.side.label(), if (t.side == Side.BUY) colors.UpText else colors.DownText) else StatusBadge("买卖配对", colors.Muted)
                            Text("${t.symbol} · ${instrument.formatQuantity(t.lotsHundredths)} ${instrument.quantityUnit}", style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text("${instrument.formatPrice(t.entryPrice)} ${if (t.directionKnown) "→" else "/"} ${instrument.formatPrice(t.exitPrice)}", color = colors.Muted, style = type.bodySmall)
                        if (compact) Text("${dateTime(t.closedAtMs)} · ${t.reason}", color = colors.Muted, style = type.bodySmall)
                    }
                    if (!compact) Text("${dateTime(t.closedAtMs)}\n${t.reason}", color = colors.Muted, style = type.bodySmall)
                    Column(horizontalAlignment = Alignment.End) {
                        Text(t.netPnlMicros?.let { "${money(it, true)} USD" } ?: t.grossPnlMicros?.let { "毛 ${money(it, true)} USD" } ?: "—", style = type.titleSmall,
                            color = colors.pnl(t.netPnlMicros ?: t.grossPnlMicros))
                        if (t.netPnlMicros == null) Text("费用未知，净盈亏待确认", color = colors.Muted, style = type.bodySmall)
                        if (!t.directionKnown) Text("同时间买卖配对", color = colors.Muted, style = type.bodySmall)
                    }
                    Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, contentDescription = null, tint = colors.Muted)
                }
                if (expanded) {
                    Column(Modifier.fillMaxWidth().testTag("paired-trade-details-${t.id}").background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val exitSide = if (t.side == Side.BUY) Side.SELL else Side.BUY
                        PairedTradeLeg(if (t.directionKnown) "入场 · ${t.side.label()}" else t.side.label(),
                            instrument, t.lotsHundredths, t.entryPrice, t.openedAtMs)
                        PairedTradeLeg(if (t.directionKnown) "出场 · ${exitSide.label()}" else exitSide.label(),
                            instrument, t.lotsHundredths, t.exitPrice, t.closedAtMs)
                        if (!t.directionKnown) Text("买卖成交时间相同，入场和出场顺序未知", color = colors.Muted, style = type.bodySmall)
                        TextButton({ onSelectTrade(t) }, Modifier.testTag("locate-trade-${t.id}")) { Text("定位图表") }
                    }
                }
                DividerLine()
            }
            }
        }
    }
}

/**
 * A stop loss or take profit on the row it belongs to: price, size, the result if it fills ([pnl], [gross] without fees),
 * the button that changes it on its own where it cannot move with its position, and the button that cancels it.
 */
@Composable
internal fun ProtectionChip(order: PendingOrder, instrument: Instrument, levels: ProtectionDisplay, pnl: Long?, gross: Boolean, busy: Boolean, onCancel: (PendingOrder) -> Unit,
    onEdit: (PendingOrder) -> Unit) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val r = order.request
    val stop = order.role == OrderRole.STOP_LOSS
    val filled = if (order.filledLotsHundredths > 0) " · 已成交 ${instrument.formatQuantity(order.filledLotsHundredths)}" else ""
    Surface(Modifier.testTag("pending-order-${order.id}"), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.testTag("order-role-${order.id}")) { StatusBadge(order.role.label(), if (stop) colors.Stop else colors.Target) }
            Text("${r.entryPrice?.let(instrument::formatPrice) ?: "—"} · ${instrument.formatQuantity(r.lotsHundredths)} ${instrument.quantityUnit}$filled",
                modifier = if (desktopReview) Modifier.weight(1f, fill = false) else Modifier,
                style = type.bodySmall, maxLines = if (desktopReview) Int.MAX_VALUE else 1)
            val value = if (levels.ticks) levels.distance(r.entryPrice) else pnl
            Text(if (levels.ticks) com.unitrading.chart.ticksText(value) else resultLabel(pnl, gross),
                color = colors.pnl(value), style = type.bodySmall, maxLines = 1)
            if (order.standaloneEditable) ActionIcon(AppIcons.Edit, "单独修改${if (stop) "止损" else "止盈"} #${shortId(order.id)}", "edit-order-${order.id}",
                Modifier.size(32.dp), enabled = !busy, iconSize = 16.dp) { onEdit(order) }
            ActionIcon(AppIcons.Close, "撤销${if (stop) "止损" else "止盈"} #${shortId(order.id)}", "cancel-order-${order.id}", Modifier.size(32.dp), enabled = !busy,
                tint = MaterialTheme.colorScheme.error, iconSize = 16.dp) { onCancel(order) }
        }
    }
}

@Composable
private fun TerminalSectionHeader(title: String, count: Int, tag: String) {
    Column(Modifier.fillMaxWidth().testTag(tag)) { ListSubheader(title, count = count) }
}

@Composable
internal fun PairedTradeLeg(label: String, instrument: Instrument, quantity: Long, price: Long, timeMs: Long,
    centered: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
        Text("$label   ${instrument.formatQuantity(quantity)} ${instrument.quantityUnit}   ${instrument.formatPrice(price)}", style = MaterialTheme.typography.bodyMedium)
        Text("${dateTime(timeMs)} UTC", color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
    }
}
