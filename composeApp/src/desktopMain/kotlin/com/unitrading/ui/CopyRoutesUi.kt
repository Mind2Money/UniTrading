package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.app.*

@Composable
internal fun CopyRouteRows(view: CopyView, group: CopyGroup, key: CopyAccount,
                           recover: ((CopyRouteKey) -> Unit)?) {
    val t = copyWords()
    val c = TradingColors
    val routes = view.routes.filterKeys { it.account == key }
    var selected by remember(group.id, key) { mutableStateOf<CopyRouteKey?>(null) }
    if (routes.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 8.dp)
            .background(c.Raised, MaterialTheme.shapes.small).padding(horizontal = 10.dp, vertical = 4.dp)) {
            for ((route, status) in routes.entries.sortedBy { it.value.mode == CopyRouteMode.READY }) {
                val fault = status.mode != CopyRouteMode.READY
                val name = when (status.mode) {
                    CopyRouteMode.READY -> t("正常", "Ready")
                    CopyRouteMode.MANAGE -> t("仅管理持仓", "Exits only")
                    CopyRouteMode.STOPPED -> t("已暂停", "Paused")
                }
                val tint = if (fault) c.Caution else c.Profit
                Row(Modifier.fillMaxWidth().heightIn(min = 28.dp)
                    .testTag("copy-route-${key.account}-${route.symbol}"), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusDot(tint, size = 6.dp)
                    Text(route.symbol, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold, color = c.Ink)
                    Text(name, color = tint, style = MaterialTheme.typography.labelMedium)
                    if (fault && recover != null) {
                        TextButton({ selected = route }, Modifier.height(32.dp)
                            .testTag("copy-resume-${key.account}-${route.symbol}"),
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text(t("核对恢复", "Review"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                if (fault && status.note.isNotBlank()) Text(status.note, color = c.Caution,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 6.dp))
            }
        }
    }
    selected?.let { route ->
        val current = routes[route]
        if (current != null && current.mode != CopyRouteMode.READY && recover != null) {
            val delivery = copyDelivery(route.symbol)
            val target = listOf(group.master, key).map { view.books[it] }
            val flat = target.all { book -> book?.complete == true && book.rows.none { copyDelivery(it.symbol) == delivery } }
            ActionDialog(t("恢复单个合约", "Resume contract"), AppIcons.PlayArrow,
                t("确认恢复", "Resume"), { selected = null }, {
                    selected = null
                    recover(route)
                }, tag = "copy-route-resume-confirm", cancelTag = "copy-route-resume-cancel", enabled = flat) {
                val name = view.accounts.firstOrNull { it.account == key }?.alias?.takeIf { it.isNotBlank() } ?: key.account
                ReviewSummary("$name · ${route.symbol}", current.note)
                ReviewNote(t.stopRule(group.requireStop), if (group.requireStop) c.Muted else c.Caution)
                ReviewNote(t("仅恢复这个账户和合约。确认后从下一笔新成交开始，不补跟历史成交。其他合约保持原状。",
                    "Only this account and contract will resume. Past fills are skipped. Other contracts stay unchanged."))
                if (!flat) ReviewNote(t("请先核对并清空主从双方该合约的持仓和挂单。",
                    "Check both accounts and clear positions and orders for this contract."), c.Caution)
            }
        }
    }
}

@Composable
internal fun CopyBookSummary(book: CopyBook?, manual: Boolean, reviewing: Boolean, stopped: Set<String>) {
    if (book == null) return
    val t = copyWords()
    val c = TradingColors
    if (!book.complete) Text(t("持仓或挂单数据不完整，请到交易通道核对。", "Incomplete book. Check the broker."),
        style = MaterialTheme.typography.bodySmall, color = c.Caution)
    for (row in book.rows) {
        val label = when {
            !row.inScope -> t("范围外，未操作", "Outside scope")
            row.unresolved -> t("归属待核对", "Review ownership")
            row.noStop -> t("无止损", "No stop")
            !row.covered -> t("保护待核对", "Check protection")
            (manual || row.symbol in stopped) && !reviewing -> t("需手动管理", "Manual management")
            else -> ""
        }
        val side = if (row.net > 0) "+" else ""
        Text(listOf("${row.symbol}  $side${row.net / 100}", t("挂单 ${row.entries}", "Entries ${row.entries}"),
            t("保护 ${row.protections}", "Exits ${row.protections}"), label)
            .filter { it.isNotEmpty() }.joinToString(" · "), Modifier.testTag("copy-book-${row.symbol}"),
            style = MaterialTheme.typography.bodySmall, color = if (label.isNotEmpty()) c.Caution else c.Muted)
    }
}
