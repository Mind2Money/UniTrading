package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun FilterMenu(tag: String, labels: List<String>, selected: Int, flat: Boolean = false, change: (Int) -> Unit) {
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    Box {
        CopyButton(labels.getOrElse(selected) { labels.first() }, CopyGlyph.Filter, tag, Modifier.widthIn(max = 158.dp),
            tone = if (selected == 0) c.Muted else c.Accent, border = if (flat) null else c.copyBorder, down = true,
            height = 31.dp, padding = if (flat) 4.dp else 9.dp) { open = true }
        DropdownMenu(open, { open = false }) {
            labels.forEachIndexed { i, label ->
                DropdownMenuItem({ Text(label, color = if (i == selected) c.Accent else c.Ink, fontSize = 13.sp) },
                    { change(i); open = false }, Modifier.testTag("$tag-$i"),
                    trailingIcon = if (i != selected) null else ({ Icon(AppIcons.Check, null, Modifier.size(15.dp), c.Accent) }))
            }
        }
    }
}

@Composable
internal fun EmptyRow(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(20.dp), fontSize = 13.sp, color = TradingColors.Muted, textAlign = TextAlign.Center)
}

@Composable
private fun DataLine(fields: List<String>, weights: List<Float>, right: Set<Int>, modifier: Modifier = Modifier,
                     heading: Boolean = false, result: Int? = null, tone: Color? = null) {
    val c = TradingColors
    val size = LocalCopySizing.current
    Row(modifier.fillMaxWidth().height(if (heading) 34.dp else if (size.compact) 34.dp else if (size.large) 41.dp else 37.dp),
        verticalAlignment = Alignment.CenterVertically) {
        fields.forEachIndexed { i, field ->
            val end = i in right
            val last = i == fields.lastIndex
            val badge = i == result
            val textColor = when {
                heading || i == 0 && fields.size == 9 -> c.Muted
                last && fields.size == 9 -> c.Accent
                else -> c.Ink
            }
            Box(Modifier.weight(weights[i]).padding(horizontal = 4.dp),
                contentAlignment = when { badge -> Alignment.Center; end -> Alignment.CenterEnd; else -> Alignment.CenterStart }) {
                if (!heading && badge && tone != null) CopyBadge(field, tone)
                else Text(field, fontSize = if (heading) 12.sp else if (size.large) 13.sp else 12.5.sp,
                    color = textColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    HorizontalDivider(color = if (heading) c.copyBorder else c.copyLine)
}

/** The graph, group average and execution table must count the same receipts after a reconnect. */
@Composable
internal fun todayFollowerFills(g: CopyGroup, events: List<CopyEvent>): List<CopyEvent> {
    val today = LocalDate.now()
    return remember(g, events, today) {
        val since = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val followers = g.followers.map { it.account }.toSet()
        events.filter { it.at >= since && it.account in followers && it.action != CopyOperation.REPAIR && it.receipt != null }
            .distinctBy { listOf(it.account, it.symbol, it.masterFill, it.receipt?.orderId, it.receipt?.childFill) }
    }
}

@Composable
private fun ColumnScope.ExecutionTable(g: CopyGroup, view: CopyView, events: List<CopyEvent>, inspect: (CopyAccount) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val data = todayFollowerFills(g, events)
    val completed = remember(data) { data.filter { it.receipt?.let { r -> r.cumulative == r.requested && r.latencyMs != null } == true } }
    val stats = remember(completed) { completed.copyStats() }
    val slow = completed.maxByOrNull { it.receipt?.latencyMs ?: 0 }
    val weights = listOf(1.15f, 1.4f, 1f, 1f)
    val right = setOf(2, 3)
    LazyColumn(Modifier.weight(1f).testTag("copy-execution-list")) {
        if (completed.isEmpty()) item { EmptyRow(t("今日暂无可统计的复制成交", "No completed copies today")) }
        else {
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    @Composable fun RowScope.stat(label: String, value: String, note: String) {
                        Column(Modifier.weight(1f).border(1.dp, c.copyBorder, RoundedCornerShape(9.dp)).padding(14.dp, 11.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(label, fontSize = 12.sp, color = c.Muted)
                            Text(value, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                            Text(note, fontSize = 12.sp, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    stat(t("已确认复制成交", "Confirmed fills"), t("${stats.samples} 笔", "${stats.samples} fills"),
                        t("今日完整跟随回报", "Completed today"))
                    stat(t("平均回报耗时", "Mean latency"), "${stats.mean} ms", "P95  ${stats.p95} ms")
                    stat(t("最慢回报", "Slowest fill"), "${stats.max} ms", slow?.account?.let { view.label(it) + " · " +
                        view.accounts.firstOrNull { a -> a.account == it }.channel(it) } ?: "—")
                }
                DataLine(listOf(t("跟随账户", "Follower"), t("通道", "Channel"), t("成交数量", "Filled qty"),
                    t("平均耗时", "Mean latency")), weights, right, heading = true)
            }
            items(g.followers, key = { it.account }) { follower ->
                val key = follower.account
                val own = data.filter { it.account == key }
                if (own.isNotEmpty()) {
                    val filled = own.mapNotNull { it.receipt?.quantity }
                    DataLine(listOf(view.label(key), view.accounts.firstOrNull { it.account == key }.channel(key),
                        if (filled.size == own.size) filled.sum().contracts() else "—",
                        own.copyStats().mean?.let { "$it ms" } ?: "—"), weights, right, Modifier.clickable { inspect(key) })
                }
            }
        }
    }
}


@Composable
private fun EventDetail(event: CopyEvent, view: CopyView, close: () -> Unit) {
    val c = TradingColors
    val t = copyWords()
    val type = MaterialTheme.typography
    TradingFormDialog(onDismissRequest = close, title = { Text(t("复制日志详情", "Event details")) },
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
        }, confirmButton = { DialogActionButton(close) { Text(t("关闭", "Close")) } })
}

private fun historyFilters(tab: Int, t: CopyWords) = listOf(t("全部", "All")) + when (tab) {
    0 -> listOf(t("原单异常", "Incomplete"), t("全部成交", "Filled"), t("买入", "Buy"), t("卖出", "Sell"))
    1 -> listOf(t("持仓异常", "Needs review"))
    2 -> listOf(t("止损", "Stop loss"), t("止盈", "Take profit"))
    else -> listOf(t("仅异常", "Issues"), t("非异常", "Non-issues"), t("成交记录", "Fills"), t("操作记录", "Operations"))
}

@Composable
internal fun CopyHistory(
    g: CopyGroup, view: CopyView, events: List<CopyEvent>, contracts: List<String>, full: Boolean, expand: () -> Unit,
    modifier: Modifier, tab: Int, page: (Int) -> Unit, filter: Int, owner: CopyAccount?, select: (Int, CopyAccount?) -> Unit,
    inspect: (CopyAccount) -> Unit,
) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val size = LocalCopySizing.current
    val shape = RoundedCornerShape(size.radius)
    var detail by remember(g.id) { mutableStateOf<CopyEvent?>(null) }
    var trace by remember(g.id) { mutableStateOf<HistoryOrder?>(null) }
    var advanced by remember(tab, g.id) { mutableStateOf(false) }
    var query by remember(tab, g.id, owner) { mutableStateOf("") }
    var linked by remember(g.id) { mutableStateOf<HistorySource?>(null) }
    val members = remember(g, events, tab) {
        if (tab == 0 || tab == 3) (g.members() + events.mapNotNull { it.account }).distinct() else g.members()
    }
    val orders = remember(events, view.executions, view.specs) { historyOrders(view, events) }
    val book = remember(g, view.books, view.accounts, view.positionPrices, view.workingOrders, contracts, view.active,
        view.runningFollowers, view.routes, view.waitingRoutes, view.busyRoutes, view.trialSetups) { view.historyBook(g, contracts) }
    val counts = listOf(orders.size, book.positions.size, book.orders.size, events.size)
    val labels = historyFilters(tab, t)
    val mode = filter.takeIf { it in labels.indices } ?: 0
    val relation = linked?.takeIf { tab == 3 }
    val rows = remember(tab, orders, book.takeIf { tab == 1 || tab == 2 }, events,
        view.accounts.takeIf { query.isNotBlank() }, query, mode, owner, relation, t) {
        historySelection(tab, orders, book, events, view, query, mode, owner, relation, t)
    }
    fun reset() {
        query = ""
        linked = null
        select(0, null)
    }
    Column(modifier.testTag("copy-history").clip(shape).background(c.paper).border(1.dp, c.border, shape).padding(1.dp)) {
        HistoryBar(tab, counts, full, expand, change = {
            query = ""
            linked = null
            advanced = false
            select(0, owner)
            page(it)
        }, controls = { small ->
            if (tab == 4 || advanced) {
                Text(if (advanced) t("返回列表", "Back to list") else t("执行质量详情", "Execution details"),
                    Modifier.testTag("copy-more-data").clickable { advanced = !advanced }.padding(6.dp),
                    fontSize = 13.sp, color = c.blue)
            } else {
                HistorySearch(query, tab, small) { query = it }
                HistoryFilter(small, labels, mode, owner, members, view, select, if (tab == 1 || tab == 2) ({ advanced = true }) else null)
                if (!small) VerticalDivider(Modifier.height(16.dp), color = c.border)
                HistoryExport(tab, rows, view.archiveLoading && (tab == 0 || tab == 3))
            }
        })
        if (!advanced && tab != 4 && (owner != null || mode != 0 || relation != null)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 18.dp, bottom = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                owner?.let { CopyBadge(view.label(it), c.blue) }
                if (mode != 0) CopyBadge(labels[mode], c.blue)
                relation?.let { CopyBadge(it.fills.joinToString(" / ").ifEmpty { it.localId ?: t("关联日志", "Linked events") }, c.blue) }
                Text(t("清空筛选", "Clear filters"), Modifier.testTag("copy-history-clear").clickable { reset() },
                    fontSize = 12.sp, color = c.blue)
            }
        }
        when {
            advanced -> Column(Modifier.verticalScroll(rememberScrollState())) {
                if (tab == 4) {
                    CopyHealthHeader(view, g, initiallyExpanded = true)
                    if (!g.needsReview) CopyGroupDetails(g, view)
                } else CopyOrderDetails(g, view, contracts)
            }
            tab == 4 -> ExecutionTable(g, view, events, inspect)
            else -> key(g.id, tab, query, owner, mode, relation) {
                HistoryGrid(tab, g, rows, view, inspect, { trace = it }, { detail = it }, { advanced = true },
                    if (owner != null || mode != 0 || relation != null || query.isNotBlank()) ({ reset() }) else null)
            }
        }
    }
    trace?.let { order ->
        HistoryTrace(orders.firstOrNull { it.key == order.key } ?: order, view, { trace = null }, { detail = it }) {
            trace = null
            page(3)
            select(0, null)
            linked = order.key
            query = ""
        }
    }
    detail?.let { event -> EventDetail(event, view) { detail = null } }
}

@Composable
private fun HistoryBar(tab: Int, counts: List<Int>, full: Boolean, expand: () -> Unit,
                       change: (Int) -> Unit, controls: @Composable RowScope.(Boolean) -> Unit) {
    val t = copyWords()
    val c = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val gutter = when { size.large -> 24; size.width <= 920.dp -> 13; size.width <= 1320.dp -> 16; else -> 20 }.dp
    val titles = listOf(t("跟单订单", "Copy orders"), t("当前持仓", "Positions"),
        t("保护挂单", "Protection"), t("执行日志", "Activity"))
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = gutter)) {
        val split = maxWidth < if (size.english) 740.dp else 670.dp
        val small = !split && maxWidth < if (size.english) 915.dp else 826.dp
        val spacing = when {
            split || small -> 14.dp
            size.width <= 1320.dp -> 20.dp
            else -> (size.width * .021f).coerceAtMost(44.dp)
        }
        @Composable fun tabs(modifier: Modifier) {
            Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                titles.forEachIndexed { i, name ->
                    val active = tab == i
                    val ink = if (active) c.blue else c.sub
                    Box(Modifier.fillMaxHeight().width(IntrinsicSize.Max).testTag("copy-section-$i")
                        .semantics { selected = active }.clickable(role = Role.Tab) { change(i) }, contentAlignment = Alignment.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 4.dp else 7.dp)) {
                            Text(name, fontSize = if (small) 13.sp else 14.sp, color = ink,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
                            Box(Modifier.height(19.dp).widthIn(min = 20.dp)
                                .background(if (active) c.blueBg else c.bg, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp),
                                contentAlignment = Alignment.Center) {
                                Text(counts[i].toString(), fontSize = 12.sp, lineHeight = 14.sp, color = ink, fontWeight = FontWeight.Medium)
                            }
                        }
                        if (active) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp)
                            .background(c.blue, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)))
                    }
                }
            }
        }
        @Composable fun RowScope.buttons() {
            controls(small)
            val hint = if (full) t("退出放大", "Restore") else t("放大明细区", "Expand details")
            DesktopHint(hint) {
                Box(Modifier.size(25.dp, 30.dp).testTag("copy-expand-history")
                    .clickable(role = Role.Button, onClickLabel = hint, onClick = expand), contentAlignment = Alignment.Center) {
                    WorkbenchIcon(if (full) "shrink" else "expand", c.sub, 18.dp)
                }
            }
        }
        Column {
            if (split) tabs(Modifier.fillMaxWidth().height(42.dp))
            Row(Modifier.fillMaxWidth().height(if (split) 40.dp else if (size.height <= 850.dp) 48.dp else 56.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (size.width <= 1320.dp) 7.dp else 9.dp)) {
                if (!split) tabs(Modifier.weight(1f).fillMaxHeight())
                buttons()
            }
        }
    }
}

@Composable
private fun HistorySearch(query: String, tab: Int, small: Boolean, change: (String) -> Unit) {
    val t = copyWords()
    val c = LocalWorkbenchPalette.current
    val width = if (small) 154.dp else (LocalCopySizing.current.width * .14f).coerceIn(172.dp, 244.dp)
    val shape = RoundedCornerShape(7.dp)
    val hint = when (tab) {
        1 -> t("搜索账户 / 合约", "Account / ticker")
        3 -> t("订单 / 通道 / 事件", if (small) "Find events" else "Order / event")
        else -> t("搜索订单号 / 账户", if (small) "Find order" else "Order / account")
    }
    Row(Modifier.width(width).height(32.dp).border(1.dp, c.border, shape).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        WorkbenchIcon("search", c.dim, 15.dp)
        BasicTextField(query, { change(it.take(128)) }, Modifier.weight(1f).testTag("copy-history-search"),
            singleLine = true, textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, color = c.ink),
            cursorBrush = SolidColor(c.blue), decorationBox = { field ->
                Box {
                    if (query.isEmpty()) Text(hint, fontSize = 13.sp, color = c.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
            })
        if (query.isNotEmpty()) Box(Modifier.clickable { change("") }) { WorkbenchIcon("close", c.sub, 14.dp) }
    }
}

@Composable
private fun HistoryFilter(small: Boolean, labels: List<String>, mode: Int, owner: CopyAccount?, members: List<CopyAccount>,
                          view: CopyView, select: (Int, CopyAccount?) -> Unit, more: (() -> Unit)?) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val shape = RoundedCornerShape(7.dp)
    var open by remember { mutableStateOf(false) }
    val active = owner != null || mode != 0
    Box {
        Row(Modifier.height(31.dp).clip(shape).border(1.dp, if (active) c.blueLine else c.border, shape)
            .background(if (active) c.blueBg else c.paper).testTag("copy-log-filter")
            .clickable(role = Role.Button, onClickLabel = t("筛选", "Filter")) { open = true }
            .padding(horizontal = if (small) 7.dp else 11.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            WorkbenchIcon("filter", if (active) c.blue else c.body)
            if (!small) Text(owner?.let(view::label) ?: t("筛选", "Filter"), Modifier.widthIn(max = 114.dp),
                fontSize = 13.sp, color = if (active) c.blue else c.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(open, { open = false }) {
            @Composable fun option(label: String, tag: String, checked: Boolean, click: () -> Unit) {
                DropdownMenuItem({ Text(label, color = if (checked) c.blue else c.body, fontSize = 13.sp) },
                    { open = false; click() }, Modifier.testTag(tag).height(35.dp),
                    trailingIcon = if (!checked) null else ({ WorkbenchIcon("check", c.blue) }))
            }
            labels.forEachIndexed { i, label ->
                option(label, "copy-log-filter-$i", i == mode) { select(i, owner) }
            }
            if (more != null) option(t("委托与保护详情", "Orders & protection"), "copy-more-data", false, more)
            HorizontalDivider(color = c.border)
            option(t("全部账户", "All accounts"), "copy-history-all", owner == null) { select(mode, null) }
            members.forEachIndexed { i, key ->
                val name = listOf(view.label(key), key.account, key.broker).distinct().joinToString(" · ")
                option(name, "copy-history-owner-$i", owner == key) { select(mode, key) }
            }
        }
    }
}
