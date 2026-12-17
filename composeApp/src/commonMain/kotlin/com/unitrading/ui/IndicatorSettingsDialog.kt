package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.app.IndicatorController
import com.unitrading.broker.parseFixed
import com.unitrading.chart.*
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.PineInputSpec
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.pineChineseSetting
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

internal data class ReferenceLevelDraft(val value: String = "", val color: String = DEFAULT_INDICATOR_GUIDE_COLOR) {
    fun parse(): Double? = parseFixed(value.trim(), 2)?.let { it / 100.0 }?.takeIf { it in 0.0..100.0 }
    fun colorValid(): Boolean = color.matches(Regex("#[0-9a-fA-F]{6}"))
}

/** Editable text form of one [IndicatorConfig]; it only becomes a config once every field parses and validates. */
internal data class IndicatorDraft(
    val id: String,
    val kind: IndicatorKind,
    val params: Map<String, String>,
    val colors: Map<String, String>,
    val visible: Boolean = true,
    val referenceLevels: List<ReferenceLevelDraft> = emptyList(),
    val lineStyles: Map<String, IndicatorLineStyle> = emptyMap(),
    val pineSource: String? = null,
    val pineInputs: Map<String, String> = emptyMap(),
    val pineStyles: Map<Int, PineOutputStyle> = emptyMap(),
    val visibility: IndicatorVisibilityDraft = IndicatorVisibilityDraft(),
) {
    fun parse(spec: IndicatorParam): Double? {
        val text = params[spec.key]?.trim() ?: return null
        val value = if (spec.integer) text.toIntOrNull()?.toDouble() else parseFixed(text, 2)?.let { it / 100.0 }
        return value?.takeIf { it >= spec.min && it <= spec.max }
    }
    fun colorValid(line: String): Boolean = colors[line]?.matches(Regex("#[0-9a-fA-F]{6}")) == true
    fun parseReferenceLevels(): List<Double>? {
        val values = referenceLevels.map { it.parse() ?: return null }
        return values.takeIf { it.distinct().size == it.size }?.sorted()
    }
    fun toConfig(): IndicatorConfig? {
        val values = kind.params.associate { it.key to (parse(it) ?: return null) }
        val levels = if (kind == IndicatorKind.RSI) parseReferenceLevels() ?: return null else null
        // Build keys from each row before sorting levels so colours stay with their values.
        val guideColors = if (kind == IndicatorKind.RSI) referenceLevels.associate {
            formatParam(it.parse() ?: return null) to it.color.uppercase()
        } else emptyMap()
        val config = IndicatorConfig(id, kind, values, colors.mapValues { it.value.uppercase() }, visible, levels, guideColors, lineStyles,
            pineSource = pineSource, pineInputs = pineInputs, pineStyles = pineStyles, visibility = visibility.value() ?: return null)
        return config.takeIf { runCatching { it.validate() }.isSuccess }
    }
    companion object {
        fun from(config: IndicatorConfig) = IndicatorDraft(
            config.id, config.kind,
            config.kind.params.associate { it.key to formatParam(config.param(it.key)) },
            config.kind.lines.withIndex().filterNot { it.value.histogram }.associate { (index, line) -> line.name to config.color(index) },
            config.visible,
            if (config.kind == IndicatorKind.RSI) config.guides.map { ReferenceLevelDraft(formatParam(it), config.guideColor(it)) } else emptyList(),
            config.lineStyles,
            pineSource = config.pineSource,
            pineInputs = config.pineInputs,
            pineStyles = config.pineStyles,
            visibility = IndicatorVisibilityDraft.from(config.visibility),
        )
    }
}

private enum class IndicatorSavePhase { CHECKING_PINE, SAVING }
private enum class IndicatorSettingsTab(val label: String) { INPUTS("输入"), STYLE("样式"), VISIBILITY("可见范围") }

@Composable
internal fun IndicatorSettingsDialog(controller: IndicatorController, id: String, title: String,
    pineLibraries: Map<String, String> = emptyMap(), pickingAnchor: Boolean = false,
    initialAnchors: List<PineInputAnchor> = emptyList(),
    onPickAnchor: ((PineInputAnchor, (Map<String, String>?) -> Unit) -> Unit)? = null, onDismiss: () -> Unit) {
    val current by controller.settings.collectAsState()
    val config = current.indicators.firstOrNull { it.id == id }
    if (config == null) {
        LaunchedEffect(id) { onDismiss() }
        return
    }
    val index = remember(id) { current.indicators.indexOf(config) }
    var draft by remember(id) { mutableStateOf(IndicatorDraft.from(config)) }
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    var savePhase by remember(id) { mutableStateOf<IndicatorSavePhase?>(null) }
    var pineFailure by remember(id, pineLibraries) { mutableStateOf<String?>(null) }
    var tab by remember(id) { mutableStateOf(IndicatorSettingsTab.INPUTS) }
    var editingColor by remember(id) { mutableStateOf<String?>(null) }
    var editingReferenceColor by remember(id) { mutableStateOf<Int?>(null) }
    var editingPineColor by remember(id) { mutableStateOf<PineInputSpec?>(null) }
    val candidate = remember(draft) { draft.toConfig() }
    val saving = savePhase != null
    var nextAnchor by remember(id, initialAnchors) { mutableIntStateOf(0) }

    fun update(next: IndicatorDraft) {
        if (!saving && next != draft) {
            draft = next
            pineFailure = null
            controller.error.value = null
        }
    }
    fun save() {
        if (saving || pineFailure != null) return
        val next = candidate ?: return
        val pine = next.kind == IndicatorKind.PINE &&
            (next.pineSource != config.pineSource || next.pineInputs != config.pineInputs)
        savePhase = if (pine) IndicatorSavePhase.CHECKING_PINE else IndicatorSavePhase.SAVING
        scope.launch {
            try {
                if (controller.update(pineLibraries, onRejectedSource = { pineFailure = it }) { indicators ->
                    indicators.map { if (it.id == id) next.copy(visible = it.visible) else it }
                }) onDismiss()
            } finally {
                savePhase = null
            }
        }
    }
    val dismiss = {
        if (!saving) {
            scope.coroutineContext.cancelChildren()
            onDismiss()
        }
    }
    LaunchedEffect(id, initialAnchors, nextAnchor, pickingAnchor) {
        if (!pickingAnchor && nextAnchor < initialAnchors.size) onPickAnchor?.invoke(initialAnchors[nextAnchor]) { values ->
            if (values == null) nextAnchor = initialAnchors.size
            else {
                update(draft.copy(pineInputs = draft.pineInputs + values))
                nextAnchor++
            }
        }
    }
    // Keep the modal closed across the whole initial picking sequence.
    if (pickingAnchor || onPickAnchor != null && nextAnchor < initialAnchors.size) return
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding().padding(8.dp), contentAlignment = Alignment.Center) {
            val side = if (maxWidth < 520.dp) 14.dp else 24.dp
            Surface(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 820.dp).fillMaxHeight(.96f),
                shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxSize().testTag("indicator-settings")) {
                    Row(Modifier.fillMaxWidth().height(58.dp).padding(start = side, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        val displayTitle = if (config.kind == IndicatorKind.PINE && LocalLanguage.current == UiLanguage.CHINESE)
                            pineChineseSetting(title) else title
                        Text("$displayTitle 设置", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        ActionIcon(AppIcons.Close, "关闭设置", "indicator-settings-close", enabled = !saving, onClick = dismiss)
                    }
                    SecondaryTabRow(tab.ordinal, containerColor = MaterialTheme.colorScheme.surface) {
                        for (item in IndicatorSettingsTab.entries) Tab(selected = item == tab, onClick = { tab = item },
                            enabled = !saving, modifier = Modifier.testTag("indicator-settings-tab-${item.name.lowercase()}"),
                            text = { Text(item.label) })
                    }
                    (pineFailure ?: error)?.let {
                        Text(it, Modifier.fillMaxWidth().padding(horizontal = side, vertical = 6.dp)
                            .testTag("indicator-pine-error").semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    val scroll = remember(tab) { ScrollState(0) }
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = side, vertical = 16.dp)) {
                        if (tab == IndicatorSettingsTab.VISIBILITY) {
                            IndicatorVisibilityEditor(draft.visibility, !saving) { update(draft.copy(visibility = it)) }
                        } else if (draft.kind == IndicatorKind.PINE) {
                            PineIndicatorEditor(index, draft.pineSource ?: DEFAULT_PINE_SOURCE, draft.pineInputs, pineFailure ?: error, saving,
                                libraries = pineLibraries, compile = controller.pineLibrary::compileDraft,
                                styleOnly = tab == IndicatorSettingsTab.STYLE,
                                styles = draft.pineStyles, onStyles = { update(draft.copy(pineStyles = it)) },
                                onSource = { update(draft.copy(pineSource = it, pineInputs = emptyMap(), pineStyles = emptyMap())) },
                                onInputs = { update(draft.copy(pineInputs = it)) },
                                onPickColor = { if (!saving) editingPineColor = it },
                                onPickAnchor = onPickAnchor?.let { choose -> { anchor ->
                                    choose(anchor) { values -> if (values != null) update(draft.copy(pineInputs = draft.pineInputs + values)) }
                                } })
                        } else {
                            IndicatorEditor(index, draft, tab, ::update, onPickColor = { if (!saving) editingColor = it },
                                onPickReferenceColor = { if (!saving) editingReferenceColor = it })
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().padding(horizontal = side, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        OutlinedButton(dismiss, Modifier.testTag("indicators-cancel"), enabled = !saving) { Text("取消") }
                        Button(::save, Modifier.testTag("indicators-save"),
                            enabled = candidate != null && !saving && pineFailure == null) {
                            Text(if (savePhase == IndicatorSavePhase.CHECKING_PINE) "校验中" else "保存")
                        }
                    }
                }
            }
        }
        editingColor?.let { line ->
            ColorPicker(if (LocalLanguage.current == UiLanguage.ENGLISH) "$line color" else "${pineChineseSetting(line)}颜色", parseHexColor(draft.colors[line]) ?: TradingColors.Accent, { editingColor = null }) { value ->
                update(draft.copy(colors = draft.colors + (line to colorHex(value))))
                editingColor = null
            }
        }
        editingReferenceColor?.let { rowIndex ->
            val row = draft.referenceLevels.getOrNull(rowIndex) ?: return@let
            ColorPicker("参考线 ${rowIndex + 1} 颜色", parseHexColor(row.color) ?: parseHexColor(DEFAULT_INDICATOR_GUIDE_COLOR)!!,
                { editingReferenceColor = null }) { value ->
                update(draft.copy(referenceLevels = draft.referenceLevels.mapIndexed { i, level ->
                    if (i == rowIndex) level.copy(color = colorHex(value)) else level
                }))
                editingReferenceColor = null
            }
        }
        editingPineColor?.let { spec ->
            val old = draft.pineInputs[spec.key] ?: spec.defaultValue
            ColorPicker(spec.title, parseHexColor(old.take(7)) ?: TradingColors.Accent, { editingPineColor = null }) { value ->
                val alpha = if (old.matches(Regex("#[0-9a-fA-F]{8}"))) old.takeLast(2) else ""
                update(draft.copy(pineInputs = draft.pineInputs + (spec.key to (colorHex(value) + alpha))))
                editingPineColor = null
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IndicatorEditor(
    index: Int,
    draft: IndicatorDraft,
    tab: IndicatorSettingsTab,
    onChange: (IndicatorDraft) -> Unit,
    onPickColor: (String) -> Unit,
    onPickReferenceColor: (Int) -> Unit,
) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("indicator-$index"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (tab == IndicatorSettingsTab.INPUTS) {
            FlowRow(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                draft.kind.params.forEach { spec ->
                    OutlinedTextField(draft.params[spec.key] ?: "", { onChange(draft.copy(params = draft.params + (spec.key to it))) },
                        Modifier.width(140.dp).testTag("indicator-param-$index-${spec.key}"), label = { Text(spec.label) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = if (spec.integer) KeyboardType.Number else KeyboardType.Decimal),
                        isError = draft.parse(spec) == null, supportingText = { Text("${formatParam(spec.min)}–${formatParam(spec.max)}") })
                }
            }
            if (draft.kind.params.isEmpty() && draft.kind !in setOf(IndicatorKind.VWAP, IndicatorKind.VOLUME))
                Text("此指标没有可调输入。", style = type.bodyMedium, color = colors.Muted)
        } else {
            draft.kind.lines.filterNot { it.histogram }.forEach { line ->
                val lineStyle = draft.lineStyles[line.name] ?: IndicatorLineStyle()
                Column(Modifier.fillMaxWidth().padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val lineTitle = if (LocalLanguage.current == UiLanguage.ENGLISH) line.name else pineChineseSetting(line.name)
                    ColorField("${lineTitle}颜色", draft.colors[line.name] ?: "", draft.colorValid(line.name), "选择${lineTitle}颜色",
                        "indicator-color-$index-${line.name}", Modifier.fillMaxWidth(), { onPickColor(line.name) },
                        { onChange(draft.copy(colors = draft.colors + (line.name to it.uppercase()))) })
                    IndicatorStylePicker(index, line.name, lineStyle) { style ->
                        onChange(draft.copy(lineStyles = draft.lineStyles + (line.name to style)))
                    }
                }
            }
            if (draft.kind == IndicatorKind.RSI) {
                Text("水平参考线", color = scheme.primary, style = type.labelLarge)
                Text("0–100，最多两位小数，不可重复；移除全部参考线即可关闭。", style = type.bodySmall, color = colors.Muted)
                val values = draft.referenceLevels.map { it.parse() }
                draft.referenceLevels.forEachIndexed { rowIndex, row ->
                    fun updateRow(value: ReferenceLevelDraft) {
                        onChange(draft.copy(referenceLevels = draft.referenceLevels.mapIndexed { i, level -> if (i == rowIndex) value else level }))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(row.value, { updateRow(row.copy(value = it)) }, Modifier.weight(1f).testTag("indicator-reference-value-$index-$rowIndex"),
                            label = { Text("参考值 ${rowIndex + 1}") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError = values[rowIndex] == null || values.count { it == values[rowIndex] } > 1)
                        ColorField("颜色", row.color, row.colorValid(), "选择参考线 ${rowIndex + 1} 颜色", "indicator-reference-color-$index-$rowIndex", Modifier.weight(1f),
                            { onPickReferenceColor(rowIndex) }, { updateRow(row.copy(color = it.uppercase())) }, pickerTag = "pick-indicator-reference-color-$index-$rowIndex")
                        ActionIcon(AppIcons.Delete, "移除参考线 ${rowIndex + 1}", "remove-indicator-reference-$index-$rowIndex") {
                            onChange(draft.copy(referenceLevels = draft.referenceLevels.filterIndexed { i, _ -> i != rowIndex }))
                        }
                    }
                }
                if (draft.referenceLevels.isEmpty()) Text("参考线已关闭。", style = type.bodySmall, color = colors.Muted)
                TextButton({ onChange(draft.copy(referenceLevels = draft.referenceLevels + ReferenceLevelDraft())) }, Modifier.testTag("add-indicator-reference-$index")) { Text("添加参考线") }
            }
        }
        if (tab == IndicatorSettingsTab.INPUTS) {
            if (draft.kind == IndicatorKind.VWAP) Text("仅显示最新交易时段：北京时间冬令时 07:00 至次日 05:59，夏令时 06:00 至次日 04:59，自动切换；休市一小时不计入。按已加载的日内 K 线及成交量近似计算，日线及以上不显示。", style = type.bodySmall, color = colors.Muted)
            if (draft.kind == IndicatorKind.VOLUME) Text("柱体颜色跟随 K 线涨跌；无成交量数据时留空。", style = type.bodySmall, color = colors.Muted)
            if (draft.kind == IndicatorKind.MACD) Text("柱值为差离线与信号线之差的两倍，按涨跌颜色绘制。", style = type.bodySmall, color = colors.Muted)
        }
    }
}

/** Choose each output line independently; histogram bars have no line style. */
@Composable
private fun IndicatorStylePicker(index: Int, line: String, style: IndicatorLineStyle, onChange: (IndicatorLineStyle) -> Unit) {
    LineStylePicker(style, "indicator-width-$index-$line", "indicator-pattern-$index-$line", onChange)
}

@Composable
internal fun LineStylePicker(style: IndicatorLineStyle, widthTag: String, patternTag: String, onChange: (IndicatorLineStyle) -> Unit) {
    var widthOpen by remember(widthTag) { mutableStateOf(false) }
    var patternOpen by remember(patternTag) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            OutlinedButton({ widthOpen = true }, Modifier.fillMaxWidth().height(48.dp).testTag(widthTag),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("线宽 ${if (style.width == 1.4f) "默认" else style.width.toInt().toString()}", maxLines = 1)
            }
            DropdownMenu(widthOpen, { widthOpen = false }) {
                listOf(1f, 1.4f, 2f, 3f, 4f, 5f).forEach { width ->
                    DropdownMenuItem(text = { Text(if (width == 1.4f) "默认" else "${width.toInt()}") },
                        onClick = { onChange(style.copy(width = width)); widthOpen = false },
                        modifier = Modifier.testTag("$widthTag-${if (width == 1.4f) "default" else width.toInt()}"))
                }
            }
        }
        Box(Modifier.weight(1f)) {
            OutlinedButton({ patternOpen = true }, Modifier.fillMaxWidth().height(48.dp).testTag(patternTag),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("线型 ", maxLines = 1)
                Text(style.pattern.label, maxLines = 1)
            }
            DropdownMenu(patternOpen, { patternOpen = false }) {
                IndicatorLinePattern.entries.forEach { pattern ->
                    DropdownMenuItem(text = { Text(pattern.label) }, onClick = { onChange(style.copy(pattern = pattern)); patternOpen = false },
                        modifier = Modifier.testTag("$patternTag-${pattern.name}"))
                }
            }
        }
    }
}

/** Hex colour with a swatch that opens the picker. */
@Composable
internal fun ColorField(label: String, value: String, valid: Boolean, pickerLabel: String, tag: String, modifier: Modifier, onPick: () -> Unit, onValue: (String) -> Unit, pickerTag: String? = null, enabled: Boolean = true) {
    val language = LocalLanguage.current
    OutlinedTextField(value, onValue, modifier.testTag(tag), label = { Text(label) }, singleLine = true, isError = !valid, enabled = enabled,
        leadingIcon = {
            IconButton(onPick, (if (pickerTag != null) Modifier.testTag(pickerTag) else Modifier).semantics { contentDescription = language.render(pickerLabel) }, enabled = enabled) {
                Box(Modifier.size(22.dp).background(parseHexColor(value.take(7)) ?: TradingColors.Muted, CircleShape))
            }
        })
}
