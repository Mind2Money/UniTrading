package com.unitrading.chart

import androidx.compose.ui.input.key.*

/** One press, one save. Keep swallowing S until release even when Ctrl is released first. */
internal class ChartSaveKey {
    private var held = false
    fun reset() { held = false }

    fun handle(event: KeyEvent, viewId: String?, save: (String) -> Unit): Boolean {
        if (event.key != Key.S) return false
        if (held) {
            if (event.type == KeyEventType.KeyUp) reset()
            return true
        }
        if (event.type != KeyEventType.KeyDown || (!event.isCtrlPressed && !event.isMetaPressed) || event.isShiftPressed ||
            event.isAltPressed || (event.isMetaPressed && event.isCtrlPressed)) return false
        held = true
        // View ids include a drawing epoch. A split pane belongs to its parent tab.
        val id = viewId?.substringBefore(':') ?: "main"
        val tab = com.unitrading.app.chartWorkspaceId(id)
        save(tab)
        return true
    }
}
