package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.LocalChartPlatform

private val pineTitleDeclaration = Regex("""^\s*indicator\s*\(\s*(?:title\s*=\s*)?(["'])(.*?)\1""", RegexOption.MULTILINE)

/** Use a literal declaration as a fallback while a Pine indicator is hidden or still calculating. */
internal fun IndicatorConfig.indicatorTitle(): String =
    if (kind == IndicatorKind.PINE)
        pineSource?.let { pineTitleDeclaration.find(it)?.groupValues?.get(2)?.take(96) }?.takeIf { it.isNotBlank() } ?: kind.title
    else kind.title + label.removePrefix(kind.label)

@Composable
internal fun ChartIndicatorControls(configs: List<IndicatorConfig>, computed: List<ComputedIndicator>, barIndex: Int,
    instrument: Instrument, chrome: ChartChrome, touch: Boolean, timeframe: Timeframe, collapsed: Boolean, maxHeight: Dp,
    modifier: Modifier = Modifier, onLayer: ((String, Int) -> Unit)? = null,
    onPinePerformance: (() -> Unit)? = null, onToggle: () -> Unit) {
    if (configs.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (!collapsed) ChartIndicatorLegend(configs, computed, barIndex, instrument, chrome, touch, timeframe,
            Modifier.widthIn(max = 420.dp).fillMaxWidth().heightIn(max = maxHeight), onLayer)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            ChartIndicatorListToggle(configs.size, collapsed, onToggle)
            if (onPinePerformance != null) {
                ActionIcon(AppIcons.Analytics, "Pine 性能", "chart-pine-performance", Modifier.size(if (touch) 38.dp else 30.dp),
                    iconSize = 18.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant, onClick = onPinePerformance)
            }
        }
    }
}

@Composable
private fun ChartIndicatorListToggle(count: Int, collapsed: Boolean, onClick: () -> Unit) {
    val language = LocalLanguage.current
    val scheme = MaterialTheme.colorScheme
    val label = if (collapsed) "展开指标列表" else "收起指标列表"
    Surface(onClick, Modifier.testTag("indicator-list-toggle").semantics { contentDescription = language.render(label) },
        shape = MaterialTheme.shapes.small, color = Color.Transparent, contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Row(Modifier.heightIn(min = 30.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Icon(if (collapsed) AppIcons.ExpandMore else AppIcons.ExpandLess, null, Modifier.size(18.dp))
            if (collapsed) Text(count.toString(), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Includes hidden indicators and separate panes so their chart controls remain reachable. */
@Composable
private fun ChartIndicatorLegend(configs: List<IndicatorConfig>, computed: List<ComputedIndicator>,
    barIndex: Int, instrument: Instrument, chrome: ChartChrome, touch: Boolean, timeframe: Timeframe,
    modifier: Modifier, onLayer: ((String, Int) -> Unit)?) {
    val language = LocalLanguage.current
    val scheme = MaterialTheme.colorScheme
    val controlWidth = if (touch) 42.dp else 32.dp
    val rowHeight = if (touch) 42.dp else 24.dp
    // Leave a little room for Material's icon centering at fractional desktop scales.
    // A clipped final pixel makes it impossible to scroll the button fully into view.
    val controls = Modifier.size(controlWidth, if (touch) rowHeight else 20.dp)
    val valueStyle = MaterialTheme.typography.labelMedium.onChart()
    val hintStyle = MaterialTheme.typography.labelSmall.onChart()
    val revealOnHover = LocalChartPlatform.current == ChartPlatform.DESKTOP
    val actionCount = listOfNotNull(chrome.onIndicatorVisibility, chrome.onEditIndicator, chrome.onDeleteIndicator, chrome.onIndicatorAlert, onLayer).size
    var touchedRow by remember { mutableStateOf<String?>(null) }
    val computedById = remember(computed) { computed.groupBy { it.config.id } }
    // Keep the original outer spacing around the stack, only tightening the gaps between rows.
    Column(modifier.testTag("indicator-legend-list").verticalScroll(rememberScrollState())
        .padding(vertical = if (touch) 0.dp else 4.dp)) {
        for (config in configs) key(config.id) {
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            var focused by remember { mutableStateOf(false) }
            val actionsVisible = if (revealOnHover) hovered || focused else touchedRow == config.id
            val readout = computedById[config.id]?.let { indicators ->
                val outputs = indicators.map { it.readout(barIndex, instrument) }
                outputs.firstOrNull { it.values.isNotEmpty() } ?: outputs.firstOrNull()
            }
            val title = readout?.title ?: remember(config) { config.indicatorTitle() }
            val revealActions = if (revealOnHover) Modifier.hoverable(interaction).onFocusChanged { focused = it.hasFocus }.focusGroup()
                else Modifier.clickable(enabled = actionCount > 0, indication = null, interactionSource = null,
                    onClickLabel = language.render(if (actionsVisible) "收起 $title 操作" else "显示 $title 操作")) {
                    touchedRow = config.id.takeUnless { actionsVisible }
                }
            Row(Modifier.fillMaxWidth().heightIn(min = rowHeight).padding(start = 8.dp, end = 2.dp)
                .testTag("indicator-row-${config.id}").then(revealActions), verticalAlignment = Alignment.CenterVertically) {
                val inRange = config.visibility.includes(timeframe, chrome.rangeBars != null)
                val textColor = if (config.visible && inRange) scheme.onSurface else scheme.onSurfaceVariant
                Row(Modifier.weight(1f).testTag("indicator-readout"), horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = textColor, style = valueStyle, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    if (config.visible && !inRange) Text("周期限制", color = scheme.onSurfaceVariant,
                        style = hintStyle, maxLines = 1)
                    readout?.values.orEmpty().forEach { (value, color) ->
                        Text(value, color = parseHexColor(color) ?: scheme.onSurfaceVariant,
                            style = valueStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(Modifier.alpha(if (actionsVisible) 1f else 0f).testTag("indicator-row-actions-${config.id}")
                    .semantics { stateDescription = language.render(if (actionsVisible) "操作可见" else "操作已收起") }) {
                    if (!actionsVisible && !revealOnHover) {
                        Spacer(Modifier.width(controlWidth * actionCount))
                        return@Row
                    }
                    chrome.onIndicatorVisibility?.let { change ->
                        ActionIcon(if (config.visible) AppIcons.Visibility else AppIcons.VisibilityOff,
                            if (config.visible) "隐藏 $title" else "显示 $title", "indicator-row-visibility-${config.id}", controls,
                            iconSize = 17.dp) { change(config.id) }
                    }
                    chrome.onIndicatorAlert?.takeIf { chrome.rangeBars == null && chrome.replayAxisSession == null }?.let { create ->
                        val alerts = computedById[config.id]?.firstNotNullOfOrNull { it.pine?.result?.alerts }.orEmpty()
                        val supported = remember(config.pineSource) {
                            config.pineSource?.let { com.unitrading.app.supportsAlertScript(it) } == true
                        }
                        val dynamic = remember(config.pineSource) {
                            config.pineSource?.let { com.unitrading.app.hasDynamicAlerts(it) } == true
                        }
                        val allowed = config.kind != IndicatorKind.PINE || (alerts.isNotEmpty() || dynamic) && supported
                        ActionIcon(AppIcons.Notifications, "创建指标警报", "indicator-row-alert-${config.id}", controls,
                            enabled = allowed, iconSize = 17.dp) { create(config, alerts.map { it.title to it.message }) }
                    }
                    if (onLayer != null) LayerAction("indicator-layer", config.id, controls) { delta ->
                        onLayer(config.id, delta)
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
            }
        }
    }
}
