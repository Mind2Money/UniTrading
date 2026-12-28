package com.unitrading.ui

import androidx.compose.foundation.layout.*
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
class TabletTabStripTest {
    private fun check(width: Int, n: Int) = runDesktopComposeUiTest(width = width, height = 600) {
        var selected by mutableStateOf("0")
        var added = 0
        var detached = 0
        var reordered = 0
        var closed = ""
        val tabs = (0 until n).map { WorkspaceTabData(it.toString(), "@MES$it", "1,234.56", "+0.1%", 1) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                WorkspaceTabStrip(tabs, selected, { selected = it }, {detached++}, {closed = it}, {reordered++},
                    Modifier.width((width - 240).dp).height(44.dp), canDetach = true, touchSized = true, onAdd = { added++ }, titleBarStyle = true)
            }
        }
        val first = onNodeWithTag("workspace-tab-0")
        val second = onNodeWithTag("workspace-tab-1")
        onNodeWithTag("detach-workspace-0").assertDoesNotExist()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        assertEquals(1, added)
        first.assertIsDisplayed().performTouchInput { swipe(center, center + Offset(0f, 80f)) }
        assertEquals(0, detached)
        second.performClick()
        assertEquals("1", selected)
        if (width >= 950) onNodeWithTag("workspace-price-1", useUnmergedTree=true).assertExists()
        else onNodeWithTag("workspace-price-1", useUnmergedTree=true).assertDoesNotExist()
        if (width >= 1240) onNodeWithTag("workspace-change-1", useUnmergedTree=true).assertExists()
        else onNodeWithTag("workspace-change-1", useUnmergedTree=true).assertDoesNotExist()
        onNodeWithTag("close-workspace-1").performClick()
        assertEquals("1", closed)
        val delta = first.fetchSemanticsNode().boundsInRoot.center.x - second.fetchSemanticsNode().boundsInRoot.center.x - 26f
        second.performTouchInput { swipe(center, center + Offset(delta, 0f), durationMillis = 400) }
        waitForIdle()
        if (n>2) {
            assertEquals(0, reordered)
            assertTrue(first.fetchSemanticsNode().boundsInRoot.width < 70f)
            runOnIdle { selected = (n-1).toString() }
            onNodeWithTag("workspace-tab-${n-1}").assertIsDisplayed()
        } else assertEquals(1, reordered)
        onNodeWithTag("chart-new-workspace").assertIsDisplayed()
    }
    @Test fun portrait() = check(800, 10)
    @Test fun medium() = check(1024, 10)
    @Test fun wide() = check(1440, 2)
}
