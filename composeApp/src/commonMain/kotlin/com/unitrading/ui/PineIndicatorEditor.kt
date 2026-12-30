package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.unitrading.chart.PineOutputStyle
import com.unitrading.chart.pine.outputSpecs
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.MAX_PINE_STRING
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.PineInputKind
import com.unitrading.chart.pine.PineInputSpec
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PINE_CALCULATED_BARS_INPUT
import com.unitrading.chart.pine.PineScript
import com.unitrading.chart.pine.parsePineSession
import com.unitrading.chart.pine.pineInputAnchors
import com.unitrading.chart.pine.pineSourceOptions
import com.unitrading.chart.pine.settingsInputs

internal data class PineInputPick(val chartId: String, val anchor: PineInputAnchor, val apply: (Map<String, String>?) -> Unit) {
    fun select(timeMs: Long, price: Double) = apply(anchor.values(timeMs, price))
    fun cancel() = apply(null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PineIndicatorEditor(index: Int, source: String, inputs: Map<String, String>, error: String?, saving: Boolean, styleOnly: Boolean,
    styles: Map<Int, PineOutputStyle>, onStyles: (Map<Int, PineOutputStyle>) -> Unit,
    onSource: (String) -> Unit, onInputs: (Map<String, String>) -> Unit,
    script: PineScript?, checking: Boolean, filter: PineSettingsFilter, folded: Set<String>, onToggle: (String) -> Unit,
    onPickAnchor: ((PineInputAnchor) -> Unit)? = null) {
    val specs = remember(script) { script?.settingsInputs }
    val outputs = remember(script, inputs, styleOnly) {
        if (styleOnly) script?.outputSpecs(inputs).orEmpty() else emptyList()
    }
    var overLimit by remember { mutableStateOf(false) }
    var showSource by remember { mutableStateOf<Boolean?>(null) }
    var help by remember { mutableStateOf<PineInputSpec?>(null) }
    val rowsByGroup = remember(specs, styleOnly) { pineInputRows(specs.orEmpty(), styleOnly) }
    val groups = remember(rowsByGroup, filter, inputs, styleOnly) { filter.apply(rowsByGroup, inputs, styleOnly) }
    val outputIds = remember(outputs, styles, filter) {
        outputs.filter { filter.includes(it, styles) }.mapTo(mutableSetOf()) { it.id }
    }
    val locked = source.startsWith(com.unitrading.chart.pine.LICENSED_PINE)
    val anchors = remember(specs) { pineInputAnchors(specs.orEmpty()) }
    val currentInputs by rememberUpdatedState(inputs)
    fun changeInput(spec: PineInputSpec, next: String) {
        val limit = if (spec.kind == PineInputKind.TEXT_AREA) MAX_PINE_STRING else 64
        onInputs(currentInputs + (spec.key to next.take(limit)))
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (outputIds.isNotEmpty()) {
            PineSettingsGroup("绘图样式", outputIds.size, "pine-group-outputs", "outputs" in folded, filter.active,
                { onToggle("outputs") }) {
                PineOutputStyleEditor(outputs, styles, !saving, onStyles, outputIds)
            }
        }
        for ((group, rows) in groups) key(group) {
            // Store no group titles or source fragments in local preferences.
            val token = "${if (styleOnly) "s" else "i"}-${group.length}-${group.hashCode()}"
            val count = rows.sumOf { it.fields.size + it.levels.size }
            PineSettingsGroup(group.ifBlank { "常规参数" }, count, "pine-group-$token", token in folded, filter.active,
                { onToggle(token) }) {
                for ((row, levels) in rows) {
                    if (levels.isNotEmpty()) {
                        PineLevelGrid(index, levels, inputs, !saving, styleOnly, ::changeInput) { help = it }
                        continue
                    }
                    val tip = row.firstOrNull { it.tooltip.isNotBlank() }
                    val boolSession = row.size == 2 && row[0].kind == PineInputKind.BOOL &&
                        row[1].kind == PineInputKind.SESSION && row[1].stringOptions.isEmpty() && !row[1].showTitle
                    if (boolSession) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val toggle = row[0]
                            val session = row[1]
                            PineInputCheckbox(index, toggle, inputs[toggle.key] ?: toggle.defaultValue, !saving && toggle.enabled(inputs), Modifier.weight(1f)) {
                                changeInput(toggle, it)
                            }
                            PineSessionEditor(session, inputs[session.key] ?: session.defaultValue, "pine-input-$index-${session.key}", !saving && session.enabled(inputs),
                                Modifier.widthIn(max = 222.dp).weight(1.8f)) { changeInput(session, it) }
                            InputHelp(tip) { help = it }
                        }
                    } else if (row.size == 2 && row[0].kind == PineInputKind.BOOL && !row[1].showTitle &&
                        row[1].kind in setOf(PineInputKind.STRING, PineInputKind.ENUM, PineInputKind.SOURCE, PineInputKind.TIMEFRAME)) {
                        val (toggle, option) = row
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PineInputCheckbox(index, toggle, inputs[toggle.key] ?: toggle.defaultValue, !saving && toggle.enabled(inputs),
                                Modifier.weight(1f)) { changeInput(toggle, it) }
                            Box(Modifier.weight(1f)) {
                                PineInputRow(index, option, inputs[option.key] ?: option.defaultValue, !saving && option.enabled(inputs),
                                    { changeInput(option, it) }, { help = it })
                            }
                            InputHelp(toggle) { help = it }
                        }
                    } else if (row.all { it.kind == PineInputKind.BOOL }) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            for (spec in row) {
                                PineInputCheckbox(index, spec, inputs[spec.key] ?: spec.defaultValue, !saving && spec.enabled(inputs)) { changeInput(spec, it) }
                            }
                            InputHelp(tip) { help = it }
                        }
                    } else {
                        // Keep controls readable on small displays when a script groups several long fields.
                        for (spec in row) PineInputRow(index, spec, inputs[spec.key] ?: spec.defaultValue, !saving && spec.enabled(inputs),
                            onChange = { changeInput(spec, it) }, onHelp = { help = it })
                        if (onPickAnchor != null) for (anchor in anchors.filter { anchor -> row.any { it.key == anchor.key } }) {
                            TextButton({ onPickAnchor(anchor) }, Modifier.testTag("pine-anchor-pick-$index-${anchor.key}"),
                                enabled = anchor.enabled(inputs) && !saving) { Text("在图表选取 ${anchor.title}") }
                        }
                    }
                }
            }
        }
        if (filter.active && groups.isEmpty() && outputIds.isEmpty() && !checking) PineEmptyFilter(filter)
        else if (specs != null && styleOnly && groups.isEmpty() && outputs.isEmpty()) Text("此脚本的绘图样式由源码定义。", style = MaterialTheme.typography.bodyMedium)
        if (!styleOnly && !locked && !filter.active) {
            if (groups.isNotEmpty()) HorizontalDivider(Modifier.padding(top = 8.dp))
            val sourceOpen = showSource ?: (specs.orEmpty().none { it.key != PINE_CALCULATED_BARS_INPUT } || error != null)
            if (specs.orEmpty().isNotEmpty()) TextButton({ showSource = !sourceOpen }, Modifier.testTag("pine-source-disclosure-$index")) {
                Icon(if (sourceOpen) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp))
                Text("Pine 源码")
            }
            if (sourceOpen) {
                val short = LocalTabletWorkspace.current && WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val message = when {
                    overLimit -> "最多 $MAX_PINE_SOURCE_LENGTH 字符，超长输入未应用。"
                    source.isBlank() -> "请输入 Pine 源码。"
                    else -> null
                }
                if (message != null) Text(message, Modifier.fillMaxWidth().testTag("indicator-pine-support-$index"),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(source, { value ->
                    overLimit = value.length > MAX_PINE_SOURCE_LENGTH
                    if (!overLimit) {
                        showSource = true
                        onSource(value)
                    }
                }, Modifier.fillMaxWidth().testTag("indicator-pine-source-$index"), enabled = !saving,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    label = { Text("Pine 源码") }, minLines = if (short) 2 else 4, maxLines = if (short) 5 else 10,
                    isError = message != null || error != null,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    supportingText = if (message != null) null else {
                        { Text(if (checking) "正在校验源码" else "${source.length} / $MAX_PINE_SOURCE_LENGTH 字符",
                            Modifier.testTag("indicator-pine-support-$index")) }
                    })
            }
        }
    }
    help?.let { spec ->
        TradingFormDialog(onDismissRequest = { help = null }, title = { androidx.compose.material3.Text(spec.title) },
            text = { Text(spec.tooltip, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { DialogActionButton({ help = null }) { Text("关闭") } })
    }
}

@Composable
internal fun PineInputConfirmationDialog(title: String, inputs: List<PineInputSpec>,
    onCancel: () -> Unit, onApply: (Map<String, String>) -> Unit) {
    var values by remember { mutableStateOf(emptyMap<String, String>()) }
    var help by remember { mutableStateOf<PineInputSpec?>(null) }
    val valid = inputs.all { it.parse(values[it.key] ?: it.defaultValue) != null }
    TradingFormDialog(onDismissRequest = onCancel, modifier = Modifier.testTag("pine-input-confirmation"),
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((group, fields) in inputs.groupBy { it.group }) {
                    if (group.isNotBlank()) Text(group, style = MaterialTheme.typography.labelMedium)
                    for (spec in fields) PineInputRow(0, spec, values[spec.key] ?: spec.defaultValue, spec.enabled(values),
                        onChange = { values = values + (spec.key to it.take(if (spec.kind == PineInputKind.TEXT_AREA) MAX_PINE_STRING else 64)) },
                        onHelp = { help = it })
                }
            }
        },
        confirmButton = { DialogActionButton({ onApply(values) }, Modifier.testTag("pine-input-confirm"), enabled = valid) { Text("添加到图表") } },
        dismissButton = { DialogCancelButton(onCancel) { Text("取消") } })
    help?.let { spec ->
        TradingFormDialog(onDismissRequest = { help = null }, title = { androidx.compose.material3.Text(spec.title) },
            text = { Text(spec.tooltip, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { DialogActionButton({ help = null }) { Text("关闭") } })
    }
}

@Composable
internal fun InputHelp(spec: PineInputSpec?, onClick: (PineInputSpec) -> Unit) {
    if (spec != null && spec.tooltip.isNotBlank()) ActionIcon(AppIcons.Info, "${spec.title} info", "pine-help-${spec.key}",
        Modifier.size(if (LocalTabletWorkspace.current) 44.dp else 30.dp), iconSize = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant) { onClick(spec) }
}

@Composable
private fun PineInputCheckbox(index: Int, spec: PineInputSpec, value: String, enabled: Boolean,
    modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    IndicatorCheckbox(spec.title, spec.parse(value) == true, enabled, "pine-input-$index-${spec.key}", modifier) {
        onChange(it.toString())
    }
}

@Composable
private fun PineInputRow(index: Int, spec: PineInputSpec, value: String, enabled: Boolean, onChange: (String) -> Unit,
    onHelp: (PineInputSpec) -> Unit) {
    if (spec.kind == PineInputKind.BOOL) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PineInputCheckbox(index, spec, value, enabled, Modifier.weight(1f, fill = false), onChange)
            InputHelp(spec, onHelp)
        }
        return
    }
    val tag = "pine-input-$index-${spec.key}"
    if (spec.kind == PineInputKind.COLOR) {
        PineColorInput(spec, spec.title, value, tag, enabled, Modifier.fillMaxWidth(), onChange, onHelp)
        return
    }
    if (spec.kind == PineInputKind.TEXT_AREA) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value, onChange, Modifier.weight(1f).testTag(tag), label = { androidx.compose.material3.Text(spec.title) },
                enabled = enabled, minLines = 3, maxLines = 8, isError = spec.parse(value) == null)
            InputHelp(spec, onHelp)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (spec.showTitle) {
            val name = if (spec.key == PINE_CALCULATED_BARS_INPUT) LocalLanguage.current.render("计算历史根数") else spec.title
            androidx.compose.material3.Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        }
        val percentage = spec.kind == PineInputKind.INT && spec.min == 0.0 && spec.max == 100.0 &&
            spec.numericOptions.isEmpty() && (spec.step == null || spec.step == 1.0)
        if (percentage) {
            ChartSettingsSlider((value.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 100f) / 100f,
                { onChange((it * 100).roundToInt().toString()) }, Modifier.weight(1f).testTag("$tag-slider"), enabled)
        }
        val field = if (percentage) Modifier.width(64.dp) else
            Modifier.weight(if (spec.showTitle) 1.15f else 1f).wrapContentWidth(Alignment.End)
                .widthIn(max = if (spec.kind == PineInputKind.SESSION) 222.dp else 180.dp)
        if (spec.kind == PineInputKind.SESSION && spec.stringOptions.isEmpty()) {
            PineSessionEditor(spec, value, tag, enabled, field, onChange)
        } else {
            val choices = when (spec.kind) {
                PineInputKind.SOURCE -> pineSourceOptions.map { it to it }
                PineInputKind.ENUM -> spec.enumOptions.map {
                    val raw = "${it.typeName}.${it.member}"
                    raw to it.title
                }
                PineInputKind.INT, PineInputKind.FLOAT -> spec.numericOptions.map { spec.numericOptionText(it) }.map { it to it }
                else -> spec.stringOptions.map { it to if (it.isEmpty() && spec.kind == PineInputKind.TIMEFRAME) "Chart timeframe" else it }
            }
            if (choices.isEmpty()) IndicatorValueField(value, onChange, spec.title, field.testTag(tag), enabled,
                invalid = spec.parse(value) == null, keyboardType = when (spec.kind) {
                    PineInputKind.INT -> KeyboardType.Number
                    PineInputKind.FLOAT, PineInputKind.PRICE -> KeyboardType.Decimal
                    else -> KeyboardType.Text
                }, placeholder = when (spec.kind) {
                    PineInputKind.TIMEFRAME -> "Chart timeframe"
                    PineInputKind.TIME -> "YYYY-MM-DD HH:mm UTC"
                    else -> null
                })
            else {
                var open by remember(spec.key) { mutableStateOf(false) }
                Box(field) {
                    OutlinedButton({ open = true }, Modifier.fillMaxWidth().testTag(tag), enabled = enabled,
                        shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        val label = choices.firstOrNull { it.first == value }?.second ?: value
                        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp))
                    }
                    WorkspaceDropdown(open, { open = false }) {
                        for ((entry, title) in choices) WorkspaceMenuItem(text = { Text(title) },
                            checked = entry == value, onClick = { onChange(entry); open = false })
                    }
                }
            }
        }
        InputHelp(spec, onHelp)
    }
}

private val clockFormat = VisualTransformation { digits ->
    if (digits.length <= 2) TransformedText(digits, OffsetMapping.Identity) else {
        TransformedText(AnnotatedString(digits.text.take(2) + ":" + digits.text.drop(2)), object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = if (offset > 2) offset + 1 else offset
            override fun transformedToOriginal(offset: Int) = if (offset > 2) offset - 1 else offset
        })
    }
}

@Composable
private fun PineSessionEditor(spec: PineInputSpec, value: String, tag: String, enabled: Boolean, modifier: Modifier, onChange: (String) -> Unit) {
    var advanced by remember(spec.key) { mutableStateOf(false) }
    val times = value.substringBefore(':')
    val daySuffix = if (':' in value) ":" + value.substringAfter(':') else ""
    val ranges = if (times == "24x7") listOf("0000-0000") else times.split(",")
    val valid = spec.parse(value) != null
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((index, range) in ranges.withIndex()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val start = range.substringBefore('-')
            val end = range.substringAfter('-', "")
            fun changed(left: String, right: String) {
                val next = ranges.toMutableList()
                next[index] = "$left-$right"
                onChange(next.joinToString(",") + daySuffix)
            }
            val rowTag = if (index == 0) tag else "$tag-$index"
            IndicatorValueField(start, { changed(it.filter(Char::isDigit).take(4), end) }, "${spec.title} start time",
                Modifier.weight(1f).testTag("$rowTag-start"), enabled, !valid, KeyboardType.Number, "HH:mm", clockFormat)
            Text("–", style = MaterialTheme.typography.bodySmall)
            IndicatorValueField(end, { changed(start, it.filter(Char::isDigit).take(4)) }, "${spec.title} end time",
                Modifier.weight(1f).testTag("$rowTag-end"), enabled, !valid, KeyboardType.Number, "HH:mm", clockFormat)
            if (index == 0) ActionIcon(AppIcons.History, "${spec.title} advanced session", "$tag-details",
                Modifier.size(if (LocalTabletWorkspace.current) 40.dp else 28.dp),
                iconSize = 16.dp, enabled = enabled) { advanced = true }
        }
    }
    if (advanced) {
        var raw by remember { mutableStateOf(value) }
        val parsed = parsePineSession(raw.trim())
        TradingFormDialog(onDismissRequest = { advanced = false }, title = { androidx.compose.material3.Text(spec.title) },
            text = {
                OutlinedTextField(raw, { raw = it.take(64) }, Modifier.fillMaxWidth().testTag("$tag-raw"),
                    label = { Text("Sessions and days") }, isError = parsed == null,
                    supportingText = { Text("e.g. 0930-1130,1300-1600:23456") })
            },
            confirmButton = { DialogActionButton({ onChange(raw.trim()); advanced = false }, enabled = parsed != null) { Text("应用") } },
            dismissButton = { DialogCancelButton({ advanced = false }) { Text("取消") } })
    }
}
