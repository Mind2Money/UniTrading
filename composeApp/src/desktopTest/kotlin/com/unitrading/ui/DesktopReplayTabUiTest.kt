package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowState
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.InterfaceGuide
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.OrderTagButtons
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopReplayTabUiTest {
    @get:Rule val compose = createComposeRule()
    private val broker = OfflineOrderBroker(replaySymbols = true)
    private val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply {
        paused.value = true
        replayHistoryArchive = broker.replayArchive
    }
    private val guard = ReplayExitGuard()
    private val slot = DesktopTitleBarSlot()
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun tap(tag: String) = node(tag).performClick()
    private fun clock() = node("replay-clock").fetchSemanticsNode().config[SemanticsProperties.Text].first().text
    private fun hasPosition() = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("replay-chart-main")))
        .fetchSemanticsNode().config[OrderTagButtons].keys.any { it.startsWith("平仓 ") }

    @Test fun setupStaysModalAndWindowsTabKeepsTheSessionUntilConfirmed() {
        runBlocking {
            InterfaceGuide.entries.forEach { assertTrue(runtime.tradingPreferences.finishGuide(it)) }
            assertTrue(runtime.tradingPreferences.setKeyboardTrading(true))
        }
        lateinit var frame: ComposeWindow
        compose.runOnIdle { frame = ComposeWindow() }
        val windowScope = object : FrameWindowScope { override val window = frame }
        val windows = FakePanelWindows(840.dp)
        val windowState = WindowState()
        var exited = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(.6f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                    LocalPanelWindowHost provides windows, LocalDesktopTitleBarSlot provides slot, LocalReplayExitGuard provides guard) {
                    Column(Modifier.requiredSize(1500.dp, 1000.dp).testTag("main-frame")) {
                        TradingTheme { with(windowScope) { WindowsTitleBar(slot, windowState, "UniTrading") {
                            guard.tab!!.requestClose { exited = true }
                        } } }
                        Box(Modifier.weight(1f).fillMaxWidth()) { TradingScreen(runtime) }
                    }
                }
            }
            node("open-historical-replay").performScrollTo().performClick()
            node("replay-setup").assert(!hasAnyAncestor(hasTestTag("main-frame")))
            node("workspace-tab-replay").assertDoesNotExist()
            node("replay-begin").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("replay-next").fetchSemanticsNodes().isNotEmpty() }
            node("replay-setup").assertDoesNotExist()
            node("historical-replay").assert(hasAnyAncestor(hasTestTag("main-frame"))).assertIsDisplayed()
            node("workspace-tab-replay").assert(hasAnyAncestor(hasTestTag("desktop-title-toolbar"))).assertTextContains("回放")
            assertEquals(REPLAY_TAB, slot.tabs?.selected)
            node("app-toolbar").assertDoesNotExist()
            // The initial label can equal the timestamp of the first revealed minute.
            tap("replay-next")
            val chart = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("replay-chart-main")))
            chart.requestFocus()
            val before = clock()
            node("main-frame").performKeyInput { pressKey(Key.Spacebar); pressKey(Key.W) }
            assertNotEquals(before, clock())
            assertTrue(broker.placed.isEmpty())
            tap("review-order")
            tap("replay-confirm-order")
            assertTrue(hasPosition())
            val out = File("../artifacts/desktop-tabs/replay-tab.png").also { it.parentFile.mkdirs() }
            ImageIO.write(node("main-frame").captureToImage().toAwtImage(), "png", out)
            tap("replay-play")
            tap("workspace-tab-main")
            node("historical-replay").assertDoesNotExist()
            node("app-toolbar").assertIsDisplayed()
            node("workspace-tab-replay").assertIsDisplayed()
            node("open-historical-replay").performScrollTo().performClick()
            node("replay-setup").assertDoesNotExist()
            node("replay-play").assertContentDescriptionEquals("播放")
            assertTrue(hasPosition())
            val pausedAt = clock()
            tap("detach-workspace-replay")
            node("fake-window-replay").assertExists()
            node("app-toolbar").assertIsDisplayed()
            compose.onNode(hasTestTag("replay-clock") and hasAnyAncestor(hasTestTag("fake-window-replay"))).assertExists()
            assertTrue(hasPosition())
            tap("dock-workspace-replay")
            node("fake-window-replay").assertDoesNotExist()
            assertEquals(pausedAt, clock())
            assertTrue(hasPosition())
            tap("workspace-tab-main")
            tap("workspace-tab-replay")
            assertEquals(pausedAt, clock())
            tap("window-close")
            node("confirm-close-replay").assertTextContains("退出 UniTrading")
            tap("cancel-close-replay")
            assertFalse(exited)
            tap("workspace-tab-main")
            tap("close-workspace-replay")
            node("confirm-close-replay").assertTextContains("关闭回放")
            tap("cancel-close-replay")
            assertTrue(hasPosition())
            assertEquals(pausedAt, clock())
            tap("replay-close")
            tap("confirm-close-replay")
            node("workspace-tab-replay").assertDoesNotExist()
            node("app-toolbar").assertIsDisplayed()
            assertNull(guard.tab)
            assertFalse(exited)
            assertEquals("main", slot.tabs?.selected)
            assertTrue(broker.placed.isEmpty())
        } finally { compose.runOnIdle { frame.dispose() } }
    }

    @Test fun closingUnstartedReplayReturnsToTheLastViewedChart() {
        val windows = FakePanelWindows(840.dp)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(.6f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalPanelWindowHost provides windows) {
                Box(Modifier.requiredSize(1500.dp, 1000.dp)) { TradingScreen(runtime) }
            }
        }
        node("open-historical-replay").performScrollTo().performClick()
        node("replay-begin").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("replay-next").fetchSemanticsNodes().isNotEmpty() }
        tap("chart-new-workspace")
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        node("chart-symbol").performClick()
        tap("symbol-option-@MNQ")
        tap("workspace-tab-replay")
        tap("close-workspace-replay")
        node("confirm-close-replay").assertDoesNotExist()
        node("workspace-tab-replay").assertDoesNotExist()
        node("chart-symbol").assertTextContains("@MNQ", substring = true)
        assertEquals(2, runtime.desktopWorkspaceCount.value)
    }
}
