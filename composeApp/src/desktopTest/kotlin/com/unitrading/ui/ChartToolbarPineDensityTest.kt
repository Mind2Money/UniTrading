package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopDensity
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ChartToolbarPineDensityTest {
    private fun checkToolbar(platform: ChartPlatform) = runDesktopComposeUiTest(width = 2240, height = 840) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        val layouts = CommunityActions({}, {}).apply { localNames = mapOf("main" to "TEST") }
        setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 1.1f), LocalChartPlatform provides platform,
                LocalCommunity provides layouts,
            ) { Box(Modifier.requiredSize(2240.dp, 840.dp)) { TradingScreen(runtime) } }
        }
        fun verify(height: Float) {
            waitForIdle()
            val bar = onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot
            val tags = listOf("chart-symbol", "interval-frame", "chart-indicators", "chart-layers",
                "chart-style-frame", "chart-layout-menu", "chart-layout-settings", "chart-session-menu",
                "open-historical-replay", "chart-fullscreen")
            for (tag in tags) {
                val bounds = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals(height, bounds.height, 1f, tag)
                assertEquals(bar.center.y, bounds.center.y, 1f, tag)
                if (tag == "chart-style-frame") assertEquals(height, bounds.width, 1f, tag)
            }
        }
        if (platform == ChartPlatform.DESKTOP) {
            verify(36f)
            assertTrue(runBlocking { runtime.tradingPreferences.changeAppearance { it.copy(density = DesktopDensity.COMFORTABLE) } })
            verify(42f)
        } else verify(40f)
    }

    @Test fun desktopToolbarTracksDensityWithoutRestarting() = checkToolbar(ChartPlatform.DESKTOP)

    @Test fun tabletUsesConsistentTouchTargets() = checkToolbar(ChartPlatform.ANDROID)
}
