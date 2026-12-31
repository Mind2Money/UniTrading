package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import java.time.LocalDate

@Composable
internal fun CopyMetrics(g: CopyGroup, view: CopyView, events: List<CopyEvent>, rows: List<WorkspaceAccount>,
                         errors: Int, details: () -> Unit, followers: () -> Unit, execution: () -> Unit) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val s = LocalCopySizing.current
    val pnl = remember(g, view.pnl) { view.groupPnl(g) }
    val working = view.runningFollowers[g.id].orEmpty()
    val normal = if (g.id !in view.active) 0 else rows.count { row ->
        val f = row.follower ?: return@count false
        if (!row.synced || row.key !in working) return@count false
        val routes = view.routes.filterKeys { it.account == row.key }
        routes.isNotEmpty() && routes.all { (key, state) ->
            state.mode == CopyRouteMode.READY && view.difference(g, f, key.symbol)?.difference == 0L
        }
    }
    val recent = todayFollowerFills(g, events)
    val stats = remember(recent) { recent.copyStats() }
    // A new membership or trading day starts a fresh line. Never synthesise prices before the tab was opened.
    val samples = remember(g.members(), pnl.tradingDay, LocalDate.now()) { mutableStateListOf<Long>() }
    LaunchedEffect(pnl.total) {
        val value = pnl.total
        if (value == null) samples.clear()
        else if (value != samples.lastOrNull()) {
            if (samples.size >= 96) samples.removeAt(0)
            samples.add(value)
        }
    }
    val small = s.width <= 760.dp
    val pad = when {
        s.width <= 920.dp -> 11.dp
        s.width <= 1000.dp || s.width in 1121.dp..1200.dp -> 13.dp
        s.tight -> 16.dp
        s.large -> 30.dp
        else -> s.width * .0185f
    }
    val amount = when { small -> 18; s.width <= 920.dp -> 20; s.tight -> 22; s.large -> 26; else -> 24 }
    val big = when { small -> 21; s.width <= 920.dp -> 22; s.tight -> 26; s.large -> 32; else -> 29 }
    val shape = RoundedCornerShape(s.radius)

    @Composable fun RowScope.metric(weight: Float, tag: String, title: String, value: String, tone: Color,
                                    click: () -> Unit, first: Boolean = false,
                                    trailing: @Composable RowScope.() -> Unit = {}) {
        Row(Modifier.weight(weight).fillMaxHeight().testTag("copy-metric-$tag").clickable(role = Role.Button, onClick = click)
            .padding(horizontal = pad), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = !first)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, color = p.sub, fontSize = if (small) 12.sp else if (s.tight) 12.5.sp else 13.sp,
                        lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (first) Text("USD", Modifier.background(p.bg, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp),
                        fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 17.sp, color = p.sub)
                }
                Spacer(Modifier.height(if (s.compact) 4.dp else 8.dp))
                Row(Modifier.height(if (small) 25.dp else 32.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val font = if (first) big else amount
                    val effective = if (value.length > 10) (font * 10f / value.length).coerceAtLeast(14f) else font.toFloat()
                    Text(value, color = tone, fontWeight = if (first) FontWeight.Bold else FontWeight.SemiBold,
                        fontSize = effective.sp, lineHeight = (if (small) 25 else 32).sp,
                        letterSpacing = if (first) (-.9).sp else (-.4).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    trailing()
                }
            }
            if (first && samples.size >= 2) PnlSpark(samples, tone, Modifier.weight(1f).height(if (s.compact) 51.dp else 59.dp))
        }
    }
    @Composable fun divider() = VerticalDivider(Modifier.height(if (small) 36.dp else if (s.compact) 44.dp else 48.dp), color = p.border)
    @Composable fun RowScope.totals() {
        metric(if (small) 2.25f else 1.78f, "pnl", t("今日总盈亏", "Total day P&L"),
            workbenchMoney(pnl.total, true), p.tone(pnl.total), details, first = true)
        divider()
        metric(1f, "realized", t("已实现盈亏", "Realized P&L"), workbenchMoney(pnl.realized), p.tone(pnl.realized), details)
    }
    @Composable fun RowScope.other() {
        metric(if (small) 1.25f else .99f, "floating", t("浮动盈亏", "Open P&L"), workbenchMoney(pnl.floating), p.tone(pnl.floating), details)
        divider()
        metric(if (small) 1f else 1.07f, "followers", t("正常跟单", "In sync"), normal.toString(), p.ink, followers) {
            Text("/ ${g.followers.size}", color = p.sub, fontSize = 15.sp, maxLines = 1)
            if (errors > 0) Row(Modifier.background(p.amberBg, RoundedCornerShape(5.dp)).padding(6.dp, 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                WorkbenchIcon("warn", p.amber, 13.dp)
                Text(if (s.english || s.width < 900.dp) "$errors" else "$errors 异常", color = p.amber,
                    fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1)
            }
        }
        divider()
        metric(if (small) 1f else .9f, "latency", t("平均跟单耗时", "Avg. latency"),
            stats.mean?.toString() ?: "—", p.ink, execution) {
            if (stats.mean != null) {
                Text("ms", color = p.sub, fontSize = 15.sp)
                WorkbenchIcon("signal", p.green, 20.dp)
            }
        }
    }
    Column(Modifier.fillMaxWidth().clip(shape).background(p.paper).border(1.dp, p.border, shape)
        .testTag("copy-metrics").padding(horizontal = 1.dp)) {
        if (small) {
            Spacer(Modifier.height(11.dp))
            Row(Modifier.fillMaxWidth().height(50.dp), verticalAlignment = Alignment.CenterVertically) { totals() }
            Spacer(Modifier.height(9.dp))
            Row(Modifier.fillMaxWidth().height(50.dp), verticalAlignment = Alignment.CenterVertically) { other() }
            Spacer(Modifier.height(11.dp))
        } else Row(Modifier.height(if (s.compact) 86.dp else 107.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically) {
            totals()
            divider()
            other()
        }
    }
}

@Composable
private fun PnlSpark(points: List<Long>, color: Color, modifier: Modifier) {
    Canvas(modifier.padding(start = 14.dp)) {
        if (points.size < 2 || size.width < 20f) return@Canvas
        val min = points.min().coerceAtMost(0L).toDouble()
        val span = (points.max().coerceAtLeast(0L).toDouble() - min).coerceAtLeast(1.0)
        fun point(i: Int) = Offset((3 + 174f * i / points.lastIndex) * size.width / 184,
            (55 - 46 * ((points[i] - min) / span).toFloat()) * size.height / 64)
        var last = point(0)
        val path = Path().apply { moveTo(last.x, last.y) }
        for (i in 1..points.lastIndex) {
            val next = point(i)
            val center = (last.x + next.x) / 2
            path.cubicTo(center, last.y, center, next.y, next.x, next.y)
            last = next
        }
        drawPath(path, color, style = Stroke(1.8.dp.toPx()))
        path.lineTo(last.x, size.height)
        path.lineTo(point(0).x, size.height)
        path.close()
        drawPath(path, Brush.verticalGradient(listOf(color.copy(alpha = .22f), color.copy(alpha = 0f))))
        drawCircle(color.copy(alpha = .15f), 5.dp.toPx(), last)
        drawCircle(color, 2.6.dp.toPx(), last)
    }
}

@Composable
internal fun WorkbenchPnlDetails(view: CopyView, group: CopyGroup, close: () -> Unit, positions: () -> Unit) {
    val p = LocalWorkbenchPalette.current
    val t = copyWords()
    val totals = view.groupPnl(group)
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().clickable(onClick = close), contentAlignment = Alignment.CenterEnd) {
            Surface(Modifier.widthIn(max = 520.dp).fillMaxSize().testTag("copy-pnl-details"),
                color = p.paper, contentColor = p.ink) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(22.dp, 15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t("今日盈亏明细", "Day P&L breakdown"), Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        ActionIcon(AppIcons.Close, t("关闭", "Close"), "copy-close-pnl", Modifier.size(30.dp), onClick = close)
                    }
                    HorizontalDivider(color = p.rule)
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(t("整组盈亏 · USD", "Group P&L · USD"), color = p.sub, fontSize = 13.sp)
                        Text(workbenchMoney(totals.total, true), color = p.tone(totals.total), fontWeight = FontWeight.Bold, fontSize = 30.sp)
                        Column(Modifier.fillMaxWidth().background(p.soft, RoundedCornerShape(9.dp)).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            @Composable fun RowScope.item(label: String, amount: Long?) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(label, color = p.sub, fontSize = 12.sp)
                                    Text(workbenchMoney(amount), color = p.tone(amount), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                }
                            }
                            Row {
                                val leader = view.pnl[group.master]?.total
                                val followers = if (totals.total == null || leader == null) null
                                    else runCatching { Math.subtractExact(totals.total, leader) }.getOrNull()
                                item(t("主账户", "Leader"), leader)
                                item(t("跟单账户合计", "Followers"), followers)
                            }
                            Row {
                                item(t("已实现盈亏", "Realized P&L"), totals.realized)
                                item(t("浮动盈亏", "Open P&L"), totals.floating)
                            }
                        }
                        Text(t("分账户盈亏", "P&L by account"), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Column(Modifier.horizontalScroll(rememberScrollState()).widthIn(min = 442.dp)) {
                            Row(Modifier.background(p.soft).padding(vertical = 8.dp)) {
                                listOf(t("账户", "Account"), t("已实现", "Realized"), t("浮动", "Open"), t("合计", "Total")).forEachIndexed { i, label ->
                                    Text(label, Modifier.width(if (i == 0) 137.dp else 102.dp).padding(horizontal = 6.dp), fontSize = 12.sp,
                                        color = p.sub, textAlign = if (i == 0) TextAlign.Start else TextAlign.End)
                                }
                            }
                            group.members().forEach { key ->
                                val pnl = view.pnl[key]
                                Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.width(137.dp).padding(start = 6.dp)) {
                                        Text(view.label(key), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(view.accounts.firstOrNull { it.account == key }.channel(key), fontSize = 11.sp, color = p.sub,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    listOf(pnl?.realized, pnl?.floating, pnl?.total).forEach { amount ->
                                        Text(workbenchMoney(amount), Modifier.width(102.dp).padding(end = 6.dp),
                                            textAlign = TextAlign.End, fontSize = 13.sp, color = p.tone(amount), maxLines = 1)
                                    }
                                }
                                HorizontalDivider(Modifier.width(443.dp), color = p.rule)
                            }
                        }
                        Text(t("汇总主账户和全部跟单账户的券商当日盈亏，包含独立交易。缺少回报或交易日不一致时，相应合计显示为 —。曲线从打开本组时开始记录。",
                            "Broker day P&L includes all trades in the leader and follower accounts. Missing figures or conflicting session dates show as —. The chart starts when you open this group."),
                            Modifier.background(p.soft, RoundedCornerShape(8.dp)).padding(12.dp), color = p.sub, fontSize = 13.sp)
                    }
                    HorizontalDivider(color = p.rule)
                    Row(Modifier.fillMaxWidth().padding(22.dp, 16.dp), horizontalArrangement = Arrangement.End) {
                        WorkbenchButton(t("查看当前持仓", "Show positions"), "layers", "copy-pnl-positions", primary = true, onClick = positions)
                    }
                }
            }
        }
    }
}
