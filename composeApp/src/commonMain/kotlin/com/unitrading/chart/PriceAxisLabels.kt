package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/** Share the order-flow gutter across chart types. Measure one line without wrapping.
 * A side prefix may use compact lettering, but never discard a price digit. */
internal fun Density.priceAxisPixels(meter: TextMeasurer, style: TextStyle, labels: List<String>): Float {
    val required = labels.maxOfOrNull { label ->
        val width = meter.measure(label, style, softWrap = false, maxLines = 1).size.width
        val side = label.startsWith("Bid ") || label.startsWith("Ask ")
        if (side) width * .84f + 10.dp.toPx() else width + 14.dp.toPx()
    } ?: 0f
    return ceil(maxOf(68.dp.toPx(), required))
}

/** Keep the text inside the tag even on the first frame after a resize, or while a drag
 * freezes the gutter. Horizontal fitting preserves the baseline and vertical pixel size. */
internal fun DrawScope.drawAxisValue(meter: TextMeasurer, style: TextStyle, value: String, ink: Color,
                                     x: Float, end: Float, center: Float, centered: Boolean = false) {
    val available = end - x
    if (available <= 0f || value.isEmpty()) return
    val text = meter.measure(value, style, softWrap = false, maxLines = 1)
    val fit = minOf(1f, available / text.size.width.coerceAtLeast(1))
    val left = if (centered) x + (available - text.size.width * fit) / 2f else x
    val at = Offset(left, (center - text.size.height / 2f).coerceIn(0f, (size.height - text.size.height).coerceAtLeast(0f)))
    if (fit == 1f) drawText(text, ink, at)
    else withTransform({ scale(fit, 1f, at) }) { drawText(text, ink, at) }
}
