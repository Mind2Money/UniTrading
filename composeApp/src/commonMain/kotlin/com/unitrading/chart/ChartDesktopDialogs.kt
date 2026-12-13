package com.unitrading.chart

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartTemplate
import com.unitrading.app.ChartTemplateController
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.pineCompileCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ChartObjectsDialog(drawings: ChartDrawings, indicators: List<IndicatorConfig>, layers: ChartObjectLayers,
    onIndicators: ((List<IndicatorConfig>) -> Unit)?, onDismiss: () -> Unit, phone: Boolean = false,
    pineLibraries: Map<String, String> = emptyMap()) {
    val scope = rememberCoroutineScope()
    val ranks = layers.forSymbol(drawings.symbol)
    val sources = remember(indicators) {
        indicators.filter { it.kind == IndicatorKind.PINE }.map { it.pineSource ?: DEFAULT_PINE_SOURCE }.distinct()
    }
    val pineTitles by produceState(emptyMap<String, String>(), sources, pineLibraries) {
        value = withContext(Dispatchers.Default) {
            buildMap {
                for (source in sources) {
                    try {
                        put(source, pineCompileCache.compile(source, pineLibraries).title)
                    } catch (_: PineException) {
                        // A snippet with a missing dependency can still use its declared title.
                    }
                }
            }
        }
    }
    @Composable fun LayerMenu(key: String) {
        var expanded by remember(key) { mutableStateOf(false) }
        Box {
            TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = if (phone) 4.dp else 8.dp),
                modifier = (if (phone) Modifier.widthIn(min = 0.dp) else Modifier).testTag("object-layer-menu-$key")) { Text("层级", style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                listOf(true to "置于顶层", false to "置于底层").forEach { (front, label) ->
                    DropdownMenuItem(text = { Text(label) }, modifier = Modifier.testTag("object-layer-${if (front) "front" else "back"}-$key"), onClick = {
                        expanded = false
                        scope.launch { layers.move(drawings.symbol, key, indicators.map { it.id }, drawings.drawings.map { it.id }, front) }
                    })
                }
            }
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("对象树") }, text = {
        Column((if (phone) Modifier.fillMaxWidth().widthIn(max = 280.dp).heightIn(max = 280.dp) else Modifier.widthIn(min = 300.dp).heightIn(max = 420.dp))
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(if (phone) 0.dp else 4.dp)) {
            layers.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Text("绘图 · ${drawings.drawings.size}", style = MaterialTheme.typography.titleSmall)
            if (drawings.drawings.isEmpty()) Text("当前品种没有绘图", style = MaterialTheme.typography.bodySmall)
            drawings.drawings.asReversed().sortedByDescending { ranks[drawingLayerKey(it.id)] ?: 0L }.forEach { drawing ->
                Column(Modifier.fillMaxWidth().testTag("object-drawing-${drawing.id}")) {
                    TextButton(onClick = { drawings.select(drawing.id); onDismiss() }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(drawing.tool.label, maxLines = 1) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        LayerMenu(drawingLayerKey(drawing.id))
                        TextButton(onClick = { if (drawing.hidden) drawings.update(drawing.copy(hidden = false)) else drawings.hide(drawing.id) }, contentPadding = PaddingValues(horizontal = if (phone) 4.dp else 8.dp), modifier = (if (phone) Modifier.widthIn(min = 0.dp) else Modifier).testTag("object-drawing-visibility-${drawing.id}")) { Text(if (drawing.hidden) "显示" else "隐藏", style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge) }
                        TextButton(onClick = { drawings.update(drawing.copy(locked = !drawing.locked)) }, contentPadding = PaddingValues(horizontal = if (phone) 4.dp else 8.dp), modifier = if (phone) Modifier.widthIn(min = 0.dp) else Modifier) { Text(if (drawing.locked) "解锁" else "锁定", style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge) }
                        TextButton(onClick = { drawings.remove(drawing.id) }, enabled = !drawing.locked, contentPadding = PaddingValues(horizontal = if (phone) 4.dp else 8.dp), modifier = (if (phone) Modifier.widthIn(min = 0.dp) else Modifier).testTag("object-drawing-delete-${drawing.id}")) { Text("删除", style = if (phone) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge) }
                    }
                }
            }
            HorizontalDivider()
            Text("指标 · ${indicators.size}", style = MaterialTheme.typography.titleSmall)
            indicators.sortedByDescending { ranks[indicatorLayerKey(it.id)] ?: 0L }.forEach { indicator ->
                Column(Modifier.fillMaxWidth().testTag("object-indicator-${indicator.id}")) {
                    val title = if (indicator.kind == IndicatorKind.PINE)
                        pineTitles[indicator.pineSource ?: DEFAULT_PINE_SOURCE] ?: indicator.indicatorTitle()
                    else indicator.label
                    Text(title, modifier = Modifier.padding(horizontal = 8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        LayerMenu(indicatorLayerKey(indicator.id))
                        TextButton(onClick = { onIndicators?.invoke(indicators.map { if (it.id == indicator.id) it.copy(visible = !it.visible) else it }) }, enabled = onIndicators != null,
                            contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.testTag("object-indicator-visibility-${indicator.id}")) { Text(if (indicator.visible) "隐藏" else "显示") }
                        TextButton(onClick = { onIndicators?.invoke(indicators.filterNot { it.id == indicator.id }) }, enabled = onIndicators != null,
                            contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.testTag("object-indicator-delete-${indicator.id}")) { Text("删除") }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }, modifier = Modifier.testTag("chart-object-tree"))
}

@Composable
internal fun ChartTemplatesDialog(controller: ChartTemplateController, indicators: List<IndicatorConfig>, axis: PriceAxisSettings,
    onApply: (ChartTemplate) -> Unit, onDismiss: () -> Unit, phone: Boolean = false) {
    val templates by controller.templates.collectAsState()
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("图表模板") }, text = {
        Column((if (phone) Modifier.fillMaxWidth().widthIn(max = 280.dp).heightIn(max = 280.dp) else Modifier.widthIn(min = 300.dp).heightIn(max = 420.dp))
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(if (phone) 4.dp else 8.dp)) {
            Text("保存指标和价格轴设置，不包含订单、账户或绘图。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(value = name, onValueChange = { name = it.take(48) }, label = { Text("模板名称") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("chart-template-name"))
            TextButton(onClick = { scope.launch { busy = true; try { if (controller.save(ChartTemplate(name, indicators, axis))) name = "" } finally { busy = false } } },
                enabled = name.isNotBlank() && !busy, modifier = Modifier.testTag("chart-template-save")) { Text("保存或覆盖同名模板") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            templates.forEach { template ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    androidx.compose.material3.Text(template.name, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onApply(template); onDismiss() }, enabled = !busy, modifier = Modifier.testTag("chart-template-apply-${template.name}")) { Text("应用") }
                    TextButton(onClick = { scope.launch { busy = true; try { controller.delete(template.name) } finally { busy = false } } }, enabled = !busy) { Text("删除") }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }, modifier = Modifier.testTag("chart-templates"))
}

@Composable
internal fun ChartSettingsDialog(axis: PriceAxisSettings, showHistory: Boolean, onAxis: (PriceAxisSettings) -> Unit,
    onHistory: (Boolean) -> Unit, onAuto: () -> Unit, onIndicators: (() -> Unit)?, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("图表设置") }, text = {
        Column(Modifier.widthIn(min = 280.dp).heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
            @Composable fun setting(label: String, checked: Boolean, change: (Boolean) -> Unit) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(label); Switch(checked, change) }
            }
            setting("反转价格轴", axis.inverted) { onAxis(axis.copy(inverted = it)) }
            setting("价格轴在左侧", axis.left) { onAxis(axis.copy(left = it)) }
            setting("仅缩放价格图表", axis.chartOnly) { onAxis(axis.copy(chartOnly = it)) }
            setting("显示历史交易", showHistory, onHistory)
            TextButton(onClick = onAuto) { Text("自动适应屏幕") }
            if (onIndicators != null) TextButton(onClick = { onDismiss(); onIndicators() }) { Text("指标设置") }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }, modifier = Modifier.testTag("chart-settings-dialog"))
}
