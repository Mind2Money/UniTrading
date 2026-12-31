package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

/** Synthetic market data only: screen fit, access to every tool, and subscription cleanup. */
@OptIn(ExperimentalTestApi::class)
class OrderFlowUiTest {
    private val mes = Instrument("MESZ6", "Micro E-mini S&P 500", "期货", 2, 25, 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, quantityUnit = "张", quantityDecimals = 0)
    private val source = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
    private val at = 1_798_589_000_000L

    private fun snapshot(spec: Instrument = mes): OrderFlowSnapshot {
        val base = if (spec == mes) 550_000L else source.market.value.quotes.getValue(spec.symbol).bid
        val trades = (0..149).map { index ->
            MarketTrade(at + index * 6_000L, base + (index % 9 - 4) * spec.tickSize,
                if (index % 7 == 0) (index % 60 + 30L) else (index % 12 + 1).toLong(), when (index % 5) { 0 -> null; 1, 2 -> Side.SELL; else -> Side.BUY })
        }
        return OrderFlowSnapshot(spec.executionSymbol, trades,
            bids = (0..9).map { DepthLevel(base - it * spec.tickSize, (it * 13 + 7).toLong()) },
            asks = (1..10).map { DepthLevel(base + it * spec.tickSize, (it * 11 + 5).toLong()) },
            bestBid = DepthLevel(base, 7), bestAsk = DepthLevel(base + spec.tickSize, 16),
            depthStatus = DepthStatus.AVAILABLE, connected = true, startedAtMs = at, statusMessage = "实时行情")
    }

    private fun plugin(flow: MutableStateFlow<OrderFlowSnapshot>, onWatch: (String?) -> Unit = {}) = object : BrokerPlugin by source {
        override val marketData = object : MarketDataSource {
            override val provider = MarketProvider.RITHMIC
            override fun trades(symbol: String) = kotlinx.coroutines.flow.flow {
                val spec = if (symbol == mes.symbol) mes else source.instruments.first { it.symbol == symbol }
                val contract = TradeContract(MarketSession(provider), spec, CmeElectronicSession(at - 1000, at + 4_000_000))
                onWatch(symbol)
                try {
                    flow.collect { update ->
                        emit(if (update.connected) TradeBatch(contract, TapeStatus.LIVE,
                            added = update.trades.mapIndexed { i, trade -> TapePrint(i + 1L, trade) },
                            truncated = update.truncated) else TradeBatch(null, TapeStatus.DISCONNECTED))
                    }
                } finally { onWatch(null) }
            }
        }
    }

    private fun ComposeUiTest.loaded(tag: String) {
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        val file = File("../artifacts/orderflow/$name.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", file)
    }

    private fun ComposeUiTest.revealStudyActions(tag: String) {
        loaded("$tag-minimize")
        onNodeWithTag("$tag-minimize").performMouseInput { moveTo(center) }
        waitForIdle()
    }

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.assertMaterialRailItems(items: List<Pair<String, String>>) {
        val rail = bounds("desktop-panel-rail")
        var previousTag: String? = null
        items.forEach { (tag, label) ->
            onNodeWithTag("$tag-item").performScrollTo().assertIsDisplayed()
            val item = bounds("$tag-item")
            assertTrue(item.height >= 56f, "$label has room for its toggle and visible label")
            previousTag?.let { assertTrue(item.top >= bounds("$it-item").bottom, "Rail entries do not overlap") }
            assertTrue(item.left >= rail.left && item.right <= rail.right + 1f)
            previousTag = tag
            onNode(hasText(label) and hasAnyAncestor(hasTestTag("$tag-item")), useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag(tag).assertIsDisplayed()
            val button = bounds(tag)
            assertTrue(button.width >= 48f && button.height >= 48f, "$label keeps a 48dp touch target")
        }
    }

    @Test fun activeChartCandleOverridesAreIndependentAndResetWithTheWorkspace() = runDesktopComposeUiTest(width = 800, height = 600) {
        val theme = ThemeSettings(ThemePreset.LIGHT)
        val base = themePalette(theme, desktop = true)
        var overrides by mutableStateOf(emptyMap<String, String>())
        var rendered: TradingPalette? = null
        setContent {
            TradingTheme(theme) {
                val palette = rememberChartPalette(overrides)
                SideEffect { rendered = palette }
            }
        }
        runOnIdle {
            assertEquals(base, rendered)
            overrides = mapOf("UP" to "#123456", "DOWN" to "#654321", "UP_BORDER" to "#2468AC",
                "DOWN_BORDER" to "#CA8642", "UP_WICK" to "#432156", "DOWN_WICK" to "#214365")
        }
        runOnIdle {
            val current = checkNotNull(rendered)
            assertEquals(listOf("#123456", "#654321", "#2468AC", "#CA8642", "#432156", "#214365"),
                listOf(current.UpBody, current.DownBody, current.UpBorder, current.DownBorder,
                    current.UpWick, current.DownWick).map { colorHex(it) })
            assertEquals(base.sideColor(Side.BUY), current.sideColor(Side.BUY))
            assertEquals(base.sideColor(Side.SELL), current.sideColor(Side.SELL))
            overrides = mapOf("UP_WICK" to "#432156", "DOWN" to "invalid")
        }
        runOnIdle {
            assertEquals(base.copy(UpWick = checkNotNull(com.unitrading.chart.parseHexColor("#432156"))), rendered)
            overrides = emptyMap()
        }
        runOnIdle { assertEquals(base, rendered) }
    }

    @Test fun themeChangesKeepTheActiveViewAndSubscription() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
        var theme by mutableStateOf(ThemeSettings(ThemePreset.LIGHT))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme(theme) {
                    Box(Modifier.requiredSize(1000.dp, 800.dp)) {
                        OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {})
                    }
                }
            }
        }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-tab-BUBBLES").performClick()
        loaded("flow-bubble-plot")
        val custom = ThemeSettings(ThemePreset.LIGHT, mapOf("SURFACE" to "#F3F0EB", "CHART" to "#FFF9F1",
            "RISE" to "#01539B", "FALL" to "#9C380E", "PROFIT" to "#008842", "LOSS" to "#DD0022"))
        for (next in listOf(ThemeSettings(ThemePreset.LIGHT), ThemeSettings(ThemePreset.DARK),
            ThemeSettings(ThemePreset.TRADINGV), custom)) {
            runOnIdle { theme = next }
            waitForIdle()
            val palette = themePalette(next)
            val panel = onNodeWithTag("order-flow-panel").captureToImage().toAwtImage()
            assertEquals(palette.Surface.toArgb(), panel.getRGB(2, 2))
            val chart = onNodeWithTag("flow-bubble-plot").captureToImage().toAwtImage()
            assertTrue((2..20).any { chart.getRGB(it, 2) == palette.Chart.toArgb() })
            assertEquals(palette.UpText, palette.sideColor(Side.BUY))
            assertEquals(palette.Up, palette.bubbleText(Side.BUY))
            assertEquals(palette.Down, palette.bubbleText(Side.SELL))
            assertEquals(palette.Muted, palette.bubbleText(null))
            assertEquals(palette.DownText, palette.flowColor(-1L))
            assertEquals(palette.Muted, palette.sideColor(null))
            capture("theme-${next.preset.name}-${next.colors.size}")
        }
        assertEquals(listOf(mes.symbol), watched.toList())
    }

    @Test fun stackedBuysAndHighAbsorptionShareOneLiveFootprint() = runDesktopComposeUiTest(width = 1100, height = 680) {
        val minute = Timeframe.M1.millis
        val first = at - at % minute + minute
        val context = listOf(-6..-2, -4..0, 1 downTo -3, -4..-1, -2..2, 1 downTo -1)
        val start = first + context.size * minute
        val base = 550_000L
        val high = base + 3 * mes.tickSize
        val trades = buildList {
            // Balanced preceding bars give the last minute a price ladder and a CVD history.
            context.forEachIndexed { i, path ->
                val time = first + i * minute
                path.forEachIndexed { j, row ->
                    val price = base + row * mes.tickSize
                    if (row != maxOf(path.first, path.last))
                        add(MarketTrade(time + j * 4_000, price, 11L + (i + 3 * j) % 9, Side.SELL))
                    if (row != minOf(path.first, path.last))
                        add(MarketTrade(time + j * 4_000 + 1_000, price, 11L + (3 * i + j) % 9, Side.BUY))
                }
            }
            // Three diagonal comparisons: 15/5, 18/6 and 39/7. The high trades only on the ask.
            add(MarketTrade(start, base, 5, Side.SELL))
            add(MarketTrade(start + 5_000, base + mes.tickSize, 15, Side.BUY))
            add(MarketTrade(start + 10_000, base + mes.tickSize, 6, Side.SELL))
            add(MarketTrade(start + 15_000, high - mes.tickSize, 18, Side.BUY))
            add(MarketTrade(start + 20_000, high, 39, Side.BUY))
            add(MarketTrade(start + 25_000, high - mes.tickSize, 7, Side.SELL))
        }
        val watched = CopyOnWriteArrayList<String?>()
        val flow = MutableStateFlow(snapshot().copy(trades = trades))
        val broker = plugin(flow) { watched += it }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                Box(Modifier.requiredSize(1100.dp, 680.dp)) { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
            }
        } }
        loaded("flow-auction-ABSORPTION")
        onAllNodesWithTag("flow-stack-BUY", useUnmergedTree = true).assertCountEquals(3)
        val topCell = "flow-cell-$start-$high"
        onNode(hasTestTag("flow-auction-ABSORPTION") and hasAnyAncestor(hasTestTag(topCell)),
            useUnmergedTree = true).assertIsDisplayed()
        // Delta % = (72 - 18) / 90.
        onNode(hasText("+60.0%") and hasAnyAncestor(hasTestTag("flow-delta-percent")),
            useUnmergedTree = true).assertIsDisplayed()
        capture("desktop-stacked-absorption")
        onNodeWithTag(topCell).performClick()
        onNodeWithTag("flow-cell-detail").assertIsDisplayed().performClick()
        // Returning to the high withdraws the candidate without resetting the tape subscription.
        runOnIdle { flow.value = flow.value.copy(trades = trades + MarketTrade(start + 30_000, high, 4, Side.BUY)) }
        waitUntil(timeoutMillis = 15_000L) {
            onAllNodesWithTag("flow-auction-ABSORPTION", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        onAllNodesWithTag("flow-stack-BUY", useUnmergedTree = true).assertCountEquals(3)
        assertEquals(listOf(mes.symbol), watched.toList())
    }

    @Test fun analysisControlsChangeRulesWithoutResubscribing() = runDesktopComposeUiTest(width = 768, height = 880) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme { Box(Modifier.requiredSize(768.dp, 880.dp)) {
                OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {})
            } }
        } }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-settings").performClick()
        loaded("flow-ratio")
        onNodeWithTag("flow-ratio").performClick()
        loaded("flow-ratio-400")
        onNodeWithTag("flow-ratio-400").performClick()
        onNodeWithTag("flow-ratio").assertTextContains("400%")
        onNodeWithTag("flow-settings-done").performScrollTo().performClick()
        onNodeWithTag("flow-comparison").performScrollTo().performClick()
        loaded("flow-comparison-HORIZONTAL")
        onNodeWithTag("flow-comparison-HORIZONTAL").performClick()
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        onNodeWithTag("flow-merge").assertDoesNotExist()
        onNodeWithTag("flow-period").assertDoesNotExist()
        onNodeWithTag("flow-settings").performClick()
        onNodeWithTag("flow-merge").performScrollTo().performClick()
        onNodeWithTag("flow-adjacent").performScrollTo().assertIsDisplayed()
        onNodeWithTag("flow-bubble-min-custom").performScrollTo().assertTextContains("30")
        onNodeWithTag("flow-sweep-price").performScrollTo().assertTextContains("首末中价")
        onNodeWithTag("flow-adjacent").performScrollTo().assertTextContains("5 ms").performClick()
        loaded("flow-gap-input")
        onNodeWithTag("flow-gap-input").performTextReplacement("1001")
        onNodeWithTag("flow-gap-apply").assertIsNotEnabled()
        onNodeWithTag("flow-gap-input").performTextReplacement("17")
        onNodeWithTag("flow-gap-apply").performClick()
        onNodeWithTag("flow-adjacent").assertTextContains("17 ms").performClick()
        loaded("flow-gap-10")
        onNodeWithTag("flow-gap-10").performClick()
        onNodeWithTag("flow-adjacent").assertTextContains("10 ms").performClick()
        loaded("flow-gap-auto")
        onNodeWithTag("flow-gap-auto").performClick()
        onNodeWithTag("flow-adjacent").assertTextContains("自动")
        waitUntil(timeoutMillis = 5_000L) { onAllNodes(hasTestTag("flow-adjacent") and hasText("5 ms")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("flow-alignment").performScrollTo().performClick()
        loaded("flow-alignment-true")
        onNodeWithTag("flow-alignment-true").performClick()
        onNodeWithTag("flow-window").performScrollTo().performClick()
        loaded("flow-window-MS_100")
        onNodeWithTag("flow-window-MS_100").performClick()
        onNodeWithTag("flow-alignment").performScrollTo().performClick()
        loaded("flow-alignment-false")
        onNodeWithTag("flow-alignment-false").performClick()
        onNodeWithTag("flow-alignment").performScrollTo().performClick()
        loaded("flow-alignment-null")
        onNodeWithTag("flow-alignment-null").performClick()
        onNodeWithTag("flow-adjacent").performScrollTo().assertTextContains("自动")
        onNodeWithTag("flow-settings-done").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        assertEquals(listOf(mes.symbol), watched.toList())
    }

    @Test fun oppositeFillsShareTheCandleCenterAndSelectionWinsAtTheSamePrice() =
        runDesktopComposeUiTest(width = 1000, height = 800) {
            val minute = (at.floorDiv(60_000) + 1) * 60_000
            val prints = listOf(
                MarketTrade(minute + 100, 550_000, 40, Side.BUY),
                MarketTrade(minute + 59_900, 550_000, 30, Side.SELL),
                MarketTrade(minute + 60_000, 550_050, 1, Side.BUY),
                MarketTrade(minute + 61_000, 549_950, 1, Side.SELL),
                MarketTrade(minute + 120_000, 550_000, 1, Side.BUY),
            )
            val broker = plugin(MutableStateFlow(snapshot().copy(trades = prints)))
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
            } }
            loaded("orderflow-footprint-bars")
            onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
            loaded("flow-bubble-plot")
            // With the details list open at this width, statistics start collapsed.
            onNodeWithTag("flow-bubble-stats-toggle").performClick()
            loaded("flow-bubble-summary")
            onNodeWithTag("flow-bubble-overlap").assertDoesNotExist()
            onNodeWithTag("flow-settings").performClick()
            onNodeWithTag("flow-settings-display").performClick()
            onNodeWithTag("flow-hide-overlaps").assertIsOff().performClick()
            onNodeWithTag("flow-settings-done").performScrollTo().performClick()
            loaded("flow-bubble-overlap")
            val plot = onNodeWithTag("flow-bubble-plot")
            val center = Offset((bounds("flow-bubble-plot").width - 68f) / 2f - 104f,
                bounds("flow-bubble-plot").height / 2f)
            // Neither the start nor the end of this minute is a separate trade target.
            plot.performTouchInput { click(Offset(30f, center.y)) }
            onNodeWithTag("flow-bubble-detail").assertDoesNotExist()
            plot.performTouchInput { click(center) }
            val detail = onNodeWithTag("flow-bubble-detail")
            detail.assertIsDisplayed().assertTextContains("40 张").performClick()
            // With packing enabled the smaller sell is hidden but can own the identical hit target.
            onNodeWithTag("flow-large-0").performClick()
            detail.assertIsDisplayed().assertTextContains("30 张")
            plot.performTouchInput { click(center) }
            detail.assertDoesNotExist()
        }

    private fun panelTest(width: Int, height: Int, name: String) = runDesktopComposeUiTest(width = width, height = height) {
        val flow = MutableStateFlow(snapshot())
        val broker = plugin(flow)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme { Box(Modifier.requiredSize(width.dp, height.dp)) { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) } }
        } }
        onNodeWithTag("order-flow-panel").assertIsDisplayed()
        onNodeWithTag("close-order-flow").assertIsDisplayed()
        loaded("orderflow-footprint-bars")
        for (tool in listOf("FOOTPRINT", "PROFILE", "DELTA", "TAPE", "BUBBLES")) {
            onNodeWithTag("flow-tab-$tool").performScrollTo().performClick()
            if (tool == "FOOTPRINT") {
                val fixed = bounds("orderflow-price-header")
                onNodeWithTag("orderflow-footprint-bars").performTouchInput { swipeLeft() }
                assertEquals(fixed, bounds("orderflow-price-header"))
                onNodeWithTag("orderflow-price-header").assertIsDisplayed()
                onNodeWithTag("orderflow-footprint-price-550025").assertIsDisplayed()
            }
            if (tool == "BUBBLES") {
                loaded("flow-bubble-plot")
                if (width > 670) {
                    loaded("flow-large-0")
                    onNodeWithTag("flow-large-0").performClick()
                    onNodeWithTag("flow-bubble-detail").assertIsDisplayed()
                    capture("$name-selected-bubble")
                    onNodeWithTag("flow-bubble-detail").performClick()
                    onNodeWithTag("flow-sort-size").performClick()
                    loaded("flow-large-0")
                }
                capture("$name-bubbles")
                if (width == 1000) {
                    // Tap the first candle's center at its lowest traded price.
                    val count = flow.value.trades.map { it.timeMs.floorDiv(60_000) }.distinct().size
                    onNodeWithTag("flow-bubble-plot").performTouchInput {
                        val plot = this.width - 68f
                        val edge = BubbleColumns(plot).inset(count) * plot
                        click(Offset(edge + (plot - 2 * edge) / (2 * count), this.height - minOf(68f, this.height * .23f)))
                    }
                    onNodeWithTag("flow-bubble-detail").assertIsDisplayed().performClick()
                }
                onNodeWithTag("flow-settings").performClick()
                onNodeWithTag("flow-merge").performScrollTo().performClick()
                loaded("flow-bubble-plot")
                onNodeWithTag("flow-bubble-grid").performScrollTo().performClick()
                onNodeWithTag("flow-settings-done").performScrollTo().performClick()
                loaded("flow-footprint-dot")
                onAllNodesWithTag("flow-footprint-dot", useUnmergedTree = true).onFirst().assertIsDisplayed()
                capture("$name-bubble-grid")
            }
            onNodeWithTag("close-order-flow").assertIsDisplayed()
            val panel = onNodeWithTag("order-flow-panel").fetchSemanticsNode().boundsInRoot
            val close = onNodeWithTag("close-order-flow").fetchSemanticsNode().boundsInRoot
            assertTrue(close.left >= panel.left && close.right <= panel.right + 1f)
            assertTrue(close.top >= panel.top && close.bottom <= panel.bottom + 1f)
            if (tool != "BUBBLES") capture("$name-${tool.lowercase()}")
        }
        onNodeWithTag("flow-tab-TAPE").performScrollTo().performClick()
        loaded("orderflow-tape-state")
        onNodeWithTag("flow-tape-min-size").performTextReplacement("10")
        loaded("orderflow-tape-state")
        onNodeWithTag("flow-tape-pause").performClick()
        runOnIdle { flow.value = flow.value.copy(trades = flow.value.trades.drop(1) + MarketTrade(at + 1_000_000, 550_000, 99, Side.BUY),
            truncated = true, startedAtMs = at + 6_000) }
        onNodeWithTag("orderflow-tape-state").assertTextContains("显示已暂停", substring = true)
        onAllNodesWithText("99").assertCountEquals(0)
        capture("$name-tape-paused")
        onNodeWithTag("flow-tape-pause").performClick()
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithText("99").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("99").assertIsDisplayed()
    }

    @Test fun narrowDesktopPanelCanReachAllTools() = panelTest(368, 580, "split")
    @Test fun shortDesktopPanelCanReachAllTools() = panelTest(840, 400, "landscape")
    @Test fun tabletCanReachAllTools() = panelTest(768, 1024, "tablet")
    @Test fun desktopCanReachAllTools() = panelTest(1000, 800, "desktop")

    @Test fun tabletCanOpenFourChartLayout() = runDesktopComposeUiTest(width = 800, height = 1000) {
        val broker = plugin(MutableStateFlow(snapshot(source.instruments.first())))
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(800.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("chart-layout-menu").performClick()
        onNodeWithTag("chart-layout-FOUR_GRID").performClick()
        onAllNodesWithTag("trading-chart").assertCountEquals(4)
    }

    @Test fun chartLayersDoNotExposeRetiredDepthPanel() = runDesktopComposeUiTest(width = 412, height = 860) {
        val spec = source.instruments.first()
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot(spec))) { watched += it }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(412.dp, 860.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("chart-layers").performScrollTo().performClick()
        onNodeWithText("DOM 盘口").assertDoesNotExist()
        waitUntil(timeoutMillis = 5_000L) { watched.lastOrNull() == null }
        onNodeWithTag("dom-panel").assertDoesNotExist()
    }

    @Test fun desktopDoesNotReserveDepthPanel() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val spec = source.instruments.first()
        val broker = plugin(MutableStateFlow(snapshot(spec)))
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("chart-layers").performClick()
        onNodeWithText("DOM 盘口").assertDoesNotExist()
        onNodeWithTag("chart-layers").performClick()
        onNodeWithTag("rail-dom").assertDoesNotExist()
    }

    private fun phone(width: Int, height: Int) = runDesktopComposeUiTest(width = width, height = height) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot(source.instruments.first()))) { watched += it }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        onNodeWithTag("rail-order-flow").assertDoesNotExist()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        assertTrue(watched.isEmpty())
    }

    @Test fun phonePortraitHasNoAnalysisOrFeed() = phone(412, 860)
    @Test fun phoneLandscapeHasNoAnalysisOrFeed() = phone(860, 412)

    @Test fun unsupportedBrokersKeepTheCurrentWorkspace() = runDesktopComposeUiTest(width = 412, height = 860) {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(source)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(412.dp, 860.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        onNodeWithTag("trading-chart").assertIsDisplayed()
    }

    private fun ComposeUiTest.openFlowTab(touch: Boolean = false) {
        fun press(tag: String) {
            val node = onNodeWithTag(tag).let { if (tag == "workspace-order-flow") it.performScrollTo() else it }
            if (touch) node.performTouchInput { click() } else node.performClick()
        }
        press("chart-new-workspace")
        press("workspace-order-flow")
        if (!touch) loaded("order-flow-panel")
    }

    @Test fun rightPaneChangesOnlyItsPriceModeUntilAppliedToAll() =
        runDesktopComposeUiTest(width = 1800, height = 1000) {
            val spec = source.instruments.first()
            val broker = plugin(MutableStateFlow(snapshot(spec))) {}
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1800.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            val panels = runtime.desktopLayout.preferences.value
            onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
            onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
            onNodeWithTag("split-cell-split1").performTouchInput { click() }
            fun click(tag: String) = onNodeWithTag(tag).performScrollTo().performClick()
            click("open-settings")
            click("settings-nav-SETTINGS_APPEARANCE")
            click("settings-bid-ask")
            val prefs = runtime.chartPreferences.preferences
            waitUntil(timeoutMillis = 8000) { prefs.value.axisForLayout("split1").bidAskLines }
            kotlin.test.assertFalse(prefs.value.axisForLayout("main").bidAskLines)
            click("settings-bid-ask-all")
            waitUntil(timeoutMillis = 8000) { prefs.value.axisForLayout("main").bidAskLines }
            click("settings-bid-ask")
            waitUntil(timeoutMillis = 8000) { !prefs.value.axisForLayout("split1").bidAskLines }
            assertTrue(prefs.value.axisForLayout("main").bidAskLines)
            click("settings-extremes")
            waitUntil(timeoutMillis = 8000) { prefs.value.axisForLayout("split1").showExtremes }
            kotlin.test.assertFalse(prefs.value.axisForLayout("main").showExtremes)
            click("settings-extremes-all")
            waitUntil(timeoutMillis = 8000) { prefs.value.axisForLayout("main").showExtremes }
            click("settings-extremes")
            waitUntil(timeoutMillis = 8000) { !prefs.value.axisForLayout("split1").showExtremes }
            assertTrue(prefs.value.axisForLayout("main").showExtremes)
            assertTrue(prefs.value.axisForLayout("main").bidAskLines)
            kotlin.test.assertFalse(prefs.value.axisForLayout("split1").bidAskLines)
        }

    private fun ComposeUiTest.split(layout: String) {
        onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        onNodeWithTag("chart-layout-$layout").performScrollTo().performClick()
    }

    @Test fun newFlowCellsCloneTheRootOnceAndReopenWithIndependentToolsOnOneTape() =
        runDesktopComposeUiTest(width = 1860, height = 1080) {
            val spec = source.instruments.first()
            val watched = CopyOnWriteArrayList<String?>()
            val broker = plugin(MutableStateFlow(snapshot(spec))) { watched += it }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            installTwo(runtime, flowToolsId("main","main"))
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1860.dp, 1080.dp)) { TradingScreen(runtime) }
            } }
            onNodeWithTag("rail-order-flow").performClick()
            loaded("flow-bubble-delta-minimize")
            onNodeWithTag("flow-bubble-delta-minimize").performClick()
            loaded("flow-bubble-delta-collapsed")
            split("TWO_COLUMNS")
            loaded("pane-order-flow-split1")
            val prefs = runtime.chartPreferences.preferences
            waitUntil(timeoutMillis = 10_000) { prefs.value.chartOrderFlows.size == 2 }
            val initial = prefs.value.chartOrderFlows.getValue("main")
            assertEquals(initial, prefs.value.chartOrderFlows["split1"])
            onAllNodesWithTag("flow-bubble-delta-collapsed").assertCountEquals(2)
            val root = runtime.indicatorsForChart(flowToolsId("main","main"))
            val second = runtime.indicatorsForChart(flowToolsId("split1","split1"))
            assertEquals(root.settings.value, second.settings.value)
            kotlin.test.assertNotSame(root.settings.value.indicators[1], second.settings.value.indicators[1])
            kotlinx.coroutines.runBlocking { second.apply(com.unitrading.app.IndicatorSettings()) }
            onNodeWithTag("pane-order-flow-split1").performTouchInput { click() }
            onAllNodesWithTag("flow-tab-FOOTPRINT")[1].performScrollTo().performClick()
            loaded("orderflow-footprint-bars")
            waitUntil(timeoutMillis = 10_000) { prefs.value.chartOrderFlows["split1"] != initial }
            val edited = prefs.value.chartOrderFlows.getValue("split1")
            assertEquals(initial, prefs.value.chartOrderFlows["main"])
            split("THREE_COLUMNS")
            loaded("pane-order-flow-split2")
            waitUntil(timeoutMillis = 10_000) { prefs.value.chartOrderFlows["split2"] == initial }
            assertEquals(edited, prefs.value.chartOrderFlows["split1"])
            assertEquals(root.settings.value, runtime.indicatorsForChart(flowToolsId("split2","split2")).settings.value)
            split("SINGLE")
            loaded("flow-bubble-plot")
            split("FOUR_GRID")
            loaded("pane-order-flow-split3")
            waitUntil(timeoutMillis = 10_000) { prefs.value.chartOrderFlows["split3"] == initial }
            assertEquals(edited, prefs.value.chartOrderFlows["split1"])
            assertTrue(second.settings.value.indicators.isEmpty())
            assertEquals(listOf(spec.symbol), watched.toList())
            val saved = prefs.value.chartOrderFlows
            runOnIdle { runtime.reloadChartWorkspace(false) }
            loaded("pane-order-flow-split3")
            loaded("orderflow-footprint-bars")
            onAllNodesWithTag("flow-bubble-delta-collapsed").assertCountEquals(3)
            assertEquals(saved, runtime.chartPreferences.preferences.value.chartOrderFlows)
            assertTrue(runtime.indicatorsForChart(flowToolsId("split1","split1")).settings.value.indicators.isEmpty())
        }

    @Test fun ordinaryStudiesCopyFoldsAndSizesOnlyOnFirstSplit() =
        runDesktopComposeUiTest(width = 1680, height = 1000) {
            val runtime = workspaceWithOrders()
            installTwo(runtime, "main")
            kotlinx.coroutines.runBlocking {
                runtime.chartPreferences.setIndicatorPaneFractions(mapOf("rsi1" to .18f, "rsi2" to .21f))
                runtime.chartPreferences.setChartLegendCollapsed("main", true)
                runtime.chartPreferences.setChartIndicatorListCollapsed("main", true)
            }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1680.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            loaded("chart-study-rsi1-minimize")
            onNodeWithTag("chart-study-rsi1-minimize").performClick()
            split("TWO_COLUMNS")
            loaded("split-cell-split1")
            val prefs = runtime.chartPreferences.preferences
            waitUntil(timeoutMillis = 10_000) { "rsi1" in prefs.value.studyPanesFor("split1").folded }
            assertEquals(.21f, prefs.value.studyPanesFor("split1").fractions["rsi2"])
            assertEquals(true, prefs.value.chartLegendCollapsed["split1"])
            assertEquals(true, prefs.value.chartIndicatorListCollapsed["split1"])
            onAllNodesWithTag("chart-study-rsi1-collapsed").assertCountEquals(2)
            onAllNodesWithTag("chart-study-rsi1-minimize")[1].performClick()
            waitUntil(timeoutMillis = 10_000) { "rsi1" !in prefs.value.studyPanesFor("split1").folded }
            assertTrue("rsi1" in prefs.value.studyPanesFor("main").folded)
            split("SINGLE")
            split("THREE_COLUMNS")
            loaded("split-cell-split2")
            onAllNodesWithTag("chart-study-rsi1-collapsed").assertCountEquals(2)
            runOnIdle { runtime.reloadChartWorkspace(false) }
            loaded("split-cell-split2")
            onAllNodesWithTag("chart-study-rsi1-collapsed").assertCountEquals(2)
            assertTrue("rsi1" !in runtime.chartPreferences.preferences.value.studyPanesFor("split1").folded)
        }

    @Test fun firstDrawingPressCanTargetAnySplitWithoutFirstSelectingIt() =
        runDesktopComposeUiTest(width = 1800, height = 1000) {
            val broker = plugin(MutableStateFlow(snapshot(source.instruments.first())))
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1800.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            split("TWO_COLUMNS")
            val left = runtime.drawingsForChart("main")
            val right = runtime.drawingsForChart("split1")
            val flow = runtime.drawingsForChart(flowToolsId("split1", "split1"))
            fun tool(name: String) {
                val tool = com.unitrading.chart.drawing.DrawingTool.valueOf(name)
                runOnIdle { if (!left.isFavorite(tool)) left.toggleFavorite(tool) }
                loaded("favorite-$name")
                onNodeWithTag("favorite-$name").performClick()
                waitForIdle()
            }
            fun place(id: String, x: Float = .37f, y: Float = .41f) {
                val plot = if (id == "flow") onNodeWithTag("flow-bubble-plot") else
                    onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("chart-view-$id")))
                plot.performMouseInput { click(Offset(width * x, height * y)) }
                waitForIdle()
            }
            loaded("chart-view-split1")
            place("main")
            tool("TREND_LINE")
            place("split1")
            assertTrue(left.tool == null && left.drawings.isEmpty() && right.draft != null)
            place("split1", .62f, .61f)
            assertEquals("TREND_LINE", right.drawings.single().tool.name)
            assertTrue(right.tool == null)
            onNodeWithTag("rail-order-flow").performClick()
            loaded("flow-bubble-plot")
            place("main")
            tool("HORIZONTAL_LINE")
            place("flow")
            assertEquals("HORIZONTAL_LINE", flow.drawings.single().tool.name)
            assertTrue(left.drawings.isEmpty() && right.drawings.size == 1)
            tool("TREND_LINE")
            place("main")
            place("main", .63f, .54f)
            assertEquals("TREND_LINE", left.drawings.single().tool.name)
            assertEquals(1, flow.drawings.size)
            onNodeWithTag("drawing-keep").performClick()
            tool("HORIZONTAL_LINE")
            place("flow", .49f, .26f)
            assertTrue(left.tool == null && flow.tool?.name == "HORIZONTAL_LINE")
            place("main", .6f, .71f)
            assertEquals(2, flow.drawings.size)
            assertEquals(2, left.drawings.size)
            assertTrue(flow.tool == null && left.tool?.name == "HORIZONTAL_LINE")
            runOnIdle { left.cancelTool() }
        }

    @Test fun railTogglesOnlySelectedCellAndPlusKeepsTheSplit() =
        runDesktopComposeUiTest(width = 1800, height = 1000) {
            val spec = source.instruments.first()
            val broker = plugin(MutableStateFlow(snapshot(spec))) {}
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1800.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            val panels = runtime.desktopLayout.preferences.value
            onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
            onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
            onNodeWithTag("split-cell-split1").performTouchInput { click() }
            val rail = onNodeWithTag("rail-order-flow")
            rail.assertIsOff().performClick()
            loaded("flow-bubble-plot")
            rail.assertIsOn()
            onNodeWithTag("chart-view-main").assertIsDisplayed()
            onNodeWithTag("pane-order-flow-split1").assertIsDisplayed()
            onAllNodesWithTag("drawing-toolbar", true).assertCountEquals(1)
            onNodeWithTag("workspace-tab-order-flow").assertDoesNotExist()
            onNodeWithTag("chart-layout-menu").assertIsDisplayed()
            onNodeWithTag("split-cell-main").performTouchInput { click() }
            rail.assertIsOff().performClick()
            onNodeWithTag("pane-order-flow-main").assertIsDisplayed()
            onNodeWithTag("pane-order-flow-split1").assertIsDisplayed()
            onAllNodesWithTag("drawing-toolbar", true).assertCountEquals(1)
            rail.assertIsOn().performClick()
            onNodeWithTag("chart-view-main").assertIsDisplayed()
            onNodeWithTag("pane-order-flow-split1").performTouchInput { click() }
            rail.assertIsOn()
            openFlowTab()
            loaded("workspace-flow-c1")
            onNodeWithTag("close-workspace-c1").performClick()
            onNodeWithTag("pane-order-flow-split1").assertIsDisplayed()
            onAllNodesWithTag("drawing-toolbar", true).assertCountEquals(1)
            rail.assertIsOn().performClick()
            rail.assertIsOff()
            onNodeWithTag("chart-view-split1").assertIsDisplayed()
            onNodeWithTag("chart-view-main").assertIsDisplayed()
            onNodeWithTag("order-flow-panel").assertDoesNotExist()
            assertEquals(panels, runtime.desktopLayout.preferences.value)
        }

    @Test fun titleBarCanSwitchBetweenChartCopyAndOrderFlowWithoutReplacingTheChart() =
        runDesktopComposeUiTest(width = 1600, height = 1000) {
            val spec = source.instruments.first()
            val broker = plugin(MutableStateFlow(snapshot(spec)))
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            val slot = DesktopTitleBarSlot()
            val dock = CopyDock(rail = { open, toggle -> CopyRailButton(open, 0, false, toggle) }, panel = {})
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalDesktopTitleBarSlot provides slot,
                    LocalCopyDock provides dock) {
                    androidx.compose.foundation.layout.Column {
                        Box(Modifier.requiredSize(1600.dp, 40.dp)) {
                            val tabs = slot.tabs ?: return@Box
                            TradingTheme {
                                WorkspaceTabStrip(tabs.tabs, tabs.selected, slot::select, slot::detach, slot::close, slot::reorder,
                                    Modifier, canDetach = tabs.canDetach, touchSized = tabs.touchSized, onAdd = slot::add,
                                    canAdd = tabs.canAdd, titleBarStyle = true, launcher = tabs.launcher)
                            }
                        }
                        TradingScreen(runtime)
                    }
                }
            }
            openFlowTab()
            onNodeWithTag("workspace-flow-c1", useUnmergedTree = true).assertTextEquals("订单流")
            onNodeWithTag("workspace-symbol-c1", useUnmergedTree = true).assertTextEquals(spec.symbol)
            onNodeWithTag("workspace-price-c1", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("detach-workspace-c1").assertIsDisplayed()
            onNodeWithTag("rail-copy").performScrollTo().performClick()
            onNodeWithTag("copy-warning-continue").performClick()
            onNodeWithTag("workspace-tab-copy").assertIsSelected()
            onNodeWithTag("workspace-tab-main").performClick()
            onNodeWithTag("desktop-chart").assertIsDisplayed()
            onNodeWithTag("workspace-tab-c1").performClick()
            loaded("flow-bubble-plot")
            onNodeWithTag("workspace-tab-copy").performClick()
            onNodeWithTag("close-workspace-copy").performClick()
            onNodeWithTag("workspace-tab-c1").assertIsSelected()
            onNodeWithTag("workspace-tab-copy").assertDoesNotExist()
            loaded("flow-bubble-plot")
            onNodeWithTag("close-workspace-c1").performClick()
            onNodeWithTag("desktop-chart").assertIsDisplayed()
            assertEquals(listOf("main"), slot.tabs?.tabs?.map { it.id })
        }

    @Test fun independentOrderFlowTabKeepsWorkspaceAndTapeAcrossSwitches() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val spec = source.instruments.first()
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot(spec))) { watched += it }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        val before = runtime.desktopLayout.preferences.value
        val originalChart = bounds("desktop-chart")
        val otherPanels = listOf("desktop-order", "desktop-sidebar", "desktop-terminal", "desktop-panel-rail")
            .associateWith { bounds(it) }
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        val toggle = bounds("rail-order-flow")
        val rail = bounds("desktop-panel-rail")
        assertTrue(toggle.left >= rail.left && toggle.right <= rail.right + 1f, "Order flow opens from the right icon rail")
        assertMaterialRailItems(listOf("rail-market" to "行情", "rail-order" to "下单", "rail-terminal" to "持仓", "rail-order-flow" to "订单流"))
        onNodeWithTag("rail-market").assertIsOn()
        onNodeWithTag("rail-order").assertIsOn()
        onNodeWithTag("rail-terminal").assertIsOn()
        onNodeWithTag("rail-order-flow").assertIsOff()
        openFlowTab()
        onNodeWithTag("rail-order-flow").assertIsOn()
        loaded("flow-bubble-plot")
        assertEquals(originalChart, bounds("desktop-chart-area"))
        assertEquals(bounds("pane-order-flow-c1"), bounds("order-flow-panel"))
        onAllNodesWithTag("drawing-toolbar", true).assertCountEquals(1)
        onNodeWithTag("workspace-tab-c1").assertIsDisplayed()
        onNodeWithTag("flow-toolbar").assertDoesNotExist()
        onNodeWithTag("chart-layout-menu").assertIsDisplayed()
        onNodeWithTag("new-order-flow").assertDoesNotExist()
        onNodeWithTag("chart-indicators").assertIsDisplayed()
        onNodeWithTag("flow-indicators").assertDoesNotExist()
        onNodeWithTag("flow-bubble-profile").assertIsDisplayed()
        onNodeWithTag("flow-bubble-delta").assertIsDisplayed()
        onNodeWithTag("resize-order-flow").assertDoesNotExist()
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag)) }
        assertTrue(bounds("flow-status-bar").bottom <= bounds("desktop-terminal").top)
        assertTrue(bounds("flow-bubble-plot").bottom <= bounds("flow-bubble-delta").top + 1f)
        capture("tab-bubbles")
        onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
        loaded("orderflow-footprint-bars")
        capture("desktop-workspace")
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("rail-order-flow").assertIsOff()
        assertEquals(originalChart, bounds("desktop-chart"))
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag)) }
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("flow-tab-FOOTPRINT").assertIsSelected()
        assertEquals(listOf(spec.symbol), watched.toList())
        onNodeWithTag("close-workspace-c1").performClick()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        onNodeWithTag("workspace-tab-c1").assertDoesNotExist()
        assertEquals(originalChart, bounds("desktop-chart"))
        waitUntil(timeoutMillis = 15_000L) { watched.isNotEmpty() && watched.last() == null }
        assertEquals(before, runtime.desktopLayout.preferences.value)
    }

    @Test fun focusAndLayersKeepSubscriptionAndChartSettings() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val spec = source.instruments.first()
        val watched = CopyOnWriteArrayList<String?>()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin(MutableStateFlow(snapshot(spec))) { watched += it }))
            .apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        val before = runtime.desktopLayout.preferences.value
        openFlowTab()
        loaded("flow-bubble-plot")
        val normal = bounds("order-flow-panel")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        onNodeWithTag("desktop-panel-rail").assertDoesNotExist()
        assertTrue(bounds("order-flow-panel").width > normal.width)
        capture("tab-focus")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        assertEquals(normal, bounds("order-flow-panel"))
        onNodeWithTag("chart-layers").performClick()
        onNodeWithText("下方 Delta 副图").performClick()
        onNodeWithTag("flow-bubble-delta").assertDoesNotExist()
        onNodeWithText("左侧成交量分布").performClick()
        onNodeWithTag("flow-bubble-profile").assertDoesNotExist()
        assertEquals(listOf(spec.symbol), watched.toList())
        assertEquals(before, runtime.desktopLayout.preferences.value)
    }

    @Test fun narrowDesktopRemembersTheMainSidebarAndDoesNotSplitTheChart() = runDesktopComposeUiTest(width = 900, height = 650) {
        val spec = source.instruments.first()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin(MutableStateFlow(snapshot(spec)))))
            .apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(900.dp, 650.dp)) { TradingScreen(runtime) }
        } }
        val preferred = runtime.desktopLayout.preferences.value
        val originalSidebar = bounds("desktop-sidebar")
        val terminalHeight = bounds("desktop-terminal").height
        openFlowTab()
        loaded("flow-bubble-plot")
        assertEquals(originalSidebar, bounds("desktop-sidebar"))
        onNodeWithTag("desktop-order").assertDoesNotExist()
        onNodeWithTag("rail-terminal").assertIsOn()
        onNodeWithTag("rail-order-flow").assertIsOn()
        capture("tab-narrow")
        onNodeWithTag("rail-market").performScrollTo().performClick()
        onNodeWithTag("desktop-sidebar").assertDoesNotExist()
        onNodeWithTag("rail-market").performScrollTo().performClick()
        onNodeWithTag("rail-terminal").performScrollTo().performClick()
        onNodeWithTag("rail-terminal").assertIsOff()
        onNodeWithTag("rail-terminal").performScrollTo().performClick()
        assertEquals(bounds("pane-order-flow-c1"), bounds("order-flow-panel"))
        onNodeWithTag("close-workspace-c1").performClick()
        assertEquals(originalSidebar, bounds("desktop-sidebar"))
        assertEquals(terminalHeight, bounds("desktop-terminal").height)
        assertEquals(preferred, runtime.desktopLayout.preferences.value)
    }

    @Test fun tabletOpensAloneAndReleasesTapeOnResizeToPhone() = runDesktopComposeUiTest(width = 1024, height = 820) {
        val spec = source.instruments.first()
        val watched = CopyOnWriteArrayList<String?>()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin(MutableStateFlow(snapshot(spec))) { watched += it }))
            .apply { paused.value = true }
        var width by mutableStateOf(1024.dp)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(width, 820.dp)) { TradingScreen(runtime) }
        } }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performTouchInput { click() }
        openFlowTab(touch = true)
        loaded("flow-bubble-plot")
        assertEquals(bounds("desktop-chart-area"), bounds("order-flow-panel"))
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performTouchInput { click() }
        onNodeWithTag("flow-tab-BUBBLES").assertIsSelected()
        loaded("flow-bubble-plot")
        capture("tablet-workspace")
        onNodeWithTag("rail-terminal").assertIsOff()
        assertTrue(runtime.desktopLayout.preferences.value.terminalOpen)
        assertEquals(listOf(spec.symbol), watched.toList())
        runOnIdle { width = 412.dp }
        onNodeWithTag("rail-order-flow").assertDoesNotExist()
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        waitUntil(timeoutMillis = 15_000L) { watched.last() == null }
        runOnIdle { width = 1024.dp }
        onNodeWithTag("rail-order-flow").assertIsOff()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        onNodeWithTag("rail-terminal").assertIsOn()
        openFlowTab(touch = true)
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-expand").performTouchInput { click() }
        onNodeWithTag("desktop-panel-rail").assertDoesNotExist()
        onNodeWithTag("workspace-tab-order-flow").assertDoesNotExist()
        onNodeWithTag("flow-bubble-cvd-plot").assertIsDisplayed()
        assertEquals(listOf(spec.symbol, null, spec.symbol), watched.toList())
        // Also resize from focus mode while the toggle would otherwise have a tooltip open.
        mainClock.advanceTimeBy(1_200)
        waitForIdle()
        runOnIdle { width = 412.dp }
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        waitUntil(timeoutMillis = 15_000L) { watched.last() == null }
    }

    @Test fun wheelAxesPanAndPinchStayOnOneSubscription() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot()), watched::add)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
            }
        }
        fun wheel(tag: String, x: Float = .5f) {
            onNodeWithTag(tag).performMouseInput {
                moveTo(Offset(width * x, center.y))
                scroll(-4f)
                exit()
            }
        }
        fun tab(name: String, plot: String) {
            onNodeWithTag("flow-tab-$name").performScrollTo().performClick()
            loaded(plot)
        }
        loaded("orderflow-footprint-prices")
        fun columns() = onAllNodes(SemanticsMatcher("footprint times") {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("flow-footprint-time-") == true
        }, useUnmergedTree = true).fetchSemanticsNodes().size
        val old = columns()
        wheel("orderflow-footprint-prices")
        assertTrue(columns() in 1 until old)
        wheel("orderflow-footprint-prices", .04f)
        onNodeWithTag("flow-footprint-auto").assertIsNotSelected().performClick().assertIsSelected()
        onNodeWithTag("orderflow-footprint-prices").performTouchInput { swipeRight(width * .25f, width * .7f) }
        onNodeWithTag("flow-footprint-latest").assertIsDisplayed().performClick()

        tab("PROFILE", "flow-profile-rows")
        wheel("flow-profile-rows")
        onNodeWithTag("flow-profile-auto").assertIsNotSelected().performClick().assertIsSelected()
        wheel("flow-profile-volume-axis")
        onNodeWithTag("flow-profile-auto").assertIsNotSelected().performClick().assertIsSelected()

        tab("DELTA", "flow-delta-plot")
        for (axis in listOf("flow-cvd-axis", "flow-delta-axis")) {
            wheel(axis)
            onNodeWithTag("flow-delta-auto").assertIsNotSelected()
            onNodeWithTag(axis).performTouchInput { doubleClick() }
            onNodeWithTag("flow-delta-auto").assertIsSelected()
        }
        wheel("flow-delta-plot")
        onNodeWithTag("flow-delta-plot").performTouchInput { swipeRight() }
        onNodeWithTag("flow-delta-latest").assertIsDisplayed().performClick()
        tab("BUBBLES", "flow-bubble-plot")
        wheel("flow-bubble-plot", .97f)
        assertTrue(!bubbleFlag(FlowAutoScale))
        onNodeWithTag("flow-bubble-plot").performTouchInput { doubleClick(Offset(width - 18f, center.y)) }
        assertTrue(bubbleFlag(FlowAutoScale))
        onNodeWithTag("flow-bubble-plot").performTouchInput {
            down(0, centerLeft + Offset(width * .4f, 0f))
            down(1, centerLeft + Offset(width * .6f, 0f))
            updatePointerTo(0, centerLeft + Offset(width * .2f, 0f))
            updatePointerTo(1, centerLeft + Offset(width * .8f, 0f))
            move()
            up(1)
            up(0)
        }
        onNodeWithTag("flow-bubble-plot").performTouchInput { swipeRight() }
        assertTrue(!bubbleFlag(FlowFollowing)); bubbleAction("返回最新成交")
        onNodeWithTag("flow-bubble-latest").assertDoesNotExist()
        assertEquals(listOf(mes.symbol), watched.toList())
    }

    @Test fun foldingAStudyKeepsItsForcedPricePlotButHidingRemovesBoth() = runDesktopComposeUiTest(width = 1260, height = 860) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        val stack = runtime.indicatorsForChart("orderflow-main")
        val mixed = com.unitrading.chart.IndicatorConfig("mixed", com.unitrading.chart.IndicatorKind.PINE,
            pineSource = "//@version=6\nindicator(\"Mixed\", overlay=false)\nplot(volume)\nplot(close, force_overlay=true)")
        kotlinx.coroutines.runBlocking { stack.apply(com.unitrading.app.IndicatorSettings(listOf(mixed))) }
        val broker = plugin(MutableStateFlow(snapshot()))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, indicators = stack, onClose = {}) }
            }
        }
        loaded("flow-pane-0")
        loaded("flow-overlays")
        onNodeWithTag("flow-study-mixed-minimize").performClick()
        loaded("flow-study-mixed-collapsed")
        onNodeWithTag("flow-pane-0").assertDoesNotExist()
        onNodeWithTag("flow-overlays").assertIsDisplayed()
        assertTrue(stack.settings.value.indicators.single().visible)
        onNodeWithTag("flow-study-mixed-minimize").performClick()
        loaded("flow-pane-0")
        onNodeWithTag("indicator-row-visibility-mixed").performClick()
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithTag("flow-overlays").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag("flow-pane-0").assertDoesNotExist()
        onNodeWithTag("indicator-row-visibility-mixed").performClick()
        loaded("flow-overlays")
        loaded("flow-study-mixed-collapsed")
        onNodeWithTag("flow-study-mixed-minimize").performClick()
        loaded("flow-pane-0")
        onNodeWithTag("flow-overlays").assertIsDisplayed()
    }

    @Test fun pineCrossSymbolFollowsTheTapeDayAndReleasesItsChartRequest() = runDesktopComposeUiTest(width = 640, height = 320) {
        val es = mes.copy(symbol = "@ES", name = "E-mini", isContinuous = true, tradeSymbol = "ESZ6")
        val t = at.floorDiv(60_000L) * 60_000L
        val day = CmeElectronicSession(t, t + 120_000)
        fun bar(offset: Int, price: Long) = Candle(t + offset * 60_000L, price, price, price, price, 1)
        var history = emptyList<Candle>()
        val broker = object : BrokerPlugin by source {
            override val market = MutableStateFlow(source.market.value.copy(connected = true))
            override val catalog = MutableStateFlow(source.catalog.value.copy(instruments = listOf(mes, es)))
            override fun history(symbol: String, timeframe: Timeframe): List<Candle> {
                assertEquals("@ES" to Timeframe.M1, symbol to timeframe)
                return history
            }
        }
        val subscriptions = FlowPineSubscriptions()
        val menu = FlowIndicatorMenu(TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).indicatorsForChart("orderflow-main"))
        val script = com.unitrading.chart.IndicatorConfig("peer", com.unitrading.chart.IndicatorKind.PINE,
            pineSource = "//@version=6\nindicator(\"Peer\", overlay=true)\nplot(request.security(\"ES1!\", \"1\", close, lookahead=barmerge.lookahead_on))")
        val contract = TradeContract(MarketSession(MarketProvider.RITHMIC), mes, day)
        val data = FlowView(FlowQuery(Timeframe.M1), candles = listOf(bar(0, 450_000L)), clock = t + 30_000L)
        val live = data.copy(frame = data.frame.copy(contract = contract, status = TapeStatus.LIVE))
        var visible by mutableStateOf(true)
        var run by mutableStateOf<com.unitrading.chart.ChartPineRun?>(null)
        setContent {
            TradingTheme {
                if (visible) {
                    val result = rememberFlowIndicators(menu, listOf(script), live, mes, broker, subscriptions)
                    SideEffect { run = result.runs["peer"] }
                }
            }
        }
        waitUntil(timeoutMillis = 15_000L) { subscriptions.series.isNotEmpty() }
        assertEquals(listOf(com.unitrading.chart.pine.PineSessionFeed("@ES", false) to Timeframe.M1), subscriptions.series)
        assertTrue(run?.pending != null && run?.error == null)
        fun supply(price: Long) = runOnIdle {
            history = listOf(bar(-1, 100L), bar(0, price), bar(1, 200L), bar(2, 300L))
            assertEquals(listOf(bar(0, price)), flowSessionBars(history, day, t + 30_000))
            assertEquals(history.subList(1, 3), flowSessionBars(history, day, Long.MAX_VALUE))
            broker.market.value = broker.market.value.copy(revision = broker.market.value.revision + 1)
        }
        supply(550_025L)
        waitUntil(timeoutMillis = 15_000L) { run?.result?.plots?.singleOrNull()?.values?.last() == 5500.25 }
        supply(550_050L)
        waitUntil(timeoutMillis = 15_000L) { run?.result?.plots?.singleOrNull()?.values?.last() == 5500.50 }
        runOnIdle { visible = false }
        waitUntil(timeoutMillis = 15_000L) { subscriptions.series.isEmpty() }
    }

    @Test fun nqAndOrderFlowKeepOneEsSubscriptionUntilTheLastIndicatorIsRemoved() =
        runDesktopComposeUiTest(width = 1800, height = 1000) {
            val t = at.floorDiv(60_000L) * 60_000L
            val nq = mes.copy(symbol = "@NQ", name = "NQ", isContinuous = true, tradeSymbol = "NQH7")
            val es = nq.copy(symbol = "@ES", name = "ES", tradeSymbol = "ESH7")
            val requests = CopyOnWriteArrayList<List<Pair<String, Timeframe>>>()
            val key = es.symbol to Timeframe.M1
            val tape = TradeContract(MarketSession(MarketProvider.TRADOVATE),
                nq.copy(symbol = "NQH7", isContinuous = false), CmeElectronicSession(t, t + 3_600_000))
            val broker = object : BrokerPlugin by source {
                override val catalog = MutableStateFlow(BrokerCatalog(listOf(nq, es), source.accounts))
                override val instruments get() = catalog.value.instruments
                override val market = MutableStateFlow(source.market.value.copy(connected = true))
                override val marketData = object : MarketDataSource {
                    override val provider = MarketProvider.TRADOVATE
                    override fun trades(symbol: String) = kotlinx.coroutines.flow.flow {
                        emit(TradeBatch(tape, TapeStatus.LIVE, added = listOf(
                            TapePrint(1, MarketTrade(t + 500, 2_700_000, 10, Side.BUY)))))
                        kotlinx.coroutines.awaitCancellation()
                    }
                }
                override fun history(symbol: String, timeframe: Timeframe): List<Candle> {
                    val price = if (symbol == es.symbol) 550_000L else 2_700_000L
                    return listOf(Candle(t, price, price, price, price, 10))
                }
                override fun watchAllWithExtendedHistory(series: List<Pair<String, Timeframe>>, extended: Set<Pair<String, Timeframe>>) {
                    requests.add(series)
                }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            val indicator = com.unitrading.chart.IndicatorConfig("peer", com.unitrading.chart.IndicatorKind.PINE,
                pineSource = """//@version=6
                    |indicator("Peer", overlay=true)
                    |plot(request.security("ES1!", "1", high))
                    |plot(request.security("ES1!", "1", low))
                """.trimMargin())
            val main = runtime.indicatorsForChart("main")
            val other = runtime.indicatorsForChart(flowToolsId("split1", "split1"))
            kotlinx.coroutines.runBlocking {
                runtime.chartPreferences.setLastChart(broker.descriptor.id, nq.symbol, Timeframe.M1)
                main.apply(com.unitrading.app.IndicatorSettings(listOf(indicator)))
            }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1800.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            waitUntil(timeoutMillis = 15_000) { key in requests.lastOrNull().orEmpty() }
            split("TWO_COLUMNS")
            loaded("split-cell-split1")
            onNodeWithTag("split-cell-split1").performTouchInput { click() }
            onNodeWithTag("rail-order-flow").performClick()
            loaded("pane-order-flow-split1")
            kotlinx.coroutines.runBlocking { other.apply(com.unitrading.app.IndicatorSettings(listOf(indicator))) }
            loaded("flow-overlays")
            kotlinx.coroutines.runBlocking { main.apply(com.unitrading.app.IndicatorSettings()) }
            waitForIdle()
            assertTrue(key in requests.last())
            kotlinx.coroutines.runBlocking { other.apply(com.unitrading.app.IndicatorSettings()) }
            waitUntil(timeoutMillis = 15_000) { key !in requests.last() }
            assertTrue(requests.all { it.count { pair -> pair == key } <= 1 })
            assertEquals(listOf(true, false), requests.dropWhile { key !in it }.map { key in it }
                .fold(emptyList<Boolean>()) { changes, watching ->
                    if (changes.lastOrNull() == watching) changes else changes + watching
                })
        }

    @Test fun twoFlowPanesCanShareAChartRequestUntilBothClose() {
        val subscriptions = FlowPineSubscriptions()
        val request = setOf("@ES" to Timeframe.M1)
        val first = Any()
        val second = Any()
        subscriptions.update(first, request)
        subscriptions.update(second, request)
        assertEquals(1, subscriptions.series.size)
        subscriptions.update(first, emptySet())
        assertEquals(1, subscriptions.series.size)
        subscriptions.update(second, emptySet())
        assertTrue(subscriptions.series.isEmpty())
    }

    @Test fun orderFlowPineUsesAnIndependentStackAndTheSameTape() = runDesktopComposeUiTest(width = 1060, height = 830) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        val stack = runtime.indicatorsForChart("orderflow-main")
        val main = runtime.indicatorsForChart("main").settings.value
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot()), watched::add)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, indicators = stack, onClose = {}) }
            }
        }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-indicators").performClick()
        loaded("indicator-picker")
        fun add(script: String, count: Int) {
            onNodeWithTag("indicator-section-mine").assertIsSelected()
            onNodeWithTag("indicator-import-open").performClick()
            onNodeWithTag("indicator-import-paste-tab").performClick().assertIsSelected()
            onNodeWithTag("indicator-import-apply").assertIsOn()
            onNodeWithTag("indicator-pine-add-source").performTextReplacement("//@version=6\n$script")
            onNodeWithTag("indicator-pine-add").assertIsDisplayed().assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 15_000L) {
                stack.settings.value.indicators.size == count &&
                    onAllNodesWithTag("indicator-import-panel").fetchSemanticsNodes().isEmpty()
            }
            waitForIdle()
        }
        add("indicator(\"Flow EMA\", overlay=true)\nplot(ta.ema(close, 3))", 1)
        add("indicator(\"Flow volume\", overlay=false)\nplot(volume)", 2)
        onNodeWithTag("close-indicator-picker").performClick()
        loaded("flow-overlays")
        loaded("flow-pane-0")
        val legend = onNodeWithTag("flow-price-legend").fetchSemanticsNode().boundsInRoot
        val ladder = onNodeWithTag("orderflow-footprint-prices").fetchSemanticsNode().boundsInRoot
        assertTrue(legend.bottom <= ladder.top)
        capture("desktop-footprint-pine")
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        loaded("flow-overlays")
        onNodeWithTag("flow-pane-0").assertIsDisplayed()
        onNodeWithTag("flow-price-legend").assertIsDisplayed()
        onNodeWithTag("legend-bar-time").assertIsDisplayed()
        onNodeWithTag("legend-sell").assertIsDisplayed()
        onNodeWithTag("legend-buy").assertIsDisplayed()
        onNodeWithTag("flow-indicator-legend").assertIsDisplayed()
        onNodeWithTag("legend-toggle").performClick()
        onNodeWithTag("legend-sell").assertDoesNotExist()
        onNodeWithTag("legend-toggle").performClick()
        onNodeWithTag("legend-sell").assertIsDisplayed()
        capture("desktop-bubbles-pine")
        val id = stack.settings.value.indicators.first().id
        onNodeWithTag("indicator-row-visibility-$id").performClick()
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithTag("flow-overlays").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag("indicator-row-visibility-$id").performClick()
        loaded("flow-overlays")
        onNodeWithTag("indicator-row-delete-$id").performClick()
        waitUntil(timeoutMillis = 15_000L) { stack.settings.value.indicators.size == 1 }
        onNodeWithTag("flow-tab-DELTA").performScrollTo().performClick()
        loaded("flow-delta-plot")
        loaded("flow-pane-0")
        capture("desktop-delta-pine")
        assertEquals(main, runtime.indicatorsForChart("main").settings.value)
        assertEquals(listOf(mes.symbol), watched.toList())
    }

    @Test fun pineVolumeAndOtherPeriodsIncludeBackfillWithoutFiltering() {
        val model = FlowAccumulator()
        val start = at.floorDiv(300_000L) * 300_000L
        val contract = TradeContract(MarketSession(MarketProvider.TRADOVATE), mes, CmeElectronicSession(start, start + 600_000))
        val query = FlowQuery(Timeframe.M1, minPrint = 100, side = FlowSide.SELL)
        val latest = TapePrint(1, MarketTrade(start + 60_000, 550_025, 2, null))
        val early = TapePrint(2, MarketTrade(start, 550_000, 5, Side.BUY))
        model.update(query, TradeBatch(contract, TapeStatus.LIVE, added = listOf(latest)))
        val pine = query.copy(pine = FlowPineRequest(setOf(Timeframe.M5), footprint = true))
        val data = model.update(pine, TradeBatch(contract, TapeStatus.LIVE, reset = false, added = listOf(early)))
        assertEquals(listOf(5L, 2L), data.candles.map { it.volume })
        assertEquals(start + 60_000L, data.clock)
        assertTrue(data.tape.isEmpty())
        assertEquals(2, data.pineTape?.trades?.size)
        assertEquals(Candle(start, 550_000, 550_025, 550_000, 550_025, 7), data.feeds.getValue(Timeframe.M5).single())
        val corrected = model.update(pine, TradeBatch(contract, TapeStatus.LIVE, reset = false, removed = listOf(early)))
        assertEquals(2L, corrected.feeds.getValue(Timeframe.M5).single().volume)
        val off = model.update(query)
        assertTrue(off.feeds.isEmpty() && off.pineTape == null)
    }


    @Test fun lateSplitFiltersBranchFromTheCurrentTapeAndApplyCorrectionsOnlyOnce() = kotlinx.coroutines.runBlocking {
        val events = Channel<TradeBatch>(Channel.UNLIMITED)
        val requests = Channel<Set<FlowQuery>>(Channel.UNLIMITED)
        val frames = Channel<Map<FlowQuery, FlowView>>(Channel.UNLIMITED)
        val feed = object : MarketDataSource {
            override val provider = MarketProvider.TRADOVATE
            override fun trades(symbol: String) = events.receiveAsFlow()
        }
        val contract = TradeContract(MarketSession(feed.provider), mes, CmeElectronicSession(at, at + 10_000))
        val a = FlowQuery(Timeframe.M1)
        val b = a.copy(period = Timeframe.M5, minPrint = 40)
        val large = TapePrint(1, MarketTrade(at + 100, 550_025, 41, Side.BUY))
        val early = TapePrint(2, MarketTrade(at, 550_000, 12, Side.SELL))
        val job = launch {
            feed.splitFlowViews(mes.symbol, setOf(a), requests.receiveAsFlow()).collect { frames.send(it) }
        }
        suspend fun next() = kotlinx.coroutines.withTimeout(5000) { frames.receive() }
        try {
            events.send(TradeBatch(contract, TapeStatus.LIVE, added = listOf(large,early)))
            assertEquals(53L, next().getValue(a).analysis.totalVolume)
            requests.send(setOf(a,b))
            val fork = next()
            assertEquals(listOf(large), fork.getValue(b).tape)
            assertEquals(2, fork.getValue(a).tape.size)
            assertEquals(53L, fork.getValue(b).candles.single().volume)
            events.send(TradeBatch(contract, TapeStatus.LIVE, reset = false, removed = listOf(early)))
            val corrected = next()
            for (query in listOf(a,b)) assertEquals(41L, corrected.getValue(query).analysis.totalVolume)
            requests.send(setOf(b))
            assertEquals(setOf(b), next().keys)
            events.send(TradeBatch(null, TapeStatus.DISCONNECTED))
            assertEquals(0, next().getValue(b).prints)
        } finally { job.cancel() }
    }

    @Test fun backfillFiltersAndSessionResetUseOneConsistentTape() {
        val model = FlowAccumulator()
        val contract = TradeContract(MarketSession(MarketProvider.TRADOVATE), mes, CmeElectronicSession(at, at + 10_000))
        fun print(sequence: Long, ms: Long, price: Long, size: Long, side: Side?) =
            TapePrint(sequence, MarketTrade(at + ms, price, size, side))
        val query = FlowQuery(Timeframe.M1, bubble = BubbleSettings(30, BubbleWindow.MS_500))
        val tail = print(1, 140, 550_025, 19, Side.BUY)
        val backfill = listOf(print(2, 20, 550_025, 12, Side.BUY), print(3, 10, 550_000, 8, null),
            print(4, 40, 550_025, 40, Side.SELL))
        model.update(query, TradeBatch(contract, TapeStatus.LIVE, added = listOf(tail)))
        val data = model.update(query, TradeBatch(contract, TapeStatus.LIVE, reset = false, added = backfill))
        assertEquals(550_000L, data.candles.first().open)
        assertEquals(tail.trade.price, data.last)
        assertEquals(79L, data.analysis.totalVolume)
        assertEquals(-9L, data.analysis.delta)
        assertEquals(listOf(at + 140, at + 40), data.large.map { it.lastMs })
        assertEquals(listOf(31L, 40L), data.large.map { it.size })
        val buy = model.update(query.copy(side = FlowSide.BUY, ticks = 4, minPrint = 15))
        assertEquals(1, buy.analysis.levels.size)
        assertEquals(listOf(tail), buy.tape)
        assertEquals(2, buy.large.single().count)
        assertEquals(19L, buy.large.single().largestPrint)
        val newDay = contract.copy(tradingDay = CmeElectronicSession(at + 86_400_000, at + 86_410_000))
        val clear = model.update(query, TradeBatch(newDay, TapeStatus.SUBSCRIBING))
        assertEquals(0, clear.prints)
        assertTrue(clear.tape.isEmpty() && clear.candles.isEmpty() && clear.large.isEmpty())
    }

    @Test fun disconnectClearsTheTapeWithoutDepthTab() = runDesktopComposeUiTest(width = 412, height = 780) {
        val flow = MutableStateFlow(snapshot().copy(depthStatus = DepthStatus.UNAVAILABLE, bids = emptyList(), asks = emptyList(),
            statusMessage = "L2 深度不可用，请检查行情权限"))
        val broker = plugin(flow)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme { Box(Modifier.requiredSize(412.dp, 780.dp)) { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) } }
        } }
        onNodeWithTag("flow-tab-DOM").assertDoesNotExist()
        runOnIdle { flow.value = OrderFlowSnapshot(statusMessage = "连接中断，逐笔窗口已清空") }
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithText("连接中断").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("orderflow-status").assertTextContains("连接中断", substring = true)
        onNodeWithTag("flow-tab-TAPE").performScrollTo().performClick()
        onNodeWithText("等待实时逐笔成交").assertIsDisplayed()
        capture("split-disconnected")
    }

    @Test fun upperLowerAndBodyRulesReclassifyOnLiveCloseAndRetainTheTape() {
        val model = FlowAccumulator()
        val contract = TradeContract(MarketSession(MarketProvider.TRADOVATE), mes, CmeElectronicSession(at, at + 60_000))
        fun print(i: Long, price: Long, size: Long, side: Side? = Side.BUY) =
            TapePrint(i, MarketTrade(at + i * 500, price, size, side))
        val ticks = listOf(print(1, 550_000, 1), print(2, 550_100, 5), print(3, 549_900, 6, Side.SELL),
            print(4, 550_000, 7), print(5, 550_025, 8, null))
        val q = FlowQuery(Timeframe.M1, bubble = BubbleSettings(5, BubbleWindow.MS_100, sliding = true), sweep = true)
        val view = model.update(q, TradeBatch(contract, TapeStatus.LIVE, added = ticks))
        assertEquals(listOf(5L, 6L, 7L, 8L), view.frame.bubbles.map { it.size })
        assertEquals(listOf(BubbleZone.UPPER, BubbleZone.LOWER, BubbleZone.BODY, BubbleZone.BODY),
            view.frame.bubbles.map(view::zoneOf))
        assertEquals(8L, view.unknown)
        val rules = BubbleZones(upper = ZoneRule(BubbleShape.DIAMOND, minimum = 5),
            lower = ZoneRule(BubbleShape.UP, minimum = 7), body = ZoneRule(BubbleShape.CIRCLE, minimum = 7))
        val local = q.copy(bubble = q.bubble!!.copy(minimumSize = 30), zones = rules)
        val filtered = model.update(local)
        assertEquals(listOf(8L, 7L, 5L), filtered.large.map { it.size })
        assertEquals(view.analysis.totalVolume, filtered.analysis.totalVolume)
        assertEquals(view.analysis.delta, filtered.analysis.delta)
        val tips = local.copy(zones = rules.copy(body = rules.body.copy(enabled = false)))
        assertEquals(5L, model.update(tips).large.single().size)
        val close = print(6, 550_100, 1)
        assertTrue(model.update(tips, TradeBatch(contract, TapeStatus.LIVE, reset = false, added = listOf(close))).large.isEmpty())
        val restored = model.update(tips, TradeBatch(contract, TapeStatus.LIVE, reset = false, removed = listOf(close)))
        assertEquals(5L, restored.large.single().size)
        assertEquals(ticks.size, restored.prints)
        val doji = restored.candles.single().copy(close = 550_000)
        assertEquals(BubbleZone.BODY, doji.bubbleZone(550_000))
        assertEquals(BubbleZone.LOWER, doji.bubbleZone(549_975))
    }

    @Test fun sweepPlacementAndSwitchingModesUseTheSameSession() {
        val model = FlowAccumulator()
        val contract = TradeContract(MarketSession(MarketProvider.RITHMIC), mes, CmeElectronicSession(at, at + 60_000))
        val fills = listOf(12L, 15L, 18L, 1L).mapIndexed { i, n ->
            TapePrint(i + 1L, MarketTrade(at + i * 20L, 550_000L + listOf(0, 25, 50, 0)[i], n,
                if (i == 3) Side.SELL else Side.BUY))
        }
        val q = FlowQuery(Timeframe.M1, bubble = BubbleSettings(30, BubbleWindow.MS_100, sliding = true), sweep = true)
        val end = model.update(q, TradeBatch(contract, TapeStatus.LIVE, added = fills))
        val group = end.large.single()
        assertEquals(45L, group.size)
        assertEquals(550_050L, group.price)
        assertEquals(BubbleZone.UPPER, end.zoneOf(group))
        assertEquals(at + 40, group.lastMs)
        assertEquals(fills.take(3), group.parts)
        val start = model.update(q.copy(placement = SweepPrice.FIRST))
        assertEquals(BubbleZone.BODY, start.zoneOf(start.large.single()))
        assertEquals(550_025L, model.update(q.copy(placement = SweepPrice.VWAP)).large.single().price)
        assertTrue(model.update(q.copy(sweep = false)).large.isEmpty())
        val single = model.update(q.copy(sweep = false, bubble = BubbleSettings(5, BubbleWindow.SINGLE)))
        assertEquals(listOf(18L, 15L, 12L), single.large.map { it.size })
        assertEquals(46L, single.analysis.totalVolume)
        assertEquals(44L, single.analysis.delta)
    }

    @Test fun leftButtonDragPansWholeSessionInBothDirectionsAndDeltaSharesTheViewport() =
        runDesktopComposeUiTest(width = 1200, height = 820) {
            val watched = CopyOnWriteArrayList<String?>()
            val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
            } }
            loaded("orderflow-footprint-bars")
            onNodeWithTag("flow-tab-BUBBLES").performClick()
            loaded("flow-bubble-plot")
            val plot = onNodeWithTag("flow-bubble-plot")
            onNodeWithTag("flow-bubble-ranges").assertDoesNotExist()
            assertTrue(bubbleFlag(FlowSessionRange))
            fun drag(tag: String, dx: Float) {
                onNodeWithTag(tag).performMouseInput {
                    moveTo(center)
                    press()
                    repeat(6) { moveBy(Offset(dx / 6, 0f)) }
                    release()
                    exit()
                }
                assertTrue(!bubbleFlag(FlowFollowing))
                onNodeWithTag("flow-bubble-detail").assertDoesNotExist()
                assertTrue(!bubbleFlag(FlowSessionRange))
            }
            drag("flow-bubble-plot", 160f)
            capture("mouse-drag-right")
            bubbleAction("返回最新成交")
            assertTrue(bubbleFlag(FlowFollowing))
            drag("flow-bubble-plot", -160f)
            capture("mouse-drag-left")
            bubbleAction("返回最新成交")
            drag("flow-bubble-cvd-plot", 112f)
            bubbleAction("返回最新成交")
            drag("flow-bubble-delta-plot", -112f)
            bubbleAction("返回最新成交")
            plot.performMouseInput { moveTo(center); scroll(-3f); exit() }
            drag("flow-bubble-plot", 130f)
            assertEquals(listOf(mes.symbol), watched.toList())
        }

    @Test fun profileAndCvdDisplayStayOffTheFeedAndDragInBothDirections() =
        runDesktopComposeUiTest(width = 1200, height = 860) {
            val watched = CopyOnWriteArrayList<String?>()
            val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
            val session = OrderFlowWorkspace("main", mes, Timeframe.M1, runtime.indicatorsForChart("orderflow-main"))
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                    OrderFlowPanel(broker, mes, Timeframe.M1, workspace = session, onClose = {})
                }
            } }
            loaded("flow-bubble-plot")
            loaded("flow-bubble-delta")
            onNodeWithTag("flow-period").assertDoesNotExist()
            onNodeWithTag("flow-bubble-min").assertDoesNotExist()
            assertEquals(0.5f, session.controls.bubble.opacity)
            assertTrue(!session.controls.bubble.hideOverlaps)
            val split = onNodeWithTag("flow-delta-resize")
            val initial = bounds("flow-bubble-delta").height
            split.performTouchInput { swipe(center, center - Offset(0f, 90f), durationMillis = 350) }
            assertTrue(bounds("flow-bubble-delta").height > initial + 45f)
            split.performTouchInput { swipe(center, center + Offset(0f, 130f), durationMillis = 350) }
            assertTrue(bounds("flow-bubble-delta").height < initial)
            split.performMouseInput { doubleClick(center) }
            assertTrue(abs(bounds("flow-bubble-delta").height - initial) <= 1f)
            onNodeWithTag("flow-settings").performClick()
            onNodeWithTag("flow-settings-display").performClick()
            fun adjust(tag: String, amount: Float) {
                onNodeWithTag(tag).performScrollTo().performSemanticsAction(
                    androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(amount) }
            }
            adjust("flow-bubble-transparency", 70f)
            adjust("flow-profile-width", 35f)
            adjust("flow-profile-transparency", 62f)
            onNodeWithTag("flow-cvd-candles").performScrollTo().performClick().assertIsSelected()
            val configured = session.controls.bubble
            assertEquals(35, configured.profileWidth)
            assertEquals(62, configured.profileTransparency)
            assertEquals(70, configured.transparency)
            assertTrue(configured.cvdCandles)
            capture("display-settings")
            onNodeWithTag("flow-settings-done").performScrollTo().performClick()
            val focus = "flow-bubble-delta-focus"
            val before = onNodeWithTag(focus).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
            onNodeWithTag("flow-bubble-plot").performMouseInput { moveTo(center) }
            val after = onNodeWithTag(focus).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
            assertTrue(after != before)
            capture("cursor-linked")
            onNodeWithTag("flow-bubble-cvd-plot").performMouseInput { moveTo(centerLeft + Offset(24f,0f)) }
            assertTrue(onNodeWithTag(focus).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text) != after)
            onNodeWithTag("flow-tab-DELTA").performClick()
            loaded("flow-cvd-plot")
            onNodeWithTag("flow-period").assertDoesNotExist()
            onNodeWithTag("flow-settings").performClick()
            onNodeWithTag("flow-cvd-candles").assertIsSelected()
            onNodeWithTag("flow-cvd-line").performClick().assertIsSelected()
            onNodeWithTag("flow-settings-done").performClick()
            onNodeWithTag("flow-tab-BUBBLES").performClick()
            loaded("flow-bubble-delta")
            onNodeWithTag("flow-settings").performClick()
            onNodeWithTag("flow-settings-reset").performScrollTo().performClick()
            assertEquals(BubbleStyle(), session.controls.bubble)
            assertEquals(listOf(mes.symbol), watched.toList())
        }

    @Test fun bubbleSettingsCustomizeEachLocationWithoutResubscribing() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
        } }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-settings").performClick()
        onNodeWithTag("flow-sweep").performScrollTo().performClick()
        loaded("flow-sweep-false")
        onNodeWithTag("flow-sweep-false").performClick()
        onNodeWithTag("flow-sweep-price").assertDoesNotExist()
        onNodeWithTag("flow-sweep").performClick()
        loaded("flow-sweep-true")
        onNodeWithTag("flow-sweep-true").performClick()
        onNodeWithTag("flow-sweep-price").performScrollTo().performClick()
        loaded("flow-sweep-price-VWAP")
        onNodeWithTag("flow-sweep-price-VWAP").performClick()
        onNodeWithTag("flow-settings-zones").performClick()
        loaded("flow-zone-UPPER-min")
        onNodeWithTag("flow-zone-UPPER-scale").assertTextContains("100%").performClick()
        loaded("flow-zone-UPPER-scale-150")
        onNodeWithTag("flow-zone-UPPER-scale-150").performClick()
        onNodeWithTag("flow-zone-LOWER-scale").performClick()
        loaded("flow-zone-LOWER-scale-75")
        onNodeWithTag("flow-zone-LOWER-scale-75").performClick()
        onNodeWithTag("flow-zone-UPPER-label-min").performTextReplacement("45")
        onNodeWithTag("flow-zone-BODY-labels").assertIsSelected().performClick().assertIsNotSelected()
        onNodeWithTag("flow-zone-BODY-label-min").assertIsNotEnabled()
        onNodeWithTag("flow-zone-UPPER-min").performTextReplacement("10")
        onNodeWithTag("flow-zone-BODY-min").performTextReplacement("5")
        onNodeWithTag("flow-zone-LOWER-enabled").assertIsSelected().performClick().assertIsNotSelected()
        onNodeWithTag("flow-zone-UPPER-shape").performClick()
        loaded("flow-zone-UPPER-shape-DIAMOND")
        onNodeWithTag("flow-zone-UPPER-shape-DIAMOND").performClick()
        onNodeWithTag("flow-zone-UPPER-buy").performClick()
        loaded("flow-zone-UPPER-buy-apply")
        capture("sweep-palette")
        onNodeWithTag("flow-zone-UPPER-buy-apply").performClick()
        capture("sweep-settings")
        onNodeWithTag("flow-settings-done").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        capture("sweep-main")
        onNodeWithTag("flow-settings").performClick()
        onNodeWithTag("flow-settings-zones").performClick()
        loaded("flow-zone-UPPER-min")
        onNodeWithTag("flow-zone-UPPER-scale").assertTextContains("150%")
        onNodeWithTag("flow-zone-LOWER-scale").assertTextContains("75%")
        onNodeWithTag("flow-zone-BODY-scale").assertTextContains("100%")
        onNodeWithTag("flow-zone-BODY-labels").assertIsNotSelected()
        onNodeWithTag("flow-zone-UPPER-labels").assertIsSelected()
        onNodeWithTag("flow-zone-UPPER-label-min").assertTextContains("45")
        onNodeWithTag("flow-zone-UPPER-min").assertTextContains("10")
        onNodeWithTag("flow-zone-BODY-min").assertTextContains("5")
        onNodeWithTag("flow-zone-LOWER-enabled").assertIsNotSelected()
        onNodeWithTag("flow-zone-UPPER-shape").performClick()
        loaded("flow-zone-UPPER-shape-DIAMOND")
        onNodeWithTag("flow-zone-UPPER-shape-DIAMOND").assertIsSelected().performClick()
        onNodeWithTag("flow-settings-reset").performScrollTo().performClick()
        onNodeWithTag("flow-zone-BODY-labels").performScrollTo().assertIsSelected()
        onNodeWithTag("flow-zone-UPPER-scale").performScrollTo().assertTextContains("100%")
        onNodeWithTag("flow-zone-LOWER-enabled").assertIsSelected()
        assertEquals(listOf(mes.symbol), watched.toList())
    }


    @Test fun bubblePanelPaintsLiveBeforeHistoryCompletesAndReplacesThePreview() =
        runDesktopComposeUiTest(width = 1100, height = 720) {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val feed = SharedTradeFeed(MarketProvider.RITHMIC, owner,
                MutableStateFlow(BrokerCatalog(listOf(mes), emptyList())), now = { at }) {}
            val plugin = object : BrokerPlugin by source { override val marketData = feed }
            try {
                feed.connected()
                setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme { OrderFlowPanel(plugin, mes, Timeframe.M1, onClose = {}) }
                } }
                loaded("flow-tab-BUBBLES")
                onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { feed.current(mes.symbol) != null }
                val stream = checkNotNull(feed.current(mes.symbol))
                stream.expectHistory()
                stream.reportHistory(at - 180_000, 0)
                loaded("flow-history-progress")
                stream.offer { TradePacket(listOf(MarketTrade(at, 550_000, 37, Side.BUY))) }
                loaded("flow-bubble-plot")
                onNodeWithTag("orderflow-status").assertTextContains("历史回补中")
                loaded("flow-large-0")
                stream.offerHistory { TradePacket(listOf(MarketTrade(at - 120_000, 550_025, 43, Side.SELL))) }
                loaded("flow-large-1")
                onNodeWithTag("orderflow-status").assertTextContains("历史回补中")
                stream.finishHistory()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag("orderflow-status") and hasText("实时")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("flow-large-1").assertIsDisplayed()
                onNodeWithTag("flow-large-2").assertDoesNotExist()
            } finally {
                owner.cancel()
            }
        }

    @Test fun livePanelOffersOneHistoryRetryAndKeepsTheLiveSubscription() =
        runDesktopComposeUiTest(width = 768, height = 850) {
            val events = CopyOnWriteArrayList<String?>()
            val flow = MutableStateFlow(snapshot().copy(trades = snapshot().trades.takeLast(1)))
            val base = plugin(flow) { events.add(it) }
            val progress = MutableStateFlow<TapeReplayStatus?>(TapeReplayStatus.EMPTY)
            val control = object : TapeReplay {
                override val replayStatus = progress
                override fun retryReplay() { progress.value = TapeReplayStatus.RETRYING }
            }
            val wrapped = object : BrokerPlugin by base {
                override val marketData = object : MarketDataSource by base.marketData!!, TapeReplaySource {
                    override fun replayFor(contract: TradeContract) = control
                }
            }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme { OrderFlowPanel(wrapped, mes, Timeframe.M1, onClose = {}) }
            } }
            loaded("orderflow-footprint-bars")
            onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
            loaded("flow-bubble-plot")
            onNodeWithTag("orderflow-status").assertTextContains("历史无返回")
            onNodeWithTag("flow-retry-history").assertIsDisplayed().performClick()
            onNodeWithTag("orderflow-status").assertTextContains("历史重试中")
            onNodeWithTag("flow-retry-history").assertDoesNotExist()
            flow.value = snapshot()
            progress.value = TapeReplayStatus.FINISHED
            loaded("flow-large-0")
            onNodeWithTag("orderflow-status").assertTextContains("实时")
            assertEquals(listOf(mes.symbol), events.toList())
        }

    @Test fun actualContractDrivesOverlayIncludingRollFlatAndAccountChanges() {
        val nqh7 = mes.copy(symbol = "NQH7", name = "E-mini Nasdaq")
        val nq = nqh7.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = "NQH7")
        val opening = Position("A1", "NQH7", Side.BUY, 100, 2_805_500, at,
            stopLoss = 2_805_000, takeProfit = 2_806_000, marginMicros = 0)
        val limit = OrderRequest("NQH7", Side.BUY, OrderKind.LIMIT, 200, 2_805_250)
        val working = PendingOrder("L1", limit, at)
        val book = AccountSnapshot("A", 100_000_000, positions = listOf(opening), orders = listOf(working))
        fun read(spec: Instrument, state: AccountSnapshot = book, draft: OrderRequest? = null) =
            flowTradeLines(spec, state, Quote(2_805_550, 2_805_575, at), null, draft, null, com.unitrading.app.FloatingUnit.MONEY)
        assertEquals(setOf(2_805_500L, 2_805_000L, 2_806_000L, 2_805_250L), read(nqh7).map { it.price }.toSet())
        assertEquals(read(nqh7), read(nq))
        val active = read(nqh7, book.copy(orders = emptyList()))
        assertEquals(3, active.size)
        for (line in active) {
            assertTrue(line.cells.none { it.text == nqh7.formatPrice(line.price) })
            assertEquals(listOf("1"), line.cells.filter { it.kind == com.unitrading.chart.CellKind.VALUE }.map { it.text })
            assertTrue(line.cells.any { it.kind == com.unitrading.chart.CellKind.RESULT })
            // This fixture is read-only for protection changes. Only the position has a close action.
            assertEquals(line.price == opening.entryPrice, line.cells.any { it.kind == com.unitrading.chart.CellKind.CLOSE })
        }
        val tags = flowAxisTags(active, com.unitrading.chart.PriceScale(2_804_000.0, 2_807_000.0, 0f, 600f),
            600f, 20f, 2f, com.unitrading.chart.ChartPriceDisplay(2_805_525L), countdown = true)
        assertEquals(active.associate { it.price to it.tone }, tags.filter { it.tone != null }.associate { it.price to it.tone })
        assertTrue(tags.zipWithNext().all { (a, b) -> b.center - a.center >= 22f })
        assertTrue(read(nq.copy(tradeSymbol = "NQM7"), draft = limit).isEmpty())
        assertTrue(read(nq.copy(tradeSymbol = null, quoteSymbol = "NQH7")).isEmpty())
        assertTrue(read(nqh7.copy(symbol = "MNQH7"), draft = limit).isEmpty())
        assertTrue(read(nq, book.copy(positions = emptyList(), orders = emptyList())).isEmpty())
        assertTrue(read(nqh7, AccountSnapshot("B", 0)).isEmpty())
        assertTrue(read(nqh7, draft = limit.copy(symbol = "MNQH7")).none { it.preview })
        val marketBuy = limit.copy(kind = OrderKind.MARKET, entryPrice = null)
        assertEquals(2_805_575L, read(nq, draft = marketBuy).single { it.preview }.price)
        assertEquals(2_805_550L, read(nq, draft = marketBuy.copy(side = Side.SELL)).single { it.preview }.price)
    }

    @Test fun sharedPositionBookAndIndependentSymbols() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val spec = source.instruments.first()
        val other = source.instruments[1]
        val tape = MutableStateFlow(snapshot(spec))
        val delegate = plugin(tape)
        val session = source.openSession(source.accounts.first().id)
        val state = MutableStateFlow(session.state.value)
        val broker = object : BrokerPlugin by delegate {
            override fun openSession(accountId: String): AccountSession {
                val base = source.openSession(accountId)
                return object : AccountSession by base {
                    override val state = state
                }
            }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        fun lines() = onNodeWithTag("flow-trades", true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        fun tabSymbol(tag: String, name: String) {
            onNodeWithTag("workspace-symbol-$tag", true).assertTextEquals(name)
        }
        fun pick(target: Instrument) {
            onNodeWithTag("chart-symbol").performClick()
            onNodeWithTag("symbol-option-${target.symbol}").performClick()
            tape.value = snapshot(target)
            waitForIdle()
        }
        fun mainHasPosition() = onAllNodes(SemanticsMatcher("chart has close position action") {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.CustomActions)?.any { a -> a.label.contains("平仓") } == true
        }, true).fetchSemanticsNodes().isNotEmpty()
        val empty = session.state.value.copy(positions = emptyList(), orders = emptyList())
        state.value = empty
        waitForIdle()
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("rail-order").assertIsOn()
        loaded("flow-trades")
        assertTrue(lines().contains("${spec.symbol} 预览"), lines())
        pick(other)
        tabSymbol("main", spec.symbol)
        tabSymbol("c1", other.symbol)
        loaded("flow-trades")
        assertTrue(lines().contains("${other.symbol} 预览") && !lines().contains(spec.symbol), lines())
        assertTrue(onAllNodes(hasAnyAncestor(hasTestTag("desktop-order")) and
            hasText(other.symbol, substring = true), true).fetchSemanticsNodes().isNotEmpty())
        val price = source.market.value.quotes.getValue(other.symbol).ask
        val fill = Position("viaFlow", other.symbol, Side.BUY, 10, price, at, stopLoss = price - 50, marginMicros = 0)
        val pending = PendingOrder("pending", OrderRequest(other.symbol, Side.BUY, OrderKind.LIMIT, 10, entryPrice = price - 25), at)
        state.value = empty.copy(positions = listOf(fill), orders = listOf(pending))
        waitForIdle()
        assertTrue(lines().contains("${other.symbol} 持仓") && lines().contains(other.formatPrice(price - 25)), lines())
        assertTrue("预览" !in lines(), lines())
        capture("ticket-flow")
        val prefs = runtime.tradingPreferences
        val current = prefs.preferences.value.floatingUnit
        val resultCells = hasAnyAncestor(hasTestTag("flow-trades")) and
            hasContentDescription(if (current == com.unitrading.app.FloatingUnit.MONEY) "切换为 Ticks" else "切换为金额")
        val beforeUnit = lines()
        val resultCell = onAllNodes(resultCells, true).onFirst()
        val summary = onNodeWithTag("flow-bubble-summary", true).fetchSemanticsNode().boundsInRoot
        assertTrue(!summary.overlaps(resultCell.fetchSemanticsNode().boundsInRoot))
        resultCell.performMouseInput { click(center) }
        waitUntil(timeoutMillis = 6000L) { prefs.preferences.value.floatingUnit != current }
        waitForIdle()
        assertTrue(lines() != beforeUnit, lines())
        if (current == com.unitrading.app.FloatingUnit.MONEY) assertTrue(lines().contains(" ticks"), lines())
        kotlinx.coroutines.runBlocking { prefs.toggleFloatingUnit() }
        waitForIdle()
        assertEquals(beforeUnit, lines())
        onNodeWithTag("workspace-tab-main").performClick()
        tabSymbol("main", spec.symbol)
        assertTrue(!mainHasPosition())
        pick(other)
        waitUntil(timeoutMillis = 6500) { mainHasPosition() }
        capture("ticket-main")
        state.value = empty
        waitForIdle()
        assertTrue(!mainHasPosition())
        // The second fill arrives while the regular chart is selected.
        val reverse = fill.copy(id = "viaMain", side = Side.SELL, entryPrice = price + 13, stopLoss = null)
        state.value = empty.copy(positions = listOf(reverse))
        waitUntil(timeoutMillis = 6500) { mainHasPosition() }
        onNodeWithTag("workspace-tab-c1").performClick()
        loaded("flow-trades")
        assertTrue(lines().contains("${other.symbol} 持仓 ${other.formatPrice(price + 13)}"), lines())
        pick(spec)
        assertTrue(!lines().contains("持仓") && !lines().contains(other.symbol), lines())
        tabSymbol("main", other.symbol)
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("workspace-tab-c1").performClick()
        tabSymbol("c1", spec.symbol)
        pick(other)
        loaded("flow-trades")
        assertTrue(lines().contains("${other.symbol} 持仓"), lines())
        onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
        loaded("orderflow-footprint-bars")
        assertTrue(lines().contains("${other.symbol} 持仓"), lines())
        onNodeWithTag("flow-tab-PROFILE").performScrollTo().performClick()
        loaded("flow-profile-rows")
        assertTrue(lines().contains("${other.symbol} 持仓"), lines())
        state.value = empty
        waitForIdle()
        assertTrue(!lines().contains("持仓"), lines())
        assertTrue(lines().contains("${other.symbol} 预览"), lines())
    }
    // The demo book starts with a position. Draft controls belong to a flat contract.
    // Leave existing orders in place so a working entry cannot suppress the draft.
    private fun draftWorkspace(
        tape: MutableStateFlow<OrderFlowSnapshot> = MutableStateFlow(snapshot(source.instruments.first())),
        book: MutableStateFlow<AccountSnapshot>? = null,
    ): TradingRuntime {
        val delegate = plugin(tape)
        val broker = object : BrokerPlugin by delegate {
            override fun openSession(accountId: String): AccountSession {
                val session = delegate.openSession(accountId)
                return object : AccountSession by session {
                    override val state = book ?: MutableStateFlow(session.state.value.copy(positions = emptyList()))
                }
            }
        }
        return TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
    }

    private fun workspaceWithOrders() = TradingRuntime(MemorySnapshotStore(),
        listOf(plugin(MutableStateFlow(snapshot(source.instruments.first()))))).apply { paused.value = true }

    @Test fun customVolumeAndLocalTemplateCanBeAppliedOnAnotherOrderFlowTab() =
        runDesktopComposeUiTest(width = 1540, height = 970) {
            val runtime = workspaceWithOrders()
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1540.dp, 970.dp)) { TradingScreen(runtime) }
            } }
            openFlowTab()
            loaded("flow-bubble-plot")
            fun openSettings() {
                onNodeWithTag("flow-settings").performClick()
                loaded("flow-bubble-min-custom")
            }
            fun openTemplates() {
                onNodeWithTag("flow-templates").performScrollTo().performClick()
                loaded("flow-template-name")
            }
            openSettings()
            val custom = onNodeWithTag("flow-bubble-min-custom")
            custom.performTextReplacement("37")
            custom.performTextReplacement("0")
            custom.performTextReplacement("-2")
            custom.assertTextContains("37")
            capture("flow-custom-lots")
            openTemplates()
            onNodeWithTag("flow-template-name").performTextReplacement("ES 37")
            onNodeWithTag("flow-template-save").performClick()
            loaded("flow-template-apply-ES 37")
            capture("flow-local-templates")
            onNodeWithTag("flow-template-close").performClick()
            openFlowTab()
            loaded("workspace-flow-c2")
            loaded("flow-bubble-plot")
            openSettings()
            onNodeWithTag("flow-bubble-min").performClick()
            onNodeWithTag("flow-bubble-min-40").performScrollTo().performClick()
            custom.assertTextContains("40")
            openTemplates()
            onNodeWithTag("flow-template-apply-ES 37").performClick()
            openSettings()
            custom.assertTextContains("37")
            custom.performTextReplacement("52")
            onNodeWithTag("flow-template-overwrite").performScrollTo().performClick()
            loaded("flow-template-target")
            onNodeWithTag("flow-template-target").assertTextContains("ES 37")
            onNodeWithTag("flow-template-confirm").performClick()
            loaded("flow-template-result")
            onNodeWithTag("flow-template-close").performClick()
            openSettings()
            custom.performTextReplacement("26")
            openTemplates()
            onNodeWithTag("flow-template-apply-ES 37").performClick()
            openSettings()
            custom.assertTextContains("52")
            openTemplates()
            onNodeWithTag("flow-template-delete-ES 37").performClick()
            onNodeWithTag("flow-template-confirm").performClick()
            onNodeWithTag("flow-template-apply-ES 37").assertDoesNotExist()
        }

    @Test fun orderFlowStudyMaximizesRestoresAndResizesIndependently() = runDesktopComposeUiTest(width = 1540, height = 970) {
        val runtime = workspaceWithOrders()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1540.dp, 970.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-cvd-plot")
        val cvd = "flow-bubble-cvd-plot"
        val delta = "flow-bubble-delta-plot"
        val price = "flow-bubble-plot"
        // The 12dp hit targets overlay the edges. Only the bottom of the stack owns a time axis.
        fun contiguous() {
            assertTrue(abs(bounds(price).bottom - bounds(cvd).top) <= 1f)
            assertTrue(abs(bounds(cvd).bottom - bounds(delta).top) <= 1f)
            assertTrue(abs(bounds(delta).bottom - bounds("flow-study-time-axis").top) <= 1f)
            assertTrue(bounds("flow-bubble-delta-focus").top in bounds(cvd).top..bounds(cvd).top + 10f)
        }
        contiguous()
        val old = bounds(cvd).height
        val before = bounds(price).height
        onNodeWithTag("flow-bubble-cvd-resize").performTouchInput { swipe(center, center - Offset(0f, 52f), 340) }
        contiguous()
        val changed = bounds(cvd).height
        assertTrue(changed < old - 12f, "CVD height $old -> $changed")
        onNodeWithTag(cvd).performMouseInput { doubleClick(center) }
        loaded("flow-restore-pane")
        assertTrue(bounds(cvd).height > before)
        onNodeWithTag(delta).assertDoesNotExist()
        onNodeWithTag(price).assertDoesNotExist()
        onNodeWithTag(cvd).performMouseInput { moveTo(center); scroll(-2f) }
        capture("cvd-maximized")
        onNodeWithTag(cvd).performMouseInput { doubleClick(center) }
        loaded(price)
        assertTrue(abs(changed - bounds(cvd).height) < 2f)
        assertTrue(abs(before - bounds(price).height) < 2f)
        onNodeWithTag(delta).performMouseInput { doubleClick(center) }
        loaded("flow-restore-pane")
        assertTrue(bounds(delta).height > before)
        onNodeWithTag("flow-restore-pane").performClick()
        loaded(price)
        onNodeWithTag(price).performMouseInput { doubleClick(center) }
        onNodeWithTag("desktop-panel-rail").assertExists()
        onNodeWithTag("flow-settings").assertExists()
        onNodeWithTag("flow-restore-pane").assertExists()
        assertTrue(bounds(price).height > before)
        onNodeWithTag(cvd).assertDoesNotExist()
        onNodeWithTag(price).performMouseInput { doubleClick(center) }
        loaded(cvd)
        assertTrue(abs(before - bounds(price).height) < 2f)
        onNodeWithTag("flow-tab-FOOTPRINT").performClick()
        loaded("flow-footprint-cvd-minimize")
        val grid = "orderflow-footprint-bars"
        onNodeWithTag(grid).performMouseInput { doubleClick(Offset(width * .4f, height * .32f)) }
        loaded("flow-restore-pane")
        onNodeWithTag("desktop-panel-rail").assertExists()
        onNodeWithTag("flow-footprint-cvd-minimize").assertDoesNotExist()
        onNodeWithTag(grid).performMouseInput { doubleClick(Offset(width * .4f, height * .32f)) }
        loaded("flow-footprint-cvd-minimize")
        revealStudyActions("flow-footprint-cvd")
        onNodeWithTag("flow-footprint-cvd-delete").performClick()
        onNodeWithTag(grid).performMouseInput { doubleClick(Offset(width * .4f, height * .32f)) }
        onNodeWithTag("flow-restore-pane").assertDoesNotExist()
        onNodeWithTag("desktop-panel-rail").assertExists()
        onNodeWithTag("flow-tab-DELTA").performClick()
        loaded("flow-cvd-plot")
        val main = bounds("flow-cvd-plot")
        onNodeWithTag("flow-cvd-plot").performMouseInput { doubleClick(center) }
        assertTrue(bounds("flow-cvd-plot").height > main.height)
        onNodeWithTag("flow-delta-plot").assertDoesNotExist()
        onNodeWithTag("flow-restore-pane").performClick()
        assertEquals(main, bounds("flow-cvd-plot"))
    }

    @Test fun anchoredTextStaysPutAcrossOrderFlowZoomAndWorksInFootprint() =
        runDesktopComposeUiTest(width = 1640, height = 1000) {
            val runtime = workspaceWithOrders()
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1640.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            openFlowTab()
            loaded("flow-bubble-plot")
            val plot = onNodeWithTag("flow-bubble-plot")
            val controller = runtime.drawingsForChart(flowToolsId("c1", "c1"))
            fun choose(name: String) {
                onNode(hasTestTag("drawing-group-ANNOTATION-menu") and hasAnyAncestor(hasTestTag("drawing-toolbar")), true)
                    .performClick()
                onNodeWithTag("drawing-tool-$name").performScrollTo().performClick()
            }
            choose("ANCHORED_TEXT")
            plot.performMouseInput {
                moveTo(Offset(width * .34f, height * .28f))
                press()
                moveBy(Offset(245f, 5f))
                release()
            }
            val field = onNodeWithTag("drawing-text")
            field.assertIsFocused().performTextInput("Session plan")
            field.performKeyInput { pressKey(Key.Enter) }
            field.performTextInput("Check gap")
            val initial = field.fetchSemanticsNode().boundsInRoot.topLeft
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
            waitForIdle()
            val pinned = controller.drawings.single()
            assertEquals("Session plan\nCheck gap", pinned.text)
            assertEquals("ANCHORED_TEXT", pinned.tool.name)
            assertEquals(245.0, pinned.param("textWidth"), .1)
            plot.performMouseInput { moveTo(center); scroll(-2f) }
            waitForIdle()
            runOnIdle { controller.openText(pinned.id) }
            assertEquals(initial, field.fetchSemanticsNode().boundsInRoot.topLeft)
            field.performKeyInput { pressKey(Key.Escape) }
            onNodeWithTag("flow-tab-FOOTPRINT").performClick()
            loaded("orderflow-footprint-bars")
            choose("TEXT_BOX")
            onNodeWithTag("orderflow-footprint-bars").performMouseInput { click(Offset(width * .39f, height * .38f)) }
            field.assertIsFocused().performTextInput("Footprint")
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
            waitForIdle()
            assertEquals(pinned, controller.drawings.first())
            assertEquals("Footprint", controller.drawings.last().text)
            assertEquals("TEXT_BOX", controller.drawings.last().tool.name)
        }

    @Test fun orderFlowDrawingMenuAndTradePreviewUseVisibleContract() = runDesktopComposeUiTest(width = 1640, height = 1000) {
        val book = MutableStateFlow(source.openSession(source.accounts.first().id).state.value)
        val runtime = draftWorkspace(book = book)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1640.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        val plot = onNodeWithTag("flow-bubble-plot")
        fun menu(y: Float = .71f) {
            plot.performMouseInput { rightClick(Offset(width * .33f, height * y)) }
            loaded("desktop-plot-menu")
        }
        val controller = runtime.drawingsForChart(flowToolsId("c1", "c1"))
        assertTrue(controller.symbol == source.instruments.first().symbol)
        onNodeWithTag("drawing-toolbar", true).assertIsDisplayed()
        menu()
        listOf("plot-review-one", "plot-review-candles", "plot-review-day").forEach {
            onNodeWithTag(it).assertDoesNotExist()
        }
        capture("price-menu")
        onNodeWithTag("plot-menu-alert").assertExists()
        onNodeWithTag("plot-settings").assertExists()
        onNodeWithTag("move-stop-to-entry").assertExists()
        onNodeWithTag("plot-reset").performScrollTo().performClick()
        fun chooseTool(name: String) {
            onNode(hasTestTag("drawing-group-TREND-menu") and hasAnyAncestor(hasTestTag("drawing-toolbar")),true).performClick()
            onNodeWithTag("drawing-tool-$name").performScrollTo().performClick()
        }
        chooseTool("HORIZONTAL_LINE")
        plot.performMouseInput { click(Offset(width * .42f, height * .17f)) }
        waitForIdle()
        assertEquals(1, controller.drawings.size)
        val original = controller.drawings.first()
        loaded("bar-captions-false-0")
        onNodeWithTag("bar-captions-false-0").performClick()
        runOnIdle {
            val annotated = controller.drawings.single()
            assertEquals("PDH", annotated.text)
            assertEquals(2, annotated.style.rayCaptionSlot)
            assertEquals(original.points, annotated.points)
            controller.undo()
            assertEquals(original, controller.drawings.single())
        }
        chooseTool("TREND_LINE")
        // Use clear chart space below the open-position and order lines on the shared desktop layout.
        plot.performMouseInput {
            click(Offset(width * .25f, height * .54f))
            moveTo(Offset(width * .64f, height * .72f))
            click(Offset(width * .64f, height * .72f))
        }
        waitForIdle()
        assertEquals(2, controller.drawings.size)
        plot.performMouseInput { moveTo(center); scroll(-2f) }
        capture("flow-drawing")
        assertEquals(original, controller.drawings.first())
        menu(.62f)
        onNodeWithTag("plot-menu-BUY-LIMIT").performScrollTo().performClick()
        loaded("desktop-order")
        loaded("flow-trades")
        // Opening a ticket is allowed while holding the contract. Its lines stay hidden until flat.
        val held = onNodeWithTag("flow-trades", true).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue("持仓" in held && "预览" !in held, held)
        runOnIdle { book.value = book.value.copy(positions = emptyList(), orders = emptyList()) }
        waitForIdle()
        val desc = onNodeWithTag("flow-trades", true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue(desc.contains("预览") && desc.contains("限价"),desc)
        menu(.79f)
        onNodeWithTag("plot-menu-SELL-MARKET").performScrollTo().performClick()
        waitForIdle()
        val sell = onNodeWithTag("flow-trades",true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue(sell.substringAfter("预览").contains("卖出") && sell.contains("市价"), sell)
        capture("menu-order-preview")
        onNodeWithTag("flow-tab-FOOTPRINT").performClick()
        loaded("orderflow-footprint-bars")
        onNodeWithTag("orderflow-footprint-prices").performMouseInput { rightClick(Offset(width * .5f, height * .25f)) }
        loaded("desktop-plot-menu")
        onNodeWithTag("plot-menu-alert").performScrollTo().performClick()
        waitForIdle()
        capture("flow-new-alert")
        assertEquals(2,controller.drawings.size)
    }

    @Test fun tabletFlowLongPressAndCvdRestore() = runDesktopComposeUiTest(width = 1100, height = 840) {
        val runtime = workspaceWithOrders()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(1100.dp, 840.dp)) { TradingScreen(runtime) }
        } }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performTouchInput { click() }
        openFlowTab(touch = true)
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-drawing-toolbar", true).assertIsDisplayed()
        onNodeWithTag("flow-bubble-cvd-plot").performTouchInput { doubleClick(center) }
        loaded("flow-restore-pane")
        onNodeWithTag("flow-restore-pane").performTouchInput { click() }
        loaded("flow-bubble-plot")
        val chart = onNodeWithTag("flow-bubble-plot")
        chart.performTouchInput { down(Offset(width * .24f, height * .31f)) }
        mainClock.advanceTimeBy(800)
        chart.performTouchInput { advanceEventTime(800); up() }
        waitForIdle()
        capture("tablet-menu")
        onNodeWithTag("compact-plot-menu").assertExists()
        onNodeWithTag("plot-open-order").performScrollTo().performClick()
        loaded("flow-trades")
        capture("tablet-trades")
        val layer = onNodeWithTag("flow-line-handles",true)
        val handle = layer.fetchSemanticsNode().config[FlowTradeHandles].getValue("draft")
        fun description() = onNodeWithTag("flow-trades",true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        val before = description()
        layer.performTouchInput { swipe(handle,handle + Offset(0f,38f),200) }
        waitForIdle()
        assertTrue(description() != before, before)
        onNodeWithTag("compact-plot-menu").assertDoesNotExist()
        capture("tablet-line-moved")
    }
    @Test fun pushBreakEvenUsesTheActiveTicketPositionAndExistingProtectionPath() = runDesktopComposeUiTest(width = 1570, height = 950) {
        val spec = source.instruments[1]
        val tape = MutableStateFlow(snapshot(source.instruments.first()))
        val delegate = plugin(tape)
        val book = source.openSession(source.accounts.first().id).state.value
        val bid = source.market.value.quotes.getValue(spec.symbol).bid
        val p = Position("flow-only", spec.symbol, Side.BUY, 10, bid - 220, at, stopLoss = bid - 400,
            takeProfit = bid + 175, marginMicros = 0, version = 8)
        val state = MutableStateFlow(book.copy(positions = book.positions.filterNot { it.symbol == spec.symbol } + p))
        val calls = CopyOnWriteArrayList<List<Any?>>()
        val broker = object : BrokerPlugin by delegate {
            override fun openSession(accountId: String): AccountSession {
                val base = source.openSession(accountId)
                return object : AccountSession by base {
                    override val state = state
                    override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult = error("No placement expected")
                    override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long,
                                                         stopLoss: Long?, takeProfit: Long?): TradeResult {
                        calls.add(listOf(accountId, positionId, expectedVersion, stopLoss, takeProfit))
                        state.value = book.copy(positions = listOf(p.copy(stopLoss = stopLoss, version = 9)))
                        return TradeResult(true, "mock")
                    }
                }
            }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1570.dp, 950.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("chart-symbol").performClick()
        onNodeWithTag("symbol-option-${spec.symbol}").performClick()
        tape.value = snapshot(spec)
        loaded("flow-trades")
        onNodeWithTag("workspace-symbol-main",true).assertTextEquals(source.instruments.first().symbol)
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width * .30f, height * .4f)) }
        onNodeWithTag("move-stop-to-entry").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(listOf<Any?>(book.accountId, p.id, p.version, p.entryPrice, p.takeProfit), calls.single())
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width * .33f, height * .3f)) }
        onNodeWithTag("move-stop-to-entry").assertDoesNotExist()
        onNodeWithTag("plot-settings").performScrollTo().performClick()
        waitForIdle()
        capture("flow-app-settings")
        assertEquals(1, calls.size)
    }
    @Test fun lineDragsAndChartExitsAreRoutedToFlowContract() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val spec = source.instruments[1]
        val tape = MutableStateFlow(snapshot(source.instruments.first()))
        val delegate = plugin(tape)
        val book = source.openSession(source.accounts.first().id).state.value
        val bid = source.market.value.quotes.getValue(spec.symbol).bid
        val step = spec.tickSize
        val p = Position("P", spec.symbol, Side.BUY, 10, bid - 120*step, at, stopLoss = bid - 300*step,
            takeProfit = bid + 300*step, marginMicros = 0, version = 8)
        val limit = OrderRequest(spec.symbol, Side.BUY, OrderKind.LIMIT, 10, bid - 180*step, bid - 220*step, bid + 150*step)
        val pending = PendingOrder("W", limit, at, version = 7)
        val state = MutableStateFlow(book.copy(positions = listOf(p), orders = listOf(pending)))
        val calls = CopyOnWriteArrayList<String>()
        fun record(call: String): TradeResult { calls.add(call); return TradeResult(true, "mock") }
        val broker = object : BrokerPlugin by delegate {
            override fun openSession(accountId: String): AccountSession {
                val base = source.openSession(accountId)
                return object : AccountSession by base {
                    override val state = state
                    override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult = error("Preview must not place")
                    override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(entryPrice)
                    override fun previewOrderProtection(orderId: String, stopLoss: Long?, takeProfit: Long?) = OrderPreview(limit.entryPrice)
                    override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long,
                        stopLoss: Long?, takeProfit: Long?) = record("pos-$positionId-$expectedVersion-$stopLoss-$takeProfit")
                    override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) =
                        record("edit-$orderId-$expectedVersion-$entryPrice")
                    override suspend fun modifyOrderProtection(requestId: String, orderId: String, expectedVersion: Long,
                        stopLoss: Long?, takeProfit: Long?) = record("leg-$orderId-$expectedVersion-$stopLoss-$takeProfit")
                    override suspend fun cancelOrder(requestId: String, orderId: String) = record("cancel-$orderId")
                    override suspend fun closePosition(requestId: String, positionId: String) = record("close-$positionId")
                }
            }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        kotlinx.coroutines.runBlocking { runtime.tradingPreferences.setSkipConfirmation(true) }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("chart-symbol").performClick()
        onNodeWithTag("symbol-option-${spec.symbol}").performClick()
        tape.value = snapshot(spec)
        loaded("flow-line-handles")
        val view = onNodeWithTag("flow-line-handles", true)
        fun handles() = view.fetchSemanticsNode().config[FlowTradeHandles]
        fun start(id: String, dy: Float) {
            val point = handles().getValue(id)
            view.performMouseInput { moveTo(point); press(); moveBy(Offset(0f, dy)) }
            waitForIdle()
            onNodeWithTag("flow-drag-readout",true).assertIsDisplayed()
        }
        fun end() {
            view.performMouseInput { release() }
            waitForIdle()
            onNodeWithTag("flow-drag-readout",true).assertDoesNotExist()
        }
        capture("flow-test-lines")
        // Grab the line away from its label, then cancel. The stationary press is never an edit.
        val leg = handles().getValue("position-P-tp")
        view.performMouseInput { moveTo(Offset(width*.40f, leg.y)); press(); moveBy(Offset(0f,21f)) }
        waitForIdle()
        onNodeWithTag("flow-drag-readout",true).assertIsDisplayed()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag("flow-drag-readout",true).assertDoesNotExist()
        end()
        assertTrue(calls.isEmpty())
        start("pending-W", -24f)
        assertTrue(calls.isEmpty())
        capture("flow-test-moving")
        end()
        assertTrue(calls.single().startsWith("edit-W-7-"), calls.toString())
        assertTrue(calls.single().substringAfterLast('-').toLong() > limit.entryPrice!!)
        start("position-P-sl", -30f)
        end()
        assertTrue(calls[1].startsWith("pos-P-8-") && calls[1].endsWith("-${p.takeProfit}"), calls.toString())
        start("position-P-tp", 30f)
        end()
        assertTrue(calls[2].startsWith("pos-P-8-${p.stopLoss}-"), calls.toString())
        start("pending-W-tp", 24f)
        end()
        assertTrue(calls[3].startsWith("leg-W-7-${limit.stopLoss}-"), calls.toString())
        start("pending-W-sl", 16f)
        end()
        assertTrue(calls[4].startsWith("leg-W-7-") && calls[4].endsWith("-${limit.takeProfit}"), calls.toString())
        start("pending-W", 14f)
        state.value = state.value.copy(orders = listOf(pending.copy(version=9)))
        waitForIdle()
        end()
        assertEquals(5,calls.size)
        kotlinx.coroutines.runBlocking { runtime.tradingPreferences.setSkipConfirmation(false) }
        waitForIdle()
        start("pending-W", -18f)
        end()
        loaded("confirm-pending-entry")
        assertEquals(5,calls.size)
        onNodeWithTag("confirm-pending-entry").performClick()
        waitForIdle()
        assertTrue(calls.last().startsWith("edit-W-9-"), calls.toString())
        assertEquals(6,calls.size)
        kotlinx.coroutines.runBlocking { runtime.tradingPreferences.setSkipConfirmation(true) }
        waitForIdle()
        waitUntil(timeoutMillis=5000) { handles().isNotEmpty() }
        onNodeWithTag("flow-cancel-order-W", true).performMouseInput { click(center) }
        waitForIdle()
        onNodeWithTag("flow-close-position-P", true).performMouseInput { click(center) }
        waitForIdle()
        assertEquals(listOf("cancel-W","close-P"),calls.takeLast(2))
    }

    @Test fun entryQuantityAndSubmitUseTheCurrentOrderTicket() = runDesktopComposeUiTest(width=1600,height=1000) {
        val runtime = draftWorkspace()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-account-bar", true).assertIsDisplayed()
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width * .4f, height * .84f)) }
        loaded("desktop-plot-menu")
        onNodeWithTag("plot-menu-BUY-LIMIT").performScrollTo().performClick()
        loaded("flow-edit-quantity")
        fun text() = onNodeWithTag("flow-trades",true).fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        val before = text()
        onNodeWithTag("flow-edit-quantity", true).performMouseInput { click(center) }
        loaded("chart-draft-quantity")
        onNodeWithTag("chart-draft-quantity").performTextReplacement("0")
        waitForIdle()
        assertEquals(before, text())
        onNodeWithTag("chart-draft-quantity").performTextReplacement("2")
        waitForIdle()
        assertTrue(text() != before && text().contains("2"), text())
        capture("flow-quantity-edit")
        onNodeWithContentDescription("关闭数量编辑").performClick()
        waitForIdle()
        onNodeWithTag("chart-draft-quantity").assertDoesNotExist()
        onNodeWithTag("flow-submit-draft", true).performMouseInput { click(center) }
        waitForIdle()
        capture("flow-order-review")
        // The simulated account has confirmation enabled. Never confirm even a demo trade here.
        assertTrue(onAllNodes(isDialog(), true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun draftDragEditsTicketAndTouchCanPullNewBrackets() = runDesktopComposeUiTest(width=1600,height=1000) {
        val runtime = draftWorkspace()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width * .40f, height * .84f)) }
        loaded("desktop-plot-menu")
        onNodeWithTag("plot-menu-BUY-LIMIT").performScrollTo().performClick()
        loaded("desktop-order")
        loaded("flow-line-handles")
        val view = onNodeWithTag("flow-line-handles",true)
        fun desc() = onNodeWithTag("flow-trades",true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        fun move(id: String, dy: Float) {
            val before = desc()
            val point = view.fetchSemanticsNode().config[FlowTradeHandles].getValue(id)
            view.performTouchInput { swipe(point,point + Offset(0f,dy),220) }
            waitForIdle()
            assertTrue(desc() != before,"$id unchanged: $before")
        }
        move("draft", -45f)
        move("draft-tp", -54f)
        move("draft-sl", 50f)
        move("draft-sl", -20f)
        onNodeWithTag("flow-draft-zones").assertIsDisplayed()
        capture("flow-draft-adjusted")
        onNodeWithTag("flow-tab-FOOTPRINT").performClick()
        loaded("orderflow-footprint-bars")
        loaded("flow-line-handles")
        move("draft",24f)
        onNodeWithTag("flow-footprint-order-prices").assertIsDisplayed()
        capture("flow-footprint-adjusted")
    }
    private fun installTwo(runtime: TradingRuntime, key: String) = kotlinx.coroutines.runBlocking {
        runtime.indicatorsForChart(key).apply(com.unitrading.app.IndicatorSettings(listOf(
            com.unitrading.chart.IndicatorConfig("rsi1", com.unitrading.chart.IndicatorKind.RSI),
            com.unitrading.chart.IndicatorConfig("rsi2", com.unitrading.chart.IndicatorKind.RSI, params = mapOf("period" to 6.0)),
            com.unitrading.chart.IndicatorConfig("hidden", com.unitrading.chart.IndicatorKind.MA, visible = false)
        )))
    }

    @Test fun ordinaryStudyButtonsAreIndependent() = runDesktopComposeUiTest(width=1600,height=1000) {
        val runtime = workspaceWithOrders()
        installTwo(runtime, "main")
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        loaded("chart-study-rsi1-minimize")
        val first = bounds("chart-study-rsi1-minimize")
        val second = bounds("chart-study-rsi2-minimize")
        onNodeWithTag("chart-study-rsi1-delete").assertDoesNotExist()
        onNodeWithTag("chart-study-rsi1-maximize").assertDoesNotExist()
        capture("normal-study-buttons")
        onNodeWithTag("chart-study-rsi1-minimize").performMouseInput { click() }
        loaded("chart-study-rsi1-collapsed")
        revealStudyActions("chart-study-rsi2")
        onNodeWithTag("chart-study-rsi2-maximize").performMouseInput { click() }
        onNodeWithTag("chart-study-rsi1-collapsed").assertDoesNotExist()
        onNodeWithTag("chart-study-rsi2-maximize").performClick()
        loaded("chart-study-rsi1-collapsed")
        onNodeWithTag("chart-study-rsi1-minimize").performClick()
        assertEquals(first, bounds("chart-study-rsi1-minimize"))
        assertEquals(second, bounds("chart-study-rsi2-minimize"))
        revealStudyActions("chart-study-rsi2")
        assertEquals(second, bounds("chart-study-rsi2-minimize"))
        onNodeWithTag("chart-study-rsi2-delete").performMouseInput { click() }
        waitUntil(timeoutMillis = 5000L) { runtime.indicatorsForChart("main").settings.value.indicators.size == 2 }
        assertEquals(listOf("rsi1", "hidden"), runtime.indicatorsForChart("main").settings.value.indicators.map { it.id })
        revealStudyActions("chart-study-rsi1")
        onNodeWithTag("chart-study-rsi1-delete").assertIsDisplayed()
    }

    @Test fun independentStudyControlsAndWindowMode() = runDesktopComposeUiTest(width=1680,height=1070) {
        val runtime = workspaceWithOrders()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1680.dp, 1070.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        installTwo(runtime, flowToolsId("c1", "c1"))
        loaded("flow-study-rsi1-minimize")
        loaded("flow-study-rsi2-minimize")
        val price = "flow-bubble-plot"
        val before = bounds(price)
        val cvd = "flow-bubble-cvd"
        val delta = "flow-bubble-delta"
        onNodeWithTag("$delta-delete").assertDoesNotExist()
        onNodeWithTag("$delta-maximize").assertDoesNotExist()
        onNodeWithTag("$delta-value").assertIsDisplayed()
        val arrow = bounds("$delta-minimize")
        assertTrue(arrow.left >= bounds("$delta-plot").right)
        capture("flow-study-buttons")
        onNodeWithTag("$cvd-minimize").performMouseInput { click() }
        loaded("$cvd-collapsed")
        onNodeWithTag("$delta-plot").assertIsDisplayed()
        onNodeWithTag("flow-study-rsi1-minimize").performMouseInput { click() }
        loaded("flow-study-rsi1-collapsed")
        revealStudyActions("flow-study-rsi2")
        onNodeWithTag("flow-study-rsi2-maximize").performMouseInput { click() }
        onNodeWithTag(price).assertDoesNotExist()
        onNodeWithTag("$cvd-collapsed").assertDoesNotExist()
        onNodeWithTag("flow-study-rsi2-maximize").performClick()
        loaded("flow-study-rsi1-collapsed")
        loaded("$cvd-collapsed")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        onNodeWithTag("desktop-panel-rail").assertDoesNotExist()
        onNodeWithTag("desktop-terminal").assertDoesNotExist()
        onNodeWithTag("chart-toolbar", true).assertIsDisplayed()
        loaded("flow-study-rsi1-collapsed")
        loaded("$cvd-collapsed")
        assertTrue(bounds(price).width > before.width)
        capture("flow-studies-fullscreen")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        onNodeWithTag("flow-study-rsi1-minimize").performClick()
        onNodeWithTag("$delta-minimize").performClick()
        loaded("$delta-collapsed")
        loaded("$cvd-collapsed")
        assertEquals(arrow.right, bounds("$delta-minimize").right)
        onNodeWithTag("$delta-value").assertIsDisplayed()
        onNodeWithTag("$cvd-value").assertIsDisplayed()
        capture("flow-studies-collapsed")
        assertTrue(bounds(price).height > before.height)
        onNodeWithTag("$delta-minimize").performClick()
        onNodeWithTag("$cvd-minimize").performClick()
        assertEquals(before,bounds(price))
        revealStudyActions(cvd)
        onNodeWithTag("$cvd-maximize").performClick()
        onNodeWithTag("$delta-plot").assertDoesNotExist()
        revealStudyActions(cvd)
        onNodeWithTag("$cvd-delete").performClick()
        loaded("$delta-plot")
        onNodeWithTag("$cvd-plot").assertDoesNotExist()
        revealStudyActions(delta)
        onNodeWithTag("$delta-delete").performClick()
        onNodeWithTag("flow-bubble-delta").assertDoesNotExist()
        onNodeWithTag("chart-layers").performClick()
        onNodeWithText("下方 Delta 副图").performClick()
        loaded("$cvd-plot")
        loaded("$delta-plot")
        onNodeWithTag("chart-layers").performClick()
        revealStudyActions("flow-study-rsi1")
        onNodeWithTag("flow-study-rsi1-delete").performClick()
        waitUntil(timeoutMillis = 6000L) { runtime.indicatorsForChart(flowToolsId("c1", "c1")).settings.value.indicators.size == 2 }
        revealStudyActions("flow-study-rsi2")
        onNodeWithTag("flow-study-rsi2-maximize").assertIsDisplayed()
        onNodeWithTag("flow-tab-FOOTPRINT").performClick()
        loaded("flow-footprint-cvd-minimize")
        revealStudyActions("flow-footprint-cvd")
        onNodeWithTag("flow-footprint-cvd-maximize").performClick()
        onNodeWithTag("orderflow-footprint-bars").assertDoesNotExist()
        onNodeWithTag("flow-footprint-cvd-minimize").performClick()
        loaded("flow-footprint-cvd-collapsed")
        revealStudyActions("flow-footprint-cvd")
        onNodeWithTag("flow-footprint-cvd-delete").performClick()
        loaded("orderflow-footprint-bars")
    }

    @Test fun multipleTabsKeepTheirTicketInstrumentAndStudies() = runDesktopComposeUiTest(width=1680,height=1010) {
        val spec = source.instruments.first()
        val other = source.instruments[1]
        val tape = MutableStateFlow(snapshot(spec))
        val runtime = draftWorkspace(tape)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1680.dp, 1010.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        installTwo(runtime, flowToolsId("c1", "c1"))
        loaded("flow-study-rsi1-minimize")
        onNodeWithTag("flow-bubble-cvd-minimize").performClick()
        loaded("flow-bubble-cvd-divider")
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width * .40f, height * .68f)) }
        onNodeWithTag("plot-menu-BUY-LIMIT").performScrollTo().performClick()
        loaded("flow-line-handles")
        fun hasDraft() = onAllNodesWithTag("flow-line-handles",true).fetchSemanticsNodes().any {
            it.config.getOrNull(FlowTradeHandles)?.containsKey("draft") == true
        }
        assertTrue(hasDraft())
        openFlowTab()
        loaded("workspace-tab-c2")
        loaded("flow-bubble-cvd-plot")
        onNodeWithTag("workspace-symbol-c2",true).assertTextEquals(spec.symbol)
        onNodeWithTag("flow-study-rsi1-minimize").assertDoesNotExist()
        onNodeWithTag("desktop-order").assertIsDisplayed()
        assertTrue(!hasDraft())
        onNodeWithTag("chart-symbol").performClick()
        onNodeWithTag("symbol-option-${other.symbol}").performClick()
        tape.value = snapshot(other)
        loaded("flow-bubble-plot")
        onNodeWithTag("workspace-symbol-c1",true).assertTextEquals(spec.symbol)
        onNodeWithTag("workspace-symbol-c2",true).assertTextEquals(other.symbol)
        onNodeWithTag("flow-tab-DELTA").performClick()
        loaded("flow-cvd-plot")
        openFlowTab()
        loaded("workspace-tab-c3")
        onNodeWithTag("workspace-symbol-c3",true).assertTextEquals(other.symbol)
        loaded("flow-bubble-plot")
        capture("flow-multiple-tabs")
        onNodeWithTag("workspace-tab-c1").performClick()
        tape.value = snapshot(spec)
        loaded("flow-bubble-cvd-collapsed")
        loaded("flow-study-rsi1-minimize")
        loaded("desktop-order")
        loaded("flow-line-handles")
        assertTrue(hasDraft())
        onNodeWithTag("close-workspace-c3").performClick()
        assertTrue(hasDraft())
        onNodeWithTag("close-workspace-c1").performClick()
        tape.value = snapshot(other)
        onNodeWithTag("workspace-tab-c2").performClick()
        loaded("flow-cvd-plot")
        onNodeWithTag("desktop-order").assertIsDisplayed()
        onNodeWithTag("close-workspace-c2").performClick()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        onNodeWithTag("workspace-symbol-main",true).assertTextEquals(spec.symbol)
    }

    @Test fun tabletMultipleOrderFlowTabsAndTouchButtons() = runDesktopComposeUiTest(width=1150,height=880) {
        val runtime = workspaceWithOrders()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(1150.dp,880.dp)) { TradingScreen(runtime) }
        } }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performTouchInput { click() }
        openFlowTab(touch = true)
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-bubble-delta-minimize").performTouchInput { click() }
        loaded("flow-bubble-delta-collapsed")
        onNodeWithTag("new-order-flow").performTouchInput { click() }
        loaded("workspace-tab-order-flow-2")
        loaded("flow-bubble-delta-plot")
        capture("tablet-flow-tabs")
        onNodeWithTag("workspace-tab-order-flow").performScrollTo().performTouchInput { click() }
        loaded("flow-bubble-delta-collapsed")
        onNodeWithTag("flow-bubble-delta-maximize").assertDoesNotExist()
        onNodeWithTag("flow-bubble-delta-minimize").performTouchInput { longClick() }
        onNodeWithTag("flow-bubble-delta-collapsed").assertIsDisplayed()
        onNodeWithTag("flow-bubble-delta-maximize").performTouchInput { click() }
        loaded("flow-restore-pane")
        onNodeWithTag("flow-restore-pane").performTouchInput { click() }
        loaded("flow-bubble-delta-collapsed")
    }

    @Test fun communityCreditRowsOnlyOpenTheGivenLinkOnClick() = runDesktopComposeUiTest(width=1600,height=1000) {
        val runtime = workspaceWithOrders()
        val calls = mutableListOf<String>()
        val urls = object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) { calls += uri }
        }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f),
            androidx.compose.ui.platform.LocalUriHandler provides urls) {
            Box(Modifier.requiredSize(1600.dp,1000.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("open-settings").performScrollTo().performClick()
        loaded("settings-nav-SETTINGS_OTHER")
        onNodeWithTag("settings-nav-SETTINGS_OTHER").performScrollTo().performClick()
        loaded("settings-discord")
        onNodeWithText("RedSTARCheng · XAU真爱粉").assertIsDisplayed()
        onNodeWithText("https://discord.gg/9su9qkRX5").assertIsDisplayed()
        capture("settings-community")
        assertTrue(calls.isEmpty())
        onNodeWithTag("settings-discord").performClick()
        assertEquals(listOf("https://discord.gg/9su9qkRX5"),calls)
    }
    @Test fun connectionPopoverPreservesMessageAndSyncState() = runDesktopComposeUiTest(width=660,height=450) {
        var count = 0
        var busy by mutableStateOf(false)
        var ready by mutableStateOf(true)
        var connected by mutableStateOf(true)
        var light by mutableStateOf(true)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme(if (light) ThemeSettings(ThemePreset.LIGHT) else ThemeSettings()) {
                val snap = source.market.value.copy(connected = connected, tradingReady = ready,
                    statusMessage = if (!connected) "已断开 · 网络异常" else
                        "已连接 · Rithmic · LucidTrading · 净额持仓 · 当前K线正在补齐")
                ConnectionStatusControl(snap, compact = true, busy = busy, onSync = { count++ })
            }
        } }
        onNodeWithTag("connection-status").performClick()
        loaded("connection-details")
        for (msg in listOf("已连接", "Rithmic · LucidTrading", "净额持仓", "当前K线正在补齐")) {
            onNodeWithText(msg).assertIsDisplayed()
        }
        capture("connection-light")
        onNodeWithTag("resynchronize-account").performClick()
        waitForIdle()
        assertEquals(1, count)
        runOnIdle { light=false; busy=true }
        onNodeWithTag("connection-status").performClick()
        onNodeWithTag("resynchronize-account").assertIsNotEnabled()
        onNodeWithText("正在同步…").assertIsDisplayed()
        runOnIdle { ready=false; busy=false }
        onNodeWithText("交易未就绪").assertIsDisplayed()
        onNodeWithTag("resynchronize-account").assertIsEnabled()
        capture("connection-dark")
        runOnIdle { connected=false }
        onNodeWithText("已断开").assertIsDisplayed()
        onNodeWithText("网络异常").assertIsDisplayed()
        onNodeWithTag("resynchronize-account").assertIsNotEnabled()
        assertEquals(1,count)
    }

    @Test fun bubbleChartUsesOnlyTheSelectedPriceSource() = runDesktopComposeUiTest(width = 1420, height = 900) {
        val runtime = workspaceWithOrders()
        val prefs = runtime.chartPreferences
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1420.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("rail-order-flow").performClick()
        loaded("flow-bubble-plot")
        fun labels() = onNodeWithTag("flow-bubble-plot", true).fetchSemanticsNode().config[FlowAxisReadout]
        val candle = labels().take(2)
        val instrument = source.instruments.first()
        val quote = source.market.value.quotes.getValue(instrument.symbol)
        assertEquals(listOf(instrument.symbol, instrument.formatPrice(snapshot(instrument).trades.last().price)), candle)
        runOnIdle { prefs.selectPriceAxis(prefs.priceAxis.value.copy(bidAskLines = true)) }
        assertEquals(listOf("Bid ${instrument.formatPrice(quote.bid)}", "Ask ${instrument.formatPrice(quote.ask)}"), labels())
        capture("axis-bid-ask")
        runOnIdle { prefs.selectPriceAxis(prefs.priceAxis.value.copy(bidAskLines = false)) }
        assertEquals(candle, labels().take(2))
    }

    @Test fun priceBadgeUsesLiveCandleNotVisibleHistory() = runDesktopComposeUiTest(width=1320,height=880) {
        val base = mes.copy(symbol = "@NQ")
        val data = snapshot().let { snap ->
            snap.copy(symbol=base.symbol, trades=snap.trades.mapIndexed { i, tick ->
                tick.copy(price = 2816925L + (i % 9 - 5) * 25L)
            })
        }
        val src = MutableStateFlow(data)
        val broker = object : BrokerPlugin by source {
            override val marketData = object : MarketDataSource {
                override val provider = MarketProvider.RITHMIC
                override fun trades(symbol: String) = kotlinx.coroutines.flow.flow {
                    val contract = TradeContract(MarketSession(provider), mes.copy(symbol="NQH7"),
                        CmeElectronicSession(at - 1_000,at + 4_000_000))
                    emit(TradeBatch(contract, TapeStatus.LIVE,
                        added = src.value.trades.mapIndexed { i, trade -> TapePrint(i + 1L, trade) }))
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        val end = (data.trades.last().timeMs / 60000 + 1)*60000
        var now = end - 32000
        val clock = { now }
        var light by mutableStateOf(true)
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartSessionClock provides clock) {
            TradingTheme(if (light) ThemeSettings(ThemePreset.LIGHT) else ThemeSettings()) {
                OrderFlowPanel(broker,base,Timeframe.M1,onClose={})
            }
        } }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-tab-BUBBLES").performClick()
        loaded("flow-bubble-plot")
        fun tag() = onNodeWithTag("flow-bubble-plot",true).fetchSemanticsNode().config[FlowAxisReadout]
        assertEquals(listOf("@NQ","28169.25","00:32"), tag())
        for (removed in listOf("ranges", "zoom-in","zoom-out","auto","range-all","range-1h","range-4h","reset","latest"))
            onNodeWithTag("flow-bubble-$removed").assertDoesNotExist()
        capture("axis-price-light")
        onNodeWithTag("flow-bubble-plot").performMouseInput { moveTo(center);scroll(-7f);exit() }
        onNodeWithTag("flow-bubble-plot").performTouchInput { swipeRight() }
        assertTrue(!bubbleFlag(FlowFollowing))
        runOnIdle { light=false; now=end-31000 }
        mainClock.advanceTimeBy(1200)
        waitUntil(timeoutMillis=4000) { tag().last()=="00:31" }
        assertEquals(listOf("@NQ","28169.25","00:31"),tag())
        capture("axis-price-dark")
        onNodeWithTag("flow-bubble-latest").assertDoesNotExist()
        runOnIdle { now=end+100 }
        mainClock.advanceTimeBy(1200)
        waitUntil(timeoutMillis=4000) { tag().size==2 }
        assertEquals(listOf("@NQ","28169.25"),tag())
    }

    @Test fun fullscreenChartCanDraftWithoutReopeningDock() = runDesktopComposeUiTest(width=1600,height=970) {
        val runtime = workspaceWithOrders()
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp,970.dp)) { TradingScreen(runtime) }
        } }
        openFlowTab()
        loaded("flow-bubble-plot")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        onNodeWithTag("fullscreen-chart-workspace").assertIsDisplayed()
        onNodeWithTag("flow-bubble-cvd-plot").assertIsDisplayed()
        onNodeWithTag("flow-bubble-plot").performMouseInput { rightClick(Offset(width*.34f, height*.68f)) }
        onNodeWithTag("plot-menu-BUY-LIMIT").performScrollTo().performClick()
        loaded("flow-line-handles")
        val floating = bounds("desktop-order")
        val panel = bounds("order-flow-panel")
        assertTrue(floating.left > panel.left && floating.right < panel.right && floating.top > panel.top && floating.bottom < panel.bottom)
        onNodeWithTag("desktop-panel-rail").assertDoesNotExist()
        capture("flow-fullscreen-ticket")
        onNodeWithTag("chart-fullscreen").performScrollTo().performClick()
        loaded("desktop-panel-rail")
        onNodeWithTag("desktop-order").assertIsDisplayed()
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.bubbleFlag(key: androidx.compose.ui.semantics.SemanticsPropertyKey<Boolean>) =
    onNodeWithTag("flow-bubble-plot", true).fetchSemanticsNode().config[key]
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.bubbleAction(name: String) {
    val list = onNodeWithTag("flow-bubble-plot",true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
    val item = list.first { it.label == name }
    runOnIdle { assertTrue(item.action()) }
    waitForIdle()
}
