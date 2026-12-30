package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.OrderFlowFrame
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.drawChartWatermark
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OrderFlowZoneTest {
    @Test fun priceWatermarkMatchesOrdinaryChartInBubblesFootprintAndBubbleGrid() =
        runDesktopComposeUiTest(width = 980, height = 720) {
            val spec = Instrument("NQH7", "E-mini Nasdaq", "期货", 2, 25, 1_250_000)
            val times = List(16) { 1_798_545_000_000L + it * Timeframe.M5.millis }
            val levels = listOf(ProfileLevel(2_816_500, 1, 0, 0), ProfileLevel(2_818_700, 0, 1, 0))
            val analysis = OrderFlowAnalysis(levels, times.map { FootprintBar(it, levels, 1, 1, 0, 0) })
            val data = FlowView(FlowQuery(Timeframe.M5),
                OrderFlowFrame(null, TapeStatus.LIVE, analysis, emptyList(), false, false),
                times.map { Candle(it, 2_817_650, 2_818_700, 2_816_500, 2_817_825, 2) })
            var mode by mutableStateOf("bubbles")
            var enabled by mutableStateOf(false)
            var reference by mutableStateOf<Rect?>(null)
            setContent {
                val phone = mode == "grid"
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalFlowTicker provides "@NQ",
                    LocalFlowAxisSettings provides PriceAxisSettings(showCountdown = false),
                    LocalFlowWatermark provides FlowWatermark(enabled, phone)) {
                    TradingTheme {
                        val colors = TradingColors
                        val measure = rememberTextMeasurer()
                        Box(Modifier.fillMaxSize().drawBehind {
                            drawRect(colors.Chart)
                            reference?.let { drawChartWatermark("@NQ · 5分钟", it, phone, colors, measure) }
                        }) {
                            if (mode == "bubbles") BubbleChart(data, spec, BubbleStyle(profile = false), false, false, {}, {})
                            else Footprint(data, spec, FlowMetric.PAIR, FootprintStyle(), bubbles = mode == "grid")
                        }
                    }
                }
            }
            fun pixels() = onRoot().captureToImage().toAwtImage().run { getRGB(0, 0, width, height, null, 0, width) }
            for (view in listOf("bubbles", "footprint", "grid")) {
                runOnIdle { mode = view; enabled = false; reference = null }
                val hidden = pixels()
                val plot = if (view == "bubbles") {
                    val price = onNodeWithTag("flow-bubble-plot", true).fetchSemanticsNode()
                    price.boundsInRoot.let { it.copy(right = it.right - price.config[FlowAxisWidth]) }
                } else {
                    val time = onNodeWithTag("flow-footprint-time", true).fetchSemanticsNode().boundsInRoot
                    val price = onNodeWithTag("orderflow-footprint-prices", true).fetchSemanticsNode().boundsInRoot
                    Rect(time.left, price.top, time.right, price.bottom)
                }
                // Compare the complete frame, including CVD, Delta, price scales and time labels.
                runOnIdle { reference = plot }
                val expected = pixels()
                assertTrue(!hidden.contentEquals(expected), "Missing reference in $view")
                runOnIdle { reference = null; enabled = true }
                assertTrue(expected.contentEquals(pixels()), "Unexpected watermark text, bounds or layering in $view")
            }
        }

    @Test fun timeGridStaysAlignedAcrossBubbleCvdAndDeltaOnZoomAndPan() =
        runDesktopComposeUiTest(width = 1440, height = 1250) {
            val nav = FlowNavigation()
            val spec = Instrument("NQH7", "E-mini Nasdaq", "期货", 2, 25, 1_250_000)
            val times = List(100) { 1_798_545_000_000L + it * 60_000L }
            val candles = times.map { Candle(it, 2_817_650, 2_818_700, 2_816_500, 2_817_825, 2) }
            val analysis = OrderFlowAnalysis(bars = times.map { FootprintBar(it, emptyList(), 1, 1, 0, 0) })
            val frame = OrderFlowFrame(null, TapeStatus.LIVE, analysis, emptyList(), false, false)
            val data = FlowView(FlowQuery(Timeframe.M1), frame = frame, candles = candles)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1.5f), LocalFlowNavigation provides nav) {
                    TradingTheme {
                        BubbleChart(data, spec, BubbleStyle(profile = false, candle = false, deltaFraction = .44f),
                            false, false, {}, {})
                    }
                }
            }
            fun checkGrid(): List<Int> {
                val price = onNodeWithTag("flow-bubble-plot", true)
                val width = price.fetchSemanticsNode().size.width -
                    kotlin.math.round(price.fetchSemanticsNode().config[FlowAxisWidth] * 1.5f).toInt()
                // Sample a band above the zero line, below readouts. At 150% a fractional grid
                // line can touch two pixels, while the selected column can touch three.
                fun columns(tag: String): List<Int> {
                    val image = onNodeWithTag(tag, true).captureToImage().toAwtImage()
                    if (tag != "flow-bubble-plot") assertEquals(width, image.width)
                    val band = image.height * 31 / 100 until image.height * 43 / 100
                    val pixels = (4 until width - 4).filter { x ->
                        band.count { y ->
                            val ink = image.getRGB(x, y)
                            ink != image.getRGB(x - 4, y) && ink != image.getRGB(x + 4, y)
                        } > band.count() * .8
                    }
                    return pixels.filterIndexed { i, x -> i == 0 || x > pixels[i - 1] + 1 }
                }
                val grid = columns("flow-bubble-plot")
                assertTrue(grid.size >= 3, "Missing price grid $grid")
                for (pane in listOf("cvd", "delta")) {
                    val study = columns("flow-bubble-$pane-plot")
                    assertEquals(grid.size, study.size, "$pane $grid vs $study")
                    assertTrue(grid.zip(study).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }, "$pane $grid vs $study")
                }
                return grid
            }
            val initial = checkGrid()
            runOnIdle { nav.bubble.window(times, 55).zoom(2f, .5f) }
            val zoomed = checkGrid()
            assertTrue(initial != zoomed)
            runOnIdle { nav.bubble.window(times, 55).pan(-.45f) }
            assertTrue(checkGrid().size < zoomed.size)
            // Zoom out far enough to show the entire session plus unoccupied slots.
            runOnIdle { nav.bubble.window(times, 55, maximum = 400).zoom(.16f, .5f) }
            val compressed = checkGrid()
            assertTrue(compressed.size in 2 until initial.size)
        }

    @Test fun regionalOffsetsFollowEachPrintWhileFixedOffsetsStayFixed() {
        val first = Instant.parse("2026-11-01T05:30:04.007Z").toEpochMilli()
        val second = first + 3_600_000
        with(ChartTimeZone.NEW_YORK) {
            assertEquals("01:30:04.007", printTime(first))
            assertEquals("01:30:04.007", printTime(second))
            assertEquals("UTC-4", flowOffset(first))
            assertEquals("UTC-5", flowOffset(second))
        }
        with(ChartTimeZone.UTC_MINUS_5) {
            assertEquals("00:30", flowClock(first, seconds = false))
            assertEquals("01:30:04", flowClock(second))
            assertEquals("UTC-5", flowOffset(first))
        }
        assertEquals("05:30:04.007", ChartTimeZone.UTC.printTime(first))
    }

    @Test fun changingTheMainChartZoneUpdatesTheOpenPanelWithoutRestartingTheFeed() =
        runDesktopComposeUiTest(width = 1600, height = 1000) {
            val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
            val spec = demo.instruments.first()
            val price = demo.market.value.quotes.getValue(spec.symbol).bid
            val open = Instant.parse("2026-06-01T22:00:00Z").toEpochMilli()
            val bar = Instant.parse("2026-06-02T01:30:00Z").toEpochMilli()
            val contract = TradeContract(MarketSession(MarketProvider.RITHMIC), spec,
                CmeElectronicSession(open, open + 23 * 3_600_000L))
            val batches = MutableStateFlow(TradeBatch(contract, TapeStatus.LIVE))
            val subscriptions = AtomicInteger()
            val replay = object : TapeReplay {
                override val replayStatus = MutableStateFlow<TapeReplayStatus?>(TapeReplayStatus.LOADING)
                override val replayProgress = MutableStateFlow(TapeReplayProgress(open + 300_000L, 0))
                override fun retryReplay() = Unit
            }
            val broker = object : BrokerPlugin by demo {
                override val marketData = object : MarketDataSource, TapeReplaySource {
                    override val provider = MarketProvider.RITHMIC
                    override fun trades(symbol: String) = batches.onStart { subscriptions.incrementAndGet() }
                    override fun replayFor(contract: TradeContract) = replay
                }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            fun awaitTag(tag: String) = waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            fun zone(value: ChartTimeZone) {
                runBlocking { runtime.chartPreferences.setChartTimeZone(value) }
                waitForIdle()
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            onNodeWithTag("rail-order-flow").performClick()
            awaitTag("flow-history-progress")
            onNodeWithText("06:05 UTC+8").assertExists()
            onNodeWithText("2026-06-02 06:00 UTC+8", substring = true).assertExists()
            batches.value = TradeBatch(contract, TapeStatus.LIVE, added = listOf(
                TapePrint(1, MarketTrade(bar + 12_007, price, 40, Side.BUY)),
                TapePrint(2, MarketTrade(bar + 301_000, price, 5, Side.SELL)),
                TapePrint(3, MarketTrade(bar + 601_000, price, 3, null)),
            ))
            replay.replayStatus.value = TapeReplayStatus.FINISHED
            val focus = "flow-bubble-delta-focus"
            awaitTag(focus)
            onNodeWithTag(focus).assertTextContains("09:40:00 UTC+8")
            onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
            val header = "flow-footprint-time-$bar"
            waitForIdle()
            awaitTag(header)
            onNodeWithTag(header).assertTextContains("09:30")
            zone(ChartTimeZone.NEW_YORK)
            onNodeWithTag(header).assertTextContains("21:30")
            onNodeWithText("2026-06-01 18:00 UTC-4", substring = true).assertExists()
            onNodeWithText("首柱 21:30").assertExists()
            onNodeWithTag("flow-tab-DELTA").performClick()
            onNodeWithTag("flow-delta-focus").assertTextContains("21:40:00 UTC-4")
            onNodeWithTag("flow-tab-TAPE").performClick()
            onNodeWithTag("flow-tape-pause").performScrollTo().performClick()
            onNodeWithText("21:30:12.007").assertExists()
            zone(ChartTimeZone.UTC_PLUS_14)
            onNodeWithTag("flow-tape-pause").assertIsSelected()
            onNodeWithText("15:30:12.007").assertExists()
            onNodeWithTag("flow-tab-BUBBLES").performClick()
            onNodeWithTag("flow-settings").performClick()
            onNodeWithTag("flow-bubble-list").performScrollTo().performClick()
            onNodeWithTag("flow-settings-done").performScrollTo().performClick()
            awaitTag("flow-large-0")
            onNodeWithTag("flow-large-0").assertTextContains("15:30:12.007").performClick()
            onNodeWithText("15:30:12.007 UTC+14", useUnmergedTree = true).assertExists()
            onNodeWithTag(focus).assertTextContains("15:30:00 UTC+14")
            zone(ChartTimeZone.CHICAGO)
            onNodeWithText("20:30:12.007 UTC-5", useUnmergedTree = true).assertExists()
            onNodeWithTag(focus).assertTextContains("20:30:00 UTC-5")
            onNodeWithTag("flow-bubble-detail").performClick()
            val cvd = onNodeWithTag("flow-bubble-cvd-plot")
            val delta = onNodeWithTag("flow-bubble-delta-plot")
            // Sparse bars share the bubble plot's capped, centered 104dp slots.
            cvd.performTouchInput { click(Offset(center.x - 104f, center.y)) }
            onNodeWithTag(focus).assertTextContains("20:30:00 UTC-5")
            delta.performTouchInput { click(center) }
            onNodeWithTag(focus).assertTextContains("20:35:00 UTC-5")
            // Historical inserts change cumulative values without moving the selected time.
            val earlier = List(32) { i ->
                TapePrint(i + 4L, MarketTrade(bar - (34 - i) * 300_000L, price, 1, Side.BUY))
            }
            batches.value = TradeBatch(contract, TapeStatus.LIVE, reset = false, added = earlier)
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithText("CVD  +67", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(focus).assertTextContains("20:35:00 UTC-5")
            cvd.performMouseInput {
                moveTo(center)
                scroll(-4f)
                exit()
            }
            delta.performTouchInput { swipeRight() }
            kotlin.test.assertTrue(!bubbleFlag(FlowFollowing)); bubbleAction("返回最新成交")
            onNodeWithTag(focus).assertTextContains("20:35:00 UTC-5")
            assertEquals(1, subscriptions.get())
        }
}
