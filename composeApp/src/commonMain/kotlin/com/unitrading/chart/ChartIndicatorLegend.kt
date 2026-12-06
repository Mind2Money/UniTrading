package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons

private val pineTitleDeclaration = Regex("""^\s*indicator\s*\(\s*(?:title\s*=\s*)?(["'])(.*?)\1""", RegexOption.MULTILINE)

/** Use a literal declaration as a fallback while a Pine indicator is hidden or still calculating. */
internal fun IndicatorConfig.indicatorTitle(): String =
    if (kind == IndicatorKind.PINE)
        pineSource?.let { pineTitleDeclaration.find(it)?.groupValues?.get(2)?.take(96) }?.takeIf { it.isNotBlank() } ?: label
    else label

@Composable
internal fun ChartIndicatorListToggle(count: Int, collapsed: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val label = if (collapsed) "展开指标列表" else "收起指标列表"
    Surface(onClick, modifier.testTag("indicator-list-toggle").semantics { contentDescription = label },
        shape = MaterialTheme.shapes.medium, color = scheme.surfaceContainerHigh.copy(alpha = .96f),
        border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Row(Modifier.heightIn(min = 36.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Icon(if (collapsed) AppIcons.ExpandMore else AppIcons.ExpandLess, null, Modifier.size(18.dp))
            Text(count.toString(), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Includes hidden indicators and separate panes so their chart controls remain reachable. */
@Composable
internal fun ChartIndicatorLegend(configs: List<IndicatorConfig>, computed: List<ComputedIndicator>,
    barIndex: Int, instrument: Instrument, chrome: ChartChrome, touch: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val controls = Modifier.size(if (touch) 42.dp else 32.dp)
    val computedById = remember(computed) { computed.groupBy { it.config.id } }
    Surface(modifier.testTag("indicator-legend-list"), color = scheme.surfaceContainerHigh.copy(alpha = .94f),
        shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            configs.forEachIndexed { index, config -> key(config.id) {
                val readout = computedById[config.id]?.let { indicators ->
                    val outputs = indicators.map { it.readout(barIndex, instrument) }
                    outputs.firstOrNull { it.values.isNotEmpty() } ?: outputs.firstOrNull()
                }
                val title = readout?.title ?: remember(config) { config.indicatorTitle() }
                Row(Modifier.fillMaxWidth().heightIn(min = if (touch) 42.dp else 32.dp).padding(start = 8.dp, end = 2.dp)
                    .testTag("indicator-row-${config.id}"), verticalAlignment = Alignment.CenterVertically) {
                    val textColor = if (config.visible) scheme.onSurface else scheme.onSurfaceVariant
                    Row(Modifier.weight(1f).testTag("indicator-readout"), horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, color = textColor, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        readout?.values.orEmpty().forEach { (value, color) ->
                            Text(value, color = parseHexColor(color) ?: scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    chrome.onIndicatorVisibility?.let { change ->
                        ActionIcon(if (config.visible) AppIcons.Visibility else AppIcons.VisibilityOff,
                            if (config.visible) "隐藏 $title" else "显示 $title", "indicator-row-visibility-${config.id}", controls,
                            iconSize = 17.dp) { change(config.id) }
                    }
                    chrome.onEditIndicator?.let { edit ->
                        ActionIcon(AppIcons.Settings, "$title 设置", "indicator-row-settings-${config.id}", controls,
                            iconSize = 17.dp) { edit(config.id, title) }
                    }
                    chrome.onDeleteIndicator?.let { delete ->
                        ActionIcon(AppIcons.Delete, "删除 $title", "indicator-row-delete-${config.id}", controls,
                            iconSize = 17.dp) { delete(config.id) }
                    }
                }
                if (index < configs.lastIndex) HorizontalDivider(color = scheme.outlineVariant.copy(alpha = .65f))
            } }
        }
    }
}
