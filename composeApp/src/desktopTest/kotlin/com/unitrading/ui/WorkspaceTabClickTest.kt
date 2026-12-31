package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WorkspaceTabClickTest {
    @Test fun sameSymbolSelectsOnFirstClickDespiteQuoteTicksAndSmallMouseMotion() =
        runDesktopComposeUiTest(width = 1400, height = 112) {
            val clicks = mutableListOf<String>()
            var selected by mutableStateOf("main")
            var live by mutableStateOf("28,065.50")
            val actions = mutableListOf<String>()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1.25f)) {
                    TradingTheme {
                        val tabs = listOf("main", "c1", FLOW_TAB).map {
                            WorkspaceTabData(it, "@MNQ", live, "-0.73%", -1)
                        }
                        WorkspaceTabStrip(tabs, selected, { selected = it; clicks += it },
                            { actions += "detach-$it" }, { actions += "close-$it" },
                            { actions += "reorder" }, Modifier.requiredSize(1080.dp, 40.dp),
                            titleBarStyle = true, replaySymbol = "@MNQ", communityOpen = true)
                    }
                }
            }
            val targets = listOf("c1", "main", "c1", FLOW_TAB, REPLAY_TAB, COMMUNITY_TAB, "main")
            for ((n, id) in targets.withIndex()) {
                val node = onNodeWithTag("workspace-tab-$id")
                node.performMouseInput { moveTo(Offset(width * .27f, height * .5f)); press() }
                runOnIdle { live = "28,06$n.25" }
                node.performMouseInput { moveBy(Offset(2f, -1f)); release() }
                runOnIdle {
                    assertEquals(targets.take(n + 1), clicks)
                    assertEquals(id, selected)
                    assertTrue(actions.isEmpty())
                }
            }
            for (button in listOf("close", "detach")) {
                onNodeWithTag("$button-workspace-c1").performMouseInput {
                    moveTo(center); press(); moveBy(Offset(-1f, 2f)); release()
                }
            }
            runOnIdle {
                assertEquals(targets, clicks)
                assertEquals(listOf("close-c1", "detach-c1"), actions)
            }
        }

    @Test fun deliberateDragReordersOrDetachesWithoutSwitchingTabs() =
        runDesktopComposeUiTest(width = 1000, height = 80) {
            val actions = mutableListOf<String>()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        val tabs = listOf("main", "c1", FLOW_TAB, COPY_TAB).map {
                            WorkspaceTabData(it, "@MNQ", "28,065.50", "-0.73%", -1)
                        }
                        WorkspaceTabStrip(tabs, "main", { actions += "select-$it" },
                            { actions += "detach-$it" }, { actions += "close-$it" },
                            { actions += it.joinToString() }, Modifier.requiredSize(960.dp, 40.dp),
                            titleBarStyle = true, replaySymbol = "@MNQ")
                    }
                }
            }
            val tab = onNodeWithTag("workspace-tab-c1")
            val right = tab.fetchSemanticsNode().boundsInRoot
            val left = onNodeWithTag("workspace-tab-main").fetchSemanticsNode().boundsInRoot
            val dx = left.center.x - right.center.x - 10f
            tab.performMouseInput {
                moveTo(center); press(); moveBy(Offset(-1f, 0f)); moveBy(Offset(dx / 2f, 0f))
                moveBy(Offset(dx / 2f, 0f)); release()
            }
            runOnIdle { assertEquals(listOf("c1, main"), actions) }
            for (id in listOf("c1", FLOW_TAB, REPLAY_TAB, COPY_TAB)) {
                onNodeWithTag("workspace-tab-$id").performMouseInput {
                    moveTo(Offset(width * .25f, height * .5f)); press()
                    moveBy(Offset(1f, 1f)); moveBy(Offset(0f, 43f)); release()
                }
                waitForIdle()
            }
            assertEquals(listOf("c1, main", "detach-c1", "detach-$FLOW_TAB", "detach-$REPLAY_TAB", "detach-$COPY_TAB"), actions)
        }
}
