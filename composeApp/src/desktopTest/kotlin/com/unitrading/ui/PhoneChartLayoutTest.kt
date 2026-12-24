package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PhoneChartLayoutTest {
    private fun screen(store: MemorySnapshotStore, broker: OfflineOrderBroker) =
        TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }

    private fun DesktopComposeUiTest.choose(count: Int) {
        onNodeWithTag("phone-layout-menu").assertIsDisplayed().performClick()
        onNodeWithTag("phone-layout-4").assertDoesNotExist()
        onNodeWithTag("chart-layout-FOUR_GRID").assertDoesNotExist()
        onNodeWithTag("phone-layout-$count").assertIsDisplayed().performClick()
    }

    @Test fun rotationRetainsSelectionAndIntervalAndOrdersFocusOnlyThatPane() =
        runDesktopComposeUiTest(width = 844, height = 844) {
            val store = MemorySnapshotStore()
            val broker = OfflineOrderBroker()
            val runtime = screen(store, broker)
            var landscape by mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    Box(if (landscape) Modifier.requiredSize(844.dp, 390.dp) else Modifier.requiredSize(390.dp, 844.dp)) {
                        TradingScreen(runtime)
                    }
                }
            }
            fun bounds(id: String) = onNodeWithTag("split-cell-$id").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            choose(3)
            onAllNodesWithTag("chart-toolbar").assertCountEquals(1)
            assertTrue(bounds("main").bottom < bounds("split1").top && bounds("split1").bottom < bounds("split2").top)
            onNodeWithTag("split-cell-split2").performTouchInput { click(center) }
            onNodeWithTag("split-cell-split2").assertIsSelected()
            onNodeWithTag("interval-menu").performTouchInput { down(center); moveBy(Offset(0f, -22f)); up() }
            val interval = hasAnyAncestor(hasTestTag("interval-menu"))
            onNode(interval and hasText("15m")).assertExists()
            runOnIdle { landscape = true }
            assertTrue(bounds("main").right < bounds("split1").left && bounds("split1").right < bounds("split2").left)
            onNodeWithTag("split-cell-split2").assertIsSelected()
            onNode(interval and hasText("15m")).assertExists()
            onNodeWithTag("expand-chart-accounts").assertIsDisplayed()
            onNodeWithTag("open-order").performClick()
            onNodeWithTag("chart-view-split2").assertExists()
            onNodeWithTag("chart-view-main").assertDoesNotExist()
            onNodeWithTag("phone-layout-menu").assertDoesNotExist()
            onNodeWithTag("close-order").performClick()
            onNodeWithTag("split-cell-split2").assertIsSelected()
            onNodeWithTag("split-cell-main").performTouchInput { click(center) }
            onNode(interval and hasText("5m")).assertExists()
            runOnIdle { landscape = false }
            onNodeWithTag("quick-account-picker").assertIsDisplayed()
            onNodeWithTag("nav-1").assertIsSelected()
            waitUntil(timeoutMillis = 5000) {
                val saved = ChartPreferencesController(store).preferences.value
                saved.workspaceLayouts["main"] == "THREE_ROWS" &&
                    saved.workspaceCells.any { it.id == "split2" && it.timeframeSeconds == Timeframe.M15.seconds }
            }
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun iosResizesPanesAndRestoresTheSecondPaneAfterRestart() = runDesktopComposeUiTest(width = 740, height = 360) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        var runtime by mutableStateOf(screen(store, broker))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.IOS) {
                key(runtime) { TradingScreen(runtime) }
            }
        }
        choose(2)
        fun width() = onNodeWithTag("split-cell-main").fetchSemanticsNode().size.width
        val before = width()
        onNodeWithTag("chart-divider-two-columns").performTouchInput { swipe(center, center + Offset(70f, 0f), 280) }
        assertTrue(width() > before + 20)
        onNodeWithTag("split-cell-split1").performTouchInput { click(center) }
        waitUntil(timeoutMillis = 5000) {
            val saved = ChartPreferencesController(store).preferences.value
            saved.workspaceSelections["main"] == "split1" && saved.workspaceRatios["main"]?.get("two-columns") != null
        }
        val resized = width()
        runOnIdle { runtime = screen(store, broker) }
        onNodeWithTag("split-cell-split1").assertIsSelected()
        assertEquals(resized, width())
        choose(1)
        onNodeWithTag("split-workspace").assertDoesNotExist()
        onAllNodesWithTag("trading-chart").assertCountEquals(1)
        choose(2)
        assertEquals(resized, width())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun reloadingWithASecondaryPaneSelectedKeepsTheRootAndOrderTargetDistinct() =
        runDesktopComposeUiTest(width = 800, height = 380) {
            val broker = OfflineOrderBroker()
            val runtime = screen(MemorySnapshotStore(), broker)
            runBlocking {
                assertTrue(runtime.chartPreferences.setWorkspaces(broker.descriptor.id,
                    mapOf("main" to "TWO_COLUMNS"), emptyMap(),
                    listOf(Triple("split1", broker.other.symbol, Timeframe.M15)),
                    mapOf("main" to "split1"), emptySet(), "main", listOf("main")))
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingScreen(runtime)
                }
            }
            fun selected(symbol: String) {
                onNodeWithTag("chart-symbol").assertTextContains(symbol, substring = true)
            }
            selected(broker.other.symbol)
            runOnIdle { runtime.reloadChartWorkspace(false) }
            onNodeWithTag("split-cell-split1").assertIsSelected()
            selected(broker.other.symbol)
            onNodeWithTag("open-order").performClick()
            onNodeWithTag("chart-view-split1").assertExists()
            onNodeWithTag("order-reference-main").assertIsDisplayed()
            onNodeWithTag("order-reference-main").performTouchInput { click(center) }
            onNodeWithTag("split-cell-split1").assertIsSelected()
            onNodeWithTag("minimize-order").performClick()
            onNodeWithTag("chart-view-main").assertIsDisplayed()
            onNodeWithTag("split-cell-split1").assertIsSelected()
            onNodeWithTag("close-order").performClick()
            onNodeWithTag("split-cell-main").performTouchInput { click(center) }
            selected(broker.spec.symbol)
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun openedDraftSurvivesLandscapeAndPortrait() = runDesktopComposeUiTest(width = 844, height = 844) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        var landscape by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(if (landscape) Modifier.requiredSize(844.dp, 390.dp) else Modifier.requiredSize(390.dp, 844.dp)) {
                    TradingScreen(runtime)
                }
            }
        }
        onNodeWithTag("open-order").performClick()
        onNodeWithTag("order-kind-LIMIT").performClick()
        onNodeWithTag("order-entry").performTextReplacement("5497.25")
        onNodeWithTag("order-quantity-preset-300").performClick()
        runOnIdle { landscape = false }
        onNodeWithTag("order-entry").assertTextContains("5497.25")
        onNodeWithTag("order-quantity").assertTextContains("3")
        runOnIdle { landscape = true }
        onNodeWithTag("order-entry").assertTextContains("5497.25")
        onNodeWithTag("order-quantity").assertTextContains("3")
        onNodeWithTag("close-order").performClick()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun threePaneFocusAndTicketRestoreTheSameChart() =
        runDesktopComposeUiTest(width = 844, height = 390) {
            val broker = OfflineOrderBroker()
            val runtime = screen(MemorySnapshotStore(), broker)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingScreen(runtime)
                }
            }
            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            onNodeWithTag("phone-layout-menu").performClick()
            onNodeWithTag("phone-layout-left").performClick()
            onNodeWithTag("chart-toolbar").assertDoesNotExist()
            onNodeWithTag("mobile-navigation").assertDoesNotExist()
            val main = bounds("split-cell-main")
            val second = bounds("split-cell-split1")
            val third = bounds("split-cell-split2")
            assertTrue(main.width > second.width && second.bottom < third.top && third.left == second.left)
            assertTrue(main.height >= 388)
            onNodeWithTag("split-cell-split2").performTouchInput { doubleClick(center) }
            onNodeWithTag("phone-landscape-rail").assertDoesNotExist()
            onNodeWithTag("split-workspace").assertDoesNotExist()
            assertTrue(bounds("chart-view-split2").width >= 842)
            onNodeWithTag("trading-chart").performTouchInput { doubleClick(center) }
            onNodeWithTag("split-cell-split2").assertIsSelected()
            onNodeWithTag("open-order").performClick()
            onNodeWithTag("order-reference-main").assertIsDisplayed()
            onNodeWithTag("order-reference-split1").assertIsDisplayed()
            val chart = bounds("chart-view-split2")
            val dock = bounds("order-dock")
            assertTrue(chart.right <= dock.left && dock.width in 264f..306f && chart.height > 144)
            onNodeWithTag("order-kind-LIMIT").performClick()
            onNodeWithTag("order-quantity-preset-300").performClick()
            onNodeWithTag("order-entry").assertIsDisplayed()
            onNodeWithTag("order-spread").assertIsDisplayed()
            onNodeWithTag("order-sl-enabled").performClick()
            onNodeWithTag("order-tp-enabled").performClick()
            onNodeWithTag("minimize-order").performClick()
            assertTrue(bounds("order-dock").width <= 54)
            onNodeWithTag("review-order").assertDoesNotExist()
            onNodeWithTag("restore-order").performClick()
            onNodeWithTag("order-quantity").assertTextEquals("3")
            onNodeWithTag("order-sl-enabled").assertIsOn()
            onNodeWithTag("order-tp-enabled").assertIsOn()
            onNodeWithTag("order-kind-LIMIT").assertIsSelected()
            onNodeWithTag("close-order").performClick()
            onNodeWithTag("split-cell-split2").assertIsSelected()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun desktopLayoutKeepsItsFourthCellButThePhoneOnlyWatchesAndSyncsThree() =
        runDesktopComposeUiTest(width = 360, height = 720) {
            val store = MemorySnapshotStore()
            val broker = OfflineOrderBroker()
            val id = broker.descriptor.id
            val preferences = ChartPreferencesController(store)
            runBlocking {
                assertTrue(preferences.setWorkspaces(id, mapOf("main" to "FOUR_GRID"), emptyMap(),
                    listOf(Triple("split1", broker.other.symbol, Timeframe.M15), Triple("split2", broker.spec.symbol, Timeframe.H1),
                        Triple("split3", broker.other.symbol, Timeframe.M1)), mapOf("main" to "split1"),
                    emptySet(), "main", listOf("main")))
            }
            val runtime = screen(store, broker)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingScreen(runtime)
                }
            }
            onAllNodesWithTag("trading-chart").assertCountEquals(3)
            onNodeWithTag("split-cell-split1").assertIsSelected()
            onNodeWithTag("split-cell-split3").assertDoesNotExist()
            waitUntil(timeoutMillis = 5000) { broker.watched.lastOrNull()?.firstOrNull() == broker.other.symbol to Timeframe.M15 }
            assertTrue(broker.watched.none { it.contains(broker.other.symbol to Timeframe.M1) })
            onNodeWithTag("phone-layout-menu").performClick()
            onNodeWithTag("phone-layout-3").assertIsSelected()
            onNodeWithTag("chart-sync-interval").assertIsOff().performClick()
            waitUntil(timeoutMillis = 5000) {
                val saved = runtime.chartPreferences.preferences.value
                saved.workspaceSync["main"]?.interval == true &&
                    saved.workspaceCells.any { it.id == "split2" && it.timeframeSeconds == Timeframe.M15.seconds }
            }
            val saved = runtime.chartPreferences.preferences.value
            assertEquals("FOUR_GRID", saved.workspaceLayouts["main"])
            assertEquals(Timeframe.M1.seconds, saved.workspaceCells.single { it.id == "split3" }.timeframeSeconds)
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun railMovesWithTicketAndCleanModePreservesSplit() = runDesktopComposeUiTest(width = 844, height = 390) {
        val broker = OfflineOrderBroker()
        val runtime = screen(MemorySnapshotStore(), broker)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingScreen(runtime)
            }
        }
        fun box(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(box("phone-landscape-rail").left > 760)
        onNodeWithTag("phone-layout-menu").performClick()
        onNodeWithTag("phone-layout-top").performClick()
        assertTrue(box("split-cell-main").bottom < box("split-cell-split1").top)
        assertTrue(box("split-cell-split1").right < box("split-cell-split2").left)
        onNodeWithTag("landscape-clean").performClick()
        onNodeWithTag("phone-landscape-rail").assertDoesNotExist()
        assertTrue(box("split-cell-main").width >= 842)
        onNodeWithTag("landscape-restore").performClick()
        onNodeWithTag("phone-layout-menu").performClick()
        onNodeWithTag("phone-layout-stack").performClick()
        assertTrue(box("split-cell-main").bottom < box("split-cell-split1").top)
        onNodeWithTag("expand-chart-accounts").performClick()
        onNodeWithTag("landscape-hand").performClick()
        assertTrue(box("phone-landscape-rail").right <= 60)
        onNodeWithTag("open-order").performClick()
        assertTrue(box("order-dock").right <= box("chart-view-main").left)
        onNodeWithTag("minimize-order").performClick()
        onNodeWithTag("restore-order").performClick()
        onNodeWithTag("close-order").performClick()
        assertTrue(broker.placed.isEmpty())
    }
}
