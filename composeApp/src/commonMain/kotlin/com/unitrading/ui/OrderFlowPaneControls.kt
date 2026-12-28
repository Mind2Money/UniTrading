package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.ui.LocalizedIcon as Icon

private val foldGlyph = outline("paneCollapse", "M5 3L12 10L19 3M5 21L12 14L19 21", 2f)
private val unfoldGlyph = outline("paneExpand", "M5 10L12 3L19 10M5 14L12 21L19 14", 2f)
private val removeGlyph = outline("paneRemove", "M4 6H20M9 6V3H15V6M6 6L7 21H17L18 6M10 10V17M14 10V17", 1.7f)
private val maximizeGlyph = outline("paneMaximize", "M4 10V5Q4 4 5 4H10M14 4H19Q20 4 20 5V10M20 14V19Q20 20 19 20H14M10 20H5Q4 20 4 19V14", 1.9f)
private val restoreGlyph = outline("paneRestore", "M3 9H9V3M15 3V9H21M21 15H15V21M9 21V15H3", 1.9f)

@Composable internal fun studyBarHeight() = if (LocalTabletWorkspace.current) 40.dp else 32.dp

/** The buttons occupy only their own hit targets. The rest of the study keeps the chart gestures. */
@Composable internal fun StudyButtons(
    title: String, tag: String, collapsed: Boolean, maximized: Boolean, modifier: Modifier = Modifier,
    enabled: Boolean = true, restoreTag: String? = null,
    fold: () -> Unit, maximize: () -> Unit, remove: (() -> Unit)?,
) {
    val c = TradingColors
    val shape = RoundedCornerShape(5.dp)
    val size = studyBarHeight() - 4.dp
    @Composable fun button(icon: ImageVector, label: String, id: String, action: () -> Unit) {
        Box(Modifier.size(size).clip(shape).background(c.Surface.copy(alpha = .93f))
            .border(.8.dp, c.Border, shape).testTag(id)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = action),
            contentAlignment = Alignment.Center) {
            Icon(icon, "$label · $title", Modifier.size(17.dp), tint = if (enabled) c.Ink else c.Muted)
        }
    }
    Row(modifier.padding(end = 4.dp, top = 2.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        button(if (collapsed) unfoldGlyph else foldGlyph, if (collapsed) "展开副图" else "最小化副图", "$tag-minimize", fold)
        button(if (maximized) restoreGlyph else maximizeGlyph, if (maximized) "还原副图" else "最大化副图",
            if (maximized && restoreTag != null) restoreTag else "$tag-maximize", maximize)
        if (remove != null) button(removeGlyph, "删除副图", "$tag-delete", remove)
    }
}

@Composable internal fun FoldedStudy(title: String, tag: String) {
    val c = TradingColors
    Box(Modifier.fillMaxSize().background(c.Surface).testTag("$tag-collapsed")) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.Border))
        FlowText(title, Modifier.align(Alignment.CenterStart).padding(start = 9.dp, end = 138.dp),
            c.Ink, 12, strong = true, align = TextAlign.Start)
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
