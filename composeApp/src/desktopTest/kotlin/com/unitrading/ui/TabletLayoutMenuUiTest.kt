package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.ChartSyncSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TabletLayoutMenuUiTest {
    @Test fun shortWindowCanReachLastSyncOptionAndReturnToGrid() =
        runDesktopComposeUiTest(width = 1024, height = 336) {
            val sync = mutableStateOf(ChartSyncSettings())
            val initial = sync.value.dateRange
            val layout = mutableStateOf(ChartSplitLayout.SINGLE)
            setContent {
                TradingTheme {
                    CompositionLocalProvider(LocalTabletWorkspace provides true, LocalChartPlatform provides ChartPlatform.ANDROID,
                        LocalDensity provides Density(1f, 1.3f)) {
                        ChartLayoutMenu(layout.value, sync.value, { sync.value = it }, { layout.value = it })
                    }
                }
            }
            onNodeWithTag("chart-layout-menu").performClick()
            val menu = onNodeWithTag("chart-layout-choices").fetchSemanticsNode().boundsInRoot
            assertTrue(menu.width in 376f..380f && menu.height in 120f..285f, "Layout menu: $menu")
            onNodeWithTag("chart-sync-date-range").performScrollTo().assertIsDisplayed().performClick()
            runOnIdle { assertEquals(!initial, sync.value.dateRange) }
            val cell = onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().assertIsDisplayed()
            assertTrue(cell.fetchSemanticsNode().boundsInRoot.width in 35f..38f)
            cell.performClick()
            onNodeWithTag("chart-layout-choices").assertDoesNotExist()
            runOnIdle { assertEquals(ChartSplitLayout.TWO_COLUMNS, layout.value) }
        }
}
