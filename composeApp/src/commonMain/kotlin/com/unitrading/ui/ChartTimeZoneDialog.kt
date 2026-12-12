package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartTimeZone
import kotlinx.coroutines.launch

@Composable
internal fun ChartTimeZoneDialog(title: String, selected: ChartTimeZone, atMs: Long?, tag: String,
    onDismiss: () -> Unit, regionsFirst: Boolean = false, onSelect: suspend (ChartTimeZone) -> Boolean) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val (regions, offsets) = remember { ChartTimeZone.entries.partition { it.fixedOffsetHours == null } }
    val groups = listOf("整数 UTC 时区" to offsets, "地区时区（按当地规则）" to regions)
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup().testTag("$tag-options")) {
            if (saveFailed) Text("时区保存失败，请重试。", color = MaterialTheme.colorScheme.error)
            for ((heading, zones) in if (regionsFirst) groups.asReversed() else groups) {
                Text(heading, style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
                for (zone in zones) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                        selected = zone == selected, enabled = !saving, role = Role.RadioButton,
                        onClick = {
                            if (!saving) {
                                saving = true
                                saveFailed = false
                                scope.launch {
                                    try {
                                        if (onSelect(zone)) onDismiss() else saveFailed = true
                                    } finally { saving = false }
                                }
                            }
                        }
                    ).padding(horizontal = 8.dp).testTag("$tag-${zone.name}"), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(zone == selected, onClick = null, enabled = !saving)
                        Spacer(Modifier.width(12.dp))
                        Text(zone.labelAt(atMs))
                    }
                }
            }
        } },
        confirmButton = { TextButton(onDismiss, enabled = !saving) { Text("关闭") } },
    )
}
