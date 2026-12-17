package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.chart.pine.PineInputKind
import com.unitrading.chart.pine.PineInputSpec

internal data class InlineLevel(val toggle: PineInputSpec, val number: PineInputSpec, val color: PineInputSpec?) {
    val label get() = if (toggle.showTitle) toggle.title else number.defaultValue
}

/** Recognise complete inline tuples only. Never guess from variable names or merge independent inputs. */
internal fun inlineLevels(row: List<PineInputSpec>): List<InlineLevel> {
    if (row.size < 2 || row.first().inline.isBlank()) return emptyList()
    val levels = mutableListOf<InlineLevel>()
    var i = 0
    while (i < row.size) {
        val toggle = row[i++]
        if (toggle.kind != PineInputKind.BOOL) return emptyList()
        val fields = row.subList(i, row.size).takeWhile { it.kind != PineInputKind.BOOL }
        if (fields.size !in 1..2 || fields.any { it.showTitle || it.activeKey != null && it.activeKey != toggle.key })
            return emptyList()
        val number = fields.singleOrNull { it.kind == PineInputKind.INT || it.kind == PineInputKind.FLOAT } ?: return emptyList()
        if (number.numericOptions.isNotEmpty()) return emptyList()
        val color = fields.singleOrNull { it.kind == PineInputKind.COLOR }
        if (fields.size == 2 && color == null) return emptyList()
        levels += InlineLevel(toggle, number, color)
        i += fields.size
    }
    return levels
}

internal data class PineInputRowSpec(val fields: List<PineInputSpec>, val levels: List<InlineLevel> = emptyList())

/** Resolve the full inline group before separating colour controls onto the Style tab. */
internal fun pineInputRows(specs: List<PineInputSpec>, styleOnly: Boolean): Map<String, List<PineInputRowSpec>> =
    specs.groupBy { it.group }.mapValues { (_, members) ->
        val rows = mutableListOf<PineInputRowSpec>()
        for (row in members.groupBy { it.inline.ifEmpty { it.key } }.values) {
            val levels = inlineLevels(row).filter { !styleOnly || it.color != null }
            if (levels.isNotEmpty()) {
                val previous = rows.lastOrNull()?.levels.orEmpty()
                if (previous.isNotEmpty()) rows.removeAt(rows.lastIndex)
                rows += PineInputRowSpec(emptyList(), previous + levels)
            } else {
                val fields = row.filter { (it.kind == PineInputKind.COLOR) == styleOnly }
                if (fields.isNotEmpty()) rows += PineInputRowSpec(fields)
            }
        }
        rows
    }.filterValues { it.isNotEmpty() }

private fun withPineAlpha(rgb: String, old: String) =
    if (old.matches(Regex("#[0-9a-fA-F]{8}"))) rgb + old.takeLast(2) else rgb

@Composable
internal fun PineColorInput(spec: PineInputSpec, label: String, value: String, tag: String, enabled: Boolean,
    modifier: Modifier, onChange: (String) -> Unit, onHelp: (PineInputSpec) -> Unit) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), color = if (enabled) TradingColors.Ink else TradingColors.Muted,
            style = MaterialTheme.typography.bodyMedium)
        InputHelp(spec, onHelp)
        IndicatorValueField(value, onChange, label, Modifier.width(112.dp).testTag(tag),
            enabled = enabled, invalid = spec.parse(value) == null)
        ChartColorButton("颜色 $label", value, "pick-$tag", enabled) { onChange(withPineAlpha(it, value)) }
    }
}

@Composable
internal fun PineLevelGrid(
    index: Int, levels: List<InlineLevel>, inputs: Map<String, String>, enabled: Boolean, styleOnly: Boolean,
    onChange: (PineInputSpec, String) -> Unit, onHelp: (PineInputSpec) -> Unit,
) {
    fun value(spec: PineInputSpec) = inputs[spec.key] ?: spec.defaultValue
    fun tag(spec: PineInputSpec) = "pine-input-$index-" + spec.key
    if (levels.size >= 4) {
        DividerLine()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (styleOnly) "层级颜色" else "层级设置", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            val selected = levels.count { it.toggle.parse(value(it.toggle)) == true }
            Text("$selected / " + levels.size, color = TradingColors.Muted, style = MaterialTheme.typography.labelMedium)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val space = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = if (space >= 432.dp && levels.none { it.toggle.showTitle }) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            levels.chunked(columns).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    for (level in pair) key(level.toggle.key) {
                        val color = level.color
                        if (styleOnly && color != null) {
                            PineColorInput(color, level.label, value(color), tag(color), enabled && color.enabled(inputs),
                                Modifier.weight(1f), { onChange(color, it) }, onHelp)
                        } else {
                            PineLevelCell(index, level, inputs, enabled, Modifier.weight(1f), onChange, onHelp)
                        }
                    }
                    if (columns == 2 && pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PineLevelCell(
    index: Int, level: InlineLevel, inputs: Map<String, String>, enabled: Boolean, modifier: Modifier,
    onChange: (PineInputSpec, String) -> Unit, onHelp: (PineInputSpec) -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    val (toggle, number, color) = level
    fun value(spec: PineInputSpec) = inputs[spec.key] ?: spec.defaultValue
    fun tag(spec: PineInputSpec) = "pine-input-$index-" + spec.key
    val checked = toggle.parse(value(toggle)) == true
    val editable = enabled && toggle.enabled(inputs)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (toggle.showTitle) {
            IndicatorCheckbox(toggle.title, checked, editable, tag(toggle), Modifier.weight(1f)) {
                onChange(toggle, it.toString())
            }
        } else {
            val name = LocalLanguage.current.render("显示") + " " + level.label
            Box(Modifier.size(40.dp).clip(shape).testTag(tag(toggle)).semantics { contentDescription = name }
                .toggleable(checked, enabled = editable, role = Role.Checkbox) { onChange(toggle, it.toString()) },
                contentAlignment = Alignment.Center) {
                Checkbox(checked, onCheckedChange = null, enabled = editable, modifier = Modifier.size(22.dp))
            }
        }
        val text = value(number)
        IndicatorValueField(text, { onChange(number, it) }, level.label, Modifier.weight(1f).testTag(tag(number)),
            enabled = enabled && number.enabled(inputs), invalid = number.parse(text) == null,
            keyboardType = if (number.kind == PineInputKind.INT) KeyboardType.Number else KeyboardType.Decimal)
        if (color != null) {
            val canPick = enabled && color.enabled(inputs)
            ChartColorButton("颜色 " + level.label, value(color), "pick-" + tag(color), canPick) { rgb ->
                onChange(color, withPineAlpha(rgb, value(color)))
            }
        }
        InputHelp(listOfNotNull(toggle, number, color).firstOrNull { it.tooltip.isNotBlank() }, onHelp)
    }
}
