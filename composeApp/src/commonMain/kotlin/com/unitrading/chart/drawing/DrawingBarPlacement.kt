package com.unitrading.chart.drawing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Keep the default centered until the first drag. A smaller pane only clips the
 * displayed coordinates to its bounds, leaving the saved position intact. */
internal class DrawingBarPlacement(private val saved: Offset?, private val bottomInset: Float) {
    private var limit = Offset.Zero
    private var origin = Offset.Zero
    var dragged by mutableStateOf<Offset?>(null)
        private set

    private fun bounded(point: Offset) = Offset(point.x.coerceIn(0f, limit.x), point.y.coerceIn(0f, limit.y))

    fun place(chart: IntSize, bar: IntSize): IntOffset {
        limit = Offset((chart.width - bar.width).coerceAtLeast(0).toFloat(), (chart.height - bar.height).coerceAtLeast(0).toFloat())
        origin = bounded(dragged ?: saved ?: Offset(limit.x / 2f, limit.y - bottomInset))
        return IntOffset(origin.x.roundToInt(), origin.y.roundToInt())
    }

    fun moveBy(delta: Offset) {
        // Several pointer events can arrive between two layout passes.
        origin = bounded(origin + delta)
        dragged = origin
    }
}
