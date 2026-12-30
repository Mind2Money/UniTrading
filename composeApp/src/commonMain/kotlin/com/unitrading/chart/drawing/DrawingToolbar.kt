package com.unitrading.chart.drawing

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick as semanticClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import com.unitrading.ui.LocalTicketObstacles
import com.unitrading.ui.clearTicket
import com.unitrading.app.UiLanguage
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartToolDivider
import com.unitrading.ui.ChartToolItem
import com.unitrading.ui.ChartToolMenu
import com.unitrading.ui.reviewText
import com.unitrading.ui.DividerLine
import com.unitrading.ui.GuideTarget
import com.unitrading.ui.TradingColors
import com.unitrading.ui.guideAnchor
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal val DrawingToolbarWidth = 46.dp
private val ButtonHeight = 38.dp
private val MenuItemHeight = 36.dp
private val FlyoutOffset = DpOffset(DrawingToolbarWidth + 6.dp, -ButtonHeight)
/** Material's height of a tab that holds only text. */
private val TextTabHeight = 48.dp

/** A tablet can reclaim chart width while retaining an accessible control to reopen the tools. */
@Composable
internal fun TabletDrawingToolbar(drawings: ChartDrawings, indicatorCount: Int, onRemoveIndicators: () -> Unit, tag: String) {
    var open by remember(drawings) { mutableStateOf(true) }
    Column(Modifier.fillMaxHeight().width(if (open) DrawingToolbarWidth else 36.dp)) {
        IconButton(onClick = { open = !open }, modifier = Modifier.size(36.dp).testTag(tag)
            .then(if (open) Modifier else Modifier.guideAnchor(GuideTarget.DRAWING_TOGGLE))) {
            Icon(if (open) AppIcons.ChevronLeft else AppIcons.ChevronRight, if (open) "收起绘图工具" else "展开绘图工具")
        }
        if (open) DrawingToolbar(drawings, indicatorCount, onRemoveIndicators, Modifier.weight(1f))
    }
}

private const val EyeHoldMillis = 400L

/** A hold masks the current frame without changing any saved visibility or undo state. */
@Composable
private fun Modifier.eyeGesture(drawings: ChartDrawings, toggle: () -> Unit): Modifier {
    val click by rememberUpdatedState(toggle)
    val focused = LocalWindowInfo.current.isWindowFocused
    return semantics {
        role = Role.Button
        semanticClick { click(); true }
    }.pointerInput(drawings, drawings.symbol, focused) {
        awaitEachGesture {
            val down = awaitFirstDown()
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            down.consume()
            // A cancelled tap ends the gesture just like a release, but must not toggle visibility.
            val ended = withTimeoutOrNull(EyeHoldMillis) {
                val up = waitForUpOrCancellation()
                if (up != null) {
                    up.consume()
                    click()
                }
                true
            }
            if (ended != null) return@awaitEachGesture
            drawings.peek = true
            try {
                waitForUpOrCancellation()?.consume()
            } finally {
                drawings.peek = false
            }
        }
    }
}

/** One button of the toolbar; [menu] adds the arrow that opens its flyout. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ToolbarButton(icon: ImageVector, label: String, tag: String, active: Boolean, onClick: () -> Unit,
    eye: ChartDrawings? = null, menuTitle: String = label, menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    var open by remember { mutableStateOf(false) }
    val tooltip = rememberTooltipState()
    val hint = when {
        eye == null -> label
        language == UiLanguage.ENGLISH -> "Click to toggle drawings. Hold to hide, release to restore."
        else -> "单击切换绘图显示，长按临时隐藏，松开恢复"
    }
    // The eye owns long presses. Allow a mouse hover hint without a second long-press detector.
    if (eye != null) {
        val peeking = eye.peek
        LaunchedEffect(hovered, peeking, open) {
            if (hovered && !peeking && !open) {
                delay(500L)
                tooltip.show()
            } else tooltip.dismiss()
        }
    }
    val buttonInput = if (eye != null) Modifier.eyeGesture(eye, onClick)
        else Modifier.combinedClickable(role = Role.Button, onClick = onClick, onLongClick = menu?.let { { open = true } })
    val highlight = when {
        active || open -> colors.Selection
        hovered -> colors.Raised
        else -> Color.Transparent
    }
    val ink = when {
        active || open -> colors.Accent
        hovered -> colors.Ink
        else -> colors.Ink.copy(alpha = .83f)
    }
    Box(Modifier.fillMaxWidth().height(ButtonHeight).hoverable(hover)) {
        if (active) Box(Modifier.align(Alignment.CenterStart).width(2.dp).height(16.dp).background(colors.Accent, MaterialTheme.shapes.small))
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(hint) } }, tooltip, focusable = false,
            enableUserInput = eye == null,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 4.dp)) {
            Box(Modifier.size(32.dp).clip(MaterialTheme.shapes.small).background(highlight)
                .then(buttonInput).testTag(tag)
                .semantics { contentDescription = language.render(hint); selected = active }, contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, Modifier.size(25.dp), tint = ink)
            }
        }
        if (menu != null) {
            Box(Modifier.align(Alignment.CenterEnd).padding(end = 1.dp).size(width = 9.dp, height = 28.dp).clip(MaterialTheme.shapes.extraSmall)
                .clickable(role = Role.Button) { open = true }.testTag("$tag-menu").semantics { contentDescription = language.render("$label 选项") }, contentAlignment = Alignment.Center) {
                Icon(AppIcons.ChevronRight, contentDescription = null, Modifier.size(11.dp), tint = if (hovered || open) colors.Accent else colors.Muted.copy(alpha = .64f))
            }
            ChartToolMenu(open, { open = false }, menuTitle, icon,
                Modifier.widthIn(min = 274.dp).testTag("$tag-flyout"), offset = FlyoutOffset) {
                menu { open = false }
            }
        }
    }
}

@Composable
private fun MenuHeader(title: String) {
    Text(title, Modifier.padding(start = 16.dp, end = 12.dp, top = 5.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
}

@Composable
private fun MenuRow(icon: ImageVector?, label: String, tag: String, selected: Boolean = false, trailing: @Composable (() -> Unit)? = null,
    state: ToggleableState? = null, onClick: () -> Unit) {
    val colors = TradingColors
    ChartToolItem(
        text = { Text(label, color = if (selected && icon != null) colors.Accent else colors.Ink,
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = onClick,
        leadingIcon = icon?.let { glyph ->
            { Icon(glyph, null, Modifier.size(22.dp), tint = if (selected) colors.Accent else colors.Muted) }
        },
        trailingIcon = trailing, checked = selected.takeIf { state == null && icon != null },
        modifier = Modifier.height(MenuItemHeight).testTag(tag).then(if (state == null) Modifier else Modifier.semantics { toggleableState = state }),
    )
}

@Composable
private fun CheckRow(label: String, tag: String, checked: Boolean, partial: Boolean = false, onToggle: () -> Unit) {
    val state = when {
        partial -> ToggleableState.Indeterminate
        checked -> ToggleableState.On
        else -> ToggleableState.Off
    }
    MenuRow(null, label, tag, checked, trailing = {
        if (partial || checked) Icon(if (partial) AppIcons.Remove else AppIcons.Check,
            contentDescription = if (partial) "部分隐藏" else "已启用", Modifier.size(22.dp), tint = TradingColors.Accent)
    }, state = state, onClick = onToggle)
}

@Composable
private fun DrawingSyncButton(drawings: ChartDrawings) {
    val language = LocalLanguage.current
    var open by remember { mutableStateOf(false) }
    val mode = drawings.newDrawingSyncScope
    val syncIcon = if (mode == DrawingSyncScope.GLOBAL) AppIcons.Language else AppIcons.Link
    Box(Modifier.fillMaxWidth().height(ButtonHeight)) {
        Box(Modifier.align(Alignment.CenterStart).padding(start = 4.dp).size(32.dp).clip(MaterialTheme.shapes.small)
            .background(if (mode == DrawingSyncScope.LOCAL) Color.Transparent else TradingColors.Selection)
            .clickable(role = Role.Button) { open = true }.testTag("drawing-sync-menu")
            .semantics { contentDescription = language.render("新绘图同步范围：${mode.label}") }, contentAlignment = Alignment.Center) {
            Icon(syncIcon, null, Modifier.size(24.dp),
                tint = if (mode == DrawingSyncScope.LOCAL) TradingColors.Ink.copy(alpha = .83f) else TradingColors.Accent)
        }
        ChartToolMenu(open, { open = false }, "新绘图同步范围", syncIcon,
            Modifier.widthIn(min = 274.dp).testTag("drawing-sync-flyout"), offset = FlyoutOffset) {
            DrawingSyncScope.entries.forEach { choice ->
                MenuRow(if (choice == DrawingSyncScope.GLOBAL) AppIcons.Language else AppIcons.Link, choice.label,
                    "drawing-sync-${choice.name}", selected = mode == choice,
                    trailing = { if (mode == choice) Icon(AppIcons.Check, "当前同步范围", Modifier.size(22.dp), tint = TradingColors.Accent) }) {
                    drawings.newDrawingSyncScope = choice; open = false
                }
            }
            ChartToolDivider()
            Text("仅影响新绘图；全局同步仅在本机生效", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
        }
    }
}

@Composable
private fun ToolRow(drawings: ChartDrawings, tool: DrawingTool, close: () -> Unit) {
    val language = LocalLanguage.current
    val favorite = drawings.isFavorite(tool)
    MenuRow(DrawingIcons.of(tool), tool.label, "drawing-tool-${tool.name}", drawings.tool == tool, trailing = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            tool.shortcut?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted) }
            Box(Modifier.size(28.dp).clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { drawings.toggleFavorite(tool) }.testTag("drawing-favorite-${tool.name}")
                .semantics { contentDescription = language.render(if (favorite) "取消收藏 ${tool.label}" else "收藏 ${tool.label}") }, contentAlignment = Alignment.Center) {
                Icon(if (favorite) AppIcons.Star else AppIcons.StarBorder, contentDescription = null, Modifier.size(16.dp), tint = if (favorite) TradingColors.Accent else TradingColors.Muted.copy(alpha = .6f))
            }
        }
    }) { drawings.chooseTool(tool); close() }
}

@Composable
private fun cursorIcon(cursor: ChartCursor): ImageVector = when (cursor) {
    ChartCursor.CROSS -> DrawingIcons.Cross
    ChartCursor.DOT -> DrawingIcons.Dot
    ChartCursor.ARROW -> DrawingIcons.ArrowCursor
    ChartCursor.DEMONSTRATION -> DrawingIcons.Demonstration
    ChartCursor.ERASER -> DrawingIcons.Eraser
}

private val EMOJI = ("😀😁😂🤣😃😄😅😆😉😊😋😎😍😘🥰🙂🤗🤩🤔🤨😐😑😶🙄😏😣😥😮🤐😯😪😫🥱😴😌😛😜😝🤤😒😓😔😕🙃🤑😲🙁😖😞😟😤😢😭😦😧😨😩🤯😬😰😱🥵🥶😳🤪😵😡😠🤬😷🤒🤕🤢🤮🤧😇🥳🥺🤠🤡🤥🤫🤭🧐🤓😈👿👹👺💀👻👽🤖" +
    "👍👎👌✌🤞🤟🤘👈👉👆👇✋👏🙌🙏💪🔥💯💥💫⭐🌟✨⚡💧🌈🌙❄🚀🌕🌑💰💵💎📈📉📊🏆🎯🔔⚠❗❓✅❌⛔🔴🟢🟡🔵⚪⚫").codePointsAsStrings()
private val STICKERS = "🚀🌕💎🙌🐂🐻🐳🦈🐋💰🏦📈📉🔥🎯🏆💣🧨🎉🎊👑⚔🛡🪙🍀🌋🌊🤑🧠🦍".codePointsAsStrings()
private val SYMBOLS = "★☆♥♦♣♠●○■□▲△▼▽◆◇✓✗✚✖➜➤⇧⇩⇦⇨↑↓←→↗↘↙↖∞≈≠±%$€¥£".codePointsAsStrings()

/** Splits a string into whole code points, so surrogate pairs and their following variation selectors stay together. */
private fun String.codePointsAsStrings(): List<String> = buildList {
    var i = 0
    while (i < this@codePointsAsStrings.length) {
        val end = if (this@codePointsAsStrings[i].isHighSurrogate() && i + 1 < this@codePointsAsStrings.length) i + 2 else i + 1
        add(this@codePointsAsStrings.substring(i, end))
        i = end
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconPicker(drawings: ChartDrawings, close: () -> Unit) {
    var tab by remember { mutableStateOf(0) }
    val labels = listOf("表情", "贴纸", "符号")
    Column(Modifier.width(320.dp).padding(horizontal = 8.dp)) {
        // A dropdown menu sizes itself by asking its content for intrinsic sizes at an unbounded width, which a tab row
        // cannot answer; the fixed height answers for it.
        PrimaryTabRow(tab, Modifier.height(TextTabHeight), containerColor = Color.Transparent) {
            labels.forEachIndexed { index, label -> Tab(tab == index, { tab = index }, text = { Text(label) }, modifier = Modifier.testTag("icon-tab-$index")) }
        }
        val glyphs = when (tab) { 0 -> EMOJI; 1 -> STICKERS; else -> SYMBOLS }
        FlowRow(Modifier.padding(top = 8.dp).heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
            glyphs.forEachIndexed { index, glyph ->
                Box(Modifier.size(36.dp).clip(MaterialTheme.shapes.extraSmall).clickable(role = Role.Button) { drawings.chooseTool(DrawingTool.ICON, glyph); close() }
                    .testTag("icon-$tab-$index"), contentAlignment = Alignment.Center) {
                    Text(glyph, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

/**
 * The drawing tools down the left of the chart, in TradingView's order: cursor, the tool flyouts, icons, measure and zoom,
 * then magnet, keep drawing, lock, hide and remove. [onRemoveIndicators] clears the chart's indicators.
 */
@Composable
internal fun DrawingToolbar(drawings: ChartDrawings, indicatorCount: Int, onRemoveIndicators: () -> Unit, modifier: Modifier = Modifier,
    historyVisible: Boolean? = null, onHistoryChange: (Boolean) -> Unit = {}) {
    val colors = TradingColors
    Column(modifier.width(DrawingToolbarWidth).fillMaxHeight().guideAnchor(GuideTarget.DRAWINGS)
        .background(colors.Surface).verticalScroll(rememberScrollState()).testTag("drawing-toolbar").padding(vertical = 4.dp)) {
        ToolbarButton(cursorIcon(drawings.cursor), drawings.cursor.label, "drawing-cursor", drawings.tool == null && !drawings.zooming, { drawings.cancelTool(); if (drawings.zooming) drawings.toggleZoom() },
            menuTitle = reviewText("光标", "Cursor")) { close ->
            ChartCursor.entries.forEach { cursor ->
                MenuRow(cursorIcon(cursor), cursor.label, "drawing-cursor-${cursor.name}", drawings.cursor == cursor) { drawings.chooseCursor(cursor); close() }
            }
            ChartToolDivider()
            CheckRow("长按时显示数值工具提示", "drawing-values-tooltip", drawings.valuesTooltip) { drawings.valuesTooltip = !drawings.valuesTooltip }
        }
        ToolbarButton(DrawingIcons.MultiSelect, "多选绘图", "drawing-multi", drawings.multiMode, drawings::toggleMultiMode)
        ToolGroup.entries.forEach { group ->
            val recent = drawings.recentTool(group)
            ToolbarButton(DrawingIcons.of(recent), recent.label, "drawing-group-${group.name}", drawings.tool?.let { it in group.tools } == true, { drawings.chooseTool(recent) },
                menuTitle = group.label) { close ->
                group.sections.forEachIndexed { index, section ->
                    if (index > 0) ChartToolDivider()
                    MenuHeader(section.title)
                    section.tools.forEach { tool -> ToolRow(drawings, tool, close) }
                }
            }
        }
        ToolbarButton(DrawingIcons.Smile, "图标", "drawing-group-ICON", drawings.tool == DrawingTool.ICON, { drawings.chooseTool(DrawingTool.ICON) }) { close -> IconPicker(drawings, close) }
        DividerLine(Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        ToolbarButton(DrawingIcons.Measure, "测量", "drawing-measure", drawings.tool == DrawingTool.MEASURE, { drawings.chooseMeasure() })
        ToolbarButton(DrawingIcons.Zoom, "放大", "drawing-zoom", drawings.zooming, { drawings.toggleZoom() })
        DividerLine(Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        val magnetOn = drawings.magnet != MagnetMode.OFF
        ToolbarButton(DrawingIcons.Magnet, "磁铁模式会将放置在价格K线附近的绘图吸附到最近的OHLC值。", "drawing-magnet", magnetOn, { drawings.magnet = if (magnetOn) MagnetMode.OFF else MagnetMode.WEAK },
            menuTitle = reviewText("磁铁模式", "Magnet mode")) { close ->
            listOf(MagnetMode.WEAK, MagnetMode.STRONG).forEach { mode ->
                CheckRow(mode.label, "drawing-magnet-${mode.name}", drawings.magnet == mode) { drawings.magnet = if (drawings.magnet == mode) MagnetMode.OFF else mode; close() }
            }
            ChartToolDivider()
            CheckRow("吸附到指标", "drawing-magnet-indicators", drawings.magnetIndicators) { drawings.magnetIndicators = !drawings.magnetIndicators }
        }
        ToolbarButton(DrawingIcons.KeepDrawing, "继续绘图", "drawing-keep", drawings.keepDrawing, { drawings.keepDrawing = !drawings.keepDrawing })
        val lockAll = drawings.lockDrawings && drawings.lockIndicators
        ToolbarButton(if (lockAll) DrawingIcons.Locked else DrawingIcons.Unlocked, "锁定绘图和指标", "drawing-lock", lockAll, { val next = !lockAll; drawings.lockDrawings = next; drawings.lockIndicators = next }) { close ->
            CheckRow("锁定绘图", "drawing-lock-drawings", drawings.lockDrawings) { drawings.lockDrawings = !drawings.lockDrawings; close() }
            CheckRow("锁定指标", "drawing-lock-indicators", drawings.lockIndicators) { drawings.lockIndicators = !drawings.lockIndicators; close() }
            CheckRow("锁定所有", "drawing-lock-all", lockAll) { val next = !lockAll; drawings.lockDrawings = next; drawings.lockIndicators = next; close() }
        }
        val layers = drawings.menuLayers(historyVisible)
        val allHidden = layers.size == OverlayLayer.entries.size
        val anyHidden = drawings.peek || layers.isNotEmpty()
        ToolbarButton(if (anyHidden) DrawingIcons.EyeOff else DrawingIcons.Eye, "图表可见性", "drawing-hide", anyHidden,
            { drawings.hideDrawings = !drawings.hideDrawings }, eye = drawings) { close ->
            OverlayLayer.entries.forEach { layer ->
                val hidden = layer in layers
                CheckRow(layer.label, "drawing-hide-${layer.tag}", hidden) {
                    if (layer == OverlayLayer.HISTORY && historyVisible != null) drawings.toggleHistory(historyVisible, onHistoryChange)
                    else drawings.setHidden(layer, !hidden)
                    close()
                }
            }
            if (drawings.hiddenCount > 0) {
                MenuRow(null, reviewText("显示 ${drawings.hiddenCount} 个已隐藏的绘图", "Show ${drawings.hiddenCount} hidden drawings"),
                    "drawing-show-hidden") { drawings.showHidden(); close() }
            }
            ChartToolDivider()
            if (drawings.favorites.isNotEmpty()) {
                MenuRow(null, reviewText("重置收藏绘图栏位置", "Reset favorite toolbar position"),
                    "drawing-favorites-reset") { drawings.resetFavoritePosition(); close() }
            }
            CheckRow("隐藏所有", "drawing-hide-all", allHidden, partial = layers.isNotEmpty() && !allHidden) {
                drawings.toggleHideAll(historyVisible, onHistoryChange)
                close()
            }
        }
        if (drawings.supportsDrawingSync) DrawingSyncButton(drawings)
        DividerLine(Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        val count = drawings.drawingCount()
        ToolbarButton(DrawingIcons.Remove, "移除对象", "drawing-remove", false, { drawings.removeAllDrawings() }) { close ->
            MenuRow(null, "移除 $count 个绘图", "drawing-remove-drawings") { drawings.removeAllDrawings(); close() }
            MenuRow(null, "移除 $indicatorCount 个指标", "drawing-remove-indicators") { onRemoveIndicators(); close() }
            MenuRow(null, "移除 $count 个绘图和 $indicatorCount 个指标", "drawing-remove-all") { drawings.removeAllDrawings(); onRemoveIndicators(); close() }
            ChartToolDivider()
            CheckRow("始终删除锁定的绘图", "drawing-remove-locked", drawings.removeLockedToo) { drawings.removeLockedToo = !drawings.removeLockedToo }
        }
        DividerLine(Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        ToolbarButton(DrawingIcons.Undo, "撤销", "drawing-undo", false, { drawings.requestUndo() })
        ToolbarButton(DrawingIcons.Redo, "重做", "drawing-redo", false, { drawings.requestRedo() })
    }
}

/** The starred tools in a small bar that can be dragged out of the way. */
@Composable
internal fun FavoriteDrawingsBar(drawings: ChartDrawings, modifier: Modifier = Modifier, onDrag: ((Offset) -> Unit)? = null, onDragEnd: (() -> Unit)? = null) {
    val language = LocalLanguage.current
    if (drawings.favorites.isEmpty() || !drawings.favoritesBarVisible) return
    val density = LocalDensity.current.density
    val savedOffset = drawings.favoriteChartOffset
    var offset by remember(savedOffset, density) { mutableStateOf(savedOffset?.let { IntOffset((it.x * density).roundToInt(), (it.y * density).roundToInt()) } ?: IntOffset.Zero) }
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)
    val currentDrawings by rememberUpdatedState(drawings)
    val currentDensity by rememberUpdatedState(density)
    Surface(modifier.offset { if (currentOnDrag != null) IntOffset.Zero else offset }.guideAnchor(GuideTarget.FAVORITES)
        .testTag("drawing-favorites"), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
        Row(Modifier.pointerInput(Unit) {
                fun savePosition() {
                    if (currentOnDrag != null) currentOnDragEnd?.invoke()
                    else currentDrawings.setFavoriteChartOffset(offset.x / currentDensity, offset.y / currentDensity)
                }
                detectDragGestures(onDragEnd = { savePosition() }, onDragCancel = { savePosition() }) { change, amount ->
                    change.consume()
                    if (currentOnDrag != null) currentOnDrag?.invoke(amount)
                    else offset = IntOffset(offset.x + amount.x.roundToInt(), offset.y + amount.y.roundToInt())
                }
        }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 28.dp, height = 36.dp).testTag("drawing-favorites-drag"),
                contentAlignment = Alignment.Center) {
                Icon(AppIcons.DragIndicator, contentDescription = "拖动收藏栏", Modifier.size(18.dp), tint = TradingColors.Muted)
            }
            drawings.favorites.forEach { tool ->
                Box(Modifier.size(36.dp).clip(MaterialTheme.shapes.small).background(if (drawings.tool == tool) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable(role = Role.Button) { drawings.chooseTool(tool) }.testTag("favorite-${tool.name}").semantics { contentDescription = language.render(tool.label) }, contentAlignment = Alignment.Center) {
                    Icon(DrawingIcons.of(tool), contentDescription = null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** A single bar over the complete chart workspace, not clipped to an individual chart. */
@Composable
internal fun WorkspaceFavoriteDrawingsBar(drawings: ChartDrawings) {
    if (drawings.favorites.isEmpty() || !drawings.favoritesBarVisible) return
    val tickets = LocalTicketObstacles.current
    var root by remember { mutableStateOf<Any?>(null) }
    var anchor by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().zIndex(2f).then(if (tickets == null) Modifier else Modifier.onGloballyPositioned {
        root = it.findRootCoordinates()
        anchor = it.positionInRoot()
    })) {
        val density = LocalDensity.current
        var size by remember { mutableStateOf(IntSize.Zero) }
        val saved = drawings.favoriteWorkspacePosition
        var position by remember(saved, density) { mutableStateOf(saved?.let { Offset(it.x * density.density, it.y * density.density) }) }
        val maxX = (constraints.maxWidth - size.width).coerceAtLeast(0).toFloat()
        val maxY = (constraints.maxHeight - size.height).coerceAtLeast(0).toFloat()
        val startX = if (tickets != null) maxX / 2f else (maxX - with(density) { 92.dp.toPx() }).coerceAtLeast(0f)
        val startY = (maxY - with(density) { 38.dp.toPx() }).coerceAtLeast(0f)
        val current = position ?: Offset(startX, startY)
        val obstacleRects = tickets?.values?.filter { it.root === root }?.map { it.rect.translate(-anchor) }.orEmpty()
        var dragging by remember { mutableStateOf(false) }
        val bounded = Offset(current.x.coerceIn(0f, maxX), current.y.coerceIn(0f, maxY))
        val visible = if (dragging) bounded else clearTicket(bounded,
            size.width.toFloat(), size.height.toFloat(), maxX, maxY, obstacleRects, with(density) { 8.dp.toPx() })
        FavoriteDrawingsBar(drawings,
            Modifier.offset { IntOffset(visible.x.roundToInt(), visible.y.roundToInt()) }.onSizeChanged { size = it },
            onDrag = { delta ->
                val before = if (dragging) position ?: visible else visible
                dragging = true
                val moved = Offset((before.x + delta.x).coerceIn(0f, maxX), (before.y + delta.y).coerceIn(0f, maxY))
                position = moved
            },
            onDragEnd = { dragging = false; position?.let { drawings.setFavoriteWorkspacePosition(it.x / density.density, it.y / density.density) } })
    }
}
