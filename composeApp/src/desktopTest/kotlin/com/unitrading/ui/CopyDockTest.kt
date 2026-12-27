package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.HelpProgress
import com.unitrading.app.MemorySnapshotStore
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CopyDockTest {
    private val controller = DesktopLayoutController(MemorySnapshotStore())
    private val dock = CopyDock(
        rail = { open, toggle -> RailToggle(AppIcons.CopyTrading, "跟单", "rail-copy", open, onToggle = toggle) },
        panel = { close -> TextButton(close, Modifier.testTag("close-copy")) {} },
    )

    private fun ComposeUiTest.render(tablet: Boolean = false) {
        val alerts = mutableStateOf(false)
        val community = CommunityActions({}, {})
        val help = WorkspaceHelpState(HelpProgress(MemorySnapshotStore()))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalCommunity provides community, LocalCopyDock provides dock) {
                TradingTheme {
                    DesktopWorkspace(controller, true, Modifier.fillMaxSize(), tablet = tablet, help = help,
                        market = { m, _ -> Box(m) }, chart = { Box(it) }, order = { m, _ -> Box(m) },
                        terminal = { Box(it) }, analytics = { m, _ -> Box(m) }, orderFlow = { Box(it) },
                        onNewChartWindow = {}, onResetLayout = {}, onOpenSettings = {},
                        alertsOpen = alerts.value, onOpenAlerts = { alerts.value = !alerts.value },
                        alerts = { Box(it.testTag("alerts")) })
                }
            }
        }
    }

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    @Test fun copyAndAlertsShareTheRightDockWithIndependentWidths() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            assertNotSame(AppIcons.Link, AppIcons.CopyTrading)
            val rail = bounds("desktop-panel-rail")
            val order = listOf("open-alerts", "open-community", "rail-copy", "rail-order-flow", "reset-desktop-layout", "open-settings")
            order.zipWithNext { before, after -> assertTrue(bounds(before).bottom <= bounds(after).top) }
            assertTrue(rail.bottom - bounds("open-settings-item").bottom < 16f)
            val saved = controller.preferences.value
            onNodeWithTag("rail-copy").assertIsOff().performClick()
            onNodeWithTag("rail-copy").assertIsOn()
            onNodeWithTag("desktop-market").assertDoesNotExist()
            val panel = bounds("desktop-copy")
            assertEquals(rail.left, panel.right, 1f)
            assertEquals(rail.height, panel.height, 1f)
            assertTrue(panel.left >= bounds("desktop-order").right)
            onNodeWithTag("resize-sidebar").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(460f) }
            assertEquals(460f, bounds("desktop-copy").width, 1f)
            onNodeWithTag("open-alerts").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            assertEquals(380f, bounds("alerts").width, 1f)
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("alerts").assertDoesNotExist()
            assertEquals(460f, bounds("desktop-copy").width, 1f)
            onNodeWithTag("close-copy").performClick()
            onNodeWithTag("desktop-market").assertIsDisplayed()
            assertEquals(saved, controller.preferences.value)
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("open-community").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
        }

    @Test fun helpAndCopySwitchWithoutOpeningTwoDocks() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            val saved = controller.preferences.value
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
            onNodeWithTag("rail-help").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("help-center").assertIsDisplayed()
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("help-center").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
            assertEquals(saved, controller.preferences.value)
        }

    @Test fun narrowOverlayLeavesTheRailAndSettingsReachable() =
        runDesktopComposeUiTest(width = 800, height = 592) {
            render()
            val settings = bounds("open-settings")
            onNodeWithTag("rail-copy").performScrollTo().performClick()
            onNodeWithTag("desktop-sidebar").assertDoesNotExist()
            assertEquals(bounds("desktop-panel-rail").left, bounds("desktop-copy").right, 1f)
            assertTrue(bounds("desktop-chart").width >= 320f)
            onNodeWithTag("open-settings").assertIsDisplayed()
            assertEquals(settings, bounds("open-settings"))
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
        }

    @Test fun tabletCannotShowCopyEvenWithADesktopProvider() =
        runDesktopComposeUiTest(width = 1280, height = 840) {
            render(tablet = true)
            onNodeWithTag("rail-copy").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            assertTrue(bounds("open-settings").top < bounds("open-community").top)
        }
}
