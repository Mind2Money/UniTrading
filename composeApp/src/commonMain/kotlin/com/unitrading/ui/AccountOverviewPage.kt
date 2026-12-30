package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.AccountAliasesController
import com.unitrading.app.overviewTotals
import com.unitrading.app.HyperpropChartBroker
import com.unitrading.broker.*

/**
 * Two explicit levels: login connection, then the child used by the order ticket. Both show the user's aliases; with
 * [aliases] every row of the two menus also has a button that renames it.
 */
@Composable
internal fun AccountContextBar(
    registry: BrokerRegistry, plugin: BrokerPlugin, accountId: String,
    onBroker: (String) -> Unit, onAccount: (String) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, dense: Boolean = false,
    aliases: AccountAliasesController? = null,
    emphasize: Boolean = false, inline: Boolean = false, inlineLoginLabel: String = "登录", allowLoginSwitch: Boolean = true,
    onRename: (AliasEdit) -> Unit = {}, phone: Boolean = false,
) {
    val brokers by registry.state.collectAsState()
    val catalog by key(plugin) { plugin.catalog.collectAsState() }
    val names = LocalAccountAliases.current
    var loginMenu by remember(plugin) { mutableStateOf(false) }
    var childMenu by remember(plugin) { mutableStateOf(false) }
    val pickerShape = RoundedCornerShape(7.dp)
    val pickerColors = ButtonDefaults.textButtonColors(
        containerColor = if (emphasize) TradingColors.Surface else Color.Transparent,
        contentColor = if (emphasize) TradingColors.Ink else MaterialTheme.colorScheme.primary)
    val pickerBorder = if (emphasize) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, pickerShape) else Modifier
    Row(modifier.heightIn(min = if (dense) 40.dp else if (phone) 48.dp else 56.dp).guideAnchor(GuideTarget.ACCOUNT), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            TextButton({ loginMenu = true }, Modifier.fillMaxWidth().then(pickerBorder).testTag("quick-login-picker"), enabled = enabled && allowLoginSwitch,
                shape = pickerShape, colors = pickerColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = if (phone) 1.dp else if (emphasize) 3.dp else 6.dp)) {
                if (inline) {
                    Text(inlineLoginLabel, style = if (phone) MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp) else MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Spacer(Modifier.width(4.dp))
                    androidx.compose.material3.Text(names.login(plugin.descriptor), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                    if (!dense || emphasize) Text("登录账户", style = if (phone) MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp) else MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    androidx.compose.material3.Text(names.login(plugin.descriptor), maxLines = 1, overflow = TextOverflow.Ellipsis, style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                        fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Normal)
                }
                Icon(if (allowLoginSwitch) AppIcons.ExpandMore else AppIcons.Lock,
                    if (allowLoginSwitch) null else "主账户由主窗口切换", Modifier.size(18.dp))
            }
            DropdownMenu(loginMenu && enabled && allowLoginSwitch, { loginMenu = false },
                Modifier.width(310.dp).heightIn(max = 460.dp).testTag("quick-login-menu"),
                shape = RoundedCornerShape(12.dp), containerColor = TradingColors.Surface, tonalElevation = 0.dp,
                shadowElevation = 8.dp, border = BorderStroke(1.dp, TradingColors.Border)) {
                LoginChoices(brokers, plugin, aliases, { loginMenu = false }, onBroker, onRename)
            }
        }
        if (!emphasize) Box(Modifier.width(1.dp).height(24.dp).background(TradingColors.Border))
        Box(Modifier.weight(1f)) {
            TextButton({ childMenu = true }, Modifier.fillMaxWidth().then(pickerBorder).testTag("quick-account-picker"), enabled = enabled && catalog.accounts.isNotEmpty(),
                shape = pickerShape, colors = pickerColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = if (phone) 1.dp else if (emphasize) 3.dp else 6.dp)) {
                if (inline) {
                    Text("子账户", style = if (phone) MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp) else MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Spacer(Modifier.width(4.dp))
                    Text(catalog.accounts.firstOrNull { it.id == accountId }?.let { names.account(plugin.descriptor.id, it) } ?: "选择子账户",
                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                    if (!dense || emphasize) Text("交易子账户", style = if (phone) MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp) else MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Text(catalog.accounts.firstOrNull { it.id == accountId }?.let { names.account(plugin.descriptor.id, it) } ?: "选择子账户", maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                        fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Normal)
                }
                Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp))
            }
            DropdownMenu(childMenu && enabled, { childMenu = false },
                Modifier.width(if (phone) 304.dp else 370.dp).heightIn(max = if (phone) 358.dp else 460.dp).testTag("quick-account-menu"),
                shape = RoundedCornerShape(12.dp), containerColor = TradingColors.Surface, tonalElevation = 0.dp,
                shadowElevation = 8.dp, border = BorderStroke(1.dp, TradingColors.Border)) {
                AccountChoices(catalog.accounts, plugin, accountId, aliases, { childMenu = false }, onAccount, onRename, phone)
            }
        }
    }
}

/** The pencil and the selector are siblings. Editing a different alias must not switch the trading account. */
@Composable
private fun AccountChoiceRow(
    tag: String, label: String, detail: String, active: Boolean, currentLabel: String,
    onSelect: () -> Unit, edit: @Composable () -> Unit,
) {
    val colors = TradingColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(7.dp))
            .background(if (hovered || (active && workspaceMenus)) colors.Selection else Color.Transparent)
            .testTag(tag).semantics { selected = active }
            .clickable(source, null, role = Role.Button, onClick = onSelect)
            .heightIn(min = 48.dp).padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                androidx.compose.material3.Text(label, style = MaterialTheme.typography.titleSmall, color = colors.Ink)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.Muted)
            }
            if (active) Icon(AppIcons.Check, currentLabel, Modifier.size(18.dp), tint = colors.Ink)
            else Spacer(Modifier.width(18.dp))
        }
        edit()
    }
}

@Composable
internal fun LoginChoices(
    brokers: List<BrokerPlugin>, plugin: BrokerPlugin, aliases: AccountAliasesController?,
    close: () -> Unit, onBroker: (String) -> Unit, onRename: (AliasEdit) -> Unit,
) {
    val names = LocalAccountAliases.current
    brokers.forEachIndexed { index, broker ->
        val descriptor = broker.descriptor
        val label = names.login(descriptor)
        if (index > 0) DividerLine(Modifier.padding(horizontal = 15.dp))
        AccountChoiceRow("quick-login-${descriptor.id}", label,
            listOfNotNull(descriptor.name.takeIf { it != label }, descriptor.environment.label).joinToString(" · "),
            broker === plugin, "当前登录", { close(); onBroker(descriptor.id) }) {
            if (aliases != null) RenameButton("修改 $label 的别名", "rename-login-${descriptor.id}") {
                close()
                onRename(AliasEdit("登录账户别名", descriptor.name, aliases.aliases.value.logins[descriptor.id],
                    { aliases.setLogin(descriptor.id, it) }, { aliases.error.value }))
            }
        }
    }
}

internal data class PickerBalance(val amount: String, val positions: Int?, val orders: Int?)

internal fun pickerBalance(snapshot: AccountSnapshot?, child: AccountInfo, connected: Boolean): PickerBalance {
    val data = snapshot?.takeIf { connected && it.accountId == child.id }
    val amount = if (data?.balanceKnown == true) money(data.balanceMicros) else "—"
    val known = data?.takeIf { it.holdingsComplete }
    return PickerBalance(amount, known?.positions?.count { it.lotsHundredths != 0L }, known?.orders?.size)
}

@Composable
private fun ChildSummary(plugin: BrokerPlugin, child: AccountInfo, label: String, active: Boolean, phone: Boolean,
    connected: Boolean, onSelect: () -> Unit) {
    // Both broker adapters expose existing StateFlows. Never request a balance or start a watch here.
    val session = remember(plugin, child) { runCatching { plugin.openSession(child.id) }.getOrNull() }
    val snapshot = session?.state?.collectAsState()?.value
    val state = pickerBalance(snapshot, child, connected)
    val colors = TradingColors
    val big = if (phone) 13.sp else 14.sp
    val small = if (phone) 11.sp else 12.sp
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp))
        .background(if (active || hovered) colors.Selection else Color.Transparent)
        .testTag("quick-account-${child.id}").semantics { selected = active }
        .clickable(source, null, role = Role.Button, onClick = onSelect)
        .heightIn(min = if (phone) 48.dp else 53.dp).padding(horizontal = 8.dp, vertical = if (phone) 4.dp else 6.dp),
        verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (active) Icon(AppIcons.Check, "当前交易子账户", Modifier.size(15.dp), tint = colors.Accent)
            androidx.compose.material3.Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.Ink, fontWeight = FontWeight.SemiBold, fontSize = big, lineHeight = 18.sp)
            androidx.compose.material3.Text("${state.amount} ${child.currency}", fontSize = big, lineHeight = 18.sp,
                color = colors.Ink, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("account-balance-${child.id}"))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            val detail = listOfNotNull("只读".takeIf { child.readOnly }, child.id, child.name.takeIf { it != label }).joinToString(" · ")
            Text(detail, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = small, lineHeight = 16.sp, color = colors.Muted)
            if (state.positions == null || state.orders == null)
                Text("待同步", fontSize = small, lineHeight = 16.sp, color = colors.Muted)
            else if (state.positions == 0 && state.orders == 0)
                Text("空仓 · 无挂单", fontSize = small, lineHeight = 16.sp, color = colors.Muted)
            else for ((text, count, tint) in listOf(Triple("持仓", state.positions, colors.Up), Triple("挂单", state.orders, colors.Accent))) {
                if (count > 0) Text("$text $count", fontSize = small, lineHeight = 16.sp, color = tint,
                    modifier = Modifier.background(tint.copy(alpha = .09f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp))
            }
        }
    }
}

@Composable
internal fun AccountChoices(
    accounts: List<AccountInfo>, plugin: BrokerPlugin, accountId: String, aliases: AccountAliasesController?,
    close: () -> Unit, onAccount: (String) -> Unit, onRename: (AliasEdit) -> Unit, phone: Boolean = false,
) {
    val names = LocalAccountAliases.current
    val login = plugin.descriptor.id
    val market by plugin.market.collectAsState()
    val connected by remember(plugin) { derivedStateOf { market.connected && market.tradingReady } }
    val desktop = !phone && desktopReview
    var query by remember(login) { mutableStateOf("") }
    if (desktop) Box(Modifier.padding(9.dp)) {
        PanelSearch(query, reviewText("搜索别名或账号尾号", "Alias or account number"), "account-search") { query = it }
    }
    val visible = if (!desktop || query.isBlank()) accounts else accounts.filter { child ->
        listOf(names.account(login, child), child.name, child.id).any { it.contains(query.trim(), ignoreCase = true) }
    }
    if (desktop && visible.isEmpty()) Text(reviewText("没有匹配的子账户", "No matching accounts"), Modifier.padding(14.dp))
    visible.forEachIndexed { index, child ->
        val label = names.account(login, child)
        if (index > 0) DividerLine(Modifier.padding(horizontal = 15.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                ChildSummary(plugin, child, label, child.id == accountId, phone, connected) { close(); onAccount(child.id) }
            }
            if (aliases != null) RenameButton("修改 $label 的别名", "rename-account-${child.id}") {
                close()
                onRename(AliasEdit("交易子账户别名", child.name, aliases.aliases.value.accounts[login]?.get(child.id),
                    { aliases.setAccount(login, child.id, it) }, { aliases.error.value }))
            }
        }
    }
    LocalCommunity.current?.takeIf { aliases != null && it.aliasSync != null }?.let { community ->
        DividerLine()
        AliasActions(phone) { request ->
            close()
            community.aliasRequest = request
        }
    }
}

/**
 * The trading child's funds, drawdown and the net result of its closed [trades], and the way to its positions and
 * orders. [trades] is the list the analytics page counts (the broker's snapshot with the trades cached on this
 * device), so both pages show the same total.
 */
@Composable
internal fun AccountOverviewPage(
    plugin: BrokerPlugin, account: AccountInfo, snapshot: AccountSnapshot, trades: List<ClosedTrade>, market: MarketSnapshot,
    onOpenTrading: () -> Unit, modifier: Modifier = Modifier, busy: Boolean = false,
) {
    val totals = remember(snapshot, trades) { overviewTotals(snapshot.copy(trades = trades)) }
    val names = LocalAccountAliases.current
    val accountName = names.account(plugin.descriptor.id, account)
    val colors = TradingColors
    BoxWithConstraints(modifier.background(colors.Shell).testTag("account-overview")) {
        val wide = maxWidth >= 760.dp
        val inset = if (wide) 28.dp else 16.dp
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = inset, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "heading") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("账户总览", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                    Text("${names.login(plugin.descriptor)} · $accountName", color = colors.Muted, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        EnvironmentBadge(plugin.descriptor.environment)
                        Text(if (market.connected) "已连接 · 显示当前快照" else "连接已断开 · 显示最后快照",
                            color = if (market.connected) colors.Muted else colors.Caution, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            item(key = "summary") {
                AccountSummary(snapshot, connected = market.connected, currency = account.currency, realizedOnly = plugin is HyperpropChartBroker)
            }
            if (plugin is HyperpropChartBroker) item(key = "hyperprop-details") {
                HyperpropAccountDetailsCard(plugin, account.id)
            }
            // Every card has the summary's shape and inset, and a titled one its title in the style of "回撤与风险".
            item(key = "history") {
                Surface(shape = MaterialTheme.shapes.large, color = colors.Surface) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("已加载历史净盈亏", style = MaterialTheme.typography.titleMedium)
                        Text(totals.realizedMicros?.let { money(it, true) } ?: "—", Modifier.testTag("overview-realized"),
                            style = MaterialTheme.typography.titleSmall, color = colors.pnl(totals.realizedMicros), maxLines = 1)
                        // As on the analytics page, the total adds up the known results and the note names the trades left out.
                        // With none known there is no total, and nothing for the others to be counted beside.
                        if (totals.unknownClosed > 0) Text("${if (totals.knownClosed > 0) "另有 " else ""}${totals.unknownClosed} 笔净盈亏待确认，未计入。",
                            Modifier.testTag("overview-unknown-closed"),
                            style = MaterialTheme.typography.bodySmall, color = colors.Caution)
                    }
                }
            }
            item(key = "child") {
                Surface(shape = MaterialTheme.shapes.large, color = colors.Surface) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            androidx.compose.material3.Text(accountName, style = MaterialTheme.typography.titleMedium)
                            if (accountName != account.name) Text(account.name, color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                            Text("持仓 ${snapshot.positions.size} · 挂单 ${snapshot.orders.size} · ${account.currency}", color = colors.Muted,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        TextButton(onOpenTrading, enabled = !busy, modifier = Modifier.testTag("overview-open-${account.id}")) { Text("查看交易") }
                    }
                }
            }
        }
    }
}
