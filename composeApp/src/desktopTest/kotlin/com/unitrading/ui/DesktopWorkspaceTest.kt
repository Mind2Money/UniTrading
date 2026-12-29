package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.DesktopOrderMode
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.DesktopLayoutPreferences
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

class DesktopWorkspaceTest {
    @get:Rule val compose = createComposeRule()
    private val store = MemorySnapshotStore()
    private val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
    private var width by mutableStateOf(1500.dp)
    private var height by mutableStateOf(1000.dp)

    private fun render() {
        // This suite checks that a floating ticket never resizes the plot. New profiles default to docked.
        runBlocking { assertTrue(runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING)) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) {
            Box(Modifier.requiredSize(width, height)) { TradingScreen(runtime) }
        } }
        if (compose.onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText("跳过").performClick()
    }
    private fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    private fun drag(tag: String, delta: Offset) = compose.onNodeWithTag(tag).performTouchInput { swipe(center, center + delta) }
    private fun awaitSaved() = compose.waitUntil(5_000) {
        DesktopLayoutController(store).preferences.value == runtime.desktopLayout.preferences.value
    }

    /** The expanded terminal uses its tabs in place of the redundant title and counts. */
    @Test fun terminalUsesOneBarWhileMarketKeepsItsTitle() {
        render()
        mapOf("行情" to "desktop-sidebar").forEach { (title, panel) ->
            val node = compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag(panel)) and isHeading(), useUnmergedTree = true).fetchSemanticsNode()
            val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
            assertEquals(16.sp, layout.layoutInput.style.fontSize, title)
            assertEquals(16f * .6f, node.boundsInRoot.left - bounds(panel).left, .6f, "$title starts at the shared inset")
        }
        compose.onNode(hasText("交易") and hasAnyAncestor(hasTestTag("desktop-terminal")) and isHeading(), useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("desktop-trade-tab-POSITIONS").assertIsSelected()
        assertEquals(bounds("desktop-terminal").top, bounds("desktop-terminal-bar").top, 1f)
        assertTrue(bounds("desktop-terminal-bar").height >= PANEL_BAR * .6f - .5f)
        assertTrue(bounds("desktop-market-minimize").bottom <= bounds("desktop-sidebar").top + PANEL_BAR * .6f + .5f, "The fold button sits in the title row")
    }

    @Test fun everyDividerResizesItsPanelAndPersistsWithoutTrading() {
        render()
        val plugin = runtime.registry.plugins.first()
        val session = plugin.openSession(plugin.accounts.first().id)
        val account = session.state.value
        val sidebar = bounds("desktop-sidebar").width
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
        val terminal = bounds("desktop-terminal").height
        drag("resize-sidebar", Offset(-54f, 0f))
        assertTrue(bounds("desktop-sidebar").width > sidebar + 30f)
        compose.onNodeWithTag("resize-order").assertDoesNotExist()
        drag("resize-terminal", Offset(0f, -54f))
        assertTrue(bounds("desktop-terminal").height > terminal + 30f)
        assertTrue(bounds("desktop-chart").width >= 320f * .6f - 1f)
        awaitSaved()
        assertEquals(account, session.state.value)
        val target = File("../artifacts/desktop-panels-resized.png")
        target.parentFile.mkdirs()
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", target)
        compose.onNodeWithTag("reset-desktop-layout").performClick()
        compose.onNodeWithTag("confirm-reset-desktop-layout").performClick()
        assertEquals(DesktopLayoutPreferences(), runtime.desktopLayout.preferences.value)
        awaitSaved()
        assertEquals(sidebar, bounds("desktop-sidebar").width)
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
    }

    @Test fun panelsFollowTradingViewsArrangement() {
        render()
        val chart = bounds("desktop-chart")
        val terminal = bounds("desktop-terminal")
        compose.onNodeWithTag("rail-order").performClick()
        val order = bounds("desktop-order")
        val sidebar = bounds("desktop-sidebar")
        val rail = bounds("desktop-panel-rail")
        assertTrue(terminal.top >= chart.bottom, "The trade list sits under the chart")
        assertEquals(chart.left, terminal.left)
        assertEquals(chart.right, terminal.right, "and only as wide as the chart")
        assertTrue(chart.right <= sidebar.left && sidebar.right <= rail.left)
        assertTrue(order.overlaps(chart), "The floating order must overlay the chart")
        assertEquals(chart,bounds("desktop-chart"))
        assertEquals(terminal.bottom, sidebar.bottom)
        compose.onNodeWithTag("quick-account-picker").assertExists()
        assertTrue(bounds("desktop-market-minimize").right > sidebar.center.x, "Its fold button is in the panel's top right corner")
        val target = File("../artifacts/desktop-panels-open.png")
        target.parentFile.mkdirs()
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", target)
    }

    private fun assertFolds(toggle: String, gone: String, chartGrows: (androidx.compose.ui.geometry.Rect, androidx.compose.ui.geometry.Rect) -> Boolean) {
        val before = bounds("desktop-chart")
        compose.onNodeWithTag(toggle).performClick()
        compose.onNodeWithTag(gone).assertDoesNotExist()
        assertTrue(chartGrows(before, bounds("desktop-chart")), "$toggle gives the chart its room")
    }

    @Test fun eachPanelFoldsFromTheIconColumnAndItsOwnButton() {
        render()
        val wider = { a: androidx.compose.ui.geometry.Rect, b: androidx.compose.ui.geometry.Rect -> b.width > a.width }
        val taller = { a: androidx.compose.ui.geometry.Rect, b: androidx.compose.ui.geometry.Rect -> b.height > a.height }
        assertFolds("rail-market", "desktop-sidebar", wider)
        compose.onNodeWithTag("rail-market").performClick()
        compose.onNodeWithTag("desktop-sidebar").assertExists()
        assertFolds("desktop-market-minimize", "desktop-sidebar", wider)
        val stable = { a: androidx.compose.ui.geometry.Rect, b: androidx.compose.ui.geometry.Rect -> a == b }
        for (close in listOf("rail-order", "fullscreen-ticket-close")) {
            compose.onNodeWithTag("rail-order").performClick()
            compose.onNodeWithTag("desktop-order").assertExists()
            assertFolds(close, "desktop-order", stable)
        }
        assertFolds("rail-terminal", "trade-terminal", taller)
        compose.onNodeWithTag("desktop-terminal-bar").assertExists()
        compose.onNodeWithTag("resize-terminal").assertDoesNotExist()
        compose.onNodeWithTag("desktop-terminal-toggle").performClick()
        compose.onNodeWithTag("trade-terminal").assertExists()
        assertFolds("desktop-terminal-toggle", "trade-terminal", taller)
        awaitSaved()
        val saved = DesktopLayoutController(store).preferences.value
        assertFalse(saved.marketOpen || saved.terminalOpen)
        assertEquals(DesktopLayoutPreferences().orderOpen, saved.orderOpen)
        val target = File("../artifacts/desktop-panels-folded.png")
        target.parentFile.mkdirs()
        ImageIO.write(compose.onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", target)
        compose.onNodeWithTag("reset-desktop-layout").performClick()
        compose.onNodeWithTag("confirm-reset-desktop-layout").performClick()
        compose.onNodeWithTag("desktop-sidebar").assertExists()
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
        compose.onNodeWithTag("trade-terminal").assertExists()
    }

    @Test fun theLegendOpensAFloatingOrderAndNarrowWindowsKeepTheSwitch() {
        render()
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
        compose.onNodeWithTag("legend-buy").performClick()
        compose.onNodeWithTag("desktop-order").assertExists()
        compose.runOnIdle { width = 1000.dp }
        compose.onNodeWithTag("rail-order").assertExists()
        compose.onNodeWithTag("rail-market").assertExists()
    }

    @Test fun windowResizingAndMobileModeDoNotDestroyPreferredDimensions() {
        val custom = DesktopLayoutPreferences(400f, 480f, 340f)
        runtime.desktopLayout.update(custom)
        render()
        compose.onNodeWithTag("rail-order").performClick()
        val original = bounds("desktop-order").width
        compose.runOnIdle { width = 1240.dp; height = 700.dp }
        assertTrue(bounds("desktop-chart").width >= 320f * .6f - 1f)
        assertEquals(custom, runtime.desktopLayout.preferences.value)
        compose.runOnIdle { width = 1000.dp }
        compose.onNodeWithTag("resize-order").assertDoesNotExist()
        compose.onNodeWithTag("open-order").assertExists()
        compose.runOnIdle { width = 500.dp }
        compose.onNodeWithTag("desktop-workspace").assertDoesNotExist()
        compose.onNodeWithTag("mobile-navigation").assertExists()
        compose.runOnIdle { width = 1500.dp; height = 1000.dp }
        compose.onNodeWithTag("rail-order").performClick()
        assertEquals(original, bounds("desktop-order").width)
        assertEquals(custom, runtime.desktopLayout.preferences.value)
    }

    @Test fun keyboardAndDoubleClickAdjustAndResetTheFocusedDivider() {
        render()
        val handle = compose.onNodeWithTag("resize-sidebar")
        handle.performTouchInput { click() }
        handle.performKeyInput { keyDown(Key.DirectionLeft); keyUp(Key.DirectionLeft) }
        assertEquals(DesktopLayoutPreferences().sidebarWidth + 8f, runtime.desktopLayout.preferences.value.sidebarWidth)
        awaitSaved()
        handle.performTouchInput { doubleClick() }
        assertEquals(DesktopLayoutPreferences().sidebarWidth, runtime.desktopLayout.preferences.value.sidebarWidth)
        awaitSaved()
    }
}
