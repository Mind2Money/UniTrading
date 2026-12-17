package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.PineOutputStyle
import com.unitrading.chart.pine.PineOutputSpec
import com.unitrading.chart.pine.pineChineseSetting
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

@Composable
internal fun PineOutputStyleEditor(
    outputs: List<PineOutputSpec>, styles: Map<Int, PineOutputStyle>, enabled: Boolean,
    onChange: (Map<Int, PineOutputStyle>) -> Unit,
) {
    var expanded by remember(outputs) { mutableStateOf(outputs.singleOrNull()?.id) }
    val language = LocalLanguage.current
    val names = remember(outputs, language) {
        val counts = outputs.groupingBy { it.title }.eachCount()
        val seen = mutableMapOf<String, Int>()
        outputs.map { row ->
            val number = (seen[row.title] ?: 0) + 1
            seen[row.title] = number
            val name = if (language == UiLanguage.ENGLISH) row.title else pineChineseSetting(row.title)
            if (counts[row.title] == 1) name else "$name · $number"
        }
    }
    outputs.forEachIndexed { index, output ->
        key(output.id) {
            val style = styles[output.id] ?: PineOutputStyle()
            PineStyleRow(output, names[index], style, expanded == output.id, enabled,
                onExpand = { expanded = if (expanded == output.id) null else output.id },
                onChange = { next ->
                    if (enabled) onChange(if (next == PineOutputStyle()) styles - output.id else styles + (output.id to next))
                })
        }
    }
}

@Composable
private fun PineStyleRow(
    output: PineOutputSpec, title: String, style: PineOutputStyle, expanded: Boolean, enabled: Boolean,
    onExpand: () -> Unit, onChange: (PineOutputStyle) -> Unit,
) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val tag = "pine-output-${output.id}"
    val rgb = style.rgb ?: output.color
    val swatch = rgb?.let { Color(it or 0xFF000000.toInt()) } ?: colors.Accent
    val width = style.width ?: output.width
    val pattern = style.pattern ?: output.pattern?.let { IndicatorLinePattern.valueOf(it.name) }
    val shape = MaterialTheme.shapes.small
    Surface(Modifier.fillMaxWidth().testTag(tag), shape = RoundedCornerShape(12.dp),
        color = colors.Surface, border = BorderStroke(1.dp, if (expanded) colors.Accent.copy(.48f) else colors.Border)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f).clip(shape).clickable(enabled, role = Role.Button, onClick = onExpand)
                    .testTag("$tag-color").heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val brush = if (rgb == null) Brush.linearGradient(listOf(colors.Up, colors.Down)) else SolidColor(swatch)
                    Box(Modifier.size(32.dp).background(brush, shape).border(1.dp, colors.Muted.copy(.24f), shape))
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(title, style = type.titleSmall, color = colors.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (rgb == null) "跟随脚本" else colorHex(swatch), style = type.bodySmall, color = colors.Muted)
                    }
                    Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(16.dp), tint = colors.Muted)
                }
                if (pattern != null) LineSample(Modifier.width(68.dp), pattern, swatch, width ?: 1)
                ActionIcon(AppIcons.RestartAlt, "恢复默认", "$tag-reset", Modifier.size(38.dp),
                    enabled = enabled && style != PineOutputStyle(), iconSize = 18.dp) { onChange(PineOutputStyle()) }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 460.dp
                val options: @Composable () -> Unit = {
                    val label = if (output.columns) "柱宽" else "线宽"
                    val description = LocalLanguage.current.render(label)
                    StyleChoices(label, (1..5).toList(), width, enabled, "$tag-width",
                        { "$description $it" }, { onChange(style.copy(width = it.takeUnless { it == output.width })) }) { n, tint ->
                        Text(if (output.columns) "${n * 20}%" else "$n", color = tint, maxLines = 1, style = type.labelMedium)
                    }
                }
                val patterns: @Composable () -> Unit = {
                    if (output.supportsPattern) StyleChoices("线型", IndicatorLinePattern.entries, pattern, enabled, "$tag-pattern",
                        { LocalLanguage.current.render(it.label) },
                        { onChange(style.copy(pattern = it.takeUnless { it.name == output.pattern?.name })) }) { p, tint ->
                        LineSample(Modifier.fillMaxWidth().padding(horizontal = 7.dp), p, tint, 2)
                    }
                }
                if (narrow || !output.supportsPattern) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { options(); patterns() }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Box(Modifier.weight(1.2f)) { options() }
                        Box(Modifier.weight(1f)) { patterns() }
                    }
                }
            }
            if (expanded) {
                ColorControls(swatch, tag) { onChange(style.copy(rgb = it.toArgb() and 0xFFFFFF)) }
                if (style.rgb != null) TextButton({ onChange(style.copy(rgb = null)) }, Modifier.testTag("$tag-default-color"),
                    enabled = enabled) { Text("恢复脚本颜色") }
            }
        }
    }
}

@Composable
private fun <T> StyleChoices(
    label: String, items: List<T>, value: T?, enabled: Boolean, tag: String,
    description: @Composable (T) -> String, onSelect: (T) -> Unit, sample: @Composable (T, Color) -> Unit,
) {
    val colors = TradingColors
    val shape = MaterialTheme.shapes.small
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = colors.Muted, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.weight(1f).selectableGroup().background(colors.Shell, shape).padding(3.dp)) {
            for (item in items) {
                val selected = item == value
                val name = description(item)
                Box(Modifier.weight(1f).height(if (desktopPanel) 32.dp else 40.dp)
                    .clip(shape).background(if (selected) colors.Selection else Color.Transparent)
                    .selectable(selected, enabled, role = Role.RadioButton) { onSelect(item) }
                    .testTag("$tag-$item").semantics { contentDescription = name }, contentAlignment = Alignment.Center) {
                    sample(item, if (selected) colors.Accent else colors.Muted)
                }
            }
        }
    }
}

@Composable
private fun LineSample(modifier: Modifier, pattern: IndicatorLinePattern, color: Color, width: Int) {
    Canvas(modifier.height(14.dp)) {
        val dash = when (pattern) {
            IndicatorLinePattern.SOLID -> null
            IndicatorLinePattern.DASHED -> PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))
            IndicatorLinePattern.DOTTED -> PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx()))
        }
        drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), width.dp.toPx(), pathEffect = dash)
    }
}
