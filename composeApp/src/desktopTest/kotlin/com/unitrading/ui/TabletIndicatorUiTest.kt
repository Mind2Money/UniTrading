package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.IndicatorController
import com.unitrading.app.MemorySnapshotStore
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TabletIndicatorUiTest {
    private fun picker(platform: ChartPlatform, width: Int, height: Int, stacked: Boolean) =
        runDesktopComposeUiTest(width = width, height = height) {
            val controller = IndicatorController(MemorySnapshotStore())
            setContent {
                TradingTheme {
                    CompositionLocalProvider(LocalTabletWorkspace provides true, LocalChartPlatform provides platform) {
                        IndicatorPickerDialog(controller, controller.pineLibrary) {}
                    }
                }
            }
            val sections = onNodeWithTag("indicator-section-pine")
            sections.performClick().assertIsSelected()
            val nav = sections.fetchSemanticsNode().boundsInRoot
            val catalog = onNodeWithTag("indicator-catalog-results").fetchSemanticsNode().boundsInRoot
            assertTrue(if (stacked) nav.bottom <= catalog.top + 1f else nav.right <= catalog.left + 1f)
            onNodeWithTag("indicator-search").assertIsDisplayed()
            onNodeWithTag("indicator-pine-add-source").performTextReplacement("//@version=6\nindicator(\"Tablet\")\nplot(close)")
            onNodeWithTag("indicator-pine-add").performScrollTo().assertIsDisplayed().assertIsEnabled()
            onNodeWithTag("close-indicator-picker").assertIsDisplayed()
            assertTrue(controller.settings.value.indicators.isEmpty())
        }

    @Test fun narrowTabletKeepsEditorAboveCatalog() = picker(ChartPlatform.IOS, 640, 980, true)
    @Test fun shortTabletKeepsEditorActionsReachable() = picker(ChartPlatform.ANDROID, 1024, 328, false)
}
