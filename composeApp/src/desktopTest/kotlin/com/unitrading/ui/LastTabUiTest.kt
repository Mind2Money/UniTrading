package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LastTabUiTest {
    @get:Rule val compose = createComposeRule()
    private val store = MemorySnapshotStore()
    private val broker = OfflineOrderBroker()
    private val runtime = newRuntime()
    private val windows = FakePanelWindows()
    private fun newRuntime() = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
    private fun render() {
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
            val current = runtime; val host = windows
            key(current, host) { CompositionLocalProvider(LocalPanelWindowHost provides host) {
                Box(Modifier.requiredSize(1500.dp, 1000.dp)) { TradingScreen(current) }
            } }
        } }
        compose.waitForIdle()
    }
    private fun layout(name: String) {
        compose.onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        compose.onNodeWithTag("chart-layout-$name").performClick()
        compose.waitForIdle()
    }
    @Test fun detachOnlyTabKeepsSplitChartAndPreventsClosingLastCopy() {
        render()
        layout("TWO_COLUMNS")
        compose.onNodeWithTag("close-workspace-main").assertDoesNotExist()
        compose.onNodeWithTag("detach-workspace-main").performClick()
        compose.waitUntil(10000) { "chart-main" in windows.open }
        compose.onNodeWithTag("split-cell-c1s1").assertExists()
        compose.onNodeWithTag("split-cell-split1").assertExists()
        compose.onNodeWithTag("close-workspace-c1").assertDoesNotExist()
        compose.onNodeWithTag("detach-workspace-c1").performClick()
        compose.waitUntil(10000) { "chart-c1" in windows.open }
        compose.onNodeWithTag("split-cell-c2s1").assertExists()
        compose.onNodeWithTag("close-workspace-c2").assertDoesNotExist()
        compose.runOnIdle { windows.open.getValue("chart-main").onClose() }
        compose.onNodeWithTag("workspace-tab-main").assertExists()
        compose.onNodeWithTag("close-workspace-c2").performClick()
        compose.onNodeWithTag("workspace-tab-c2").assertDoesNotExist()
    }
}
