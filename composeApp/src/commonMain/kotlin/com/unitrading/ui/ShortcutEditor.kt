package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch

private val modifiers = setOf(Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight,
    Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight)

@Composable
internal fun ShortcutEditor(controller: TradingPreferencesController, navigation: SettingsNavigation) {
    val initial = remember(controller) { controller.preferences.value }
    var draft by remember(controller) { mutableStateOf(initial.effectiveShortcuts) }
    var recording by remember { mutableStateOf<TradingAction?>(null) }
    var recordingHold by remember { mutableStateOf(false) }
    var modifiersOnly by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf("") }
    val saving by controller.saving.collectAsState()
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val colors = TradingColors
    val language = LocalLanguage.current
    fun record(next: TradingAction?) {
        warning = null
        modifiersOnly = false
        recordingHold = false
        recording = next
    }
    fun unbind(action: TradingAction) {
        draft = draft.copy(bindings = draft.bindings - action)
        record(null)
    }
    fun capture(event: KeyEvent): Boolean {
        if (!recordingHold && recording == null) return false
        // Wait for release so a valid chord never flashes a warning or loses its conflict message.
        if (event.key in modifiers) {
            if (event.type == KeyEventType.KeyDown) {
                modifiersOnly = true
            } else if (event.type == KeyEventType.KeyUp && modifiersOnly) {
                modifiersOnly = false
                warning = "不能只绑定 Shift、Alt、Win 或 Ctrl，请搭配其他按键。"
            }
            return true
        }
        if (event.type != KeyEventType.KeyDown) return true
        modifiersOnly = false
        if (recordingHold) {
            val chord = event.replayChord()
            when {
                event.key == Key.Escape -> record(null)
                event.key == Key.Delete || event.key == Key.Backspace -> {
                    draft = draft.copy(replayHoldEnabled = false, replayHoldKey = "Space")
                    record(null)
                }
                chord == null -> warning = "不支持此按键"
                chord != "Space" && !availableTradingKey(chord) -> warning = reservedTradingKey(chord)
                else -> {
                    draft = draft.copy(replayHoldKey = chord)
                    record(null)
                }
            }
            return true
        }
        val action = recording ?: return false
        val chord = event.tradingChord()
        val reserved = if (chord == null) "不支持此按键" else reservedTradingKey(chord)
        val other = chord?.let(draft::ownerOf)?.takeUnless { it == action }
        when {
            event.key == Key.Escape -> record(null)
            event.key == Key.Delete || event.key == Key.Backspace -> unbind(action)
            chord == null -> warning = "不支持此按键"
            reserved != null || other != null -> warning = language.render("快捷键已占用") + " · " + chord +
                " · " + language.render(reserved ?: requireNotNull(other).title)
            else -> {
                draft = draft.copy(bindings = draft.bindings + (action to chord))
                record(null)
            }
        }
        return true
    }
    LaunchedEffect(recording, recordingHold) { if (recording != null || recordingHold) focus.requestFocus() }
    SettingsPane("键盘快捷键", navigation, !saving, "shortcuts-back", scroll = false, actions = {
        ActionIcon(AppIcons.RestartAlt, "恢复默认快捷键", "shortcuts-reset", enabled = !saving, iconSize = 20.dp) {
            record(null)
            draft = TradingShortcuts.from(initial.tradingKeys)
        }
    }, saveAction = {
        SettingsSave("shortcuts-save", !saving && draft.valid && recording == null && !recordingHold) {
            scope.launch { if (controller.setShortcuts(draft)) navigation.finish() }
        }
    }) {
        Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp).onPreviewKeyEvent(::capture)
            .focusRequester(focus).focusable(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Spacer(Modifier.height(2.dp))
            PanelSearch(filter, "搜索动作或快捷键", "shortcuts-search") { record(null); filter = it }
            val message = when {
                error != null -> error.orEmpty()
                warning != null -> warning.orEmpty()
                recording != null || recordingHold -> "按下组合键，Esc 取消，Backspace 清除。"
                !draft.valid -> "预设数量必须大于零，最多两位小数。"
                !initial.keyboardTrading -> "键盘下单已关闭。回放快进可单独开启。"
                else -> "仅图表获得焦点时响应。点击按键可重新绑定。"
            }
            Text(message, Modifier.testTag("shortcuts-status"), style = MaterialTheme.typography.bodySmall,
                color = if (warning != null || error != null || !draft.valid) colors.Loss else colors.Muted)
            val visible = TradingAction.entries.filter {
                language.render(it.title).contains(filter.trim(), ignoreCase = true) ||
                    draft.bindings[it].orEmpty().contains(filter.trim(), ignoreCase = true)
            }
            key(filter) {
                Column(Modifier.fillMaxWidth().weight(1f).padding(bottom = 14.dp).clip(MaterialTheme.shapes.medium)
                    .border(1.dp, colors.Border, MaterialTheme.shapes.medium).verticalScroll(rememberScrollState())) {
                    val showHold = language.render("回放 · 按住快进").contains(filter.trim(), true) ||
                        draft.replayHoldKey.contains(filter.trim(), true)
                    if (showHold) {
                        Row(Modifier.fillMaxWidth().background(colors.Surface).padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("回放 · 按住快进")
                                Text("短按前进一步，长按连续快进，松开停止。", style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                            }
                            OutlinedButton({
                                val start = !recordingHold
                                record(null)
                                recordingHold = start
                            }, Modifier.testTag("shortcut-replay-record"), enabled = !saving) {
                                Text(if (recordingHold) "…" else draft.replayHoldKey)
                            }
                            CompactSwitch(draft.replayHoldEnabled, {
                                record(null)
                                draft = draft.copy(replayHoldEnabled = it)
                            }, Modifier.testTag("shortcut-replay-enable"), enabled = !saving)
                        }
                        if (visible.isNotEmpty()) DividerLine()
                    }
                    if (desktopReview && recordingHold && warning != null) ReviewNote(warning.orEmpty(), colors.Loss)
                    if (!showHold && visible.isEmpty()) Text("没有匹配的动作", Modifier.padding(20.dp), color = colors.Muted)
                    visible.forEachIndexed { index, action ->
                        if (index > 0) DividerLine()
                        val active = action == recording
                        val chord = draft.bindings[action]
                        val preset = action.preset
                        ShortcutRow(action, chord, active, !saving, preset?.let { draft.quantities[it] },
                            onQuantity = { value ->
                                record(null)
                                draft = draft.copy(quantities = draft.quantities.mapIndexed { i, old -> if (i == preset) value else old })
                            }, onRecord = { record(if (active) null else action) }, onClear = { unbind(action) })
                        if (desktopReview && active && warning != null) ReviewNote(warning.orEmpty(), colors.Loss)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutRow(
    action: TradingAction, chord: String?, active: Boolean, enabled: Boolean, quantity: String?,
    onQuantity: (String) -> Unit, onRecord: () -> Unit, onClear: () -> Unit,
) {
    val colors = TradingColors
    val name = LocalLanguage.current.render(action.title)
    val button = MaterialTheme.shapes.small
    BoxWithConstraints(Modifier.fillMaxWidth().background(if (active) colors.Selection else colors.Surface)
        .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)) {
        val narrow = maxWidth < 490.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val controls: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (quantity != null) {
                    BasicTextField(quantity, { if (it.length <= 13) onQuantity(it) },
                        Modifier.width(86.dp).testTag("shortcut-quantity-${action.name}").semantics { contentDescription = name }
                            .background(colors.Shell, button).border(1.dp, if (validShortcutQuantity(quantity)) colors.Border else colors.Loss, button)
                            .padding(horizontal = 6.dp, vertical = 9.dp),
                        enabled = enabled, singleLine = true, cursorBrush = SolidColor(colors.Accent),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center, color = colors.Ink))
                    Spacer(Modifier.width(10.dp))
                }
                Box(Modifier.width(if (narrow) 130.dp else 154.dp).heightIn(min = 36.dp)
                    .clip(button).background(if (active) colors.Selection else colors.Shell)
                    .border(1.dp, if (active) colors.Accent else colors.Border, button)
                    .testTag("shortcut-${action.name}").semantics { contentDescription = name }
                    .clickable(enabled, role = Role.Button, onClick = onRecord).padding(6.dp), contentAlignment = Alignment.Center) {
                    Text(if (active) "请按键…" else chord ?: "设置快捷键",
                        color = if (active || chord != null) colors.Accent else colors.Ink,
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
                }
                if (chord != null || active)
                    ActionIcon(AppIcons.Close, if (active) "取消" else "清除快捷键", "shortcut-clear-${action.name}",
                        Modifier.size(36.dp), enabled, colors.Muted, 16.dp, if (active) onRecord else onClear)
                else Spacer(Modifier.width(36.dp))
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(action.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = colors.Ink)
                    if (action.placesOrder) Text("会下单", Modifier.border(1.dp, colors.Loss.copy(alpha = .45f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 7.dp, vertical = 1.dp), color = colors.Loss, style = MaterialTheme.typography.labelSmall)
                }
                Text(action.help, style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                if (narrow) controls()
            }
            if (!narrow) controls()
        }
    }
}
