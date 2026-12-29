package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.broker.MarketSnapshot

@Composable
internal fun ConnectionStatusControl(market: MarketSnapshot, compact: Boolean, busy: Boolean, onSync: (() -> Unit)?,
    tradingWarning: String? = null) {
    val language = LocalLanguage.current
    var expanded by remember { mutableStateOf(false) }
    val colors = TradingColors
    val ready = market.connected && market.tradingReady
    val label = if (!market.connected) "已断开" else if (ready) "已连接" else "交易未就绪"
    val color = if (ready) colors.Profit else colors.Loss
    Box {
        val description = "连接状态：$label，点击查看详情"
        Row {
            tradingWarning?.let { StatusBadge(it, colors.Loss, Modifier.padding(vertical = 6.dp).testTag("hyperprop-trading-unavailable")) }
            if (compact) IconButton({ expanded = !expanded }, Modifier.testTag("connection-status").semantics { contentDescription = language.render(description) }) { StatusDot(color, size = 10.dp) }
            else TextButton({ expanded = !expanded }, Modifier.testTag("connection-status").semantics { contentDescription = language.render(description) }) {
                StatusDot(color)
                Spacer(Modifier.width(8.dp))
                Text(label, color = color)
            }
        }
        if (LocalChartPlatform.current != ChartPlatform.DESKTOP && !LocalTabletWorkspace.current) {
            WorkspaceDropdown(expanded, { expanded = false }, Modifier.widthIn(min = 240.dp, max = 360.dp).testTag("connection-details")) {
                Text(market.statusMessage.ifBlank { label }, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
                if (onSync != null) WorkspaceMenuItem(text = { Text(if (busy) "正在同步…" else "同步账户") },
                    enabled = !busy && market.connected, modifier = Modifier.testTag("resynchronize-account"),
                    leadingIcon = { Icon(AppIcons.Sync, contentDescription = null) },
                    onClick = { expanded = false; onSync() })
            }
        } else {
            FlowDropdown(expanded, { expanded = false }, Modifier.width(310.dp).testTag("connection-details")) {
                val shape = MaterialTheme.shapes.small
                val segments = market.statusMessage.split('·').map { it.trim() }.filter { it.isNotEmpty() }
                    .dropWhile { it == label || it == "已连接" || it == "已断开" || it == "交易未就绪" }
                val mode = segments.indexOfFirst { it.endsWith("持仓") && it.length <= 8 }
                val provider = segments.firstOrNull() in listOf("Rithmic", "Tradovate", "TDV", "Hyperprop")
                val identity = when {
                    mode > 0 -> segments.take(mode)
                    provider && segments.size > 1 && segments[1].all { it.code < 128 } -> segments.take(2)
                    provider -> segments.take(1)
                    else -> emptyList()
                }
                val detail = segments.drop(if (mode >= 0) mode + 1 else identity.size).joinToString(" · ")
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(reviewText("连接状态", "Connection"), Modifier.weight(1f), color = colors.Ink,
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Row(Modifier.background(color.copy(.10f), shape).padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StatusDot(color, size = 7.dp)
                            Text(label, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    if (identity.isNotEmpty() || mode >= 0) Row(Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(identity.joinToString(" · "), Modifier.weight(1f), fontSize = 13.sp, color = colors.Ink)
                        if (mode >= 0) Text(segments[mode], color = colors.Muted, fontSize = 12.sp,
                            modifier = Modifier.background(colors.Shell, shape).padding(horizontal = 7.dp, vertical = 3.dp))
                    }
                    if (detail.isNotEmpty()) Row(Modifier.fillMaxWidth().background(colors.Shell, shape)
                        .padding(horizontal = 9.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Icon(AppIcons.Info, null, Modifier.padding(top = 1.dp).size(16.dp),
                            tint = if (ready) colors.Accent else colors.Loss)
                        Text(detail, Modifier.weight(1f), color = colors.Ink, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
                if (onSync != null) {
                    Spacer(Modifier.height(6.dp))
                    DividerLine()
                    val canSync = !busy && market.connected
                    val ink = if (canSync) colors.Accent else colors.Muted
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 7.dp)
                        .height(if (LocalTabletWorkspace.current) 42.dp else 36.dp).clip(shape)
                        .background(if (canSync) colors.Selection else colors.Shell)
                        .testTag("resynchronize-account")
                        .clickable(enabled = canSync, role = Role.Button) { expanded = false; onSync() },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)) {
                        Icon(AppIcons.Sync, contentDescription = null, Modifier.size(16.dp), tint = ink)
                        Text(if (busy) "正在同步…" else "同步账户", color = ink, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
