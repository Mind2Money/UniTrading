package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import org.junit.Test
import java.awt.Insets
import java.awt.Rectangle
import java.awt.Robot
import java.awt.event.InputEvent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WindowsTitleBarUiTest {
    @Test fun nativeBoundsRespectTheWorkAreaAndAutoHideRevealEdge() {
        val screen = Rectangle(-2560, -300, 2560, 1440)
        for (insets in listOf(Insets(0, 0, 72, 0), Insets(70, 0, 0, 0), Insets(0, 80, 0, 0), Insets(0, 0, 0, 60))) {
            val work = requireNotNull(windowWorkArea(screen, insets))
            assertEquals(work, workAreaCorrection(screen, work, screen, false))
            assertEquals(null, workAreaCorrection(screen, work, work, false))
        }
        assertEquals(null, workAreaCorrection(screen, screen, screen, false))
        val reveal = Rectangle(-2559, -299, 2558, 1438)
        assertEquals(reveal, workAreaCorrection(screen, screen, screen, true))
        assertEquals(null, workAreaCorrection(screen, screen, reveal, true))
        assertEquals(null, workAreaCorrection(screen, Rectangle(), screen, false))
        assertEquals(null, workAreaCorrection(screen, Rectangle(0, 0, 1920, 1080), screen, false))
    }

    @Test fun fullscreenRestoresEachWindowOnlyAfterItsLastChartOrReplayExits() {
        SwingUtilities.invokeAndWait {
            val main = ComposeWindow().apply { isUndecorated = true }
            val detached = ComposeWindow().apply { isUndecorated = true }
            try {
                val mainState = WindowState()
                val childState = WindowState(placement = WindowPlacement.Maximized)
                val host = WindowsFullscreenHost(main, mainState)
                val leaveChart = host.enter()
                val leaveReplay = host.enter()
                val leaveChild = WindowsFullscreenHost(detached, childState).enter()
                val display = main.graphicsConfiguration
                assertEquals(windowWorkArea(display.bounds, main.toolkit.getScreenInsets(display)), main.maximizedBounds)
                leaveReplay()
                assertEquals(WindowPlacement.Maximized, mainState.placement)
                leaveChart()
                assertEquals(WindowPlacement.Floating, mainState.placement)
                assertEquals(null, main.maximizedBounds)
                leaveChild()
                assertEquals(WindowPlacement.Maximized, childState.placement)
                val leaveAgain = host.enter()
                setWorkAreaMaximized(main, mainState, false)
                leaveAgain()
                assertEquals(WindowPlacement.Floating, mainState.placement)
            } finally {
                main.dispose()
                detached.dispose()
            }
        }
    }

    @Test fun workAreaKeepsTaskbarsOnAnyEdgeAndSecondaryDisplayOrigins() {
        val screen = Rectangle(-1920, -120, 1920, 1080)
        assertEquals(Rectangle(-1920, -120, 1920, 1032), windowWorkArea(screen, Insets(0, 0, 48, 0)))
        assertEquals(Rectangle(-1920, -80, 1920, 1040), windowWorkArea(screen, Insets(40, 0, 0, 0)))
        assertEquals(Rectangle(-1848, -120, 1848, 1080), windowWorkArea(screen, Insets(0, 72, 0, 0)))
        assertEquals(Rectangle(-1920, -120, 1848, 1080), windowWorkArea(screen, Insets(0, 0, 0, 72)))
        assertEquals(Rectangle(1920, 0, 1536, 824),
            windowWorkArea(Rectangle(1920, 0, 1536, 864), Insets(0, 0, 40, 0)))
        assertEquals(screen, windowWorkArea(screen, Insets(0, 0, 0, 0)))
        assertEquals(null, windowWorkArea(screen, Insets(0, 0, 1080, 0)))
    }

    @Test fun titleDoubleClickRestoresWithoutMinimizingAndIgnoresDrags() = runDesktopComposeUiTest(width = 800, height = 100) {
        val state = WindowState()
        setContent {
            Box(Modifier.fillMaxSize().testTag("drag-area").titleDoubleClick {
                setWorkAreaMaximized(null, state, state.placement != WindowPlacement.Maximized)
            })
        }
        val area = onNodeWithTag("drag-area")
        area.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(50f, 0f))
            release()
            advanceEventTime(80)
            press()
            release()
        }
        runOnIdle { assertEquals(WindowPlacement.Floating, state.placement) }
        fun twice() = area.performMouseInput {
            advanceEventTime(800)
            moveTo(center)
            press()
            release()
            advanceEventTime(100)
            press()
            release()
        }
        twice()
        runOnIdle { assertEquals(WindowPlacement.Maximized, state.placement) }
        twice()
        runOnIdle {
            assertEquals(WindowPlacement.Floating, state.placement)
            assertTrue(!state.isMinimized)
        }
    }

    @Test fun windowButtonsMinimizeMaximizeRestoreAndRequestClose() = runDesktopComposeUiTest(width = 1100, height = 700) {
        lateinit var frame: ComposeWindow
        runOnIdle { frame = ComposeWindow().apply { isUndecorated = true } }
        val scope = object : FrameWindowScope { override val window: ComposeWindow = frame }
        val state = WindowState()
        val closed = mutableStateOf(false)
        try {
            setContent { TradingTheme { with(scope) { WindowsTitleBar(DesktopTitleBarSlot(), state, "UniTrading · 交易终端") { closed.value = true } } } }
            onNodeWithTag("window-minimize").performClick()
            assertTrue(state.isMinimized)
            onNodeWithTag("window-maximize").performClick()
            assertEquals(WindowPlacement.Maximized, state.placement)
            runOnIdle {
                val display = frame.graphicsConfiguration
                val reserved = frame.toolkit.getScreenInsets(display)
                assertEquals(windowWorkArea(display.bounds, reserved), frame.maximizedBounds)
            }
            onNodeWithTag("window-maximize").performClick()
            assertEquals(WindowPlacement.Floating, state.placement)
            runOnIdle { assertEquals(null, frame.maximizedBounds) }
            onNodeWithTag("window-close").performClick()
            assertTrue(closed.value)
        } finally { runOnIdle { frame.dispose() } }
    }

    @Test fun titleBarRespondsToNativeMouse() {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        val events = CopyOnWriteArrayList<String>()
        val ready = CountDownLatch(1)
        val slot = DesktopTitleBarSlot()
        val tabs = listOf(WorkspaceTabData("main", "A", "", "", 0), WorkspaceTabData("c1", "B", "", "", 0))
        val owner = Any()
        lateinit var frame: ComposeWindow
        SwingUtilities.invokeAndWait {
            slot.publish(owner, DesktopTitleTabs(tabs, "main", true, false),
                { events += "select:$it" }, { events += "detach:$it" }, { events += "close:$it" },
                { events += "order:${it.joinToString(",")}" })
            frame = ComposeWindow()
            val scope = object : FrameWindowScope { override val window: ComposeWindow = frame }
            frame.isUndecorated = true
            frame.setBounds(60, 60, 900, 500)
            frame.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme { with(scope) { WindowsTitleBar(slot, WindowState(), "") { } } }
                    SideEffect { ready.countDown() }
                }
            }
            frame.isVisible = true
            frame.toFront()
            frame.requestFocus()
        }
        try {
            assertTrue(ready.await(20, TimeUnit.SECONDS), "Native title row did not become ready")
            val robot = Robot().apply { autoDelay = 30 }
            robot.delay(500)
            val origin = frame.locationOnScreen
            // With a blank window title the first 150 dp tab begins at x=42; the second follows after 4 dp.
            val first = origin.x + 42
            val second = first + 154
            val y = origin.y + 20
            // Scan the second tab with real OS clicks to exercise its label and both icon hit targets.
            for (x in second + 5..second + 115 step 4) {
                robot.mouseMove(x, y)
                robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
                robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
                robot.waitForIdle()
            }
            assertTrue(events.contains("select:c1"), "The native window did not select its tab")
            assertTrue(events.contains("detach:c1"), "The native detach button did not receive a click")
            assertTrue(events.contains("close:c1"), "The native close button did not receive a click")
            robot.mouseMove(second + 12, y)
            robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
            robot.mouseMove(second - 60, y)
            robot.delay(80)
            robot.mouseMove(first + 10, y)
            robot.delay(80)
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
            robot.waitForIdle()
            assertTrue(events.contains("order:c1,main"), "The native window did not reorder the tabs")
            // Drag the title-row blank space between the tabs and window controls, not the tab itself.
            val before = frame.locationOnScreen
            robot.mouseMove(before.x + 650, before.y + 20)
            robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
            for (step in 1..12) { robot.mouseMove(before.x + 650 + step * 5, before.y + 20 + step * 3); robot.delay(20) }
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
            robot.waitForIdle()
            val after = frame.locationOnScreen
            assertTrue(after.x >= before.x + 30 && after.y >= before.y + 15, "Blank title-row drag must move the window: $before -> $after")
        } finally {
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }
}
