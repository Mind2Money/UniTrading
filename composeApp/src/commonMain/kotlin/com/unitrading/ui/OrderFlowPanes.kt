package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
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
    window: FlowWindow? = null, readoutIndex: Int = range.last, axisLeft: Boolean = false,
) {
    val panes = indicators.panes
    if (panes.isEmpty() || range.isEmpty() || range.first < 0 || range.last > indicators.candles.lastIndex) return
    val c = TradingColors
    val chinese = LocalLanguage.current == UiLanguage.CHINESE
    val text = rememberTextMeasurer(cacheSize = 96)
    val style = TextStyle(color = c.Muted, fontSize = 11.sp, fontFeatureSettings = "tnum")
    val list = rememberLazyListState()
    val inner = 1f - 2 * inset
    val scripts = panes.count { it.pine != null }.coerceAtLeast(1)
    BoxWithConstraints(modifier.clipToBounds().background(c.Chart).testTag("flow-panes")) {
        val visible = (maxHeight / 84.dp).toInt().coerceIn(1, panes.size)
        val height = maxOf(72.dp, maxHeight / visible)
        val scrollable = height * panes.size > maxHeight
        val plot = maxWidth - axis
        if (plot <= 0.dp || maxHeight <= 0.dp) return@BoxWithConstraints
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            itemsIndexed(panes) { i, pane ->
                val title = if (chinese) pane.title else englishLabel(pane.title)
                Canvas(Modifier.fillMaxWidth().height(height).clipToBounds().testTag("flow-pane-$i")
                    .semantics { contentDescription = title }) {
                    val left = if (axisLeft) axis.toPx() else 0f
                    val right = if (axisLeft) size.width else size.width - axis.toPx()
                    if (right <= left) return@Canvas
                    val step = (right - left) * inner / (range.last - range.first + 1)
                    val origin = left + (right - left) * inset
                    drawIndicatorPanes(
                        listOf(pane), indicators.candles, range, readoutIndex.coerceIn(range), indicators.instrument,
                        left, right, listOf(IndicatorPaneBounds(pane.config.id, 0f, size.height)),
                        step, text, style, c, axisLeft, periodMs = indicators.period,
                        pineTextBudget = PineTextBudget(80 / minOf(visible + 1, scripts)),
                        pineGeometryLimit = 16_000 / scripts, chinese = chinese,
                        x = { origin + (it - range.first + .5).toFloat() * step },
                    )
                    val edge = if (axisLeft) left else right
                    drawLine(c.Border, Offset(edge, 0f), Offset(edge, size.height))
                }
            }
        }
        // Leave the gutter and title to native list scrolling. The plot shares its parent's time scale.
        if (window != null) {
            val top = if (scrollable) 22.dp else 0.dp
            val body = maxHeight - top
            val pixels = with(LocalDensity.current) { body.toPx() }
            Spacer(Modifier.matchParentSize().padding(top = top, start = if (axisLeft) axis else 0.dp,
                end = if (axisLeft) 0.dp else axis).flowGestures(
                onZoom = { factor, x, _ -> window.zoom(factor, ((x - inset) / inner).coerceIn(0f, 1f)) },
                onPan = { dx, dy, _ ->
                    if (scrollable && abs(dy) * body.value > abs(dx) * plot.value) list.dispatchRawDelta(-dy * pixels)
                    else window.pan(dx / inner)
                },
                onValueZoom = { _, _ -> },
                onReset = {},
            ))
        }
        if (scrollable) {
            Canvas(Modifier.align(if (axisLeft) Alignment.CenterStart else Alignment.CenterEnd).fillMaxHeight().width(3.dp)) {
                val row = height.roundToPx().coerceAtLeast(1)
                val factor = size.height / (row.toFloat() * panes.size)
                val start = (list.firstVisibleItemIndex * row + list.firstVisibleItemScrollOffset) * factor
                drawRect(c.Muted.copy(.48f), Offset(0f, start), Size(size.width, size.height * factor))
            }
        }
    }
}
