package com.unitrading.chart

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderPreview
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.ui.ChartPlatform
import com.unitrading.ui.LocalChartPlatform
import com.unitrading.ui.TradingTheme
import java.io.File
import javax.imageio.ImageIO
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PineChartUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val bars = List(120) { index ->
        val close = 10_000L + (index % 11) * 25
        Candle(1_700_000_000_000L + index * Timeframe.M1.millis, close - 25, close + 25, close - 50, close, 10 + index.toLong())
    }
    private val actions = ChartOrderActions({ it to OrderPreview(null) }, {}, { _, _ -> }, false, { _, _ -> OrderPreview(null) },
        { _, _ -> }, false, { _, _, _ -> OrderPreview(null) }, { _, _, _ -> }, { _, _, _ -> })
    private val configs = mutableStateOf<List<IndicatorConfig>>(emptyList())
    private val currentInstrument = mutableStateOf(instrument)
    private val tabAxis = mutableStateOf<ChartTabAxis?>(null)
    private val candles = mutableStateOf(bars)
    private val currentFrame = mutableStateOf(Timeframe.M1)
    private val quote = mutableStateOf<Quote?>(null)
    private val orderAccount = mutableStateOf("account-1")
    private val replaySession = mutableStateOf<String?>(null)

    private fun display(axis: PriceAxisSettings = PriceAxisSettings(fitAllBars = true), ordering: Boolean = false,
        editIndicator: ((String, String) -> Unit)? = null, platform: ChartPlatform = ChartPlatform.DESKTOP,
        paneFractions: Map<String, Float> = emptyMap()) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                TradingTheme {
                    TradingChart(orderAccount.value, currentInstrument.value, quote.value, candles.value, currentFrame.value, {}, emptyList(), emptyList(), null, null, null, null,
                        emptyList(), actions, modifier = Modifier.size(720.dp, 460.dp), indicators = configs.value,
                        indicatorPaneFractions = paneFractions,
                        chrome = ChartChrome(sharedToolbar = true, showNavigation = false, desktopAxisStyle = platform == ChartPlatform.DESKTOP, priceAxis = axis, ordering = ordering,
                            onEditIndicator = editIndicator, replayAxisSession = replaySession.value, tabAxis = tabAxis.value))
                }
            }
        }
    }

    @Test fun dismissLogsSurvivesAnUpdatedBarAndLogsRemainAccessibleFromPerformance() {
        configs.value = listOf(IndicatorConfig("log", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Log", overlay=true)
            if barstate.islast
                log.info("Ready")
            plot(close)
        """.trimIndent()))
        display(editIndicator = { _, _ -> })
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("chart-pine-logs").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chart-pine-logs-dismiss").performClick()
        compose.runOnIdle { candles.value = bars.dropLast(1) + bars.last().copy(close = bars.last().high) }
        compose.onNodeWithTag("chart-pine-logs").assertDoesNotExist()
        compose.onNodeWithTag("chart-pine-performance").performClick()
        compose.onNodeWithTag("pine-performance-logs").performClick()
        compose.onNodeWithTag("chart-pine-log-entries").assertExists()
        compose.onNodeWithTag("pine-logs-close").performClick()
        compose.onNodeWithTag("chart-pine-log-entries").assertDoesNotExist()
        compose.onNodeWithTag("chart-pine-logs").assertDoesNotExist()
    }

    @Test fun touchResetIsAvailableWithoutQuotesOrDrawingTools() {
        display()
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performTouchInput { longClick(Offset(size.width * .7f, size.height * .6f)) }
        compose.onNodeWithTag("plot-reset").assertExists()
        compose.onNodeWithTag("plot-menu-horizontal-line").assertDoesNotExist()
    }

    @Test fun scriptPaintsPriceCoordinatesObjectsAndAnIndependentPane() {
        // Keep the label below the chart legend so the test checks its paint rather than legend occlusion.
        configs.value = listOf(
            IndicatorConfig("overlay", IndicatorKind.PINE, pineSource = """
                //@version=6
                indicator("Pine Overlay", overlay=true)
                plot(101, "Price", color=#FF00FF, linewidth=3)
                if barstate.islast
                    line.new(bar_index - 62, 100.6, bar_index - 20, 100.6, color=#00FFFF, width=3)
                    box.new(bar_index - 52, 100.1, bar_index - 32, 99.4, border_color=na, bgcolor=#F00477)
                    label.new(bar_index - 14, 101.6, "P", color=#00FF00, textcolor=#000000)
            """.trimIndent()),
            IndicatorConfig("pane", IndicatorKind.PINE, pineSource = """
                //@version=6
                indicator("Pine pane")
                hline(30, color=#FFFF00, linewidth=2)
                plot(ta.rsi(close, 4), color=#4555FF, linewidth=2)
            """.trimIndent()),
        )
        display()
        compose.waitUntil(15_000) { chartValue("panes") == "1" && chartValue("overlays") == "1" }
        compose.onNodeWithText("Pine Overlay").assertExists()
        compose.onNodeWithText("101.00").assertExists()
        val priceBottom = chartValue("plotBottom").toFloat().toInt()
        val chart = compose.onNodeWithTag("trading-chart").captureToImage()
        val screenshot = File("../artifacts/chart-pine.png").also { it.parentFile.mkdirs() }
        ImageIO.write(chart.toAwtImage(), "png", screenshot)
        val image = chart.toPixelMap()
        assertTrue(image.countColor(Color.Magenta, 0 until priceBottom) > 120, "plot must paint a price-scale line")
        assertTrue(image.countColor(Color.Cyan, 0 until priceBottom) > 80, "line.new must paint a line segment")
        assertTrue(image.countColor(Color(0xFFF00477), 0 until priceBottom) > 100, "box.new must paint its rectangle")
        assertTrue(image.countColor(Color.Green, 0 until priceBottom) > 10, "label.new must paint the label")
        assertTrue(image.countColor(Color.Yellow, priceBottom until image.height) > 100, "hline must paint below the price pane")
        assertTrue(image.countColor(Color(0xFF4555FF), priceBottom until image.height) > 60, "RSI must paint in its own pane")
        assertTrue(image.countColor(Color.Yellow, 0 until priceBottom) == 0, "subpane guides must not bleed to the price pane")
    }

    @Test fun columnsWithDefaultZeroBaselinePaintOnAnInvertedLogPriceAxis() {
        configs.value = listOf(IndicatorConfig("log", IndicatorKind.PINE,
            pineSource = "indicator(\"Pine columns\", overlay=true)\nplot(100.5, color=#FD46A1, style=plot.style_columns, show_last=12)"))
        display(PriceAxisSettings(mode = PriceScaleMode.LOGARITHMIC, inverted = true, fitAllBars = true))
        compose.waitUntil(15_000) { chartValue("overlays") == "1" }
        val image = compose.onNodeWithTag("trading-chart").captureToImage().toPixelMap()
        assertTrue(image.countColor(Color(0xFFFD46A1), 0 until chartValue("plotBottom").toFloat().toInt()) > 120,
            "the baseline of an overlay column must be clipped to the positive price domain")
    }

    @Test fun doubleClickSelectsThePaintedPineInstanceOnPriceAndPane() {
        val fvg = IndicatorConfig("fvg", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("FVG", overlay=true)
            if barstate.islast
                box.new(bar_index - 48, 102.6, bar_index - 18, 101.9, border_color=na, bgcolor=#F00477)
        """.trimIndent())
        val ict = IndicatorConfig("ict", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("ICT")
            plot(20 + ta.rsi(close, 4), color=#4555FF)
            hline(35, color=#FFFF00, linewidth=2)
        """.trimIndent())
        configs.value = listOf(fvg, ict)
        val edits = mutableStateOf(emptyList<Pair<String, String>>())
        display(editIndicator = { id, title -> edits.value += id to title })
        compose.waitUntil(15_000) { chartValue("panes") == "1" && chartValue("overlays") == "1" }
        val chart = compose.onNodeWithTag("trading-chart")
        val plotBottom = chartValue("plotBottom").toFloat().toInt()
        val image = chart.captureToImage().toPixelMap()
        val box = image.paintedPoint(Color(0xFFF00477), 0 until plotBottom)
        val guide = image.paintedPoint(Color.Yellow, plotBottom until image.height)

        chart.performMouseInput { click(box) }
        compose.runOnIdle { assertTrue(edits.value.isEmpty()) }
        chart.performMouseInput { advanceEventTime(600); click(box); advanceEventTime(60); click(box) }
        compose.waitUntil(5_000) { edits.value == listOf("fvg" to "FVG") }
        chart.performTouchInput { doubleClick(guide) }
        compose.waitUntil(5_000) { edits.value == listOf("fvg" to "FVG", "ict" to "ICT") }
        assertEquals("true", chartValue("pricePane"))
        assertEquals("1", chartValue("panes"))

        compose.runOnIdle { configs.value = listOf(fvg.copy(visible = false), ict) }
        compose.waitUntil(5_000) { chartValue("overlays") == "0" }
        chart.performMouseInput { advanceEventTime(600); click(box); advanceEventTime(60); click(box) }
        compose.waitUntil(5_000) { chartValue("panes") == "0" }
        compose.runOnIdle { assertEquals(2, edits.value.size) }
        chart.performMouseInput { advanceEventTime(600); click(box); advanceEventTime(60); click(box) }
        compose.waitUntil(5_000) { chartValue("panes") == "1" }
        compose.runOnIdle { assertEquals(2, edits.value.size) }
    }

    @Test fun doubleClickMaximizesEitherPaneAndRestoresTheSavedSplitOnDesktop() {
        val price = IndicatorConfig("price", IndicatorKind.PINE,
            pineSource = "indicator(\"Price guide\", overlay=true)\nhline(101, color=#FF00FF, linewidth=3)")
        val detail = IndicatorConfig("detail", IndicatorKind.PINE,
            pineSource = "indicator(\"Detail\")\nhline(30, color=#FFFF00, linewidth=3)")
        configs.value = listOf(price, IndicatorConfig("rsi", IndicatorKind.RSI), detail)
        val edits = mutableStateOf(0)
        display(editIndicator = { _, _ -> edits.value++ }, paneFractions = mapOf("rsi" to .28f, "detail" to .21f))
        try {
            compose.waitUntil(15_000) { chartValue("panes") == "2" && chartValue("overlays") == "1" }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            val messages = compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            throw AssertionError("Chart setup observed panes=${chartValue("panes")}, overlays=${chartValue("overlays")}, errors=$messages", error)
        }
        val chart = compose.onNodeWithTag("trading-chart")
        fun divider(id: String) = compose.onNodeWithTag("resize-indicator-$id").fetchSemanticsNode().boundsInRoot
        val splitRsi = divider("rsi")
        val splitDetail = divider("detail")
        val splitPriceBottom = chartValue("plotBottom").toFloat()
        val splitGuide = chart.captureToImage().toPixelMap().let { it.paintedPoint(Color.Yellow, 0 until it.height) }
        val barsBefore = chartValue("bars")
        val offsetBefore = chartValue("offset")
        val x = chart.fetchSemanticsNode().size.width * .76f
        val mainPoint = Offset(x, chartValue("plotTop").toFloat() + 14f)
        fun doubleClick(point: Offset) = chart.performMouseInput {
            advanceEventTime(600); click(point); advanceEventTime(60); click(point)
        }

        doubleClick(mainPoint)
        compose.waitUntil(5_000) { chartValue("panes") == "0" }
        assertTrue(chartValue("plotBottom").toFloat() > splitPriceBottom + 100f)
        assertEquals("true", chartValue("pricePane"))
        compose.onNodeWithTag("restore-chart-panes").assertDoesNotExist()
        val priceOnly = chart.captureToImage().toPixelMap()
        assertEquals(0, priceOnly.countColor(Color.Yellow, 0 until priceOnly.height))

        doubleClick(mainPoint)
        compose.waitUntil(5_000) { chartValue("panes") == "2" }
        assertEquals(splitRsi, divider("rsi"))
        assertEquals(splitDetail, divider("detail"))

        val detailPoint = Offset(x, splitDetail.center.y - chart.fetchSemanticsNode().boundsInRoot.top + 14f)
        chart.performTouchInput { doubleClick(detailPoint) }
        compose.waitUntil(5_000) { chartValue("pricePane") == "false" && chartValue("panes") == "1" }
        compose.onNodeWithTag("restore-chart-panes").assertDoesNotExist()
        compose.onNodeWithTag("price-axis-menu-button").assertDoesNotExist()
        val detailOnly = chart.captureToImage().toPixelMap()
        assertEquals(0, detailOnly.countColor(Color.Magenta, 0 until detailOnly.height))
        assertTrue(detailOnly.paintedPoint(Color.Yellow, 0 until detailOnly.height).y < splitGuide.y - 50f)
        chart.performKeyInput { pressKey(Key.Escape) }
        compose.waitUntil(5_000) { chartValue("pricePane") == "true" && chartValue("panes") == "2" }
        assertEquals(splitRsi, divider("rsi"))
        assertEquals(splitDetail, divider("detail"))
        assertEquals(barsBefore, chartValue("bars"))
        assertEquals(offsetBefore, chartValue("offset"))
        compose.runOnIdle { assertEquals(0, edits.value) }
    }

    private fun doubleClickPrice() {
        val chart = compose.onNodeWithTag("trading-chart")
        val point = Offset(chart.fetchSemanticsNode().size.width * .76f, chartValue("plotTop").toFloat() + 14f)
        chart.performMouseInput { advanceEventTime(600); click(point); advanceEventTime(60); click(point) }
        compose.waitForIdle()
    }

    private fun verifyPriceOnlyIntervalChanges(replay: Boolean) {
        if (replay) {
            orderAccount.value = "local-historical-replay-run1-main"
            replaySession.value = "run1:false:0"
        }
        configs.value = listOf(IndicatorConfig("ma", IndicatorKind.MA), IndicatorConfig("rsi", IndicatorKind.RSI),
            IndicatorConfig("macd", IndicatorKind.MACD))
        display(paneFractions = mapOf("rsi" to .23f, "macd" to .24f))
        compose.waitUntil(5_000) { chartValue("panes") == "2" }
        val splitBottom = chartValue("plotBottom").toFloat()
        doubleClickPrice()
        val fullBottom = chartValue("plotBottom").toFloat()
        assertTrue(fullBottom > splitBottom)
        fun assertPriceOnly() {
            assertEquals("0", chartValue("panes"))
            assertEquals("true", chartValue("pricePane"))
            assertEquals("1", chartValue("overlays"))
            assertEquals(fullBottom, chartValue("plotBottom").toFloat())
            compose.onNodeWithTag("resize-indicator-rsi").assertDoesNotExist()
            compose.onNodeWithTag("resize-indicator-macd").assertDoesNotExist()
        }
        assertPriceOnly()
        for (interval in listOf(Timeframe.M5, Timeframe.M15, Timeframe.M1)) {
            compose.runOnIdle {
                currentFrame.value = interval
                candles.value = emptyList()
                if (replay) replaySession.value = "run1:false:" + interval.seconds
            }
            compose.waitForIdle()
            // Empty history replaces the canvas, including its pane-count semantics.
            compose.onNodeWithTag("trading-chart").assertDoesNotExist()
            compose.onNodeWithTag("resize-indicator-rsi").assertDoesNotExist()
            compose.onNodeWithTag("resize-indicator-macd").assertDoesNotExist()
            compose.runOnIdle { candles.value = bars.filterIndexed { i, _ -> i % (interval.seconds / Timeframe.MINUTE) == 0 } }
            compose.waitForIdle()
            assertPriceOnly()
        }
        doubleClickPrice()
        assertEquals("2", chartValue("panes"))
        assertEquals(splitBottom, chartValue("plotBottom").toFloat())
        compose.onNodeWithTag("resize-indicator-rsi").assertExists()
        compose.onNodeWithTag("resize-indicator-macd").assertExists()
        compose.runOnIdle { currentFrame.value = Timeframe.M5 }
        compose.waitForIdle()
        assertEquals("2", chartValue("panes"))
    }

    @Test fun priceStaysMaximizedAcrossLiveIntervals() = verifyPriceOnlyIntervalChanges(replay = false)

    @Test fun priceStaysMaximizedAcrossReplayIntervals() = verifyPriceOnlyIntervalChanges(replay = true)

    @Test fun switchingSymbolsDoesNotReopenAPinePaneWhenHistoryArrives() {
        configs.value = listOf(IndicatorConfig("detail", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Detail", overlay=false)
            plot(close)
            plot(close, force_overlay=true)
        """.trimIndent()))
        display(paneFractions = mapOf("detail" to .16f))
        compose.waitUntil(15_000) { chartValue("panes") == "1" && chartValue("overlays") == "1" }
        val split = chartValue("plotBottom")
        doubleClickPrice()
        assertEquals("0", chartValue("panes"))
        compose.runOnIdle {
            currentInstrument.value = instrument.copy(symbol = "OTHER")
            candles.value = emptyList()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("trading-chart").assertDoesNotExist()
        compose.runOnIdle { candles.value = bars }
        // The price plot confirms that the new symbol's script has finished.
        compose.waitUntil(15_000) { chartValue("overlays") == "1" }
        assertEquals("0", chartValue("panes"))
        compose.onNodeWithTag("resize-indicator-detail").assertDoesNotExist()
        doubleClickPrice()
        assertEquals("1", chartValue("panes"))
        assertEquals(split, chartValue("plotBottom"))
    }

    @Test fun priceOnlyLayoutBelongsToOneOpenTabAcrossSymbolSwitches() {
        val first = ChartTabAxis()
        val second = ChartTabAxis()
        tabAxis.value = first
        configs.value = listOf(IndicatorConfig("rsi", IndicatorKind.RSI))
        display()
        compose.waitUntil(5_000) { chartValue("panes") == "1" }
        doubleClickPrice()
        compose.runOnIdle { currentInstrument.value = instrument.copy(symbol = "OTHER") }
        assertEquals("0", chartValue("panes"))
        compose.runOnIdle { tabAxis.value = second }
        assertEquals("1", chartValue("panes"))
        compose.runOnIdle { tabAxis.value = first }
        assertEquals("0", chartValue("panes"))
        doubleClickPrice()
        compose.runOnIdle { currentInstrument.value = instrument }
        assertEquals("1", chartValue("panes"))
    }

    @Test fun replayPinePaneDoesNotReopenWhenItsNewIntervalFinishesLoading() {
        orderAccount.value = "local-historical-replay-run1-main"
        replaySession.value = "run1:false:0"
        configs.value = listOf(IndicatorConfig("detail", IndicatorKind.PINE,
            visibility = IndicatorVisibility(mapOf(IndicatorInterval.MINUTES to IndicatorIntervalRange(through = 5))),
            pineSource = """
                //@version=6
                indicator("Detail", overlay=false)
                plot(close)
                plot(close, force_overlay=true)
            """.trimIndent()))
        display()
        compose.waitUntil(15_000) { chartValue("panes") == "1" && chartValue("overlays") == "1" }
        doubleClickPrice()
        assertEquals("0", chartValue("panes"))
        compose.runOnIdle { currentFrame.value = Timeframe.M15 }
        compose.waitUntil(5_000) { chartValue("overlays") == "0" }
        compose.runOnIdle { currentFrame.value = Timeframe.M5 }
        // The same script paints on both axes. Its price plot confirms the new result really arrived.
        compose.waitUntil(15_000) { chartValue("overlays") == "1" }
        assertEquals("0", chartValue("panes"))
        doubleClickPrice()
        compose.waitUntil(5_000) { chartValue("panes") == "1" }
    }

    @Test fun periodWithNoVisiblePanesKeepsPriceFocusUntilExplicitRestore() {
        configs.value = listOf(IndicatorConfig("rsi", IndicatorKind.RSI, visibility = IndicatorVisibility(
            mapOf(IndicatorInterval.MINUTES to IndicatorIntervalRange(through = 1)))))
        display()
        compose.waitUntil(5_000) { chartValue("panes") == "1" }
        doubleClickPrice()
        fun switchTo(frame: Timeframe) {
            compose.runOnIdle { currentFrame.value = frame }
            compose.waitForIdle()
        }
        switchTo(Timeframe.M5)
        switchTo(Timeframe.M1)
        assertEquals("0", chartValue("panes"))
        switchTo(Timeframe.M5)
        doubleClickPrice()
        switchTo(Timeframe.M1)
        assertEquals("1", chartValue("panes"))
    }

    @Test fun priceFocusEndsOnNewReplayRunOrRemovalOfLastIndicator() {
        orderAccount.value = "local-historical-replay-run1-main"
        replaySession.value = "run1:false:0"
        val rsi = IndicatorConfig("rsi", IndicatorKind.RSI)
        configs.value = listOf(rsi)
        display()
        compose.waitUntil(5_000) { chartValue("panes") == "1" }
        doubleClickPrice()
        assertEquals("0", chartValue("panes"))
        compose.runOnIdle {
            orderAccount.value = "local-historical-replay-run2-main"
            replaySession.value = "run2:false:0"
        }
        compose.waitForIdle()
        assertEquals("1", chartValue("panes"))
        doubleClickPrice()
        compose.runOnIdle { configs.value = emptyList() }
        compose.waitForIdle()
        compose.runOnIdle { configs.value = listOf(rsi) }
        compose.waitForIdle()
        assertEquals("1", chartValue("panes"))
    }

    @Test fun touchOffersRestoreAndReturnsToTheChartIfTheFocusedPaneIsRemoved() {
        val rsi = IndicatorConfig("rsi", IndicatorKind.RSI)
        val macd = IndicatorConfig("macd", IndicatorKind.MACD)
        configs.value = listOf(rsi, macd)
        display(platform = ChartPlatform.ANDROID)
        compose.waitUntil(5_000) { chartValue("panes") == "2" }
        val chart = compose.onNodeWithTag("trading-chart")
        fun focusMacd() {
            val plot = chart.fetchSemanticsNode().boundsInRoot
            val divider = compose.onNodeWithTag("resize-indicator-macd").fetchSemanticsNode().boundsInRoot
            val at = Offset(plot.width * .76f, divider.center.y - plot.top + 20f)
            chart.performTouchInput { doubleClick(at) }
            compose.waitUntil(5_000) { chartValue("pricePane") == "false" && chartValue("panes") == "1" }
        }

        focusMacd()
        compose.onNodeWithTag("restore-chart-panes").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { chartValue("pricePane") == "true" && chartValue("panes") == "2" }
        focusMacd()
        compose.runOnIdle { configs.value = listOf(rsi) }
        compose.waitUntil(5_000) { chartValue("pricePane") == "true" && chartValue("panes") == "1" }
        compose.onNodeWithTag("restore-chart-panes").assertDoesNotExist()
        compose.onNodeWithTag("resize-indicator-rsi").assertExists()
    }

    @Test fun scriptFailureLeavesOtherIndicatorsAndRemovingItClearsTheError() {
        val failing = IndicatorConfig("fail", IndicatorKind.PINE, pineSource = """
            indicator("Bad", overlay=true)
            plot(close[-1])
        """.trimIndent())
        val working = IndicatorConfig("good", IndicatorKind.MA)
        configs.value = listOf(working)
        display()
        fun plotBounds() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().boundsInRoot
        val initial = plotBounds()
        compose.runOnIdle { configs.value = listOf(failing, working) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(initial, plotBounds(), "a script failure must not displace or shrink the plot")
        assertTrue(initial.contains(compose.onNodeWithTag("chart-pine-error").fetchSemanticsNode().boundsInRoot.center))
        assertTrue(chartValue("overlays") == "1")
        compose.onNodeWithText("简单移动平均(20)").assertExists()
        compose.runOnIdle { configs.value = listOf(working) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes().isEmpty() }
        assertEquals(initial, plotBounds())
    }

    @Test fun dismissingAnErrorKeepsThePlotStillAndDoesNotHideTheNextFailure() {
        val first = IndicatorConfig("first", IndicatorKind.PINE, pineSource = "indicator(\"First\")\nplot(close[-1])")
        val next = IndicatorConfig("next", IndicatorKind.PINE, pineSource = "indicator(\"Next\")\nplot(close[-1])")
        configs.value = listOf(first)
        display()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes().isNotEmpty() }
        val plot = compose.onNodeWithTag("trading-chart")
        val before = plot.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("chart-pine-dismiss").performClick()
        compose.onNodeWithTag("chart-pine-error").assertDoesNotExist()
        assertEquals(before, plot.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { configs.value = listOf(next) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chart-pine-error").assertTextContains("Next", substring = true)
    }

    @Test fun namedErrorOpensDetailsAndRoutesToTheRightIndicator() {
        val failing = IndicatorConfig("bad", IndicatorKind.PINE, pineSource = """
            indicator("Broken")
            plot(close[-1])
        """.trimIndent())
        val good = IndicatorConfig("good", IndicatorKind.PINE, pineSource = "indicator(\"Good\")\nplot(close)")
        configs.value = listOf(failing, good)
        var selected: String? = null
        display(editIndicator = { id, _ -> selected = id })
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("chart-pine-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chart-pine-performance").assertExists()
        compose.onNodeWithTag("chart-pine-error").assertTextContains("Broken", substring = true)
            .assertTextContains("第 2 行", substring = true).performClick()
        compose.onNodeWithTag("pine-stats-bad").assertExists()
        compose.onNodeWithTag("pine-stats-good").assertExists()
        compose.onNodeWithTag("pine-stats-edit-bad").performClick()
        compose.runOnIdle { assertEquals("bad", selected) }
        compose.onNodeWithTag("pine-performance-dialog").assertDoesNotExist()
    }

    @Test fun lastBarChangesRefreshPineReadoutAndHidingKeepsItsLabel() {
        val indicator = IndicatorConfig("overlay", IndicatorKind.PINE,
            pineSource = "indicator(\"Live Pine\", overlay=true)\nplot(close + 5)")
        configs.value = listOf(indicator)
        display()
        compose.waitUntil(15_000) { chartValue("overlays") == "1" }
        compose.onNodeWithText(instrument.formatPrice(bars.last().close + 500)).assertExists()
        compose.runOnIdle { candles.value = bars.dropLast(1) + bars.last().copy(close = 11_400, high = 11_425) }
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("119.00")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { configs.value = listOf(indicator.copy(visible = false)) }
        compose.waitUntil(5_000) { chartValue("overlays") == "0" }
        compose.onNodeWithText("Live Pine").assertExists()
        compose.onNodeWithText("119.00").assertDoesNotExist()
    }


    @Test fun foldingBeneathTheIndicatorsWorksWithTheOrderPanelOpen() {
        configs.value = listOf(IndicatorConfig("m", IndicatorKind.MA), IndicatorConfig("r", IndicatorKind.RSI))
        display(ordering = true)
        val toggle = compose.onNodeWithTag("indicator-list-toggle")
        val rows = compose.onNodeWithTag("indicator-legend-list")
        val toggleBounds = toggle.fetchSemanticsNode().boundsInRoot
        val listBounds = rows.fetchSemanticsNode().boundsInRoot
        assertTrue(toggleBounds.top >= listBounds.bottom && toggleBounds.left < listBounds.center.x)
        toggle.performClick().assertTextContains("2")
        rows.assertDoesNotExist()
        assertTrue(chartValue("overlays") == "1" && chartValue("panes") == "1")
        toggle.performClick()
        rows.assertIsDisplayed()
    }

    @Test fun eyeTogglePreservesTheLivePineInterpreter() {
        val indicator = IndicatorConfig("tick-counter", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Live tick counter", overlay=true, precision=0)
            varip int ticks = 0
            if barstate.isrealtime
                ticks += 1
            plot(ticks)
        """.trimIndent())
        quote.value = Quote(10_000, 10_000, bars.last().timeMs)
        configs.value = listOf(indicator)
        display()
        fun hasReadout(text: String) = compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("indicator-row-tick-counter")))
            .fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(15_000) { hasReadout("1") }
        compose.runOnIdle { configs.value = listOf(indicator.copy(visible = false)) }
        compose.waitUntil(5_000) { chartValue("overlays") == "0" }
        compose.runOnIdle { candles.value = bars.dropLast(1) + bars.last().copy(close = 10_200) }
        compose.runOnIdle { configs.value = listOf(indicator) }
        compose.waitUntil(5_000) { hasReadout("2") }
    }

    @Test fun switchingOrderAccountsKeepsRealtimePineState() {
        configs.value = listOf(IndicatorConfig("counter", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Realtime updates", overlay=true, precision=0)
            varip int ticks = 0
            if barstate.isrealtime
                ticks += 1
            plot(ticks)
        """.trimIndent()))
        quote.value = Quote(10_000, 10_000, bars.last().timeMs)
        display()
        fun readout(text: String) = compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("indicator-row-counter")))
            .fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(15_000) { readout("1") }
        compose.runOnIdle { candles.value = bars.dropLast(1) + bars.last().copy(close = 10_200) }
        compose.waitUntil(5_000) { readout("2") }
        compose.runOnIdle { orderAccount.value = "account-2" }
        compose.waitForIdle()
        assertTrue(readout("2"))
        compose.runOnIdle { candles.value = bars.dropLast(1) + bars.last().copy(close = 10_175) }
        compose.waitUntil(5_000) { readout("3") }
    }

    @Test fun outOfRangeIndicatorKeepsItsControlsAndDrawsOnAnAllowedInterval() {
        configs.value = listOf(IndicatorConfig("ma", IndicatorKind.MA, visibility =
            IndicatorVisibility(mapOf(IndicatorInterval.MINUTES to IndicatorIntervalRange(from = 5, through = 15)))))
        display()
        compose.onNodeWithText("周期限制").assertExists()
        compose.onNodeWithTag("indicator-row-ma").assertExists()
        assertTrue(chartValue("overlays") == "0")
        compose.runOnIdle { currentFrame.value = Timeframe.M5 }
        compose.waitUntil(5_000) { chartValue("overlays") == "1" }
        compose.onNodeWithText("周期限制").assertDoesNotExist()
    }

    @Test fun replayChartDoesNotConfirmAnUnfinishedHigherTimeframeBar() {
        val replayQuote = mutableStateOf(Quote(10_000, 10_000, bars.last().timeMs + Timeframe.M1.millis))
        configs.value = listOf(IndicatorConfig("flag", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Replay flag", overlay=true)
            plot(barstate.isconfirmed ? 123 : 456)
        """.trimIndent()))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme {
                    TradingChart("replay", instrument, replayQuote.value, candles.value, Timeframe.M5, {},
                        emptyList(), emptyList(), null, null, null, null, emptyList(), actions,
                        modifier = Modifier.size(720.dp, 460.dp), indicators = configs.value,
                        chrome = ChartChrome(replayAxisSession = "test-replay", sharedToolbar = true,
                            showNavigation = false, desktopAxisStyle = true))
                }
            }
        }
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("456.00")).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { replayQuote.value = replayQuote.value.copy(timeMs = bars.last().timeMs + Timeframe.M5.millis) }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("123.00")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun chartValue(key: String): String = compose.onNodeWithTag("trading-chart").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].split(';').first { it.startsWith("$key:") }.substringAfter(':')

    private fun PixelMap.paintedPoint(color: Color, rows: IntRange): Offset {
        val matches = buildList {
            for (y in rows) for (x in width / 2 until width - 100) {
                val pixel = this@paintedPoint[x, y]
                if (abs(pixel.red - color.red) < .04f && abs(pixel.green - color.green) < .04f && abs(pixel.blue - color.blue) < .04f)
                    add(Offset(x.toFloat(), y.toFloat()))
            }
        }
        assertTrue(matches.isNotEmpty(), "Expected color $color to be visible")
        return matches[matches.size / 2]
    }

    private fun PixelMap.countColor(color: Color, rows: IntRange): Int {
        var count = 0
        for (y in rows) for (x in 30 until width - 90) {
            val at = this[x, y]
            if (abs(at.red - color.red) < .1f && abs(at.green - color.green) < .1f && abs(at.blue - color.blue) < .1f) count++
        }
        return count
    }
}
