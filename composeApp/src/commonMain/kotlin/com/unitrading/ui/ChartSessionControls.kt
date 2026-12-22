package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartSession
import com.unitrading.chart.ReplaySession
import com.unitrading.chart.replayCutoffText

/** Each chart keeps its own session. */
@Composable
internal fun ChartSessionControls(
    session: ChartSession,
    custom: ReplaySession? = null,
    onSession: (ChartSession) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val chipColors = AssistChipDefaults.assistChipColors(containerColor = colors.surfaceContainerHigh.copy(alpha = .94f),
        labelColor = colors.onSurface, leadingIconContentColor = colors.onSurfaceVariant)
    val customHours = custom?.let { "${replayCutoffText(it.start)}–${replayCutoffText(it.end)}" }
    val regularLabel = if (customHours == null) "RTH" else "RTH · $customHours"
    var sessionOpen by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { sessionOpen = true }, modifier = Modifier.testTag("chart-session-menu"),
            label = { Text(if (session == ChartSession.REGULAR) regularLabel else "ETH") },
            leadingIcon = { Icon(AppIcons.History, "图表交易时段", Modifier.size(18.dp)) },
            colors = chipColors, border = BorderStroke(1.dp, colors.outlineVariant))
        ChartToolMenu(sessionOpen, { sessionOpen = false }, "图表交易时段", AppIcons.History, Modifier) {
            ChartSession.entries.forEach { option ->
                val label = when {
                    option == ChartSession.ELECTRONIC -> "ETH · ${option.label}"
                    custom != null -> "RTH · 自定义时段 · $customHours · ${custom.zone.id}"
                    else -> "RTH · ${option.label}"
                }
                ChartToolItem(text = { Text(label) },
                    onClick = { sessionOpen = false; onSession(option) },
                    trailingIcon = { if (option == session) Icon(AppIcons.Check, "当前时段", tint = colors.primary) },
                    modifier = Modifier.testTag("chart-session-${option.name}"))
            }
        }
    }
}

@Composable
internal fun RangeRthNotice(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("chart-session-range-notice"),
        title = { Text("Range K 交易时段") },
        text = { Text("Range K 暂不支持 RTH，请先切换时间周期。") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("确定") } },
    )
}
