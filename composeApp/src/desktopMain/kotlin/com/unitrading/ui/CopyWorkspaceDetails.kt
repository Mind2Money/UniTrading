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
internal fun CopyHistory(
    g: CopyGroup, view: CopyView, events: List<CopyEvent>, contracts: List<String>, full: Boolean, expand: () -> Unit,
    modifier: Modifier, tab: Int, page: (Int) -> Unit, filter: Int, owner: CopyAccount?, select: (Int, CopyAccount?) -> Unit,
    inspect: (CopyAccount) -> Unit,
) {
    val c = TradingColors
    val t = copyWords()
    val size = LocalCopySizing.current
    var detail by remember { mutableStateOf<CopyEvent?>(null) }
    var advanced by remember(tab) { mutableStateOf(false) }
    val members = g.members()
    val names = listOf(t("全部日志", "All events"), t("异常记录", "Issues"), t("成交记录", "Fills"), t("操作记录", "Operations")) +
        members.map { view.label(it) }
    val rows = remember(events, filter, owner) {
        when {
            owner != null -> events.filter { it.account == owner }
            filter == 1 -> events.filter { it.issue }
            filter == 2 -> events.filter { it.kind == CopyEventKind.FILL }
            filter == 3 -> events.filter { !it.issue && it.kind != CopyEventKind.FILL }
            else -> events
        }
    }
    Column(modifier.testTag("copy-history")) {
        Row(Modifier.fillMaxWidth().height(if (size.compact) 43.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
            val pages = listOf(t("复制日志", "Activity"), t("合约持仓", "Positions"), t("执行统计", "Execution"))
            Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(if (size.tight) 14.dp else 22.dp)) {
                pages.forEachIndexed { i, name ->
                    val active = tab == i
                    Box(Modifier.fillMaxHeight().width(IntrinsicSize.Max).testTag("copy-section-$i")
                        .clickable(role = Role.Tab) { page(i) }, contentAlignment = Alignment.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(name, fontSize = 13.sp, color = if (active) c.Accent else c.Muted,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                            if (i == 0) CopyBadge(rows.size.toString(), if (active) c.Accent else c.Muted, count = true, selected = active)
                        }
                        if (active) HorizontalDivider(Modifier.align(Alignment.BottomCenter), 2.dp, c.Accent)
                    }
                }
            }
            if (tab == 0) {
                FilterMenu("copy-log-filter", names, if (owner == null) filter else 4 + members.indexOf(owner), flat = true) {
                    select(if (it < 4) it else 0, members.getOrNull(it - 4))
                }
                Spacer(Modifier.width(6.dp))
                DesktopCopyExportRow({ emptyList() }, { rows }, compact = true, loading = view.archiveLoading)
            } else TextButton({ advanced = !advanced }, Modifier.testTag("copy-more-data"), contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (advanced) t("返回列表", "List") else if (tab == 1) t("委托与保护详情", "Orders & protection")
                    else t("执行质量详情", "Execution details"), color = c.Muted, fontSize = 12.sp)
            }
            VerticalDivider(Modifier.height(15.dp).padding(horizontal = 7.dp), color = c.copyBorder)
            ActionIcon(if (full) CopyGlyph.Shrink else CopyGlyph.Expand, if (full) t("收起", "Restore") else t("展开", "Expand"),
                "copy-expand-history", Modifier.size(28.dp), tint = c.Muted, iconSize = 16.dp, onClick = expand)
        }
        HorizontalDivider(color = c.copyBorder)
        when (tab) {
            0 -> key(owner, filter) { LogTable(rows, g, view) { detail = it } }
            1 -> if (advanced) Column(Modifier.verticalScroll(rememberScrollState())) { CopyOrderDetails(g, view, contracts) }
                else PositionTable(g, view, contracts, inspect)
            2 -> if (advanced) Column(Modifier.verticalScroll(rememberScrollState())) {
                CopyHealthHeader(view, g, initiallyExpanded = true)
                if (!g.needsReview) CopyGroupDetails(g, view)
            } else ExecutionTable(g, view, events, inspect)
        }
    }
    detail?.let { event -> EventDetail(event, view) { detail = null } }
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

@Composable
private fun ColumnScope.LogTable(rows: List<CopyEvent>, g: CopyGroup, view: CopyView, show: (CopyEvent) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val weights = listOf(1.48f, 1.32f, .94f, 1.47f, .81f, 1.34f, 1.07f, 1.5f, .78f)
    val right = setOf(4, 5, 6, 8)
    DataLine(listOf(t("时间", "Time"), t("账户", "Account"), t("合约", "Contract"), t("操作", "Action"),
        t("数量", "Qty"), t("成交价", "Fill price"), t("耗时", "Latency"), t("结果", "Result"), ""),
        weights, right, heading = true, result = 7)
    if (rows.isEmpty()) EmptyRow(t("当前筛选条件下没有日志", "No matching events in this group"))
    else LazyColumn(Modifier.weight(1f).testTag("copy-log-rows")) {
        items(rows.size) { i ->
            val e = rows[i]
            val receipt = e.receipt
            val leader = e.account == g.master
            val result = when (e.kind) {
                CopyEventKind.REVIEW -> t("待核对", "Review")
                CopyEventKind.DISCONNECT -> t("连接中断", "Disconnected")
                CopyEventKind.SKIP -> t("已跳过", "Skipped")
                CopyEventKind.INTENT -> t("已请求", "Requested")
                CopyEventKind.INFO -> t("已记录", "Logged")
                CopyEventKind.FILL -> when {
                    receipt == null || leader -> t("已成交", "Filled")
                    receipt.cumulative < receipt.requested -> t("部分成交", "Partial")
                    else -> t("复制成功", "Copied")
                }
            }
            val action = when {
                leader && e.kind == CopyEventKind.FILL -> t("主账户成交", "Leader fill")
                e.kind == CopyEventKind.INFO -> e.message
                e.kind == CopyEventKind.SKIP -> e.action?.label(t) ?: t("跳过复制", "Skip copy")
                e.kind == CopyEventKind.REVIEW -> t("核对账户", "Review account")
                e.kind == CopyEventKind.DISCONNECT -> t("通道断开", "Connection lost")
                else -> e.action?.label(t) ?: e.channel ?: e.message
            }
            val tone = when {
                e.issue -> c.Caution
                e.kind == CopyEventKind.FILL && !leader && receipt != null ->
                    if (receipt.cumulative < receipt.requested) c.Caution else c.Profit
                e.kind == CopyEventKind.INFO -> c.Muted
                else -> c.Accent
            }
            DataLine(listOf(e.at.localCopyTime().substringAfter(' '), e.account?.let { view.label(it) } ?: t("整组", "Group"),
                e.symbol ?: "—", action, receipt?.quantity?.contracts() ?: "—", receipt?.fillPrice ?: "—",
                receipt?.latencyMs?.let { "$it ms" } ?: "—", result, t("详情", "Details")), weights, right,
                Modifier.testTag("copy-event-$i").clickable { show(e) }, result = 7, tone = tone)
        }
    }
}

@Composable
private fun ColumnScope.PositionTable(g: CopyGroup, view: CopyView, contracts: List<String>, inspect: (CopyAccount) -> Unit) {
    val c = TradingColors
    val t = copyWords()
    val members = g.members()
    val rows = remember(g, view.books, view.accounts, view.positionPrices, contracts) {
        members.flatMap { account ->
            contracts.mapNotNull { symbol ->
                val pos = view.comparedPosition(account, symbol)
                if (pos == null || pos.net == 0L) null else Triple(account, symbol, pos)
            }
        }
    }
    val unknown = members.any { k ->
        view.books[k]?.complete != true || view.accounts.none { it.account == k && it.ready } ||
            view.books[k]?.rows?.any { it.unresolved } == true || contracts.any { view.comparedPosition(k, it) == null }
    }
    val weights = listOf(1.4f, 1f, 1f, 1.22f, 1.2f, 1.2f, 1.4f)
    val right = setOf(3, 4, 5)
    Column(Modifier.weight(1f).fillMaxWidth().testTag("copy-orders-${g.id}")) {
        DataLine(listOf(t("账户", "Account"), t("合约", "Contract"), t("持仓", "Position"), t("开仓均价", "Entry"),
            t("止损价", "Stop"), t("止盈价", "Target"), t("保护状态", "Protection")), weights, right, heading = true, result = 6)
        LazyColumn(Modifier.fillMaxWidth()) {
            if (unknown) item { Text(t("部分账户持仓未确认，请查看委托与保护详情。", "Some positions are unconfirmed. Check orders & protection."),
                Modifier.padding(8.dp), color = c.Caution, fontSize = 12.sp) }
            if (rows.isEmpty() && !unknown) item { EmptyRow(t("本组暂无持仓", "No open positions")) }
            items(rows.size) { i ->
                val (key, symbol, pos) = rows[i]
                val f = g.followers.firstOrNull { it.account == key }
                val manual = g.id !in view.active || f?.paused == true
                val mismatch = f?.let { view.difference(g, it, symbol)?.difference }?.let { it != 0L } == true
                val protected = pos.row?.covered == true && !mismatch && pos.row.inScope
                val status = when {
                    manual -> t("自行管理", "Manual")
                    protected -> t("已保护", "Protected")
                    pos.row?.noStop == true -> t("无止损", "No stop")
                    else -> t("待核对", "Review")
                }
                DataLine(listOf(view.label(key), symbol, pos.net.positionLabel(t), pos.prices?.entry ?: "—",
                    pos.prices?.stop ?: "—", pos.prices?.target ?: "—", status), weights, right,
                    Modifier.clickable { inspect(key) }, result = 6, tone = when { manual -> c.Muted; protected -> c.Profit; else -> c.Caution })
            }
        }
    }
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
