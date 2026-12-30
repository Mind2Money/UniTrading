package com.unitrading.chart.drawing

import com.unitrading.ui.WorkspaceDropdown
import com.unitrading.ui.WorkspaceMenuItem
import com.unitrading.ui.PercentSlider
import com.unitrading.app.canAlert
import com.unitrading.broker.Instrument
import com.unitrading.chart.ChartPopup
import com.unitrading.chart.ChartPopupHeader
import com.unitrading.chart.ChartPopupDivider
import com.unitrading.chart.ChartPopupItem
import com.unitrading.chart.IndicatorVisibility

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.WorkspaceIcons
import com.unitrading.ui.ColorPicker
import com.unitrading.ui.DividerLine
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
        WorkspaceDropdown(open, { open = false }) {
            SwatchPalette(hex?.take(7), tag, { onColor(it + hex.orEmpty().drop(7)); open = false }, { custom = true })
            if (onOpacity != null && opacity != null) {
                Box(Modifier.width(244.dp).padding(horizontal = 10.dp)) {
                    PercentSlider(language.render("不透明度"), opacity * 100f, "$tag-opacity",
                        { onOpacity(it / 100f) }, onFinished = onOpacityDone, compact = true)
                }
            }
            if (opacity == null && color != null) Box(Modifier.width(244.dp).padding(horizontal = 10.dp)) {
                com.unitrading.ui.TransparencySlider(color.alpha, tag) { onColor(colorHex(color.copy(alpha = it))) }
            }
            if (onClear != null) TextButton({ onClear(); open = false }, Modifier.testTag("$tag-none").padding(horizontal = 8.dp)) { Text("不填充") }
        }
        if (custom) ColorPicker(label, color ?: TradingColors.Accent, { custom = false }, showAlpha = opacity == null) { value -> onColor(colorHex(value)); custom = false; open = false }
    }
}

@Composable
private fun MenuButton(label: String, tag: String, content: @Composable (close: () -> Unit) -> Unit, button: @Composable () -> Unit) {
    val language = LocalLanguage.current
    var open by remember { mutableStateOf(false) }
    Box {
        Box(Modifier.heightIn(min = 32.dp).widthIn(min = 32.dp).clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { open = true }.testTag(tag).semantics { contentDescription = language.render(label) }, contentAlignment = Alignment.Center) { button() }
        WorkspaceDropdown(open, { open = false }) { content { open = false } }
    }
}

/** Quick edits of the selected drawing; it can be dragged away from what it covers. */
@Composable
internal fun DrawingFloatingBar(drawings: ChartDrawings, modifier: Modifier = Modifier, onAlert: ((Drawing) -> Unit)? = null,
    compact: Boolean = false) {
    val d = drawings.selected ?: return
    val density = LocalDensity.current.density
    val saved = drawings.editingBarPosition
    val position = remember(drawings, saved, density, compact) {
        DrawingBarPlacement(saved?.let { Offset(it.x * density, it.y * density) }, (if (compact) 96f else 38f) * density)
    }
    /** The drawing as it was before an opacity drag, so the whole drag is one undo step. */
    var opacityStart by remember(d.id) { mutableStateOf<Drawing?>(null) }
    val batch = drawings.selection.size > 1
    val locked = d.locked || drawings.lockDrawings
    val button = Modifier.size(32.dp)
    fun style(change: DrawingStyle.() -> DrawingStyle) = drawings.update(d.copy(style = d.style.change()))
    val placement = modifier.layout { measurable, constraints ->
        val bar = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val chartSize = IntSize(constraints.maxWidth, constraints.maxHeight)
        layout(chartSize.width, chartSize.height) {
            bar.place(position.place(chartSize, IntSize(bar.width, bar.height)))
        }
    }
    val colors = MaterialTheme.colorScheme
    Surface(placement.testTag("drawing-bar"), shape = MaterialTheme.shapes.medium, color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant), shadowElevation = 5.dp) {
        Column(Modifier.widthIn(max = 460.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(width = 20.dp, height = 32.dp).testTag("drawing-bar-grip").pointerInput(position) {
                    fun savePosition() {
                        position.dragged?.let { drawings.setEditingBarPosition(it.x / density, it.y / density) }
                    }
                    detectDragGestures(onDragEnd = { savePosition() }, onDragCancel = { savePosition() }) { change, amount ->
                        change.consume()
                        position.moveBy(amount)
                    }
                }, contentAlignment = Alignment.Center) { Icon(AppIcons.DragIndicator, contentDescription = "拖动工具条", Modifier.size(17.dp), tint = TradingColors.Muted) }
                if (batch) {
                    BatchActions(drawings, d)
                } else if (!locked) {
                    if (!d.tool.isTextBlock || d.style.textBorder) {
                        ColorButton("线条颜色", d.style.color, "drawing-bar-color") { hex -> style { copy(color = hex) } }
                    }
                    if (d.tool.hasFill) ColorButton("填充颜色", d.style.fill, "drawing-bar-fill", d.style.fillAlpha, { value -> if (opacityStart == null) opacityStart = d; drawings.preview(d.copy(style = d.style.copy(fillAlpha = value))) }, {
                        // A keyboard edit can finish before the preview has recomposed.
                        opacityStart?.let { start ->
                            drawings.selected?.takeIf { it.id == start.id }?.let { final ->
                                drawings.preview(start)
                                drawings.update(final)
                            }
                        }
                        opacityStart = null
                    }, { style { copy(fill = null) } }) { hex -> style { copy(fill = hex) } }
                    if (d.tool.hasText || d.tool == DrawingTool.TABLE) ColorButton("文字颜色", d.style.textColor ?: d.style.color, "drawing-bar-text") { hex -> style { copy(textColor = hex) } }
                    if (!d.tool.isTextBlock || d.style.textBorder) {
                        MenuButton("线宽", "drawing-bar-width", { close ->
                            listOf(1f, 2f, 3f, 4f).forEach { width ->
                                WorkspaceMenuItem(text = { Text("${width.roundToInt()} px") }, onClick = { style { copy(width = width) }; close() }, checked = d.style.width == width, modifier = Modifier.testTag("drawing-width-${width.roundToInt()}"))
                            }
                        }) { Text("${d.style.width.roundToInt()}px", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 4.dp)) }
                        MenuButton("线型", "drawing-bar-dash", { close ->
                            DrawingDash.entries.forEach { dash ->
                                WorkspaceMenuItem(text = { Text(dash.label) }, onClick = { style { copy(dash = dash) }; close() }, checked = d.style.dash == dash, modifier = Modifier.testTag("drawing-dash-${dash.name}"))
                            }
                        }) { Text(d.style.dash.label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 4.dp)) }
                    }
                    if (d.tool.hasText) ActionIcon(AppIcons.Edit, "编辑文字", "drawing-bar-edit", button, iconSize = 18.dp) { drawings.openText(d.id) }
                }
                if (!locked || batch) VerticalDivider(Modifier.height(20.dp).padding(horizontal = 4.dp), color = colors.outlineVariant)
                if (!batch) ActionIcon(AppIcons.Settings, "设置", "drawing-bar-settings", button, iconSize = 18.dp) { drawings.openSettings(d.id) }
                ActionIcon(if (d.locked) DrawingIcons.Locked else DrawingIcons.Unlocked, if (d.locked) "解锁" else "锁定", "drawing-bar-lock", button, iconSize = 18.dp, enabled = !drawings.lockDrawings) { drawings.toggleLock(d.id) }
                ActionIcon(WorkspaceIcons.copy, "克隆", "drawing-bar-clone", button, iconSize = 18.dp) { drawings.duplicateSelection() }
                val removable = !drawings.lockDrawings && (!d.locked || drawings.removeLockedToo)
                ActionIcon(AppIcons.Delete, "移除", "drawing-bar-remove", button, iconSize = 18.dp, enabled = removable,
                    tint = if (removable) colors.error else Color.Unspecified) { drawings.remove(d.id) }
                if (batch) {
                    VerticalDivider(Modifier.height(20.dp).padding(horizontal = 4.dp), color = colors.outlineVariant)
                    ActionIcon(AppIcons.Close, "取消选择", "drawing-deselect", button, iconSize = 17.dp) {
                        drawings.select(null)
                        drawings.multiMode = false
                    }
                }
                if (drawings.overlapIds.size > 1 && d.id in drawings.overlapIds)
                    ToolChip("切换 ${drawings.overlapIds.indexOf(d.id) + 1}/${drawings.overlapIds.size}", "drawing-cycle") { drawings.cycleSelection() }
            }
            if (!batch && d.tool == DrawingTool.RECTANGLE) RectangleActions(drawings, d, locked, onAlert)
            if (!batch && !locked && d.tool.hasText && drawings.settingsId == null) {
                CaptionTools(drawings.templates.captions, d, "bar-captions", drawings::update)
            }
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
    var page by remember(d.id) { mutableIntStateOf(0) }
    Box(Modifier.offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }) {
        ChartPopup(true, "drawing-context-menu", page, drawings::closeMenu) {
            @Composable fun item(label: String, key: String, icon: ImageVector, checked: Boolean? = null,
                submenu: Boolean = false, enabled: Boolean = true, destructive: Boolean = false, click: () -> Unit) =
                ChartPopupItem(label, "drawing-menu-" + key, icon, checked, submenu, enabled, destructive, onClick = click)
            if (page == 1) {
                ChartPopupHeader("视觉顺序", WorkspaceIcons.zOrder) { page = 0 }
                item("置于顶层", "front", DrawingIcons.LayerFront) { drawings.moveOrder(d.id, Int.MAX_VALUE) }
                item("上移一层", "forward", DrawingIcons.LayerForward) { drawings.moveOrder(d.id, 1) }
                item("下移一层", "backward", DrawingIcons.LayerBackward) { drawings.moveOrder(d.id, -1) }
                item("置于底层", "back", DrawingIcons.LayerBack) { drawings.moveOrder(d.id, Int.MIN_VALUE) }
                return@ChartPopup
            }
            if (page == 2) {
                ChartPopupHeader("时间周期可见性", AppIcons.Calendar) { page = 0 }
                val custom = d.hiddenIntervals.isNotEmpty() || d.visibility != IndicatorVisibility()
                val range = layer.ctx?.coords?.isRange == true
                item("可见范围", "custom-visibility", AppIcons.Tune, submenu = true) { drawings.openSettings(d.id, visibility = true) }
                ChartPopupDivider()
                listOf(DrawingTimeVisibility.CURRENT_AND_ABOVE to "当前及以上时间周期", DrawingTimeVisibility.CURRENT_AND_BELOW to "当前及以下时间周期",
                    DrawingTimeVisibility.CURRENT to "仅当前时间周期", DrawingTimeVisibility.ALL to "所有时间周期").forEach { (mode, label) ->
                    val icon = when (mode) {
                        DrawingTimeVisibility.CURRENT_AND_ABOVE -> DrawingIcons.TimeAbove
                        DrawingTimeVisibility.CURRENT_AND_BELOW -> DrawingIcons.TimeBelow
                        DrawingTimeVisibility.CURRENT -> DrawingIcons.TimeCurrent
                        DrawingTimeVisibility.ALL -> DrawingIcons.TimeAll
                    }
                    item(label, "visibility-" + mode.name, icon, !custom && d.timeVisibility == mode, enabled = !range || mode == DrawingTimeVisibility.ALL) {
                        drawings.update(d.withVisibility(IndicatorVisibility()).copy(timeVisibility = mode,
                            visibilityReferenceSeconds = timeframe.seconds.takeUnless { mode == DrawingTimeVisibility.ALL }))
                        drawings.closeMenu()
                    }
                }
                return@ChartPopup
            }
            ChartPopupHeader(d.tool.label, DrawingIcons.of(d.tool))
            item("设置…", "settings", AppIcons.Settings) { drawings.openSettings(d.id) }
            if (drawings.overlapIds.size > 1) item("切换重叠图形", "cycle", WorkspaceIcons.cycle) { drawings.cycleSelection() }
            if (d.tool.hasText && !d.locked && !drawings.lockDrawings) item("编辑文字…", "text", AppIcons.Edit) { drawings.openText(d.id) }
            item("视觉顺序", "order", WorkspaceIcons.zOrder, submenu = true) { page = 1 }
            ChartPopupItem("时间周期可见性", "drawing-menu-visibility", AppIcons.Calendar, shortcuts = { page = 2 }) {
                drawings.openSettings(d.id, visibility = true)
            }
            item("对象树", "objects", WorkspaceIcons.objects, enabled = onObjects != null) { drawings.closeMenu(); onObjects?.invoke() }
            ChartPopupDivider()
            if (onAlert != null && d.canAlert()) item("创建绘图警报", "alert", AppIcons.Notifications) {
                drawings.closeMenu()
                onAlert(d)
            }
            if (onPositionOrder != null && d.tool.isPosition) {
                item("创建挂单…", "create-order", AppIcons.OrderEntry) { drawings.closeMenu(); onPositionOrder(d) }
            }
            item("复制", "copy", WorkspaceIcons.copy) { drawings.copySelected(); drawings.closeMenu() }
            if (drawings.supportsDrawingSync) {
                ChartPopupDivider()
                DrawingSyncScope.entries.forEach { choice ->
                    val (label, icon) = when (choice) {
                        DrawingSyncScope.LOCAL -> "没有同步" to AppIcons.Close
                        DrawingSyncScope.LAYOUT -> "同步到当前布局图表" to AppIcons.Link
                        DrawingSyncScope.GLOBAL -> "本机全局同步" to AppIcons.Language
                    }
                    item(label, "sync-" + choice.name, icon, d.syncScope == choice) {
                        scope.launch { drawings.changeSyncScope(d.id, choice); drawings.closeMenu() }
                    }
                }
            }
            ChartPopupDivider()
            item(if (d.locked) "解锁" else "锁定", "lock", if (d.locked) DrawingIcons.Locked else DrawingIcons.Unlocked, enabled = !drawings.lockDrawings) { drawings.toggleLock(d.id) }
            item("隐藏", "hide", AppIcons.VisibilityOff) { drawings.hide(d.id) }
            item("移除", "remove", AppIcons.Delete, enabled = !drawings.lockDrawings && (!d.locked || drawings.removeLockedToo), destructive = true) { drawings.remove(d.id) }
        }
    }
}

/** Everything of the drawing layer that sits over the plot: quick bar, menus, dialogs and the value tooltip. */
@Composable
internal fun BoxScope.DrawingChartOverlays(layer: DrawingLayer, instrument: Instrument, compact: Boolean, showFavorites: Boolean = true,
    onObjects: (() -> Unit)? = null, onPositionOrder: ((Drawing) -> Unit)? = null,
    showToolbarToggle: Boolean = compact, phone: Boolean = false, onAlert: ((Drawing) -> Unit)? = null) {
    val drawings = layer.controller
    com.unitrading.ui.DesktopContextScale {
        androidx.compose.runtime.CompositionLocalProvider(com.unitrading.ui.LocalPhonePanel provides phone) {
            DrawingContextMenu(layer, onAlert, onObjects, onPositionOrder)
        }
    }
    DrawingValuesTooltip(layer)
    if (drawings.inlineText == null && !drawings.peek && !drawings.hideDrawings) {
        DrawingFloatingBar(drawings, onAlert = onAlert, compact = compact)
    }
    if (drawings.pasting.isNotEmpty()) LaunchedEffect(layer) { runCatching { layer.focus.requestFocus() } }
    DrawingModeBanner(drawings)
    if (showFavorites) WorkspaceFavoriteDrawingsBar(drawings)
    // The layer survives symbol changes. Its mutable drawing context is not observable Compose state.
    key(drawings, instrument.symbol, instrument.priceDecimals, instrument.tickSize) {
        DrawingSettingsDialog(drawings, instrument)
    }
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

