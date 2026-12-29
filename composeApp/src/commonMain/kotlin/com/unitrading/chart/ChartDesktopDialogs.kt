package com.unitrading.chart

import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.TradingFormDialog
import com.unitrading.ui.ActionDialog
import com.unitrading.ui.CompactSwitch
import androidx.compose.foundation.layout.*
import com.unitrading.ui.DialogActions
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.workspaceDialogs
import com.unitrading.ui.tabletDialogs
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.SettingsGlyph
import com.unitrading.ui.DividerLine
import com.unitrading.ui.IndicatorValueField
import com.unitrading.ui.LocalLanguage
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
import com.unitrading.app.ChartTemplateFile
import com.unitrading.app.ChartTransfer
import com.unitrading.ui.rememberTemplateFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@Composable
internal fun ChartTemplatesDialog(controller: ChartTemplateController, indicators: List<IndicatorConfig>, axis: PriceAxisSettings,
    onApply: (ChartTemplate) -> Unit, onDismiss: () -> Unit, phone: Boolean = false, transfer: ChartTransfer? = null) {
    val workspace = workspaceDialogs && !phone
    val toolSize = if (workspace && tabletDialogs) 48.dp else if (workspace) 40.dp else 34.dp
    val templates by controller.templates.collectAsState()
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var replacing by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<ChartTemplateFile?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val files = if (transfer != null) rememberTemplateFiles(onRead = { result ->
        busy = true
        scope.launch {
            try {
                review = withContext(Dispatchers.Default) { ChartTemplateFile.decode(result.getOrThrow()) }
            } catch (_: Exception) { failure = "无法读取模板，请检查文件格式和版本。" }
            finally { busy = false }
        }
    }, onWrite = { if (it.isFailure) failure = "导出失败，请检查文件权限和剩余空间。" }) else null
    fun export(snapshot: ChartTemplate) {
        if (transfer == null || files == null) return
        busy = true
        failure = null
        scope.launch {
            try { files.write(transfer.export(snapshot)) }
            catch (_: Exception) { failure = "无法导出模板，请检查指标和 Pine 依赖。" }
            finally { busy = false }
        }
    }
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
        ChartListPanel("图表模板", SettingsGlyph.template, "chart-templates", "chart-templates-close", ::dismiss,
            phone, if (phone) 440.dp else 560.dp, enabled = !busy) { side ->
            val colors = TradingColors
            val type = MaterialTheme.typography
            val plain = ButtonDefaults.textButtonColors(contentColor = colors.Ink)
            val scroll = rememberScrollState()
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)
                .padding(horizontal = side, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IndicatorValueField(name, { name = it.take(48); replacing = false; deleting = null }, "模板名称",
                        Modifier.weight(1f).testTag("chart-template-name"), enabled = !busy, placeholder = "模板名称")
                    if (workspace) {
                        if (!replacing || existing == null) DialogActionButton(::save, Modifier.testTag("chart-template-save"),
                            enabled = name.isNotBlank() && !busy, danger = existing != null) {
                            Text(if (existing == null) "保存" else "覆盖")
                        }
                    } else TextButton(::save, Modifier.heightIn(min = 40.dp).testTag("chart-template-save"), shape = MaterialTheme.shapes.small,
                        colors = plain, contentPadding = PaddingValues(horizontal = 10.dp), enabled = name.isNotBlank() && !busy) {
                        if (existing == null) {
                            Icon(AppIcons.Add, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(when { existing == null -> "保存"; replacing -> "确认覆盖"; else -> "覆盖" })
                    }
                }
                if (workspace && replacing && existing != null) {
                    androidx.compose.material3.Text(existing.name, style = type.titleSmall, color = colors.Ink)
                    Text("同名模板将被替换，再次确认后保存。", style = type.bodySmall, color = colors.Loss)
                    DialogActions {
                        DialogCancelButton({ replacing = false }, enabled = !busy) { Text("取消") }
                        DialogActionButton(::save, Modifier.testTag("chart-template-save"), enabled = !busy, danger = true) {
                            Text("确认覆盖")
                        }
                    }
                }
                if (files != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({ export(ChartTemplate(name.trim().ifBlank { "UniTrading" }, indicators, axis)) },
                            Modifier.weight(1f).testTag("chart-template-export"), enabled = !busy,
                            colors = plain, shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(6.dp)) {
                            Icon(AppIcons.Download, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("导出当前图表")
                        }
                        TextButton({ failure = null; files.read() }, Modifier.weight(1f).testTag("chart-template-import"),
                            enabled = !busy, colors = plain, shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(6.dp)) {
                            Icon(AppIcons.Folder, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("导入模板")
                        }
                    }
                    Text("文件包含当前主题、外观、周期及指标的 Pine 源码和参数，请仅与可信的人分享。",
                        style = type.bodySmall, color = colors.Muted)
                    failure?.let { Text(it, style = type.bodySmall, color = colors.Loss) }
                }
                if (!workspace && replacing && existing != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("同名模板将被替换，再次确认后保存。", Modifier.weight(1f), style = type.bodySmall, color = colors.Loss)
                        TextButton({ replacing = false }, enabled = !busy) { Text("取消") }
                    }
                }
                error?.let { Text(it, color = colors.Loss, style = type.bodySmall) }
                DividerLine(Modifier.padding(vertical = 4.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("我的模板", Modifier.weight(1f), style = type.titleSmall, color = colors.Ink)
                    Text(templates.size.toString() + " / 20", style = type.labelMedium, color = colors.Muted)
                }
                Column(Modifier.fillMaxWidth()) {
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
                            if (workspace && confirming) {
                                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    androidx.compose.material3.Text(template.name, style = type.titleSmall, color = colors.Ink)
                                    Text("确认删除此模板？", style = type.bodySmall, color = colors.Loss)
                                    DialogActions {
                                        DialogCancelButton({ deleting = null }, Modifier.testTag("chart-template-cancel-delete"), enabled = !busy) {
                                            Text("取消")
                                        }
                                        DialogActionButton({ delete(template) }, Modifier.testTag("chart-template-confirm-delete"),
                                            enabled = !busy, danger = true) { Text("删除") }
                                    }
                                }
                            } else Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!phone) Icon(AppIcons.Candlestick, null, Modifier.size(18.dp), tint = colors.Ink)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    androidx.compose.material3.Text(template.name, style = type.bodyMedium, color = colors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (confirming) Text("确认删除此模板？", style = type.bodySmall, color = colors.Loss)
                                    else androidx.compose.material3.Text(detail, style = type.bodySmall, color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (confirming) {
                                    TextButton({ deleting = null }, Modifier.testTag("chart-template-cancel-delete"), enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text("取消") }
                                    TextButton({ delete(template) }, Modifier.testTag("chart-template-confirm-delete"), enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text("删除", color = colors.Loss) }
                                } else {
                                    TextButton({
                                        name = template.name
                                        deleting = null
                                        replacing = true
                                        scope.launch { scroll.scrollTo(0) }
                                    },Modifier.testTag("chart-template-overwrite-" + template.name),
                                        enabled = !busy,contentPadding = PaddingValues(horizontal = 4.dp)) { Text("覆盖") }
                                    if (files != null) ActionIcon(AppIcons.Download, "导出模板", "chart-template-export-" + template.name,
                                        Modifier.size(if (phone) 40.dp else toolSize), enabled = !busy, iconSize = 18.dp, tint = colors.Muted) { export(template) }
                                    TextButton({ onApply(template); onDismiss() }, Modifier.testTag("chart-template-apply-" + template.name),
                                        enabled = !busy, shape = MaterialTheme.shapes.small, colors = plain,
                                        contentPadding = PaddingValues(horizontal = 10.dp)) { Text("应用") }
                                    ActionIcon(AppIcons.Delete, "删除", "chart-template-delete-" + template.name, Modifier.size(if (phone) 42.dp else toolSize),
                                        enabled = !busy, iconSize = 17.dp, tint = colors.Muted) { replacing = false; deleting = template.name }
                                }
                            }
                        }
                    }
                }
            }
            DividerLine(Modifier.padding(horizontal = side))
            Row(Modifier.fillMaxWidth().padding(horizontal = side, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(AppIcons.Info, null, Modifier.size(16.dp), tint = colors.Muted)
                Text("保存指标和价格轴设置，不包含订单、账户或绘图。", style = type.bodySmall, color = colors.Muted)
            }
        }
    }
    if (transfer != null) review?.let { file ->
        TradingFormDialog(onDismissRequest = { if (!busy) review = null },
            title = { Text("应用导入的模板？") },
            text = { Column(if (workspace) Modifier.verticalScroll(rememberScrollState()) else Modifier,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                androidx.compose.material3.Text(file.template.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val interval = file.rangeTicks?.let { "Range $it" } ?: com.unitrading.broker.Timeframe.ofSeconds(file.seconds).label
                androidx.compose.material3.Text(interval + "  ·  " + LocalLanguage.current.render("指标") + " × " + file.template.indicators.size)
                Text("将替换当前图表的指标、周期和外观，并应用全局主题。只导入可信来源的 Pine 脚本。")
            } },
            confirmButton = {
                fun applyFile() {
                    busy = true
                    scope.launch {
                        try { transfer.apply(file); onDismiss() }
                        catch (_: Exception) { failure = "应用失败，请检查周期支持、Pine 依赖和本机存储。" }
                        finally { busy = false; review = null }
                    }
                }
                val button = Modifier.testTag("chart-template-import-confirm")
                if (workspace) DialogActionButton(::applyFile, button, enabled = !busy) { Text("应用") }
                else Button(::applyFile, button, enabled = !busy) { Text("应用") }
            },
            dismissButton = { DialogCancelButton({ review = null }, enabled = !busy) { Text("取消") } })
    }
}

@Composable
internal fun ChartSettingsDialog(axis: PriceAxisSettings, showHistory: Boolean, onAxis: (PriceAxisSettings) -> Unit,
    onHistory: (Boolean) -> Unit, onAuto: () -> Unit, onIndicators: (() -> Unit)?, onDismiss: () -> Unit) {
    ActionDialog("图表设置", AppIcons.Settings, "关闭", onDismiss, onDismiss, cancel = null,
        modifier = Modifier.testTag("chart-settings-dialog")) {
        @Composable fun setting(label: String, checked: Boolean, change: (Boolean) -> Unit) {
            Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f))
                CompactSwitch(checked, change)
            }
        }
        setting("反转价格轴", axis.inverted) { onAxis(axis.copy(inverted = it)) }
        setting("价格轴在左侧", axis.left) { onAxis(axis.copy(left = it)) }
        setting("仅缩放价格图表", axis.chartOnly) { onAxis(axis.copy(chartOnly = it)) }
        DividerLine()
        setting("显示历史交易", showHistory, onHistory)
        DividerLine()
        TextButton(onClick = onAuto, modifier = Modifier.fillMaxWidth()) {
            Text("自动适应屏幕", Modifier.weight(1f))
            Icon(AppIcons.Fullscreen, null, Modifier.size(18.dp))
        }
        if (onIndicators != null) TextButton(onClick = { onDismiss(); onIndicators() }, modifier = Modifier.fillMaxWidth()) {
            Text("指标设置", Modifier.weight(1f))
            Icon(AppIcons.ChevronRight, null, Modifier.size(18.dp))
        }
    }
}
