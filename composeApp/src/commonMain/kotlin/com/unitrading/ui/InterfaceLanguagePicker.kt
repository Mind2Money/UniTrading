package com.unitrading.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.InterfaceLanguage
import com.unitrading.app.TradingPreferencesController
import kotlinx.coroutines.launch

@Composable
internal fun InterfaceLanguagePicker(preferences: TradingPreferencesController, settingsRow: Boolean = false) {
    val language = LocalInterfaceLanguage.current
    val saving by preferences.saving.collectAsState()
    val error by preferences.error.collectAsState()
    var open by remember { mutableStateOf(false) }
    var writeFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun show() { writeFailed = false; open = true }
    if (settingsRow) {
        SettingsRow("界面语言", language.nativeName, AppIcons.Language, "interface-language", ::show, navigates = true)
    } else {
        TextButton(::show, Modifier.testTag("interface-language")) {
            Icon(AppIcons.Language, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            LocalizedText("语言 / Language")
        }
    }
    if (open) AlertDialog(
        onDismissRequest = { if (!saving) open = false },
        title = { LocalizedText("界面语言") },
        text = {
            Column(Modifier.selectableGroup()) {
                for (option in InterfaceLanguage.entries) {
                    val selected = option == language
                    ListItem(
                        headlineContent = { LocalizedText(option.nativeName) },
                        leadingContent = { RadioButton(selected, onClick = null, enabled = !saving) },
                        modifier = Modifier.testTag("language-${option.tag}").selectable(selected, !saving, Role.RadioButton) {
                            if (selected) open = false
                            else scope.launch {
                                if (preferences.setLanguage(option)) open = false else writeFailed = true
                            }
                        },
                    )
                }
                if (writeFailed) error?.let { LocalizedText(it) }
            }
        },
        confirmButton = { TextButton({ open = false }, enabled = !saving) { LocalizedText("关闭") } },
    )
}
