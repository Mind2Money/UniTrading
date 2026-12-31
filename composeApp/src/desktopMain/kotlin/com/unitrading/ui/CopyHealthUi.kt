package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import java.time.LocalDate
import java.time.ZoneId

private fun String?.orDash() = this ?: "—"
private fun Long?.ms() = this?.let { "${it}ms" }.orDash()
private fun Double?.ticks() = this?.let { String.format(java.util.Locale.ROOT, "%.2f", it) }.orDash()
private fun CopyQuality.rate() = success?.let { String.format(java.util.Locale.ROOT, "%.1f%%", it) }.orDash()
internal fun CopyOperation.label(t: CopyWords) = when (this) {
    CopyOperation.OPEN -> t("开仓", "Open")
    CopyOperation.ADD -> t("加仓", "Add")
    CopyOperation.REDUCE -> t("减仓", "Reduce")
    CopyOperation.CLOSE -> t("平仓", "Close")
    CopyOperation.REPAIR -> t("独立仓处理", "Independent exit")
}
private fun CopySkip.label(t: CopyWords) = when (this) {
    CopySkip.PRICE -> t("报价", "Price")
    CopySkip.DELAY -> t("超时", "Delay")
    CopySkip.QUOTA -> t("额度", "Limit")
    CopySkip.PROTECTION -> t("保护", "Protection")
    CopySkip.OUTSIDE -> t("外部交易", "External")
    CopySkip.REJECTED -> t("未通过", "Rejected")
    CopySkip.OTHER -> t("其他", "Other")
}

@Composable
private fun QualityLine(title: String, rows: List<CopyEvent>) {
    val type = MaterialTheme.typography
    val c = TradingColors
    val stat = remember(rows) { rows.copyStats() }
    val quality = remember(rows) { rows.quality() }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = c.Ink, style = type.labelMedium)
        Text("${quality.filled}/${quality.resolved}  ·  ${quality.rate()}  ·  ${stat.mean.ms()}",
            color = c.Muted, style = type.bodySmall)
    }
}

@Composable
internal fun CopyHealthHeader(view: CopyView, g: CopyGroup, initiallyExpanded: Boolean = false) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    var expanded by remember(g.id) { mutableStateOf(initiallyExpanded) }
    val running = view.runningFollowers[g.id].orEmpty()
    val today = LocalDate.now()
    val events = remember(view.events, g.id, today) {
        val since = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        view.events.filter { it.group == g.id && it.at >= since }
    }
    val stats = remember(events) { events.copyStats() }
    val review = view.copyFaults().count { it in g.members() }
    val synced = g.followers.count { f ->
        val routes = view.routes.keys.filter { it.account == f.account }
        routes.isNotEmpty() && routes.all { view.routes[it]?.mode == CopyRouteMode.READY &&
            view.difference(g, f, it.symbol)?.difference == 0L }
    }
    val positions = running.flatMap { view.books[it]?.rows.orEmpty() }.filter { it.inScope && it.net != 0L }
    val coverage = if (positions.isEmpty()) "—" else "${positions.count { it.covered }}/${positions.size}"
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
        .testTag("copy-health-${g.id}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 30.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            StatusDot(if (review > 0) c.Loss else if (running.isEmpty()) c.Muted else c.Profit)
            Text(t("运行 ${running.size}/${g.followers.size}", "Active ${running.size}/${g.followers.size}"),
                style = type.labelMedium, fontWeight = FontWeight.SemiBold, color = c.Ink)
            Text(t("同步 $synced/${running.size}", "Synced $synced/${running.size}"), color = c.Muted, style = type.labelMedium)
            Text(t("止损覆盖 $coverage", "Stops $coverage"), color = c.Muted, style = type.labelMedium)
            Spacer(Modifier.weight(1f))
            if (review > 0) Text(t("异常 $review", "Issues $review"), color = c.Loss, style = type.labelMedium)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                t("今日执行统计", "Today’s execution stats"), Modifier.size(16.dp), c.Muted)
        }
        Text(t("今日均值 ${stats.mean.ms()}  ·  P95 ${stats.p95.ms()}  ·  未跟 ${stats.skipped}",
            "Today ${stats.mean.ms()} avg  ·  P95 ${stats.p95.ms()}  ·  Skipped ${stats.skipped}"),
            style = type.bodySmall, color = if (stats.skipped > 0) c.Caution else c.Muted)
        if (expanded) {
            DividerLine()
            Text(t("开仓与加仓限制   ${g.maxDelayMs}ms  /  ${g.maxDriftTicks} 跳",
                "Entry & add limits   ${g.maxDelayMs}ms  /  ${g.maxDriftTicks} ticks"), style = type.bodySmall)
            val outcomes = remember(events) { events.filter { it.kind == CopyEventKind.SKIP || it.receipt != null } }
            val quality = remember(outcomes) { outcomes.quality() }
            Text(t("全部成交 / 已知结果  ·  成功率  ·  平均耗时", "Filled / resolved  ·  Success  ·  Mean latency"),
                style = type.bodySmall, color = c.Muted)
            for ((path, rows) in remember(outcomes) { outcomes.filter { it.channel != null && it.action != CopyOperation.REPAIR }
                .groupBy { it.channel.orEmpty() }.toSortedMap() }) QualityLine(path, rows)
            for (action in CopyOperation.entries) {
                val rows = remember(outcomes, action) { outcomes.filter { it.action == action } }
                if (rows.isNotEmpty() && action != CopyOperation.REPAIR) QualityLine(action.label(t), rows)
            }
            if (quality.missed > 0) Text(quality.reasonCounts.entries.joinToString("  ·  ") {
                "${it.key.label(t)} ${it.value}"
            }, color = c.Caution, style = type.bodySmall)
            for (f in g.followers) {
                val rows = remember(outcomes, f.account) { outcomes.filter { it.account == f.account } }
                val samples = remember(rows) { rows.copyStats() }
                val summary = remember(rows) { rows.quality() }
                val name = view.accounts.find { it.account == f.account }?.alias?.takeIf(String::isNotBlank) ?: f.account.account
                DividerLine()
                QualityLine(name, rows)
                val net = remember(rows, view.closed, g.master) { rows.matchedNet(g.master, f.account, view.closed) }
                Text(t("不利滑点  均值 ${summary.meanAdverse.ticks()}  /  最大 ${summary.maxAdverse.ticks()} 跳",
                    "Adverse slippage  Avg ${summary.meanAdverse.ticks()}  /  Max ${summary.maxAdverse.ticks()} ticks"),
                    style = type.bodySmall, color = c.Muted)
                Text(t("已实现净盈亏差（子 − 主） ${copyBalance(net?.difference)} · 已匹配 ${net?.matched ?: 0} 对",
                    "Realized net Δ (follower − leader) ${copyBalance(net?.difference)} · ${net?.matched ?: 0} pairs"),
                    style = type.bodySmall, color = c.Muted)
                Text(t("平均 ${samples.mean.ms()}   P95 ${samples.p95.ms()}   最大 ${samples.max.ms()}",
                    "Avg ${samples.mean.ms()}   P95 ${samples.p95.ms()}   Max ${samples.max.ms()}"),
                    style = type.bodySmall, color = c.Muted)
            }
            Text(t("统计本机今日记录。成功率按全部成交与明确未跟的笔数计算，待确认和独立仓处理除外。不利滑点按成交量加权。净盈亏仅比较开平两端均可核对的实际金额，未按倍数调整。",
                "Today’s local log. Success uses completed and missed orders, excluding pending orders and independent exits. Adverse ticks are volume-weighted. Actual net P&L requires both legs matched, without scaling."),
                style = type.bodySmall, color = c.Muted)
        }
    }
    DividerLine()
}

@Composable
internal fun CopyReviewBook(t: CopyWords, book: CopyBook?) {
    val c = TradingColors
    if (book?.complete != true) {
        Text(t("等待完整持仓与挂单", "Waiting for complete book"), color = c.Caution, style = MaterialTheme.typography.bodySmall)
        return
    }
    if (book.rows.isEmpty()) Text(t("空仓，无挂单", "Flat, no orders"), style = MaterialTheme.typography.bodySmall, color = c.Profit)
    book.rows.forEach { row -> CopyReviewLeg(t, row) }
}

@Composable
internal fun CopyReviewLeg(t: CopyWords, row: CopyExposureRow) {
    fun lots(v: Long?) = v?.toBigDecimal()?.movePointLeft(2)?.stripTrailingZeros()?.toPlainString().orDash()
    val c = TradingColors
    val note = when {
        !row.inScope -> t("范围外", "Outside scope")
        row.unresolved -> t("待核对", "Review")
        else -> ""
    }
    Text("${row.symbol}  ${lots(row.net)}  ·  " +
        t("挂单 ${row.entries}  保护 ${row.protections}  止损 ${lots(row.stopLots)}  止盈 ${lots(row.targetLots)}",
            "Entries ${row.entries}  Exits ${row.protections}  SL ${lots(row.stopLots)}  TP ${lots(row.targetLots)}") + " $note",
        color = if (row.unresolved || !row.covered) c.Caution else c.Ink, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun CopyRecovery(view: CopyView, group: CopyGroup, resume: (CopyFollower) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    for (f in group.followers) {
        val loss = view.disconnects[f.account] ?: continue
        val name = view.accounts.find { it.account == f.account }?.alias?.takeIf(String::isNotBlank) ?: f.account.account
        Column(Modifier.fillMaxWidth().padding(10.dp).testTag("copy-reconnect-${f.account.account}"),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(t("断线核对 · $name", "Connection review · $name"), fontWeight = FontWeight.SemiBold,
                style = type.titleSmall, color = c.Caution)
            Text(t("断线前最近记录", "Last known before disconnect") + "  " + loss.time.localCopyTime(),
                style = type.bodySmall, color = c.Muted)
            for ((leader, account) in listOf(true to group.master, false to f.account)) {
                val role = if (leader) t("主账户", "Leader") else t("跟随账户", "Follower")
                Text("$role · " + t("断线前", "Before"), color = c.Muted, style = type.labelSmall)
                CopyReviewBook(t, if (leader) loss.leader else loss.follower)
                Text("$role · " + t("当前", "Current"), color = c.Muted, style = type.labelSmall)
                CopyReviewBook(t, view.books[account])
            }
            if (loss.newFills.isNotEmpty()) Text(t("新见成交编号", "New fill IDs") + " · " +
                loss.newFills.takeLast(5).joinToString() + " (${loss.newFills.size})", style = type.bodySmall, color = c.Caution)
            Text(t("不会补跟旧仓。残留仓位请先在交易通道核对，或通过下方「平仓」逐户确认。",
                "No catch-up trades. Review outstanding positions at the broker or use the reviewed Flatten action."),
                style = type.bodySmall, color = c.Muted)
            if (group.id in view.active && f.account !in view.runningFollowers[group.id].orEmpty()) {
                OutlinedButton({ resume(f) }, Modifier.fillMaxWidth().height(34.dp)) {
                    Text(t("核对并恢复此账户", "Review and resume follower"))
                }
            } else Text(t("全部核对后手动启动复制组", "Start the group manually after review"), style = type.labelMedium)
        }
        DividerLine()
    }
}
