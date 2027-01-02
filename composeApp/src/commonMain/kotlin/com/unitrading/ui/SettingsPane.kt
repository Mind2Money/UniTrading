package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.ui.LocalizedText as Text

internal enum class SettingsDetail { SHORTCUTS, RISK, LIMITS, COOLDOWN, THEME, CANDLE_COLORS, AXIS_COLORS, DIVIDER, TIME_ZONE, SESSION, ORDER_LAYOUT, CHART_CACHE, REPLAY_CACHE, GUIDES }

/** Escape, system back and the back arrow all return to the same scroll position. */
internal class SettingsNavigation(private val onExit: (() -> Unit)? = null) {
    var startOnAppearance = false
    // Activity replaces SettingsPage inside the same window. Retain only that window's
    // draft, never carry it over to a different chart, workspace or dialog.
    private var appearance: Pair<Triple<String, String, String>, AppearanceForm>? = null
    fun appearanceFor(id: Triple<String, String, String>, create: () -> AppearanceForm): AppearanceForm {
        appearance?.takeIf { it.first == id }?.let { return it.second }
        return create().also { appearance = id to it }
    }
    var detail by mutableStateOf<SettingsDetail?>(null)
    var canGoBack = true
    fun back() { if (canGoBack) finish() }
    fun finish() { detail = null; onExit?.invoke() }
}

@Composable
internal fun SettingsPane(
    title: String, navigation: SettingsNavigation, enabled: Boolean = true, backTag: String? = null,
    actions: @Composable RowScope.() -> Unit = {}, scroll: Boolean = true,
    saveAction: (@Composable RowScope.() -> Unit)? = null, cancelTag: String? = null,
    applyToAll: (() -> Unit)? = null, applyEnabled: Boolean = enabled,
    content: @Composable ColumnScope.() -> Unit,
) {
    SideEffect { navigation.canGoBack = enabled }
    NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), onBackCompleted = navigation::back)
    val colors = TradingColors
    Column(Modifier.fillMaxSize().background(colors.Surface).imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionIcon(AppIcons.ArrowBack, "返回", backTag, enabled = enabled, iconSize = 21.dp, onClick = navigation::back)
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = colors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            actions()
        }
        DividerLine()
        if (scroll) Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        else content()
        if (saveAction != null) {
            DividerLine()
            val footer = Modifier.fillMaxWidth().testTag("settings-editor-footer").padding(horizontal = 16.dp, vertical = 10.dp)
            if (workspaceDialogs) DialogActions(footer) {
                if (applyToAll != null) DialogCancelButton(applyToAll, Modifier.testTag("settings-editor-apply-all"), enabled = applyEnabled) {
                    Text(reviewText("应用到全部", "Apply to all"))
                }
                DialogCancelButton(navigation::back, Modifier.testTag(cancelTag ?: "settings-editor-cancel"), enabled = enabled) {
                    Text("取消")
                }
                Row(content = saveAction)
            } else FlowRow(footer,
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (applyToAll != null) OutlinedButton(applyToAll, enabled = applyEnabled, shape = MaterialTheme.shapes.small,
                    modifier = Modifier.testTag("settings-editor-apply-all"), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(reviewText("应用到全部", "Apply to all"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(navigation::back, enabled = enabled, shape = MaterialTheme.shapes.small,
                        modifier = Modifier.testTag(cancelTag ?: "settings-editor-cancel"),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) { Text("取消") }
                    saveAction()
                }
            }
        }
    }
}

@Composable
internal fun settingsFieldColors(): TextFieldColors {
    val colors = TradingColors
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = colors.Accent, unfocusedBorderColor = colors.Border,
        focusedContainerColor = colors.Shell, unfocusedContainerColor = colors.Shell,
        focusedLabelColor = colors.Accent, unfocusedLabelColor = colors.Muted,
        focusedTextColor = colors.Ink, unfocusedTextColor = colors.Ink, cursorColor = colors.Accent,
    )
}

@Composable
internal fun SettingsForm(
    navigation: SettingsNavigation, title: String, confirmEnabled: Boolean, onConfirm: () -> Unit,
    dialogTag: String, cancelTag: String, confirmTag: String, dismissEnabled: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().testTag(dialogTag)) {
        SettingsPane(title, navigation, dismissEnabled, scroll = false, cancelTag = cancelTag,
            saveAction = { SettingsSave(confirmTag, confirmEnabled, onConfirm) }, content = content)
    }
}

@Composable
internal fun SettingsSave(tag: String, enabled: Boolean, onSave: () -> Unit) {
    if (workspaceDialogs) DialogActionButton(onSave, Modifier.testTag(tag), enabled = enabled) { Text("保存") }
    else Button(onClick = onSave, enabled = enabled, colors = brandButtonColors(), shape = MaterialTheme.shapes.small,
        modifier = Modifier.testTag(tag).heightIn(min = 36.dp), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
        Text("保存")
    }
}

@Composable
internal fun PanelSearch(value: String, label: String, tag: String, onChange: (String) -> Unit) {
    val colors = TradingColors
    val hint = LocalLanguage.current.render(label)
    BasicTextField(value, onChange, Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = hint },
        singleLine = true, cursorBrush = SolidColor(colors.Accent), textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.Ink),
        decorationBox = { input ->
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).background(colors.Shell, MaterialTheme.shapes.small)
                .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(AppIcons.Search, null, Modifier.size(18.dp), tint = colors.Muted)
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.Muted)
                    input()
                }
                if (value.isNotEmpty()) ActionIcon(AppIcons.Close, "清空搜索", "$tag-clear", Modifier.size(36.dp),
                    tint = colors.Muted, iconSize = 16.dp) { onChange("") }
            }
        })
}
