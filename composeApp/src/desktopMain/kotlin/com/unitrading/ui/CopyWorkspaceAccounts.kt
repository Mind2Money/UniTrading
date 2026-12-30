package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
    val synced get() = choice?.ready == true && !issue && !paused && delta?.difference == 0L && position?.row?.noStop != true
    fun tag(group: CopyGroup) = if (leader) group.id else "${group.id}-$index"
}

@Composable
internal fun AccountTable(
    g: CopyGroup, view: CopyView, rows: List<WorkspaceAccount>, contracts: List<String>,
    symbol: String?, select: (String) -> Unit, filter: Int, setFilter: (Int) -> Unit, inspect: (CopyAccount) -> Unit,
    toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    val size = LocalCopySizing.current
    val running = view.runningFollowers[g.id].orEmpty()
    val active = g.id in view.active
    val filters = listOf(t("全部账户", "All accounts"), t("待核对", "Review"), t("已暂停", "Paused"),
        t("有持仓", "Open positions"), t("运行中", "Active"), t("持仓差异", "Mismatch"))
    val shown = rows.filter {
        it.leader || when (filter) {
            1 -> it.issue || it.mismatch
            2 -> it.paused || !active
            3 -> (it.position?.net ?: 0L) != 0L
            4 -> active && it.key in running
            5 -> it.mismatch
            else -> true
        }
    }
    Row(Modifier.fillMaxWidth().height(if (size.compact) 49.dp else 56.dp).padding(top = if (size.compact) 3.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(t("账户明细", "Accounts"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        CopyBadge(shown.size.toString(), count = true)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (contracts.isNotEmpty()) Row(Modifier.clip(RoundedCornerShape(7.dp)).background(c.copyRaised)
                .horizontalScroll(rememberScrollState()).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                contracts.forEach { s ->
                    val selected = symbol == s
                    Text(s, Modifier.testTag("copy-compare-$s").clip(RoundedCornerShape(5.dp))
                        .background(if (selected) c.Surface else Color.Transparent)
                        .clickable(role = Role.Tab) { select(s) }.padding(11.dp, 4.dp), lineHeight = 17.sp, fontSize = 12.sp,
                        color = if (selected) c.Accent else c.Muted, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
        FilterMenu("copy-account-filter", filters, filter, change = setFilter)
    }
    val shape = RoundedCornerShape(9.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().clip(shape).border(1.dp, c.copyBorder, shape).testTag("copy-details-${g.id}")) {
        val english = LocalLanguage.current == UiLanguage.ENGLISH
        val width = maxOf(maxWidth, if (english) 827.dp else 702.dp)
        val icons = width >= 816.dp
        val margin = if (width < 900.dp) 10.dp else 18.dp
        Column(Modifier.horizontalScroll(rememberScrollState()).width(width)) {
            Row(Modifier.fillMaxWidth().background(c.copyRaised).height(35.dp).padding(horizontal = margin),
                verticalAlignment = Alignment.CenterVertically) {
                accountHeaders(t, c)
            }
            val state = androidx.compose.foundation.lazy.rememberLazyListState()
            LaunchedEffect(filter, symbol) { state.scrollToItem(0) }
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("copy-account-list"), state = state) {
                if (g.followers.any { it.account in view.disconnects }) item { CopyRecovery(view, g, resume) }
                items(shown, key = { it.key }) { r ->
                    if (!r.leader) HorizontalDivider(color = c.copyLine)
                    AccountLine(g, view, r, icons, margin, symbol, { inspect(r.key) }, toggle)
                }
                if (shown.size == 1 && filter != 0) item {
                    EmptyRow(t("没有符合条件的跟随账户", "No matching followers"))
                }
            }
        }
    }
}

private val widths = listOf(2.92f, 1.42f, .92f, 1.06f, 1.28f, 1.12f, 1.18f, 1.02f)

@Composable
private fun RowScope.accountHeaders(t: CopyWords, c: TradingPalette) {
    listOf(t("账户 / 通道", "Account / channel"), t("余额 (USD)", "Balance (USD)"), t("倍数", "Size"),
        t("目标持仓", "Target"), t("实际持仓", "Position"), t("止损覆盖", "Stop cover"),
        t("状态", "Status"), t("操作", "Action")).forEachIndexed { i, name ->
        Text(name, Modifier.weight(widths[i]).then(if (i == 6) Modifier.padding(start = 8.dp) else Modifier),
            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = c.Muted, textAlign = when (i) {
                0, 6 -> TextAlign.Start
                1, 7 -> TextAlign.End
                else -> TextAlign.Center
            })
    }
}

@Composable
private fun AccountLine(g: CopyGroup, view: CopyView, r: WorkspaceAccount, icons: Boolean, margin: Dp, symbol: String?,
                        show: () -> Unit, toggle: (CopyFollower) -> Unit) {
    val c = TradingColors
    val t = copyWords()
    val size = LocalCopySizing.current
    val f = r.follower
    val tag = r.tag(g)
    val active = g.id in view.active
    val managed = active && !r.paused && (r.leader || r.key in view.runningFollowers[g.id].orEmpty())
    val waiting = symbol != null && (view.waitingRoutes + view.busyRoutes).any {
        it.account == r.key && (it.symbol == symbol || copyDelivery(it.symbol)?.let { id -> id == copyDelivery(symbol) } == true)
    }
    val position = r.position
    val problem = r.choice?.ready != true || r.issue || r.mismatch || position?.row?.noStop == true
    val state = when {
        r.choice?.ready != true -> t("未就绪", "Offline")
        r.paused -> t("已暂停", "Paused")
        r.issue -> t("待核对", "Review")
        !active && g.id in view.preparing -> t("准备中", "Preparing")
        !active -> if (g.id in view.startedGroups) t("已暂停", "Paused") else t("未启动", "Inactive")
        waiting || position == null || !managed -> t("待确认", "Pending")
        position.row?.noStop == true -> t("无止损", "No stop")
        f == null -> t("监听中", "Listening")
        r.mismatch -> t("待核对", "Mismatch")
        r.synced -> t("已同步", "In sync")
        else -> view.followerStatus(t, g, f, r.issue)
    }
    val tone = when {
        problem || waiting || managed && position == null -> c.Caution
        !managed -> c.Muted.copy(alpha = .76f)
        else -> c.Profit
    }
    val ink = if (managed) c.Ink else c.Muted
    val bg = when { r.issue || r.mismatch -> c.Caution.copy(alpha = .06f); r.leader -> c.copyTint; else -> c.Surface }
    Box(Modifier.fillMaxWidth().background(bg)) {
        // Keep the account cells and the pause / resume button separately accessible.
        Box(Modifier.matchParentSize().testTag(if (r.leader) "copy-expand-leader-$tag" else "copy-expand-$tag")
            .clickable(role = Role.Button, onClickLabel = view.label(r.key) + " " + t("账户详情", "Account details"), onClick = show))
        Row(Modifier.fillMaxWidth().heightIn(min = size.row - 1.dp).padding(margin, 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AccountName(view, r, icons, Modifier.weight(widths[0]))
            Text(copyBalance(r.choice?.balanceMicros), Modifier.weight(widths[1]).testTag("copy-balance-$tag"),
                fontSize = size.text, color = ink, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(f?.multiple(t) ?: "—", Modifier.weight(widths[2]), fontSize = size.text, textAlign = TextAlign.Center, color = ink)
            @Composable fun cell(net: Long?, index: Int, id: String, missing: String) {
                val color = when {
                    net == null || net == 0L -> c.Muted
                    index == 4 && r.mismatch -> c.Caution
                    net > 0 -> c.Profit
                    else -> c.Loss
                }
                Column(Modifier.weight(widths[index]), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(net?.positionLabel(t) ?: missing, Modifier.testTag(id), fontSize = size.text, color = color, maxLines = 1,
                        fontWeight = if (net != null && net != 0L) FontWeight.SemiBold else FontWeight.Normal)
                    if (index == 4 && r.mismatch) {
                        val difference = requireNotNull(r.delta).difference
                        Text((if (difference > 0) "+" else "−") + difference.contracts(), color = c.Caution, fontSize = 11.sp)
                    }
                }
            }
            cell(r.delta?.expected, 3, "copy-target-$tag", "—")
            cell(position?.net, 4, "copy-position-$tag", t("未确认", "Unknown"))
            val stop = position?.row?.stopLots
            val coverage = when {
                position == null || position.net == 0L -> "—"
                !managed -> t("自行管理", "Manual")
                stop == null -> t("未确认", "Unknown")
                else -> "${stop.contracts()} / ${position.net.contracts()}"
            }
            val protected = position?.row?.covered == true && position.row.inScope && !r.mismatch
            val shield = when {
                position == null || position.net == 0L || !managed -> c.Muted
                protected -> c.Profit
                else -> c.Caution
            }
            Row(Modifier.weight(widths[5]), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                if (icons && managed && position != null && position.net != 0L && stop != null)
                    Icon(if (protected) CopyGlyph.Shield else CopyGlyph.Warn, null, Modifier.size(15.dp), shield)
                Text(coverage, Modifier.testTag("copy-coverage-$tag"), fontSize = 12.sp, maxLines = 1, color = shield)
            }
            Row(Modifier.weight(widths[6]).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                StatusDot(tone, size = 6.dp)
                Text(state, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (problem || waiting) c.Caution else ink)
            }
            Box(Modifier.weight(widths[7]), contentAlignment = Alignment.CenterEnd) {
                if (f == null || g.needsReview || !active && !f.paused) {
                    CopyButton(t("详情", "Details"), CopyGlyph.Right, "copy-details-action-$tag", tone = c.Accent,
                        height = 30.dp, padding = 4.dp, onClick = show)
                } else CopyButton(if (r.paused) t("恢复", "Resume") else t("暂停", "Pause"),
                    if (r.paused) CopyGlyph.Play else CopyGlyph.Pause, "copy-follower-toggle-$tag",
                    tone = if (r.paused) c.Accent else c.Ink, fill = if (r.paused) c.copyTint else c.Surface,
                    border = if (r.paused) null else c.copyBorder, height = 30.dp, padding = if (icons) 9.dp else 5.dp) { toggle(f) }
            }
        }
    }
}

@Composable
private fun AccountName(view: CopyView, r: WorkspaceAccount, icons: Boolean, modifier: Modifier) {
    val c = TradingColors
    val t = copyWords()
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        if (icons) Box(Modifier.size(31.dp).background(if (r.leader) c.Selection else c.copyRaised, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center) {
            Icon(if (r.leader) CopyGlyph.Crown else CopyGlyph.Link, null, Modifier.size(17.dp), if (r.leader) c.Accent else c.Muted)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(view.label(r.key), Modifier.weight(1f, fill = false), fontSize = if (icons) 13.5.sp else 12.sp, lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold, color = c.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (r.leader) CopyBadge(t("主账户", "Leader"), c.Accent)
                if (r.choice?.live == true) CopyBadge(t("实盘", "LIVE"), c.Loss)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(r.choice.channel(r.key), Modifier.weight(1f, fill = false), color = c.Muted, fontSize = 11.5.sp,
                    maxLines = 1, lineHeight = 16.sp, overflow = TextOverflow.Ellipsis)
                Text(" · •••• ${r.key.account.takeLast(4)}", color = c.Muted, fontSize = 11.5.sp, lineHeight = 16.sp, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun AccountDetails(r: WorkspaceAccount, g: CopyGroup, view: CopyView, latest: () -> CopyView,
                            contracts: List<String>, close: () -> Unit, logs: () -> Unit, toggle: (CopyFollower) -> Unit,
                            details: @Composable () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val name = view.label(r.key)
    TradingFormDialog(onDismissRequest = close,
        title = { Text(name + " · " + if (r.leader) t("主账户", "Leader") else t("跟随账户", "Follower")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).testTag("copy-account-details"),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth().background(c.copyRaised, RoundedCornerShape(9.dp)).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    AccountName(view, r, true, Modifier.weight(1f))
                    CopySwitchAction(g, r.key, r.tag(g), view, latest, Modifier.width(108.dp))
                }
                r.follower?.let { FieldPair(t("复制倍数", "Multiplier"), it.multiple(t)) }
                for (symbol in contracts) {
                    val pos = view.comparedPosition(r.key, symbol)
                    FieldPair(symbol, pos?.net?.positionLabel(t) ?: t("未确认", "Unknown"))
                    pos?.prices?.let { prices ->
                        FieldPair(t("止损 / 止盈", "Stop / target"), "${prices.stop ?: "—"} / ${prices.target ?: "—"}")
                    }
                }
                HorizontalDivider(color = c.copyBorder)
                details()
                if (r.follower != null) Text(t("跟随账户的独立交易风控已锁定，移出复制组后才可设置。",
                    "Independent risk rules remain locked until the follower is removed."), fontSize = 12.sp, color = c.Muted)
                if (r.paused || g.id !in view.active) {
                    Text(t("已暂停，已有持仓和委托需自行管理。", "Paused. Manage existing positions and orders manually."),
                        color = c.Caution, fontSize = 13.sp)
                    if (r.follower != null && !r.paused && !g.needsReview)
                        TextButton({ close(); toggle(r.follower) }, Modifier.testTag("copy-follower-toggle-${r.tag(g)}")) {
                            Text(t("单独暂停此账户", "Pause this follower"))
                        }
                }
            }
        },
        confirmButton = { DialogActionButton(logs, Modifier.testTag("copy-account-events")) { Text(t("查看账户日志", "Account activity")) } },
        dismissButton = { DialogCancelButton(close, Modifier.testTag("copy-account-close")) { Text(t("关闭", "Close")) } })
}

@Composable
private fun FieldPair(title: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.weight(1f), color = TradingColors.Muted, fontSize = 13.sp)
        Text(value, color = TradingColors.Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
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
