package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import org.junit.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CommunityUiTest {
    @Test fun desktopOffersCommunityAndLayoutBesideStandardControls() =
        runDesktopComposeUiTest(width = 1680, height = 920) {
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(RiskFixture())).apply { paused.value = true }
            var accounts = 0
            var tab = ""
            val client = CommunityActions({ accounts++ }, { tab = it })
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalCommunity provides client) {
                    TradingScreen(runtime)
                }
            }
            onNodeWithTag("open-settings").assertExists()
            onNodeWithTag("open-community").performScrollTo().assertIsDisplayed().performClick()
            onNodeWithTag("chart-layout-settings").assertIsDisplayed().performClick()
            runOnIdle {
                assertEquals(1, accounts)
                assertEquals("main", tab)
                assertEquals(tab, runtime.desktopLayoutTarget?.invoke())
            }
        }

    @Test fun noCommunityBridgeLeavesTheOriginalToolbar() =
        runDesktopComposeUiTest(width = 1280, height = 850) {
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(RiskFixture())).apply { paused.value = true }
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP) { TradingScreen(runtime) }
            }
            onNodeWithTag("open-settings").assertExists()
            onNodeWithTag("open-community").assertDoesNotExist()
            onNodeWithTag("chart-layout-settings").assertDoesNotExist()
        }
}
