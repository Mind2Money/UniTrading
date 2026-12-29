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

@Composable
internal fun CopyHealthHeader(view: CopyView, g: CopyGroup) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    var expanded by remember(g.id) { mutableStateOf(false) }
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
            for (f in g.followers) {
                val samples = remember(events, f.account) { events.filter { it.account == f.account }.copyStats() }
                val name = view.accounts.find { it.account == f.account }?.alias?.takeIf(String::isNotBlank) ?: f.account.account
                Text("$name   ·   " + t("${samples.samples} 笔   未跟 ${samples.skipped}", "${samples.samples} fills   ${samples.skipped} skipped"),
                    style = type.labelMedium, color = c.Ink)
                Text(t("平均 ${samples.mean.ms()}   P95 ${samples.p95.ms()}   最大 ${samples.max.ms()}",
                    "Avg ${samples.mean.ms()}   P95 ${samples.p95.ms()}   Max ${samples.max.ms()}"),
                    style = type.bodySmall, color = c.Muted)
            }
            Text(t("按本机今日保留的完整成交回报统计。点开日志可查看各阶段耗时。",
                "Based on completed orders in today's retained local log. Open Activity for stage times."),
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
            } else Text(t("全部核对后手动启动跟单组", "Start the group manually after review"), style = type.labelMedium)
        }
        DividerLine()
    }
}
