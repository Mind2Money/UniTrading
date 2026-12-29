package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.ReplayRecord
import com.unitrading.broker.*
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.time.Instant

@Composable
internal fun ReplayRecordsPicker(
    records: List<ReplayRecord>, temporaryIds: Set<String>, onOpen: (ReplayRecord) -> Unit,
    onDelete: (ReplayRecord) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val desktop = desktopReview
    val visible = if (!desktop || query.isBlank()) records else records.filter {
        it.symbol.contains(query.trim(), true) || it.description.contains(query.trim(), true)
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        ChartSettingsPanel("选择回放记录", AppIcons.ReplayEntry, "replay-records", 560.dp,
            "replay-records-close", onDismiss, emptyList(), 0, { "" }, {}, footer = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClear, enabled = records.isNotEmpty() && (!desktop || query.isBlank()), modifier = Modifier.testTag("replay-records-clear"),
                        colors = ButtonDefaults.textButtonColors(contentColor = TradingColors.Loss)) {
                        Icon(AppIcons.DeleteSweep, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("全部删除")
                    }
                    Spacer(Modifier.weight(1f))
                    if (workspaceDialogs) DialogCancelButton(onDismiss) { Text("关闭") }
                    else TextButton(onDismiss) { Text("关闭") }
                }
            }) { side ->
            val colors = TradingColors
            val type = MaterialTheme.typography
            Column(Modifier.padding(horizontal = side).padding(bottom = 12.dp).weight(1f, fill = false)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("回放记录", Modifier.weight(1f), style = type.titleSmall, color = colors.Ink)
                    Text(records.size.toString(), Modifier.background(colors.Selection, MaterialTheme.shapes.small)
                        .padding(horizontal = 9.dp, vertical = 3.dp), style = type.labelMedium, color = colors.Accent)
                }
                if (desktop) Column(Modifier.padding(bottom = 10.dp)) {
                    PanelSearch(query, reviewText("按品种或备注搜索", "Symbol or notes"), "replay-record-search") { query = it }
                }
                if (temporaryIds.isNotEmpty()) Text("临时记录将在关闭回放后清除", Modifier.padding(bottom = 8.dp),
                    style = type.bodySmall, color = colors.Muted)
                Surface(shape = MaterialTheme.shapes.medium, color = colors.Surface,
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.Border)) {
                    if (visible.isEmpty()) Box(Modifier.fillMaxWidth().padding(26.dp), contentAlignment = Alignment.Center) {
                        Text(if (query.isNotBlank()) reviewText("无匹配记录", "No matches") else "暂无已保存的回放记录", color = colors.Muted, style = type.bodyMedium)
                    } else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                        items(visible, key = { it.id }) { saved ->
                            if (saved != visible.first()) DividerLine()
                            val amount = saved.finalEquityMicros?.minus(saved.initialMicros)
                            Row(Modifier.fillMaxWidth().testTag("replay-record-${saved.id}").clickable { onOpen(saved) }
                                .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(saved.symbol, style = type.titleSmall, color = colors.Ink, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        Text(if (saved.id in temporaryIds) "临时" else saved.status,
                                            Modifier.background(colors.Selection, MaterialTheme.shapes.extraSmall).padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = type.labelSmall, color = colors.Accent, maxLines = 1)
                                    }
                                    Text(Instant.fromEpochMilliseconds(saved.savedAtMs).toString().replace('T', ' ').take(16) + " UTC",
                                        style = type.bodySmall, color = colors.Muted)
                                    if (saved.description.isNotBlank()) androidx.compose.material3.Text(saved.description,
                                        color = colors.Muted, style = type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    if (amount != null) Text(money(amount, true) + " " + saved.currency, style = type.labelMedium, color = colors.pnl(amount))
                                    Text("${saved.trades.size} 笔", style = type.bodySmall, color = colors.Muted)
                                }
                                ActionIcon(AppIcons.Delete, "删除回放记录", "replay-record-delete-${saved.id}",
                                    Modifier.size(40.dp), tint = colors.Muted, iconSize = 18.dp) { onDelete(saved) }
                                Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.Muted)
                            }
                        }
                    }
                }
            }
        }
    }
}
