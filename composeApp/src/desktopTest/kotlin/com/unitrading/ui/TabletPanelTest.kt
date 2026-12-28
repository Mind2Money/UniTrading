package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutPreferences
import com.unitrading.chart.TabletChartMenuPosition
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TabletPanelTest {
    @Test fun boundsUseTheSmallerOfTheDesignAndWindowExceptOnShortImeScreens() {
        assertEquals(1_064, tabletPanelLimit(2_560, 1_520, false))
        assertEquals(840, tabletPanelLimit(1_200, 1_520, false))
        assertEquals(384, tabletPanelLimit(384, 1_520, true))
        assertEquals(280, tabletPanelLimit(384, 400, true))
        assertEquals(1_216, tabletPanelLimit(2_560, 1_520, false, TabletLargeScale))
        assertEquals(960, tabletPanelLimit(1_200, 1_520, false, TabletLargeScale))
        assertEquals(384, tabletPanelLimit(384, 1_520, true, TabletLargeScale))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun nestedWindowsCanRestoreNativeDensityWithoutChangingTheScaleOrTheChart() =
        runDesktopComposeUiTest(width = 960, height = 600) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f, 1.3f), LocalTabletWorkspace provides true) {
                    Row {
                        Box(Modifier.size(100.dp).testTag("chart"))
                        TabletPanelDensity {
                            Box(Modifier.size(100.dp).testTag("picker"))
                            TabletPanelDensity { Box(Modifier.size(100.dp).testTag("nested")) }
                            // A native dialog can provide its own LocalDensity.
                            CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                                TabletPanelDensity {
                                    check(LocalDensity.current.fontScale == 1.3f)
                                    Box(Modifier.size(100.dp).testTag("child-window"))
                                }
                            }
                        }
                    }
                }
            }
            fun width(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.width
            assertEquals(200f, width("chart"))
            for (tag in listOf("picker", "nested", "child-window")) assertEquals(140f, width(tag))
        }

    @Test fun transientPanelsDoNotOverwriteWidePreferences() {
        val saved = DesktopLayoutPreferences(orderOpen = true, marketOpen = true)
        assertEquals(TabletTier.DRAWER, tabletTier(949.dp))
        assertEquals(TabletTier.SINGLE, tabletTier(950.dp))
        assertEquals(TabletTier.SINGLE, tabletTier(1176.dp))
        assertEquals(TabletTier.DUAL, tabletTier(1200.dp))
        assertEquals(TabletTier.SINGLE, tabletTier(1200.dp, 100.dp))
        assertEquals(TabletTier.DUAL, tabletTier(1239.dp))
        assertEquals(TabletTier.DUAL, tabletTier(1240.dp))
        val drawer = TabletSlot(tabletTier(800.dp), saved, false)
        assertNull(drawer.pane)
        drawer.toggle(TabletPane.ORDER)
        assertEquals(TabletPane.ORDER, drawer.pane)
        drawer.toggle(TabletPane.MARKET)
        assertEquals(TabletPane.MARKET, drawer.pane)
        drawer.toggle(TabletPane.MARKET)
        assertNull(drawer.pane)
        assertEquals(TabletPane.ORDER, TabletSlot(tabletTier(1024.dp), saved, false).pane)
        assertEquals(TabletPane.MARKET, TabletSlot(tabletTier(1024.dp), saved, true).pane)
        assertTrue(saved.marketOpen && saved.orderOpen)
    }

    @Test fun menuAvoidsEdgesCutoutAndKeyboardInBothDirections() {
        val position = TabletChartMenuPosition(16, 20, 16, 190, 8)
        val window = IntSize(800, 600)
        val menu = IntSize(300, 315)
        for (x in listOf(0, 400, 790)) for (y in listOf(3, 230, 590)) {
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                val point = position.calculatePosition(IntRect(x, y, x + 1, y + 1), window, direction, menu)
                assertTrue(point.x >= 16 && point.x + menu.width <= 784)
                assertTrue(point.y >= 20 && point.y + menu.height <= 410)
                if (x == 790) assertTrue(point.x + menu.width < x)
                if (y == 3) assertTrue(point.y > y)
            }
        }
    }
}
