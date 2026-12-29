package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.chart.drawing.WorkspaceFavoriteDrawingsBar
import kotlinx.coroutines.runBlocking
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.unitrading.app.AccountOrderLimits
import com.unitrading.app.ChartSyncSettings
import com.unitrading.broker.*
import com.unitrading.chart.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class OrderFlowWorkspaceLinkTest {
    private val start = 1_798_590_000_000L
    private val step = Timeframe.M5.millis
    private val bars = List(30) { i -> Candle(start + i * step, 9900, 10100, 9800, 10000, 7) }

    @Test fun sharedWorkspaceHonorsDateTimeCursorAndDoesNotEchoAReceivedView() =
        runDesktopComposeUiTest(width = 900, height = 520) {
            val work = ChartSyncWorkspace()
            val link = ChartPaneSynchronization(work, "split1", ChartSyncSettings(time = true, dateRange = true))
            val time = FlowTime(true)
            val cursor = FlowCursor()
            val data = FlowView(FlowQuery(Timeframe.M5), candles = bars)
            cursor.priceRange = FlowScale().range(9000.0, 11000.0)
            var visible: FlowWindow? = null
            var config by mutableStateOf(link)
            setContent {
                CompositionLocalProvider(LocalFlowSync provides config, LocalFlowTicker provides "NQH7") {
                    TradingTheme {
                        Box(Modifier.requiredSize(860.dp, 500.dp)) {
                            val next = linkedFlowWindow(data, time, cursor, time.window(bars.map { it.timeMs }, 15))
                            SideEffect { visible = next }
                        }
                    }
                }
            }
            val window = ChartTimeWindow(start + step * 4, start + step * 12, false)
            runOnIdle {
                work.move("main", window)
                work.point(LinkedChartCursor("main", "NQH7", start + 6 * step + 60_000, 10000))
            }
            runOnIdle {
                assertEquals(4, visible?.start)
                assertEquals(8, visible?.count)
                assertEquals("main", work.view?.chart)
                assertEquals(FlowPointer("price", 2.5f / 8, .5f), cursor.point)
                work.point(LinkedChartCursor("main", "ESH7", start + 6 * step, 10000))
            }
            runOnIdle {
                assertEquals("time", cursor.point?.origin)
                cursor.point = FlowPointer("price", .5f, .5f)
                assertEquals(LinkedChartCursor("split1", "NQH7", start + 8 * step, 10000), work.cursor)
                cursor.clear("price")
                assertNull(work.cursor)
                visible!!.pan(.25f)
            }
            waitUntil(timeoutMillis = 5000) { work.view?.chart == "split1" }
            runOnIdle {
                assertEquals(start + 2 * step, work.view!!.time.start)
                work.move("main", ChartTimeWindow(start - 4 * step, start - step, false))
            }
            onNodeWithTag("flow-outside-session").assertExists()
            runOnIdle {
                assertEquals("main", work.view?.chart)
                work.move("main", window)
                config = ChartPaneSynchronization(work, "split1", ChartSyncSettings(time = true, crosshair = false))
            }
            runOnIdle {
                assertEquals(12, visible?.end)
                assertNull(cursor.publish)
                config = ChartPaneSynchronization(work, "split1", ChartSyncSettings(crosshair = false))
            }
            runOnIdle {
                assertEquals(2, visible?.start)
                assertEquals(8, visible?.count)
            }
        }

    @Test fun orderFlowPublishesBothMarginsAndRefreshesOnlyWhileItOwnsThePointer() =
        runDesktopComposeUiTest(width = 960, height = 520) {
            val work = ChartSyncWorkspace()
            val link = ChartPaneSynchronization(work, "flow", ChartSyncSettings(crosshair = true))
            val nav = FlowTime(true).apply { adopt(bars, ChartViewport(40.0, -6.0)) }
            val cursor = FlowCursor()
            val data = FlowView(FlowQuery(Timeframe.M5), candles = bars)
            cursor.priceRange = FlowScale().range(9000.0, 11000.0)
            val times = bars.map { it.timeMs }
            setContent {
                CompositionLocalProvider(LocalFlowSync provides link, LocalFlowTicker provides "NQH7") {
                    TradingTheme {
                        linkedFlowWindow(data, nav, cursor, nav.window(times, 40, maximum = 120))
                    }
                }
            }
            fun check(index: Int, price: Long?) {
                val linked = assertNotNull(work.cursor)
                assertEquals("flow", linked.chart)
                assertEquals(start + step * index, linked.time)
                assertEquals(price, linked.price)
                assertEquals(index, linked.slotIn(bars, step, null, "MNQH7"))
                assertNull(work.view)
            }
            runOnIdle {
                cursor.point = FlowPointer("price", .5f / 40, .5f)
                check(-4, 10000L)
                cursor.point = FlowPointer("cvd", 38.5f / 40, .4f)
                check(34, null)
                cursor.point = FlowPointer("price", 39.5f / 40, .5f)
                check(35, 10000L)
                cursor.priceRange = FlowScale().range(9200.0, 11000.0)
            }
            runOnIdle {
                check(35, 10100L)
                nav.adopt(bars, ChartViewport(40.0, -8.0))
            }
            runOnIdle {
                check(37, 10100L)
                work.point(LinkedChartCursor("another", "MNQH7", start - 15 * step, 10000L))
            }
            runOnIdle {
                val received = assertNotNull(cursor.point)
                assertEquals(0f, received.x)
                assertEquals(start - 15 * step, received.projectedTime)
                assertNull(received.barIndex(FlowAxis(30)))
                cursor.clear("price")
                assertEquals("another", work.cursor?.chart)
                work.clearCursor()
            }
            runOnIdle { assertNull(cursor.point) }
        }

    @Test fun projectedTimesLeaveSessionGapsEmptyAndDontPointAtAnEdgeCandle() {
        val axis = FlowAxis(bars.size)
        fun follow(time: Long, candles: List<Candle> = bars) =
            LinkedChartCursor("other", "ESH7", time, 10000L)
                .toFlowPointer(candles, step, "NQH7", 0, axis, null, false)
        val future = assertNotNull(follow(start + 70 * step))
        assertEquals("time", future.origin)
        assertEquals(1f, future.x)
        assertNull(future.barIndex(axis))
        assertEquals(start + 70 * step, future.timeOn(axis, step) { error("no candle in empty space") })
        assertNull(follow(start + 10 * step, bars.filterIndexed { i, _ -> i != 10 }))
        val normal = assertNotNull(follow(start + step))
        assertEquals(1, normal.barIndex(axis))
        assertNull(normal.projectedTime)
    }

    @Test fun stableBoundsFollowBreakoutsWithoutPullingTheOppositeEdge() {
        var bounds = FlowBounds(100.0, 200.0)
        var changes = 0
        for (price in 111 downTo 40) {
            val data = FlowBounds(price.toDouble(), 180.0)
            val next = bounds.extend(data, 1.0, 7.0)
            if (next != bounds) changes++
            assertTrue(next.contains(data))
            assertEquals(200.0, next.high)
            assertTrue(next.low <= bounds.low)
            bounds = next
        }
        assertTrue(changes in 1..12)
        val rebound = bounds.extend(FlowBounds(85.0, 180.0), 1.0, 7.0)
        assertEquals(bounds, rebound)
        val jump = bounds.extend(FlowBounds(-300.0, 180.0), 1.0, 7.0)
        assertTrue(jump.low < -300.0)
        val stride = FlowTickInterval()
        assertEquals(10.0, stride.choose(9.9, 10.0))
        assertEquals(10.0, stride.choose(10.1, 20.0))
        assertEquals(20.0, stride.choose(12.0, 20.0))
    }

    @Test fun blockedSymbolRemovesEditorButLeavesCloseAndReduceActions() =
        runDesktopComposeUiTest(width = 520, height = 720) {
            val rule = AccountOrderLimits(blockedSymbols = setOf("NQ"))
            assertNull(rule.blockedCode("MNQH7", "@MNQ"))
            assertEquals("NQ", rule.blockedCode("NQH7", "@NQ"))
            assertNull(AccountOrderLimits(blockedSymbols = setOf("NQM7")).blockedCode("NQH7", "@NQ"))
            var code by mutableStateOf<String?>("NQ")
            var canReduce by mutableStateOf(false)
            var closed = false
            setContent {
                TradingTheme {
                    RestrictedOrderPanel(code, Instrument("NQH7", "NQ", "CME", 2, 25, 1000), null,
                        OrderDraft(), "Test", Modifier.requiredSize(420.dp, 620.dp), { closed = true }, "dismiss", canReduce) {
                        Box(Modifier.requiredSize(40.dp).testTag("editor"))
                    }
                }
            }
            onNodeWithTag("order-restricted-fields").assertIsNotEnabled()
            onNodeWithTag("order-restricted-reason").assertTextContains("NQ", substring = true)
            onNodeWithTag("editor").assertDoesNotExist()
            onNodeWithTag("dismiss").performClick()
            runOnIdle { assertTrue(closed); canReduce = true }
            onNodeWithTag("order-reduce-only").performClick()
            onNodeWithTag("editor").assertExists()
            runOnIdle { canReduce = false }
            onNodeWithTag("editor").assertDoesNotExist()
            runOnIdle { code = null }
            onNodeWithTag("editor").assertExists()
        }

    @Test fun overlayAvoidsBothOrderFlowStatsAndTicket() {
        val stats = Rect(500f, 6f, 900f, 46f)
        val order = Rect(640f, 46f, 900f, 260f)
        val preferred = Offset(560f, 16f)
        val visible = clearTicket(preferred, 280f, 36f, 620f, 600f, listOf(stats, order), 8f)
        assertFalse(Rect(visible, androidx.compose.ui.geometry.Size(280f, 36f)).overlaps(stats))
        assertFalse(Rect(visible, androidx.compose.ui.geometry.Size(280f, 36f)).overlaps(order))
        assertEquals(preferred, clearTicket(preferred, 280f, 36f, 620f, 600f, emptyList(), 8f))
    }
    @Test fun changingTheSavedRuleImmediatelyGreysTheTicketAndLegendWithoutTrading() =
        runDesktopComposeUiTest(width = 1600, height = 1000) {
            val broker = OfflineOrderBroker()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            fun limit(vararg codes: String) = runBlocking {
                assertNull(runtime.accountRisk.configureOrders(broker, "100", AccountOrderLimits(blockedSymbols = codes.toSet())))
            }
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
            } }
            if (onAllNodesWithTag("desktop-order").fetchSemanticsNodes().isEmpty())
                onNodeWithTag("rail-order").performClick()
            onNodeWithTag("desktop-order").assertExists()
            limit("OTHR")
            onNodeWithTag("desktop-order").assertExists()
            limit("TEST")
            onNodeWithTag("order-restricted-fields").assertIsNotEnabled()
            onNodeWithTag("desktop-order").assertExists()
            onNodeWithTag("review-order").assertDoesNotExist()
            onNodeWithTag("legend-sell").assertIsNotEnabled()
            onNodeWithTag("legend-buy").assertIsNotEnabled()
            limit()
            onNodeWithTag("order-restricted-fields").assertDoesNotExist()
            onNodeWithTag("review-order").assertExists()
            onNodeWithTag("legend-buy").assertIsEnabled()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun draggingFavoritesClearsTheStatsBarAndKeepsTheSavedPosition() =
        runDesktopComposeUiTest(width = 840, height = 520) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
            val drawings = runtime.drawings
            val tool = DrawingTool.FIB_RETRACEMENT
            if (!drawings.isFavorite(tool)) drawings.toggleFavorite(tool)
            drawings.favoritesBarVisible = true
            drawings.setFavoriteWorkspacePosition(460f, 20f)
            val obstacles = mutableStateMapOf<Any, TicketBounds>()
            var stats by mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalTicketObstacles provides obstacles) {
                    TradingTheme {
                        Box(Modifier.requiredSize(840.dp, 520.dp)) {
                            if (stats) Box(Modifier.offset(440.dp, 10.dp).size(350.dp, 42.dp)
                                .reportTicketBounds().testTag("stats"))
                            WorkspaceFavoriteDrawingsBar(drawings)
                        }
                    }
                }
            }
            fun bounds(tag: String) = onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
            assertFalse(bounds("stats").overlaps(bounds("drawing-favorites")))
            assertEquals(20f, drawings.favoriteWorkspacePosition?.y)
            runOnIdle { stats = false }
            assertEquals(20f, bounds("drawing-favorites").top)
            runOnIdle { stats = true }
            onNodeWithTag("drawing-favorites-drag", true).performTouchInput {
                swipe(center, center + Offset(-60f, 170f), 320)
            }
            assertTrue(bounds("drawing-favorites").top > 160f)
            assertTrue(checkNotNull(drawings.favoriteWorkspacePosition).y > 160f)
            onNodeWithTag("favorite-FIB_RETRACEMENT", true).performClick()
            runOnIdle { assertEquals(tool, drawings.tool) }
        }
}
