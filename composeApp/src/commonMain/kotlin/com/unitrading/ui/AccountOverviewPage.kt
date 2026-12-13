package com.unitrading.ui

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
    onRename: (AliasEdit) -> Unit = {},
) {
    val brokers by registry.state.collectAsState()
    val catalog by key(plugin) { plugin.catalog.collectAsState() }
    val names = LocalAccountAliases.current
    var loginMenu by remember(plugin) { mutableStateOf(false) }
    var childMenu by remember(plugin) { mutableStateOf(false) }
    val pickerShape = RoundedCornerShape(7.dp)
    val pickerColors = ButtonDefaults.textButtonColors(
        containerColor = if (emphasize) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
        contentColor = if (emphasize) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary)
    val pickerBorder = if (emphasize) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, pickerShape) else Modifier
    Row(modifier.heightIn(min = if (dense) 40.dp else 56.dp).guideAnchor(GuideTarget.ACCOUNT), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            TextButton({ loginMenu = true }, Modifier.fillMaxWidth().then(pickerBorder).testTag("quick-login-picker"), enabled = enabled && allowLoginSwitch,
                shape = pickerShape, colors = pickerColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = if (emphasize) 3.dp else 6.dp)) {
                if (inline) {
                    Text(inlineLoginLabel, style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Spacer(Modifier.width(4.dp))
                    androidx.compose.material3.Text(names.login(plugin.descriptor), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                    if (!dense || emphasize) Text("登录账户", style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    androidx.compose.material3.Text(names.login(plugin.descriptor), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Normal)
                }
                Icon(if (allowLoginSwitch) AppIcons.ExpandMore else AppIcons.Lock,
                    if (allowLoginSwitch) null else "主账户由主窗口切换", Modifier.size(18.dp))
            }
            DropdownMenu(loginMenu && enabled && allowLoginSwitch, { loginMenu = false }) {
                brokers.forEach { broker ->
                    val descriptor = broker.descriptor
                    val label = names.login(descriptor)
                    DropdownMenuItem(text = { Column {
                        Text(label)
                        Text(listOfNotNull(descriptor.name.takeIf { it != label }, descriptor.environment.label).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                    } }, onClick = { loginMenu = false; onBroker(descriptor.id) },
                        modifier = Modifier.testTag("quick-login-${descriptor.id}"),
                        trailingIcon = { Row(verticalAlignment = Alignment.CenterVertically) {
                            if (broker === plugin) Icon(AppIcons.Check, "当前登录")
                            if (aliases != null) RenameButton("修改 $label 的别名", "rename-login-${descriptor.id}") {
                                loginMenu = false
                                onRename(AliasEdit("登录账户别名", descriptor.name, aliases.aliases.value.logins[descriptor.id],
                                    { aliases.setLogin(descriptor.id, it) }, { aliases.error.value }))
                            }
                        } })
                }
            }
        }
        if (!emphasize) Box(Modifier.width(1.dp).height(24.dp).background(TradingColors.Border))
        Box(Modifier.weight(1f)) {
            TextButton({ childMenu = true }, Modifier.fillMaxWidth().then(pickerBorder).testTag("quick-account-picker"), enabled = enabled && catalog.accounts.isNotEmpty(),
                shape = pickerShape, colors = pickerColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = if (emphasize) 3.dp else 6.dp)) {
                if (inline) {
                    Text("子账户", style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Spacer(Modifier.width(4.dp))
                    Text(catalog.accounts.firstOrNull { it.id == accountId }?.let { names.account(plugin.descriptor.id, it) } ?: "选择子账户",
                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                    if (!dense || emphasize) Text("交易子账户", style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
                    Text(catalog.accounts.firstOrNull { it.id == accountId }?.let { names.account(plugin.descriptor.id, it) } ?: "选择子账户", maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Normal)
                }
                Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp))
            }
            DropdownMenu(childMenu && enabled, { childMenu = false }) {
                catalog.accounts.forEach { child ->
                    val label = names.account(plugin.descriptor.id, child)
                    DropdownMenuItem(text = { Column {
                        Text(label)
                        Text(listOfNotNull(child.name.takeIf { it != label }, child.id, child.currency, "只读".takeIf { child.readOnly }).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                    } }, onClick = { childMenu = false; onAccount(child.id) }, modifier = Modifier.testTag("quick-account-${child.id}"),
                        trailingIcon = { Row(verticalAlignment = Alignment.CenterVertically) {
                            if (child.id == accountId) Icon(AppIcons.Check, "当前交易子账户")
                            if (aliases != null) RenameButton("修改 $label 的别名", "rename-account-${child.id}") {
                                childMenu = false
                                onRename(AliasEdit("交易子账户别名", child.name, aliases.aliases.value.accounts[plugin.descriptor.id]?.get(child.id),
                                    { aliases.setAccount(plugin.descriptor.id, child.id, it) }, { aliases.error.value }))
                            }
                        } })
                }
            }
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
