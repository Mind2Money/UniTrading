package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartPreferences
import com.unitrading.app.ChartPreferencesController
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.SavedChart
import com.unitrading.app.TradingRuntime
import com.unitrading.app.WindowBounds
import com.unitrading.broker.OrderKind
import com.unitrading.broker.Side
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartTimeWindow
import com.unitrading.chart.ChartViewport
import com.unitrading.chart.timeWindow
import com.unitrading.chart.drawing.DrawingTool
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.runBlocking
import com.unitrading.chart.drawing.DrawingSyncScope
import com.unitrading.chart.drawing.DrawingPoint
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

/**
 * Charts beside the main one, each in a window with a symbol and an interval of its own. The chart pressed last is the
 * one the order panel works for. The fake windows stand under the screen.
 */
@OptIn(ExperimentalTestApi::class)
class ChartWindowsUiTest {
    @get:Rule val compose = createComposeRule()
    private val store = MemorySnapshotStore()
    private val broker = OfflineOrderBroker()
    private var runtime by mutableStateOf(newRuntime())
    private var windows by mutableStateOf(FakePanelWindows())
    private val id = broker.descriptor.id
    private val m5 = Timeframe.M5
    private val m15 = Timeframe.M15

    @Test fun drawingSyncMenuChangesOnlyNewDrawings() {
        render()
        val main = runtime.drawingsForChart(MAIN_CHART)
        val old = compose.runOnIdle { main.addHorizontalLine(DrawingPoint(1_000L, 100.0)); main.drawings.single() }
        compose.onNodeWithTag("drawing-sync-menu").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-sync-LAYOUT").performClick()
        assertEquals(DrawingSyncScope.LAYOUT, main.newDrawingSyncScope)
        assertEquals(DrawingSyncScope.LOCAL, old.syncScope)
        compose.onNodeWithTag("drawing-sync-menu").performScrollTo().performClick()
        compose.onNodeWithTag("drawing-sync-GLOBAL").performClick()
        assertEquals(DrawingSyncScope.GLOBAL, main.newDrawingSyncScope)
        compose.runOnIdle { main.addHorizontalLine(DrawingPoint(2_000L, 120.0)) }
        assertEquals(DrawingSyncScope.GLOBAL, main.drawings.last().syncScope)
    }

    private fun newRuntime() = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }

    @Test fun draggedDrawingToolbarReturnsToTheSamePlaceAfterRestart() {
        render()
        val id = compose.runOnIdle {
            val drawings = runtime.drawingsForChart(MAIN_CHART)
            drawings.addHorizontalLine(DrawingPoint(1_000L, 100.0))
            drawings.drawings.single().id.also { drawings.select(it) }
        }
        fun position(): Offset {
            val chart = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().boundsInRoot
            return compose.onNodeWithTag("drawing-bar").fetchSemanticsNode().boundsInRoot.topLeft - chart.topLeft
        }
        val start = position()
        compose.onNodeWithTag("drawing-bar-grip").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(12f, -12f)) }
            up()
        }
        val moved = position()
        assertTrue(moved.x > start.x && moved.y < start.y)
        assertTrue(runBlocking { runtime.flushChartDrawings() })
        restart()
        compose.runOnIdle { runtime.drawingsForChart(MAIN_CHART).select(id) }
        assertEquals(moved, position())
    }

    @Test fun favoritesFloatAcrossSplitChartsAndTargetTheSelectedChart() {
        runtime.drawingsForChart(MAIN_CHART).toggleFavorite(DrawingTool.TREND_LINE)
        render()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        compose.onAllNodesWithTag("drawing-favorites").assertCountEquals(1)
        val left = compose.onNodeWithTag("split-cell-main").fetchSemanticsNode().boundsInRoot
        val right = compose.onNodeWithTag("split-cell-split1").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("drawing-favorites-drag").performTouchInput {
            down(center); repeat(4) { moveBy(Offset(-(right.left - left.left) / 4f, 0f)) }; up()
        }
        compose.waitForIdle()
        val moved = compose.onNodeWithTag("drawing-favorites").fetchSemanticsNode().boundsInRoot
        assertTrue(moved.left < left.right, "Favorites must be draggable onto the other chart")
        val other = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("chart-view-split1")))
        val otherSize = other.fetchSemanticsNode().size
        other.performMouseInput { moveTo(Offset(otherSize.width * .7f, otherSize.height * .5f)); press(); release() }
        compose.waitForIdle()
        assertEquals(moved.left, compose.onNodeWithTag("drawing-favorites").fetchSemanticsNode().boundsInRoot.left,
            "Switching charts must keep the floating bar in place")
        compose.onNodeWithTag("favorite-TREND_LINE").performClick()
        assertEquals(DrawingTool.TREND_LINE, runtime.drawingsForChart("split1").tool)
        assertNull(runtime.drawingsForChart(MAIN_CHART).tool)
        val workspace = compose.onNodeWithTag("split-workspace").fetchSemanticsNode().boundsInRoot
        val relative = Offset(moved.left - workspace.left, moved.top - workspace.top)
        assertTrue(runBlocking { runtime.flushChartDrawings() })
        restart()
        val restoredWorkspace = compose.onNodeWithTag("split-workspace").fetchSemanticsNode().boundsInRoot
        val restored = compose.onNodeWithTag("drawing-favorites").fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs((restored.left - restoredWorkspace.left) - relative.x) <= 2f)
        assertTrue(kotlin.math.abs((restored.top - restoredWorkspace.top) - relative.y) <= 2f)
    }

    private fun render(windowed: Boolean = true) {
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) {
            val current = runtime
            val fake = windows
            key(current, fake) {
                CompositionLocalProvider(LocalPanelWindowHost provides fake.takeIf { windowed }) {
                    // The strip under the screen is where the fake windows stand.
                    Column(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth().height(760.dp)) { TradingScreen(current) } }
                }
            }
        } }
        compose.waitForIdle()
    }
    private fun restart() {
        compose.runOnIdle { windows = FakePanelWindows(); runtime = newRuntime() }
        compose.waitForIdle()
    }
    private fun saved() = ChartPreferencesController(store).preferences.value
    private fun awaitSaved(what: (ChartPreferences) -> Boolean) = compose.waitUntil(5_000) { what(saved()) }
    private fun newChart() {
        val id = generateSequence(1) { it + 1 }.map { "c$it" }.first { "chart-$it" !in windows.open }
        compose.onNodeWithTag("chart-new-workspace").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("detach-workspace-$id").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("detach-workspace-$id").performClick()
        compose.waitForIdle()
    }
    /** A node of the chart window [chart]; the main chart is the one in the workspace. */
    private fun inChart(chart: String, tag: String) =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(
            if (chart != MAIN_CHART) "fake-window-chart-$chart"
            else if (tag == "chart-symbol" || tag.startsWith("interval-")) "app-toolbar" else "desktop-chart")))
    private fun title(chart: String) = windows.open.getValue("chart-$chart").title
    @Test fun lockedTimeIsSharedWithAnotherChartWindow() {
        render()
        newChart()
        val main = inChart(MAIN_CHART, "trading-chart")
        val size = main.fetchSemanticsNode().size
        compose.runOnIdle { runtime.chartLockedTime.value = broker.time }
        compose.waitForIdle()
        val locked = assertNotNull(runtime.chartLockedTime.value)
        val other = inChart("c1", "trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(other.contains("lockedTime:$locked"), other)
    }
    private fun pickSymbol(chart: String, symbol: String) {
        inChart(chart, "chart-symbol").performClick()
        compose.onNodeWithTag("symbol-option-$symbol").performClick()
        compose.waitForIdle()
    }
    /** Presses an empty spot of the plot, low on the right, where no line or button is. */
    private fun press(chart: String) {
        val plot = inChart(chart, "trading-chart")
        val size = plot.fetchSemanticsNode().size
        plot.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .8f)); press(); release() }
        compose.waitForIdle()
    }
    /** Confirms the order asked for and waits until it is sent and its dialog is gone. */
    private fun confirmOrder(count: Int) {
        compose.onNodeWithTag("confirm-action").performClick()
        compose.waitUntil(5_000) { broker.placed.size == count }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("confirm-action").fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
    }

    @Test fun splitChartsKeepLegendAndOrderQuantitySeparateForTheSameSymbol() {
        render()
        // The first run guide otherwise covers the left chart's collapse button.
        compose.onNodeWithTag("workspace-guide-skip").performClick()
        compose.onNodeWithTag("workspace-guide-skip").assertDoesNotExist()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        compose.waitForIdle()
        fun inside(id: String, tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("chart-view-$id")))
        inside("main", "legend-toggle").performClick()
        awaitSaved { it.chartLegendCollapsed["main"] == true }
        assertEquals(true, runtime.chartPreferences.preferences.value.chartLegendCollapsed["main"])
        assertNull(runtime.chartPreferences.preferences.value.chartLegendCollapsed["split1"])
        compose.onNodeWithTag("order-quantity").performTextReplacement("2")
        val other = inside("split1", "trading-chart")
        val size = other.fetchSemanticsNode().size
        other.performMouseInput { click(Offset(size.width * .7f, size.height * .8f)) }
        compose.waitForIdle()
        compose.onNodeWithTag("order-quantity").assertTextContains("1")
        compose.onNodeWithTag("order-quantity").performTextReplacement("3")
        val main = inside("main", "trading-chart")
        val mainSize = main.fetchSemanticsNode().size
        main.performMouseInput { click(Offset(mainSize.width * .7f, mainSize.height * .8f)) }
        compose.waitForIdle()
        compose.onNodeWithTag("order-quantity").assertTextContains("2")
        compose.onAllNodesWithTag("chart-zoom-in").assertCountEquals(0)
    }

    @Test fun liveLayoutSyncSavesSymbolsAndIntervalsAndCanBeTurnedOff() {
        render()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-sync-symbol").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("chart-sync-interval").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().performClick()
        pickSymbol(MAIN_CHART, "OTHRZ6")
        compose.onNodeWithTag("interval-inline-15").performClick()
        awaitSaved { preferences ->
            val sibling = preferences.workspaceCells.firstOrNull { it.id == "split1" }
            preferences.workspaceSync[MAIN_CHART]?.symbol == true && preferences.workspaceSync[MAIN_CHART]?.interval == true &&
                sibling?.symbols?.get(id) == "OTHRZ6" && sibling.timeframeSeconds == m15.seconds
        }
        restart()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-sync-symbol").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("chart-sync-interval").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().performClick()
        pickSymbol(MAIN_CHART, "TESTZ6")
        compose.onNodeWithTag("interval-inline-5").performClick()
        awaitSaved { preferences ->
            val sibling = preferences.workspaceCells.firstOrNull { it.id == "split1" }
            preferences.lastSymbols[id] == "TESTZ6" && preferences.lastTimeframe == m5 &&
                sibling?.symbols?.get(id) == "OTHRZ6" && sibling.timeframeSeconds == m15.seconds
        }
    }

    @Test fun eightPaneLayoutRestoresItsLastPaneAndKeepsOneHistorySubscriptionPerSeries() {
        render()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-layout-EIGHT_GRID_WIDE").performScrollTo().performClick()
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(8)
        assertEquals(1, broker.watched.last().size)
        awaitSaved { it.workspaceLayouts[MAIN_CHART] == "EIGHT_GRID_WIDE" && it.workspaceCells.size == 7 }
        restart()
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(8)
        compose.onNodeWithTag("split-cell-split7").assertIsDisplayed()
    }

    @Test fun livePanesShareTimeAndDateRangeAcrossIntervalsAndCanHideTheLinkedCrosshair() {
        render()
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-sync-crosshair").performScrollTo().assertIsOn()
        compose.onNodeWithTag("chart-sync-time").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().performClick()
        fun plot(chart: String) = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("chart-view-$chart")))
        fun state(chart: String) = plot(chart).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
        fun window(chart: String, frame: Timeframe): ChartTimeWindow {
            val s = state(chart)
            return assertNotNull(ChartViewport(s.getValue("bars").toDouble(), s.getValue("offset").toDouble())
                .timeWindow(broker.history("TESTZ6", frame), frame.millis))
        }
        val left = plot(MAIN_CHART)
        val right = plot("split1")
        right.performMouseInput { click(center) }
        compose.onNodeWithTag("interval-inline-15").performClick()
        val oldCount = state("split1").getValue("bars")
        val width = left.fetchSemanticsNode().size.width
        left.performTouchInput { down(center); repeat(4) { moveBy(Offset(width / 16f, 0f)) }; up() }
        assertEquals(window(MAIN_CHART, m5).end, window("split1", m15).end)
        assertEquals(oldCount, state("split1").getValue("bars"))
        left.performMouseInput { moveTo(center) }
        assertNotEquals("none", state("split1").getValue("cross"))
        compose.onNodeWithTag("chart-layout-menu").performClick()
        compose.onNodeWithTag("chart-sync-date-range").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("chart-sync-crosshair").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().performClick()
        val beforeZoom = state(MAIN_CHART).getValue("bars")
        left.performMouseInput { moveTo(center); scroll(-2f) }
        assertNotEquals(beforeZoom, state(MAIN_CHART).getValue("bars"))
        val first = window(MAIN_CHART, m5)
        val second = window("split1", m15)
        assertEquals(first.start, second.start)
        assertEquals(first.end, second.end)
        assertEquals("none", state("split1").getValue("cross"))
    }

    @Test fun splitChartsUseTheSelectedChartForOrdersAndKeepTheirOwnSymbols() {
        render()
        fun select(layout: String) {
            compose.onNodeWithTag("chart-layout-menu").performClick()
            compose.onNodeWithTag("chart-layout-$layout").performClick()
            compose.waitForIdle()
        }
        fun inside(id: String, tag: String) = compose.onNode(
            hasTestTag(tag) and hasAnyAncestor(hasTestTag("chart-view-$id")))
        select("TWO_COLUMNS")
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(2)
        val beforeWidth = compose.onNodeWithTag("split-cell-main").fetchSemanticsNode().size.width
        compose.onNodeWithTag("chart-divider-two-columns").performTouchInput {
            down(center); moveBy(Offset(25f, 0f)); moveBy(Offset(35f, 0f)); up()
        }
        compose.waitForIdle()
        assertTrue(compose.onNodeWithTag("split-cell-main").fetchSemanticsNode().size.width > beforeWidth)
        compose.onAllNodesWithTag("chart-toolbar").assertCountEquals(1)
        compose.onAllNodesWithTag("drawing-toolbar").assertCountEquals(1)
        val otherPlot = inside("split1", "trading-chart")
        val otherSize = otherPlot.fetchSemanticsNode().size
        otherPlot.performMouseInput { moveTo(Offset(otherSize.width * .7f, otherSize.height * .8f)); press(); release() }
        compose.waitForIdle()
        compose.onNodeWithTag("chart-symbol").performClick()
        compose.onNodeWithTag("symbol-option-OTHRZ6").performClick()
        compose.onNodeWithTag("interval-inline-15").performClick()
        compose.onNodeWithTag("chart-symbol").assertTextContains("OTHRZ6", substring = true)
        assertTrue(broker.watched.last().contains("OTHRZ6" to m15))
        compose.onNodeWithTag("chart-indicators").performClick()
        addBuiltInMovingAverage()
        compose.waitUntil(5_000) { runtime.indicatorsForChart("split1").settings.value.indicators.size == 1 }
        compose.onNodeWithTag("close-indicator-picker").performClick()
        assertTrue(runtime.indicatorsForChart(MAIN_CHART).settings.value.indicators.isEmpty())
        compose.onNodeWithTag("review-order").performClick()
        confirmOrder(1)
        assertEquals("OTHRZ6", broker.placed.last().symbol)

        val plot = inside("main", "trading-chart")
        val size = plot.fetchSemanticsNode().size
        plot.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .8f)); press(); release() }
        compose.waitForIdle()
        compose.onNodeWithTag("chart-symbol").assertTextContains("TESTZ6", substring = true)
        assertTrue(broker.watched.last().contains("TESTZ6" to m5))
        compose.onNodeWithTag("review-order").performClick()
        confirmOrder(2)
        assertEquals("TESTZ6", broker.placed.last().symbol)
        for ((layout, count) in listOf("TWO_ROWS" to 2, "THREE_LEFT" to 3, "THREE_TOP" to 3,
            "FOUR_GRID" to 4, "THREE_RIGHT" to 3, "SINGLE" to 1)) {
            select(layout)
            compose.onAllNodesWithTag("trading-chart").assertCountEquals(count)
            if (layout == "FOUR_GRID") {
                val folder = File("../artifacts/multichart").also { it.mkdirs() }
                ImageIO.write(compose.onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "desktop-four-charts.png"))
            }
        }
    }

    @Test fun newSplitCopiesTheFirstChartOnceAndRespectsSavedEmptyIndicators() {
        render()
        fun choose(layout: String, count: Int) {
            compose.onNodeWithTag("chart-layout-menu").performClick()
            compose.onNodeWithTag("chart-layout-$layout").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("trading-chart").fetchSemanticsNodes().size == count }
        }
        fun settings(key: String) = runtime.indicatorsForChart(key).settings.value
        compose.onNodeWithTag("chart-indicators").performClick()
        addBuiltInMovingAverage()
        compose.waitUntil(5_000) { settings(MAIN_CHART).indicators.size == 1 }
        compose.onNodeWithTag("close-indicator-picker").performClick()
        val initial = settings(MAIN_CHART)
        choose("TWO_COLUMNS", 2)
        assertEquals(initial, settings("split1"))
        assertNotSame(initial.indicators.single(), settings("split1").indicators.single())
        val right = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("split-cell-split1")))
        right.performMouseInput { moveTo(Offset(width * .7f, height * .8f)); press(); release() }
        compose.onNodeWithTag("chart-symbol").performClick()
        compose.onNodeWithTag("symbol-option-OTHRZ6").performClick()
        kotlinx.coroutines.runBlocking { runtime.indicatorsForChart("split1").apply(com.unitrading.app.IndicatorSettings()) }
        compose.onNodeWithTag("chart-symbol").assertTextContains("OTHRZ6", substring = true)
        choose("THREE_COLUMNS", 3)
        fun checkIndependent() {
            assertEquals(initial, settings(MAIN_CHART))
            assertTrue(settings("split1").indicators.isEmpty())
            assertEquals(initial, settings("split2"))
            assertNotSame(settings(MAIN_CHART).indicators.single(), settings("split2").indicators.single())
            assertTrue(broker.placed.isEmpty())
        }
        checkIndependent()
        choose("SINGLE", 1)
        choose("THREE_COLUMNS", 3)
        awaitSaved { prefs ->
            prefs.workspaceLayouts[MAIN_CHART] == "THREE_COLUMNS" &&
                prefs.workspaceCells.firstOrNull { it.id == "split1" }?.symbols?.get(id) == "OTHRZ6" &&
                prefs.workspaceCells.firstOrNull { it.id == "split2" }?.symbols?.get(id) == "TESTZ6"
        }
        restart()
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(3)
        checkIndependent()
    }

    @Test fun newWindowCopiesCurrentIndicatorsButKeepsIndependentEdits() {
        render()
        compose.onNodeWithTag("chart-indicators").performClick()
        addBuiltInMovingAverage()
        compose.waitUntil(5_000) { runtime.indicatorsForChart(MAIN_CHART).settings.value.indicators.size == 1 }
        compose.onNodeWithTag("close-indicator-picker").performClick()
        newChart()
        compose.waitUntil(5_000) { "chart-c1" in windows.open }
        assertEquals(runtime.indicatorsForChart(MAIN_CHART).settings.value, runtime.indicatorsForChart("c1").settings.value)
        kotlinx.coroutines.runBlocking { runtime.indicatorsForChart("c1").apply(com.unitrading.app.IndicatorSettings()) }
        assertEquals(1, runtime.indicatorsForChart(MAIN_CHART).settings.value.indicators.size)
    }

    private fun addBuiltInMovingAverage() {
        val tag = "add-bundled-pine-simple-moving-average"
        compose.onNodeWithTag("indicator-section-built-in").performClick()
        compose.onNodeWithTag("indicator-search").performTextReplacement("Simple moving average")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).performClick()
    }

    @Test fun aNewChartWindowOpensOnTheWorkingChartAndKeepsASymbolAndIntervalOfItsOwn() {
        render()
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(1)
        assertEquals(listOf(broker.spec.symbol to m5), broker.watched.last())
        newChart()
        assertEquals(setOf("chart-c1"), windows.open.keys.toSet())
        assertEquals("UniTrading · 图表 · TESTZ6 · 5分钟", title("c1"))
        compose.onNodeWithTag("window-menu-new-chart").assertDoesNotExist() // the menu closes behind its choice
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(2)
        inChart("c1", "trading-chart").assertExists()
        assertEquals(listOf(broker.spec.symbol to m5), broker.watched.last(), "two charts of one series are one subscription")

        // Its interval is its own.
        inChart("c1", "interval-inline-15").performClick()
        compose.waitForIdle()
        assertEquals("UniTrading · 图表 · TESTZ6 · 15分钟", title("c1"))
        assertEquals(listOf(broker.spec.symbol to m15, broker.spec.symbol to m5), broker.watched.last(), "both stay live, the one being worked on first")
        awaitSaved { it.extraCharts == listOf(SavedChart("c1", mapOf(id to "TESTZ6"), m15.seconds)) && it.lastTimeframe == m5 }

        // So is its symbol.
        pickSymbol("c1", "OTHRZ6")
        assertEquals("UniTrading · 图表 · OTHRZ6 · 15分钟", title("c1"))
        inChart("c1", "chart-symbol").assertTextContains("OTHRZ6", substring = true)
        assertEquals(listOf("OTHRZ6" to m15, "TESTZ6" to m5), broker.watched.last())
        awaitSaved { it.extraCharts == listOf(SavedChart("c1", mapOf(id to "OTHRZ6"), m15.seconds)) && it.lastSymbols[id] == "TESTZ6" && it.lastTimeframe == m5 }

        // The main chart changes on its own as well, and a second window starts from the chart being worked on.
        press(MAIN_CHART)
        inChart(MAIN_CHART, "chart-symbol").assertTextContains("TESTZ6", substring = true)
        inChart(MAIN_CHART, "interval-inline-60").performClick()
        compose.waitForIdle()
        assertEquals(listOf("TESTZ6" to Timeframe.H1, "OTHRZ6" to m15), broker.watched.last())
        assertEquals("UniTrading · 图表 · OTHRZ6 · 15分钟", title("c1"))
        newChart()
        assertEquals("UniTrading · 图表 · TESTZ6 · 1小时", title("c2"))
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(3)
        val folder = File("../artifacts").also { it.mkdirs() }
        ImageIO.write(compose.onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "desktop-chart-windows.png"))
    }

    @Test fun theOrderPanelAndChartOrdersWorkForTheChartPressedLast() {
        render()
        newChart()
        pickSymbol("c1", "OTHRZ6")
        // The order panel in the main window now works for the window's chart.
        compose.onNodeWithTag("review-order").performClick()
        compose.waitForIdle()
        confirmOrder(1)
        assertEquals("OTHRZ6", broker.placed.last().symbol)

        // A press in the main chart brings the panel back to it.
        press(MAIN_CHART)
        assertEquals(listOf("TESTZ6" to m5, "OTHRZ6" to m5), broker.watched.last())
        compose.onNodeWithTag("review-order").performClick()
        compose.waitForIdle()
        confirmOrder(2)
        assertEquals("TESTZ6", broker.placed.last().symbol)

        // An order asked for on a chart that is not the working one: the press that opens the menu makes it the working chart.
        val plot = inChart("c1", "trading-chart")
        val size = plot.fetchSemanticsNode().size
        plot.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .8f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.waitForIdle()
        compose.onNodeWithTag("plot-menu-BUY-LIMIT").performClick()
        compose.waitForIdle()
        confirmOrder(3)
        val order = broker.placed.last()
        assertEquals(Triple("OTHRZ6", Side.BUY, OrderKind.LIMIT), Triple(order.symbol, order.side, order.kind))
        assertEquals(listOf("OTHRZ6" to m5, "TESTZ6" to m5), broker.watched.last())
    }

    @Test fun chartWindowsComeBackAfterARestartWithTheirSymbolIntervalAndPlace() {
        render()
        newChart()
        inChart("c1", "interval-inline-15").performClick()
        compose.waitForIdle()
        pickSymbol("c1", "OTHRZ6")
        val moved = WindowBounds(1500f, 80f, 1100f, 700f)
        compose.runOnIdle { windows.open.getValue("chart-c1").onBounds(moved) }
        compose.waitUntil(5_000) { DesktopLayoutController(store).preferences.value.windows["chart-c1"] == moved }
        awaitSaved { it.extraCharts == listOf(SavedChart("c1", mapOf(id to "OTHRZ6"), m15.seconds)) }

        // The window's chart was the working one when the app closed; the main chart still reopens with its own symbol and interval.
        restart()
        assertEquals("UniTrading · 图表 · OTHRZ6 · 15分钟", title("c1"))
        assertEquals(moved, windows.open.getValue("chart-c1").bounds, "the window opens where it was")
        inChart(MAIN_CHART, "chart-symbol").assertTextContains("TESTZ6", substring = true)
        inChart("c1", "chart-symbol").assertTextContains("OTHRZ6", substring = true)
        assertEquals(listOf("TESTZ6" to m5, "OTHRZ6" to m15), broker.watched.last())
        compose.onNodeWithTag("review-order").performClick()
        compose.waitForIdle()
        confirmOrder(1)
        assertEquals("TESTZ6", broker.placed.last().symbol, "after a restart the main chart is the working one")
    }

    @Test fun closingAChartWindowEndsItsChartAndTheMainChartTakesOver() {
        render()
        newChart()
        pickSymbol("c1", "OTHRZ6")
        compose.runOnIdle { windows.open.getValue("chart-c1").onBounds(WindowBounds(10f, 10f, 800f, 600f)) }
        compose.waitUntil(5_000) { DesktopLayoutController(store).preferences.value.windows.containsKey("chart-c1") }
        compose.runOnIdle { windows.open.getValue("chart-c1").onClose() }
        compose.waitForIdle()
        assertTrue(windows.open.isEmpty())
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(1)
        inChart(MAIN_CHART, "chart-symbol").assertTextContains("TESTZ6", substring = true)
        assertEquals(listOf("TESTZ6" to m5), broker.watched.last(), "the closed chart's subscription ends")
        awaitSaved { it.extraCharts.isEmpty() }
        compose.waitUntil(5_000) { DesktopLayoutController(store).preferences.value.windows.isEmpty() }
        compose.onNodeWithTag("review-order").performClick()
        compose.waitForIdle()
        confirmOrder(1)
        assertEquals("TESTZ6", broker.placed.last().symbol)

        // A new window takes the freed name and does not inherit the closed one's place.
        newChart()
        assertEquals(setOf("chart-c1"), windows.open.keys.toSet())
        assertNull(windows.open.getValue("chart-c1").bounds)
    }

    @Test fun noMoreChartWindowsOpenThanTheBrokerCanKeepLive() {
        render()
        repeat(ChartPreferences.MAX_EXTRA_CHARTS) { newChart() }
        assertEquals(ChartPreferences.MAX_EXTRA_CHARTS, windows.open.size)
        compose.onNodeWithTag("chart-new-workspace").performScrollTo().assertIsNotEnabled()
    }

    @Test fun aPlatformWithoutWindowsShowsOnlyTheMainChart() {
        compose.runOnIdle { kotlinx.coroutines.runBlocking { runtime.chartPreferences.setExtraCharts(id, listOf(Triple("c1", "OTHRZ6", m15))) } }
        render(windowed = false)
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(1)
        compose.onNodeWithTag("chart-symbol").assertTextContains("TESTZ6", substring = true)
        compose.onNodeWithTag("rail-windows").assertDoesNotExist()
        assertTrue(windows.open.isEmpty())
    }
}
