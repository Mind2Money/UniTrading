package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/** An absolute broker price. A projected level is the current intersection of a sloping drawing, not a fixed line. */
data class ChartAlertLevel(val id: String, val name: String, val price: Long, val projected: Boolean = false, val movable: Boolean = true)

internal data class AlertMark(
    val levels: List<ChartAlertLevel>, val y: Float, val label: String, val bounds: Rect?,
)

/** Labels yield to orders and the legend. Out of view, keep only the nearest price in each direction. */
internal fun placeAlertMarks(
    levels: List<ChartAlertLevel>, scale: PriceScale, plot: Rect, reserved: List<Rect>,
    height: Float, gap: Float, format: (Long) -> String, width: (String) -> Float,
): List<AlertMark> {
    if (levels.isEmpty() || plot.width <= 0f || plot.height <= 0f) return emptyList()
    val grouped = levels.groupBy { it.price }
    val prices = grouped.keys.mapNotNull { price -> scale.y(price).takeIf { it.isFinite() }?.let { price to it } }
    val visible = prices.filter { it.second in plot.top..plot.bottom }
    val top = prices.filter { it.second < plot.top }.maxByOrNull { it.second }
    val bottom = prices.filter { it.second > plot.bottom }.minByOrNull { it.second }
    val occupied = reserved.toMutableList()
    var room = (plot.height / height).toInt()
    return (visible + listOfNotNull(top, bottom)).map { (price, y) ->
        val group = grouped.getValue(price)
        val arrow = when {
            y < plot.top -> "↑ "
            y > plot.bottom -> "↓ "
            else -> ""
        }
        val label = arrow + format(price) + if (group.size > 1) " ×${group.size}" else ""
        val bounds = if (room > 0) placeOrderLabel(Size(width(label), height), y.coerceIn(plot.top, plot.bottom),
            plot, occupied, gap) else null
        if (bounds != null) {
            occupied.add(bounds)
            room--
        }
        AlertMark(group, y, label, bounds)
    }
}

internal fun alertTint(background: Color) = if (background.luminance() > .35f) Color(0xFF975100) else Color(0xFFFFC15A)

internal fun DrawScope.drawAlertLines(marks: List<AlertMark>, plot: Rect, color: Color) {
    if (marks.isEmpty()) return
    val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
    clipRect(plot.left, plot.top, plot.right, plot.bottom) {
        for (mark in marks) {
            val y = mark.y
            if (y !in plot.top..plot.bottom) continue
            val edge = Offset(plot.right, y)
            if (mark.levels.any { !it.projected }) {
                drawLine(color.copy(alpha = .84f), Offset(plot.left, y), edge, 1.dp.toPx(), pathEffect = dash)
            }
            mark.bounds?.let { box ->
                drawLine(color, Offset(box.right, box.center.y), edge, 1.dp.toPx())
                drawCircle(color, 2.dp.toPx(), edge.copy(x = plot.right - 1.dp.toPx()))
            }
        }
    }
}
