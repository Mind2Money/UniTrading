package com.unitrading.ui

import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

internal actual val platformPanelWindowHost: PanelWindowHost? = null

/** Scope immersive bars to this activity and restore them when the landscape chart leaves composition. */
@Composable
fun AndroidChartWindow(window: Window, content: @Composable () -> Unit) {
    val host = remember(window) {
        ChartFullscreenHost {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            val previous = controller.systemBarsBehavior
            val bars = WindowInsetsCompat.Type.systemBars()
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
            val restore: () -> Unit = {
                controller.systemBarsBehavior = previous
                controller.show(bars)
            }
            restore
        }
    }
    CompositionLocalProvider(LocalChartFullscreenHost provides host, content = content)
}
