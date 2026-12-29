package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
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
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PineScript
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.LICENSED_PINE
import com.unitrading.chart.pine.outputSpecs
import com.unitrading.chart.pine.settingsInputs
import kotlinx.coroutines.delay
import com.unitrading.chart.pine.pineChineseSetting
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

internal data class ReferenceLevelDraft(val value: String = "", val color: String = DEFAULT_INDICATOR_GUIDE_COLOR) {
    fun parse(): Double? = parseFixed(value.trim(), 2)?.let { it / 100.0 }?.takeIf { it in 0.0..100.0 }
    fun colorValid(): Boolean = color.matches(Regex("#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?"))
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
    val volumeOnPrice: Boolean = false,
    val visibility: IndicatorVisibilityDraft = IndicatorVisibilityDraft(),
) {
    fun reset() = from(IndicatorConfig(id, kind, visible = visible, pineSource = pineSource, volumeOnPrice = volumeOnPrice))

    fun parse(spec: IndicatorParam): Double? {
        val text = params[spec.key]?.trim() ?: return null
        val value = if (spec.integer) text.toIntOrNull()?.toDouble() else parseFixed(text, 2)?.let { it / 100.0 }
        return value?.takeIf { it >= spec.min && it <= spec.max }
    }
    fun colorValid(line: String): Boolean = colors[line]?.matches(Regex("#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?")) == true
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
            pineSource = pineSource, pineInputs = pineInputs, pineStyles = pineStyles, volumeOnPrice = volumeOnPrice, visibility = visibility.value() ?: return null)
        return config.takeIf { runCatching { it.validate() }.isSuccess }
    }
    companion object {
        fun from(config: IndicatorConfig) = IndicatorDraft(
            config.id, config.kind,
            config.kind.params.associate { it.key to formatParam(config.param(it.key)) },
            if (config.volumeOnPrice) config.colors else config.kind.lines.withIndex().filterNot { it.value.histogram }.associate { (index, line) -> line.name to config.color(index) },
            config.visible,
            if (config.kind == IndicatorKind.RSI) config.guides.map { ReferenceLevelDraft(formatParam(it), config.guideColor(it)) } else emptyList(),
            config.lineStyles,
            pineSource = config.pineSource,
            pineInputs = config.pineInputs,
            pineStyles = config.pineStyles, volumeOnPrice = config.volumeOnPrice,
            visibility = IndicatorVisibilityDraft.from(config.visibility),
        )
    }
}

// A source edit may move input lines or renumber calls. Only carry identifiable, compatible
// values to the next valid schema. Never attach an old override to an unrelated new field.
internal fun IndicatorDraft.rebindPine(old: PineScript?, next: PineScript): IndicatorDraft {
    if (pineInputs.isEmpty() && pineStyles.isEmpty()) return this
    val oldFields = old?.settingsInputs.orEmpty().associateBy { it.key }
    val fields = next.settingsInputs.groupBy { it.key.substringAfter(':') }
    val values = buildMap {
        for ((key, text) in pineInputs) {
            val prior = oldFields[key]
            val matches = fields[key.substringAfter(':')].orEmpty()
            val spec = matches.firstOrNull { it.key == key } ?: matches.singleOrNull()?.takeIf { prior != null } ?: continue
            if (prior != null && prior.kind != spec.kind) continue
            if (spec.parse(text) != null || prior?.parse(text) == null && prior != null) put(spec.key, text)
        }
    }
    if (pineStyles.isEmpty()) return copy(pineInputs = values)
    val previous = old?.outputSpecs(pineInputs).orEmpty()
    val outputs = next.outputSpecs(values)
    val styles = buildMap {
        for ((id, style) in pineStyles) {
            val before = previous.firstOrNull { it.id == id } ?: continue
            val candidates = outputs.filter { it.title == before.title && it.columns == before.columns &&
                it.supportsPattern == before.supportsPattern && (it.id < 0) == (before.id < 0) }
            val after = candidates.firstOrNull { it.id == id }
                ?: candidates.singleOrNull()?.takeIf { previous.count { it.title == before.title } == 1 }
            if (after != null) put(after.id, style)
        }
    }
    return copy(pineInputs = values, pineStyles = styles)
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
    val tablet = LocalTabletWorkspace.current
    val isPine = config.kind == IndicatorKind.PINE
    val source = draft.pineSource ?: DEFAULT_PINE_SOURCE
    val licensed = source.startsWith(LICENSED_PINE)
    var preview by remember(id) { mutableStateOf<PineScript?>(null) }
    var previewSource by remember(id) { mutableStateOf<String?>(null) }
    var previewError by remember(id, source, pineLibraries) { mutableStateOf<String?>(null) }
    var checking by remember(id, source, pineLibraries) { mutableStateOf(isPine) }
    var filter by remember(id, tab) { mutableStateOf(PineSettingsFilter()) }
    var folded by remember(controller, id) { mutableStateOf(if (isPine) controller.pineCollapsedGroups(id) else emptySet()) }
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
    // Keep the last successful schema while typing. The chart continues to use the saved config.
    LaunchedEffect(id, source, pineLibraries) {
        if (!isPine) return@LaunchedEffect
        if (licensed || previewSource?.startsWith(LICENSED_PINE) == true) {
            preview = null
            previewSource = null
        }
        if (source != config.pineSource && draft.pineSource != null) delay(180)
        try {
            val compiled = controller.pineLibrary.compileDraft(source, pineLibraries)
            if (source != (draft.pineSource ?: DEFAULT_PINE_SOURCE)) return@LaunchedEffect
            if (previewSource != source && (previewSource != null || draft.pineSource != config.pineSource)) {
                draft = draft.rebindPine(preview, compiled)
            }
            preview = compiled
            previewSource = source
        } catch (bad: PineException) {
            previewError = if (licensed) "社区指标运行失败" else bad.message
        } finally {
            checking = false
        }
    }
    fun save() {
        if (saving || pineFailure != null) return
        // Preview compilation can rebind the inputs before the next recomposition.
        // Take the source and its overrides from the same draft at click time.
        val submitted = draft
        val pending = submitted.toConfig() ?: return
        val submittedSource = submitted.pineSource ?: DEFAULT_PINE_SOURCE
        val previous = preview
        val needsBinding = isPine && previewSource != submittedSource && submitted.pineSource != config.pineSource
        val pine = isPine && (pending.pineSource != config.pineSource || pending.pineInputs != config.pineInputs)
        savePhase = if (pine) IndicatorSavePhase.CHECKING_PINE else IndicatorSavePhase.SAVING
        scope.launch {
            try {
                // Saving during debounce must use the submitted source, not a preview still in flight.
                val next = if (!needsBinding) pending else {
                    val compiled = try { controller.pineLibrary.compileDraft(submittedSource, pineLibraries) }
                    catch (bad: PineException) {
                        pineFailure = if (submittedSource.startsWith(LICENSED_PINE)) "社区指标运行失败" else bad.message
                        return@launch
                    }
                    submitted.rebindPine(previous, compiled).toConfig() ?: run {
                        pineFailure = "Pine 参数数量或长度超出限制"
                        return@launch
                    }
                }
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
        val displayTitle = if (config.kind == IndicatorKind.PINE && LocalLanguage.current == UiLanguage.CHINESE)
            pineChineseSetting(title) else title
        val tabs = IndicatorSettingsTab.entries
        ChartSettingsPanel("$displayTitle 设置", AppIcons.Tune, "indicator-settings", if (tablet) 760.dp else 680.dp, "indicator-settings-close", dismiss,
            tabs.map { it.label }, tab.ordinal, { "indicator-settings-tab-" + tabs[it].name.lowercase() },
            { tab = tabs[it] }, enabled = !saving, footer = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val defaults = remember(draft.id, draft.pineSource) { draft.reset() }
                    TextButton({ update(defaults) }, Modifier.testTag("indicator-settings-reset"),
                        contentPadding = PaddingValues(horizontal = 8.dp), enabled = !saving && draft != defaults) {
                        Icon(AppIcons.RestartAlt, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("恢复默认", maxLines = 1)
                    }
                    val saveEnabled = candidate != null && !saving && pineFailure == null
                    val saveLabel = if (savePhase == IndicatorSavePhase.CHECKING_PINE) "校验中" else "保存"
                    if (workspaceDialogs) DialogActions(Modifier.weight(1f)) {
                        DialogCancelButton(dismiss, Modifier.testTag("indicators-cancel"), enabled = !saving) { Text("取消") }
                        DialogActionButton(::save, Modifier.testTag("indicators-save"), enabled = saveEnabled) { Text(saveLabel) }
                    } else {
                        Spacer(Modifier.weight(1f))
                        TextButton(dismiss, Modifier.testTag("indicators-cancel"), enabled = !saving) { Text("取消") }
                        Button(::save, Modifier.testTag("indicators-save"), shape = MaterialTheme.shapes.small,
                            enabled = saveEnabled) { Text(saveLabel) }
                    }
                }
            }) { side ->
            val issue = pineFailure ?: error ?: previewError?.takeIf { source.isNotBlank() }
            issue?.let {
                val text = if (!isPine) it else "${candidate?.indicatorTitle() ?: displayTitle} · $it"
                val errorArea = if (tablet) Modifier.heightIn(max = 56.dp).verticalScroll(rememberScrollState()) else Modifier
                Text(text, errorArea.fillMaxWidth().background(MaterialTheme.colorScheme.error.copy(.07f))
                    .padding(horizontal = side, vertical = 6.dp)
                    .testTag("indicator-pine-error").semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            val scroll = remember(tab) { ScrollState(0) }
            if (isPine) {
                if (!tablet) Box(Modifier.padding(horizontal = side)) { PineFilterBar(filter, !saving) { filter = it } }
                LaunchedEffect(filter) { scroll.scrollTo(0) }
            }
            Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(scroll)
                .padding(horizontal = side, vertical = 6.dp)) {
                // Let the filter scroll out of the way of tablet input fields when the IME is open.
                if (tablet && isPine) PineFilterBar(filter, !saving) { filter = it }
                if (tab == IndicatorSettingsTab.VISIBILITY) {
                    SettingsBlock { IndicatorVisibilityEditor(draft.visibility, !saving, filter) { update(draft.copy(visibility = it)) } }
                } else if (draft.kind == IndicatorKind.PINE) {
                    PineIndicatorEditor(index, source, draft.pineInputs, issue, saving,
                        script = preview, checking = checking, filter = filter, folded = folded,
                        onToggle = { token ->
                            folded = if (token in folded) folded - token else folded + token
                            controller.savePineGroups(id, folded)
                        },
                        styleOnly = tab == IndicatorSettingsTab.STYLE,
                        styles = draft.pineStyles, onStyles = { update(draft.copy(pineStyles = it)) },
                        onSource = { update(draft.copy(pineSource = it)) },
                        onInputs = { update(draft.copy(pineInputs = it, pineSource = source)) },
                        onPickAnchor = onPickAnchor?.let { choose -> { anchor ->
                            choose(anchor) { values -> if (values != null) update(draft.copy(pineInputs = draft.pineInputs + values)) }
                        } })
                } else {
                    IndicatorEditor(index, draft, tab, ::update, onPickColor = { if (!saving) editingColor = it },
                        onPickReferenceColor = { if (!saving) editingReferenceColor = it })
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
            if (draft.kind.params.isNotEmpty()) SettingsBlock {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    draft.kind.params.forEach { spec ->
                        OutlinedTextField(draft.params[spec.key] ?: "", { onChange(draft.copy(params = draft.params + (spec.key to it))) },
                            Modifier.width(140.dp).testTag("indicator-param-$index-${spec.key}"), label = { Text(spec.label) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = if (spec.integer) KeyboardType.Number else KeyboardType.Decimal),
                            isError = draft.parse(spec) == null, supportingText = { Text("${formatParam(spec.min)}–${formatParam(spec.max)}") })
                    }
                }
            }
            if (draft.kind.params.isEmpty() && draft.kind !in setOf(IndicatorKind.VWAP, IndicatorKind.VOLUME))
                Text("此指标没有可调输入。", style = type.bodyMedium, color = colors.Muted)
        } else {
            draft.kind.lines.filterNot { it.histogram }.forEach { line ->
                val lineStyle = draft.lineStyles[line.name] ?: IndicatorLineStyle()
                SettingsBlock {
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
            if (draft.volumeOnPrice) {
                SettingsBlock {
                    for ((key, label) in listOf("up" to "上涨颜色", "down" to "下跌颜色")) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            val default = if (key == "up") colors.Up else colors.Down
                            ChartColorButton(label, draft.colors[key] ?: colorHex(default.copy(alpha = default.alpha * .5f)),
                                "volume-$key", showHex = true) {
                                onChange(draft.copy(colors = draft.colors + (key to it)))
                            }
                        }
                    }
                }
            } else if (draft.kind == IndicatorKind.VOLUME) Text("柱体颜色跟随 K 线涨跌；无成交量数据时留空。", style = type.bodySmall, color = colors.Muted)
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
            WorkspaceDropdown(widthOpen, { widthOpen = false }) {
                listOf(1f, 1.4f, 2f, 3f, 4f, 5f).forEach { width ->
                    WorkspaceMenuItem(text = { Text(if (width == 1.4f) "默认" else "${width.toInt()}") },
                        onClick = { onChange(style.copy(width = width)); widthOpen = false },
                        checked = style.width == width, modifier = Modifier.testTag("$widthTag-${if (width == 1.4f) "default" else width.toInt()}"))
                }
            }
        }
        Box(Modifier.weight(1f)) {
            OutlinedButton({ patternOpen = true }, Modifier.fillMaxWidth().height(48.dp).testTag(patternTag),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("线型 ", maxLines = 1)
                Text(style.pattern.label, maxLines = 1)
            }
            WorkspaceDropdown(patternOpen, { patternOpen = false }) {
                IndicatorLinePattern.entries.forEach { pattern ->
                    WorkspaceMenuItem(text = { Text(pattern.label) }, onClick = { onChange(style.copy(pattern = pattern)); patternOpen = false },
                        checked = style.pattern == pattern, modifier = Modifier.testTag("$patternTag-${pattern.name}"))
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
                Box(Modifier.size(22.dp).background(parseHexColor(value) ?: TradingColors.Muted, CircleShape))
            }
        })
}
