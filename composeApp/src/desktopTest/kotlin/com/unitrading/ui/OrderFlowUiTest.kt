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
import kotlinx.coroutines.flow.MutableStateFlow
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

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.assertMaterialRailItems(items: List<Pair<String, String>>) {
        val rail = bounds("desktop-panel-rail")
        var previousTag: String? = null
        items.forEach { (tag, label) ->
            onNodeWithTag("$tag-item").performScrollTo().assertIsDisplayed()
            val item = bounds("$tag-item")
            assertTrue(item.height >= 80f, "$label has room for its native toggle and permanent label")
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
        val base = themePalette(theme)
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
        onNodeWithTag("flow-merge").performScrollTo().performClick()
        onNodeWithTag("flow-adjacent").performScrollTo().assertIsDisplayed()
        onNodeWithTag("flow-bubble-min").performScrollTo().assertTextContains("≥ 30 张")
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
            loaded("flow-bubble-overlap")
            val plot = onNodeWithTag("flow-bubble-plot")
            val center = Offset((bounds("flow-bubble-plot").width - 68f) / 2f - 104f,
                (bounds("flow-bubble-plot").height - 24f) / 2f)
            // Neither the start nor the end of this minute is a separate trade target.
            plot.performTouchInput { click(Offset(30f, center.y)) }
            onNodeWithTag("flow-bubble-detail").assertDoesNotExist()
            plot.performTouchInput { click(center) }
            val detail = onNodeWithTag("flow-bubble-detail")
            detail.assertIsDisplayed().assertTextContains("40 张").performClick()
            // The smaller sell is hidden by default but can own the identical hit target.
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
                        click(Offset(29f + (this.width - 68f - 58f) / (2 * count), this.height - 60f))
                    }
                    onNodeWithTag("flow-bubble-detail").assertIsDisplayed().performClick()
                }
                onNodeWithTag("flow-merge").performScrollTo().performClick()
                loaded("flow-bubble-plot")
                onNodeWithTag("flow-bubble-grid").performScrollTo().performClick()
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

    @Test fun sidebarOrderFlowTakesHalfTheChartAndKeepsOtherPanels() = runDesktopComposeUiTest(width = 1600, height = 1000) {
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
        onNodeWithTag("rail-order-flow").performClick()
        onNodeWithTag("rail-order-flow").assertIsOn()
        val panel = bounds("order-flow-panel")
        val chart = bounds("desktop-chart")
        val area = bounds("desktop-chart-area")
        assertTrue(chart.right <= panel.left + 1f)
        assertTrue(abs(chart.width - panel.width) <= 1f, "Order flow occupies half of the original chart area")
        assertEquals(originalChart, area)
        assertTrue(abs(chart.width + panel.width + 8f - originalChart.width) <= 1f)
        assertEquals(chart.top, panel.top)
        assertEquals(chart.bottom, panel.bottom)
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag), "$tag stays in place") }
        waitUntil(timeoutMillis = 15_000L) { watched.lastOrNull() == spec.symbol }
        onNodeWithTag("flow-expand").performClick()
        assertEquals(area, bounds("order-flow-panel"))
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-merge").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        onNodeWithTag("flow-expand").performClick()
        assertEquals(panel, bounds("order-flow-panel"))
        assertEquals(listOf(spec.symbol), watched.toList())
        onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
        loaded("orderflow-footprint-bars")
        capture("desktop-workspace")
        onNodeWithTag("rail-order-flow").performClick()
        onNodeWithTag("rail-order-flow").assertIsOff()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        assertEquals(originalChart, bounds("desktop-chart"))
        waitUntil(timeoutMillis = 15_000L) { watched.isNotEmpty() && watched.last() == null }
        onNodeWithTag("rail-order-flow").performClick()
        onNodeWithTag("close-order-flow").performClick()
        onNodeWithTag("rail-order-flow").assertIsOff()
        onNodeWithTag("order-flow-panel").assertDoesNotExist()
        assertEquals(originalChart, bounds("desktop-chart"))
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag)) }
        waitUntil(timeoutMillis = 15_000L) { watched.isNotEmpty() && watched.last() == null }
        assertEquals(before, runtime.desktopLayout.preferences.value)
    }

    @Test fun draggingAndKeyboardResizeOnlyTheTwoHalvesAndSaveTheSplit() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val spec = source.instruments.first()
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(plugin(MutableStateFlow(snapshot(spec)))))
            .apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("rail-order-flow").performClick()
        val initialChart = bounds("desktop-chart")
        val initialFlow = bounds("order-flow-panel")
        val otherPanels = listOf("desktop-order", "desktop-sidebar", "desktop-terminal", "desktop-panel-rail")
            .associateWith { bounds(it) }
        onNodeWithTag("resize-order-flow").performTouchInput { swipe(center, center + Offset(-120f, 0f)) }
        assertTrue(bounds("order-flow-panel").width > initialFlow.width + 80f)
        assertTrue(bounds("desktop-chart").width < initialChart.width - 80f)
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag), "$tag does not move when changing the chart split") }
        val draggedFraction = runtime.desktopLayout.preferences.value.orderFlowFraction
        assertTrue(abs(draggedFraction - .5f) > .05f)
        waitUntil(timeoutMillis = 5_000L) { DesktopLayoutController(store).preferences.value.orderFlowFraction == draggedFraction }
        capture("desktop-workspace-resized")
        onNodeWithTag("resize-order-flow").performTouchInput { click() }
        onNodeWithTag("resize-order-flow").performKeyInput { keyDown(Key.DirectionRight); keyUp(Key.DirectionRight) }
        val keyboardFraction = runtime.desktopLayout.preferences.value.orderFlowFraction
        assertTrue(keyboardFraction != draggedFraction)
        waitUntil(timeoutMillis = 5_000L) { DesktopLayoutController(store).preferences.value.orderFlowFraction == keyboardFraction }
        onNodeWithTag("resize-order-flow").performTouchInput { doubleClick() }
        waitUntil(timeoutMillis = 5_000L) { DesktopLayoutController(store).preferences.value.orderFlowFraction == .5f }
        assertEquals(.5f, runtime.desktopLayout.preferences.value.orderFlowFraction)
        assertTrue(abs(bounds("desktop-chart").width - bounds("order-flow-panel").width) <= 1f)
        otherPanels.forEach { (tag, original) -> assertEquals(original, bounds(tag)) }
    }

    @Test fun narrowDesktopKeepsTwoUsableHalvesAndTheMarketSidebar() = runDesktopComposeUiTest(width = 900, height = 650) {
        val spec = source.instruments.first()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin(MutableStateFlow(snapshot(spec)))))
            .apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(900.dp, 650.dp)) { TradingScreen(runtime) }
        } }
        val preferred = runtime.desktopLayout.preferences.value
        val originalSidebar = bounds("desktop-sidebar")
        val terminalHeight = bounds("desktop-terminal").height
        onNodeWithTag("rail-order-flow").performScrollTo().performClick()
        onNodeWithTag("desktop-workspace").assertIsDisplayed()
        onNodeWithTag("desktop-sidebar").assertIsDisplayed()
        onNodeWithTag("desktop-order").assertDoesNotExist()
        assertMaterialRailItems(listOf("rail-market" to "行情", "rail-terminal" to "持仓", "rail-order-flow" to "订单流"))
        onNodeWithTag("rail-order-flow").assertIsOn()
        val chart = bounds("desktop-chart")
        val panel = bounds("order-flow-panel")
        val area = bounds("desktop-chart-area")
        assertTrue(abs(chart.width - panel.width) <= 1f)
        assertTrue(chart.width >= 239f && panel.width >= 239f)
        assertEquals(originalSidebar, bounds("desktop-sidebar"))
        assertTrue(panel.right <= bounds("desktop-sidebar").left)
        assertEquals(area.width, bounds("desktop-terminal").width)
        assertEquals(terminalHeight, bounds("desktop-terminal").height)
        assertEquals(preferred, runtime.desktopLayout.preferences.value, "Window constraints must not overwrite saved panel sizes")
        onNodeWithTag("chart-toolbar").assertIsDisplayed()
        onNodeWithTag("interval-menu").performScrollTo().assertIsDisplayed()
        onNodeWithTag("chart-symbol").performScrollTo().assertIsDisplayed()
        onNodeWithTag("open-order-flow").assertDoesNotExist()
        onNodeWithTag("close-order-flow").assertIsDisplayed()
        loaded("orderflow-footprint-prices")
        assertTrue(bounds("orderflow-footprint-prices").height >= 36f, "The short analysis panel must show at least one complete footprint row: prices=${bounds("orderflow-footprint-prices")}, panel=${bounds("order-flow-panel")}")
        val lastPrice = snapshot(spec).trades.last().price
        onNodeWithTag("orderflow-footprint-price-$lastPrice").assertIsDisplayed()
        capture("narrow-desktop-workspace")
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
        onNodeWithTag("rail-order-flow").performScrollTo().performTouchInput { click() }
        loaded("orderflow-footprint-bars")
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
        onNodeWithTag("rail-order-flow").performScrollTo().performTouchInput { click() }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-expand").performTouchInput { click() }
        onNodeWithTag("rail-terminal").assertIsOn()
        assertTrue(bounds("desktop-chart").width > 0f)
        assertEquals(listOf(spec.symbol, null, spec.symbol), watched.toList())
        // Also resize from split view while the toggle would otherwise have a tooltip open.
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
        onNodeWithTag("flow-bubble-auto").assertIsNotSelected()
        onNodeWithTag("flow-bubble-plot").performTouchInput { doubleClick(Offset(width - 18f, center.y)) }
        onNodeWithTag("flow-bubble-auto").assertIsSelected()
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
        onNodeWithTag("flow-bubble-latest").assertIsDisplayed().performClick()
        onNodeWithTag("flow-bubble-latest").assertDoesNotExist()
        assertEquals(listOf(mes.symbol), watched.toList())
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
        onNodeWithTag("indicator-section-pine").performClick()
        fun add(script: String, count: Int) {
            onNodeWithTag("indicator-pine-add-source").performTextReplacement("//@version=6\n$script")
            onNodeWithTag("indicator-pine-add").performScrollTo().performClick()
            waitUntil(timeoutMillis = 15_000L) { stack.settings.value.indicators.size == count }
            waitForIdle()
        }
        add("indicator(\"Flow EMA\", overlay=true)\nplot(ta.ema(close, 3))", 1)
        add("indicator(\"Flow volume\", overlay=false)\nplot(volume)", 2)
        onNodeWithTag("close-indicator-picker").performClick()
        loaded("flow-overlays")
        loaded("flow-pane-0")
        capture("desktop-footprint-pine")
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        loaded("flow-bubble-plot")
        loaded("flow-overlays")
        onNodeWithTag("flow-pane-0").assertIsDisplayed()
        capture("desktop-bubbles-pine")
        val id = stack.settings.value.indicators.first().id
        onNodeWithTag("flow-visibility-$id").performClick()
        waitUntil(timeoutMillis = 15_000L) { onAllNodesWithTag("flow-overlays").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag("flow-visibility-$id").performClick()
        loaded("flow-overlays")
        onNodeWithTag("flow-remove-$id").performClick()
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

    @Test fun bubbleSettingsCustomizeEachLocationWithoutResubscribing() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val watched = CopyOnWriteArrayList<String?>()
        val broker = plugin(MutableStateFlow(snapshot())) { watched += it }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
            TradingTheme { OrderFlowPanel(broker, mes, Timeframe.M1, onClose = {}) }
        } }
        loaded("orderflow-footprint-bars")
        onNodeWithTag("flow-tab-BUBBLES").performScrollTo().performClick()
        loaded("flow-bubble-plot")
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
        onNodeWithTag("flow-settings").performClick()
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
}
