package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*

private class AccountGrid(val size: CopySizing, width: Dp) {
    val tight = width < 970.dp
    val gutter = when {
        size.width <= 920.dp -> 13
        size.width <= 1320.dp -> 16
        size.width >= 1580.dp -> 24
        else -> 20
    }.dp
    val row = size.row
    val title = if (size.height <= 850.dp) 48.dp else 56.dp
    val header = if (size.height <= 850.dp) 32.dp else 36.dp
    val font = when { tight -> 13.sp; size.width >= 1580.dp -> 14.sp; else -> 13.5.sp }
    val check = gutter + 18.dp
    val action = maxOf(width * .14f, if (size.english) 184.dp else if (tight) 118.dp else 134.dp)
    val body = maxOf(width - action, if (size.english) 940.dp else 754.dp)
    val overflow = body + action > width + .01.dp
    val nameInset = if (size.width <= 1320.dp) 11.dp else 14.dp
    val numInset = when { tight -> 4.dp; size.width <= 1320.dp -> 8.dp; else -> 12.dp }
}

// Keep the action column in view when the rest of the table needs to scroll.
@Composable
private fun AccountGrid.Line(scroll: ScrollState, height: Dp, modifier: Modifier = Modifier,
                             actions: @Composable () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().height(height), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(scroll).width(body).fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically, content = content)
        Box(Modifier.width(action).padding(end = gutter), contentAlignment = Alignment.CenterEnd) { actions() }
    }
}

@Composable
internal fun AccountTable(
    g: CopyGroup, view: CopyView, rows: List<WorkspaceAccount>, contracts: List<String>,
    symbol: String?, select: (String) -> Unit, filter: Int, setFilter: (Int) -> Unit, inspect: (CopyAccount) -> Unit,
    toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit, edit: () -> Unit,
    activity: (CopyAccount, Boolean) -> Unit,
) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val active = g.id in view.active
    val running = view.runningFollowers[g.id].orEmpty()
    val shown = rows.filter { r ->
        r.leader || when (filter) {
            1 -> r.needsCheck
            2 -> r.paused || !active
            3 -> (r.position?.net ?: 0L) != 0L
            4 -> active && r.key in running
            5 -> r.mismatch
            else -> true
        }
    }
    val visible = shown.filterNot { it.leader }.mapTo(linkedSetOf()) { it.key }
    var picks by remember(g.id, g.members(), symbol, filter) { mutableStateOf(emptySet<CopyAccount>()) }
    val selected = picks.intersect(visible)
    // A live filter can drop rows. Never apply a later action to a hidden account.
    if (picks != selected) SideEffect { picks = selected }
    var review by remember(g.id, g.members(), symbol, filter) { mutableStateOf<AccountReview?>(null) }
    val locked = active || g.id in view.preparing
    val configure = {
        if (locked) review = AccountReview(AccountTask.EDIT, emptySet())
        else edit()
    }
    val state = rememberLazyListState()
    val scroll = rememberScrollState()
    LaunchedEffect(filter, symbol) { state.scrollToItem(0) }
    val shape = RoundedCornerShape(size.radius)
    BoxWithConstraints(Modifier.fillMaxWidth().clip(shape).background(p.paper).border(1.dp, p.border, shape)
        .testTag("copy-details-${g.id}").padding(1.dp)) {
        val grid = AccountGrid(size, maxWidth)
        val fixedLeader = maxHeight >= grid.title + grid.header + grid.row * 2
        Column(Modifier.fillMaxWidth().heightIn(max = grid.title + grid.header + grid.row * 7 + 4.dp)) {
            AccountToolbar(grid, rows.size, rows.count { it.needsCheck }, contracts, symbol, select,
                filter, setFilter, selected.size, { picks = emptySet() }, configure) { task ->
                review = AccountReview(task, selected)
            }
            grid.Line(scroll, grid.header, Modifier.background(p.soft), actions = {
                Text(t("操作", "Actions"), Modifier.padding(end = if (size.english) 57.dp else 43.dp),
                    fontSize = 12.5.sp, color = p.sub, maxLines = 1)
            }) {
                AccountCheck(grid, "copy-pick-all", t("选择全部可见跟单账户", "Select visible followers"),
                    selected.isNotEmpty(), selected.size in 1 until visible.size, enabled = visible.isNotEmpty()) {
                    picks = if (selected == visible) emptySet() else visible
                }
                val titles = listOf(t("账户 / 通道", "Account / channel"), t("跟单倍数", "Multiplier"),
                    t("余额 (USD)", "Balance (USD)"), t("持仓 / 目标", "Position / target"), t("止损覆盖", "Stop cover"),
                    t("浮动盈亏", "Open P&L"), t("今日盈亏", "Day P&L"), t("状态", "Status"))
                titles.forEachIndexed { i, title ->
                    Text(title, cell(i, grid), fontSize = if (size.width >= 1580.dp) 13.sp else 12.5.sp,
                        color = p.sub, textAlign = when (i) {
                            0 -> TextAlign.Start
                            2, 5, 6 -> TextAlign.End
                            else -> TextAlign.Center
                        }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            @Composable fun line(r: WorkspaceAccount) {
                AccountLine(g, view, r, grid, scroll, symbol, r.key in selected,
                    { picks = if (r.key in selected) selected - r.key else selected + r.key },
                    { inspect(r.key) }, toggle, configure, { activity(r.key, it) },
                    { review = AccountReview(AccountTask.FLAT, setOf(r.key)) })
            }
            if (fixedLeader) line(rows.first())
            Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                LazyColumn(Modifier.fillMaxWidth().testTag("copy-account-list"), state = state) {
                    if (!fixedLeader) item { line(rows.first()) }
                    if (g.followers.any { it.account in view.disconnects }) item { CopyRecovery(view, g, resume) }
                    items(shown.drop(1), key = { it.key }) { line(it) }
                    if (visible.isEmpty()) item {
                        EmptyRow(if (filter == 0) t("点击「添加跟单」选择账户", "Add a follower to this group")
                            else t("没有符合条件的跟单账户", "No matching followers"))
                    }
                }
                if (state.canScrollForward || state.canScrollBackward) Box(Modifier.matchParentSize()) {
                    VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(7.dp))
                }
            }
            if (grid.overflow) HorizontalScrollbar(rememberScrollbarAdapter(scroll),
                Modifier.fillMaxWidth().padding(end = grid.action).height(7.dp))
        }
    }
    review?.let { request ->
        AccountReviewDialog(request, g, view, rows, toggle, inspect, { review = null })
    }
}

private val weights = listOf(19.5f, 9.1f, 10.56f, 9.05f, 7.85f, 7.94f, 8.38f, 10.36f)

private fun RowScope.cell(column: Int, grid: AccountGrid) = Modifier.weight(weights[column]).then(when (column) {
    0 -> Modifier.padding(start = grid.nameInset, end = 4.dp)
    2, 5, 6 -> Modifier.padding(end = grid.numInset)
    else -> Modifier
})

@Composable
private fun AccountCheck(grid: AccountGrid, tag: String, label: String, checked: Boolean,
                         partial: Boolean = false, enabled: Boolean = true, change: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val shape = RoundedCornerShape(4.dp)
    Box(Modifier.width(grid.check).fillMaxHeight().testTag(tag).semantics { contentDescription = label }
        .triStateToggleable(if (partial) ToggleableState.Indeterminate else ToggleableState(checked),
            enabled, Role.Checkbox, onClick = change).padding(start = grid.gutter), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.size(15.dp).background(if (checked) p.primary else p.paper, shape)
            .border(1.dp, if (checked) p.primary else p.dim.copy(alpha = .55f), shape), contentAlignment = Alignment.Center) {
            if (partial) Box(Modifier.size(9.dp, 2.dp).background(p.onPrimary))
            else if (checked) WorkbenchIcon("check", p.onPrimary, 14.dp)
        }
    }
}

@Composable
private fun AccountLine(g: CopyGroup, view: CopyView, r: WorkspaceAccount, grid: AccountGrid, scroll: ScrollState,
                        symbol: String?, selected: Boolean, pick: () -> Unit, show: () -> Unit,
                        toggle: (CopyFollower) -> Unit, configure: () -> Unit, activity: (Boolean) -> Unit, flat: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val t = copyWords()
    val tag = r.tag(g)
    val active = g.id in view.active
    val managed = active && !r.paused && (r.leader || r.key in view.runningFollowers[g.id].orEmpty())
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val bg = when { hovered -> p.hover; selected -> p.blueBg; r.leader -> p.master; else -> p.paper }
    Box(Modifier.fillMaxWidth().background(bg).hoverable(source)) {
        HorizontalDivider(color = p.rule)
        // Let interactive children own their clicks. The remaining space opens details
        // without merging the position, coverage and target labels into one accessibility node.
        val inspect by rememberUpdatedState(show)
        grid.Line(scroll, grid.row, Modifier.pointerInput(r.key) { detectTapGestures { inspect() } }, actions = {
            AccountActions(g, view, r, grid, show, toggle, configure, activity, flat)
        }) {
            if (r.leader) Spacer(Modifier.width(grid.check))
            else AccountCheck(grid, "copy-pick-$tag", t("选择 ", "Select ") + view.label(r.key), selected, change = pick)
            AccountName(view, r, cell(0, grid)
                .testTag(if (r.leader) "copy-expand-leader-$tag" else "copy-expand-$tag")
                .clickable(role = Role.Button, onClickLabel = t("账户详情", "Account details"), onClick = show),
                grid.tight, grid.font)
            Box(cell(1, grid), contentAlignment = Alignment.Center) {
                if (r.follower == null) Text("—", color = p.sub, fontSize = grid.font)
                else {
                    val shape = RoundedCornerShape(6.dp)
                    Row(Modifier.widthIn(min = 56.dp).height(27.dp).clip(shape).border(1.dp, p.border, shape)
                        .testTag("copy-multiplier-$tag").clickable(role = Role.Button, onClick = configure)
                        .padding(start = 9.dp, end = 6.dp), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(r.follower.multiple(t), Modifier.weight(1f, fill = false), color = p.body,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        WorkbenchIcon("down", p.dim, 12.dp)
                    }
                }
            }
            Text(copyBalance(r.choice?.balanceMicros).removePrefix("$"), cell(2, grid).testTag("copy-balance-$tag"),
                fontSize = grid.font, color = p.body, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)
            PositionCell(r, tag, cell(3, grid), grid.font)
            StopCell(r, tag, cell(4, grid), managed)
            val pnl = view.pnl[r.key]
            @Composable fun amount(value: Long?, index: Int, id: String) {
                val color = p.tone(value)
                Text(workbenchMoney(value), cell(index, grid).testTag(id), fontSize = grid.font,
                    fontWeight = if (index == 6) FontWeight.SemiBold else FontWeight.Normal, textAlign = TextAlign.End,
                    color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            amount(pnl?.floating, 5, "copy-floating-$tag")
            amount(pnl?.total, 6, "copy-today-$tag")
            AccountState(g, view, r, symbol, managed, cell(7, grid), show)
        }
    }
}

@Composable
private fun PositionCell(r: WorkspaceAccount, tag: String, modifier: Modifier, font: TextUnit) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val net = r.position?.net
    val expected = r.delta?.expected
    val color = when { r.mismatch -> p.amber; net == null -> p.sub; else -> p.body }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        val current = buildAnnotatedString {
            if (net == null) append(t("未确认", "Unknown"))
            else if (net == 0L) append(t("空仓", "Flat"))
            else {
                withStyle(SpanStyle(color = if (net > 0L) p.green else p.red, fontSize = 12.sp)) {
                    append(if (net > 0L) t("多", "Long") else t("空", "Short"))
                }
                append(" " + net.contracts())
            }
        }
        Text(current, Modifier.weight(if (expected == null) 2f else 1f, fill = false).testTag("copy-position-$tag"),
            color = color, fontSize = font, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!r.leader) {
            Text("/", color = p.dim, fontSize = font)
            val label = expected?.positionLabel(t) ?: "—"
            // When both directions match, show it just once. Keep the complete target for screen readers.
            val sameSide = net != null && expected != null && (net > 0 && expected > 0 || net < 0 && expected < 0)
            val target = if (expected != null && (expected == 0L || sameSide)) expected.contracts() else label
            Text(target, Modifier.weight(1f, fill = false).testTag("copy-target-$tag")
                .clearAndSetSemantics { text = AnnotatedString(label) }, color = color, fontSize = font,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StopCell(r: WorkspaceAccount, tag: String, modifier: Modifier, managed: Boolean) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val pos = r.position
    val row = pos?.row
    val qty = row?.stopLots
    val protected = row?.covered == true && row.inScope && !r.mismatch && !row.noStop
    val coverage = when {
        pos == null || pos.net == 0L -> "—"
        !managed -> t("自行管理", "Manual")
        qty == null -> t("未确认", "Unknown")
        else -> "${qty.contracts()} / ${pos.net.contracts()}"
    }
    val hasStopData = pos != null && pos.net != 0L && managed && qty != null
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        if (hasStopData) WorkbenchIcon(if (protected) "shield" else "warn", if (protected) p.green else p.amber)
        Text(coverage, Modifier.testTag("copy-coverage-$tag"), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = when { !hasStopData -> p.sub; protected -> p.body; else -> p.amber }, fontSize = 13.sp)
    }
}

@Composable
private fun AccountState(g: CopyGroup, view: CopyView, r: WorkspaceAccount, symbol: String?, managed: Boolean,
                         modifier: Modifier, show: () -> Unit) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val waiting = symbol != null && (view.waitingRoutes + view.busyRoutes).any {
        it.account == r.key && (it.symbol == symbol || copyDelivery(it.symbol)?.let { id -> id == copyDelivery(symbol) } == true)
    }
    val state = when {
        r.choice?.ready != true -> t("未就绪", "Offline")
        r.position?.row?.noStop == true -> t("缺少止损", "No stop")
        r.mismatch -> t("持仓偏差", "Mismatch")
        r.issue -> t("待核对", "Review")
        r.paused -> t("已暂停", "Paused")
        g.id in view.preparing -> t("准备中", "Preparing")
        g.id !in view.active -> if (g.id in view.startedGroups) t("已暂停", "Paused") else t("未启动", "Inactive")
        waiting || r.position == null || !managed -> t("待确认", "Pending")
        r.follower == null -> t("已连接", "Connected")
        r.synced -> t("已同步", "In sync")
        else -> view.followerStatus(t, g, r.follower, r.issue)
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (r.needsCheck) {
            Row(Modifier.clip(RoundedCornerShape(5.dp)).background(p.amberBg).clickable(role = Role.Button, onClick = show)
                .padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(state, fontSize = 12.sp, lineHeight = 17.sp, color = p.amber, maxLines = 1)
                WorkbenchIcon("right", p.amber, 13.dp)
            }
        } else {
            val tone = when { waiting || managed && r.position == null -> p.amber; !managed -> p.sub; else -> p.green }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusDot(tone, size = 6.dp)
                Text(state, fontSize = 13.sp, color = tone, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun AccountName(view: CopyView, r: WorkspaceAccount, modifier: Modifier,
                         tight: Boolean = false, font: TextUnit = 13.5.sp) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val label = view.label(r.key)
    Row(modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 10.dp)) {
        Box(Modifier.size(if (tight) 26.dp else 32.dp).background(if (r.leader) p.blueBg else p.bg, RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center) {
            WorkbenchIcon(if (r.leader) "crown" else "link", if (r.leader) p.blue else p.sub, 17.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (tight) 0.dp else 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label, Modifier.weight(1f, fill = false), fontSize = font, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold,
                    color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                @Composable fun badge(text: String, bg: Color, fg: Color) {
                    Text(text, Modifier.background(bg, RoundedCornerShape(4.dp)).padding(5.dp, 2.dp),
                        fontSize = if (tight) 10.sp else 11.sp, lineHeight = 14.sp, color = fg, maxLines = 1)
                }
                if (r.leader) badge(t("主账户", "Leader"), p.blueBg, p.blue)
                if (r.choice?.live == true) badge(t("实盘", "LIVE"), p.redBg, p.red)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(r.choice.channel(r.key), Modifier.weight(1f, fill = false), color = p.sub, fontSize = 12.sp,
                    maxLines = 1, lineHeight = 17.sp, overflow = TextOverflow.Ellipsis)
                if (label != r.key.account) Text(" · •••• ${r.key.account.takeLast(4)}",
                    color = p.sub, fontSize = 11.sp, lineHeight = 17.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun AccountMenu(open: Boolean, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val p = LocalWorkbenchPalette.current
    DropdownMenu(open, dismiss, Modifier.width(if (LocalCopySizing.current.english) 204.dp else 164.dp),
        offset = DpOffset(0.dp, 4.dp), shape = RoundedCornerShape(11.dp),
        containerColor = p.paper, border = BorderStroke(1.dp, p.border),
        tonalElevation = 0.dp, shadowElevation = 6.dp, content = content)
}

@Composable
private fun AccountMenuRow(
    title: String, icon: String, tag: String, checked: Boolean? = null,
    enabled: Boolean = true, danger: Boolean = false, click: () -> Unit,
) {
    val p = LocalWorkbenchPalette.current
    val input = remember { MutableInteractionSource() }
    val over by input.collectIsHoveredAsState()
    val focused by input.collectIsFocusedAsState()
    val highlight = enabled && (over || focused)
    val bg = when {
        checked == true -> p.blueBg
        highlight -> if (danger) p.redBg else p.hover
        else -> Color.Transparent
    }
    val ink = when {
        !enabled -> p.dim
        danger -> p.red
        checked == true || highlight -> p.blue
        else -> p.body
    }
    Row(Modifier.padding(horizontal = 6.dp).fillMaxWidth().height(36.dp)
        .clip(RoundedCornerShape(7.dp)).background(bg).testTag(tag)
        .semantics { if (checked != null) selected = checked }
        .clickable(input, LocalIndication.current, enabled, role = Role.Button, onClick = click)
        .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        WorkbenchIcon(icon, if (enabled && !danger && checked != true && !highlight) p.sub else ink, 16.dp)
        Text(title, Modifier.weight(1f), color = ink, fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp,
            fontWeight = if (checked == true) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (checked == true) WorkbenchIcon("check", ink, 15.dp)
    }
}

@Composable
private fun AccountMenuDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), color = LocalWorkbenchPalette.current.rule)
}

@Composable
private fun AccountToolbar(grid: AccountGrid, count: Int, issues: Int, contracts: List<String>, symbol: String?,
                           select: (String) -> Unit, filter: Int, setFilter: (Int) -> Unit, selected: Int,
                           clear: () -> Unit, configure: () -> Unit, review: (AccountTask) -> Unit) {
    val p = LocalWorkbenchPalette.current
    val t = copyWords()
    val shape = RoundedCornerShape(7.dp)
    @Composable fun action(tag: String, icon: String, text: String, tone: Color, edge: Color, fill: Color = p.paper,
                           click: () -> Unit) {
        Row(Modifier.height(31.dp).testTag(tag).clip(shape).background(fill).border(1.dp, edge, shape)
            .clickable(role = Role.Button, onClick = click).padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            WorkbenchIcon(icon, tone)
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tone, maxLines = 1)
        }
    }
    Row(Modifier.fillMaxWidth().height(grid.title).padding(horizontal = grid.gutter),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(t("账户管理", "Accounts"), color = p.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(count.toString(), Modifier.background(p.bg, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp),
            color = p.sub, fontSize = 12.sp, lineHeight = 19.sp)
        if (selected > 0) {
            Text(t("已选 $selected 个跟单账户", "$selected selected"), Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = p.blue, fontSize = 13.sp)
            action("copy-batch-pause", "pause", t("暂停", "Pause"), p.body, p.border) { review(AccountTask.PAUSE) }
            action("copy-batch-resume", "play", t("恢复", "Resume"), p.body, p.border) { review(AccountTask.RESUME) }
            action("copy-batch-flat", "flat", t("批量平仓", "Flatten selected"), p.red, p.redLine) { review(AccountTask.FLAT) }
            Box(Modifier.size(30.dp).testTag("copy-unpick").clip(shape).clickable(role = Role.Button, onClick = clear,
                onClickLabel = t("取消选择", "Clear selection")), contentAlignment = Alignment.Center) {
                WorkbenchIcon("close", p.sub, 18.dp)
            }
        } else {
            if (contracts.size > 1) ComparisonContracts(contracts, symbol, Modifier.weight(1f), select)
            else Spacer(Modifier.weight(1f))
            val only = filter == 1
            Row(Modifier.height(31.dp).testTag("copy-only-issues").toggleable(only, role = Role.Switch) {
                setFilter(if (it) 1 else 0)
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(28.dp, 16.dp).background(if (only) p.primary else p.track, RoundedCornerShape(12.dp))
                    .padding(2.dp), contentAlignment = if (only) Alignment.CenterEnd else Alignment.CenterStart) {
                    Box(Modifier.size(12.dp).background(if (only) p.onPrimary else if (p.dark) p.ink else p.paper, RoundedCornerShape(6.dp)))
                }
                Text(t("只看异常", "Issues only"), color = p.sub, fontSize = 13.sp)
                if (issues > 0) Text(issues.toString(), color = p.amber, fontSize = 13.sp)
            }
            val choices = listOf(
                t("全部账户", "All accounts") to "grid", t("只看异常", "Issues only") to "warn",
                t("已暂停", "Paused") to "pause", t("有持仓", "Open positions") to "layers",
                t("运行中", "Active") to "pulse", t("持仓差异", "Mismatch") to "swap",
            )
            var more by remember { mutableStateOf(false) }
            Box {
                val accent = more || filter > 0
                Row(Modifier.height(31.dp).testTag("copy-account-filter").clip(shape)
                    .background(if (accent) p.blueBg else Color.Transparent)
                    .clickable(role = Role.Button, onClickLabel = t("筛选账户", "Filter accounts")) { more = true }
                    .padding(horizontal = 7.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    WorkbenchIcon("filter", if (accent) p.blue else p.sub, 16.dp)
                    if (filter > 1) Text(choices.getOrNull(filter)?.first.orEmpty(), color = p.blue, fontSize = 12.sp)
                }
                AccountMenu(more, { more = false }) {
                    choices.forEachIndexed { index, (label, icon) ->
                        AccountMenuRow(label, icon, "copy-account-filter-$index", checked = filter == index) {
                            more = false
                            setFilter(index)
                        }
                        if (index == 0) AccountMenuDivider()
                    }
                }
            }
            VerticalDivider(Modifier.height(16.dp), color = p.border)
            action("copy-add-follower", "plus", t("添加跟单", "Add follower"), p.blue, p.blueLine, p.blueBg, configure)
        }
    }
}

@Composable
private fun AccountActions(g: CopyGroup, view: CopyView, r: WorkspaceAccount, grid: AccountGrid, show: () -> Unit,
                           toggle: (CopyFollower) -> Unit, configure: () -> Unit, activity: (Boolean) -> Unit,
                           flat: () -> Unit) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val tag = r.tag(g)
    val f = r.follower
    val change = !g.needsReview && g.id !in view.preparing
    val holding = (r.position?.net ?: 0L) != 0L
    val gap = if (grid.tight) 5.dp else if (grid.size.tight) 7.dp else 9.dp
    @Composable fun link(label: String, tag: String, color: Color, enabled: Boolean = true, click: () -> Unit) {
        Text(label, Modifier.testTag(tag).clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(vertical = 6.dp), color = if (enabled) color else color.copy(alpha = .42f), maxLines = 1,
            fontSize = if (grid.size.large) 14.sp else 13.sp)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
        when {
            f == null -> link(t("切换", "Switch"), "copy-change-leader-$tag", p.blue, click = configure)
            r.needsCheck -> link(t("处理", "Review"), "copy-details-action-$tag", p.amber, click = show)
            else -> {
                val enabled = change && (g.id in view.active || r.paused)
                link(if (r.paused) t("恢复", "Resume") else t("暂停", "Pause"),
                    if (enabled) "copy-follower-toggle-$tag" else "copy-follower-idle-$tag",
                    p.blue, enabled) { toggle(f) }
            }
        }
        VerticalDivider(Modifier.height(12.dp), color = p.border)
        link(t("平仓", "Flatten"), "copy-account-flat-$tag", p.red, holding, flat)
        var menu by remember(r.key) { mutableStateOf(false) }
        Box {
            Box(Modifier.size(23.dp, 26.dp).testTag("copy-more-$tag").clip(RoundedCornerShape(6.dp))
                .background(if (menu) p.blueBg else Color.Transparent)
                .clickable(role = Role.Button, onClickLabel = t("更多操作", "More actions")) { menu = true },
                contentAlignment = Alignment.Center) { WorkbenchIcon("more", if (menu) p.blue else p.sub, 18.dp) }
            AccountMenu(menu, { menu = false }) {
                @Composable fun entry(title: String, icon: String, key: String, enabled: Boolean = true,
                                      danger: Boolean = false, click: () -> Unit) {
                    AccountMenuRow(title, icon, "copy-more-$tag-$key", enabled = enabled, danger = danger) {
                        menu = false
                        click()
                    }
                }
                entry(t("账户详情", "Account details"), "user", "details", click = show)
                entry(t("关联订单", "Related orders"), "layers", "orders") { activity(true) }
                entry(t("账户日志", "Account activity"), "log", "logs") { activity(false) }
                AccountMenuDivider()
                if (f == null) entry(t("切换主账户", "Change leader"), "swap", "leader", click = configure)
                else {
                    entry(t("跟单倍数", "Multiplier"), "sliders", "multiplier", click = configure)
                    entry(if (r.paused) t("恢复跟单", "Resume following") else t("暂停跟单", "Pause following"),
                        if (r.paused) "play" else "pause", "toggle", change) { toggle(f) }
                    AccountMenuDivider()
                    entry(t("移出复制组", "Remove from group"), "trash", "remove", danger = true, click = configure)
                }
            }
        }
    }
}

private enum class AccountTask { PAUSE, RESUME, FLAT, EDIT }
private data class AccountReview(val task: AccountTask, val accounts: Set<CopyAccount>)

/** Keep single-account controls on the standard review path. Group flattening is never a
 * substitute for an account-specific exit, even if the selection contains every follower. */
@Composable
private fun AccountReviewDialog(request: AccountReview, g: CopyGroup, view: CopyView, rows: List<WorkspaceAccount>,
                                toggle: (CopyFollower) -> Unit, inspect: (CopyAccount) -> Unit, close: () -> Unit) {
    val t = copyWords()
    val selected = rows.filter { it.key in request.accounts }
    val title = when (request.task) {
        AccountTask.PAUSE -> t("暂停跟单", "Pause followers")
        AccountTask.RESUME -> t("恢复跟单", "Resume followers")
        AccountTask.FLAT -> t("逐户核对平仓", "Review exits by account")
        AccountTask.EDIT -> t("复制组设置", "Group settings")
    }
    val note = when (request.task) {
        AccountTask.PAUSE -> t("请逐户确认。暂停后不会撤单或平仓，已有仓位和保护单需自行管理。",
            "Review each follower. Pausing leaves positions and orders in place. Manage these separately.")
        AccountTask.RESUME -> t("请逐户核对后恢复。整组已暂停时，更改在下次手动启动后生效。",
            "Review each follower. If the group is paused, changes apply at the next manual start.")
        AccountTask.FLAT -> t("复制面板只支持整组或全部跟单账户平仓。单户平仓请先暂停相关跟单，再从账户详情切换到对应交易账户，核对持仓后在交易面板操作。此处不会提交委托。",
            "Copy can flatten the group or all followers. For individual exits, pause copying first. Switch accounts in Details and review positions in the trading panel. No orders are submitted here.")
        AccountTask.EDIT -> t("运行或准备期间无法更改主账户、跟单账户或倍数。请先暂停整组，核对持仓和挂单，再打开组设置。",
            "To change the leader, followers or multipliers, pause the group first. Check positions and orders before editing the group.")
    }
    TradingFormDialog(close, title = { Text(title) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).testTag("copy-account-review"),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ReviewNote(note, TradingColors.Caution)
            selected.forEach { row ->
                val f = row.follower
                val pause = request.task == AccountTask.PAUSE
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(view.label(row.key), fontWeight = FontWeight.SemiBold)
                        Text(row.choice.channel(row.key) + " · " + row.key.account, color = TradingColors.Muted, fontSize = 12.sp)
                        if (row.choice?.live == true) Text(t("实盘", "LIVE"), color = TradingColors.Loss)
                        if (request.task == AccountTask.FLAT) {
                            CopyReviewBook(t, view.books[row.key])
                        }
                    }
                    if (request.task == AccountTask.FLAT) {
                        TextButton({ close(); inspect(row.key) }) { Text(t("账户详情", "Details")) }
                    } else if (f != null) {
                        val done = f.paused == pause
                        TextButton({ toggle(f) }, Modifier.testTag("copy-review-${row.tag(g)}-toggle"),
                            enabled = !done && !g.needsReview && g.id !in view.preparing) {
                            Text(when {
                                done && pause -> t("已暂停", "Paused")
                                done -> t("已启用", "Enabled")
                                pause -> t("暂停", "Pause")
                                else -> t("恢复", "Resume")
                            })
                        }
                    }
                }
            }
        }
    }, confirmButton = {
        DialogActionButton(close, Modifier.testTag("copy-account-review-close")) { Text(t("关闭", "Close")) }
    })
}
