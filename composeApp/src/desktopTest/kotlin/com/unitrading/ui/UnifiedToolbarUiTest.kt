package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.DesktopPanel
import com.unitrading.app.TradingRuntime
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UnifiedToolbarUiTest {
    private fun screenshotTest(width: Int, height: Int, platform: ChartPlatform, name: String) =
        runDesktopComposeUiTest(width = width, height = height) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
            runtime.desktopLayout.setOpen(DesktopPanel.ORDER, false)
            runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
            if (platform != ChartPlatform.DESKTOP) runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                    Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
                }
            }
            onNodeWithTag("app-toolbar").assertIsDisplayed()
            onAllNodesWithTag("chart-toolbar").assertCountEquals(1)
            onAllNodesWithTag("open-alerts").assertCountEquals(1)
            val bell = onNode(hasTestTag("open-alerts") and hasAnyAncestor(hasTestTag("desktop-panel-rail")))
            bell.performScrollTo().assertIsDisplayed()
            val centerY = bell.fetchSemanticsNode().boundsInRoot.center.y
            assertTrue(centerY > onNodeWithTag("rail-analytics").fetchSemanticsNode().boundsInRoot.center.y)
            assertTrue(centerY < onNodeWithTag("open-settings").fetchSemanticsNode().boundsInRoot.center.y)
            bell.performClick()
            onNodeWithTag("alert-center").assertIsDisplayed()
            onNodeWithTag("alert-close").performClick()
            val header = onNodeWithTag("app-toolbar").fetchSemanticsNode().boundsInRoot
            val chartBar = onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot
            assertTrue(chartBar.top >= header.top && chartBar.bottom <= header.bottom + 1f)
            val tablet = platform != ChartPlatform.DESKTOP
            val accountRow = if (tablet) onNodeWithTag("tablet-workspace-header").fetchSemanticsNode().boundsInRoot else header
            val loginControl = onNodeWithTag(if (tablet) "tablet-account-toggle" else "quick-account-picker")
            val login = loginControl.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(login.top >= accountRow.top && login.bottom <= accountRow.bottom + 1f)
            if (tablet) loginControl.performClick()
            if (tablet) onNodeWithTag("quick-login-picker").assertIsDisplayed()
            else onNodeWithTag("quick-login-picker").assertDoesNotExist()
            onNodeWithTag("quick-account-picker").assertIsDisplayed()
            onNodeWithTag("quick-account-picker").performClick()
            onNodeWithTag("quick-account-${runtime.registry.plugins.first().accounts.first().id}").performClick()
            onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
            onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
            onAllNodesWithTag("trading-chart").assertCountEquals(2)
            waitForIdle()
            val file = File("../artifacts/unified-toolbar/$name.png").also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", file)
        }

    @Test fun androidTabletUsesOneRow() = screenshotTest(1440, 900, ChartPlatform.ANDROID, "android-tablet-preview")
    @Test fun ipadUsesOneRow() = screenshotTest(1024, 768, ChartPlatform.IOS, "ipad-preview")
    @Test fun desktopUsesOneRow() = screenshotTest(1600, 900, ChartPlatform.DESKTOP, "desktop-preview")

    @Test fun phoneBellOpensTheEditorNextToTheSymbolWithoutASidebar() = runDesktopComposeUiTest(width = 320, height = 640) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(320.dp, 640.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("desktop-panel-rail").assertDoesNotExist()
        val symbol = onNodeWithTag("chart-symbol").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val bell = onNodeWithTag("open-alerts").assertIsDisplayed()
        val bellBounds = bell.fetchSemanticsNode().boundsInRoot
        assertTrue(bellBounds.left >= symbol.right)
        val menu = onNodeWithTag("interval-menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(menu.left >= bellBounds.right && menu.width >= 24f)
        bell.performClick()
        onNodeWithTag("alert-new").performClick()
        onNodeWithTag("alert-editor-columns").assertDoesNotExist()
        onNodeWithTag("alert-name").assertIsDisplayed()
        onNodeWithTag("alert-message").performScrollTo().assertIsDisplayed()
        onNodeWithTag("alert-save").assertIsDisplayed()
        onNodeWithTag("alert-configure").performScrollTo().performClick()
        onNodeWithTag("channel-type").assertIsDisplayed()
        onNodeWithTag("channel-smtp-host").assertIsDisplayed()
    }

    @Test fun landscapePhoneKeepsItsExistingAccountBar() = runDesktopComposeUiTest(width = 840, height = 400) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(840.dp, 400.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("app-toolbar").assertDoesNotExist()
        onNodeWithTag("quick-account-picker").assertIsDisplayed()
        onNodeWithTag("open-alerts").assertIsDisplayed().performClick()
        onNodeWithTag("alert-new").assertIsDisplayed().performClick()
        onNodeWithTag("alert-save").assertIsDisplayed()
    }
}
