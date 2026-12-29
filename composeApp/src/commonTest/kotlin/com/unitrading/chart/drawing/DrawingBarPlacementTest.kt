package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DrawingBarPlacementTest {
    private val chart = IntSize(1000, 700)
    private val bar = IntSize(280, 40)

    @Test fun centersAboveTheTimeAxisUntilDragged() {
        val placement = DrawingBarPlacement(null, 38f)
        assertEquals(IntOffset(360, 622), placement.place(chart, bar))
        assertEquals(IntOffset(300, 562), placement.place(chart, IntSize(400, 100)))
        assertNull(placement.dragged)
        placement.moveBy(Offset(-20f, -40f))
        placement.moveBy(Offset(10f, -2f))
        assertEquals(IntOffset(290, 520), placement.place(chart, bar))
        assertEquals(IntOffset(290, 520), placement.place(chart, IntSize(320, 38)))
    }

    @Test fun resizingKeepsTheHandleReachableWithoutReplacingTheSavedPosition() {
        val placement = DrawingBarPlacement(Offset(500f, 320f), 38f)
        assertEquals(IntOffset(500, 320), placement.place(chart, bar))
        assertEquals(IntOffset(20, 110), placement.place(IntSize(300, 150), bar))
        assertEquals(IntOffset.Zero, placement.place(IntSize(120, 28), bar))
        assertNull(placement.dragged)
        assertEquals(IntOffset(500, 320), placement.place(chart, bar))
        placement.moveBy(Offset(900f, 900f))
        placement.moveBy(Offset(-10f, -10f))
        assertEquals(IntOffset(710, 650), placement.place(chart, bar))
    }
}
