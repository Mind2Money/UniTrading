package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.UiLanguage
import com.unitrading.broker.FootprintBar
import com.unitrading.chart.IndicatorPaneBounds
import com.unitrading.chart.PineTextBudget
import com.unitrading.chart.drawIndicatorPanes
import kotlin.math.abs

/** Footprint and Delta only retain recent bars. Never shift a stale result across a late backfill. */
internal fun FlowIndicators.indicesFor(displayed: List<FootprintBar>, period: Long): IntRange? {
    if (period != this.period || displayed.isEmpty()) return null
    val first = candles.binarySearchBy(displayed.first().timeMs) { it.timeMs }
    if (first < 0 || displayed.indices.any { candles.getOrNull(first + it)?.timeMs != displayed[it].timeMs }) return null
    return first until first + displayed.size
}

/** Use full-session candle indices, including the warm-up before the visible order-flow bars. */
@Composable
internal fun FlowPanes(
    indicators: FlowIndicators, range: IntRange, modifier: Modifier, axis: Dp, inset: Float = 0f,
    window: FlowWindow? = null, readoutIndex: Int = range.last, axisLeft: Boolean = false, cursor: FlowCursor? = null,
) {
    val studies = flowStudies()
    val solo = studies.isSolo(indicators)
    val panes = if (solo) indicators.panes.filter { it.config.id == studies.expanded } else indicators.panes
    val menu = LocalStudyMenu.current
    val scope = rememberCoroutineScope()
    val locked = LocalFlowChart.current?.drawings?.lockIndicators == true
    val bar = studyBarHeight()
    if (panes.isEmpty() || range.isEmpty() || range.first < 0 || range.last > indicators.candles.lastIndex) return
    val c = TradingColors
    val chinese = LocalLanguage.current == UiLanguage.CHINESE
    val text = rememberTextMeasurer(cacheSize = 96)
    val style = TextStyle(color = c.Muted, fontSize = 11.sp, fontFeatureSettings = "tnum")
    val list = rememberLazyListState()
    val inner = 1f - 2 * inset
    val track = window?.axis(inset) ?: FlowAxis(range.last - range.first + 1, inset)
    val scripts = panes.count { it.pine != null }.coerceAtLeast(1)
    BoxWithConstraints(modifier.clipToBounds().background(c.Chart).testTag("flow-panes")) {
        fun isFolded(id: String) = !solo && studies.collapsed[id] == true
        val foldedRows = panes.count { isFolded(it.config.id) }
        val free = (maxHeight - bar * foldedRows).coerceAtLeast(0.dp)
        val opened = panes.size - foldedRows
        val visible = (free / 68.dp).toInt().coerceIn(1, opened.coerceAtLeast(1))
        val height = if (solo) maxHeight else maxOf(68.dp, free / visible)
        val scrollable = height * opened + bar * foldedRows > maxHeight
        val plot = maxWidth - axis
        val pixels = with(LocalDensity.current) { height.toPx() }
        if (plot <= 0.dp || maxHeight <= 0.dp) return@BoxWithConstraints
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            itemsIndexed(panes, key = { _, pane -> pane.config.id }) { i, pane ->
                val title = if (chinese) pane.title else englishLabel(pane.title)
                val id = pane.config.id
                val folded = isFolded(id)
                val tag = "flow-study-$id"
                fun focus() {
                    studies.expanded = if (solo) null else id
                    cursor?.point = null
                }
                Box(Modifier.fillMaxWidth().height(if (folded) bar else height).clipToBounds()) {
                    if (folded) {
                        FoldedStudy(title, tag)
                        if (panes.getOrNull(i + 1)?.let { !isFolded(it.config.id) } == true)
                            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(1.dp).background(c.Border))
                    } else {
                        Canvas(Modifier.fillMaxSize().clipToBounds().testTag("flow-pane-$i")
                            .flowCrosshair(cursor, "pine-$i", track,
                                left = if (axisLeft) axis else 0.dp, right = if (axisLeft) 0.dp else axis)
                            .semantics { contentDescription = title }) {
                            val left = if (axisLeft) axis.toPx() else 0f
                            val right = if (axisLeft) size.width else size.width - axis.toPx()
                            if (right <= left) return@Canvas
                            val step = (right - left) * track.step
                            val origin = left + (right - left) * track.left
                            drawIndicatorPanes(
                                listOf(pane), indicators.candles, range,
                                cursor?.point?.let { track.index(it.x) }?.let { range.first + it }
                                    ?: readoutIndex.coerceIn(range), indicators.instrument,
                                left, right, listOf(IndicatorPaneBounds(pane.config.id, 0f, size.height)),
                                step, text, style, c, axisLeft, periodMs = indicators.period,
                                pineTextBudget = PineTextBudget(80 / minOf(visible + 1, scripts)),
                                pineGeometryLimit = 16_000 / scripts, chinese = chinese, cornerButtonSize = bar.toPx(),
                                x = { origin + (it - range.first + .5).toFloat() * step },
                            )
                            val edge = if (axisLeft) left else right
                            drawLine(c.Border, Offset(edge, 0f), Offset(edge, size.height))
                        }
                        if (window != null) Spacer(Modifier.matchParentSize().padding(
                            start = if (axisLeft) axis else 0.dp, end = if (axisLeft) 0.dp else axis).flowGestures(
                            onZoom = { factor, x, _ -> window.zoom(factor, ((x - inset) / inner).coerceIn(0f, 1f)) },
                            onPan = { dx, dy, _ ->
                                if (scrollable && abs(dy) * height.value > abs(dx) * plot.value) list.dispatchRawDelta(-dy * pixels)
                                else window.pan(dx / inner)
                            },
                            onPaneToggle = ::focus, onValueZoom = { _, _ -> }, onReset = {},
                        ))
                    }
                    StudyButtons(title, tag, folded, solo, Modifier.align(Alignment.TopEnd), enabled = !locked,
                        fold = {
                            if (solo) { studies.expanded = null; studies.collapsed[id] = true }
                            else studies.toggle(id)
                            cursor?.point = null
                        }, maximize = ::focus,
                        remove = menu?.let { owner -> {
                            studies.expanded = null
                            studies.collapsed.remove(id)
                            scope.launch { owner.controller.update { items -> items.filterNot { it.id == id } } }
                        } })
                }
            }
        }
        if (scrollable) {
            Canvas(Modifier.align(if (axisLeft) Alignment.CenterStart else Alignment.CenterEnd).fillMaxHeight().width(3.dp)) {
                val sizes = panes.map { if (isFolded(it.config.id)) bar.toPx() else height.toPx() }
                val factor = size.height / sizes.sum().coerceAtLeast(1f)
                val start = (sizes.take(list.firstVisibleItemIndex).sum() + list.firstVisibleItemScrollOffset) * factor
                drawRect(c.Muted.copy(.48f), Offset(0f, start), Size(size.width, size.height * factor))
            }
        }
    }
}
