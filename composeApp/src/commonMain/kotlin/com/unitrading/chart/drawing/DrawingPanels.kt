package com.unitrading.chart.drawing

import com.unitrading.app.canAlert

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ColorPicker
import com.unitrading.ui.DividerLine
import com.unitrading.ui.FormDialog
import com.unitrading.ui.TradingColors
import com.unitrading.ui.colorHex
import com.unitrading.ui.GuideTarget
import com.unitrading.ui.guideAnchor
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val HUES = listOf("#F23645", "#FF9800", "#FFEB3B", "#4CAF50", "#089981", "#00BCD4", "#2962FF", "#673AB7", "#9C27B0", "#E91E63")
private val GRAYS = listOf("#FFFFFF", "#DBDBDB", "#B8B8B8", "#9C9C9C", "#808080", "#636363", "#4A4A4A", "#333333", "#1F1F1F", "#000000")

/** Grays, the hues, and three tints and two shades of each hue. */
private val swatchRows: List<List<Color>> = buildList {
    add(GRAYS.map { colorOf(it) })
    add(HUES.map { colorOf(it) })
    listOf(.72f, .5f, .28f).forEach { amount -> add(HUES.map { lerp(colorOf(it), Color.White, amount) }) }
    listOf(.2f, .4f).forEach { amount -> add(HUES.map { lerp(colorOf(it), Color.Black, amount) }) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwatchPalette(selected: String?, tag: String, onColor: (String) -> Unit, onCustom: () -> Unit) {
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).width(228.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        swatchRows.forEachIndexed { r, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                row.forEachIndexed { c, color ->
                    val hex = colorHex(color)
                    Box(Modifier.size(21.dp).clip(MaterialTheme.shapes.extraSmall).background(color)
                        .then(if (hex.equals(selected, true)) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall) else Modifier)
                        .clickable(role = Role.Button) { onColor(hex) }.testTag("$tag-$r-$c").semantics { contentDescription = hex })
                }
            }
        }
        TextButton(onCustom, Modifier.testTag("$tag-custom")) { Text("自定义颜色") }
    }
}

/** A swatch that opens the palette; [opacity] adds a slider. */
@Composable
private fun ColorButton(label: String, hex: String?, tag: String, opacity: Float? = null, onOpacity: ((Float) -> Unit)? = null, onOpacityDone: (() -> Unit)? = null, onClear: (() -> Unit)? = null, onColor: (String) -> Unit) {
    val language = LocalLanguage.current
    var open by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    val color = hex?.let { colorOf(it) }
    Box {
        Box(Modifier.size(32.dp).clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { open = true }.testTag(tag).semantics { contentDescription = language.render(label) }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(20.dp).background(color ?: Color.Transparent, CircleShape).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
        }
        DropdownMenu(open, { open = false }) {
            SwatchPalette(hex, tag, { onColor(it); open = false }, { custom = true })
            if (onOpacity != null && opacity != null) {
                Row(Modifier.padding(horizontal = 12.dp).width(220.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("不透明度 ${(opacity * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(92.dp))
                    Slider(opacity, onOpacity, Modifier.weight(1f).height(28.dp).testTag("$tag-opacity"), valueRange = 0f..1f, onValueChangeFinished = onOpacityDone)
                }
            }
            if (onClear != null) TextButton({ onClear(); open = false }, Modifier.testTag("$tag-none").padding(horizontal = 8.dp)) { Text("不填充") }
        }
        if (custom) ColorPicker(label, color ?: TradingColors.Accent, { custom = false }) { value -> onColor(colorHex(value)); custom = false; open = false }
    }
}

@Composable
private fun MenuButton(label: String, tag: String, content: @Composable (close: () -> Unit) -> Unit, button: @Composable () -> Unit) {
    val language = LocalLanguage.current
    var open by remember { mutableStateOf(false) }
    Box {
        Box(Modifier.heightIn(min = 32.dp).widthIn(min = 32.dp).clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { open = true }.testTag(tag).semantics { contentDescription = language.render(label) }, contentAlignment = Alignment.Center) { button() }
        DropdownMenu(open, { open = false }) { content { open = false } }
    }
}

/** Quick edits of the selected drawing; it can be dragged away from what it covers. */
@Composable
internal fun DrawingFloatingBar(drawings: ChartDrawings, modifier: Modifier = Modifier) {
    val d = drawings.selected ?: return
    var offset by remember { mutableStateOf(IntOffset.Zero) }
    /** The drawing as it was before an opacity drag, so the whole drag is one undo step. */
    var opacityStart by remember(d.id) { mutableStateOf<Drawing?>(null) }
    val locked = d.locked || drawings.lockDrawings
    val button = Modifier.size(32.dp)
    fun style(change: DrawingStyle.() -> DrawingStyle) = drawings.update(d.copy(style = d.style.change()))
    Surface(modifier.offset { offset }.testTag("drawing-bar"), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface, shadowElevation = 3.dp) {
        Row(Modifier.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 16.dp, height = 36.dp).pointerInput(Unit) {
                detectDragGestures { change, amount -> change.consume(); offset = IntOffset(offset.x + amount.x.roundToInt(), offset.y + amount.y.roundToInt()) }
            }, contentAlignment = Alignment.Center) { Icon(AppIcons.DragIndicator, contentDescription = "拖动工具条", Modifier.size(14.dp), tint = TradingColors.Muted) }
            ColorButton("线条颜色", d.style.color, "drawing-bar-color") { hex -> style { copy(color = hex) } }
            if (d.tool.hasFill) ColorButton("填充颜色", d.style.fill, "drawing-bar-fill", d.style.fillAlpha, { value -> if (opacityStart == null) opacityStart = d; drawings.preview(d.copy(style = d.style.copy(fillAlpha = value))) }, {
                opacityStart?.let { start -> drawings.preview(start); drawings.update(start.copy(style = start.style.copy(fillAlpha = d.style.fillAlpha))) }
                opacityStart = null
            }, { style { copy(fill = null) } }) { hex -> style { copy(fill = hex) } }
            if (d.tool.hasText) ColorButton("文字颜色", d.style.textColor ?: d.style.color, "drawing-bar-text") { hex -> style { copy(textColor = hex) } }
            MenuButton("线宽", "drawing-bar-width", { close ->
                listOf(1f, 2f, 3f, 4f).forEach { width ->
                    DropdownMenuItem(text = { Text("${width.roundToInt()} px") }, onClick = { style { copy(width = width) }; close() }, modifier = Modifier.testTag("drawing-width-${width.roundToInt()}"))
                }
            }) { Text("${d.style.width.roundToInt()}px", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 4.dp)) }
            MenuButton("线型", "drawing-bar-dash", { close ->
                DrawingDash.entries.forEach { dash ->
                    DropdownMenuItem(text = { Text(dash.label) }, onClick = { style { copy(dash = dash) }; close() }, modifier = Modifier.testTag("drawing-dash-${dash.name}"))
                }
            }) { Text(d.style.dash.label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 4.dp)) }
            if (d.tool.hasText) ActionIcon(AppIcons.Edit, "编辑文字", "drawing-bar-edit", button, iconSize = 18.dp) { drawings.openText(d.id) }
            ActionIcon(AppIcons.Settings, "设置", "drawing-bar-settings", button, iconSize = 18.dp) { drawings.openSettings(d.id) }
            ActionIcon(if (d.locked) DrawingIcons.Locked else DrawingIcons.Unlocked, if (d.locked) "解锁" else "锁定", "drawing-bar-lock", button, iconSize = 18.dp, enabled = !drawings.lockDrawings) { drawings.toggleLock(d.id) }
            ActionIcon(DrawingIcons.Clone, "克隆", "drawing-bar-clone", button, iconSize = 18.dp) { drawings.clone(d.id) }
            ActionIcon(AppIcons.Delete, "移除", "drawing-bar-remove", button, iconSize = 18.dp, enabled = !locked || drawings.removeLockedToo) { drawings.remove(d.id) }
        }
    }
}

@Composable
internal fun DrawingContextMenu(layer: DrawingLayer, onAlert: ((Drawing) -> Unit)? = null, onObjects: (() -> Unit)? = null, onPositionOrder: ((Drawing) -> Unit)? = null) {
    val drawings = layer.controller
    val at = drawings.menuAt ?: return
    val d = drawings.selected ?: return
    val timeframe = layer.ctx?.timeframe ?: return
    val scope = rememberCoroutineScope()
    var orderMenu by remember(d.id) { mutableStateOf(false) }
    var visibilityMenu by remember(d.id) { mutableStateOf(false) }
    Box(Modifier.offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }) {
        DropdownMenu(true, { drawings.closeMenu() }, Modifier.widthIn(min = 280.dp).testTag("drawing-context-menu")) {
            @Composable fun item(label: String, tag: String, icon: ImageVector, onClick: () -> Unit) = DropdownMenuItem(
                text = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(20.dp).testTag("drawing-menu-icon-$tag")) },
                onClick = onClick, modifier = Modifier.testTag("drawing-menu-$tag"))
            Box {
                DropdownMenuItem(text = { Text("视觉顺序") }, leadingIcon = { Icon(AppIcons.Layers, null, Modifier.size(20.dp).testTag("drawing-menu-icon-order")) },
                    trailingIcon = { Icon(AppIcons.ChevronRight, null) }, onClick = { orderMenu = true }, modifier = Modifier.testTag("drawing-menu-order"))
                DropdownMenu(orderMenu, { orderMenu = false }, offset = androidx.compose.ui.unit.DpOffset(280.dp, (-48).dp)) {
                    listOf(Triple("置于顶层", "front", Int.MAX_VALUE), Triple("置于底层", "back", Int.MIN_VALUE),
                        Triple("上移一层", "forward", 1), Triple("下移一层", "backward", -1)).forEach { (label, tag, amount) ->
                        item(label, tag, when (tag) { "front" -> DrawingIcons.LayerFront; "back" -> DrawingIcons.LayerBack; "forward" -> DrawingIcons.LayerForward; else -> DrawingIcons.LayerBackward }) { orderMenu = false; drawings.moveOrder(d.id, amount) }
                    }
                }
            }
            Box {
                DropdownMenuItem(text = { Text("时间周期可见性") }, leadingIcon = { Icon(AppIcons.Calendar, null, Modifier.size(20.dp).testTag("drawing-menu-icon-visibility")) }, trailingIcon = { Icon(AppIcons.ChevronRight, null) },
                    onClick = { visibilityMenu = true }, modifier = Modifier.testTag("drawing-menu-visibility"))
                DropdownMenu(visibilityMenu, { visibilityMenu = false }, offset = androidx.compose.ui.unit.DpOffset(280.dp, (-48).dp)) {
                    listOf(DrawingTimeVisibility.CURRENT_AND_ABOVE to "当前及以上时间周期", DrawingTimeVisibility.CURRENT_AND_BELOW to "当前及以下时间周期",
                        DrawingTimeVisibility.CURRENT to "仅当前时间周期", DrawingTimeVisibility.ALL to "所有时间周期").forEach { (mode, label) ->
                        val isSelected = d.timeVisibility == mode && d.hiddenIntervals.isEmpty()
                        DropdownMenuItem(text = { Text(label) },
                            leadingIcon = { Icon(when (mode) {
                                DrawingTimeVisibility.CURRENT_AND_ABOVE -> DrawingIcons.TimeAbove
                                DrawingTimeVisibility.CURRENT_AND_BELOW -> DrawingIcons.TimeBelow
                                DrawingTimeVisibility.CURRENT -> DrawingIcons.TimeCurrent
                                DrawingTimeVisibility.ALL -> DrawingIcons.TimeAll
                            }, null, Modifier.size(20.dp).testTag("drawing-menu-icon-visibility-${mode.name}")) },
                            trailingIcon = { if (isSelected) Icon(AppIcons.Check, "当前可见性", Modifier.size(20.dp).testTag("drawing-menu-visibility-check-${mode.name}")) },
                            onClick = {
                                drawings.update(d.copy(timeVisibility = mode, visibilityReferenceSeconds = timeframe.seconds, hiddenIntervals = emptySet()))
                                visibilityMenu = false; drawings.closeMenu()
                            }, modifier = Modifier.testTag("drawing-menu-visibility-${mode.name}").semantics { selected = isSelected })
                    }
                }
            }
            DropdownMenuItem(text = { Text("对象树") }, leadingIcon = { Icon(AppIcons.Layers, null, Modifier.size(20.dp).testTag("drawing-menu-icon-objects")) }, enabled = onObjects != null, onClick = { drawings.closeMenu(); onObjects?.invoke() }, modifier = Modifier.testTag("drawing-menu-objects"))
            DividerLine(Modifier.padding(vertical = 4.dp))
            if (onAlert != null && d.canAlert()) item("创建绘图警报", "alert", AppIcons.Notifications) {
                drawings.closeMenu()
                onAlert(d)
            }
            item("复制", "copy", DrawingIcons.Clone) { drawings.copySelected(); drawings.closeMenu() }
            if (onPositionOrder != null && d.tool in listOf(DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION)) {
                item("创建挂单…", "create-order", AppIcons.OrderEntry) { drawings.closeMenu(); onPositionOrder(d) }
            }
            if (drawings.supportsDrawingSync) {
                DividerLine(Modifier.padding(vertical = 4.dp))
                DrawingSyncScope.entries.forEach { choice ->
                    val label = when (choice) {
                        DrawingSyncScope.LOCAL -> "没有同步"
                        DrawingSyncScope.LAYOUT -> "同步到当前布局图表"
                        DrawingSyncScope.GLOBAL -> "本机全局同步"
                    }
                    DropdownMenuItem(text = { Text(label) },
                        leadingIcon = { Icon(when (choice) { DrawingSyncScope.LOCAL -> AppIcons.Close; DrawingSyncScope.LAYOUT -> AppIcons.Link; DrawingSyncScope.GLOBAL -> AppIcons.Language }, null, Modifier.size(20.dp).testTag("drawing-menu-icon-sync-${choice.name}")) },
                        trailingIcon = { if (d.syncScope == choice) Icon(AppIcons.Check, "当前同步范围", Modifier.size(20.dp)) },
                        onClick = { scope.launch { drawings.changeSyncScope(d.id, choice); drawings.closeMenu() } }, modifier = Modifier.testTag("drawing-menu-sync-${choice.name}"))
                }
            }
            DividerLine(Modifier.padding(vertical = 4.dp))
            item(if (d.locked) "解锁" else "锁定", "lock", if (d.locked) DrawingIcons.Locked else DrawingIcons.Unlocked) { drawings.toggleLock(d.id) }
            item("隐藏", "hide", AppIcons.VisibilityOff) { drawings.hide(d.id) }
            item("移除", "remove", AppIcons.Delete) { drawings.remove(d.id) }
            DividerLine(Modifier.padding(vertical = 4.dp))
            item("设置…", "settings", AppIcons.Settings) { drawings.openSettings(d.id) }
            if (d.tool.hasText) item("编辑文字…", "text", AppIcons.Edit) { drawings.openText(d.id) }
        }
    }
}

/** Asks for a drawing's text, a post's link, or a table's cells. */
@Composable
internal fun DrawingTextDialog(drawings: ChartDrawings) {
    val id = drawings.textEditId ?: return
    val source = remember(id) { drawings.drawings.firstOrNull { it.id == id } } ?: return
    if (source.tool == DrawingTool.TABLE) { TableDialog(drawings, source); return }
    var text by remember(id) { mutableStateOf(source.text) }
    var link by remember(id) { mutableStateOf(source.link) }
    val needsLink = source.tool == DrawingTool.POST || source.tool == DrawingTool.IDEA
    val uriHandler = LocalUriHandler.current
    AlertDialog(onDismissRequest = { drawings.closeText(true) }, title = { Text(source.tool.label) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (needsLink) OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth().testTag("drawing-link"), label = { Text("链接") }, singleLine = true)
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 96.dp).testTag("drawing-text"), label = { Text(if (needsLink) "内容" else "文字") }, minLines = 3)
            if (needsLink && link.isNotBlank()) TextButton({ runCatching { uriHandler.openUri(link.trim()) } }, Modifier.testTag("drawing-open-link")) { Text("打开链接") }
        }
    }, confirmButton = {
        TextButton({ drawings.update(source.copy(text = text, link = link.trim())); drawings.closeText(false) }, Modifier.testTag("drawing-text-save"), enabled = text.isNotBlank() || link.isNotBlank()) { Text("确定") }
    }, dismissButton = { TextButton({ drawings.closeText(true) }, Modifier.testTag("drawing-text-cancel")) { Text("取消") } })
}

@Composable
private fun TableDialog(drawings: ChartDrawings, source: Drawing) {
    var rows by remember(source.id) { mutableStateOf(source.table) }
    FormDialog("表格", "确定", rows.isNotEmpty(), { drawings.update(source.copy(table = rows)); drawings.closeText(false) }, { drawings.closeText(false) }, "drawing-table-dialog", "drawing-table-cancel", "drawing-table-save") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEachIndexed { r, row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEachIndexed { c, cell ->
                        OutlinedTextField(cell, { value -> rows = rows.mapIndexed { i, old -> if (i == r) old.mapIndexed { j, v -> if (j == c) value else v } else old } }, Modifier.weight(1f).testTag("table-cell-$r-$c"), singleLine = true)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val columns = rows.firstOrNull()?.size ?: 0
                TextButton({ rows = rows + listOf(List(columns) { "" }) }, Modifier.testTag("table-add-row"), enabled = rows.size < 20) { Text("添加行") }
                TextButton({ rows = rows.map { it + "" } }, Modifier.testTag("table-add-column"), enabled = columns < 10) { Text("添加列") }
                TextButton({ rows = rows.dropLast(1) }, Modifier.testTag("table-remove-row"), enabled = rows.size > 1) { Text("删除行") }
                TextButton({ rows = rows.map { it.dropLast(1) } }, Modifier.testTag("table-remove-column"), enabled = columns > 1) { Text("删除列") }
            }
        }
    }
}

/** Everything of the drawing layer that sits over the plot: quick bar, menus, dialogs and the value tooltip. */
@Composable
internal fun BoxScope.DrawingChartOverlays(layer: DrawingLayer, compact: Boolean, showFavorites: Boolean = true,
    onObjects: (() -> Unit)? = null, onPositionOrder: ((Drawing) -> Unit)? = null,
    showToolbarToggle: Boolean = compact, onAlert: ((Drawing) -> Unit)? = null) {
    val drawings = layer.controller
    DrawingContextMenu(layer, onAlert, onObjects, onPositionOrder)
    DrawingValuesTooltip(layer)
    // A phone's legend and toolbar leave no room at the top, so the bar sits above the navigation there.
    DrawingFloatingBar(drawings, if (compact) Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp) else Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = 92.dp))
    if (showFavorites) WorkspaceFavoriteDrawingsBar(drawings)
    DrawingTextDialog(drawings)
    DrawingSettingsDialog(layer)
    // The tab on the plot's edge brings the touch toolbar in and out without reserving a side rail.
    if (showToolbarToggle) Surface(Modifier.align(Alignment.CenterStart), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface.copy(alpha = .9f), shadowElevation = 2.dp) {
        ActionIcon(DrawingIcons.of(DrawingTool.TREND_LINE), "画图工具", "chart-drawing-tools",
            Modifier.size(width = 32.dp, height = 44.dp).then(if (drawings.toolbarOpen) Modifier else Modifier.guideAnchor(GuideTarget.DRAWING_TOGGLE)), iconSize = 22.dp,
            tint = if (drawings.toolbarOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) { drawings.toolbarOpen = !drawings.toolbarOpen }
    }
    drawings.notice?.let { notice ->
        Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 84.dp).clickable(role = Role.Button) { drawings.clearNotice() }.testTag("drawing-notice"),
            shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface) {
            Text(notice, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
    val pending = drawings.pendingImageId
    val currentPending by rememberUpdatedState(pending)
    val picker = rememberDrawingImagePicker { bytes -> currentPending?.let { drawings.finishImage(it, bytes) } }
    LaunchedEffect(pending) { if (pending != null) picker() }
}

