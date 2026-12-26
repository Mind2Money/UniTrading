package com.unitrading.chart.drawing

import androidx.compose.ui.input.pointer.PointerIcon
import java.awt.Cursor

internal actual fun drawingPointer(shape: PointerShape): PointerIcon =
    PointerIcon(Cursor.getPredefinedCursor(when (shape) {
        PointerShape.MOVE -> Cursor.MOVE_CURSOR
        PointerShape.NS -> Cursor.N_RESIZE_CURSOR
        PointerShape.EW -> Cursor.E_RESIZE_CURSOR
        PointerShape.NWSE -> Cursor.NW_RESIZE_CURSOR
        PointerShape.NESW -> Cursor.NE_RESIZE_CURSOR
    }))
