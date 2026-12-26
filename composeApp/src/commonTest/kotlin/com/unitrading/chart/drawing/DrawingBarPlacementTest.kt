package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals

class DrawingBarPlacementTest {
    private val plot = Rect(50f, 20f, 950f, 700f)
    private fun place(selection: Rect, drag: IntOffset = IntOffset.Zero) =
        drawingBarPosition(plot, selection, IntSize(280, 40), 12f, drag)

    @Test fun centersBelowOrFlipsAboveAndClampsToThePlot() {
        assertEquals(IntOffset(360, 412), place(Rect(350f, 260f, 650f, 400f)))
        assertEquals(IntOffset(50, 348), place(Rect(60f, 400f, 210f, 670f)))
        assertEquals(IntOffset(670, 200), place(Rect(890f, 188f, 940f, 188f)))
        assertEquals(IntOffset(222, 660), place(Rect(60f, 30f, 210f, 680f)))
        assertEquals(IntOffset(50, 660), place(Rect(350f, 260f, 650f, 400f), IntOffset(-1000, 1000)))
    }
}
