package com.unitrading.chart

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.unitrading.ui.ChartToolMenu
import com.unitrading.ui.ChartToolItem
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.broker.Instrument
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.drawing.ToolChip
import com.unitrading.chart.drawing.DrawingIcons
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.pineCompileCache
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.WorkspaceIcons
import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.LocalChartPlatform
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.PanelSearch
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.TradingFormDialog
import com.unitrading.ui.workspaceDialogs
import com.unitrading.ui.TradingColors
import com.unitrading.ui.render
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

private fun Drawing.anchorPrice(instrument: Instrument): String =
    points.firstOrNull()?.price?.takeIf { it.isFinite() }?.let { instrument.formatPrice(it.roundToLong()) }.orEmpty()

private fun Drawing.caption(instrument: Instrument): String =
    text.lineSequence().firstOrNull { it.isNotBlank() }?.take(100) ?: anchorPrice(instrument)

@Composable
internal fun ChartObjectsDialog(instrument: Instrument, drawings: ChartDrawings, indicators: List<IndicatorConfig>, layers: ChartObjectLayers,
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
    val symbol = drawings.symbol
    val allDrawings = drawings.drawings
    val language = LocalLanguage.current
    var query by remember(symbol) { mutableStateOf("") }
    var showDrawings by remember(symbol) { mutableStateOf(true) }
    var showIndicators by remember(symbol) { mutableStateOf(true) }
    var managing by remember(symbol) { mutableStateOf(false) }
    var folderDialog by remember(symbol) { mutableStateOf(false) }
    var folded by remember(symbol) { mutableStateOf(emptySet<String>()) }
    val chosen = drawings.selection
    val search = query.trim()
    // A search should find an object even if its group was previously collapsed.
    var expandFoundDrawings by remember(search) { mutableStateOf(true) }
    var expandFoundIndicators by remember(search) { mutableStateOf(true) }
    val drawingsOpen = if (search.isEmpty()) showDrawings else expandFoundDrawings
    val indicatorsOpen = if (search.isEmpty()) showIndicators else expandFoundIndicators
    fun IndicatorConfig.title() = if (kind == IndicatorKind.PINE)
        pineTitles[pineSource ?: DEFAULT_PINE_SOURCE] ?: indicatorTitle() else label
    val drawingRows = remember(allDrawings, ranks, instrument, search, language) {
        allDrawings.asReversed().filter {
            search.isEmpty() || language.render(it.tool.label).contains(search, true) ||
                it.folder.contains(search, true) || it.text.contains(search, true) || it.anchorPrice(instrument).contains(search, true)
        }.sortedByDescending { ranks[drawingLayerKey(it.id)] ?: 0L }
    }
    val folders = remember(drawingRows) { drawingRows.groupBy { it.folder }.toSortedFolderList() }
    val indicatorRows = remember(indicators, ranks, pineTitles, search, language) {
        indicators.filter {
            search.isEmpty() || it.title().contains(search, true) || language.render(it.kind.title).contains(search, true)
        }.sortedByDescending { ranks[indicatorLayerKey(it.id)] ?: 0L }
    }
    fun move(key: String, delta: Int) {
        // Filtering is visual only. Layer moves always include objects outside the search results.
        scope.launch { layers.moveBy(symbol, key, indicators.map { it.id }, allDrawings.map { it.id }, delta) }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val colors = TradingColors
        val type = MaterialTheme.typography
        val compact = phone || LocalChartPlatform.current != ChartPlatform.DESKTOP
        // Keep the search field stationary while typing or collapsing a group.
        val rows = remember(symbol) { (allDrawings.size + indicators.size).coerceIn(1, 7) }
        val height = (if (compact) 254.dp else 232.dp) + 54.dp * rows
        ChartListPanel("对象树", WorkspaceIcons.objects, "chart-object-tree", "object-tree-close",
            onDismiss, phone, 444.dp, height, symbol) { side ->
            Column(Modifier.padding(horizontal = side, vertical = 8.dp)) {
                PanelSearch(query, "搜索绘图、文件夹或指标", "object-tree-search") { query = it }
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolChip(if (managing) "完成 · ${chosen.size}" else "多选整理", "tree-manage", managing) {
                        managing = !managing
                        drawings.multiMode = false
                    }
                    if (managing) {
                        ToolChip("全选当前结果", "tree-select-all") { drawings.selectMany(drawingRows.map { it.id }.toSet()) }
                        ToolChip("清空选择", "tree-clear") { drawings.select(null) }
                        if (chosen.isNotEmpty()) {
                            ToolChip("移至文件夹", "tree-move") { folderDialog = true }
                            ToolChip("回图表", "tree-return") { onDismiss() }
                        }
                    }
                }
                if (folderDialog) FolderDialog(drawings, chosen) { folderDialog = false }
                layers.error?.let { Text(it, color = colors.Loss, style = type.bodySmall) }
            }
            val list = rememberLazyListState()
            LaunchedEffect(search) { list.scrollToItem(0) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 8.dp), state = list) {
                if (search.isEmpty() || drawingRows.isNotEmpty()) {
                    item("drawings") {
                        ObjectGroup("绘图 · ${drawingRows.size}", "object-group-drawings", drawingRows.isNotEmpty(),
                            drawingsOpen, compact) {
                            if (search.isEmpty()) showDrawings = !showDrawings else expandFoundDrawings = !expandFoundDrawings
                        }
                    }
                    if (drawingsOpen) for ((folder, members) in folders) {
                        val expanded = search.isNotEmpty() || folder !in folded
                        if (folder.isNotEmpty() || folders.size > 1) item("folder:$folder") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    ObjectGroup("${folder.ifBlank { "未归档" }} · ${members.size}", "folder-$folder",
                                        search.isEmpty(), expanded, compact) {
                                        folded = if (expanded) folded + folder else folded - folder
                                    }
                                }
                                if (managing) ToolChip("整组选择", "folder-select-$folder") {
                                    drawings.selectMany(members.map { it.id }.toSet())
                                }
                            }
                        }
                        if (expanded) items(members, key = { drawingLayerKey(it.id) }) { drawing ->
                            val key = drawingLayerKey(drawing.id)
                            ObjectRow(language.render(drawing.tool.label) + if (drawing.groupId != null) " · 组合" else "",
                                drawing.caption(instrument), DrawingIcons.of(drawing.tool), parseHexColor(drawing.style.color) ?: colors.Accent,
                                !drawing.hidden, compact, selected = drawing.id in chosen,
                                onSelect = { if (managing) drawings.toggleSelection(drawing.id) else { drawings.select(drawing.id); onDismiss() } },
                                onVisibility = {
                                    drawings.setGroupHidden(drawing.id, !drawing.hidden)
                                },
                                locked = drawing.locked || drawings.lockDrawings, onLock = { drawings.toggleGroupLock(drawing.id) },
                                onDelete = { drawings.removeGroup(drawing.id) }, layerKey = key, onMove = { move(key, it) })
                        }
                    }
                }
                if (search.isEmpty() || indicatorRows.isNotEmpty()) {
                    item("indicators") {
                        ObjectGroup("指标 · ${indicatorRows.size}", "object-group-indicators", indicatorRows.isNotEmpty(),
                            indicatorsOpen, compact) {
                            if (search.isEmpty()) showIndicators = !showIndicators else expandFoundIndicators = !expandFoundIndicators
                        }
                    }
                    if (indicatorsOpen) items(indicatorRows, key = { indicatorLayerKey(it.id) }) { indicator ->
                        val key = indicatorLayerKey(indicator.id)
                        val line = indicator.kind.lines.indexOfFirst { !it.histogram }
                        val tint = if (line < 0) colors.Accent else parseHexColor(indicator.color(line)) ?: colors.Accent
                        ObjectRow(indicator.title(), language.render(indicator.kind.title),
                            WorkspaceIcons.indicators,
                            tint, indicator.visible, compact, editable = onIndicators != null,
                            onVisibility = {
                                onIndicators?.invoke(indicators.map { if (it.id == indicator.id) it.copy(visible = !it.visible) else it })
                            },
                            onDelete = { onIndicators?.invoke(indicators.filterNot { it.id == indicator.id }) },
                            layerKey = key, onMove = { move(key, it) })
                    }
                }
                if (drawingRows.isEmpty() && indicatorRows.isEmpty()) item("empty") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 22.dp), contentAlignment = Alignment.Center) {
                        Text(if (search.isEmpty()) "当前没有绘图或指标" else "没有匹配的对象",
                            style = type.bodyMedium, color = colors.Muted)
                    }
                }
            }
        }
    }
}

private fun Map<String, List<Drawing>>.toSortedFolderList() =
    entries.sortedWith(compareBy<Map.Entry<String, List<Drawing>>> { it.key.isEmpty() }.thenBy { it.key })

@Composable
private fun FolderDialog(drawings: ChartDrawings, ids: Set<String>, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val contents = drawings.drawings
    val names = contents.map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()
    val editable = contents.count { it.id in ids && !it.locked && !drawings.lockDrawings }
    fun save(value: String) { drawings.assignFolder(ids, value); close() }
    val workspace = workspaceDialogs
    val body: @Composable () -> Unit = {
        val content = if (workspace) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(content, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("已选 ${ids.size} 项，可移动 $editable 项。空文件夹自动移除。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth().testTag("tree-folder-name"),
                singleLine = true, label = { Text("新建或选择文件夹") })
            Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                names.forEach { folder ->
                    ToolChip(folder, "tree-folder-$folder", folder == name) { name = folder }
                }
            }
            TextButton({ save("") }, enabled = editable > 0) { Text("移出文件夹") }
        }
    }
    val enabled = name.isNotBlank() && editable > 0
    if (workspace) TradingFormDialog(onDismissRequest = close, title = { Text("移至文件夹") }, text = body,
        confirmButton = { DialogActionButton({ save(name) }, enabled = enabled) { Text("移动") } },
        dismissButton = { DialogCancelButton(close) { Text("取消") } })
    else AlertDialog(onDismissRequest = close, title = { Text("移至文件夹") }, text = body,
        confirmButton = { Button({ save(name) }, enabled = enabled) { Text("移动") } },
        dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
private fun ObjectGroup(label: String, tag: String, enabled: Boolean, expanded: Boolean, compact: Boolean, onToggle: () -> Unit) {
    val colors = TradingColors
    val state = LocalLanguage.current.render(if (expanded) "已展开" else "已收起")
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).testTag(tag)
        .clickable(enabled, role = Role.Button, onClick = onToggle)
        .semantics { if (enabled) stateDescription = state }
        .heightIn(min = if (compact) 46.dp else 38.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(if (expanded && enabled) AppIcons.ExpandMore else AppIcons.ChevronRight, null, Modifier.size(17.dp),
            tint = colors.Muted.copy(alpha = if (enabled) 1f else .4f))
        Text(label, color = colors.Muted, style = MaterialTheme.typography.labelLarge)
        HorizontalDivider(Modifier.weight(1f).padding(start = 6.dp), color = colors.Border)
    }
}

@Composable
private fun ObjectRow(
    title: String, detail: String, icon: ImageVector, tint: Color, visible: Boolean, compact: Boolean,
    layerKey: String, onMove: (Int) -> Unit, onVisibility: () -> Unit, onDelete: () -> Unit,
    selected: Boolean = false, onSelect: (() -> Unit)? = null, editable: Boolean = true,
    locked: Boolean = false, onLock: (() -> Unit)? = null,
) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val tag = "object-${layerKey.substringBefore(':')}"
    val id = layerKey.substringAfter(':')
    val action = if (compact) 44.dp else 36.dp
    val active = if (visible) colors.Ink else colors.Muted.copy(alpha = .72f)
    val size = Modifier.size(action)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Row(Modifier.fillMaxWidth().testTag("$tag-$id").clip(RoundedCornerShape(7.dp)).hoverable(hover)
        .background(if (hovered) colors.Ink.copy(alpha = .06f) else Color.Transparent).heightIn(min = 54.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val click = if (onSelect != null) Modifier.clickable(role = Role.Button, onClick = onSelect) else Modifier
        Row(Modifier.weight(1f).then(click).heightIn(min = 54.dp).padding(start = if (compact) 4.dp else 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(18.dp), tint = if (visible) tint else colors.Muted)
            Column(Modifier.weight(1f)) {
                // User-entered notes and Pine titles are literal text in both languages.
                androidx.compose.material3.Text(title, style = type.bodyMedium, color = active, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail.isNotBlank()) androidx.compose.material3.Text(detail, style = type.bodySmall, color = colors.Muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = colors.Ink)
        if (onLock != null) ActionIcon(if (locked) AppIcons.Lock else AppIcons.LockOpen, if (locked) "解锁" else "锁定",
            "$tag-lock-$id", size, tint = if (locked) colors.Ink else colors.Muted, iconSize = 18.dp, onClick = onLock)
        LayerAction("object-layer", layerKey, size, onMove)
        ActionIcon(if (visible) AppIcons.Visibility else AppIcons.VisibilityOff, if (visible) "隐藏" else "显示",
            "$tag-visibility-$id", size, enabled = editable, iconSize = 19.dp, tint = if (visible) colors.Muted else colors.Accent,
            onClick = onVisibility)
        ActionIcon(AppIcons.Delete, "删除", "$tag-delete-$id", size, enabled = editable && !locked,
            tint = colors.Muted.copy(alpha = if (editable && !locked) .8f else .26f), iconSize = 19.dp, onClick = onDelete)
    }
}

@Composable
internal fun LayerAction(prefix: String, layerKey: String, size: Modifier, onMove: (Int) -> Unit) {
    val colors = TradingColors
    Box {
        var open by remember { mutableStateOf(false) }
        ActionIcon(WorkspaceIcons.zOrder, "层级", "$prefix-menu-$layerKey", size, tint = colors.Muted, iconSize = 18.dp) { open = true }
        ChartToolMenu(open, { open = false }, "层级", WorkspaceIcons.zOrder, Modifier.widthIn(min = 196.dp)) {
            @Composable fun item(label: String, id: String, icon: ImageVector, delta: Int) {
                ChartToolItem(text = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) },
                    modifier = Modifier.testTag("$prefix-$id-$layerKey"), onClick = { open = false; onMove(delta) })
            }
            item("置于顶层", "front", DrawingIcons.LayerFront, Int.MAX_VALUE)
            item("上移一层", "forward", DrawingIcons.LayerForward, 1)
            item("下移一层", "backward", DrawingIcons.LayerBackward, -1)
            item("置于底层", "back", DrawingIcons.LayerBack, Int.MIN_VALUE)
        }
    }
}
