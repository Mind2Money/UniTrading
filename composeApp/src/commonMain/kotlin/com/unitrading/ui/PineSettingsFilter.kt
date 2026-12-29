package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.chart.PineOutputStyle
import com.unitrading.chart.pine.PineInputSpec
import com.unitrading.chart.pine.PineOutputSpec
import com.unitrading.chart.pine.pineChineseSetting
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

internal data class PineSettingsFilter(val query: String = "", val changedOnly: Boolean = false) {
    private val term = query.trim()
    val active get() = term.isNotEmpty() || changedOnly

    fun matches(label: String) = term.isEmpty() || label.contains(term, ignoreCase = true) ||
        pineChineseSetting(label).contains(term, ignoreCase = true)

    fun includes(spec: PineInputSpec, values: Map<String, String>): Boolean {
        if (changedOnly) {
            val current = values[spec.key] ?: return false
            if (current == spec.defaultValue || spec.parse(current)?.let { it == spec.parse(spec.defaultValue) } == true) return false
        }
        return matches(spec.title) || matches(spec.group.ifBlank { "常规参数" }) ||
            (spec.group.isBlank() && matches("General")) || spec.key.substringAfter(':').contains(term, true) ||
            spec.tooltip.contains(term, true)
    }

    fun includes(spec: PineOutputSpec, styles: Map<Int, PineOutputStyle>) =
        (!changedOnly || (styles[spec.id] ?: PineOutputStyle()) != PineOutputStyle()) &&
            (matches(spec.title) || matches("绘图样式") || matches("Plot styles"))

    // Preserve inline controls as a unit, including the switch that enables the matching field.
    fun apply(groups: Map<String, List<PineInputRowSpec>>, values: Map<String, String>, style: Boolean):
        Map<String, List<PineInputRowSpec>> {
        if (!active) return groups
        return groups.mapValues { (_, rows) ->
            rows.mapNotNull { row ->
                if (row.levels.isEmpty()) row.takeIf { it.fields.any { spec -> includes(spec, values) } }
                else {
                    val levels = row.levels.filter { level ->
                        val specs = if (style) listOfNotNull(level.color)
                            else listOfNotNull(level.toggle, level.number, level.color)
                        specs.any { includes(it, values) } || (!changedOnly && matches(level.label))
                    }
                    if (levels.isEmpty()) null else row.copy(levels = levels)
                }
            }
        }.filterValues { it.isNotEmpty() }
    }
}

@Composable
internal fun PineFilterBar(filter: PineSettingsFilter, enabled: Boolean, onFilter: (PineSettingsFilter) -> Unit) {
    val c = TradingColors
    val shape = MaterialTheme.shapes.small
    val language = LocalLanguage.current
    val label = language.render("搜索参数或分组")
    val tablet = LocalTabletWorkspace.current
    val height = if (tablet) 44.dp else 38.dp
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(filter.query, { onFilter(filter.copy(query = it.take(96))) },
            Modifier.weight(1f).testTag("pine-search").semantics { contentDescription = label },
            singleLine = true, enabled = enabled, cursorBrush = SolidColor(c.Accent),
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink),
            decorationBox = { field ->
                Row(Modifier.fillMaxWidth().heightIn(min = height).background(c.Shell, shape)
                    .border(1.dp, if (filter.query.isBlank()) c.Border else c.Accent, shape)
                    .padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(AppIcons.Search, null, Modifier.size(17.dp), tint = c.Muted)
                    Box(Modifier.weight(1f)) {
                        if (filter.query.isEmpty()) Text(label, color = c.Muted, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                    if (filter.query.isNotEmpty()) ActionIcon(AppIcons.Close, "清空搜索", "pine-search-clear",
                        Modifier.size(if (tablet) 44.dp else 30.dp), enabled = enabled, iconSize = 16.dp, tint = c.Muted) { onFilter(filter.copy(query = "")) }
                }
            })
        val checked = filter.changedOnly
        Row(Modifier.clip(shape).background(if (checked) c.Selection else c.Surface)
            .border(1.dp, if (checked) c.Accent.copy(.45f) else c.Border, shape)
            .toggleable(checked, enabled, Role.Checkbox) { onFilter(filter.copy(changedOnly = it)) }
            .testTag("pine-changed-only").heightIn(min = height).padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (checked) AppIcons.Check else AppIcons.Tune, null, Modifier.size(16.dp),
                tint = if (checked) c.Accent else c.Muted)
            Text("仅看已修改", style = MaterialTheme.typography.labelMedium, color = if (checked) c.Accent else c.Ink)
        }
    }
}

@Composable
internal fun PineSettingsGroup(title: String, count: Int, tag: String, collapsed: Boolean, filtering: Boolean,
    onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val c = TradingColors
    val language = LocalLanguage.current
    val expanded = filtering || !collapsed
    val state = language.render(if (expanded) "已展开" else "已收起")
    SettingsBlock {
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .clickable(enabled = !filtering, role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = state }.testTag(tag).heightIn(min = if (LocalTabletWorkspace.current) 44.dp else 32.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!filtering) Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp), tint = c.Muted)
            val label = if (title == "Calculation" && language == UiLanguage.CHINESE) "计算" else title
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = c.Ink)
            Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = c.Muted)
        }
        if (expanded) content()
    }
}

@Composable
internal fun PineEmptyFilter(filter: PineSettingsFilter) {
    Box(Modifier.fillMaxWidth().testTag("pine-empty-filter").padding(20.dp), contentAlignment = Alignment.Center) {
        Text(if (filter.changedOnly && filter.query.isBlank()) "本页没有已修改项" else "本页没有匹配项",
            style = MaterialTheme.typography.bodyMedium, color = TradingColors.Muted)
    }
}
