package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*

internal data class WorkspaceAccount(
    val key: CopyAccount, val follower: CopyFollower?, val index: Int, val choice: CopyChoice?,
    val position: ComparedPosition?, val delta: CopyDifference?, val issue: Boolean,
) {
    val leader get() = follower == null
    val paused get() = follower?.paused == true
    val mismatch get() = delta != null && delta.difference != 0L
    val needsCheck get() = issue || mismatch || choice?.ready != true || position?.row?.noStop == true
    val synced get() = choice?.ready == true && !issue && !paused && delta?.difference == 0L && position?.row?.noStop != true
    fun tag(group: CopyGroup) = if (leader) group.id else "${group.id}-$index"
}

@Composable
internal fun AccountDetails(r: WorkspaceAccount, g: CopyGroup, view: CopyView, latest: () -> CopyView,
                            contracts: List<String>, close: () -> Unit, logs: () -> Unit, toggle: (CopyFollower) -> Unit,
                            orders: (() -> Unit)? = null, details: @Composable () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val p = LocalWorkbenchPalette.current
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Row(Modifier.fillMaxSize()) {
            Spacer(Modifier.weight(1f).fillMaxHeight().clickable(onClick = close))
            Column(Modifier.width(520.dp).fillMaxHeight().background(p.paper).testTag("copy-account-details")) {
                Row(Modifier.fillMaxWidth().padding(22.dp, 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("账户详情", "Account details"), Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Box(Modifier.size(30.dp).testTag("copy-account-close")
                        .clickable(role = Role.Button, onClickLabel = t("关闭", "Close"), onClick = close),
                        contentAlignment = Alignment.Center) { WorkbenchIcon("close", p.sub, 18.dp) }
                }
                HorizontalDivider(color = p.rule)
                val scroll = rememberScrollState()
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            AccountName(view, r, Modifier.weight(1f), font = 16.sp)
                            CopySwitchAction(g, r.key, r.tag(g), view, latest, Modifier.width(108.dp))
                        }
                        AccountSummary(g, r, view, contracts)
                        HorizontalDivider(color = p.rule)
                        details()
                        val recent = remember(view.events, g.id, r.key) {
                            view.events.asSequence().filter { it.group == g.id && it.account == r.key }.take(5).toList()
                        }
                        if (recent.isNotEmpty()) {
                            Text(t("最近事件", "Recent activity"), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            recent.forEach { event ->
                                Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    StatusDot(if (event.issue) p.amber else p.blue, Modifier.padding(top = 6.dp), size = 7.dp)
                                    Text(event.line, color = if (event.issue) p.amber else p.sub, fontSize = 12.sp, lineHeight = 18.sp)
                                }
                            }
                        }
                        if (r.follower != null) Text(t("跟随账户的独立交易风控已锁定，移出复制组后才可设置。",
                            "Independent risk rules remain locked until the follower is removed."), fontSize = 12.sp, color = c.Muted)
                        if (r.paused || g.id !in view.active) {
                            Text(t("已暂停，已有持仓和委托需自行管理。", "Paused. Manage existing positions and orders manually."),
                                color = c.Caution, fontSize = 13.sp)
                        }
                    }
                    if (scroll.canScrollForward || scroll.canScrollBackward) VerticalScrollbar(rememberScrollbarAdapter(scroll),
                        Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(7.dp))
                }
                HorizontalDivider(color = p.rule)
                Row(Modifier.fillMaxWidth().padding(22.dp, 16.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.End)) {
                    if (orders != null) WorkbenchButton(t("关联订单", "Orders"), "layers", "copy-account-orders", onClick = orders)
                    val f = r.follower
                    if (f != null && !g.needsReview && g.id !in view.preparing) {
                        WorkbenchButton(if (f.paused) t("恢复跟单", "Resume") else t("暂停跟单", "Pause"),
                            if (f.paused) "play" else "pause", "copy-account-toggle-${r.tag(g)}") {
                            close()
                            toggle(f)
                        }
                    }
                    WorkbenchButton(t("账户日志", "Account activity"), "log", "copy-account-events", primary = true, onClick = logs)
                }
            }
        }
    }
}

@Composable
private fun AccountSummary(g: CopyGroup, r: WorkspaceAccount, view: CopyView, contracts: List<String>) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val pnl = view.pnl[r.key]
    @Composable fun card(title: String, content: @Composable ColumnScope.() -> Unit) {
        Text(title, Modifier.padding(top = 8.dp), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = p.ink)
        Column(Modifier.fillMaxWidth().background(p.soft, RoundedCornerShape(9.dp)).padding(18.dp, 17.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp), content = content)
    }
    card(t("账户盈亏 · USD", "Account P&L · USD")) {
        CopySettingPair({
            SettingValueLabel(t("余额", "Balance"), copyBalance(r.choice?.balanceMicros))
        }, {
            SettingValueLabel(t("今日盈亏", "Today's P&L"), workbenchMoney(pnl?.total), p.tone(pnl?.total))
        })
        CopySettingPair({
            SettingValueLabel(t("已实现盈亏", "Realized P&L"), workbenchMoney(pnl?.realized), p.tone(pnl?.realized))
        }, {
            SettingValueLabel(t("浮动盈亏", "Open P&L"), workbenchMoney(pnl?.floating), p.tone(pnl?.floating))
        })
    }
    for (symbol in contracts) {
        val pos = view.comparedPosition(r.key, symbol)
        val expected = if (r.leader) pos?.net else if (pos == null) null
            else r.follower?.let { view.difference(g, it, symbol)?.expected }
        val multiple = r.follower?.let { "  ·  " + it.multiple(t) }.orEmpty()
        card(symbol + t(" 持仓", " position") + multiple) {
            CopySettingPair({
                SettingValueLabel(t("当前持仓", "Position"), pos?.net?.positionLabel(t) ?: t("未确认", "Unknown"))
            }, {
                SettingValueLabel(t("目标持仓", "Target"), expected?.positionLabel(t) ?: "—")
            })
            if (pos != null && pos.net != 0L) {
                CopySettingPair({
                    SettingValueLabel(t("开仓均价", "Average entry"), pos.prices?.entry ?: "—")
                }, {
                    SettingValueLabel(t("最新价", "Last trade"), pos.prices?.last ?: "—")
                })
                CopySettingPair({
                    SettingValueLabel(t("止损", "Stop loss"), pos.prices?.stop ?: "—")
                }, {
                    SettingValueLabel(t("止盈", "Take profit"), pos.prices?.target ?: "—")
                })
            }
        }
    }
}

@Composable
private fun SettingValueLabel(name: String, value: String, color: Color = TradingColors.Ink) {
    Text(name, color = TradingColors.Muted, fontSize = 12.sp, lineHeight = 17.sp)
    Text(value, Modifier.padding(top = 6.dp), fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = color)
}

@Composable
internal fun CopySettingPair(first: @Composable ColumnScope.() -> Unit, second: @Composable ColumnScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Column(Modifier.weight(1f), content = first)
        Column(Modifier.weight(1f), content = second)
    }
}

@Composable
private fun SettingValue(label: String, value: String) {
    val c = TradingColors
    Text(label, color = c.Muted, fontSize = 12.sp, lineHeight = 17.sp)
    Spacer(Modifier.height(6.dp))
    Box(Modifier.fillMaxWidth().heightIn(min = 39.dp).border(1.dp, c.copyBorder, RoundedCornerShape(7.dp))
        .padding(11.dp, 8.dp), contentAlignment = Alignment.CenterStart) {
        Text(value, fontSize = 13.sp, color = c.Ink)
    }
}

@Composable
internal fun CopySettingScope(setup: CopyTrialSetup?, editing: Boolean) {
    val t = copyWords()
    val ratios = setup?.ratios?.values.orEmpty().distinct()
    val whenReady = t("启动时确认", "Confirm at start")
    CopySettingPair({
        SettingValue(if (editing && setup != null) t("上次合约范围", "Previous contracts") else t("合约范围", "Contracts"),
            setup?.scope?.joinToString(" / ") ?: whenReady)
    }, {
        SettingValue(if (editing && setup != null) t("上次额度换算", "Previous conversion") else t("额度换算", "Limit conversion"),
            when {
                setup == null -> whenReady
                setup.scope.size < 2 -> t("单一合约", "Single contract")
                ratios.size == 1 -> "1 Mini = ${ratios.single()} Micro"
                else -> t("各账户单独设置", "Per account")
            })
    })
}

@Composable
internal fun GroupSettings(g: CopyGroup, view: CopyView, close: () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val setup = view.trialSetups[g.id]
    val mixedRatios = setup != null && setup.ratios.values.distinct().size > 1
    val accounts = view.accounts.associateBy { it.account }
    val leader = accounts[g.master]
    val weights = listOf(1.5f, 1f, .8f, 1.1f)
    CopyWorkspaceDialog(false, close) {
        Column(Modifier.fillMaxSize().testTag("copy-view-settings")) {
            Row(Modifier.fillMaxWidth().height(57.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("复制组设置", "Group settings"), Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                ActionIcon(AppIcons.Close, t("关闭", "Close"), "copy-config-close", Modifier.size(30.dp), iconSize = 17.dp, onClick = close)
            }
            HorizontalDivider(color = c.copyBorder)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(22.dp, 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CopySettingPair({ SettingValue(t("复制组名称", "Group name"), g.name) }, {
                    SettingValue(t("主账户", "Leader"), view.label(g.master) + " · " + leader.channel(g.master) + (setup?.ratios?.get(g.master)?.takeIf { mixedRatios }?.let { " · 1 Mini = $it Micro" } ?: "") +
                        if (leader?.live == true) t(" · 实盘", " · LIVE") else "")
                })
                CopySettingScope(setup, false)
                CopySettingPair({ SettingValue(t("最大延迟 (ms)", "Max delay (ms)"), g.maxDelayMs.toString()) }, {
                    SettingValue(t("最大价格偏离 (跳)", "Max drift (ticks)"), g.maxDriftTicks.toString())
                })
                Text(t("仅在主账户成交后复制，按同月、同规格跟随。止盈止损跟随主账户价格。",
                    "Copy only fills, matching expiry and contract size. Stops and targets follow the leader’s prices."),
                    Modifier.fillMaxWidth().background(c.copyTint, RoundedCornerShape(7.dp)).padding(12.dp), fontSize = 12.sp, color = c.Accent)
                Text(t.stopRule(g.requireStop), color = if (g.requireStop) c.Muted else c.Caution, fontSize = 12.sp, lineHeight = 17.sp)
                Column {
                    Text(t("跟随账户", "Followers"), Modifier.padding(bottom = 6.dp), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().background(c.copyRaised).padding(10.dp, 7.dp)) {
                        listOf(t("账户", "Account"), t("余额 (USD)", "Balance (USD)"), t("倍数", "Size"), t("账户额度", "Account limit"))
                            .forEachIndexed { i, title ->
                                Text(title, Modifier.weight(weights[i]), fontSize = 12.sp, color = c.Muted,
                                    textAlign = if (i == 0) TextAlign.Start else TextAlign.End)
                            }
                    }
                    g.followers.forEach { f ->
                        val key = f.account
                        val choice = accounts[key]
                        val ratio = setup?.ratios?.get(key)?.takeIf { mixedRatios }
                        val cap = view.capacities[key]?.takeIf { it.valid }
                        Row(Modifier.padding(10.dp, 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(weights[0])) {
                                Text(view.label(key) + if (choice?.live == true) t(" · 实盘", " · LIVE") else "", fontSize = 13.sp)
                                Text(choice.channel(key) + " · " + key.account.takeLast(4), fontSize = 11.sp, color = c.Muted)
                            }
                            Text(copyBalance(choice?.balanceMicros), Modifier.weight(weights[1]), fontSize = 13.sp, textAlign = TextAlign.End)
                            Column(Modifier.weight(weights[2]), horizontalAlignment = Alignment.End) {
                                Text(f.multiple(t), fontSize = 13.sp)
                                if (f.paused) Text(t("已暂停", "Paused"), fontSize = 11.sp, color = c.Muted)
                            }
                            Column(Modifier.weight(weights[3]), horizontalAlignment = Alignment.End) {
                                Text(if (cap == null) "—" else capacityText(cap), fontSize = 13.sp)
                                if (ratio != null) Text("1 Mini = $ratio Micro", fontSize = 11.sp, color = c.Muted)
                            }
                        }
                        HorizontalDivider(color = c.copyLine)
                    }
                }
            }
            Text(t("当前仅可查看。请先暂停复制组，核对仓位和挂单，再修改配置。",
                "Read only. Pause the group and check positions and orders before editing."),
                Modifier.fillMaxWidth().padding(22.dp, 12.dp).background(c.Caution.copy(alpha = .075f), RoundedCornerShape(8.dp))
                    .padding(12.dp), color = c.Caution, fontSize = 12.sp)
            HorizontalDivider(color = c.copyBorder)
            Row(Modifier.fillMaxWidth().padding(20.dp, 12.dp), horizontalArrangement = Arrangement.End) {
                DialogActionButton(close) { Text(t("知道了", "Done")) }
            }
        }
    }
}
