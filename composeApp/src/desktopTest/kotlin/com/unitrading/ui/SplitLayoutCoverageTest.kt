package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.input.key.Key
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.unitrading.app.ChartSyncSettings
import com.unitrading.broker.*
import com.unitrading.chart.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SplitLayoutCoverageTest {
    private val nq = Instrument("NQH7", "E-mini Nasdaq 100", "期货", 2, 25, 1_250_000)
    private val mnq = nq.copy(symbol = "MNQH7")
    private val t = 1_798_545_000_000L
    private fun candles(frame: Timeframe) = List(48) {
        Candle(t + (it - 47) * frame.millis, 2_817_550, 2_818_975, 2_816_550, 2_817_800, 9)
    }
    private val one = candles(Timeframe.M1)
    private val five = candles(Timeframe.M5)
    private val actions = ChartOrderActions({ error("no draft") }, {}, { _, _ -> }, false,
        { _, _ -> error("no order") }, { _, _ -> }, false, { _, _, _ -> error("no order") },
        { _, _, _ -> }, { _, _, _ -> })

    @Test fun altClickTemporarilyEnlargesOneCellWithoutSendingClicksOrRecreatingSiblings() =
        runDesktopComposeUiTest(width = 1560, height = 940) {
            var selected by mutableStateOf("main")
            val mounted = mutableMapOf<String, Int>()
            val ratios = mutableStateMapOf("three-left" to .38f, "three-left-inner" to .62f)
            var clicks = 0
            setContent {
                TradingTheme {
                    ChartSplitWorkspace(ChartSplitLayout.THREE_LEFT, selected, { id, modifier ->
                        DisposableEffect(id) {
                            mounted[id] = (mounted[id] ?: 0) + 1
                            onDispose { }
                        }
                        Box(modifier.clickable { clicks++ })
                    }, Modifier.fillMaxSize(), ratiosOverride = ratios, onAltSelect = { selected = it; true })
                }
            }
            fun bounds(id: String) = onNodeWithTag("split-cell-$id").fetchSemanticsNode().boundsInRoot
            val ids = listOf("main", "split1", "split2")
            val before = ids.map { bounds(it) }
            fun zoom() {
                onRoot().performKeyInput { keyDown(Key.AltLeft) }
                onNodeWithTag("split-cell-split2").performMouseInput { click(center) }
                onRoot().performKeyInput { keyUp(Key.AltLeft) }
                waitForIdle()
            }
            zoom()
            assertEquals("split2", selected)
            assertEquals(onNodeWithTag("split-workspace").fetchSemanticsNode().boundsInRoot, bounds("split2"))
            zoom()
            assertEquals(before, ids.map { bounds(it) })
            assertEquals(ids.associateWith { 1 }, mounted)
            assertEquals(0, clicks)
            onNodeWithTag("split-cell-main").performMouseInput { click(center) }
            assertEquals(1, clicks)
        }

    @Test fun draftProtectionMouseDragMovesThePriceCrosshairBeforeRelease() =
        runDesktopComposeUiTest(width = 1100, height = 720) {
            val draft = OrderRequest(nq.symbol, Side.BUY, OrderKind.LIMIT, 100L, 2_817_550L, 2_817_000L, 2_818_500L)
            val changes = mutableListOf<Pair<Boolean, Long>>()
            val edit = ChartOrderActions({ it to OrderPreview(it.entryPrice) }, { error("entry") },
                { stop, price -> changes.add(stop to price) }, false, { _, _ -> error("order") },
                { _, _ -> }, false, { _, _, _ -> error("order") }, { _, _, _ -> }, { _, _, _ -> })
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        TradingChart("test", nq, Quote(2_817_775, 2_817_800, t), one, Timeframe.M1, {},
                            emptyList(), emptyList(), null, null, draft, OrderPreview(draft.entryPrice), emptyList(), edit,
                            Modifier.fillMaxSize(), chrome = ChartChrome(sharedToolbar = true, ordering = true))
                    }
                }
            }
            val plot = onNodeWithTag("trading-chart")
            fun drag(stop: Boolean, price: Long) {
                val axis = plot.chartAxis(1f)
                val y = axis.y(price)
                val dx = 62f
                val dy = if (stop) -32f else 32f
                val count = changes.size
                plot.performMouseInput {
                    moveTo(Offset(width * .48f, y))
                    press()
                    moveBy(Offset(0f, dy / 2))
                    moveBy(Offset(dx, dy / 2))
                }
                val state = plot.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                val cross = state.substringAfter("cross:").substringBefore(';')
                val expected = axis.price(y + dy, nq.tickSize)
                assertEquals(expected.toString(), cross.substringAfter('@'), state)
                assertEquals(count, changes.size)
                plot.performMouseInput { release() }
                assertEquals(stop to expected, changes.last())
            }
            drag(true, checkNotNull(draft.stopLoss))
            drag(false, checkNotNull(draft.takeProfit))
        }

    @Test fun everyPresetFitsBothKindsOfChartAtEveryPosition() =
        runDesktopComposeUiTest(width = 2048, height = 1050) {
            val work = ChartSyncWorkspace()
            var layout by mutableStateOf(ChartSplitLayout.TWO_COLUMNS)
            var reverse by mutableStateOf(false)
            val data = FlowView(FlowQuery(Timeframe.M5), candles = five)
            val style = BubbleStyle(profile = false, delta = false)
            val quote = Quote(2_817_775, 2_817_800, t)
            fun flow(id: String) = ((id.removePrefix("split").toIntOrNull() ?: 0) % 2 == 1) xor reverse
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        ChartSplitWorkspace(layout, "main", { id, modifier ->
                            val link = ChartPaneSynchronization(work, id, ChartSyncSettings(crosshair = true))
                            Box(modifier) {
                                if (flow(id)) {
                                    CompositionLocalProvider(LocalFlowSync provides link, LocalFlowTicker provides "MNQH7") {
                                        BubbleChart(data, mnq, style, false, false, {}, {})
                                    }
                                } else {
                                    val m1 = id != "main"
                                    TradingChart("test", nq, quote, if (m1) one else five,
                                        if (m1) Timeframe.M1 else Timeframe.M5, {}, emptyList(), emptyList(),
                                        null, null, null, null, emptyList(), actions, Modifier.fillMaxSize(),
                                        chrome = ChartChrome(sharedToolbar = true, desktopAxisStyle = true,
                                            chartViewId = id, synchronization = link,
                                            priceAxis = PriceAxisSettings(bidAskLines = m1)))
                                }
                            }
                        }, Modifier.fillMaxSize())
                    }
                }
            }
            for (preset in ChartSplitLayout.entries.filter { it.count > 1 }) {
                for (flip in listOf(false, true)) {
                    runOnIdle { layout = preset; reverse = flip }
                    waitForIdle()
                    val source = (0 until preset.count).map(::splitChartId).first(::flow)
                    runOnIdle { work.point(LinkedChartCursor(source, "MNQH7", t - Timeframe.M5.millis, 2_817_700, priceDecimals = 2)) }
                    waitForIdle()
                    val bounds = (0 until preset.count).map { i ->
                        val id = splitChartId(i)
                        val label = "$preset/$id/flow=${flow(id)}"
                        val cell = hasTestTag("split-cell-$id")
                        val box = onNode(cell).fetchSemanticsNode().boundsInRoot
                        val tag = if (flow(id)) "flow-bubble-plot" else "trading-chart"
                        val chart = onNode(hasTestTag(tag) and hasAnyAncestor(cell), true).fetchSemanticsNode()
                        assertTrue(chart.boundsInRoot.left >= box.left && chart.boundsInRoot.right <= box.right, label)
                        val width = if (flow(id)) chart.config[FlowAxisWidth] else {
                            val fields = chart.config[SemanticsProperties.StateDescription]
                                .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
                            val slot = if (id == "main") 46 else 42
                            assertEquals("$slot@2817700", fields["cross"], label)
                            fields.getValue("priceColumn").toFloat()
                        }
                        assertTrue(width in 68f..84f && width < box.width / 2, "$label width=$width in $box")
                        box
                    }
                    bounds.forEachIndexed { i, b -> assertFalse(bounds.take(i).any { it.overlaps(b) }, "$preset/$i") }
                    runOnIdle { work.clearCursor(source) }
                }
            }
        }

    @Test fun cursorMatchesBothDirectionsWithTimeStepsAndExpiryChecks() {
        val scale = FlowScale().range(2_815_000.0, 2_820_000.0)
        for ((from, to) in listOf("NQH7" to "MNQH7", "MNQH7" to "NQH7", "@NQ" to "@MNQ", "MESZ6" to "ESZ6")) {
            for (offset in listOf(15L, 0L)) {
                val time = t - offset * Timeframe.M1.millis
                val price = if (offset == 15L) 2_817_700L else 2_818_100L
                val cursor = LinkedChartCursor("main", from, time, price, priceDecimals = 2)
                assertEquals(price, cursor.priceFor(to, 2))
                assertEquals(price * 10, cursor.priceFor(to, 3))
                assertEquals(47 - offset.toInt(), cursor.slotIn(one, Timeframe.M1.millis, null, to))
                val pointer = cursor.toFlowPointer(five, Timeframe.M5.millis, to, 0, FlowAxis(48), scale, false, 2)
                assertEquals("price", pointer?.origin)
                assertEquals((47.5f - offset / 5f) / 48f, pointer!!.x, .0001f)
            }
        }
        val cursor = LinkedChartCursor("main", "NQH7", t, 2_817_700)
        for (other in listOf("MNQM7", "NQM7", "ESH7", "MYMH7", "MNQ")) {
            assertNull(cursor.priceFor(other, 2))
            assertEquals("time", cursor.toFlowPointer(five, Timeframe.M5.millis, other, 0, FlowAxis(48), scale, false)?.origin)
        }
    }

    @Test fun mouseLinksNqFiveNqOneAndMicroFlowWithoutSelectingAnotherCell() =
        runDesktopComposeUiTest(width = 2048, height = 950) {
            val work = ChartSyncWorkspace()
            val data = FlowView(FlowQuery(Timeframe.M5), candles = five)
            val settings = ChartSyncSettings(crosshair = true)
            val quote = Quote(2_817_775, 2_817_800, t)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        ChartSplitWorkspace(ChartSplitLayout.THREE_COLUMNS, "split1", { id, modifier ->
                            val link = ChartPaneSynchronization(work, id, settings)
                            Box(modifier) {
                                if (id == "split2") {
                                    CompositionLocalProvider(LocalFlowSync provides link, LocalFlowTicker provides "MNQH7") {
                                        BubbleChart(data, mnq, BubbleStyle(profile = false, delta = false), false, false, {}, {})
                                    }
                                } else {
                                    val m1 = id == "split1"
                                    TradingChart("test", nq, quote, if (m1) one else five,
                                        if (m1) Timeframe.M1 else Timeframe.M5, {}, emptyList(), emptyList(),
                                        null, null, null, null, emptyList(), actions, Modifier.fillMaxSize(),
                                        chrome = ChartChrome(sharedToolbar = true, desktopAxisStyle = true,
                                            chartViewId = id, synchronization = link,
                                            priceAxis = PriceAxisSettings(bidAskLines = m1)))
                                }
                            }
                        }, Modifier.fillMaxSize())
                    }
                }
            }
            fun plot(id: String) = onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("split-cell-$id")))
            fun state(id: String) = plot(id).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
            val right = onNodeWithTag("flow-bubble-plot", true)
            val initial = right.captureToImage().toAwtImage()
            val fields = state("split1")
            val x = 12f + fields.getValue("barStep").toFloat() * (32.5f - fields.getValue("windowStart").toFloat())
            plot("split1").performMouseInput { moveTo(Offset(x, height * .60f)) }
            waitForIdle()
            val fromPrice = runOnIdle { assertNotNull(work.cursor) }
            assertEquals("split1", fromPrice.chart)
            assertEquals(t - 15 * Timeframe.M1.millis, fromPrice.time)
            assertNotNull(fromPrice.price)
            assertEquals("44@${fromPrice.price}", state("main")["cross"])
            val linked = right.captureToImage().toAwtImage()
            // Require the horizontal cursor to actually paint its price badge in the receiver's gutter.
            val changed = (initial.width - 63 until initial.width - 4).sumOf { column ->
                (0 until initial.height).count { y -> initial.getRGB(column, y) != linked.getRGB(column, y) }
            }
            assertTrue(changed > 180, "missing flow price badge, pixels=$changed")
            fun capture(name: String) {
                val folder = java.io.File("../artifacts/multichart").apply { mkdirs() }
                javax.imageio.ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", java.io.File(folder, name))
            }
            capture("ordinary-to-flow.png")
            val last = (right.fetchSemanticsNode().size.width - 68f)
            right.performMouseInput { moveTo(Offset(last * .94f, height * .36f)) }
            waitForIdle()
            val fromFlow = runOnIdle { assertNotNull(work.cursor) }
            assertEquals("split2", fromFlow.chart)
            assertNotNull(fromFlow.price)
            val price = (fromFlow.price!!.toDouble() / nq.tickSize).let { kotlin.math.round(it).toLong() * nq.tickSize }
            val m5 = assertNotNull(linkedCandleIndex(five, fromFlow.time, Timeframe.M5.millis, false))
            val m1 = assertNotNull(linkedCandleIndex(one, fromFlow.time, Timeframe.M1.millis, false))
            assertEquals("$m5@$price", state("main")["cross"])
            assertEquals("$m1@$price", state("split1")["cross"])
            capture("flow-to-ordinary.png")
        }

    @Test fun axisFitsFiveDigitPricesAtWindowsDisplayScales() = runDesktopComposeUiTest {
        var checked = 0
        setContent {
            for (factor in listOf(1f, 1.25f, 1.5f, 2f)) {
                val density = Density(factor)
                CompositionLocalProvider(LocalDensity provides density) {
                    val meter = rememberTextMeasurer()
                    val font = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum")
                    val last = density.priceAxisPixels(meter, font, listOf("28177.00"))
                    val book = density.priceAxisPixels(meter, font, listOf("Bid 28176.75", "Ask 28177.00"))
                    SideEffect {
                        assertTrue(last / factor in 68f..76f && book / factor in 68f..84f)
                        assertTrue(kotlin.math.abs(book - last) <= 10f * factor)
                        assertTrue(last >= meter.measure("28177.00", font).size.width + 13f * factor)
                        checked++
                    }
                }
            }
        }
        runOnIdle { assertTrue(checked >= 4) }
    }
}
