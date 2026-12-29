package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.ChartSyncSettings
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.*
import com.unitrading.chart.*
import java.awt.image.BufferedImage
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class OrderFlowBlankCrosshairTest {
    @Test fun hoveringBeyondTheLastFiveMinuteBarKeepsUpdatingTheOneMinuteFlowCursor() =
        runDesktopComposeUiTest(width = 2048, height = 1000) {
            val mnq = Instrument("@MNQ", "Micro E-mini NASDAQ-100", "连续合约", 2, 25, 1_250_000,
                isContinuous = true, tradeSymbol = "MNQH7")
            val nq = mnq.copy(symbol = "@NQ", name = "E-mini NASDAQ-100", tradeSymbol = "NQH7")
            val end = 1_798_554_300_000L // Shanghai, 2026-12-29 22:25. The flow tape ends at 22:27.
            fun series(last: Long, period: Timeframe, count: Int) = List(count) { i ->
                Candle(last + (i + 1 - count) * period.millis, 2_813_400L, 2_824_450L, 2_806_425L, 2_811_775L, 100L + i)
            }
            val five = series(end, Timeframe.M5, 180)
            val one = series(end + 2 * Timeframe.M1.millis, Timeframe.M1, 540)
            val data = FlowView(FlowQuery(Timeframe.M1), candles = one)
            val work = ChartSyncWorkspace()
            val settings = ChartSyncSettings(crosshair = true)
            val views = ChartViewMemory(MemorySnapshotStore()).apply {
                keep(chartViewKey(mnq.symbol, Timeframe.M5), SavedChartView(168.0, -52.0))
            }
            val nav = FlowNavigation().apply { bubble.adopt(one, ChartViewport(630.0, -120.0)) }
            val broker = OfflineOrderBroker()
            val actions = ChartOrderActions({ error("no draft") }, {}, { _, _ -> }, false,
                { _, _ -> error("no order") }, { _, _ -> }, false, { _, _, _ -> error("no order") },
                { _, _, _ -> }, { _, _, _ -> })
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme {
                        ChartSplitWorkspace(ChartSplitLayout.TWO_COLUMNS, "split1", { id, modifier ->
                            val link = ChartPaneSynchronization(work, id, settings)
                            Box(modifier) {
                                if (id == "main") {
                                    TradingChart("test", mnq, Quote(2_811_700, 2_811_775, end), five,
                                        Timeframe.M5, {}, emptyList(), emptyList(), null, null,
                                        null, null, emptyList(), actions, Modifier.fillMaxSize(),
                                        chrome = ChartChrome(sharedToolbar = true, desktopAxisStyle = true,
                                            chartViewId = id, views = views, synchronization = link))
                                } else {
                                    CompositionLocalProvider(LocalFlowSync provides link, LocalFlowTicker provides "NQH7",
                                        LocalFlowNavigation provides nav) {
                                        BubbleChart(data, nq, BubbleStyle(profile = false, delta = false), false, false, {}, {},
                                            legend = { index, width ->
                                                FlowPriceLegend(broker, nq, nq, data, index, null, emptyList(), null, width, false)
                                            })
                                    }
                                }
                            }
                        }, Modifier.fillMaxSize())
                    }
                }
            }
            val left = onNodeWithTag("trading-chart", true)
            val right = onNodeWithTag("flow-bubble-plot", true)
            val axis = onNodeWithTag("flow-study-time-axis", true)
            val legend = onNode(hasTestTag("legend-bar-time") and hasAnyAncestor(hasTestTag("split-cell-split1")), true)
            val initial = right.captureToImage().toAwtImage()
            val axisInitial = axis.captureToImage().toAwtImage()
            val plotEnd = initial.width - right.fetchSemanticsNode().config[FlowAxisWidth].toInt()
            val fields = left.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
            val step = fields.getValue("barStep").toFloat()
            val start = fields.getValue("windowStart").toFloat()
            fun different(a: BufferedImage, b: BufferedImage, columns: IntRange, rows: IntRange) =
                columns.sumOf { x -> rows.count { y -> a.getRGB(x, y) != b.getRGB(x, y) } }
            val gutter = (plotEnd + 2) until (initial.width - 2)
            val rows = 0 until initial.height
            fun hover(delta: Int, y: Float): BufferedImage {
                val x = 12f + (five.lastIndex + delta + .5f - start) * step
                left.performMouseInput { moveTo(Offset(x, height * y)) }
                waitForIdle()
                val cursor = runOnIdle { assertNotNull(work.cursor) }
                val expected = end + Timeframe.M5.millis * delta
                assertEquals("main", cursor.chart)
                assertEquals(expected, cursor.time)
                assertNotNull(cursor.price)
                val image = right.captureToImage().toAwtImage()
                assertTrue(different(initial, image, gutter, rows) > 150, "Missing linked price at +$delta slots")
                val time = axis.captureToImage().toAwtImage()
                assertTrue(different(axisInitial, time, 0 until plotEnd, 0 until time.height) > 150,
                    "Missing time badge at +$delta slots")
                assertEquals(expected, axis.fetchSemanticsNode().config.getOrNull(FlowCursorTime))
                // Hover timestamps in the margin must not be presented as timestamps of actual trades.
                val barTime = if (delta <= 0) expected else one.last().timeMs
                legend.assertTextEquals(chartBarDateTime(barTime, Timeframe.M1))
                return image
            }
            hover(-1, .42f) // 22:20 is backed by a candle.
            val inside = hover(8, .47f) // 23:05 is in the visible empty margin.
            val outside = hover(32, .38f) // 01:05 the next day is past the receiving chart's right edge.
            val next = hover(33, .53f)
            assertTrue(different(inside, outside, gutter, rows) > 150)
            assertTrue(different(outside, next, gutter, rows) > 150, "Price badge stopped moving beyond the edge")
            // Require a real vertical line, not just two independent axis tags.
            val lower = (initial.height / 2) until (initial.height - 36)
            assertTrue(different(initial, outside, (plotEnd - 42) until plotEnd, lower) > 55)
            assertTrue(different(initial, inside, (plotEnd * .77f).toInt() until (plotEnd * .92f).toInt(), lower) > 55)
            hover(-2, .44f)
            left.performMouseInput { exit() }
            waitForIdle()
            assertNull(work.cursor)
            assertNull(axis.fetchSemanticsNode().config.getOrNull(FlowCursorTime))
            assertEquals(0, different(initial, right.captureToImage().toAwtImage(), gutter, rows))
            // Reverse direction. Even when several 1m positions land in one 5m slot the
            // exact minute must advance, and the ordinary chart must not scroll to follow it.
            fun reverse(fraction: Float, y: Float): Long {
                right.performMouseInput { moveTo(Offset(plotEnd * fraction, height * y)) }
                waitForIdle()
                val linked = runOnIdle { assertNotNull(work.cursor) }
                assertEquals("split1", linked.chart)
                assertTrue(linked.time > one.last().timeMs)
                assertEquals(linked.time, axis.fetchSemanticsNode().config.getOrNull(FlowCursorTime))
                val ordinary = left.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                    .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
                assertEquals(fields["offset"], ordinary["offset"])
                val slot = assertNotNull(linked.slotIn(five, Timeframe.M5.millis, null, "MNQH7"))
                val first = kotlin.math.floor(start).toInt().coerceAtLeast(0)
                val price = (assertNotNull(linked.price).toDouble() / mnq.tickSize).let {
                    kotlin.math.round(it).toLong() * mnq.tickSize
                }
                assertEquals("${slot - first}@$price", ordinary["cross"])
                return linked.time
            }
            val near = reverse(.89f, .48f)
            assertTrue(reverse(.95f, .44f) > near)
            runOnIdle { nav.bubble.adopt(one, ChartViewport(630.0, -360.0)) }
            waitForIdle()
            val far = reverse(.96f, .42f)
            assertTrue(far > end + 52 * Timeframe.M5.millis)
            right.performMouseInput { exit() }
            waitForIdle()
            assertNull(work.cursor)
            assertTrue(broker.placed.isEmpty())
        }
}
