package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AnalyticsWorkspaceP1Test {
    private fun offlineRuntime() =
        TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }

    private fun ComposeUiTest.openAnalytics() {
        onNodeWithTag("rail-analytics").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithTag("desktop-analytics").assertIsDisplayed()
        onNodeWithTag("analytics-dashboard").assertIsDisplayed()
        onNodeWithTag("analytics-expand").assertIsDisplayed().assertHasClickAction()
        onNodeWithTag("analytics-tab-calendar").assertIsDisplayed().assertHasClickAction()
        onNodeWithTag("trading-chart").assertExists()
    }

    private fun ComposeUiTest.capturePanel(name: String) {
        val output = File("../artifacts/analytics-p1/$name.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onNodeWithTag("desktop-analytics").captureToImage().toAwtImage(), "png", output)
    }

    @Test fun desktopRailUsesSelectedAccountWithoutChangingTrades() =
        runDesktopComposeUiTest(width = 1600, height = 1000) {
            val runtime = offlineRuntime()
            val broker = runtime.registry.plugins.first()
            val account = broker.accounts.first()
            val session = broker.openSession(account.id)
            val before = session.state.value
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
                }
            }
            openAnalytics()
            onNodeWithTag("analytics-coverage").assertTextContains(account.name, substring = true)
            capturePanel("desktop-sidebar")
            onNodeWithTag("analytics-tab-calendar").performClick()
            onNodeWithTag("calendar-month").assertIsDisplayed()
            onNodeWithTag("close-desktop-analytics").performClick()
            onNodeWithTag("analytics-dashboard").assertDoesNotExist()
            val after = session.state.value
            assertEquals(before.positions, after.positions)
            assertEquals(before.orders, after.orders)
            assertEquals(before.trades, after.trades)
        }

    @Test fun androidTabletUsesTheSameAnalysisEntryInDockAndPortraitDrawer() =
        runDesktopComposeUiTest(width = 1080, height = 1080) {
            val runtime = offlineRuntime()
            val portrait = mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    val width = if (portrait.value) 760.dp else 1080.dp
                    val height = if (portrait.value) 1080.dp else 760.dp
                    Box(Modifier.requiredSize(width, height)) { TradingScreen(runtime) }
                }
            }
            openAnalytics()
            onNodeWithTag("tablet-drawer").assertDoesNotExist()
            capturePanel("tablet-landscape")
            onNodeWithTag("close-desktop-analytics").performClick()
            runOnIdle { portrait.value = true }
            waitForIdle()
            openAnalytics()
            onNodeWithTag("tablet-drawer").assertIsDisplayed()
            onNodeWithTag("analytics-tab-calendar").performClick()
            onNodeWithTag("calendar-month").assertIsDisplayed()
            capturePanel("tablet-portrait-calendar")
            onNodeWithTag("close-desktop-analytics").performClick()
            onNodeWithTag("tablet-drawer").assertDoesNotExist()
        }

    @Test fun androidPhoneKeepsItsExistingAccountAnalytics() =
        runDesktopComposeUiTest(width = 412, height = 860) {
            val runtime = offlineRuntime()
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    Box(Modifier.requiredSize(412.dp, 860.dp)) { TradingScreen(runtime) }
                }
            }
            onNodeWithTag("rail-analytics").assertDoesNotExist()
            onNodeWithTag("nav-4").performClick()
            onNodeWithTag("account-tab-2").performClick()
            onNodeWithTag("account-analytics").assertIsDisplayed()
            onNodeWithTag("analytics-dashboard").assertDoesNotExist()
            onNodeWithTag("analytics-expand").assertDoesNotExist()
        }
}
