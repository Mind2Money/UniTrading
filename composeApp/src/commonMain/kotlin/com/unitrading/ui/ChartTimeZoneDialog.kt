package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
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
    onDismiss: () -> Unit, regionsFirst: Boolean = false, navigation: SettingsNavigation? = null,
    onSelect: suspend (ChartTimeZone) -> Boolean) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val (regions, offsets) = remember { ChartTimeZone.entries.partition { it.fixedOffsetHours == null } }
    val groups = listOf("整数 UTC 时区" to offsets, "地区时区（按当地规则）" to regions)
    var query by remember { mutableStateOf("") }
    val language = LocalLanguage.current
    val options: @Composable () -> Unit = {
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup().testTag("$tag-options")) {
            if (saveFailed) Text("时区保存失败，请重试。", color = MaterialTheme.colorScheme.error)
            var matches = 0
            for ((heading, all) in if (regionsFirst) groups.asReversed() else groups) {
                val zones = all.filter { language.render(it.labelAt(atMs)).contains(query.trim(), ignoreCase = true) }
                if (zones.isEmpty()) continue
                matches += zones.size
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
            if (matches == 0) Text("没有匹配的时区", color = TradingColors.Muted)
        }
    }
    if (navigation != null) SettingsPane(title, navigation, !saving, scroll = false) {
        Column(Modifier.weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PanelSearch(query, "搜索时区", "$tag-search") { query = it }
            key(query) { options() }
        }
    } else AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = options,
        confirmButton = { TextButton(onDismiss, enabled = !saving) { Text("关闭") } },
    )
}
