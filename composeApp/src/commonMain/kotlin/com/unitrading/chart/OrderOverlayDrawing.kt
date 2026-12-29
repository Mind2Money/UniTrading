package com.unitrading.chart

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/** Positions, orders, and their protective exits use one layout on both chart surfaces.
 * Only the axis badge owns the price. The pill comes from orderLines / layoutOrderTags. */
internal fun Density.orderTagMetrics(compact: Boolean, textHeight: Int) = OrderTagMetrics(
    maxOf((if (compact) 24.dp else 20.dp).toPx(), textHeight + 4.dp.toPx()),
    6.dp.toPx(), (if (compact) 28.dp else 22.dp).toPx(), 4.dp.toPx(), 3.dp.toPx(),
)

private val tradingDash = PathEffect.dashPathEffect(floatArrayOf(7f, 5f))

internal fun DrawScope.drawTradingRule(line: OrderLine, color: Color, left: Float, right: Float, y: Float) {
    drawPixelRule(color.copy(alpha = line.alpha), Offset(left, y), Offset(right, y),
        strokeWidth = if (line.moving) 2f else 1f, pathEffect = if (line.dashed) tradingDash else null)
}

internal fun DrawScope.drawTradingBadge(
    background: Color, connector: Color, start: Float, width: Float, center: Float, height: Float,
    axisX: Float, priceY: Float, left: Boolean,
) {
    drawLine(connector, Offset(axisX, priceY), Offset(if (left) start + width else start, center), 1f)
    drawRoundRect(background, Offset(start, center - height / 2), Size(width, height), CornerRadius(2.dp.toPx()))
}
