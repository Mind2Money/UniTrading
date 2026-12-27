package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.app.TradingRuntime
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertTrue
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TabletReplayUiTest {
    private fun DesktopComposeUiTest.openTabletReplaySetup(platform: ChartPlatform, width: Int, height: Int, floatOrder: Boolean = false): OfflineOrderBroker {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply {
            replayHistoryArchive = broker.replayArchive
            paused.value = true
            theme.settings.value = ThemeSettings(preset = ThemePreset.LIGHT)
        }
        if (floatOrder) kotlinx.coroutines.runBlocking {
            runtime.tradingPreferences.setDesktopOrderMode(com.unitrading.app.DesktopOrderMode.FLOATING)
        }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
            Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        return broker
    }

    private fun DesktopComposeUiTest.beginTabletReplay() {
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun checkTablet(platform: ChartPlatform, width: Int, height: Int) =
        runDesktopComposeUiTest(width = width, height = height) {
            fun trace(step: String) = println("Tablet replay UI: ${platform.name} ${width}x$height $step")
            trace("open setup")
            openTabletReplaySetup(platform, width, height)
            val setup = onNodeWithTag("replay-setup").fetchSemanticsNode().boundsInRoot
            assertTrue(setup.width in 509f..514f && setup.height <= 563f)
            onNodeWithTag("replay-risk-row").assertExists()
            trace("capture setup")
            val out = File("../artifacts/tablet-replay").also { it.mkdirs() }
            ImageIO.write(onNodeWithTag("replay-setup").captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-setup.png"))
            trace("start replay")
            beginTabletReplay()
            val replay = onNodeWithTag("historical-replay").fetchSemanticsNode().boundsInRoot
            assertTrue(abs(replay.width - width) < 2f && abs(replay.height - height) < 2f, "Replay should fill the available window: $replay")
            onNodeWithTag("replay-account-strip").assertExists()
            onNodeWithTag("replay-daily-pnl").assertExists()
            onNodeWithTag("replay-account-strip-toggle").assertDoesNotExist()
            trace("step and toggle drawing tools")
            // The fixture has no candles before the chosen date. Replay displays the first candle on the first step.
            onNodeWithTag("replay-next").performClick()
            onNode(hasTestTag("drawing-toolbar") and hasAnyAncestor(hasTestTag("historical-replay"))).assertDoesNotExist()
            onNode(hasTestTag("chart-drawing-tools") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
            onNode(hasTestTag("drawing-toolbar") and hasAnyAncestor(hasTestTag("historical-replay"))).assertExists()
            onNode(hasTestTag("chart-drawing-tools") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
            onNode(hasTestTag("drawing-toolbar") and hasAnyAncestor(hasTestTag("historical-replay"))).assertDoesNotExist()
            onNodeWithTag("replay-daily-pnl").assertExists()
            val controls = onNodeWithTag("replay-controls").fetchSemanticsNode().boundsInRoot
            val startButton = onNodeWithTag("replay-reset").fetchSemanticsNode().boundsInRoot
            val periodButton = onNodeWithTag("replay-period-menu").fetchSemanticsNode().boundsInRoot
            assertTrue(onNodeWithTag("replay-play").fetchSemanticsNode().boundsInRoot.height >= 48f)
            assertTrue(abs((startButton.left + periodButton.right) / 2f - controls.center.x) < 12f, "Replay controls must be centered")
            val panel = onNodeWithTag("replay-side-panel").fetchSemanticsNode().boundsInRoot
            // The live tablet workspace may have a docked ticket behind the replay.
            fun ticketNode(tag: String) = onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("historical-replay")))
            val fields = ticketNode("order-fields").fetchSemanticsNode().boundsInRoot
            val review = ticketNode("review-order").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(fields.bottom <= review.top + 1f && review.bottom <= panel.bottom + 1f)
            if (height > width) {
                assertTrue(panel.width <= 357f && panel.top >= height * .25f && panel.bottom <= height + 1f)
            } else {
                assertTrue(panel.width <= 368f && panel.left >= width / 2f)
            }
            trace("check stop and target controls on the shared ticket")
            ticketNode("order-sl-unit").performScrollTo().performClick()
            onNodeWithTag("order-sl-TICKS").assertIsDisplayed()
            onNodeWithTag("order-sl-PRICE").performClick()
            ticketNode("order-tp-unit").performScrollTo().assertIsDisplayed()
            ticketNode("review-order").assertIsDisplayed()
            trace("capture order ticket")
            ImageIO.write(onNodeWithTag("historical-replay").captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-order.png"))
            trace("open restart confirmation")
            onNodeWithTag("replay-reset").performClick()
            trace("capture restart dialog")
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-restart.png"))
            trace("discard and restart")
            onNodeWithTag("replay-confirm-reset").performClick()
            onNodeWithTag("replay-restart-discard").performClick()
            onNodeWithTag("replay-next").performClick()
            onNodeWithTag("replay-speed-menu").performClick()
            trace("capture replay speed menu")
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-speed-menu.png"))
            trace("select both replay speeds")
            onNodeWithTag("replay-speed-7").performScrollTo().performClick()
            onNodeWithTag("replay-speed-menu").assertTextContains("7x")
            onNodeWithTag("replay-speed-menu").performClick()
            onNodeWithTag("replay-speed-0.3").performScrollTo().performClick()
            onNodeWithTag("replay-speed-menu").assertTextContains("0.3x")
            trace("open replay period menu")
            onNodeWithTag("replay-period-menu").performClick()
            onNodeWithTag("replay-step-1s").assertIsNotEnabled()
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-period-menu.png"))
            onNodeWithTag("replay-step-15").assertDoesNotExist()
            onNodeWithTag("replay-step-1").performScrollTo().performClick()
            trace("collapse replay ticket")
            onNodeWithTag("replay-order-collapse").performClick()
            trace("open chart context menu")
            val chart = onAllNodesWithTag("trading-chart").onLast()
            val size = chart.fetchSemanticsNode().size
            chart.performTouchInput { longClick(Offset(size.width * .6f, size.height * .6f)) }
            onNodeWithTag("compact-plot-menu").assertExists()
            onNode(hasText("重置视图") and hasAnyAncestor(hasTestTag("plot-reset")), useUnmergedTree = true).assertMenuFontSize(12.sp)
            onNode(hasText("买入市价", substring = true) and hasAnyAncestor(hasTestTag("plot-menu-BUY-MARKET")), useUnmergedTree = true).assertMenuFontSize(12.sp)
            val menu = onNodeWithTag("compact-plot-menu").fetchSemanticsNode().boundsInRoot
            assertTrue(menu.width <= 300f)
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(out, "${platform.name.lowercase()}-${width}x${height}-menu.png"))
            trace("reset the chart")
            mainClock.autoAdvance = false
            onNodeWithTag("plot-reset").performClick()
            mainClock.advanceTimeBy(1000)
            val state = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertEquals("80.0", state.split(';').associate { it.substringBefore(':') to it.substringAfter(':') }["bars"])
            mainClock.autoAdvance = true
        }

    private fun checkTabletReplayOrderDraft(platform: ChartPlatform, width: Int, height: Int) =
        runDesktopComposeUiTest(width = width, height = height) {
            fun trace(step: String) = println("Tablet replay UI: ${platform.name} ${width}x$height order draft $step")
            trace("open setup")
            val broker = openTabletReplaySetup(platform, width, height)
            beginTabletReplay()
            trace("step and collapse the ticket")
            mainClock.autoAdvance = false
            onNodeWithTag("replay-next").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("replay-order-collapse").performClick()
            mainClock.advanceTimeBy(1000)
            val chart = onAllNodesWithTag("trading-chart").onLast()
            val size = chart.fetchSemanticsNode().size
            trace("open chart context menu")
            mainClock.autoAdvance = true
            chart.performTouchInput { longClick(Offset(size.width * .6f, size.height * .6f)) }
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("compact-plot-menu").assertExists()
            trace("select buy and inspect the ticket")
            onNodeWithTag("plot-menu-BUY-MARKET").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("replay-order-ticket").assertExists()
            assertTrue(broker.placed.isEmpty(), "Replay drafts must never reach the broker")
            trace("step and close replay")
            onNodeWithTag("replay-next").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithTag("replay-close").performClick()
            mainClock.advanceTimeBy(1000)
            onNodeWithText("关闭回放？").assertExists()
            mainClock.autoAdvance = true
        }

    @Test fun portraitRespectsFloatingPreference() = runDesktopComposeUiTest(width = 800, height = 1200) {
        val broker = openTabletReplaySetup(ChartPlatform.ANDROID, 800, 1200, floatOrder = true)
        beginTabletReplay()
        onNodeWithTag("tablet-bottom-order").assertDoesNotExist()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNodeWithTag("fullscreen-ticket-drag").assertIsDisplayed()
        onNodeWithTag("replay-order-collapse").performClick()
        onNodeWithTag("replay-order-ticket").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun androidLandscape() = checkTablet(ChartPlatform.ANDROID, 1024, 768)
    @Test fun androidPortrait() = checkTablet(ChartPlatform.ANDROID, 800, 1200)
    @Test fun ipadLandscape() = checkTablet(ChartPlatform.IOS, 1024, 768)

    @Test fun androidLandscapeReplayOrderDraft() = checkTabletReplayOrderDraft(ChartPlatform.ANDROID, 1024, 768)
    @Test fun androidPortraitReplayOrderDraft() = checkTabletReplayOrderDraft(ChartPlatform.ANDROID, 800, 1200)
    @Test fun ipadLandscapeReplayOrderDraft() = checkTabletReplayOrderDraft(ChartPlatform.IOS, 1024, 768)
}

