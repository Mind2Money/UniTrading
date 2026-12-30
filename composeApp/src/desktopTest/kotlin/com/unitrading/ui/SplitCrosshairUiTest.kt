package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Timeframe
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SplitCrosshairUiTest {
    private fun split(
        layout: String = "TWO_COLUMNS",
        linkTime: Boolean = false,
        platform: ChartPlatform = ChartPlatform.DESKTOP,
        feed: (OfflineOrderBroker) -> BrokerPlugin = { it },
        check: ComposeUiTest.(OfflineOrderBroker) -> Unit,
    ) = runDesktopComposeUiTest(width = 1760, height = 960) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(feed(broker)), includeDemoBrokers = false)
            .apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                TradingScreen(runtime)
            }
        }
        onNodeWithTag("chart-layout-menu").performClick()
        onNodeWithTag("chart-sync-crosshair").performScrollTo().assertIsOn()
        if (linkTime) onNodeWithTag("chart-sync-time").performScrollTo().performClick().assertIsOn()
        onNodeWithTag("chart-layout-$layout").performScrollTo().performClick()
        waitForIdle()
        check(broker)
        assertTrue(broker.placed.isEmpty())
    }

    private fun ComposeUiTest.plot(id: String) =
        onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("split-cell-$id")))

    private fun ComposeUiTest.value(id: String, key: String = "cross") =
        plot(id).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').single { it.startsWith("$key:") }.substringAfter(':')

    @Test fun cursorFollowsPastNewestBarAndBackWithoutChangingTheViewport() = split(linkTime = true) {
        val source = plot("main")
        source.performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(-width / 18f, 0f)) }
            up()
        }
        val offset = value("split1", "offset").toDouble()
        assertTrue(offset < -10, "expected blank space on the right, got $offset")
        source.performMouseInput { moveTo(center) }
        val earlier = value("main")
        assertNotEquals("none", earlier)
        assertEquals(earlier, value("split1"))
        source.performMouseInput { moveTo(Offset(width * .85f, height * .48f)) }
        val future = value("main")
        assertNotEquals("none", future)
        assertTrue(future.substringBefore('@').toInt() > earlier.substringBefore('@').toInt() + 8)
        assertEquals(future, value("split1"), "empty slots must still link time and price")
        source.performMouseInput { moveTo(center) }
        assertEquals(earlier, value("split1"))
        assertEquals(offset, value("split1", "offset").toDouble())
    }

    @Test fun stationaryPointerTracksAutoScaleInAllPanes() = split("EIGHT_GRID_WIDE") { broker ->
        val panes = listOf("main") + (1..7).map { "split$it" }
        val source = panes.last()
        plot(source).performMouseInput { moveTo(Offset(width * .45f, height * .44f)) }
        val before = value(source)
        assertNotEquals("none", before)
        for (pane in panes) assertEquals(before, value(pane), pane)
        runOnIdle { assertTrue(broker.deliverBar(broker.spec.symbol to Timeframe.M5, 590000L)) }
        waitUntil(timeoutMillis = 12000L) { value(source) != before }
        for (pane in panes) assertEquals(value(source), value(pane), pane)
    }

    @Test fun tabletTapOwnershipDoesNotRestoreAnOldCursorAfterPanning() = split(platform = ChartPlatform.ANDROID) {
        plot("main").performTouchInput { click(center) }
        assertNotEquals("none", value("main"))
        assertEquals(value("main"), value("split1"))
        plot("split1").performTouchInput { click(Offset(width * .35f, height * .56f)) }
        assertNotEquals("none", value("split1"))
        assertEquals(value("split1"), value("main"))
        plot("split1").performTouchInput { swipe(center, center + Offset(100f, 0f)) }
        assertEquals("none", value("split1"))
        assertEquals("none", value("main"))
    }

    @Test fun newBarsUnderAStationaryPointerMoveTheOtherIntervalByTime() {
        var appended = 0
        split(feed = { broker ->
            object : BrokerPlugin by broker {
                override fun history(symbol: String, timeframe: Timeframe) =
                    broker.history(symbol, timeframe).let { history ->
                        if (timeframe != Timeframe.M5) history else history + List(appended) { i ->
                            history.last().copy(timeMs = history.last().timeMs + (i + 1) * timeframe.millis)
                        }
                    }
            }
        }) { broker ->
            plot("split1").performMouseInput { click(center) }
            onNodeWithTag("interval-inline-15").performClick()
            plot("main").performMouseInput { moveTo(center) }
            val slot = value("split1").substringBefore('@').toInt()
            runOnIdle {
                appended = 3
                broker.market.value = broker.market.value.copy(revision = broker.market.value.revision + 1)
            }
            waitForIdle()
            assertEquals(slot + 1, value("split1").substringBefore('@').toInt())
        }
    }
}
