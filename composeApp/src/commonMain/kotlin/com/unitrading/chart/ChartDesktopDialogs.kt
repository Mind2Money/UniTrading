package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartSettingsPanel
import com.unitrading.ui.DividerLine
import com.unitrading.ui.IndicatorValueField
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.SettingsBlock
import com.unitrading.ui.TradingColors
import com.unitrading.ui.render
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
import kotlinx.coroutines.launch

@Composable
internal fun ChartTemplatesDialog(controller: ChartTemplateController, indicators: List<IndicatorConfig>, axis: PriceAxisSettings,
    onApply: (ChartTemplate) -> Unit, onDismiss: () -> Unit, phone: Boolean = false) {
    val templates by controller.templates.collectAsState()
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var replacing by remember { mutableStateOf(false) }
    val existing = templates.firstOrNull { it.name == name.trim() }
    fun dismiss() { if (!busy) onDismiss() }
    fun save() {
        if (existing != null && !replacing) {
            replacing = true
            deleting = null
            return
        }
        val snapshot = ChartTemplate(name, indicators, axis)
        busy = true
        scope.launch {
            try {
                if (controller.save(snapshot)) { name = ""; replacing = false; deleting = null }
            } finally { busy = false }
        }
    }
    fun delete(template: ChartTemplate) {
        busy = true
        scope.launch {
            try { if (controller.delete(template.name)) deleting = null }
            finally { busy = false }
        }
    }
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        ChartSettingsPanel("图表模板", AppIcons.Layers, "chart-templates", if (phone) 440.dp else 560.dp, "chart-templates-close", ::dismiss,
            emptyList(), 0, { "" }, {}, enabled = !busy, footer = {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(AppIcons.Info, null, Modifier.size(16.dp), tint = TradingColors.Muted)
                    Text("保存指标和价格轴设置，不包含订单、账户或绘图。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                }
            }) { side ->
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = side).padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val colors = TradingColors
                val type = MaterialTheme.typography
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IndicatorValueField(name, { name = it.take(48); replacing = false; deleting = null }, "模板名称",
                        Modifier.weight(1f).testTag("chart-template-name"), enabled = !busy, placeholder = "模板名称")
                    Button(::save, Modifier.heightIn(min = 40.dp).testTag("chart-template-save"), shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = 16.dp), enabled = name.isNotBlank() && !busy) {
                        if (existing == null) {
                            Icon(AppIcons.Add, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(when { existing == null -> "保存"; replacing -> "确认覆盖"; else -> "覆盖" })
                    }
                }
                if (replacing && existing != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("同名模板将被替换，再次确认后保存。", Modifier.weight(1f), style = type.bodySmall, color = colors.Loss)
                        TextButton({ replacing = false }, enabled = !busy) { Text("取消") }
                    }
                }
                error?.let { Text(it, color = colors.Loss, style = type.bodySmall) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("我的模板", Modifier.weight(1f), style = type.titleSmall, color = colors.Ink)
                    Text(templates.size.toString() + " / 20", style = type.labelMedium, color = colors.Muted)
                }
                SettingsBlock {
                    if (templates.isEmpty()) {
                        Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(AppIcons.Folder, null, Modifier.size(26.dp), tint = colors.Muted)
                            Text("输入名称，保存当前图表配置", style = type.bodyMedium, color = colors.Muted)
                        }
                    }
                    templates.asReversed().forEachIndexed { index, template ->
                        if (index != 0) DividerLine()
                        key(template.name) {
                            val confirming = deleting == template.name
                            val language = LocalLanguage.current
                            val mode = when (template.axis.mode) {
                                PriceScaleMode.REGULAR -> "常规"
                                PriceScaleMode.PERCENT -> "百分比"
                                PriceScaleMode.INDEXED -> "指数化为 100"
                                PriceScaleMode.LOGARITHMIC -> "对数"
                            }
                            val detail = remember(template, language) {
                                val summary = template.indicators.joinToString(", ", limit = 3, truncated = "…") {
                                    if (it.kind == IndicatorKind.PINE) it.indicatorTitle() else it.label
                                }
                                language.render(mode) + "  ·  " + summary.ifEmpty { language.render("无指标") }
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!phone) Box(Modifier.size(34.dp).background(colors.Shell, MaterialTheme.shapes.small),
                                    contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Candlestick, null, Modifier.size(19.dp), tint = colors.Muted)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    androidx.compose.material3.Text(template.name, style = type.titleSmall, color = colors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (confirming) Text("确认删除此模板？", style = type.bodySmall, color = colors.Loss)
                                    else androidx.compose.material3.Text(detail, style = type.bodySmall, color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (confirming) {
                                    TextButton({ deleting = null }, Modifier.testTag("chart-template-cancel-delete"), enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text("取消") }
                                    TextButton({ delete(template) }, Modifier.testTag("chart-template-confirm-delete"), enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text("删除", color = colors.Loss) }
                                } else {
                                    FilledTonalButton({ onApply(template); onDismiss() }, Modifier.testTag("chart-template-apply-" + template.name),
                                        enabled = !busy, shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 12.dp),
                                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.Selection, contentColor = colors.Accent)) { Text("应用") }
                                    ActionIcon(AppIcons.Delete, "删除", "chart-template-delete-" + template.name, Modifier.size(if (phone) 42.dp else 34.dp),
                                        enabled = !busy, iconSize = 17.dp, tint = colors.Muted) { replacing = false; deleting = template.name }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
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
