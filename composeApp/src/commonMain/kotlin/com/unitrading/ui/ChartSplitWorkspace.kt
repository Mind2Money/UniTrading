package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import com.unitrading.chart.TabletMenuSurface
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.ChartSyncSettings
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.drawing.WorkspaceFavoriteDrawingsBar

/** One draggable divider, shared by mouse and touch. Each side keeps at least 20% of the available space. */
@Composable
private fun ChartSplitPane(
    horizontal: Boolean, id: String, initialFraction: Float, ratios: MutableMap<String, Float>, modifier: Modifier,
    first: @Composable () -> Unit, second: @Composable () -> Unit, phone: Boolean, remaining: Int, focusedChild: Char?,
) {
    val language = LocalLanguage.current
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val length = if (horizontal) maxWidth else maxHeight
        val dividerWidth = (length / 12).coerceIn(1.dp, if (phone) 12.dp else 8.dp)
        val usable = with(density) { (length - dividerWidth).toPx() }.coerceAtLeast(1f)
        // Each phone split has one chart on the leading side and one or two on the trailing side.
        val minFraction = if (phone) with(density) {
            (if (horizontal) 150.dp else 108.dp).toPx() / usable
        }.coerceIn(.2f, initialFraction) else .2f
        val maxFraction = if (phone) maxOf(initialFraction, 1f - minFraction * remaining) else .8f
        val ratio = (ratios[id] ?: initialFraction).coerceIn(minFraction, maxFraction)
        val divider = Modifier.testTag("chart-divider-$id")
            .background(MaterialTheme.colorScheme.surface)
            .draggable(rememberDraggableState { delta ->
                val current = (ratios[id] ?: initialFraction).coerceIn(minFraction, maxFraction)
                ratios[id] = (current + delta / usable).coerceIn(minFraction, maxFraction)
            }, if (horizontal) Orientation.Horizontal else Orientation.Vertical)
            .semantics { contentDescription = language.render("拖动调整图表大小") }
        // Keep both subtrees composed and measured when one is enlarged. In particular, hiding
        // a chart must not tear down its tape, indicator workers or viewport and recreate them.
        Layout(content = {
            Box(Modifier.fillMaxSize()) { first() }
            Box(divider, contentAlignment = Alignment.Center) {
                Box((if (horizontal) Modifier.width(1.dp).fillMaxHeight() else Modifier.height(1.dp).fillMaxWidth())
                    .background(MaterialTheme.colorScheme.outlineVariant))
                if (phone) Box((if (horizontal) Modifier.size(3.dp, 26.dp) else Modifier.size(26.dp, 3.dp))
                    .background(MaterialTheme.colorScheme.outline, RoundedCornerShape(2.dp)))
            }
            Box(Modifier.fillMaxSize()) { second() }
        }, modifier = Modifier.fillMaxSize()) { children, limits ->
            val width = limits.maxWidth
            val height = limits.maxHeight
            val total = if (horizontal) width else height
            val gap = dividerWidth.roundToPx().coerceAtMost(total)
            val before = ((total - gap) * ratio).roundToInt()
            fun part(length: Int) = if (horizontal) Constraints.fixed(length, height) else Constraints.fixed(width, length)
            val a = children[0].measure(part(if (focusedChild == '0') total else before))
            val handle = children[1].measure(part(gap))
            val b = children[2].measure(part(if (focusedChild == '1') total else total - gap - before))
            layout(width, height) {
                if (focusedChild != '1') a.placeRelative(0, 0)
                if (focusedChild == null) {
                    handle.placeRelative(if (horizontal) before else 0, if (horizontal) 0 else before)
                    b.placeRelative(if (horizontal) before + gap else 0, if (horizontal) 0 else before + gap)
                } else if (focusedChild == '1') b.placeRelative(0, 0)
            }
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
    synchronization: ChartSyncSettings,
    onSynchronization: (ChartSyncSettings) -> Unit,
    onLayout: (ChartSplitLayout) -> Unit,
) {
    val language = LocalLanguage.current
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        DesktopHint(reviewText("分屏与多图同步 · Alt + 单击图格放大或还原",
            "Split charts and sync · Alt-click a pane to enlarge or restore it")) {
            AdaptiveChartChip(reviewText("分屏", "Split"), onClick = { expanded = true }, modifier = Modifier.testTag("chart-layout-menu"),
                label = { Text(if (desktopReview) reviewText("分屏", "Split") else "布局", maxLines = 1) },
                leadingIcon = { LayoutIcon(layout, colors.onSurfaceVariant, Modifier.size(16.dp)) },
                colors = AssistChipDefaults.assistChipColors(containerColor = toolbarSurface(colors.surfaceContainerHigh.copy(alpha = .94f)),
                    labelColor = colors.onSurface, leadingIconContentColor = colors.onSurfaceVariant),
                border = BorderStroke(1.dp, colors.outlineVariant))
        }
        val tablet = LocalTabletWorkspace.current
        if (!expanded) return@Box
        val choices: @Composable ColumnScope.() -> Unit = {
            Column(Modifier.padding(horizontal = 10.dp)) {
                ChartSplitLayout.byCount.forEach { (count, options) ->
                    if (count > 1) HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("$count", Modifier.width(23.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            options.forEach { option ->
                                val current = option == layout
                                Box(Modifier.size(if (tablet) 46.dp else 34.dp).clip(RoundedCornerShape(7.dp))
                                    .background(if (current) TradingColors.Selection else Color.Transparent)
                                    .clickable(role = Role.Button) { expanded = false; onLayout(option) }
                                    .testTag("chart-layout-${option.name}")
                                    .semantics { contentDescription = language.render(option.label); selected = current }, contentAlignment = Alignment.Center) {
                                    LayoutIcon(option, if (current) TradingColors.Accent else TradingColors.Muted)
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("同步到当前布局", Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 4.dp),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    val help = LocalWorkspaceHelp.current
                    if (help != null) ActionIcon(WorkspaceIcons.help, "双图与多窗口帮助", "help-layout",
                        Modifier.size(30.dp), iconSize = 17.dp) {
                        expanded = false
                        help.read("04-01", linked = true)
                    }
                }
                ChartSyncOptions(synchronization, onSynchronization)
            }
        }
        val close = { expanded = false }
        val tag = Modifier.testTag("chart-layout-choices")
        if (tablet) {
            TabletMenuSurface(tag, close, rememberScrollState(), compact = true, layoutPicker = true) {
                Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    ChartPanelIcon(AppIcons.ViewQuilt)
                    Text("布局", style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink)
                }
                ChartToolDivider()
                choices()
            }
        } else ChartToolMenu(true, close, "布局", AppIcons.ViewQuilt, Modifier.width(404.dp).then(tag), content = choices)
    }
}

@Composable
private fun ChartSyncOptions(synchronization: ChartSyncSettings, onSynchronization: (ChartSyncSettings) -> Unit) {
    ChartSyncToggle("商品代码", "symbol", synchronization.symbol) { onSynchronization(synchronization.copy(symbol = it)) }
    ChartSyncToggle("周期", "interval", synchronization.interval) { onSynchronization(synchronization.copy(interval = it)) }
    ChartSyncToggle("十字线", "crosshair", synchronization.crosshair) { onSynchronization(synchronization.copy(crosshair = it)) }
    ChartSyncToggle("时间", "time", synchronization.time) { onSynchronization(synchronization.copy(time = it)) }
    ChartSyncToggle("日期范围", "date-range", synchronization.dateRange) { onSynchronization(synchronization.copy(dateRange = it)) }
}

@Composable
internal fun PhoneLayoutMenu(
    layout: ChartSplitLayout, landscape: Boolean, synchronization: ChartSyncSettings,
    onSynchronization: (ChartSyncSettings) -> Unit, onLayout: (ChartSplitLayout) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val language = LocalLanguage.current
    val options = if (landscape) listOf(
        Triple(ChartSplitLayout.SINGLE, "单图", "1"),
        Triple(ChartSplitLayout.TWO_COLUMNS, "左右双图", "2"),
        Triple(ChartSplitLayout.TWO_ROWS, "上下双图", "stack"),
        Triple(ChartSplitLayout.THREE_LEFT, "左大右二", "left"),
        Triple(ChartSplitLayout.THREE_COLUMNS, "三列", "3"),
        Triple(ChartSplitLayout.THREE_TOP, "上大下二", "top"),
    ) else listOf("单图", "双图", "三图").mapIndexed { index, label ->
        Triple(phoneChartLayout(index + 1, false), label, (index + 1).toString())
    }
    Box {
        val tint = if (layout.count > 1 || expanded) colors.primary else colors.onSurfaceVariant
        Column(Modifier.height(if (landscape) 54.dp else 40.dp).widthIn(min = if (landscape) 46.dp else 40.dp)
            .clip(RoundedCornerShape(10.dp)).background(if (layout.count > 1 || expanded) colors.primary.copy(alpha = .10f) else Color.Transparent)
            .clickable(role = Role.Button) { expanded = true }.testTag("phone-layout-menu")
            .semantics {
                contentDescription = language.render("图表布局")
                stateDescription = language.render(options.firstOrNull { it.first == layout }?.second ?: layout.label)
            }, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            LayoutIcon(layout, tint, Modifier.size(20.dp))
            if (landscape) Text("布局", color = tint, fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1)
        }
        ChartToolMenu(expanded, { expanded = false }, "图表布局", AppIcons.ViewQuilt, Modifier.width(if (landscape) 304.dp else 276.dp)) {
            Column(Modifier.padding(horizontal = 10.dp)) {
                options.chunked(3).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { (option, label, tag) ->
                            val current = layout == option
                            val color = if (current) colors.primary else colors.onSurfaceVariant
                            val shape = RoundedCornerShape(10.dp)
                            Column(Modifier.weight(1f).clip(shape)
                                .background(if (current) colors.primary.copy(alpha = .09f) else colors.surfaceContainerLow)
                                .border(1.dp, if (current) color else colors.outlineVariant, shape)
                                .testTag("phone-layout-$tag").semantics { selected = current }
                                .clickable(role = Role.RadioButton) {
                                    expanded = false
                                    if (!current) onLayout(option)
                                }.padding(vertical = 7.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                LayoutIcon(option, color, Modifier.size(32.dp, 21.dp))
                                Text(label, color = color, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }
                    }
                }
                if (layout.count > 1) {
                    Text("同步到当前布局", Modifier.padding(start = 6.dp, top = 8.dp, bottom = 3.dp),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    ChartSyncOptions(synchronization, onSynchronization)
                }
            }
        }
    }
}

@Composable
private fun ChartSyncToggle(label: String, id: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = if (LocalTabletWorkspace.current) 48.dp else 38.dp).clip(RoundedCornerShape(6.dp))
        .toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .testTag("chart-sync-$id").padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        CompactSwitch(checked, onCheckedChange = null)
    }
}

/** A compact chip that matches the adjacent chart controls. */
@Composable
internal fun ChartNewWorkspaceButton(onClick: () -> Unit, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    ChartToolbarChip(onClick = onClick, enabled = enabled, modifier = Modifier.testTag("chart-new-workspace"),
        label = { Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("新建窗口", maxLines = 1)
        } },
        colors = AssistChipDefaults.assistChipColors(containerColor = colors.surfaceContainerHigh.copy(alpha = .94f),
            labelColor = colors.onSurface), border = BorderStroke(1.dp, colors.outlineVariant))
}

/** Reserve the whole Alt+primary gesture before a drawing, order handle or quick trade
 * button sees it. A drag, cancellation or a second button must never become a click. */
@Composable
private fun Modifier.paneZoomGesture(id: String, toggle: () -> Unit): Modifier {
    val onClick by rememberUpdatedState(toggle)
    return pointerInput(id) {
        val tolerance = 5.dp.toPx()
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val down = event.changes.singleOrNull() ?: continue
                if (down.type != PointerType.Mouse || !down.changedToDown() ||
                    !event.keyboardModifiers.isAltPressed || !event.buttons.isPrimaryPressed ||
                    event.buttons.isSecondaryPressed) continue
                down.consume()
                var click = true
                while (true) {
                    val next = awaitPointerEvent(PointerEventPass.Initial)
                    val pointer = next.changes.firstOrNull { it.id == down.id } ?: break
                    if (next.changes.size != 1 || next.buttons.isSecondaryPressed || pointer.isConsumed ||
                        next.type == PointerEventType.Exit || next.type == PointerEventType.Scroll ||
                        (pointer.position - down.position).getDistance() > tolerance) click = false
                    pointer.consume()
                    if (!pointer.pressed) {
                        if (click && next.type == PointerEventType.Release) onClick()
                        break
                    }
                }
            }
        }
    }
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
    phone: Boolean = false,
    lockSelection: Boolean = false,
    onAltSelect: ((String) -> Boolean)? = null,
) {
    val defaultRatios = remember { mutableStateMapOf<String, Float>() }
    val ratios = ratiosOverride ?: defaultRatios
    var zoomedPath by remember(layout) { mutableStateOf<String?>(null) }
    val allowZoom = !phone && !lockSelection && layout.count > 1 && onAltSelect != null
    val focused = zoomedPath?.takeIf { allowZoom && chartId(layout.cellId(it)) == activeChart }
    LaunchedEffect(focused, activeChart) { if (focused == null) zoomedPath = null }
    Box(modifier.testTag("split-workspace").onPreviewKeyEvent { event ->
        if (focused != null && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
            zoomedPath = null
            true
        } else false
    }) {
        ChartSplitContent(layout, layout.panes, "", ratios, phone, focused) { path ->
            val id = chartId(layout.cellId(path))
            val selectedCell = id == activeChart && layout.count > 1
            val frame = when {
                phone -> Modifier.semantics { selected = selectedCell }
                    .then(if (selectedCell) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)) else Modifier)
                showFrames -> Modifier.chartFrame(active = selectedCell)
                else -> Modifier
            }
            val gesture = if (!allowZoom) Modifier else Modifier.paneZoomGesture(id) {
                if (focused != null) zoomedPath = null
                else if (onAltSelect?.invoke(id) == true) zoomedPath = path
            }
            Box(Modifier.fillMaxSize().then(frame).clipToBounds().then(gesture).testTag("split-cell-$id")) {
                val source = favoriteDrawings.takeIf { layout.count > 1 && !phone && !lockSelection }
                CompositionLocalProvider(com.unitrading.chart.drawing.LocalSplitDrawingSource provides source) {
                    key(id) { chart(id, Modifier.fillMaxSize()) }
                }
                // While a draft belongs to another symbol, keep this feed visible but
                // never let a touch retarget the order or start a second ticket.
                if (lockSelection && !selectedCell) Box(Modifier.matchParentSize()
                    .testTag("order-reference-$id").pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                    })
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
    phone: Boolean, focused: String?, chart: @Composable (String) -> Unit,
) {
    when (pane) {
        ChartLayoutPane.Cell -> chart(path)
        is ChartLayoutPane.Split -> ChartSplitPane(
            pane.sideBySide, pane.savedId ?: "${layout.name}:$path", if (phone && path.isEmpty() && layout in listOf(ChartSplitLayout.THREE_LEFT, ChartSplitLayout.THREE_TOP)) .57f else pane.fraction,
            ratios, Modifier.fillMaxSize(),
            { ChartSplitContent(layout, pane.first, path + "0", ratios, phone, focused, chart) },
            { ChartSplitContent(layout, pane.second, path + "1", ratios, phone, focused, chart) },
            focusedChild = focused?.takeIf { it.startsWith(path) }?.getOrNull(path.length),
            phone = phone, remaining = if (pane.second is ChartLayoutPane.Split && pane.second.sideBySide == pane.sideBySide) 2 else 1,
        )
    }
}
