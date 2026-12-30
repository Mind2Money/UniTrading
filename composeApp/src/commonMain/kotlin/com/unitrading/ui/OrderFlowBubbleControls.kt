package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.orderflow.BubbleWindow
import com.unitrading.ui.LocalizedIcon as Icon
import kotlin.math.roundToInt

internal val bubbleDetailsWidth = 248.dp

internal fun bubbleChartWidth(width: Dp, details: Boolean): Dp =
    if (details && width >= 670.dp) width - bubbleDetailsWidth else width

/** Chart width includes the price axis. Reserve space for that axis, two small buttons,
 * the outside margins and a gap between the left and right groups. */
internal fun bubbleLegendWidth(chartWidth: Dp, axis: Dp): Dp {
    val available = chartWidth - axis - 24.dp
    val stats = if (available >= 680.dp) 360.dp else 72.dp
    return (available - stats).coerceIn(0.dp, 504.dp)
}

private val panelShape = RoundedCornerShape(8.dp)
private val buttonShape = RoundedCornerShape(5.dp)

@Composable
private fun Modifier.controls(tag: String): Modifier {
    val c = TradingColors
    return testTag(tag).reportTicketBounds().background(c.Surface.copy(.96f), panelShape)
        .border(1.dp, c.Border, panelShape).padding(3.dp)
}

@Composable
private fun BubbleButton(
    label: String, tag: String, icon: ImageVector? = null, active: Boolean? = null, enabled: Boolean = true,
    action: () -> Unit,
) {
    val c = TradingColors
    val tint = when {
        !enabled -> c.Border
        active == true -> c.Accent
        else -> c.Muted
    }
    Box(Modifier.height(32.dp).widthIn(min = 32.dp).clip(buttonShape)
        .then(if (active == true) Modifier.background(c.Selection) else Modifier)
        .testTag(tag).semantics { if (active != null) selected = active }
        .clickable(enabled = enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
        if (icon == null) FlowText(label, Modifier.padding(horizontal = 7.dp), tint, strong = active == true)
        else Icon(icon, label, Modifier.size(18.dp), tint)
    }
}

@Composable
private fun Separator() {
    Spacer(Modifier.padding(horizontal = 3.dp).width(1.dp).height(16.dp).background(TradingColors.Border))
}

/** Both the summary and order tags are right aligned inside the price area.
 * Prefer fixed rows, so a moving position does not make the controls follow every tick. */
internal fun bubbleStatsInset(occupied: List<Rect>, height: Float, row: Float, gap: Float): Float {
    if (occupied.isEmpty() || row <= 0f || height < row) return 0f
    fun fits(top: Float) = top + row <= height && occupied.none {
        it.bottom + gap > top && it.top - gap < top + row
    }
    var top = 0f
    while (top + row <= height) {
        if (fits(top)) return top
        top += row
    }
    return occupied.map { it.bottom + gap }.filter { it >= 0f && fits(it) }.minOrNull() ?: 0f
}

@Composable
internal fun BubbleStats(
    data: FlowView, expanded: Boolean, overlaps: Int, window: FlowWindow, indicators: Boolean,
    sheet: Boolean, axis: Dp, modifier: Modifier, openDetails: () -> Unit, page: (Int) -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopEnd) {
        val left = if (indicators) bubbleLegendWidth(maxWidth, axis) + 16.dp else 8.dp
        val right = axis + 8.dp
        val compact = maxWidth < 680.dp || maxWidth - left - right < 360.dp
        var open by remember(compact) { mutableStateOf(false) }
        val trades = LocalFlowTrades.current
        val density = LocalDensity.current
        val plotHeight = constraints.maxHeight.toFloat()
        val inset by remember(trades, density, plotHeight, compact, open) {
            derivedStateOf {
                with(density) {
                    val rows = if (compact && open) 94.dp else 48.dp
                    bubbleStatsInset(trades.tags.map { it.bounds }, plotHeight, rows.toPx(), 3.dp.toPx()).toDp()
                }
            }
        }
        if (compact) {
            Row(Modifier.padding(start = left, end = right, top = 8.dp + inset).controls("flow-bubble-summary-tools"),
                verticalAlignment = Alignment.CenterVertically) {
                if (sheet) BubbleButton("明细", "flow-detail-sheet", AppIcons.ReceiptLong, action = openDetails)
                BubbleButton("交易统计", "flow-bubble-stats-toggle", AppIcons.Analytics, active = open) { open = !open }
            }
        }
        if (!compact || open) {
            val c = TradingColors
            val padding = if (compact) Modifier.padding(start = 8.dp, end = right, top = 52.dp + inset)
                else Modifier.padding(start = left, end = right, top = 8.dp + inset)
            Row(padding.controls("flow-bubble-summary"), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f, fill = false).height(32.dp).horizontalScroll(rememberScrollState())
                    .padding(horizontal = 7.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    FlowText("达标 ${data.large.size} " + if (data.query.bubble?.window == BubbleWindow.SINGLE) "笔" else "组",
                        strong = true)
                    if (expanded) FlowText("逐价", Modifier.testTag("flow-bubble-ladder"), c.Accent, 11, true)
                    if (overlaps > 0) {
                        FlowText("重叠 +$overlaps", Modifier.testTag("flow-bubble-overlap"), c.Muted, 11)
                    }
                    FlowText("卖 ${shortVolume(data.sell)}", color = c.DownText)
                    VolumeTrack(data.buy, data.sell, data.unknown, Modifier.width(46.dp).height(4.dp))
                    FlowText("买 ${shortVolume(data.buy)}", color = c.UpText)
                    if (data.unknown > 0L) FlowText("未知 ${shortVolume(data.unknown)}", color = c.Muted)
                    FlowText("Δ ${signedFlow(data.buy - data.sell)}", color = c.flowColor(data.buy - data.sell), strong = true)
                }
                if (window.slots < data.candles.size) {
                    Separator()
                    BubbleButton("上一段", "flow-bubble-prev", AppIcons.ChevronLeft, enabled = window.start > 0) { page(-1) }
                    BubbleButton("下一段", "flow-bubble-next", AppIcons.ChevronRight, enabled = !window.following) { page(1) }
                }
            }
        }
    }
}
