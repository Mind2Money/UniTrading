package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.OrderTagButtons
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileChartControlsUiTest {
    @Test fun landscapeAccountsCanBeReachedFromTheSideRail() = runDesktopComposeUiTest(width = 800, height = 550) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(800.dp, 550.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("phone-landscape-rail").assertIsDisplayed()
        onNodeWithTag("quick-account-picker").assertDoesNotExist()
        onNodeWithTag("expand-chart-accounts").assertIsDisplayed().performClick()
        onNodeWithTag("quick-account-picker").assertIsDisplayed()
    }

    @Test fun collapsedAccountControlStaysReachableWhenThePhoneRotates() = runDesktopComposeUiTest(width = 900, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        var landscape by mutableStateOf(false)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f, 1.15f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(if (landscape) Modifier.requiredSize(900.dp, 420.dp) else Modifier.requiredSize(420.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("collapse-chart-accounts").performClick()
        runOnIdle { landscape = true }
        onNodeWithTag("expand-chart-accounts").assertIsDisplayed().performClick()
        onNodeWithTag("quick-account-picker").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun foldingAccountsReturnsChartSpaceAndRestoresTheSameSelection() = runDesktopComposeUiTest(width = 420, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(420.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("quick-login-picker").assertIsDisplayed()
        onNodeWithTag("quick-account-picker").assertTextContains("离线测试账户", substring = true)
        val folder = File("../artifacts/mobile-chart-controls").also { it.mkdirs() }
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "accounts-expanded.png"))
        val before = onNodeWithTag("trading-chart").fetchSemanticsNode().size.height
        onNodeWithTag("collapse-chart-accounts").assertContentDescriptionEquals("收起账户栏").performClick()
        onNodeWithTag("expand-chart-accounts").assertContentDescriptionEquals("展开账户栏").assertIsDisplayed()
        onNodeWithTag("quick-account-picker").assertDoesNotExist()
        val after = onNodeWithTag("trading-chart").fetchSemanticsNode().size.height
        assertTrue(after >= before + 45, "Collapsing the bar must give its height back to the chart")
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "accounts-collapsed.png"))
        onNodeWithTag("open-order").performClick()
        onNodeWithTag("order-panel").assertExists()
        mainClock.autoAdvance = false
        onNodeWithTag("minimize-order").performClick()
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("minimized-order").assertIsDisplayed()
        onNodeWithTag("close-order").performClick()
        mainClock.advanceTimeBy(1000)
        mainClock.autoAdvance = true
        onNodeWithTag("expand-chart-accounts").assertExists()
        onNodeWithTag("nav-0").performClick()
        onNodeWithTag("quick-account-picker").assertIsDisplayed()
        onNodeWithTag("nav-1").performClick()
        onNodeWithTag("expand-chart-accounts").performClick()
        onNodeWithTag("quick-account-picker").assertTextContains("离线测试账户", substring = true)
        onNodeWithTag("collapse-chart-accounts").assertExists()
        assertTrue(broker.placed.isEmpty())
    }

    private fun verifyPhoneMenu(platform: ChartPlatform, mouse: Boolean) = runDesktopComposeUiTest(width = 420, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
            Box(Modifier.requiredSize(420.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        val chart = onNodeWithTag("trading-chart")
        val rect = chart.fetchSemanticsNode().size
        val at = Offset(rect.width * .7f, rect.height * .65f)
        if (mouse) chart.performMouseInput { moveTo(at); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        else chart.performTouchInput { longClick(at) }
        onNodeWithTag("phone-plot-menu").assertExists()
        onNodeWithTag("plot-reset").assertExists()
        onNodeWithTag("plot-menu-BUY-MARKET").assertExists()
        onNodeWithTag("plot-menu-SELL-MARKET").assertExists()
        onNodeWithTag("plot-menu-BUY-LIMIT").assertExists()
        // At this point below the quote only the mouse menu filters out the crossing limit.
        if (mouse) onNodeWithTag("plot-menu-SELL-LIMIT").assertDoesNotExist()
        else onNodeWithTag("plot-menu-SELL-LIMIT").assertExists()
        onNodeWithTag("plot-objects").assertDoesNotExist()
        onNodeWithTag("plot-templates").assertDoesNotExist()
        onNodeWithTag("plot-remove-drawings").assertExists()
        onNodeWithTag("plot-settings").assertDoesNotExist()
        onNodeWithTag("plot-remove-indicators").assertDoesNotExist()
        onNodeWithTag("plot-open-order").assertDoesNotExist()
        val market = onNodeWithTag("plot-menu-BUY-MARKET").fetchSemanticsNode().boundsInRoot
        assertTrue(market.height <= 50f, "Phone menu rows should be compact")
        assertTrue(market.height in 38f..40f, "Single-line phone action height: $market")
        val sell = onNodeWithTag("plot-menu-SELL-MARKET").fetchSemanticsNode().boundsInRoot
        assertTrue(sell.top - market.bottom in 0f..1f, "Market action targets must meet without overlap")
        onNode(hasText(if (mouse) "重置图表视图" else "重置视图") and hasAnyAncestor(hasTestTag("plot-reset")), useUnmergedTree = true).assertMenuFontSize(12.sp)
        onNode(hasText("买入市价", substring = true) and hasAnyAncestor(hasTestTag("plot-menu-BUY-MARKET")), useUnmergedTree = true).assertMenuFontSize(12.sp)
        onNode(hasText("个绘图", substring = true) and hasAnyAncestor(hasTestTag("plot-remove-drawings")), useUnmergedTree = true).assertMenuFontSize(12.sp)
        if (platform == ChartPlatform.ANDROID && !mouse) {
            val folder = File("../artifacts/mobile-chart-controls").also { it.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(folder, "phone-context-menu.png"))
        }
        onNodeWithTag("plot-menu-BUY-LIMIT").performClick()
        assertTrue(chart.fetchSemanticsNode().config[OrderTagButtons].containsKey("提交买入订单"))
        assertTrue(broker.placed.isEmpty(), "A menu selection must only prepare a draft")
    }

    @Test fun androidLongPressUsesTheCompactMenu() = verifyPhoneMenu(ChartPlatform.ANDROID, mouse = false)
    @Test fun iosLongPressUsesTheCompactMenu() = verifyPhoneMenu(ChartPlatform.IOS, mouse = false)
    @Test fun phoneMouseRightClickUsesTheSameCompactMenu() = verifyPhoneMenu(ChartPlatform.ANDROID, mouse = true)

    private fun verifyReplayPhoneMenu(platform: ChartPlatform) = runDesktopComposeUiTest(width = 420, height = 900) {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..100).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
            TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                bars, emptyList()), phone = true) {} }
        } }
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-order-collapse").performClick()
        val chart = onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performTouchInput { longClick(Offset(size.width * .6f, size.height * .6f)) }
        onNodeWithTag("phone-plot-menu").assertExists()
        onNode(hasText("重置视图") and hasAnyAncestor(hasTestTag("plot-reset")), useUnmergedTree = true).assertMenuFontSize(12.sp)
        onNode(hasText("买入市价", substring = true) and hasAnyAncestor(hasTestTag("plot-menu-BUY-MARKET")), useUnmergedTree = true).assertMenuFontSize(12.sp)
        assertTrue(onNodeWithTag("phone-plot-menu").fetchSemanticsNode().boundsInRoot.width <= 280f)
        onNodeWithTag("plot-menu-BUY-MARKET").performClick()
        onNodeWithTag("replay-order-ticket").assertExists()
    }

    @Test fun androidPhoneReplayUsesTheCompactMenu() = verifyReplayPhoneMenu(ChartPlatform.ANDROID)
    @Test fun iosPhoneReplayUsesTheCompactMenu() = verifyReplayPhoneMenu(ChartPlatform.IOS)
}
