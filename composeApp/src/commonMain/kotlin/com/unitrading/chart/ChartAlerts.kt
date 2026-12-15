package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.TradingColors
import kotlin.math.roundToInt

/** An absolute broker price. A projected level is the current intersection of a sloping drawing, not a fixed line. */
data class ChartAlertLevel(val id: String, val name: String, val price: Long, val projected: Boolean = false)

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

/** Only the bell label handles taps. A dashed line must never become an order or drawing drag target. */
@Composable
internal fun AlertMarkLabels(marks: List<AlertMark>, style: TextStyle, onEdit: (String) -> Unit) {
    val density = LocalDensity.current
    val back = TradingColors.Chart
    val ink = alertTint(back)
    val shape = RoundedCornerShape(6.dp)
    marks.forEach { mark ->
        val box = mark.bounds ?: return@forEach
        val first = mark.levels.first()
        key(first.price) {
            var menu by remember(mark.levels) { mutableStateOf(false) }
            Box(Modifier.offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }) {
                Row(Modifier.size(with(density) { box.width.toDp() }, with(density) { box.height.toDp() })
                    .clip(shape).background(lerp(back, ink, .12f)).border(1.dp, ink.copy(alpha = .65f), shape)
                    .testTag("chart-alert-${first.price}").clickable(role = Role.Button) {
                        if (mark.levels.size == 1) onEdit(first.id) else menu = true
                    }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                    Icon(AppIcons.Notifications, "警报", Modifier.size(15.dp), ink)
                    Text(mark.label, style = style, color = ink, maxLines = 1)
                }
                if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
                    mark.levels.forEach { level ->
                        DropdownMenuItem(text = { Text(level.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            onClick = { menu = false; onEdit(level.id) }, modifier = Modifier.testTag("chart-alert-edit-${level.id}"))
                    }
                }
            }
        }
    }
}
