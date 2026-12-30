package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class CopyWindowTest {
    private val broker = OfflineOrderBroker()
    private val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
        .apply { paused.value = true }
    private val windows = FakePanelWindows(660.dp)
    private val raised = mutableListOf<String>()
    private val host = object : PanelWindowHost by windows {
        override fun focusChart(id: String): Boolean {
            raised += id
            return id in windows.open
        }
    }
    private val groups = listOf("A", "B").map { name ->
        CopyGroup(name, "Group $name", CopyAccount("tdv", "L$name"),
            followers = listOf(CopyFollower(CopyAccount("rithmic", "C$name"))))
    }
    private val view = CopyView(groups = groups, accounts = groups.flatMap { g ->
        g.members().map { CopyChoice(it, it.account, false, true) }
    }, trialSetups = groups.associate { g -> g.id to CopyTrialSetup("NQH7", g.members().associateWith { 10 }) })
    private val dock = CopyDock(rail = { open, toggle -> CopyRailButton(open, 0, false, toggle) }, panel = { close ->
        CopyManager(view, close, { fail("save") }, { fail("pause") }, { fail("check") },
            setFollowerPaused = { _, _, _ -> fail("follower") }) { _, _ -> fail("group action") }
    })

    private fun ComposeUiTest.render() {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalPanelWindowHost provides host, LocalCopyDock provides dock) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.requiredSize(1440.dp, 786.dp)) { TradingScreen(runtime) }
                }
            }
        }
        onNodeWithTag("rail-copy").performScrollTo().performClick()
        onNodeWithTag("copy-warning-continue").performClick()
        onNodeWithTag("workspace-tab-copy").assertIsSelected()
    }

    @Test fun oneWindowKeepsTheSelectionAndTheRailRaisesItWithoutAnotherWarning() =
        runDesktopComposeUiTest(width = 1440, height = 1460) {
            render()
            val originalLayout = runtime.desktopLayout.preferences.value
            onNodeWithTag("copy-select-B").performClick()
            onNodeWithTag("copy-compare-MNQH7").performClick()
            onNodeWithTag("copy-section-2").performClick()
            onNodeWithTag("copy-execution-list").assertIsDisplayed()
            onNodeWithTag("detach-workspace-copy").performMouseInput { click() }
            onNodeWithTag("workspace-tab-copy").assertDoesNotExist()
            onNodeWithTag("desktop-copy").assertDoesNotExist()
            onNodeWithTag("workspace-tab-main").assertIsDisplayed()
            runOnIdle { assertTrue(dock.detached && !dock.selected) }
            onNodeWithTag("desktop-chart").assertIsDisplayed()
            onNodeWithTag("detached-copy").assertIsDisplayed()
            onNodeWithTag("copy-group-B").assertIsDisplayed()
            onNodeWithTag("copy-execution-list").assertIsDisplayed()
            onAllNodesWithTag("copy-manager").assertCountEquals(1)
            onNodeWithTag("rail-copy").performScrollTo().performClick()
            onNodeWithTag("copy-warning-message").assertDoesNotExist()
            runOnIdle {
                assertEquals(listOf(COPY_WINDOW), raised)
                assertEquals(setOf(COPY_WINDOW), windows.open.keys.toSet())
                assertEquals("MNQH7", dock.navigation.page?.symbol?.value)
                assertEquals(originalLayout, runtime.desktopLayout.preferences.value)
            }
            val bounds = WindowBounds(115f, 75f, 1112f, 740f)
            runOnIdle { windows.open.getValue(COPY_WINDOW).onBounds(bounds) }
            onNodeWithTag("dock-workspace-copy").performClick()
            onNodeWithTag("detached-copy").assertDoesNotExist()
            onNodeWithTag("workspace-tab-copy").assertIsSelected()
            onNodeWithTag("copy-group-B").assertIsDisplayed()
            onNodeWithTag("copy-execution-list").assertIsDisplayed()
            onNodeWithTag("detach-workspace-copy").performClick()
            runOnIdle {
                val window = windows.open.getValue(COPY_WINDOW)
                assertEquals(bounds, window.bounds)
                window.onClose()
            }
            onNodeWithTag("workspace-tab-copy").assertIsSelected()
            onNodeWithTag("close-workspace-copy").performClick()
            onNodeWithTag("desktop-chart").assertIsDisplayed()
            runOnIdle {
                assertTrue(windows.open.isEmpty())
                assertFalse(dock.opened)
                assertNull(dock.navigation.group)
                assertEquals(originalLayout.copy(windows = originalLayout.windows + (COPY_WINDOW to bounds)),
                    runtime.desktopLayout.preferences.value)
                assertTrue(broker.placed.isEmpty())
            }
        }

    @Test fun dragOutABackgroundCopyTabAndDockOnlyOverTheMainStrip() =
        runDesktopComposeUiTest(width = 1440, height = 1460) {
            render()
            onNodeWithTag("workspace-tab-main").performClick()
            onNodeWithTag("workspace-tab-copy").performMouseInput {
                moveTo(Offset(16f, height / 2f)); press()
                moveBy(Offset(0f, 8f)); moveBy(Offset(0f, 46f)); release()
            }
            onNodeWithTag("workspace-tab-main").assertIsDisplayed()
            runOnIdle { assertTrue(dock.detached && !dock.selected) }
            fun drag() = onNodeWithTag("drag-workspace-copy").performTouchInput {
                down(Offset(14f, 17f))
                repeat(4) { moveBy(Offset(0f, 18f)) }
                up()
            }
            drag()
            onNodeWithTag("detached-copy").assertIsDisplayed()
            runOnIdle { windows.dockAllowed = true }
            drag()
            onNodeWithTag("workspace-tab-copy").assertIsSelected()
            onNodeWithTag("detached-copy").assertDoesNotExist()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun unavailableHostAndTouchStripsDoNotOfferCopyPopout() =
        runDesktopComposeUiTest(width = 1160, height = 146) {
            setContent {
                TradingTheme {
                    Column {
                        for (touch in listOf(false, true)) {
                            WorkspaceTabStrip(listOf(WorkspaceTabData("main", "NQ", "", "", 0),
                                WorkspaceTabData(COPY_TAB, "", "", "", 0)), "main", {}, { fail("detach") }, {}, {},
                                canDetach = touch, touchSized = touch)
                        }
                    }
                }
            }
            onAllNodesWithTag("workspace-tab-copy").assertCountEquals(2)
            onNodeWithTag("detach-workspace-copy").assertDoesNotExist()
        }
}
