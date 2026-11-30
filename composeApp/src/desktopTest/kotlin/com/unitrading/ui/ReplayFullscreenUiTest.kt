package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.OrderTagButtons
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplayFullscreenUiTest {
    @Test fun fullscreenLegendAndContextOrdersUseReplayTicket() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").performScrollTo().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertExists()
        onNodeWithTag("replay-side-panel").assertDoesNotExist()
        onNodeWithTag("replay-controls").assertExists()
        onNode(hasTestTag("legend-buy") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNodeWithTag("order-side-BUY").assertIsSelected()
        onNodeWithTag("review-order").performClick()
        onNodeWithTag("replay-confirm-order").performClick()
        val chart = onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("historical-replay")))
        assertTrue(chart.fetchSemanticsNode().config[OrderTagButtons].keys.any { it.startsWith("平仓 买入") })
        onNodeWithTag("fullscreen-ticket-close").performClick()
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .70f, size.height * .60f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        onNodeWithTag("plot-menu-SELL-LIMIT").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNodeWithTag("order-side-SELL").assertIsSelected()
        onNodeWithTag("order-kind-LIMIT").assertIsSelected()
        onNodeWithTag("order-quantity").performScrollTo().performTextReplacement("2")
        onNodeWithTag("reference-protection").performScrollTo().performClick()
        val stop = onNodeWithTag("order-sl").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        val target = onNodeWithTag("order-tp").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue(stop.isNotBlank() && target.isNotBlank())
        onNodeWithTag("fullscreen-ticket-close").performClick()
        chart.performMouseInput { moveTo(Offset(size.width * .65f, size.height * .35f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        onNodeWithTag("plot-open-order").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNodeWithTag("order-side-SELL").assertIsSelected()
        onNodeWithTag("order-kind-LIMIT").assertIsSelected()
        onNodeWithTag("order-quantity").assertTextContains("2")
        onNodeWithTag("order-sl").assertTextContains(stop)
        onNodeWithTag("order-tp").assertTextContains(target)
        onNodeWithTag("fullscreen-ticket-close").performClick()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertDoesNotExist()
        onNodeWithTag("replay-side-panel").assertExists()
        assertTrue(broker.placed.isEmpty(), "Replay orders must stay in the replay ledger")
    }

    @Test fun fullscreenLongDrawingOrderStaysInReplay() = verifyDrawingOrder("LONG_POSITION")
    @Test fun fullscreenShortDrawingOrderStaysInReplay() = verifyDrawingOrder("SHORT_POSITION")

    private fun verifyDrawingOrder(tool: String) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").performScrollTo().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNode(hasTestTag("drawing-group-FORECAST-menu") and hasAnyAncestor(hasTestTag("historical-replay"))).performScrollTo().performClick()
        onNodeWithTag("drawing-tool-$tool").performClick()
        val chart = onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("historical-replay")))
        val before = chart.fetchSemanticsNode().size
        chart.performMouseInput { click(Offset(before.width * .58f, before.height * .70f)) }
        onNode(hasTestTag("drawing-bar") and hasAnyAncestor(hasTestTag("historical-replay"))).assertExists()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertExists()

        // Locate an interior pixel of the stop region after the fullscreen layout changes.
        val pixels = chart.captureToImage().toPixelMap()
        fun isStop(x: Int, y: Int): Boolean {
            val color = pixels[x, y]
            return color.red > .16f && color.red > color.green * 1.7f && color.red > color.blue * 1.4f && color.green < .2f && color.blue < .2f
        }
        val inside = (pixels.height / 5 until pixels.height * 9 / 10 step 3).asSequence().flatMap { y ->
            (pixels.width / 4 until pixels.width * 4 / 5 step 3).asSequence().map { x -> x to y }
        }.firstOrNull { (x, y) -> isStop(x, y) && isStop(x + 4, y) && isStop(x, y + 4) }
            ?.let { (x, y) -> Offset(x.toFloat(), y.toFloat()) }
            ?: throw AssertionError("No position drawing stop region found")
        chart.performMouseInput { moveTo(inside); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        onNodeWithTag("drawing-menu-create-order").performScrollTo().performClick()
        onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        assertTrue(broker.placed.isEmpty(), "A replay position drawing must never reach the broker")
        onNodeWithTag("replay-fullscreen-workspace").assertExists()
    }
}
