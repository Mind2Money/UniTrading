package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartSyncSettings
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.drawing.WorkspaceFavoriteDrawingsBar

/** One draggable divider, shared by mouse and touch. Each side keeps at least 20% of the available space. */
@Composable
private fun ChartSplitPane(
    horizontal: Boolean, id: String, initialFraction: Float, ratios: MutableMap<String, Float>, modifier: Modifier,
    first: @Composable () -> Unit, second: @Composable () -> Unit,
) {
    val language = LocalLanguage.current
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val length = if (horizontal) maxWidth else maxHeight
        val dividerWidth = (length / 12).coerceIn(1.dp, 8.dp)
        val usable = with(density) { (length - dividerWidth).toPx() }.coerceAtLeast(1f)
        val ratio = ratios[id] ?: initialFraction
        val divider = Modifier.testTag("chart-divider-$id")
            .background(MaterialTheme.colorScheme.surface)
            .draggable(rememberDraggableState { delta ->
                ratios[id] = ((ratios[id] ?: initialFraction) + delta / usable).coerceIn(.2f, .8f)
            }, if (horizontal) Orientation.Horizontal else Orientation.Vertical)
            .semantics { contentDescription = language.render("拖动调整图表大小") }
        if (horizontal) Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(ratio).fillMaxHeight()) { first() }
            Box(divider.width(dividerWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
            }
            Box(Modifier.weight(1f - ratio).fillMaxHeight()) { second() }
        } else Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(ratio).fillMaxWidth()) { first() }
            Box(divider.height(dividerWidth).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.height(1.dp).fillMaxWidth().background(MaterialTheme.colorScheme.outlineVariant))
            }
            Box(Modifier.weight(1f - ratio).fillMaxWidth()) { second() }
        }
    }
}

@Composable
private fun LayoutIcon(layout: ChartSplitLayout, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(23.dp, 19.dp)) {
        val stroke = (if (layout.count >= 6) .9.dp else 1.15.dp).toPx()
        val inset = stroke / 2
        val region = Rect(inset, inset, size.width - inset, size.height - inset)
        fun drawDividers(pane: ChartLayoutPane, bounds: Rect) {
            if (pane !is ChartLayoutPane.Split) return
            val (first, second) = pane.bounds(bounds)
            if (pane.sideBySide) drawLine(color, first.topRight, first.bottomRight, stroke)
            else drawLine(color, first.bottomLeft, first.bottomRight, stroke)
            drawDividers(pane.first, first)
            drawDividers(pane.second, second)
        }
        drawRoundRect(color, region.topLeft, region.size, CornerRadius(2.dp.toPx()), style = Stroke(stroke))
        drawDividers(layout.panes, region)
    }
}

@Composable
internal fun ChartLayoutMenu(
    layout: ChartSplitLayout,
    synchronization: ChartSyncSettings? = null,
    onSynchronization: (ChartSyncSettings) -> Unit = {},
    onLayout: (ChartSplitLayout) -> Unit,
) {
    val language = LocalLanguage.current
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        AssistChip(onClick = { expanded = true }, modifier = Modifier.testTag("chart-layout-menu"),
            label = { Text("布局") }, leadingIcon = { LayoutIcon(layout, colors.onSurfaceVariant, Modifier.size(15.dp)) },
            colors = AssistChipDefaults.assistChipColors(containerColor = colors.surfaceContainerHigh.copy(alpha = .94f),
                labelColor = colors.onSurface, leadingIconContentColor = colors.onSurfaceVariant),
            border = BorderStroke(1.dp, colors.outlineVariant))
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.width(404.dp)) {
            Column(Modifier.padding(horizontal = 10.dp)) {
                ChartSplitLayout.byCount.forEach { (count, options) ->
                    if (count > 1) HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("$count", Modifier.width(23.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            options.forEach { option ->
                                val current = option == layout
                                Box(Modifier.size(34.dp).clip(RoundedCornerShape(7.dp))
                                    .background(if (current) colors.secondaryContainer else Color.Transparent)
                                    .clickable(role = Role.Button) { expanded = false; onLayout(option) }
                                    .testTag("chart-layout-${option.name}")
                                    .semantics { contentDescription = language.render(option.label); selected = current }, contentAlignment = Alignment.Center) {
                                    LayoutIcon(option, if (current) colors.onSecondaryContainer else colors.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (synchronization != null) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    Text("同步到当前布局", Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    ChartSyncToggle("商品代码", "symbol", synchronization.symbol) { onSynchronization(synchronization.copy(symbol = it)) }
                    ChartSyncToggle("周期", "interval", synchronization.interval) { onSynchronization(synchronization.copy(interval = it)) }
                    ChartSyncToggle("十字线", "crosshair", synchronization.crosshair) { onSynchronization(synchronization.copy(crosshair = it)) }
                    ChartSyncToggle("时间", "time", synchronization.time) { onSynchronization(synchronization.copy(time = it)) }
                    ChartSyncToggle("日期范围", "date-range", synchronization.dateRange) { onSynchronization(synchronization.copy(dateRange = it)) }
                }
            }
        }
    }
}

@Composable
private fun ChartSyncToggle(label: String, id: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).clip(RoundedCornerShape(6.dp))
        .toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .testTag("chart-sync-$id").padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onCheckedChange = null)
    }
}

/** A compact chip that matches the adjacent chart controls. */
@Composable
internal fun ChartNewWorkspaceButton(onClick: () -> Unit, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    AssistChip(onClick = onClick, enabled = enabled, modifier = Modifier.testTag("chart-new-workspace"),
        label = { Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("新建窗口")
        } },
        colors = AssistChipDefaults.assistChipColors(containerColor = colors.surfaceContainerHigh.copy(alpha = .94f),
            labelColor = colors.onSurface), border = BorderStroke(1.dp, colors.outlineVariant))
}

@Composable
internal fun ChartSplitWorkspace(
    layout: ChartSplitLayout,
    activeChart: String,
    chart: @Composable (String, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    chartId: (String) -> String = { it },
    ratiosOverride: MutableMap<String, Float>? = null,
    favoriteDrawings: ChartDrawings? = null,
    showFrames: Boolean = true,
) {
    val defaultRatios = remember { mutableStateMapOf<String, Float>() }
    val ratios = ratiosOverride ?: defaultRatios
    Box(modifier.testTag("split-workspace")) {
        ChartSplitContent(layout, layout.panes, "", ratios) { path ->
            val id = chartId(layout.cellId(path))
            val frame = if (showFrames) Modifier.chartFrame(active = id == activeChart && layout.count > 1) else Modifier
            Box(Modifier.fillMaxSize().then(frame).clipToBounds().testTag("split-cell-$id")) {
                key(id) { chart(id, Modifier.fillMaxSize()) }
            }
        }
        favoriteDrawings?.let { WorkspaceFavoriteDrawingsBar(it) }
    }
}

@Composable
internal fun Modifier.chartFrame(active: Boolean = false): Modifier {
    val colors = MaterialTheme.colorScheme
    return border(1.dp, if (active) colors.primary else colors.outlineVariant)
}

@Composable
private fun ChartSplitContent(
    layout: ChartSplitLayout, pane: ChartLayoutPane, path: String, ratios: MutableMap<String, Float>,
    chart: @Composable (String) -> Unit,
) {
    when (pane) {
        ChartLayoutPane.Cell -> chart(path)
        is ChartLayoutPane.Split -> ChartSplitPane(
            pane.sideBySide, pane.savedId ?: "${layout.name}:$path", pane.fraction, ratios, Modifier.fillMaxSize(),
            { ChartSplitContent(layout, pane.first, path + "0", ratios, chart) },
            { ChartSplitContent(layout, pane.second, path + "1", ratios, chart) },
        )
    }
}
