package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import java.time.LocalDate
import java.time.ZoneId

private val outline = RoundedCornerShape(10.dp)

@Composable
internal fun CopyWorkspaceDialog(logs: Boolean, dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(20.dp).widthIn(max = if (logs) 840.dp else 680.dp)
            .heightIn(max = 780.dp).fillMaxSize(), shape = MaterialTheme.shapes.large,
            color = TradingColors.Surface, contentColor = TradingColors.Ink, border = BorderStroke(1.dp, TradingColors.Border)) {
            content()
        }
    }
}

private fun CopyView.label(key: CopyAccount) =
    accounts.firstOrNull { it.account == key }?.alias?.takeIf(String::isNotBlank) ?: key.account

@Composable
internal fun CopyWorkspace(
    view: CopyView, selected: CopyGroup?, flagged: Set<String>, choose: (String) -> Unit,
    create: () -> Unit, logs: () -> Unit, switch: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit,
) {
    val c = TradingColors
    val t = copyWords()
    val type = MaterialTheme.typography
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().testTag("copy-workspace")) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.width(212.dp).fillMaxHeight().padding(horizontal = 10.dp).testTag("copy-groups")) {
                Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(t("复制组", "Groups"), style = type.titleMedium, fontWeight = FontWeight.Bold)
                    StatusBadge(view.groups.size.toString(), c.Muted)
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(31.dp).clip(RoundedCornerShape(7.dp)).background(c.Brand)
                        .testTag("copy-new").clickable(role = Role.Button, onClick = create), contentAlignment = Alignment.Center) {
                        Icon(AppIcons.Add, t("新建复制组", "New copy group"), Modifier.size(20.dp), Color.White)
                    }
                }
                CopyMenuSearch("copy-groups", query, t("搜索组名或合约", "Group or contract")) { query = it }
                val groups = view.groups.filter { g ->
                    val q = query.trim()
                    g.name.contains(q, true) || view.trialSetups[g.id]?.scope.orEmpty().any { it.contains(q, true) } ||
                        view.bound[g.master].orEmpty().any { it.contains(q, true) }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    items(groups, key = { it.id }) { g ->
                        val active = selected?.id == g.id
                        val symbol = view.trialSetups[g.id]?.symbol ?: view.bound[g.master]?.sorted()?.firstOrNull()
                        val ink = if (active) c.Accent else c.Ink
                        val marker = when { g.id in flagged -> c.Caution; g.id in view.active -> c.Profit; else -> c.Muted }
                        Row(Modifier.fillMaxWidth().clip(outline)
                            .background(if (active) c.Selection.copy(alpha = .6f) else c.Surface)
                            .border(1.dp, if (active) c.Accent.copy(alpha = .3f) else Color.Transparent, outline)
                            .clickable { choose(g.id) }.testTag("copy-select-${g.id}").padding(10.dp, 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(34.dp).background(if (active) c.Selection else c.Raised, outline),
                                contentAlignment = Alignment.Center) {
                                if (symbol == null) Icon(AppIcons.CopyTrading, null, Modifier.size(17.dp), ink)
                                else Text((copyDelivery(symbol)?.dropLast(5) ?: symbol).take(3),
                                    style = type.labelMedium, color = ink, fontWeight = FontWeight.Bold)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(g.name, style = type.titleSmall, color = ink, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val n = g.followers.size
                                Text((symbol?.let { "$it · " } ?: "") + t("$n 个跟随", "$n followers"),
                                    style = type.labelSmall, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            StatusDot(marker, size = 7.dp)
                        }
                    }
                    if (groups.isEmpty() && query.isNotBlank()) item {
                        Text(t("没有匹配的复制组", "No matching groups"), Modifier.padding(10.dp), color = c.Muted, style = type.bodySmall)
                    }
                }
                if (switch != null) TextButton(switch, Modifier.height(34.dp).testTag("copy-open-leaders")) {
                    Icon(AppIcons.CopyTrading, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(t("切换主账户", "Switch leader"))
                }
                TextButton(logs, Modifier.height(34.dp).testTag("copy-log-toggle")) {
                    Icon(AppIcons.History, null, Modifier.size(17.dp), c.Muted)
                    Spacer(Modifier.width(7.dp))
                    Text(t("日志与提醒", "Logs & alerts"), color = c.Muted)
                }
                ModalHelpButton("16-01", "copy-guide", t("复制交易指南", "Copy trading guide"), t("复制交易指南", "Copy trading guide"))
                Column(Modifier.padding(4.dp, 10.dp).fillMaxWidth().background(c.Caution.copy(alpha = .095f), outline)
                    .padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(AppIcons.ErrorOutline, null, Modifier.size(15.dp), c.Caution)
                        Text(t("测试阶段", "In testing"), color = c.Caution, style = type.labelMedium, fontWeight = FontWeight.Bold)
                    }
                    Text(t("请使用模拟账户测试，请勿使用实盘账户。", "Use demo accounts only. Avoid live accounts."),
                        color = c.Caution, style = type.bodySmall)
                }
            }
            VerticalDivider(color = c.Border)
            Column(Modifier.weight(1f).fillMaxHeight()) {
                content()
                if (selected == null) Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(AppIcons.CopyTrading, null, Modifier.size(42.dp), c.Accent)
                    Spacer(Modifier.height(18.dp))
                    Text(t("让其他账户跟随主账户", "Follow a leader account"), style = type.titleLarge)
                    Text(t("连接 TDV 或 Rithmic 账户，在启动时确认合约与额度。",
                        "Connect TDV or Rithmic accounts. Review contracts and limits at start."),
                        Modifier.padding(16.dp), style = type.bodyMedium, color = c.Muted)
                    Button(create, Modifier.testTag("copy-first-group"), colors = brandButtonColors(), shape = MaterialTheme.shapes.small) {
                        Text(t("新建复制组", "Create a group"))
                    }
                }
            }
        }
        DividerLine()
        Row(Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusDot(if (view.active.isEmpty()) c.Muted else c.Profit, size = 7.dp)
            Text(t("${view.active.size} 组运行中", "${view.active.size} active groups"), color = c.Muted, style = type.labelSmall)
            if (view.archiveError) Text(t("日志保存失败", "Log save failed"), color = c.Loss, style = type.labelSmall)
            Spacer(Modifier.weight(1f))
            Text(t("关闭标签页后继续复制，暂停不会撤单或平仓。", "Closing the tab keeps copying. Pausing leaves orders and positions."),
                color = c.Muted, style = type.labelSmall)
        }
    }
}

@Composable
internal fun CopyGroupWorkspace(
    g: CopyGroup, view: CopyView, latest: () -> CopyView, status: String, tint: Color, issues: Set<CopyAccount>,
    edit: () -> Unit, delete: () -> Unit, toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit,
    actions: @Composable () -> Unit, details: @Composable (CopyAccount, CopyFollower?) -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    val setup = view.trialSetups[g.id]
    val contracts = remember(g, setup, view.bound, view.books) {
        (setup?.scope.orEmpty() + view.comparisonSymbols(g)).distinctBy { copyDelivery(it) ?: it }
    }
    val events = remember(g.id, view.events) { view.events.filter { it.group == g.id } }
    val active = g.id in view.active
    var full by remember { mutableStateOf(false) }
    var limits by remember { mutableStateOf(false) }
    var delivery by remember { mutableStateOf<String?>(null) }
    val symbol = contracts.firstOrNull { it == delivery } ?: contracts.firstOrNull()
    BoxWithConstraints(Modifier.fillMaxSize().testTag("copy-group-${g.id}")) {
        val room = maxWidth >= 960.dp
        val showMetrics = maxHeight >= 510.dp
        val pad = if (room) 22.dp else 12.dp
        val height = (maxHeight * .28f).coerceIn(155.dp, 325.dp)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(pad, 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(g.name, Modifier.weight(1f, fill = false), style = type.titleLarge, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        StatusBadge(status, tint)
                        if (!active && g.id !in view.preparing) {
                            ActionIcon(AppIcons.Edit, t("编辑复制组", "Edit group"), "copy-edit-${g.id}", Modifier.size(28.dp),
                                tint = c.Muted, iconSize = 17.dp, onClick = edit)
                            ActionIcon(AppIcons.Delete, t("删除复制组", "Delete group"), "copy-delete-${g.id}", Modifier.size(28.dp),
                                tint = c.Muted, iconSize = 17.dp, onClick = delete)
                        }
                    }
                    val scope = setup?.scope?.joinToString(" / ") ?: t("启动时选约", "Select at start")
                    Text("$scope   ·   ${t.mode()}   ·   " + t("止盈止损跟随价格", "Follow stop and target prices"),
                        style = type.bodySmall, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!g.needsReview) actions()
            }
            if (g.needsReview) actions()
            if (!full) {
                Column(Modifier.weight(1f).padding(horizontal = pad)) {
                    if (showMetrics) CopyMetrics(g, view, events, room) { limits = true }
                    else TextButton({ limits = true }) { Text(t("查看整组额度", "Group limits")) }
                    AccountTable(g, view, latest, issues, contracts, symbol, { delivery = it }, toggle, resume, details)
                }
                Spacer(Modifier.fillMaxWidth().padding(top = 12.dp).height(5.dp).background(c.Raised))
            }
            val region = if (full) Modifier.weight(1f) else Modifier.height(height)
            CopyHistory(g, view, events, contracts, full, { full = !full }, region.fillMaxWidth().padding(horizontal = pad))
        }
    }
    if (limits) TradingFormDialog(onDismissRequest = { limits = false }, title = { Text(t("整组额度", "Group limits")) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { CopyLimitSummary(g, view) } },
        confirmButton = { DialogActionButton({ limits = false }) { Text(t("关闭", "Close")) } })
}

private fun Long.contracts() = toBigDecimal().movePointLeft(2).abs().stripTrailingZeros().toPlainString()

@Composable
private fun CopyMetrics(g: CopyGroup, view: CopyView, events: List<CopyEvent>, roomy: Boolean, limits: () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    val leader = view.accounts.singleOrNull { it.account == g.master }
    val n = if (g.id in view.active) view.runningFollowers[g.id]?.size else 0
    val paused = g.followers.count { it.paused }
    val today = LocalDate.now()
    val recent = remember(events, today) {
        val since = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        events.filter { it.at >= since }
    }
    val stats = remember(recent) { recent.copyStats() }
    val samples = remember(recent) { recent.asSequence().filter { it.action != CopyOperation.REPAIR }
        .mapNotNull { it.receipt?.takeIf { r -> r.cumulative == r.requested }?.latencyMs }.take(28).toList().asReversed() }
    val cap = view.limits[g.id]
    val setup = view.trialSetups[g.id]
    val shared = setup?.scope?.any { isCopyMicro(it) } == true && setup.scope.size > 1
    val used = cap?.let { it.held.toLong() + it.working + it.pending }
    val total = cap?.let { if (shared) it.usageDetail?.pool ?: it.microMax * 100L else it.max * 100L }
    val unit = if (shared || setup?.symbol?.let(::isCopyMicro) == true) "Micro" else t("张", "contracts")
    val binding = cap?.limiting?.joinToString(" / ") { view.label(it) }
    @Composable fun RowScope.metric(title: String, value: String, note: String, weight: Float, click: (() -> Unit)? = null,
                                   chart: @Composable () -> Unit = {}) {
        Column(Modifier.weight(weight).then(if (click != null) Modifier.clickable(onClick = click) else Modifier)
            .padding(horizontal = if (roomy) 17.dp else 9.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, style = type.labelMedium, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (click != null) Icon(AppIcons.Info, null, Modifier.size(13.dp), c.Muted)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(value, Modifier.weight(1f, fill = false), style = if (roomy) type.titleLarge else type.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (roomy) chart()
            }
            Text(note, style = type.bodySmall, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Row(Modifier.fillMaxWidth().border(1.dp, c.Border, outline).padding(vertical = 3.dp).testTag("copy-metrics"),
        verticalAlignment = Alignment.CenterVertically) {
        metric(t("主账户余额  USD", "Leader balance  USD"), copyBalance(leader?.balanceMicros), view.label(g.master), 1.12f)
        VerticalDivider(Modifier.height(62.dp), color = c.Border)
        metric(t("跟随账户", "Followers"), "${n ?: "—"} / ${g.followers.size}", t("$paused 个已暂停", "$paused paused"), .85f)
        VerticalDivider(Modifier.height(62.dp), color = c.Border)
        metric(t("整组占用 · $unit", "Used · $unit"), if (used == null || total == null) "—" else "$used / ${total.contracts()}",
            if (binding.isNullOrEmpty()) t("查看额度明细", "View limits") else t("$binding 限制", "Bound by $binding"), 1.15f, limits) {
            if (total != null && total > 0 && used != null) {
                Spacer(Modifier.width(12.dp))
                LinearProgressIndicator(progress = { (used * 100f / total).coerceIn(0f, 1f) },
                    modifier = Modifier.width(60.dp).height(6.dp), color = c.Accent, trackColor = c.Raised)
            }
        }
        VerticalDivider(Modifier.height(62.dp), color = c.Border)
        metric(t("平均复制耗时", "Mean latency"), stats.mean?.let { "$it ms" } ?: "—",
            t("今日完整回报 ${stats.samples} 笔", "${stats.samples} completed today"), 1f) {
            if (samples.size >= 2) Canvas(Modifier.padding(start = 12.dp).width(62.dp).height(24.dp)) {
                val min = samples.min()
                val span = (samples.max() - min).coerceAtLeast(1)
                fun point(i: Int) = Offset(size.width * i / samples.lastIndex, size.height * (1f - (samples[i] - min).toFloat() / span))
                for (i in 1..samples.lastIndex) drawLine(c.Profit, point(i - 1), point(i), 1.4.dp.toPx())
            }
        }
    }
}

@Composable
private fun AccountTable(
    g: CopyGroup, view: CopyView, latest: () -> CopyView, issues: Set<CopyAccount>, contracts: List<String>,
    symbol: String?, select: (String) -> Unit, toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit,
    details: @Composable (CopyAccount, CopyFollower?) -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    var filter by remember { mutableIntStateOf(0) }
    val filters = listOf(t("全部账户", "All accounts"), t("待核对", "Review"), t("已暂停", "Paused"), t("有持仓", "Open positions"))
    val accounts = listOf(g.master) + g.followers.map { it.account }
    val positions = accounts.associateWith { view.comparedPosition(it, symbol) }
    val rows = accounts.indices.filter { i ->
        when (filter) {
            1 -> accounts[i] in issues
            2 -> i > 0 && g.followers[i - 1].paused
            3 -> positions[accounts[i]]?.net?.let { it != 0L } == true
            else -> true
        }
    }
    Row(Modifier.fillMaxWidth().height(53.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(t("账户明细", "Accounts"), style = type.titleSmall, fontWeight = FontWeight.Bold)
        StatusBadge(rows.size.toString(), c.Muted)
        ComparisonContracts(contracts, symbol, Modifier.weight(1f), select)
        FilterMenu("copy-account-filter", filters, filter) { filter = it }
    }
    BoxWithConstraints(Modifier.fillMaxSize().clip(outline).border(1.dp, c.Border, outline).testTag("copy-details-${g.id}")) {
        val width = maxOf(maxWidth, if (LocalCopyAccountSelection.current == null) 780.dp else 868.dp)
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Column(Modifier.width(width).fillMaxHeight()) {
                val picker = LocalCopyAccountSelection.current != null
                Row(Modifier.fillMaxWidth().background(c.Raised).height(34.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    @Composable fun label(s: String, weight: Float, align: TextAlign = TextAlign.Center) {
                        Text(s, Modifier.weight(weight), color = c.Muted, textAlign = align, style = type.labelSmall, maxLines = 1)
                    }
                    label(t("账户 / 通道", "Account / connection"), 2.3f, TextAlign.Start)
                    label(t("余额 (USD)", "Balance (USD)"), 1.36f, TextAlign.End)
                    label(t("倍数", "Size"), .76f)
                    label(t("目标持仓", "Target"), 1f)
                    label(t("实际持仓", "Position"), 1f)
                    label(t("止损覆盖", "Stop cover"), 1f)
                    label(t("状态", "Status"), 1.06f)
                    Text(t("操作", "Actions"), Modifier.width(if (picker) 170.dp else 68.dp), textAlign = TextAlign.End,
                        style = type.labelSmall, color = c.Muted)
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("copy-account-list")) {
                    if (g.followers.any { it.account in view.disconnects }) item { CopyRecovery(view, g, resume) }
                    items(rows, key = { accounts[it] }) { i ->
                        val account = accounts[i]
                        val f = if (i == 0) null else g.followers[i - 1]
                        val tag = if (f == null) g.id else "${g.id}-${i - 1}"
                        val issue = account in issues
                        val a = view.accounts.singleOrNull { it.account == account }
                        val pos = positions[account]
                        val delta = if (f != null && symbol != null && pos != null) view.difference(g, f, symbol) else null
                        val paused = f?.paused == true
                        val inactive = g.id !in view.active
                        val alert = issue || delta?.let { it.difference != 0L } == true
                        val tone = when {
                            alert || pos?.row?.noStop == true -> c.Caution
                            inactive || paused || pos == null -> c.Muted
                            else -> c.Profit
                        }
                        val state = when {
                            a?.ready != true -> t("未就绪", "Offline")
                            paused -> t("已暂停", "Paused")
                            issue -> t("待核对", "Review")
                            pos?.row?.noStop == true -> t("无止损", "No stop")
                            f == null -> if (inactive) t("未运行", "Inactive") else t("监听中", "Listening")
                            delta?.difference == 0L -> t("已同步", "In sync")
                            delta != null -> t("有偏差", "Mismatch")
                            else -> view.followerStatus(t, g, f, issue)
                        }
                        var expanded by remember(account, issue) { mutableStateOf(issue) }
                        val bg = when {
                            alert -> c.Caution.copy(alpha = .055f)
                            f == null -> c.Accent.copy(alpha = .052f)
                            else -> c.Surface
                        }
                        Row(Modifier.fillMaxWidth().background(bg).heightIn(min = 62.dp).padding(12.dp, 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(2.3f).testTag(if (f == null) "copy-expand-leader-$tag" else "copy-expand-$tag")
                                .clickable(role = Role.Button, onClickLabel = t("账户详情", "Account details")) { expanded = !expanded },
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight, null, Modifier.size(16.dp), c.Muted)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(view.label(account), Modifier.weight(1f, fill = false), style = type.labelLarge,
                                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (f == null) StatusBadge(t("主账户", "Leader"), c.Accent)
                                        if (a?.live == true) StatusBadge(t("实盘", "LIVE"), c.Loss)
                                    }
                                    val login = a?.login?.takeIf { it.isNotBlank() } ?: account.broker
                                    Text("$login · •••• ${account.account.takeLast(4)}", style = type.labelSmall,
                                        color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Text(copyBalance(a?.balanceMicros), Modifier.weight(1.36f).testTag("copy-balance-$tag"), style = type.bodySmall,
                                color = if (paused) c.Muted else c.Ink, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(f?.multiple(t) ?: "—", Modifier.weight(.76f), style = type.bodySmall, textAlign = TextAlign.Center)
                            @Composable fun size(net: Long?, id: String, missing: String) {
                                val label = when {
                                    net == null -> missing
                                    net > 0 -> t("多 ${net.contracts()}", "Long ${net.contracts()}")
                                    net < 0 -> t("空 ${net.contracts()}", "Short ${net.contracts()}")
                                    else -> t("空仓", "Flat")
                                }
                                val color = when { net == null || net == 0L -> c.Muted; net > 0 -> c.Profit; else -> c.Loss }
                                Text(label, Modifier.weight(1f).testTag(id), style = type.labelMedium, color = color,
                                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
                            }
                            size(delta?.expected, "copy-target-$tag", "—")
                            size(pos?.net, "copy-position-$tag", t("未确认", "Unknown"))
                            val stop = pos?.row?.stopLots
                            val coverage = when {
                                pos == null || pos.net == 0L -> "—"
                                stop == null -> t("未确认", "Unknown")
                                else -> "${stop.contracts()} / ${pos.net.contracts()}"
                            }
                            Text(coverage, Modifier.weight(1f).testTag("copy-coverage-$tag"), style = type.labelMedium, textAlign = TextAlign.Center,
                                color = when { pos == null || pos.net == 0L -> c.Muted; pos.row?.covered == true -> c.Profit; else -> c.Caution })
                            Row(Modifier.weight(1.06f), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
                                StatusDot(tone, size = 6.dp)
                                Text(state, style = type.labelMedium, color = if (alert) c.Caution else c.Ink)
                            }
                            CopySwitchAction(g, account, tag, view, latest, Modifier.width(102.dp))
                            Box(Modifier.width(68.dp), contentAlignment = Alignment.CenterEnd) {
                                if (f == null || g.needsReview) TextButton({ expanded = !expanded }, contentPadding = PaddingValues(4.dp)) {
                                    Text(if (expanded) t("收起", "Less") else t("详情", "Details"), style = type.labelMedium)
                                } else OutlinedButton({ toggle(f) }, Modifier.height(31.dp).testTag("copy-follower-toggle-$tag"),
                                    contentPadding = PaddingValues(horizontal = 6.dp), shape = MaterialTheme.shapes.small,
                                    border = BorderStroke(1.dp, c.Border)) {
                                    Icon(if (paused) AppIcons.PlayArrow else AppIcons.Pause, null, Modifier.size(14.dp),
                                        tint = if (paused) c.Accent else c.Muted)
                                    Text(if (paused) t("恢复", "Resume") else t("暂停", "Pause"), style = type.labelMedium,
                                        color = if (paused) c.Accent else c.Ink)
                                }
                            }
                        }
                        if (expanded) details(account, f)
                        DividerLine()
                    }
                    if (rows.isEmpty()) item { EmptyRow(t("没有匹配的账户", "No matching accounts")) }
                }
            }
        }
    }
}

@Composable
private fun FilterMenu(tag: String, labels: List<String>, selected: Int, change: (Int) -> Unit) {
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, Modifier.height(30.dp).testTag(tag), shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, c.Border), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(labels[selected], style = MaterialTheme.typography.labelMedium, color = c.Muted)
            Icon(AppIcons.ExpandMore, null, Modifier.size(15.dp), c.Muted)
        }
        DropdownMenu(open, { open = false }) {
            labels.forEachIndexed { i, label ->
                DropdownMenuItem({ Text(label) }, { change(i); open = false }, Modifier.testTag("$tag-$i"))
            }
        }
    }
}

@Composable
private fun EmptyRow(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(20.dp), style = MaterialTheme.typography.bodySmall,
        color = TradingColors.Muted, textAlign = TextAlign.Center)
}

@Composable
private fun CopyHistory(
    g: CopyGroup, view: CopyView, events: List<CopyEvent>, contracts: List<String>, full: Boolean,
    expand: () -> Unit, modifier: Modifier,
) {
    val c = TradingColors
    val type = MaterialTheme.typography
    val t = copyWords()
    var tab by remember { mutableIntStateOf(0) }
    var filter by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<CopyEvent?>(null) }
    val rows = remember(events, filter) {
        when (filter) {
            1 -> events.filter { it.issue }
            2 -> events.filter { it.kind == CopyEventKind.FILL }
            else -> events
        }
    }
    Column(modifier.testTag("copy-history")) {
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            val pages = listOf(t("复制日志", "Activity"), t("合约持仓", "Positions"), t("执行统计", "Execution"))
            pages.forEachIndexed { i, name ->
                Box(Modifier.fillMaxHeight().testTag("copy-section-$i").clickable(role = Role.Tab) { tab = i },
                    contentAlignment = Alignment.Center) {
                    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(name, style = type.labelLarge, color = if (tab == i) c.Accent else c.Muted,
                            fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal)
                        if (i == 0) StatusBadge(rows.size.toString(), if (tab == i) c.Accent else c.Muted)
                    }
                    if (tab == i) HorizontalDivider(Modifier.align(Alignment.BottomCenter).width(46.dp), 2.dp, c.Accent)
                }
            }
            Spacer(Modifier.weight(1f))
            if (tab == 0) {
                FilterMenu("copy-log-filter", listOf(t("全部日志", "All events"), t("仅异常", "Issues"), t("仅成交", "Fills")),
                    filter) { filter = it }
                DesktopCopyExportRow({ emptyList() }, { rows }, compact = true)
            }
            ActionIcon(if (full) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                if (full) t("收起", "Restore") else t("展开", "Expand"), "copy-expand-history", Modifier.size(30.dp),
                tint = c.Muted, iconSize = 18.dp, onClick = expand)
        }
        DividerLine()
        when (tab) {
            0 -> {
                @Composable fun line(values: List<String>, event: CopyEvent? = null, index: Int = 0) {
                    val ink = if (event == null) c.Muted else c.Ink
                    val style = if (event == null) type.labelSmall else type.bodySmall
                    val widths = listOf(1.2f, 1.28f, .92f, 1.2f, .75f, 1.1f, .85f, 1.55f)
                    Row(Modifier.fillMaxWidth().height(if (event == null) 31.dp else 38.dp)
                        .then(if (event != null) Modifier.testTag("copy-event-$index").clickable { detail = event } else Modifier),
                        verticalAlignment = Alignment.CenterVertically) {
                        values.forEachIndexed { i, field ->
                            val tone = when {
                                i == 7 && event?.issue == true -> c.Caution
                                i == 7 && event?.kind == CopyEventKind.FILL -> c.Profit
                                i == 0 -> c.Muted
                                else -> ink
                            }
                            Text(field, Modifier.weight(widths[i]).padding(horizontal = 4.dp), style = style, color = tone,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = if (i in 4..6) TextAlign.Center else TextAlign.Start)
                        }
                        Text(if (event != null) t("详情", "Details") else "", Modifier.width(44.dp), style = type.labelSmall,
                            color = c.Accent, textAlign = TextAlign.End)
                    }
                    DividerLine()
                }
                line(listOf(t("本地时间", "Local time"), t("账户", "Account"), t("合约", "Contract"), t("操作", "Action"),
                    t("数量", "Qty"), t("成交价", "Fill price"), t("耗时", "Latency"), t("结果", "Result")))
                if (rows.isEmpty()) EmptyRow(t("暂无符合条件的本组日志", "No matching events in this group"))
                else key(filter) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(rows.size) { i ->
                            val e = rows[i]
                            val receipt = e.receipt
                            val result = when (e.kind) {
                                CopyEventKind.REVIEW -> t("待核对", "Review")
                                CopyEventKind.DISCONNECT -> t("连接中断", "Disconnected")
                                CopyEventKind.SKIP -> t("已跳过", "Skipped")
                                CopyEventKind.INTENT -> t("操作请求", "Requested")
                                CopyEventKind.INFO -> e.message
                                CopyEventKind.FILL -> when {
                                    receipt == null -> t("成交", "Fill")
                                    receipt.cumulative < receipt.requested -> t("部分成交", "Partial")
                                    else -> t("已成交", "Filled")
                                }
                            }
                            line(listOf(e.at.localCopyTime().substringAfter(' '), e.account?.let { view.label(it) } ?: "—",
                                e.symbol ?: "—", e.action?.label(t) ?: e.channel ?: "—", receipt?.quantity?.contracts() ?: "—",
                                receipt?.fillPrice ?: "—",
                                receipt?.latencyMs?.let { "$it ms" } ?: "—", result), e, i)
                        }
                    }
                }
            }
            1 -> Column(Modifier.verticalScroll(rememberScrollState())) { CopyOrderDetails(g, view, contracts) }
            2 -> Column(Modifier.verticalScroll(rememberScrollState())) {
                CopyHealthHeader(view, g, initiallyExpanded = true)
                if (!g.needsReview) CopyGroupDetails(g, view)
            }
        }
    }
    detail?.let { event ->
        TradingFormDialog(onDismissRequest = { detail = null }, title = { Text(t("复制日志详情", "Event details")) },
            text = {
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text(event.at.localCopyTime(), style = type.labelMedium, color = c.Muted)
                        event.account?.let { Text("${view.label(it)} · ${it.broker} · ${it.account}") }
                        Text(event.message)
                        event.masterFill?.let { Text(t("主成交 $it", "Leader fill $it")) }
                        event.receipt?.let { r ->
                            r.fillPrice?.let { Text(t("成交价 $it", "Fill price $it")) }
                            r.driftTicks?.let { ticks ->
                                val value = String.format(java.util.Locale.ROOT, "%+.2f", ticks)
                                Text(t("成交滑点 $value 跳（正值为不利）", "Slippage $value ticks (+ adverse)"))
                            }
                            Text(t("跟随成交 ${r.childFill} · 委托 ${r.orderId}", "Follower fill ${r.childFill} · Order ${r.orderId}"))
                            Text(t("累计 ${r.cumulative.contracts()} / ${r.requested.contracts()} 张",
                                "Filled ${r.cumulative.contracts()} / ${r.requested.contracts()}"))
                            Text(t("试算 ${r.quotaMs} ms · 排队 ${r.queueMs} ms · 确认 ${r.ackMs} ms · 成交 ${r.fillMs} ms",
                                "Limit ${r.quotaMs} ms · Queue ${r.queueMs} ms · Ack ${r.ackMs} ms · Fill ${r.fillMs} ms"))
                        }
                    }
                }
            }, confirmButton = { DialogActionButton({ detail = null }) { Text(t("关闭", "Close")) } })
    }
}
