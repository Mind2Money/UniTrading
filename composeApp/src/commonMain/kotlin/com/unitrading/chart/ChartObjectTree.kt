package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.unitrading.ui.ChartToolMenu
import com.unitrading.ui.ChartToolItem
import com.unitrading.ui.ChartPanelIcon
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
import com.unitrading.chart.drawing.DrawingIcons
import com.unitrading.chart.pine.DEFAULT_PINE_SOURCE
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.pineCompileCache
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.DesktopPanelTheme
import com.unitrading.ui.LocalChartPlatform
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.PanelSearch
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
                it.text.contains(search, true) || it.anchorPrice(instrument).contains(search, true)
        }.sortedByDescending { ranks[drawingLayerKey(it.id)] ?: 0L }
    }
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
        DesktopPanelTheme {
            val colors = TradingColors
            val type = MaterialTheme.typography
            val compact = phone || LocalChartPlatform.current != ChartPlatform.DESKTOP
            // Keep the search field stationary when typing, toggling a group or removing an item.
            val rows = remember(symbol) { (allDrawings.size + indicators.size).coerceIn(1, 7) }
            val height = (if (compact) 228.dp else 200.dp) + 56.dp * rows
            Surface(Modifier.widthIn(max = 468.dp).fillMaxWidth().padding(horizontal = if (phone) 6.dp else 12.dp)
                .height(height).testTag("chart-object-tree"),
                shape = RoundedCornerShape(14.dp), color = colors.Surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.Border), shadowElevation = 8.dp) {
                Column(Modifier.imePadding().padding(bottom = 12.dp)) {
                    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp).heightIn(min = 58.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ChartPanelIcon(AppIcons.Layers)
                        Text("对象树", style = type.titleMedium, color = colors.Ink)
                        Box(Modifier.weight(1f)) {
                            if (symbol.isNotEmpty()) androidx.compose.material3.Text(symbol,
                                Modifier.background(colors.Selection, MaterialTheme.shapes.extraSmall)
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                                style = type.labelMedium, color = colors.Accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ActionIcon(AppIcons.Close, "关闭", "object-tree-close", tint = colors.Muted, iconSize = 20.dp, onClick = onDismiss)
                    }
                    HorizontalDivider(color = colors.Border)
                    Column(Modifier.padding(horizontal = if (phone) 10.dp else 14.dp, vertical = 8.dp)) {
                        PanelSearch(query, "搜索绘图或指标", "object-tree-search") { query = it }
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
                            if (drawingsOpen) items(drawingRows, key = { drawingLayerKey(it.id) }) { drawing ->
                                val key = drawingLayerKey(drawing.id)
                                ObjectRow(language.render(drawing.tool.label),
                                    drawing.caption(instrument), DrawingIcons.of(drawing.tool), parseHexColor(drawing.style.color) ?: colors.Accent,
                                    !drawing.hidden, compact, selected = drawings.selectedId == drawing.id,
                                    onSelect = { drawings.select(drawing.id); onDismiss() },
                                    onVisibility = {
                                        if (drawing.hidden) drawings.update(drawing.copy(hidden = false)) else drawings.hide(drawing.id)
                                    },
                                    locked = drawing.locked, onLock = { drawings.update(drawing.copy(locked = !drawing.locked)) },
                                    onDelete = { drawings.remove(drawing.id) }, layerKey = key, onMove = { move(key, it) })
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
                                    if (indicator.kind.pane == IndicatorPane.OVERLAY) AppIcons.TrendingUp else AppIcons.Analytics,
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
    }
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
        HorizontalDivider(Modifier.weight(1f).padding(start = 6.dp), color = colors.Border.copy(alpha = .65f))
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
        .background(if (selected) colors.Accent.copy(alpha = .12f) else if (hovered) colors.Selection else Color.Transparent).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val click = if (onSelect != null) Modifier.clickable(role = Role.Button, onClick = onSelect) else Modifier
        Row(Modifier.weight(1f).then(click).heightIn(min = 54.dp).padding(start = if (compact) 4.dp else 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(if (compact) 26.dp else 32.dp).background(tint.copy(alpha = .12f), MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(if (compact) 19.dp else 22.dp), tint = if (visible) tint else colors.Muted)
            }
            Column(Modifier.weight(1f)) {
                // User-entered notes and Pine titles are literal text in both languages.
                androidx.compose.material3.Text(title, style = type.titleSmall, color = active, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail.isNotBlank()) androidx.compose.material3.Text(detail, style = type.bodySmall, color = colors.Muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (onLock != null) ActionIcon(if (locked) AppIcons.Lock else AppIcons.LockOpen, if (locked) "解锁" else "锁定",
            "$tag-lock-$id", size, tint = if (locked) colors.Accent else colors.Muted, iconSize = 18.dp, onClick = onLock)
        Box {
            var open by remember { mutableStateOf(false) }
            ActionIcon(AppIcons.Layers, "层级", "object-layer-menu-$layerKey", size, tint = colors.Muted, iconSize = 18.dp) { open = true }
            ChartToolMenu(open, { open = false }, "层级", AppIcons.Layers, Modifier.widthIn(min = 196.dp)) {
                @Composable fun item(label: String, id: String, icon: ImageVector, delta: Int) {
                    ChartToolItem(text = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) },
                        modifier = Modifier.testTag("object-layer-$id-$layerKey"), onClick = { open = false; onMove(delta) })
                }
                item("置于顶层", "front", DrawingIcons.LayerFront, Int.MAX_VALUE)
                item("上移一层", "forward", DrawingIcons.LayerForward, 1)
                item("下移一层", "backward", DrawingIcons.LayerBackward, -1)
                item("置于底层", "back", DrawingIcons.LayerBack, Int.MIN_VALUE)
            }
        }
        ActionIcon(if (visible) AppIcons.Visibility else AppIcons.VisibilityOff, if (visible) "隐藏" else "显示",
            "$tag-visibility-$id", size, enabled = editable, iconSize = 19.dp, tint = if (visible) colors.Muted else colors.Accent,
            onClick = onVisibility)
        ActionIcon(AppIcons.Delete, "删除", "$tag-delete-$id", size, enabled = editable && !locked,
            tint = colors.Muted.copy(alpha = if (editable && !locked) .8f else .26f), iconSize = 19.dp, onClick = onDelete)
    }
}
