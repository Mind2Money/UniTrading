package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.DesktopAppearance
import com.unitrading.app.DesktopDensity
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.HelpProgress
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.UiLanguage
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CopyDockTest {
    private val appearance = mutableStateOf(DesktopAppearance())
    private val store = MemorySnapshotStore()
    private val controller = DesktopLayoutController(store)
    private val dock = CopyDock(
        rail = { open, toggle -> CopyRailButton(open, 0, false, toggle) },
        panel = { close -> TextButton(close, Modifier.testTag("close-copy")) {} },
    )

    private fun ComposeUiTest.render(tablet: Boolean = false) {
        val alerts = mutableStateOf(false)
        val community = CommunityActions({}, {})
        val help = WorkspaceHelpState(HelpProgress(MemorySnapshotStore()))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalCommunity provides community, LocalCopyDock provides dock, LocalDesktopUi provides appearance.value) {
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

    private fun ComposeUiTest.openCopy() {
        onNodeWithTag("rail-copy").assertIsOff().performScrollTo().performClick()
        onNodeWithTag("desktop-copy").assertDoesNotExist()
        onNodeWithTag("copy-warning-continue").assertIsDisplayed().performClick()
        onNodeWithTag("copy-warning-message").assertDoesNotExist()
    }

    @Test fun changingRailDensityAndHidingLabelsKeepsTheDockAndAccessibleActions() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            val saved = controller.preferences.value
            assertEquals(64f, bounds("desktop-panel-rail").width, 1f)
            openCopy()
            for (density in DesktopDensity.entries) {
                runOnIdle { appearance.value = DesktopAppearance(density = density) }
                assertEquals(density.railDp.toFloat(), bounds("desktop-panel-rail").width, 1f)
                onNodeWithTag("rail-copy").assertIsOn().assertTextContains("跟单")
                onNodeWithTag("desktop-copy").assertIsDisplayed()
            }
            runOnIdle { appearance.value = DesktopAppearance(iconsOnly = true) }
            assertEquals(48f, bounds("desktop-panel-rail").width, 1f)
            onNodeWithTag("rail-copy").assertContentDescriptionEquals("跟单").assertIsOn().performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("open-settings").assertContentDescriptionEquals("设置")
            assertEquals(saved, controller.preferences.value)
        }

    @Test fun veryShortRailScrollsToEveryFooterAction() =
        runDesktopComposeUiTest(width = 1000, height = 285) {
            controller.setOpen(com.unitrading.app.DesktopPanel.FUNDS, false)
            render()
            for (tag in listOf("open-alerts", "rail-copy", "open-settings", "rail-help", "reset-desktop-layout", "rail-funds", "rail-market"))
                onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }

    @Test fun warningPrecedesEveryOpenAndCancellingPreservesTheCurrentDock() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            onNodeWithTag("open-alerts").performClick()
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertIsDisplayed().assertTextEquals("Copy 仍在测试中，请勿使用实盘账户。")
            onNodeWithTag("copy-warning-cancel").performClick()
            onNodeWithTag("alerts").assertIsDisplayed()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            openCopy()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertIsDisplayed()
            onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Escape) }
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            openCopy()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
        }

    @Test fun onlyInactiveEntryNeedsTheRiskNoticeAndRefreshNeverOpensTheDock() =
        runDesktopComposeUiTest(width = 800, height = 520) {
            val count = mutableStateOf(0)
            var toggles = 0
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme { CopyRailButton(false, count.value, true) { toggles++ } }
                }
            }
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertIsDisplayed()
            runOnIdle { count.value = 2 }
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            runOnIdle { assertEquals(0, toggles) }
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            runOnIdle { assertEquals(1, toggles); count.value = 0 }
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-cancel").performClick()
            runOnIdle { assertEquals(1, toggles) }
        }

    @Test fun englishNoticeDoesNotAcceptAnAccidentalEnter() =
        runDesktopComposeUiTest(width = 800, height = 520) {
            var toggles = 0
            setContent {
                CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH,
                    LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme { CopyRailButton(false, 0, false) { toggles++ } }
                }
            }
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("copy-warning-message").assertTextContains("Do not use live accounts.", substring = true)
            onNodeWithTag("copy-warning-continue").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("copy-warning-cancel").assertTextEquals("Cancel").performClick()
            runOnIdle { assertEquals(0, toggles) }
        }

    @Test fun copyAndAlertsShareTheRightDockWithIndependentWidths() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            assertNotSame(AppIcons.Link, AppIcons.CopyTrading)
            val rail = bounds("desktop-panel-rail")
            val order = listOf("open-alerts", "open-community", "rail-copy", "open-settings", "rail-order-flow", "rail-help", "reset-desktop-layout")
            order.zipWithNext { before, after -> assertTrue(bounds(before).bottom <= bounds(after).top) }
            assertEquals(bounds("rail-copy-item").bottom, bounds("open-settings-item").top, 1f)
            assertTrue(rail.bottom - bounds("reset-desktop-layout-item").bottom < 16f)
            val saved = controller.preferences.value
            openCopy()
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
            onNodeWithTag("resize-sidebar").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(315f) }
            assertEquals(315f, bounds("alerts").width, 1f)
            openCopy()
            onNodeWithTag("alerts").assertDoesNotExist()
            assertEquals(460f, bounds("desktop-copy").width, 1f)
            onNodeWithTag("close-copy").performClick()
            onNodeWithTag("desktop-market").assertIsDisplayed()
            val resized = saved.copy(copyWidth = 460f, alertsWidth = 315f)
            assertEquals(resized, controller.preferences.value)
            waitUntil(timeoutMillis = 5000) { DesktopLayoutController(store).preferences.value == resized }
            openCopy()
            onNodeWithTag("open-community").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
        }

    @Test fun helpAndCopySwitchWithoutOpeningTwoDocks() =
        runDesktopComposeUiTest(width = 1440, height = 920) {
            render()
            val saved = controller.preferences.value
            openCopy()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
            onNodeWithTag("rail-help").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("help-center").assertIsDisplayed()
            openCopy()
            onNodeWithTag("help-center").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertIsDisplayed()
            assertEquals(saved, controller.preferences.value)
        }

    @Test fun narrowOverlayLeavesTheRailAndSettingsReachable() =
        runDesktopComposeUiTest(width = 800, height = 592) {
            render()
            onNodeWithTag("open-settings").assertIsDisplayed()
            assertEquals(bounds("rail-copy-item").bottom, bounds("open-settings-item").top, 1f)
            val settings = bounds("open-settings")
            openCopy()
            onNodeWithTag("desktop-sidebar").assertDoesNotExist()
            assertEquals(bounds("desktop-panel-rail").left, bounds("desktop-copy").right, 1f)
            assertTrue(bounds("desktop-chart").width >= 320f)
            onNodeWithTag("open-settings").assertIsDisplayed()
            assertEquals(settings, bounds("open-settings"))
            onNodeWithTag("rail-copy").performClick()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("rail-help").performScrollTo().assertIsDisplayed()
            onNodeWithTag("reset-desktop-layout").performScrollTo().assertIsDisplayed()
        }

    @Test fun tabletCannotShowCopyEvenWithADesktopProvider() =
        runDesktopComposeUiTest(width = 1280, height = 840) {
            render(tablet = true)
            onNodeWithTag("rail-copy").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            assertTrue(bounds("open-settings").top < bounds("open-community").top)
        }
}
