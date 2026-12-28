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
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.OrderTagButtons
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplayFullscreenUiTest {
    @Test fun clockLabelsStayVisibleWithOneRevealedBarInNormalAndFullscreenReplay() =
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
            val bars = List(31) { i -> Candle(replayOrderStartMs + i * 60_000L, 10_000, 10_025, 9_975, 10_000) }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList())) {}
                    }
                }
            }
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
            val chart = onNodeWithTag("trading-chart")
            fun verifyTicks(stage: String) {
                waitForIdle()
                val bottom = chart.chartAxis(1f).bottom.toInt()
                val image = chart.captureToImage().toPixelMap()
                // Stay clear of the weekday badge on the left and the price settings button on the right.
                val width = image.width - 84
                val background = image[width / 2, bottom + 3]
                val ink = (width / 4 until width - 4).filter { x ->
                    (bottom + 7..minOf(bottom + 26, image.height - 1)).count { y -> image[x, y] != background } >= 2
                }
                assertTrue(ink.size >= 16 && ink.last() - ink.first() > width / 6, "Missing time ticks in $stage")
            }
            verifyTicks("replay")
            chart.performMouseInput { moveTo(Offset(width * .06f, height * .55f)) }
            verifyTicks("replay with crosshair")
            onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
            chart.performMouseInput { moveTo(Offset(width * .06f, height * .55f)) }
            verifyTicks("fullscreen with crosshair")
        }

    @Test fun fullscreenTicketClosesAfterConfirmedMarketAndLimitOrders() = verifyTicketCloses(false)
    @Test fun fullscreenTicketClosesAfterUnconfirmedMarketAndLimitOrders() = verifyTicketCloses(true)

    private fun verifyTicketCloses(skipConfirmation: Boolean) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme {
                    HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                        bars, emptyList(), skipConfirmation = skipConfirmation)) {}
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("legend-buy").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()

        // Invalid input and a cancelled confirmation retain the user's draft.
        onNodeWithTag("order-quantity").performScrollTo().performTextClearance()
        onNodeWithTag("review-order").assertIsNotEnabled()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNodeWithTag("order-quantity").performTextReplacement("1")
        onNodeWithTag("review-order").performClick()
        if (!skipConfirmation) {
            onNodeWithTag("replay-confirm-order").assertIsDisplayed()
            onNodeWithTag("replay-cancel-order").performClick()
            onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
            onNodeWithTag("review-order").performClick()
            onNodeWithTag("replay-confirm-order").performClick()
        }
        onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()

        // A successfully queued limit order follows the same close behavior.
        onNodeWithTag("legend-buy").performClick()
        onNodeWithTag("order-kind-LIMIT").performClick()
        onNodeWithTag("order-entry").performScrollTo().performTextReplacement("99.00")
        onNodeWithTag("review-order").performClick()
        if (!skipConfirmation) onNodeWithTag("replay-confirm-order").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
        onNodeWithTag("replay-fullscreen-workspace").assertExists()
    }

    @Test fun fullscreenPlaybackControlsFloatCollapseAndRestoreTheirPreviousLayout() = runDesktopComposeUiTest(width = 1440, height = 900) {
        var active = 0
        val host = ChartFullscreenHost { active++; { active-- } }
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP, LocalChartFullscreenHost provides host) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-controls").assertExists()
        onNodeWithTag("replay-controls-floating").assertDoesNotExist()

        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-controls-floating").assertIsDisplayed()
        kotlin.test.assertEquals(1, active)
        val before = onNodeWithTag("replay-controls").fetchSemanticsNode().boundsInRoot
        onNodeWithTag("replay-controls-drag").performTouchInput { down(center); moveBy(Offset(-45f, -40f)); up() }
        val after = onNodeWithTag("replay-controls").fetchSemanticsNode().boundsInRoot
        assertTrue(after.left < before.left - 10f || after.top < before.top - 10f, "The floating playback controls should move")
        onNodeWithTag("replay-controls-float").performClick()
        onNodeWithTag("replay-controls-floating").assertDoesNotExist()
        onNodeWithTag("replay-controls-float").performClick()
        val restored = onNodeWithTag("replay-controls").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(restored.left - after.left) < 2f && abs(restored.top - after.top) < 2f,
            "Returning to floating mode should retain the dragged position")
        onNodeWithTag("replay-controls-collapse").performClick()
        onNodeWithTag("replay-controls-drag").assertExists()
        onNodeWithTag("replay-next").assertDoesNotExist()
        onNodeWithTag("replay-controls-collapse").performClick()
        onNodeWithTag("replay-next").assertIsDisplayed()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-controls-floating").assertDoesNotExist()
        onNodeWithTag("replay-controls").assertExists()
        kotlin.test.assertEquals(0, active)
        onNodeWithTag("replay-next").performClick()

        // A user-selected floating layout is restored after temporarily entering fullscreen.
        onNodeWithTag("replay-controls-float").performClick()
        onNodeWithTag("replay-controls-floating").assertIsDisplayed()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-controls-floating").assertIsDisplayed()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-controls-floating").assertIsDisplayed()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun androidTabletFullscreenKeepsPlaybackAndTradingAvailable() = verifyTablet(ChartPlatform.ANDROID)
    @Test fun ipadFullscreenKeepsPlaybackAndTradingAvailable() = verifyTablet(ChartPlatform.IOS)

    private fun verifyTablet(platform: ChartPlatform) = runDesktopComposeUiTest(width = 1024, height = 768) {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                Box(Modifier.requiredSize(1024.dp, 768.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("replay-order-ticket").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertExists()
        onNodeWithTag("replay-controls").assertExists()
        onNodeWithTag("replay-side-panel").assertDoesNotExist()
        onNodeWithTag("replay-next").performScrollTo().performClick()
        onNode(hasTestTag("legend-sell") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNode(hasTestTag("order-side-SELL") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        // The inactive live tab keeps a mounted order ticket. Target only the replay overlay.
        onNode(hasTestTag("fullscreen-ticket-close") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket")))
            .assertIsDisplayed().performClick()
        onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertDoesNotExist()
        onNodeWithTag("replay-side-panel").assertExists()
        onNodeWithTag("replay-controls").assertExists()
        onNodeWithTag("replay-next").performScrollTo().performClick()
        assertTrue(broker.placed.isEmpty(), "Opening a replay ticket must not submit to the broker")
    }

    @Test fun fullscreenLegendAndContextOrdersUseReplayTicket() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-next").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertExists()
        onNodeWithTag("replay-side-panel").assertDoesNotExist()
        onNodeWithTag("replay-controls").assertExists()
        onNode(hasTestTag("legend-buy") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNode(hasTestTag("order-side-BUY") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        onNode(hasTestTag("review-order") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).performClick()
        onNodeWithTag("replay-confirm-order").performClick()
        val chart = onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("historical-replay")))
        assertTrue(chart.fetchSemanticsNode().config[OrderTagButtons].keys.any { it.startsWith("平仓 买入") })
        onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
        val size = chart.fetchSemanticsNode().size
        // Offer a sell limit by clicking above the current replay price.
        chart.performMouseInput { moveTo(Offset(size.width * .70f, size.height * .20f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        onNodeWithTag("plot-menu-BUY-LIMIT").assertDoesNotExist()
        onNodeWithTag("plot-menu-SELL-LIMIT").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNode(hasTestTag("order-side-SELL") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        onNode(hasTestTag("order-kind-LIMIT") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        onNode(hasTestTag("order-quantity") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).performScrollTo().performTextReplacement("2")
        for (leg in listOf("order-sl-enabled", "order-tp-enabled")) {
            onNode(hasTestTag(leg) and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsOff().performClick()
        }
        val stop = onNode(hasTestTag("order-sl") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        val target = onNode(hasTestTag("order-tp") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue(stop.isNotBlank() && target.isNotBlank())
        onNodeWithTag("fullscreen-ticket-close").performClick()
        chart.performMouseInput { moveTo(Offset(size.width * .65f, size.height * .35f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        onNodeWithTag("plot-open-order").performClick()
        onNodeWithTag("fullscreen-order-ticket").assertIsDisplayed()
        onNode(hasTestTag("order-side-SELL") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        onNode(hasTestTag("order-kind-LIMIT") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertIsSelected()
        onNode(hasTestTag("order-quantity") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertTextContains("2")
        onNode(hasTestTag("order-sl") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertTextContains(stop)
        onNode(hasTestTag("order-tp") and hasAnyAncestor(hasTestTag("fullscreen-order-ticket"))).assertTextContains(target)
        onNodeWithTag("fullscreen-ticket-close").performClick()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("replay-fullscreen-workspace").assertDoesNotExist()
        onNodeWithTag("replay-side-panel").assertExists()
        assertTrue(broker.placed.isEmpty(), "Replay orders must stay in the replay ledger")
    }

    @Test fun fullscreenLongDrawingOrderStaysInReplay() = verifyDrawingOrder("LONG_POSITION")
    @Test fun fullscreenShortDrawingOrderStaysInReplay() = verifyDrawingOrder("SHORT_POSITION")

    private fun verifyDrawingOrder(tool: String) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("open-historical-replay").performScrollTo().performClick()
        onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("replay-next").performScrollTo().performClick()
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
