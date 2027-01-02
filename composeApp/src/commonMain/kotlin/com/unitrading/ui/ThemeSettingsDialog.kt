package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch

fun TradingPalette.color(role: ThemeColor): Color = when (role) {
    ThemeColor.PAGE -> Shell; ThemeColor.SURFACE -> Surface; ThemeColor.CHART -> Chart; ThemeColor.GRID -> Grid
    ThemeColor.RISE -> Up; ThemeColor.FALL -> Down; ThemeColor.UP -> UpBody; ThemeColor.DOWN -> DownBody; ThemeColor.UP_BORDER -> UpBorder; ThemeColor.DOWN_BORDER -> DownBorder; ThemeColor.UP_WICK -> UpWick; ThemeColor.DOWN_WICK -> DownWick; ThemeColor.PROFIT -> Profit; ThemeColor.LOSS -> Loss
    ThemeColor.ACCENT -> Key; ThemeColor.TEXT -> Ink; ThemeColor.MUTED -> Muted; ThemeColor.STOP -> Stop; ThemeColor.TARGET -> Target
}
// Legacy RGB stays byte-for-byte compatible. Pine also uses a trailing alpha channel.
fun colorHex(color: Color): String {
    val argb = color.toArgb()
    val alpha = argb ushr 24
    return ("#" + (argb and 0xFFFFFF).toString(16).padStart(6, '0') +
        if (alpha == 255) "" else alpha.toString(16).padStart(2, '0')).uppercase()
}

private val themeColorGroups = listOf(
    "图表" to listOf(ThemeColor.CHART, ThemeColor.GRID, ThemeColor.RISE, ThemeColor.FALL),
    "界面" to listOf(ThemeColor.PAGE, ThemeColor.SURFACE, ThemeColor.TEXT, ThemeColor.MUTED, ThemeColor.ACCENT),
    "交易与盈亏" to listOf(ThemeColor.STOP, ThemeColor.TARGET, ThemeColor.PROFIT, ThemeColor.LOSS),
)

/** The welcome screen has no settings host. It uses the same editor in a single window. */
@Composable
internal fun ThemeSettingsDialog(controller: ThemeController, onDismiss: () -> Unit) {
    val navigation = remember { SettingsNavigation(onDismiss) }
    Dialog(navigation::back, DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(contentAlignment = Alignment.Center) {
            val full = maxWidth < 600.dp
            Surface(Modifier.widthIn(max = 836.dp).fillMaxWidth().height(if (full) maxHeight else minOf(780.dp, maxHeight * .9f)),
                shape = if (full) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.large) {
                DesktopPanelTheme { ThemeEditor(controller, navigation) }
            }
        }
    }
}

@Composable
internal fun ThemeEditor(controller: ThemeController, navigation: SettingsNavigation,
    chart: ChartPreferencesController? = null, workspace: String = "main", openWorkspaces: Set<String> = setOf(workspace)) {
    val theme by controller.settings.collectAsState()
    val candles = chart != null
    val overrides = chart?.preferences?.collectAsState()?.value?.displayFor(workspace)?.candleColors.orEmpty()
    val saved = if (candles) theme.copy(colors = theme.colors + overrides) else theme
    val error by (chart?.error ?: controller.error).collectAsState()
    val groups = when {
        candles -> listOf("K 线" to candleParts)
        else -> themeColorGroups
    }
    val scope = rememberCoroutineScope()
    var draft by remember(controller) { mutableStateOf(saved) }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(if (candles) ThemeColor.UP else ThemeColor.CHART) }
    var expanded by remember { mutableStateOf(false) }
    val dark = isSystemInDarkTheme()
    val invalid = draft.colors.filterValues { !it.matches(hexPattern) }.keys
    // Preview only the example. Even a white-on-white draft must leave the editor readable.
    val desktop = desktopReview
    val preview = remember(draft, dark, desktop) { themePalette(draft.copy(colors = draft.colors - invalid), dark, desktop) }
    val colors = TradingColors
    val focus = LocalFocusManager.current
    fun change(role: ThemeColor, hex: String?) {
        if (!busy) draft = draft.copy(colors = if (hex == null) draft.colors - role.name else draft.colors + (role.name to hex))
    }
    fun reset(preset: ThemePreset) {
        draft = if (candles) theme.copy(colors = theme.colors - candleKeys)
            else ThemeSettings(preset, colors = theme.colors.filterKeys { it in candleKeys }, independentCandleParts = true)
    }
    val canSave = invalid.isEmpty() && !busy
    fun commit(all: Boolean) {
        if (!canSave || busy) return
        busy = true
        scope.launch {
            try {
                val ok = if (chart == null) controller.apply(draft) else {
                    val parts = candleParts.associate { it.name to colorHex(preview.color(it)) }
                    chart.updateDisplays(if (all) openWorkspaces else setOf(workspace)) { it.copy(candleColors = parts) }
                }
                if (ok) navigation.finish()
            } finally { busy = false }
        }
    }
    Box(Modifier.fillMaxSize().testTag("theme-settings")) {
        SettingsPane(if (candles) "K 线颜色" else "外观与主题", navigation, !busy, cancelTag = "theme-cancel", scroll = false, actions = {
            ActionIcon(AppIcons.RestartAlt, "恢复此主题默认颜色", "theme-reset", enabled = !busy,
                tint = colors.Muted, iconSize = 20.dp) { reset(draft.preset) }
        }, applyToAll = if (candles) ({ commit(true) }) else null, applyEnabled = canSave, saveAction = {
            SettingsSave("theme-save", canSave) { commit(false) }
        }) {
            if (invalid.isNotEmpty() || error != null) Text(if (invalid.isNotEmpty()) "颜色须为 #RRGGBB" else error.orEmpty(),
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.Loss, style = MaterialTheme.typography.bodySmall)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val wide = maxWidth >= 650.dp
                val short = maxHeight < 420.dp
                val compactPreview = maxHeight < 594.dp
                val collapsePreview = maxHeight < 645.dp
                val side = if (wide) 22.dp else 12.dp
                val picker: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (wide) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(18.dp).background(preview.color(selected), CircleShape)
                                .border(1.dp, colors.Border, CircleShape))
                            Text(selected.label, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.titleSmall)
                            TextButton({ change(selected, null) }, Modifier.testTag("theme-reset-one"),
                                enabled = !busy && selected.name in draft.colors) { Text("恢复默认") }
                        }
                        key(selected, draft.preset) {
                            ColorControls(preview.color(selected), "theme") { change(selected, colorHex(it)) }
                        }
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    if (!candles) ThemePresets(draft.preset, !busy, Modifier.padding(horizontal = side, vertical = if (short) 4.dp else 12.dp)) {
                        if (it != draft.preset) reset(it)
                    }
                    if (!wide && !short) ThemePreview(preview, compact = true, Modifier.padding(horizontal = side),
                        focus = selected.takeIf { expanded && collapsePreview })
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = side)
                            .padding(bottom = 18.dp)) {
                            groups.forEach { (group, roles) ->
                                Text(group, Modifier.padding(start = 10.dp, top = 14.dp, bottom = 5.dp),
                                    style = MaterialTheme.typography.labelLarge, color = colors.Muted)
                                roles.forEach { role ->
                                    val active = role == selected && (wide || expanded)
                                    val reveal = remember { BringIntoViewRequester() }
                                    Column(Modifier.fillMaxWidth().bringIntoViewRequester(reveal)) {
                                        ColorValueRow(role.label, draft.colors[role.name] ?: colorHex(preview.color(role)),
                                            preview.color(role), "theme-color-${role.name}", active,
                                            onPick = {
                                                focus.clearFocus()
                                                expanded = !active
                                                selected = role
                                            },
                                            onFocus = {
                                                if (selected != role) expanded = false
                                                selected = role
                                            },
                                            onReset = if (!wide && active && role.name in draft.colors) ({ change(role, null) }) else null,
                                            onValue = { change(role, it) })
                                        if (!wide && active) {
                                            Column(Modifier.padding(horizontal = 8.dp).padding(bottom = 10.dp)) { picker() }
                                            // Wait for the expanded row to be measured before scrolling it into view.
                                            LaunchedEffect(role) {
                                                withFrameNanos { }
                                                reveal.bringIntoView()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (wide) {
                            VerticalDivider(color = colors.Border)
                            Column(Modifier.weight(1.1f).fillMaxHeight().verticalScroll(rememberScrollState())
                                .padding(horizontal = side, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                ThemePreview(preview, compact = compactPreview)
                                picker()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemePresets(preset: ThemePreset, enabled: Boolean, modifier: Modifier, onSelect: (ThemePreset) -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = TradingColors
    Row(modifier.fillMaxWidth().selectableGroup().background(colors.Shell, MaterialTheme.shapes.medium).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        ThemePreset.entries.forEach { option ->
            val chosen = option == preset
            val useDesktopTheme = desktopReview
            val tokens = remember(option, dark, useDesktopTheme) { themePalette(ThemeSettings(option), dark, useDesktopTheme) }
            val shape = MaterialTheme.shapes.small
            BoxWithConstraints(Modifier.weight(1f).heightIn(min = if (desktopPanel) 36.dp else 44.dp).clip(shape)
                .background(if (chosen) colors.Surface else Color.Transparent)
                .then(if (chosen) Modifier.border(1.dp, colors.Accent.copy(alpha = .55f), shape) else Modifier)
                .testTag("theme-${option.name}").selectable(chosen, enabled, Role.RadioButton) { onSelect(option) },
                contentAlignment = Alignment.Center) {
                val wide = maxWidth >= 104.dp
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (wide) Canvas(Modifier.size(16.dp).clip(CircleShape).background(tokens.Chart)
                        .border(1.dp, colors.Border, CircleShape)) {
                        drawArc(tokens.Key, 45f, 180f, true)
                    }
                    Text(option.label, color = if (chosen) colors.Accent else colors.Muted,
                        style = if (wide) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

private val samplePrices = listOf(29, 39, 31, 45, 57, 50, 68, 61, 46, 53, 40, 32, 50, 64, 57, 70, 79, 62, 69, 82)

@Composable
internal fun ThemePreview(palette: TradingPalette, compact: Boolean, modifier: Modifier = Modifier, focus: ThemeColor? = null,
    chartHeight: androidx.compose.ui.unit.Dp = if (compact) 74.dp else 154.dp) {
    val type = MaterialTheme.typography
    Column(modifier.fillMaxWidth().background(palette.Shell, MaterialTheme.shapes.medium)
        .border(1.dp, TradingColors.Border, MaterialTheme.shapes.medium).padding(8.dp).testTag("theme-preview"),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (focus == null || focus in listOf(ThemeColor.ACCENT, ThemeColor.SURFACE, ThemeColor.TEXT,
                ThemeColor.MUTED, ThemeColor.PROFIT, ThemeColor.LOSS)) Row(Modifier.fillMaxWidth().background(palette.Surface, MaterialTheme.shapes.small)
            .padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(AppIcons.Candlestick, null, Modifier.size(16.dp), tint = palette.Key)
            Text("MNQ", color = palette.Ink, style = type.titleSmall)
            Text("15分钟", Modifier.weight(1f), color = palette.Muted, style = type.bodySmall)
            Text("+128.50", color = palette.Profit, style = type.labelMedium)
            Text("−64.25", color = palette.Loss, style = type.labelMedium)
        }
        Canvas(Modifier.fillMaxWidth().height(chartHeight).clip(MaterialTheme.shapes.small)
            .background(palette.Chart)) {
            fun y(price: Int) = size.height * (1f - price / 100f)
            for (i in 1..4) {
                val x = size.width * i / 5
                drawLine(palette.Grid, Offset(x, 0f), Offset(x, size.height))
                drawLine(palette.Grid, Offset(0f, y(i * 20)), Offset(size.width, y(i * 20)))
            }
            val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
            drawLine(palette.Target, Offset(0f, y(91)), Offset(size.width, y(91)), pathEffect = dash)
            drawLine(palette.Stop, Offset(0f, y(15)), Offset(size.width, y(15)), pathEffect = dash)
            val step = size.width / samplePrices.size
            for (i in 1 until samplePrices.size) {
                val a = y(samplePrices[i - 1])
                val b = y(samplePrices[i])
                val up = b < a
                val x = step * i
                val top = minOf(a, b)
                drawLine(if (up) palette.UpWick else palette.DownWick, Offset(x, top - size.height * .06f),
                    Offset(x, maxOf(a, b) + size.height * .05f), 1.5.dp.toPx())
                val origin = Offset(x - step * .28f, top)
                val body = Size(step * .56f, kotlin.math.abs(b - a))
                drawRect(if (up) palette.UpBody else palette.DownBody, origin, body)
                drawRect(if (up) palette.UpBorder else palette.DownBorder, origin, body, style = Stroke(1.dp.toPx()))
            }
        }
        if (focus == null || focus == ThemeColor.RISE || focus == ThemeColor.FALL) Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("▲ 26,612.50", style = type.labelMedium, color = palette.Up)
            Text("▼ 26,589.25", style = type.labelMedium, color = palette.Down)
        }
    }
}

@Composable
internal fun ColorPicker(title: String, initial: Color, onDismiss: () -> Unit, showAlpha: Boolean = true, onColor: (Color) -> Unit) {
    var red by remember { mutableStateOf(initial.red * 255) }
    var green by remember { mutableStateOf(initial.green * 255) }
    var blue by remember { mutableStateOf(initial.blue * 255) }
    var alpha by remember { mutableFloatStateOf(initial.alpha) }
    val selected = Color(red.toInt(), green.toInt(), blue.toInt()).copy(alpha = alpha)
    TradingFormDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth().height(56.dp).background(selected, MaterialTheme.shapes.medium))
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(colorHex(selected), style = MaterialTheme.typography.labelLarge)
            }
            if (showAlpha) TransparencySlider(alpha, "custom-color", fixedLabel = true) { alpha = it }
            listOf("红" to red, "绿" to green, "蓝" to blue).forEachIndexed { index, (label, value) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, Modifier.width(68.dp), style = MaterialTheme.typography.labelMedium)
                    ChartSettingsSlider(value / 255f, { fraction ->
                        val next = (fraction * 255f).coerceIn(0f, 255f)
                        when (index) { 0 -> red = next; 1 -> green = next; else -> blue = next }
                    }, Modifier.weight(1f).height(36.dp))
                    Text(value.toInt().toString(), Modifier.width(42.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }, confirmButton = { DialogActionButton({ onColor(selected) }) { Text("使用颜色") } }, dismissButton = { DialogCancelButton(onDismiss) { Text("取消") } })
}
