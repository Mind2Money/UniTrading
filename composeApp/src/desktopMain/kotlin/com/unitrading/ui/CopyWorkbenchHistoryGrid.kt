package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*
import com.unitrading.broker.OrderRole
import com.unitrading.broker.Side
import kotlinx.coroutines.launch

private data class Columns(val widths: List<Int>, val right: Set<Int>, val center: Set<Int> = emptySet())
private val copied = Columns(listOf(135, 100, 81, 84, 88, 87, 120, 146, 106, 115, 79), setOf(5, 6, 8, 10), setOf(7, 9))
private val held = Columns(listOf(143, 87, 69, 76, 76, 104, 104, 104, 104, 105, 72), (3..10).toSet())
private val working = Columns(listOf(163, 148, 100, 83, 84, 86, 125, 136, 75), setOf(5, 6, 8), setOf(7))
private val logged = Columns(listOf(120, 119, 144, 110, 64, 100, 82, 97, 248), setOf(4, 5, 6))
private val child = Columns(listOf(152, 146, 103, 120, 124, 116, 96, 110, 95), setOf(4, 5, 6, 8), setOf(2, 3, 7))

@Composable
private fun lineText(text: String, color: Color = LocalWorkbenchPalette.current.body,
                     size: TextUnit = if (LocalCopySizing.current.large) 14.sp else 13.5.sp,
                     weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier) {
    Text(text, modifier, color = color, fontSize = size, fontWeight = weight, lineHeight = 19.sp, letterSpacing = 0.sp,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun GridLine(schema: Columns, modifier: Modifier = Modifier, heading: Boolean = false, selected: Boolean = false,
                     click: (() -> Unit)? = null, cell: @Composable (Int) -> Unit) {
    val c = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val tint = when { heading -> c.soft; selected -> c.blueBg; hover -> c.hover; else -> c.paper }
    val h = when {
        heading -> if (size.compact) 32 else 36
        schema === child -> 41
        size.width <= 920.dp -> 42
        size.compact -> 40
        size.large -> 48
        else -> 47
    }
    val pad = when { size.width <= 920.dp -> 13; size.width <= 1320.dp -> 16; size.large -> 24; else -> 20 }.dp
    val gap = when { size.width < 1200.dp -> 6; size.width <= 1320.dp -> 8; else -> 12 }.dp
    val action = if (click != null) Modifier.hoverable(interaction).clickable(onClick = click) else Modifier
    Column(modifier.fillMaxWidth().height(h.dp).background(tint).then(action)) {
        if (heading) HorizontalDivider(color = c.rule)
        Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = pad - gap), verticalAlignment = Alignment.CenterVertically) {
            schema.widths.forEachIndexed { i, width ->
                val align = when (i) {
                    in schema.right -> Alignment.CenterEnd
                    in schema.center -> Alignment.Center
                    else -> Alignment.CenterStart
                }
                Box(Modifier.weight(width.toFloat()).padding(horizontal = gap), contentAlignment = align) { cell(i) }
            }
        }
        HorizontalDivider(color = c.rule)
    }
}

@Composable
private fun TableHeading(columns: Columns, titles: String) {
    val labels = titles.split('|')
    GridLine(columns, heading = true) { i ->
        lineText(labels[i], LocalWorkbenchPalette.current.sub, if (LocalCopySizing.current.large) 13.sp else 12.5.sp,
            modifier = if (i == 0 && columns === copied) Modifier.padding(start = 21.dp) else Modifier)
    }
}

@Composable
internal fun ColumnScope.HistoryGrid(
    tab: Int, g: CopyGroup, rows: HistoryRows, view: CopyView, inspect: (CopyAccount) -> Unit,
    trace: (HistoryOrder) -> Unit, show: (CopyEvent) -> Unit, advanced: () -> Unit, clear: (() -> Unit)?,
) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val size = LocalCopySizing.current
    val mode = when (tab) { 0 -> copied; 1 -> held; 2 -> working; else -> logged }
    val tag = when (tab) {
        0 -> "copy-order-rows"
        1 -> "copy-orders-${g.id}"
        2 -> "copy-protections-${g.id}"
        else -> "copy-log-rows"
    }
    val titles = when (tab) {
        0 -> t("时间|订单号|合约|方向|操作类型|成交量|成交均价|跟单进度|平均耗时|状态|操作",
            "Time|Order ID|Contract|Side|Action|Filled|Avg. price|Progress|Latency|Status|Action")
        1 -> t("账户|合约|方向|持仓量|目标量|开仓均价|最新价|止损价|止盈价|浮动盈亏|操作",
            "Account|Contract|Side|Size|Target|Avg. entry|Last|Stop|Take profit|Open P&L|Action")
        2 -> t("订单号|账户|合约|类型|方向|数量|委托价|状态|操作",
            "Order ID|Account|Contract|Type|Side|Qty|Order price|Status|Action")
        else -> t("时间（本机）|账户|关联订单|事件|数量|价格|耗时|结果|说明",
            "Time (local)|Account|Order / fill|Event|Qty|Price|Latency|Result|Details")
    }
    val opened = remember { mutableStateMapOf<HistorySource, Boolean>() }
    val scroll = rememberScrollState()
    val state = rememberLazyListState()
    val coroutine = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).testTag(tag)) {
        val minimum = when { size.english -> 1040; tab == 3 -> 990; tab == 1 -> 937; else -> 854 }.dp
        Column(Modifier.horizontalScroll(scroll).width(maxOf(maxWidth, minimum)).fillMaxHeight()) {
            TableHeading(mode, titles)
            LazyColumn(Modifier.fillMaxSize(), state = state) {
                if (rows.incomplete) item {
                    Text(t("部分持仓或委托待核对，查看委托与保护详情", "Unconfirmed positions or orders. View details"),
                        Modifier.clickable(onClick = advanced).padding(horizontal = 16.dp, vertical = 6.dp), color = c.amber, fontSize = 12.sp)
                }
                if (rows.count == 0 && !rows.incomplete) item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 18.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)) {
                        WorkbenchIcon("log", c.dim, 22.dp)
                        lineText(t("没有符合条件的记录", "No matching records"), c.sub, 13.sp)
                        if (clear != null) lineText(t("清空筛选", "Clear filters"), c.blue, 13.sp, modifier = Modifier.clickable(onClick = clear))
                    }
                }
                items(rows.count) { i ->
                    val modifier = Modifier.testTag("copy-event-$i")
                    when (tab) {
                        0 -> {
                            val o = rows.orders[i]
                            val open = opened[o.key] == true
                            OrderLine(o, open, modifier, {
                                if (open) opened.remove(o.key) else {
                                    opened[o.key] = true
                                    coroutine.launch { state.animateScrollToItem(i) }
                                }
                            }, { trace(o) }, show)
                            if (open) ChildLines(o, view, show)
                        }
                        1 -> PositionLine(rows.positions[i], view, inspect)
                        2 -> ProtectionLine(rows.pending[i], view, inspect)
                        3 -> EventLine(rows.events[i], view, modifier, show)
                    }
                }
            }
        }
        if (scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE)
            HorizontalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(7.dp))
        if (state.canScrollForward || state.canScrollBackward)
            VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(7.dp))
    }
}

@Composable
private fun SidePill(side: Side?, position: Boolean = false) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    if (side == null) { lineText("—", c.dim); return }
    val buy = side == Side.BUY
    val label = if (!position) side.historySide(t) else if (buy) t("多", "Long") else t("空", "Short")
    Box(Modifier.background(if (buy) c.greenBg else c.redBg, RoundedCornerShape(5.dp))
        .padding(horizontal = 7.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
        lineText(label, if (buy) c.green else c.red, 12.sp, FontWeight.Medium)
    }
}

@Composable
private fun Status(label: String, tint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusDot(tint, size = 6.dp)
        lineText(label, tint, 13.sp)
    }
}

@Composable
private fun Progress(o: HistoryOrder) {
    val c = LocalWorkbenchPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val compact = LocalCopySizing.current.width <= 1320.dp
        val n = o.legs.size
        Row(Modifier.width(if (compact) 48.dp else 64.dp), horizontalArrangement = Arrangement.spacedBy(if (n < 10) 3.dp else 1.dp)) {
            val shape = RoundedCornerShape(2.dp)
            if (n > 16) {
                if (o.successes > 0) Spacer(Modifier.weight(o.successes.toFloat()).height(6.dp).background(c.green, shape))
                if (o.issue) Spacer(Modifier.weight((n - o.successes).toFloat()).height(6.dp).background(c.amber, shape))
            } else for (leg in o.legs) Spacer(Modifier.weight(1f).height(6.dp)
                .background(if (leg.filled) c.green else c.amber, shape))
        }
        lineText("${o.successes}/$n", size = 13.sp)
    }
}

private fun String?.groupedPrice(): String {
    if (this == null) return "—"
    if (startsWith('-')) return "-" + drop(1).groupedPrice()
    val whole = substringBefore('.').toLongOrNull() ?: return this
    return String.format(java.util.Locale.US, "%,d", whole) + substring(substringBefore('.').length)
}

@Composable
private fun OrderLine(o: HistoryOrder, open: Boolean, modifier: Modifier,
                      toggle: () -> Unit, trace: () -> Unit, show: (CopyEvent) -> Unit) {
    val t = copyWords()
    val c = LocalWorkbenchPalette.current
    val unlinked = o.key.unlinked != null
    val view = if (unlinked) ({ show(o.events.first()) }) else trace
    val fallback = if (o.source == null) o.legs.singleOrNull() else null
    GridLine(copied, modifier, selected = open, click = if (unlinked) view else toggle) { i ->
        when (i) {
            0 -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (unlinked) Spacer(Modifier.width(14.dp))
                else Box(Modifier.clickable(role = Role.Button, onClickLabel = if (open) t("折叠子单", "Collapse") else t("展开子单", "Expand"),
                    onClick = toggle)) { WorkbenchIcon(if (open) "down" else "right", c.sub, 14.dp) }
                lineText(o.time.localCopyTime().substringAfter(' ').substringBefore('.'))
            }
            1 -> DesktopHint((if (o.id == null) t("成交编号 ", "Fill ID ") else t("订单号 ", "Order ID ")) + o.display) {
                lineText(o.display, c.blue, modifier = Modifier.clickable(onClick = view))
            }
            2 -> lineText(o.symbol, c.ink, weight = FontWeight.SemiBold)
            3 -> SidePill(o.side)
            4 -> lineText(if (fallback?.receipt != null) t("子单", "Child") + (o.operation?.let { " · " + it.label(t) } ?: "")
                else o.operation?.label(t) ?: "—", size = 13.sp)
            5 -> {
                val quantity = o.source?.lotsHundredths ?: fallback?.receipt?.cumulative
                lineText(quantity?.let { it.contracts() + t(" 手", "") } ?: "—")
            }
            6 -> if (fallback?.price != null) DesktopHint(t("跟单账户成交均价", "Follower average fill price")) {
                lineText(fallback.price)
            } else lineText(o.price.groupedPrice())
            7 -> Progress(o)
            8 -> lineText(o.latency?.let { "$it ms" } ?: "—")
            9 -> Status(o.status(t), if (o.issue) c.amber else c.green)
            10 -> Row(Modifier.clickable(role = Role.Button, onClick = view),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                lineText(t("详情", "Details"), c.blue, 13.sp)
                WorkbenchIcon("right", c.blue, 13.dp)
            }
        }
    }
}

@Composable
private fun ChildLines(o: HistoryOrder, view: CopyView, show: (CopyEvent) -> Unit) {
    val t = copyWords()
    val c = LocalWorkbenchPalette.current
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.background(c.soft).padding(start = 42.dp, end = 24.dp, top = 10.dp, bottom = 14.dp)) {
        Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, c.border, shape).padding(1.dp)) {
            TableHeading(child, t("跟单账户|子单号|成交笔数|成交 / 请求|成交均价|滑点|耗时|结果|",
                "Follower|Order ID|Fills|Filled / Req.|Avg. price|Slippage|Latency|Result|"))
            for (leg in o.legs) {
                val r = leg.receipt
                val event = leg.events.firstOrNull { it.receipt == r } ?: leg.events.first()
                GridLine(child, click = { show(event) }) { i ->
                    when (i) {
                        0 -> lineText(leg.account?.let(view::label) ?: "—", c.ink, 13.sp, FontWeight.SemiBold)
                        1 -> lineText(leg.order ?: "—", c.blue, 13.sp)
                        2 -> lineText(leg.events.mapNotNull { it.receipt?.childFill }.distinct().size.toString())
                        3 -> lineText(if (r == null) "—" else "${r.cumulative.contracts()} / ${r.requested.contracts()}")
                        4 -> lineText(leg.price ?: "—")
                        5 -> lineText(leg.drift?.let { String.format(java.util.Locale.ROOT, "%+.2f tick", it) } ?: "—")
                        6 -> lineText(r?.latencyMs?.let { "$it ms" } ?: "—")
                        7 -> Status(event.historyStatus(t), if (leg.filled) c.green else c.amber)
                        8 -> lineText(if (leg.filled) t("子单日志", "Event") else t("查看原因", "Reason"), c.blue, 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun PositionLine(p: HistoryPosition, view: CopyView, inspect: (CopyAccount) -> Unit) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val prices = p.pos.prices
    GridLine(held, click = { inspect(p.key) }) { i ->
        when (i) {
            0 -> lineText(view.label(p.key), c.blue)
            1 -> lineText(p.symbol)
            2 -> SidePill(if (p.pos.net > 0) Side.BUY else Side.SELL, true)
            3 -> lineText(p.pos.net.contracts())
            4 -> lineText(p.target?.let { (if (it != 0L && (it > 0) != (p.pos.net > 0)) t("反向 ", "Opp. ") else "") + it.contracts() } ?: "—",
                if (p.issue) c.amber else c.body)
            5 -> lineText(prices?.entry.groupedPrice())
            6 -> lineText(prices?.last.groupedPrice())
            7 -> lineText(prices?.stop.groupedPrice(), if (p.pos.row?.covered != true) c.amber else c.body)
            8 -> lineText(prices?.target.groupedPrice())
            9 -> lineText(workbenchMoney(prices?.floating), c.tone(prices?.floating))
            10 -> lineText(if (p.issue) t("核对", "Review") else t("详情", "Details"), if (p.issue) c.amber else c.blue, 13.sp)
        }
    }
}

@Composable
private fun ProtectionLine(p: HistoryProtection, view: CopyView, inspect: (CopyAccount) -> Unit) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val order = p.order
    GridLine(working, click = { inspect(p.key) }) { i ->
        when (i) {
            0 -> DesktopHint(order.id) { lineText(order.id, c.blue) }
            1 -> lineText(view.label(p.key))
            2 -> lineText(order.symbol)
            3 -> lineText(if (order.role == OrderRole.STOP_LOSS) t("止损", "Stop loss") else t("止盈", "Take profit"))
            4 -> lineText(order.side.historySide(t))
            5 -> lineText(order.remaining.contracts())
            6 -> lineText(order.price.groupedPrice())
            7 -> Status(t("挂单中", "Working"), c.blue)
            8 -> lineText(t("详情", "Details"), c.blue, 13.sp)
        }
    }
}

@Composable
private fun EventLine(e: CopyEvent, view: CopyView, modifier: Modifier, show: (CopyEvent) -> Unit) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val r = e.receipt
    GridLine(logged, modifier, click = { show(e) }) { i ->
        when (i) {
            0 -> lineText(e.at.localCopyTime().substringAfter(' '), size = 13.sp)
            1 -> lineText(e.account?.let(view::label) ?: t("整组", "Group"))
            2 -> lineText(listOfNotNull(e.masterFill, r?.orderId).filter { it.isNotBlank() }.joinToString(" / ").ifBlank { "—" }, c.blue)
            3 -> lineText(e.historyAction(t))
            4 -> lineText(r?.quantity?.contracts() ?: "—")
            5 -> lineText(r?.fillPrice ?: "—")
            6 -> lineText(r?.latencyMs?.let { "$it ms" } ?: "—")
            7 -> Status(e.historyStatus(t), when {
                e.issue || (r != null && r.cumulative < r.requested) -> c.amber
                r != null -> c.green
                else -> c.sub
            })
            8 -> lineText(e.message, c.sub, 13.sp)
        }
    }
}

@Composable
internal fun HistoryTrace(order: HistoryOrder, view: CopyView, close: () -> Unit, event: (CopyEvent) -> Unit, logs: () -> Unit) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    androidx.compose.ui.window.Dialog(close, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Row(Modifier.fillMaxSize()) {
            Spacer(Modifier.weight(1f).fillMaxHeight().clickable(onClick = close))
            Column(Modifier.widthIn(max = 520.dp).fillMaxHeight().background(c.paper).testTag("copy-history-trace")) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    lineText(t("订单详情　", "Order details  ") + order.display, c.ink, 17.sp, FontWeight.SemiBold, Modifier.weight(1f))
                    Box(Modifier.size(30.dp).clickable(role = Role.Button, onClickLabel = t("关闭", "Close"), onClick = close),
                        contentAlignment = Alignment.Center) { WorkbenchIcon("close", c.sub, 18.dp) }
                }
                HorizontalDivider(color = c.rule)
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(24.dp)) {
                    item {
                        @Composable fun RowScope.fact(label: String, value: String) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                lineText(label, c.sub, 12.sp)
                                lineText(value, c.ink, 15.sp, FontWeight.SemiBold)
                            }
                        }
                        Column(Modifier.fillMaxWidth().background(c.soft, RoundedCornerShape(9.dp)).padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Row {
                                fact(t("主账户", "Leader"), order.key.leader?.let(view::label) ?: "—")
                                fact(t("合约", "Contract"), order.symbol)
                            }
                            Row {
                                fact(t("方向 / 类型", "Side / action"), order.side.historySide(t) + " · " + (order.operation?.label(t) ?: "—"))
                                fact(t("主成交量 / 均价", "Leader qty / price"),
                                    (order.source?.lotsHundredths?.contracts() ?: "—") + " · " + (order.price ?: "—"))
                            }
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            lineText(t("跟单明细", "Follower orders"), c.ink, 14.sp, FontWeight.SemiBold, Modifier.weight(1f))
                            Progress(order)
                        }
                    }
                    items(order.legs.size) { i ->
                        val leg = order.legs[i]
                        val r = leg.receipt
                        val row = leg.events.firstOrNull { it.receipt == r } ?: leg.events.first()
                        Row(Modifier.fillMaxWidth().clickable { event(row) }.padding(vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                lineText(leg.account?.let(view::label) ?: "—", c.ink, 13.sp, FontWeight.SemiBold)
                                lineText(listOfNotNull(leg.order, r?.latencyMs?.let { "$it ms" }).joinToString(" · "), c.sub, 12.sp)
                            }
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Status(row.historyStatus(t), if (leg.filled) c.green else c.amber)
                                if (r != null) lineText("${r.cumulative.contracts()}/${r.requested.contracts()} · ${leg.price ?: "—"}", c.sub, 12.sp)
                            }
                            WorkbenchIcon("right", c.sub, 14.dp)
                        }
                        HorizontalDivider(color = c.rule)
                    }
                    item {
                        lineText(t("执行时间线", "Timeline"), c.ink, 14.sp, FontWeight.SemiBold,
                            Modifier.padding(top = 20.dp, bottom = 11.dp))
                    }
                    val events = order.events.asReversed()
                    items(events.size) { i ->
                        val row = events[i]
                        Row(Modifier.fillMaxWidth().clickable { event(row) }.padding(bottom = 17.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            StatusDot(if (row.issue) c.amber else c.green, Modifier.padding(top = 6.dp), 7.dp)
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    lineText(row.historyAction(t), c.ink, 13.sp, FontWeight.SemiBold)
                                    lineText(row.account?.let(view::label) ?: "—", c.sub, 12.sp, modifier = Modifier.weight(1f))
                                    lineText(row.at.localCopyTime(), c.sub, 12.sp)
                                }
                                Text(row.message, Modifier.padding(top = 5.dp), fontSize = 12.5.sp, lineHeight = 20.sp, color = c.sub)
                            }
                        }
                    }
                }
                HorizontalDivider(color = c.rule)
                Row(Modifier.fillMaxWidth().padding(22.dp, 16.dp), horizontalArrangement = Arrangement.End) {
                    WorkbenchButton(t("查看关联日志", "Related events"), "log", "copy-related-logs", primary = true, onClick = logs)
                }
            }
        }
    }
}
