package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*

@Composable
private fun Preference(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Checkbox(checked, change, Modifier.size(30.dp))
    }
}

@Composable
internal fun CopyActivity(view: CopyView, save: (CopyPreferences) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    var query by remember { mutableStateOf("") }
    var issues by remember { mutableStateOf(false) }
    var linked by remember { mutableStateOf<Pair<String?, String>?>(null) }
    var preferences by remember { mutableStateOf(false) }
    val rows = remember(view.events, view.logs, query, issues, linked) {
        val events = view.events.ifEmpty { view.logs.map { legacyCopyEvent(it, System.currentTimeMillis()) } }
        val match = linked
        if (match != null) events.filter { it.group == match.first && (it.masterFill == match.second || match.second in it.sources) }
        else events.filter { it.matches(query, issues) }
    }
    // A new query starts at the top. Do not request an imperative scroll during composition.
    val list = remember(query, linked, issues) { androidx.compose.foundation.lazy.LazyListState() }
    LazyColumn(Modifier.fillMaxSize().testTag("copy-log"), state = list,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        item {
            AlertInput(t("筛选日志", "Filter activity"), "copy-filter", query, Modifier.fillMaxWidth(),
                placeholder = t("账户、合约、日期或成交编号", "Account, symbol, date or fill ID")) {
                query = it
                linked = null
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(issues, { issues = it; linked = null }, Modifier.size(30.dp).testTag("copy-issues"))
                Text(t("仅异常", "Issues"), style = type.bodySmall)
                Spacer(Modifier.weight(1f))
                Text(t("${rows.size} 条", "${rows.size} events"), color = c.Muted, style = type.bodySmall)
                TextButton({ preferences = !preferences }, Modifier.testTag("copy-preferences")) {
                    Text(t("日志与提醒", "Preferences"))
                }
            }
            val pref = view.preferences
            if (preferences) {
                Text(t("本机保留 30 天，最多保留以下条数", "Local retention · 30 days, up to"),
                    color = c.Muted, style = type.bodySmall)
                SegmentedChoice(listOf(1000, 5000, 20000), pref.eventLimit, { it.toString() },
                    { "copy-retain-$it" }, { save(pref.copy(eventLimit = it)) }, Modifier.fillMaxWidth())
                Preference(t("桌面异常通知", "Desktop alerts"), pref.desktopAlerts) {
                    save(pref.copy(desktopAlerts = it))
                }
                Preference(t("严重异常提示音", "Critical alert sound"), pref.sound) { save(pref.copy(sound = it)) }
                Preference(t("正常成交通知", "Fill notifications"), pref.notifyFills) { save(pref.copy(notifyFills = it)) }
            }
            if (view.archiveError) Text(t("日志存储异常，请检查本地存储，导出内容可能不完整。",
                "Storage error. Exported events may be incomplete."), color = c.Loss, style = type.bodySmall)
            Text(t("设置中可导出全部保留日志。", "Export retained events in Settings."),
                Modifier.padding(bottom = 6.dp), color = c.Muted, style = type.bodySmall)
            linked?.let { match ->
                TextButton({ linked = null }) { Text(t("主成交 ${match.second} · 返回全部", "Leader fill ${match.second} · Back")) }
                val group = view.groups.singleOrNull { it.id == match.first }
                val accounts = (group?.followers.orEmpty().map { it.account } + rows.mapNotNull { it.account }).distinct()
                for (account in accounts) {
                    val name = view.accounts.find { it.account == account }?.alias?.takeIf(String::isNotBlank) ?: account.account
                    val receipts = rows.filter { it.account == account }
                    val results = receipts.mapNotNull { row ->
                        val r = row.receipt
                        when {
                            row.kind == CopyEventKind.SKIP -> t("未跟", "Skipped")
                            r != null && r.cumulative == r.requested -> t("已成交", "Filled") + " ${r.requested / 100}"
                            else -> null
                        }
                    }.distinct()
                    val summary = when {
                        results.isNotEmpty() -> results.joinToString(" / ")
                        receipts.any { it.receipt != null } -> t("部分成交", "Partial")
                        else -> t("暂无确认结果", "No confirmed result")
                    }
                    Text("$name  ·  $summary", color = c.Ink, style = type.bodySmall)
                }
            }
            if (rows.isEmpty()) Text(t("没有符合条件的记录", "No matching events"),
                Modifier.padding(top = 12.dp), style = type.bodyMedium, color = c.Muted)
        }
        items(rows) { e ->
            DividerLine()
            SelectionContainer {
                Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val line = e.line
                    if ("  " in line) Text(line.substringBefore("  "), style = type.labelSmall, color = c.Muted)
                    Text(line.substringAfter("  "), style = type.bodySmall, color = if (e.issue) c.Loss else c.Ink)
                    e.receipt?.driftTicks?.let { ticks ->
                        val value = String.format(java.util.Locale.ROOT, "%+.2f", ticks)
                        Text(t("成交滑点 $value 跳（正值为不利）", "Slippage $value ticks (+ adverse)"),
                            style = type.labelMedium, color = if (ticks > 0) c.Caution else c.Muted)
                    }
                }
            }
            if (linked == null) for (id in e.sources.ifEmpty { listOfNotNull(e.masterFill) }.filter { it.isNotBlank() }.distinct()) {
                TextButton({ linked = e.group to id }, Modifier.height(32.dp), contentPadding = PaddingValues(0.dp)) {
                    Text(t("查看主成交 $id 的全部跟随结果", "All results for leader fill $id"), style = type.labelMedium)
                }
            }
        }
    }
}
