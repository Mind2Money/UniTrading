package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import com.unitrading.chart.*
import java.io.File
import javax.imageio.ImageIO
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OrderFlowBubbleHoverTest {
    private val spec = Instrument("MESZ6", "Micro E-mini S&P 500", "期货", 2, 25, 1_250_000)
    private val start = 1_798_589_040_000L
    private val contract = TradeContract(MarketSession(MarketProvider.RITHMIC), spec,
        CmeElectronicSession(start, start + 3_600_000))
    private fun sample(size: Long = 12L): TradeBubble {
        val parts = listOf(549950L to 8L, 549950L to 6L, 550000L to 9L, 550050L to 7L, 550050L to size)
            .mapIndexed { i, (price, qty) -> TapePrint(i + 1L, MarketTrade(start + 600000 + i, price, qty, Side.BUY)) }
        return TradeBubble(contract, BubbleWindow.MS_5, parts.first().trade.timeMs, 550000, Side.BUY,
            parts.sumOf { it.trade.size }, parts.maxOf { it.trade.size }, parts)
    }

    @Test fun rangesUseExecutedPricesEvenForAMidpointOrCoarserFootprint() {
        val item = sample()
        assertEquals(BubbleRange(BubbleExtreme(550050, 12, 19), BubbleExtreme(549950, 6, 14), 4), item.tradeRange())
        val single = item.copy(parts = item.parts.take(1)).tradeRange()
        assertEquals(0L, single.ticks)
        assertEquals(single.high, single.low)
        assertEquals(BubbleExtreme(549950, 6, 14), item.copy(parts = item.parts.take(2)).tradeRange().low)
        assertEquals(item.tradeRange(), item.copy(price = 549950).tradeRange())
    }

    @Test fun paintedShapesOverlapAndExit() {
        val inspector = BubbleInspector()
        val dot = BubbleDot(sample(), Offset(100f,100f), BubbleZone.UPPER).apply { radius = 10f }
        inspector.dots.add(dot)
        for (shape in BubbleShape.entries) {
            dot.shape = shape
            inspector.move(Offset(100f,100f))
            assertEquals(dot.bubble, inspector.hit?.item)
            inspector.move(Offset(108f,92f))
            assertEquals(shape == BubbleShape.SQUARE || shape == BubbleShape.DOWN, inspector.hit != null)
            inspector.move(Offset(108f,108f))
            assertEquals(shape == BubbleShape.SQUARE || shape == BubbleShape.UP, inspector.hit != null)
        }
        inspector.move(dot.center)
        inspector.dots.clear()
        inspector.refresh()
        assertNull(inspector.hit)
    }

    @Test fun hoverFollowsAChangingTradeAndClickStillPinsDetails() = runDesktopComposeUiTest(width = 990, height = 580) {
        var item by mutableStateOf(sample())
        val candles = List(21) { Candle(start + it * 60000L, 549975, 550125, 549875, 550025) }
        setContent {
            val frame = OrderFlowFrame(contract, TapeStatus.LIVE, OrderFlowAnalysis(), listOf(item), false, false)
            val data = FlowView(FlowQuery(Timeframe.M1, ticks = 4, bubble = BubbleSettings(30, BubbleWindow.MS_5)),
                frame = frame, candles = candles, large = listOf(item))
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme {
                    Box(Modifier.requiredSize(990.dp, 580.dp)) {
                        BubbleChart(data, spec, BubbleStyle(profile = false, delta = false), false, false, {}, {})
                    }
                }
            }
        }
        val plot = onNodeWithTag("flow-bubble-plot", true)
        val card = onNodeWithTag("flow-bubble-hover", true)
        card.assertDoesNotExist()
        plot.performMouseInput { moveTo(Offset((width - 68f) / 2, (height - 24f) / 2)) }
        waitForIdle()
        card.assertIsDisplayed()
        onNodeWithText("幅度  4 ticks", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("19 张", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("14 张", useUnmergedTree = true).assertIsDisplayed()
        val file = File("../artifacts/orderflow/bubble-hover.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        runOnIdle { item = sample(17) }
        waitForIdle()
        onNodeWithText("24 张", useUnmergedTree = true).assertIsDisplayed()
        plot.performMouseInput { moveTo(Offset(10f, 200f)) }
        card.assertDoesNotExist()
        plot.performMouseInput { click(Offset((width - 68f) / 2, (height - 24f) / 2)) }
        onNodeWithTag("flow-bubble-detail", true).assertIsDisplayed()
        card.assertDoesNotExist()
    }

    @Test fun densePriceTagsReserveTheLiveSymbolAndCountdownAndIgnoreOffScreenOrders() {
        val scale = PriceScale(549000.0, 551000.0, 0f, 420f)
        fun order(price: Long, tone: LineTone) = OrderLine(price, emptyList(), tone, preview = true)
        val prices = flowAxisTags(listOf(order(550025, LineTone.BUY), order(550050, LineTone.TARGET),
            order(549975, LineTone.STOP), order(550000, LineTone.BUY), order(552000, LineTone.TARGET)),
            scale, 420f, 20f, 2f, guide = ChartPriceDisplay(550000), countdown = true)
        assertEquals(listOf(550050L, 550025L, 550000L, 549975L), prices.map { it.price })
        assertNull(prices[2].tone)
        assertTrue(prices[2].center - prices[1].center >= 42f)
        assertTrue(prices[3].center - prices[2].center >= 42f)
    }

    @Test fun bidAndAskOneTickApartKeepDistinctBadgesAndDoNotMoveOrderPrices() {
        val scale = PriceScale(549000.0, 551000.0, 0f, 420f)
        val order = OrderLine(549975, emptyList(), LineTone.STOP, preview = true)
        fun tags(ask: Long) = flowAxisTags(listOf(order), scale, 420f, 20f, 2f, ChartPriceDisplay(550000, ask))
        val separated = tags(550025)
        assertEquals(listOf(550025L, 550000L, 549975L), separated.map { it.price })
        assertEquals(listOf(null, null, LineTone.STOP), separated.map { it.tone })
        assertTrue(separated.zipWithNext().all { (a, b) -> b.center - a.center >= 22f })
        assertEquals(listOf(550000L, 549975L), tags(550000).map { it.price })
        assertEquals(listOf(550000L, 549975L), tags(552000).map { it.price })
    }

    @Test fun badPreferenceValuesDoNotBreakOpeningTheTab() {
        val data = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"window":"removed","seconds":0,"ticks":0,"minimum":0,"adjacentMs":10000,"bubble":{"transparency":-2,"width":1000},"UPPER":{"scale":0}}"""
        ) as kotlinx.serialization.json.JsonObject
        val s = FlowControls().apply { tab = FlowTool.BUBBLES; restoreSettings(data) }
        assertEquals(30L, s.minimum)
        assertEquals(5L, s.adjacentMs)
        assertEquals(50, s.bubble.transparency)
        assertEquals(15, s.bubble.profileWidth)
        assertEquals(1f, s.zones.upper.scale)
        assertEquals(Timeframe.M1, s.query(Timeframe.M1).period)
    }

    @Test fun preferencesArePerTabAndDoNotSaveMarketOrTradingState() {
        val files = MemorySnapshotStore()
        val a = TradingRuntime(files)
        val s = FlowControls().apply {
            tab = FlowTool.BUBBLES
            period = Timeframe.M5
            window = BubbleWindow.MS_5
            adjacentMs = 37
            minimum = 50
            bubble = bubble.copy(transparency = 42, profileWidth = 21, profileTransparency = 81,
                cvdCandles = true, deltaFraction = .37f, hideOverlaps = true)
            zones = zones.copy(body = ZoneRule(BubbleShape.DIAMOND, minimum = 55, buy = Color.Red,
                sell = Color.Green, scale = 1.25f, labels = false, labelMinimum = 3))
            studies.toggle("CVD")
            studiesFor(FlowTool.DELTA).visible(FlowPane.DELTA, false)
            footprint = footprint.copy(heat = .8f, comparison = ImbalanceSettings(ImbalanceMode.HORIZONTAL, 450, 20, 5, true))
            frozen = sample().parts
        }
        assertTrue(FlowViewStore(a.orderFlowStore(), FLOW_TAB).save(s.viewSettings()))
        val second = FlowViewStore(a.orderFlowStore(), "$FLOW_TAB-2")
        val auto = FlowControls().apply { adjacentMs = null }
        assertTrue(second.save(auto.viewSettings()))
        val b = TradingRuntime(files)
        val first = FlowControls()
        FlowViewStore(b.orderFlowStore(), FLOW_TAB).restore(first)
        assertEquals(s.viewSettings(), first.viewSettings())
        assertEquals(s.query(Timeframe.M1), first.query(Timeframe.M1))
        assertNull(first.frozen)
        val other = FlowControls()
        FlowViewStore(b.orderFlowStore(), "$FLOW_TAB-2").restore(other)
        assertNull(other.adjacentMs)
        assertEquals(50, other.bubble.transparency)
        assertTrue(files.keys().none { files.read(it)?.contains("MESZ6") == true })
    }

    @Test fun localTemplatesShareStyleAndVolumeButPreserveTabIdentityAndStudies() {
        val files = MemorySnapshotStore()
        fun shelf(id: String) = FlowViewStore(TradingRuntime(files).orderFlowStore(), id).templates
        val saved = FlowControls().apply {
            tab = FlowTool.BUBBLES
            period = Timeframe.M5
            minimum = 37
            adjacentMs = null
            bubble = bubble.copy(transparency = 67, profileWidth = 31, cvdCandles = true)
            zones = zones.copy(upper = ZoneRule(BubbleShape.DIAMOND, minimum = 91, labelMinimum = 17))
            footprint = footprint.copy(comparison = footprint.comparison.copy(minVolume = 43))
            studies.toggle("CVD")
            studies.toggle("pine-user-1")
            frozen = sample().parts
        }
        shelf("a").update("ES 37", null, saved)
        val shelf = shelf("b")
        val template = shelf.read().getValue("ES 37")
        assertTrue("seconds" !in template && "tab" !in template && "pine-user-1" !in template.toString())
        val other = FlowControls().apply {
            period = Timeframe.M1
            studiesFor(FlowTool.BUBBLES).toggle("pine-user-2")
            studies.solo = FlowPane.PRICE
        }
        shelf.applyTo(other, template)
        assertEquals(Timeframe.M1, other.period)
        assertEquals(FlowTool.FOOTPRINT, other.tab)
        assertEquals(37L, other.minimum)
        assertEquals(43L, other.footprint.comparison.minVolume)
        assertNull(other.adjacentMs)
        assertNull(other.studies.solo)
        assertEquals(saved.bubble, other.bubble)
        assertEquals(saved.zones, other.zones)
        assertEquals(setOf("CVD", "pine-user-2"), other.studiesFor(FlowTool.BUBBLES).collapsed.keys.toSet())
        other.minimum = 112L
        val updated = shelf.update("ES 37", template, other).getValue("ES 37")
        assertTrue(runCatching { shelf.update("ES 37", template, null) }.isFailure)
        shelf.update("ES 37", updated, null)
        assertTrue(shelf.read().isEmpty())
    }

    @Test fun disposalFlushesTheLastEditBeforeDebounce() = runDesktopComposeUiTest {
        val files = MemorySnapshotStore()
        val a = TradingRuntime(files)
        val tab = OrderFlowWorkspace("main", spec, Timeframe.M1, a.indicatorsForChart("orderflow-main"),
            preferences = FlowViewStore(a.orderFlowStore(), FLOW_TAB))
        var open by mutableStateOf(true)
        setContent { if (open) SaveFlowSettings(tab) { error("Save failed") } }
        runOnIdle {
            tab.controls.adjacentMs = 83L
            tab.controls.bubble = tab.controls.bubble.copy(transparency = 27)
            open = false
        }
        waitForIdle()
        val next = FlowControls()
        FlowViewStore(TradingRuntime(files).orderFlowStore(), FLOW_TAB).restore(next)
        assertEquals(83L, next.adjacentMs)
        assertEquals(27, next.bubble.transparency)
    }
}
