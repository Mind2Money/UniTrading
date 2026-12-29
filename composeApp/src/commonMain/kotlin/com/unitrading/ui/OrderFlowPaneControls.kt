package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.ui.LocalizedIcon as Icon

private val foldGlyph = outline("paneCollapse", "M5 15L12 8L19 15", 1.65f)
private val unfoldGlyph = outline("paneExpand", "M5 9L12 16L19 9", 1.65f)
private val removeGlyph = outline("paneRemove", "M4 6H20M9 6V3H15V6M6 6L7 21H17L18 6M10 10V17M14 10V17", 1.7f)
private val maximizeGlyph = outline("paneMaximize", "M4 10V5Q4 4 5 4H10M14 4H19Q20 4 20 5V10M20 14V19Q20 20 19 20H14M10 20H5Q4 20 4 19V14", 1.9f)
private val restoreGlyph = outline("paneRestore", "M3 9H9V3M15 3V9H21M21 15H15V21M9 21V15H3", 1.9f)

@Composable internal fun studyBarHeight() = if (LocalTabletWorkspace.current) 40.dp else 32.dp

/** The chevron stays anchored. Secondary actions appear to its left without covering the chart at rest. */
@Composable internal fun StudyButtons(
    title: String, tag: String, collapsed: Boolean, maximized: Boolean, modifier: Modifier = Modifier,
    enabled: Boolean = true, restoreTag: String? = null,
    fold: () -> Unit, maximize: () -> Unit, remove: (() -> Unit)?,
) {
    val c = TradingColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    var menu by remember(tag, collapsed, maximized, enabled) { mutableStateOf(false) }
    val reveal = enabled && !menu && (hovered || focused)
    val hit = studyBarHeight()
    val shape = RoundedCornerShape(5.dp)
    val maximizeTag = if (maximized && restoreTag != null) restoreTag else "$tag-maximize"
    val maximizeIcon = if (maximized) restoreGlyph else maximizeGlyph
    val maximizeText = if (maximized) reviewText("还原副图", "Restore pane") else reviewText("最大化副图", "Maximize pane")
    val removeText = reviewText("删除副图", "Remove pane")
    val toggleText = if (collapsed) reviewText("展开副图", "Expand pane") else reviewText("折叠副图", "Collapse pane")

    @Composable fun button(icon: ImageVector, label: String, id: String, toggle: Boolean = false, action: () -> Unit) {
        val target = Modifier.size(hit).testTag(id)
        val input = if (toggle) target.combinedClickable(
            enabled = enabled, role = Role.Button, onClickLabel = label, onClick = action,
            onLongClickLabel = reviewText("副图操作", "Pane actions"), onLongClick = { menu = true },
        ) else target.clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = action)
        Box(input, contentAlignment = Alignment.Center) {
            Box(Modifier.size(if (LocalTabletWorkspace.current) 30.dp else 24.dp)
                .clip(shape).background(if (toggle) c.Raised else c.Surface)
                .border(1.dp, c.Border, shape), contentAlignment = Alignment.Center) {
                Icon(icon, "$label · $title", Modifier.size(16.dp), tint = when {
                    !enabled -> c.Muted
                    toggle -> c.Accent
                    else -> c.Ink
                })
            }
        }
    }
    Row(modifier.hoverable(interaction, enabled).onFocusChanged { focused = it.hasFocus }.focusGroup(),
        verticalAlignment = Alignment.CenterVertically) {
        if (reveal && remove != null) button(removeGlyph, removeText, "$tag-delete", action = remove)
        if (reveal || (maximized && !menu)) button(maximizeIcon, maximizeText, maximizeTag, action = maximize)
        Box {
            button(if (collapsed) unfoldGlyph else foldGlyph, toggleText, "$tag-minimize", toggle = true, action = fold)
            if (menu) FlowDropdown(true, { menu = false }, Modifier.width(184.dp)) {
                @Composable fun option(icon: ImageVector, label: String, id: String, action: () -> Unit) {
                    Row(Modifier.fillMaxWidth().height(44.dp).testTag(id)
                        .clickable(role = Role.Button) { menu = false; action() }
                        .padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(17.dp), tint = c.Ink)
                        FlowText(label, size = 13)
                    }
                }
                option(maximizeIcon, maximizeText, maximizeTag, maximize)
                if (remove != null) option(removeGlyph, removeText, "$tag-delete", remove)
            }
        }
    }
}

@Composable internal fun StudyReadout(
    title: String, tag: String, value: Long?, valueColor: Color, modifier: Modifier = Modifier,
) {
    val c = TradingColors
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowText(title, color = c.Ink, size = 12, strong = true, align = TextAlign.Start)
        if (value != null) FlowText(signedFlow(value), Modifier.testTag("$tag-value"),
            valueColor, 12, strong = true)
    }
}

@Composable internal fun FoldedStudy(title: String, tag: String) = FoldedStudy(title, tag, null)

@Composable internal fun FoldedStudy(
    title: String, tag: String, value: Long?, valueColor: Color = TradingColors.Accent,
) {
    val c = TradingColors
    Box(Modifier.fillMaxSize().background(c.Surface).testTag("$tag-collapsed")) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.Border))
        StudyReadout(title, tag, value, valueColor,
            Modifier.align(Alignment.CenterStart).padding(start = 4.dp, end = studyBarHeight() + 4.dp))
    }
}

/** Stored per tab and chart type. Only display state is retained here, never raw ticks or a broker session. */
// Visibility belongs to the indicator. Folding belongs only to the pane layout.
// A hidden indicator is folded when shown again. Only deletion forgets its layout.
internal fun MutableMap<String, Boolean>.syncStudyVisibility(
    configs: List<com.unitrading.chart.IndicatorConfig>, reserved: Set<String> = emptySet(),
) {
    val ids = configs.mapTo(mutableSetOf()) { it.id }
    keys.removeAll { it !in ids && it !in reserved }
    for (config in configs) if (!config.visible && config.id !in reserved) this[config.id] = true
}

internal class FlowStudies {
    val collapsed = mutableStateMapOf<String, Boolean>()
    var expanded by mutableStateOf<String?>(null)
    var solo by mutableStateOf<FlowPane?>(null)
    var split by mutableFloatStateOf(.623f)
    var cvd by mutableStateOf(true)
    var delta by mutableStateOf(true)
    val allFolded get() = (!cvd || isFolded(FlowPane.CVD)) && (!delta || isFolded(FlowPane.DELTA))
    val count get() = (if (cvd) 1 else 0) + (if (delta) 1 else 0)
    fun isFolded(pane: FlowPane) = collapsed[pane.name] == true
    fun toggle(id: String) {
        if (collapsed.remove(id) == null) collapsed[id] = true
    }
    fun visible(pane: FlowPane, value: Boolean) {
        if (pane == FlowPane.CVD) cvd = value else delta = value
        if (solo == pane) solo = null
        if (value) collapsed.remove(pane.name) else collapsed[pane.name] = true
    }
    fun restore() {
        if (count == 0) {
            visible(FlowPane.CVD, true)
            visible(FlowPane.DELTA, true)
        }
        solo = null
    }
    fun isSolo(data: FlowIndicators?) = expanded != null && data?.panes?.any { it.config.id == expanded } == true
    fun height(data: FlowIndicators?, cap: Dp, row: Dp): Dp {
        val items = data?.panes ?: return 0.dp
        val folded = items.count { collapsed[it.config.id] == true }
        return minOf(row * folded + 126.dp * (items.size - folded), cap)
    }
}
internal val LocalStudyLayout = compositionLocalOf<FlowStudies?> { null }
@Composable internal fun flowStudies() = LocalStudyLayout.current ?: remember { FlowStudies() }
internal val LocalStudyMenu = compositionLocalOf<FlowIndicatorMenu?> { null }

internal class FlowNavigation {
    val bubble = FlowTime(continuous = true).apply { show(FlowPreset.SESSION) }
    val footprint = FlowTime()
    val delta = FlowTime(continuous = true)
    val priceScale = FlowScale()
    val footprintScale = FlowScale()
    val profileScale = FlowScale()
    val cvdScale = FlowScale()
    val deltaScale = FlowScale()
    val bubbleCvd = FlowScale()
    val bubbleDelta = FlowScale()
}
internal val LocalFlowNavigation = compositionLocalOf<FlowNavigation?> { null }
