package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.DesktopOrderMode
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.chart.PriceScale
import com.unitrading.chart.OrderTagButtons
import com.unitrading.chart.PlotContextMenu
import com.unitrading.chart.PlotMenu
import com.unitrading.chart.PlotOrder
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

/** A right click or long press on the empty plot offers entry orders, with price-filtered limits on desktop. */
@OptIn(ExperimentalTestApi::class)
class ChartContextMenuUiTest {
    @get:Rule val compose = createComposeRule()
    private val broker = OfflineOrderBroker()
    private lateinit var runtime: TradingRuntime

    private fun render(skipConfirmation: Boolean = false, panel: DesktopOrderMode? = null) {
        runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true }
        if (panel != null) runBlocking { assertTrue(runtime.tradingPreferences.setDesktopOrderMode(panel)) }
        if (skipConfirmation) runBlocking { assertTrue(runtime.tradingPreferences.setSkipConfirmation(true)) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-${broker.accounts.first().id}").performClick()
        compose.waitForIdle()
    }
    private fun chart() = compose.onNodeWithTag("trading-chart")
    private fun chartState() = chart().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
    /** Right of the legend, left of the price axis, on the row of [price]. */
    private fun pointAt(price: Long): Offset {
        val state = chartState()
        val scale = PriceScale(state.getValue("low").toDouble(), state.getValue("high").toDouble(), 18f * .6f, state.getValue("plotBottom").toFloat())
        return Offset(chart().fetchSemanticsNode().size.width * .7f, scale.y(price))
    }
    private fun rightClick(price: Long) {
        if (compose.onAllNodesWithTag("fullscreen-ticket-close").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("fullscreen-ticket-close").performClick()
        }
        val at = pointAt(price)
        chart().performMouseInput { moveTo(at); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.waitForIdle()
    }
    /** A finger held still on the row of [price] until the long press fires. */
    private fun longPress(price: Long) {
        val at = pointAt(price)
        chart().performTouchInput { longClick(at) }
        compose.waitForIdle()
    }
    private fun item(name: String) = compose.onNodeWithTag("plot-menu-$name")

    @Test fun desktopPlotMenuUsesOneLargeFontForEveryAction() {
        render()
        rightClick(549_000)
        val rows = mapOf("plot-reset" to "重置图表视图", "plot-menu-BUY-MARKET" to "买入市价",
            "plot-open-order" to "打开下单面板",
            "plot-objects" to "对象树", "plot-templates" to "图表模板", "plot-remove-indicators" to "个指标",
            "plot-remove-drawings" to "个绘图", "plot-settings" to "设置")
        for ((tag, label) in rows) {
            val row = compose.onNode(hasText(label, substring = true) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            row.assertMenuFontSize(14.sp)
            row.assertMenuSingleLine()
        }
        compose.onNodeWithText("Alt + R", useUnmergedTree = true).assertMenuFontSize(14.sp)
        compose.onNodeWithText("Shift + T", useUnmergedTree = true).assertMenuFontSize(14.sp)
        val label = compose.onNode(hasText("打开下单面板", substring = true), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val shortcut = compose.onNodeWithText("Shift + T", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(label.right < shortcut.left, "The shortcut and label must not overlap")
    }

    @Test fun desktopMenuExpandsForLongerOrderLabels() {
        val attached = mutableStateOf<String?>(null)
        val instrument = Instrument("CL", "CL", "期货", priceDecimals = 2, tickValueMicrosPerLot = 10_000_000)
        compose.setContent { TradingTheme {
            PlotContextMenu(PlotMenu(Offset.Zero, 8571, listOf(PlotOrder(Side.BUY, OrderKind.LIMIT)), desktop = true),
                instrument, 100, onDismiss = {}, onReset = {}, onLine = null, onOrder = {}, attached = attached.value)
        } }
        compose.waitForIdle()
        val before = compose.onNodeWithTag("desktop-plot-menu").fetchSemanticsNode().boundsInRoot.width
        compose.runOnIdle { attached.value = "止损五百美元以及止盈两千美元的保护设置" }
        compose.waitForIdle()
        val after = compose.onNodeWithTag("desktop-plot-menu").fetchSemanticsNode().boundsInRoot.width
        assertTrue(after > before, "The menu should widen for a longer label: $before -> $after")
        compose.onNode(hasText("止损五百美元", substring = true) and hasAnyAncestor(hasTestTag("plot-menu-BUY-LIMIT")),
            useUnmergedTree = true).assertMenuSingleLine()
    }

    @Test fun drawingMenuAlignsIconsAndMarksSelectedVisibility() {
        render()
        compose.runOnIdle { runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 548_500.0)) }
        rightClick(548_500)
        for (tag in listOf("order", "visibility", "objects", "copy", "sync-LOCAL", "sync-LAYOUT", "sync-GLOBAL", "lock", "hide", "remove", "settings"))
            compose.onNodeWithTag("drawing-menu-icon-$tag", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("drawing-menu-clone").assertDoesNotExist()
        compose.onNodeWithTag("drawing-menu-visibility-presets").performClick()
        for (mode in listOf("CURRENT_AND_ABOVE", "CURRENT_AND_BELOW", "CURRENT", "ALL"))
            compose.onNodeWithTag("drawing-menu-icon-visibility-$mode", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("drawing-menu-visibility-ALL").assertIsSelected()
        compose.onNodeWithTag("drawing-menu-visibility-check-ALL", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("drawing-menu-visibility-CURRENT").performClick()
        rightClick(548_500)
        compose.onNodeWithTag("drawing-menu-visibility-presets").performClick()
        compose.onNodeWithTag("drawing-menu-visibility-CURRENT").assertIsSelected()
        compose.onNodeWithTag("drawing-menu-visibility-check-CURRENT", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("drawing-menu-visibility-ALL").assertIsNotSelected()
        compose.onNodeWithTag("chart-menu-back").performClick()
        compose.onNodeWithTag("drawing-menu-visibility").performClick()
        compose.onNodeWithTag("indicator-visibility-range").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("drawing-settings-save").performClick()
        compose.waitForIdle()
        assertFalse(runtime.drawings.drawings.single().visibility.rangeBars)
    }

    private fun choosePositionDrawingOrder() {
        compose.runOnIdle { runtime.drawings.chooseTool(com.unitrading.chart.drawing.DrawingTool.LONG_POSITION) }
        val at = pointAt(549_000)
        chart().performMouseInput { click(at) }
        compose.waitUntil(5_000) { runtime.drawings.selected?.tool == com.unitrading.chart.drawing.DrawingTool.LONG_POSITION }
        // Wait for the drawing to be painted, then click inside its entry line, away from the drag handle.
        val entry = pointAt(549_000) + Offset(24f, 0f)
        compose.waitUntil(5_000) { runtime.drawings.hitAt(entry, 4.8f, 7.2f) != null }
        chart().performMouseInput { moveTo(entry); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("drawing-menu-create-order").performScrollTo().performClick()
    }

    @Test fun positionDrawingAlwaysRequiresConfirmation() {
        render(skipConfirmation = true)
        choosePositionDrawingOrder()
        compose.onNodeWithTag("confirm-action").assertExists()
        assertTrue(broker.placed.isEmpty(), "A drawing must require confirmation even when skip-confirmation is enabled")
    }

    @Test fun orderRiskBlocksCreationFromPositionDrawing() {
        render(skipConfirmation = true)
        runBlocking { assertNull(runtime.accountRisk.configureBrackets(broker, "100", com.unitrading.app.AccountBrackets(loss = 100_000_000))) }
        choosePositionDrawingOrder()
        compose.onNodeWithTag("trade-notice").assertTextContains("不能从多头或空头仓位绘图创建挂单", substring = true)
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty(), "The order-risk mode must prevent creation")
    }

    @Test fun chartMenuReopensTheFloatingTicketAndPrefillsTheOrder() {
        render(skipConfirmation = true, panel = DesktopOrderMode.FLOATING)
        compose.onNodeWithTag("rail-order").performClick()
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        compose.onNodeWithTag("fullscreen-ticket-close").performClick()
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
        rightClick(549_000)
        item("BUY-LIMIT").performClick()
        compose.onNodeWithTag("order-popup").assertDoesNotExist()
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        compose.onNode(hasTestTag("order-side-BUY") and hasAnyAncestor(hasTestTag("desktop-order"))).assertIsSelected()
        compose.onNode(hasTestTag("order-kind-LIMIT") and hasAnyAncestor(hasTestTag("desktop-order"))).assertIsSelected()
        compose.onNode(hasTestTag("order-entry") and hasAnyAncestor(hasTestTag("desktop-order"))).assertTextContains("5490.00")
        assertTrue(broker.placed.isEmpty(), "Choosing a context-menu order must never submit it")
    }

    @Test fun priceAxisMarginEditorSetsTheRightGapWhenTheViewResets() {
        render()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithTag("axis-menu-margins").performClick()
        compose.onNodeWithTag("margin-right").performTextReplacement("17")
        compose.onNodeWithTag("margin-confirm").performClick()
        compose.waitUntil(5000) { runtime.chartPreferences.preferences.value.marginsFor("main")?.rightBars == 17 }
        compose.waitForIdle()
        rightClick(549_000)
        compose.onNodeWithTag("plot-reset").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(-17.0, chartState().getValue("offset").toDouble())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun desktopMenuOmitsCopyPriceAndResetsTheView() {
        render()
        chart().performMouseInput { moveTo(center); scroll(-3f) }
        compose.waitForIdle()
        assertTrue(chartState().getValue("bars").toDouble() < 80.0)
        rightClick(549_000)
        compose.onNodeWithTag("plot-copy-price").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(120.0, chartState().getValue("bars").toDouble())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun orderTicketIsPrefilledButDoesNotSubmit() {
        render(skipConfirmation = true)
        rightClick(549_000)
        compose.onNodeWithTag("plot-open-order").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("order-entry").assertTextContains("5490.00")
        assertTrue(broker.placed.isEmpty(), "opening the ticket never sends an order")
    }

    @Test fun desktopMenuOmitsTimeLockAndTableButKeepsObjectTree() {
        render()
        rightClick(549_000)
        compose.onNodeWithTag("plot-time-lock").assertDoesNotExist()
        compose.onNodeWithTag("plot-table").assertDoesNotExist()
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        compose.onNodeWithTag("chart-object-tree").assertExists()
    }

    @Test fun templateReplaceAndDeleteRequireExplicitConfirmationOnPhone() {
        val controller = com.unitrading.app.ChartTemplateController(MemorySnapshotStore())
        val old = com.unitrading.app.ChartTemplate("daily", emptyList(), com.unitrading.chart.PriceAxisSettings(left = true))
        runBlocking { assertTrue(controller.save(old)) }
        compose.setContent {
            TradingTheme {
                com.unitrading.chart.ChartTemplatesDialog(controller, emptyList(), old.axis.copy(left = false), {}, {}, phone = true)
            }
        }
        compose.onNodeWithTag("chart-template-name").performTextInput(" daily ")
        compose.onNodeWithTag("chart-template-save").performClick()
        compose.onNodeWithText("确认覆盖").assertExists()
        assertEquals(old, controller.templates.value.single())
        compose.onNodeWithTag("chart-template-save").performClick()
        compose.waitUntil(5_000) { !controller.templates.value.single().axis.left }
        compose.onNodeWithTag("chart-template-delete-daily").performScrollTo().performClick()
        compose.onNodeWithTag("chart-template-cancel-delete").performClick()
        assertEquals(1, controller.templates.value.size)
        compose.onNodeWithTag("chart-template-delete-daily").performClick()
        compose.onNodeWithTag("chart-template-confirm-delete").performClick()
        compose.waitUntil(5_000) { controller.templates.value.isEmpty() }
        compose.onNodeWithText("输入名称，保存当前图表配置").assertExists()
    }

    @Test fun templateIsSavedAndReopened() {
        render()
        rightClick(549_000)
        compose.onNodeWithTag("plot-templates").performScrollTo().performClick()
        compose.onNodeWithTag("chart-template-name").performTextInput("daily")
        compose.onNodeWithTag("chart-template-save").performClick()
        compose.waitUntil(5_000) { runtime.chartTemplates.templates.value.any { it.name == "daily" } }
        val savedAxis = runtime.chartTemplates.templates.value.single().axis
        runBlocking {
            runtime.chartPreferences.selectPriceAxis(savedAxis.copy(inverted = true))
            assertTrue(runtime.chartPreferences.savePriceAxis())
        }
        compose.waitForIdle()
        compose.onNodeWithTag("chart-template-apply-daily").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.priceAxis.value == savedAxis }
        assertEquals("daily", runtime.chartTemplates.templates.value.single().name)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun desktopMenuOmitsPasteButKeyboardPasteStillWorks() {
        render()
        compose.runOnIdle {
            runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 548_500.0))
            runtime.drawings.copySelected()
        }
        rightClick(549_000)
        compose.onNodeWithTag("plot-paste-drawing").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").performClick()
        val size = chart().fetchSemanticsNode().size
        chart().performMouseInput { click(Offset(size.width * .7f, size.height * .7f)) }
        chart().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        compose.waitForIdle()
        // Ctrl+V previews a copy. The next click on the plot commits its location.
        assertEquals(1, runtime.drawings.drawings.size)
        assertEquals(1, runtime.drawings.pasting.size)
        chart().performMouseInput { click(Offset(size.width * .6f, size.height * .35f)) }
        compose.waitForIdle()
        assertTrue(runtime.drawings.pasting.isEmpty())
        assertEquals(2, runtime.drawings.drawings.size)
        assertNotEquals(runtime.drawings.drawings[0].id, runtime.drawings.drawings[1].id)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun objectTreeHidesLocksAndRemovesDrawings() {
        render()
        compose.runOnIdle { runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 548_500.0)) }
        rightClick(549_000)
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        fun treeItem(label: String) = compose.onNode(hasContentDescription(label) and hasAnyAncestor(hasTestTag("chart-object-tree")))
        treeItem("隐藏").performClick()
        compose.waitForIdle()
        assertTrue(runtime.drawings.drawings.single().hidden)
        assertNull(runtime.drawings.selectedId, "A hidden drawing must not leave its editing toolbar selected")
        treeItem("锁定").performClick()
        compose.waitForIdle()
        assertTrue(runtime.drawings.drawings.single().locked)
        treeItem("删除").assertIsNotEnabled()
        treeItem("解锁").performClick()
        treeItem("删除").performClick()
        compose.waitForIdle()
        assertTrue(runtime.drawings.drawings.isEmpty())
    }

    @Test fun menuRemovesTheConfiguredIndicators() {
        render()
        runBlocking { assertTrue(runtime.indicators.apply(com.unitrading.app.IndicatorSettings(listOf(com.unitrading.chart.IndicatorConfig("ma", com.unitrading.chart.IndicatorKind.MA))))) }
        compose.waitForIdle()
        rightClick(549_000)
        compose.onNodeWithTag("plot-remove-indicators").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.indicators.settings.value.indicators.isEmpty() }
        rightClick(549_000)
        compose.onNodeWithTag("plot-undo-indicators").assertDoesNotExist()
        compose.onNodeWithTag("plot-undo-drawings").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").performClick()
        compose.onNodeWithTag("drawing-undo").performClick()
        compose.waitUntil(5_000) { runtime.indicators.settings.value.indicators.size == 1 }
        compose.onNodeWithTag("drawing-redo").performClick()
        compose.waitUntil(5_000) { runtime.indicators.settings.value.indicators.isEmpty() }
        val size = chart().fetchSemanticsNode().size
        chart().performMouseInput { click(Offset(size.width * .7f, size.height * .7f)) }
        chart().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Z) } }
        compose.waitUntil(5_000) { runtime.indicators.settings.value.indicators.size == 1 }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun objectTreeMovesIndicatorsAndDrawingsInClickOrder() {
        render()
        runBlocking { assertTrue(runtime.indicators.apply(com.unitrading.app.IndicatorSettings(listOf(com.unitrading.chart.IndicatorConfig("ma", com.unitrading.chart.IndicatorKind.MA))))) }
        compose.runOnIdle { runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 548_500.0)) }
        val id = runtime.drawings.drawings.single().id
        rightClick(549_000)
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        val drawing = "drawing:$id"
        val indicator = "indicator:ma"
        compose.onNodeWithTag("object-layer-menu-$drawing").performScrollTo().performClick()
        compose.onNodeWithTag("object-layer-front-$drawing").performClick()
        compose.waitUntil(5_000) { (runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)[drawing] ?: 0) > 0 }
        compose.onNodeWithTag("object-layer-menu-$indicator").performScrollTo().performClick()
        compose.onNodeWithTag("object-layer-front-$indicator").performClick()
        compose.waitUntil(5_000) {
            val ranks = runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)
            (ranks[indicator] ?: 0) > (ranks[drawing] ?: 0)
        }
        compose.onNodeWithTag("object-layer-menu-$drawing").performScrollTo().performClick()
        compose.onNodeWithTag("object-layer-back-$drawing").performClick()
        compose.waitUntil(5_000) { (runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)[drawing] ?: 0) < 0 }
        compose.onNode(hasContentDescription("关闭") and hasAnyAncestor(hasTestTag("chart-object-tree"))).performClick()
        rightClick(548_500)
        compose.onNodeWithTag("drawing-menu-order").performClick()
        compose.onNodeWithTag("drawing-menu-front").performClick()
        compose.waitUntil(5_000) {
            val ranks = runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)
            (ranks[drawing] ?: 0) > (ranks[indicator] ?: 0)
        }
        compose.runOnIdle { runtime.drawings.requestUndo() }
        compose.waitUntil(5_000) { (runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)[drawing] ?: 0) < 0 }
        compose.runOnIdle { runtime.drawings.requestRedo() }
        compose.waitUntil(5_000) {
            val ranks = runtime.objectLayersForChart("main").forSymbol(runtime.drawings.symbol)
            (ranks[drawing] ?: 0) > (ranks[indicator] ?: 0)
        }
    }

    @Test fun menuRemovesAndRestoresDrawings() {
        render()
        compose.runOnIdle { runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 548_500.0)) }
        rightClick(549_000)
        compose.onNodeWithTag("plot-remove-drawings").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(0, runtime.drawings.drawingCount())
        val size = chart().fetchSemanticsNode().size
        chart().performMouseInput { click(Offset(size.width * .7f, size.height * .7f)) }
        chart().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Z) } }
        compose.waitUntil(5_000) { runtime.drawings.drawingCount() == 1 }
        assertEquals(1, runtime.drawings.drawingCount())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun formerSellLimitKeyNeverPlacesAnOrderOrOpensConfirmation() {
        render()
        fun shortcut() {
            val at = pointAt(549_000)
            chart().performMouseInput { moveTo(at); press(); release() }
            chart().performKeyInput { withKeyDown(Key.AltLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.S) } } }
            compose.waitForIdle()
        }
        shortcut()
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
        runBlocking { assertTrue(runtime.tradingPreferences.setKeyboardTrading(true)) }
        compose.waitForIdle()
        shortcut()
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
        runBlocking { assertTrue(runtime.tradingPreferences.setSkipConfirmation(true)) }
        compose.waitForIdle()
        shortcut()
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
        rightClick(549_000)
        item("SELL-LIMIT").assertDoesNotExist()
        item("SELL-STOP").assertExists()
        compose.onNodeWithText("Alt + Shift + S", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("plot-stop-limit-unavailable").assertDoesNotExist()
        compose.onNodeWithText("止损限价单", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    private fun assertOrderReview(side: String, kind: String) {
        val review = hasAnyAncestor(hasTestTag("desktop-order-confirmation"))
        for (label in listOf("确认订单", "Tradovate Demo", "TESTZ6", side, kind, "1 张")) {
            compose.onNode(review and hasText(label)).assertExists()
        }
    }

    @Test fun theMenuOffersAMarketBuyAndSellWhereverItOpensAndTheyTakeNoPrice() {
        render()
        rightClick(549_000)
        item("BUY-MARKET").assertTextContains("买入市价 1 张")
        item("SELL-MARKET").assertTextContains("卖出市价 1 张").performClick()
        compose.waitForIdle()
        item("SELL-MARKET").assertDoesNotExist()
        compose.onNodeWithTag("order-side-SELL").assertIsSelected()
        compose.onNodeWithTag("order-kind-MARKET").assertIsSelected()
        assertTrue(broker.placed.isEmpty(), "Selecting a menu item only opens the order form")
        compose.onNodeWithTag("review-order").performClick()
        assertOrderReview("卖出", "市价")
        assertTrue(broker.placed.isEmpty(), "Nothing reaches the broker before the confirmation")
        compose.onNodeWithTag("confirm-action").performClick()
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.SELL, OrderKind.MARKET, 100), broker.placed.single(), "at the market, not at the clicked price")

        rightClick(551_000)
        item("BUY-MARKET").assertExists("over the market as well")
        item("SELL-MARKET").assertExists()
    }

    @Test fun aLongPressKeepsTheTouchMenu() {
        render(skipConfirmation = true)
        longPress(549_000)
        compose.onNodeWithTag("plot-reset").assertTextContains("重置视图")
        item("horizontal-line").assertDoesNotExist()
        item("BUY-MARKET").assertExists()
        item("SELL-STOP").assertExists()
        item("BUY-LIMIT").assertTextContains("买入限价 1 张 @ 5490.00")
        item("SELL-LIMIT").assertTextContains("卖出限价 1 张 @ 5490.00").performClick()
        compose.onNodeWithTag("order-entry").assertTextContains("5490.00")
        assertTrue(broker.placed.isEmpty(), "A long press cannot send an order")
        compose.onNodeWithTag("review-order").performClick()
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.SELL, OrderKind.LIMIT, 100, 549_000), broker.placed.single())
        assertTrue(runtime.drawings.drawings.isEmpty(), "the press that opened the menu drew nothing")
    }

    @Test fun aTapOrASlideOpensNoMenu() {
        render()
        val at = pointAt(549_000)
        chart().performTouchInput { click(at) }
        compose.waitForIdle()
        item("horizontal-line").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").assertDoesNotExist()
        chart().performTouchInput { swipe(at, at + Offset(120f, 0f), durationMillis = 1_000) }
        compose.waitForIdle()
        item("horizontal-line").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").assertDoesNotExist()
    }

    @Test fun aLongPressOnADrawingOpensTheDrawingsMenu() {
        render()
        compose.runOnIdle { runtime.drawings.addHorizontalLine(com.unitrading.chart.drawing.DrawingPoint(broker.time - 60_000, 551_000.0)) }
        compose.waitForIdle()
        // Unselected, as a fresh press on a phone finds it.
        compose.runOnIdle { runtime.drawings.escape() }
        // No mouse event was sent: the finger is the only pointer.
        longPress(551_000)
        compose.onNodeWithTag("drawing-menu-settings").assertExists()
        item("horizontal-line").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").assertDoesNotExist()
    }

    @Test fun theTouchMenuResetsTheTimeViewAndManualPriceAxis() {
        render()
        val size = chart().fetchSemanticsNode().size
        chart().performMouseInput { moveTo(Offset(size.width * .7f, size.height * .6f)); scroll(-3f) }
        chart().performMouseInput { moveTo(Offset(size.width - 10f, size.height * .3f)); scroll(4f) }
        compose.waitForIdle()
        assertTrue(chartState().getValue("bars").toDouble() < 80.0)
        assertEquals("false", chartState().getValue("auto"))
        chart().performTouchInput { longClick(Offset(size.width * .7f, size.height * .6f)) }
        compose.onNodeWithTag("plot-reset").assertTextContains("重置视图").performClick()
        compose.waitForIdle()
        assertEquals(120.0, chartState().getValue("bars").toDouble())
        assertEquals("true", chartState().getValue("auto"))
        item("horizontal-line").assertDoesNotExist()
        assertTrue(runtime.drawings.drawings.isEmpty())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun desktopContextMenuHasDistinctIconsWithoutRestoringRemovedItems() {
        render()
        rightClick(549_000)
        listOf("reset", "BUY-MARKET", "SELL-MARKET", "BUY-LIMIT", "SELL-STOP", "open-order", "objects", "templates", "remove-indicators", "remove-drawings", "settings")
            .forEach { compose.onNodeWithTag("plot-icon-$it", useUnmergedTree = true).assertExists() }
        listOf("plot-review-one", "plot-review-candles", "plot-review-day").forEach {
            compose.onNodeWithTag(it).assertDoesNotExist()
        }
        compose.onNodeWithTag("plot-copy-price").assertDoesNotExist()
        compose.onNodeWithTag("plot-paste-drawing").assertDoesNotExist()
        compose.onNodeWithTag("plot-time-lock").assertDoesNotExist()
        val file = File("../artifacts/desktop-order/context-menu.png").also { it.parentFile.mkdirs() }
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", file)
    }

    @Test fun desktopOrderReviewShowsLiveRefusalAndCancelNeverSends() {
        render()
        rightClick(549_000)
        item("BUY-LIMIT").performClick()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("desktop-order-confirmation").assertIsDisplayed()
        assertOrderReview("买入", "限价")
        compose.onNodeWithTag("confirm-action").assertIsEnabled()
        assertTrue(broker.placed.isEmpty())
        val folder = File("../artifacts/desktop-order").also { it.mkdirs() }
        compose.runOnIdle { runBlocking { runtime.theme.apply(com.unitrading.app.ThemeSettings(com.unitrading.app.ThemePreset.LIGHT)) } }
        compose.waitForIdle()
        ImageIO.write(compose.onNodeWithTag("desktop-order-confirmation").captureToImage().toAwtImage(), "png", File(folder, "confirm-valid.png"))
        compose.runOnIdle {
            broker.refusal = "券商拒绝：数量超过上限"
            broker.market.value = broker.market.value.copy(revision = broker.market.value.revision + 1)
        }
        compose.onNodeWithTag("confirm-error").assertTextEquals("券商拒绝：数量超过上限")
        compose.onNodeWithTag("confirm-action").assertIsNotEnabled()
        ImageIO.write(compose.onNodeWithTag("desktop-order-confirmation").captureToImage().toAwtImage(), "png", File(folder, "confirm-light.png"))
        compose.runOnIdle { runBlocking { runtime.theme.apply(com.unitrading.app.ThemeSettings(com.unitrading.app.ThemePreset.DARK)) } }
        compose.waitForIdle()
        ImageIO.write(compose.onNodeWithTag("desktop-order-confirmation").captureToImage().toAwtImage(), "png", File(folder, "confirm-dark.png"))
        compose.onNodeWithTag("cancel-order-review").performClick()
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty(), "Reviewing or cancelling an invalid order must never send it")
    }

    private fun clickDraftButton(hint: String) {
        val at = assertNotNull(chart().fetchSemanticsNode().config[OrderTagButtons][hint]).center
        chart().performMouseInput { click(at) }
        compose.waitForIdle()
    }

    @Test fun chartSettingsMenuOpensSameSettingsAsSidebarAndAxisButtonStaysUnchanged() {
        render()
        rightClick(549_000)
        compose.onNodeWithTag("plot-settings").assertTextContains("设置").performScrollTo().performClick()
        compose.onNodeWithTag("settings-page").assertIsDisplayed()
        compose.onNodeWithTag("close-settings").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("标签与线条", substring = true).assertExists()
        compose.onNodeWithTag("chart-settings-dialog").assertDoesNotExist()
    }

    @Test fun chartDraftQuantityAndConfirmation() {
        render()
        rightClick(549_000)
        item("BUY-LIMIT").performClick()
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        clickDraftButton("编辑下单数量")
        compose.onNodeWithTag("chart-draft-quantity").performTextReplacement("2")
        compose.onNodeWithContentDescription("关闭数量编辑").performClick()
        clickDraftButton("提交买入订单")
        compose.onNodeWithTag("confirm-action").assertExists()
        assertTrue(broker.placed.isEmpty())
        compose.onNodeWithTag("confirm-action").performClick()
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(200L, broker.placed.single().lotsHundredths)
    }

    @Test fun chartDraftInvalidQuantityIsNotAppliedAndScrollChangesQuantity() {
        render(skipConfirmation = true)
        rightClick(549_000)
        item("BUY-LIMIT").performClick()
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        clickDraftButton("编辑下单数量")
        val input = compose.onNodeWithTag("chart-draft-quantity")
        input.performTextReplacement("2")
        compose.onNodeWithTag("chart-quantity-down").performClick()
        input.assertTextContains("1")
        compose.onNodeWithTag("chart-quantity-up").performClick()
        input.assertTextContains("2")
        assertTrue(broker.placed.isEmpty())
        input.performTextReplacement("0")
        compose.onNodeWithText("请输入大于零且符合合约步长的数量").assertExists()
        input.performTextReplacement("1")
        input.performMouseInput { moveTo(center); scroll(-1f) }
        input.assertTextContains("2")
        compose.onNodeWithContentDescription("关闭数量编辑").performClick()
        clickDraftButton("提交买入订单")
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(200L, broker.placed.single().lotsHundredths)
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
    }

    @Test fun atTheLastPriceOnlyMarketsRemainWithinTheSpread() {
        render()
        compose.onNodeWithTag("fullscreen-ticket-close").performClick()
        compose.onNodeWithTag("desktop-order").assertDoesNotExist()
        assertFalse("拖动设置止损" in chart().fetchSemanticsNode().config[OrderTagButtons])
        val quote = Quote(549_975, 550_025, broker.time, lastTrade = 550_000)
        compose.runOnIdle { broker.market.value = broker.market.value.copy(quotes = mapOf(broker.spec.symbol to quote)) }
        compose.waitForIdle()
        rightClick(550_000)
        for (side in listOf("BUY", "SELL")) {
            item("$side-MARKET").assertExists()
            item("$side-LIMIT").assertDoesNotExist()
            item("$side-STOP").assertDoesNotExist()
        }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun belowTheBidOnlyBuyLimitIsListedAndTheFullTicketStillAllowsManualChanges() {
        render()
        rightClick(549_000)
        val folder = File("../artifacts").also { it.mkdirs() }
        ImageIO.write(compose.onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(folder, "chart-context-menu-chart.png"))
        ImageIO.write(compose.onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(folder, "chart-context-menu.png"))
        item("BUY-STOP").assertDoesNotExist()
        item("SELL-STOP").assertTextContains("卖出突破 1 张 @ 5490.00")
        item("SELL-LIMIT").assertDoesNotExist()
        item("BUY-LIMIT").assertTextContains("买入限价 1 张 @ 5490.00").performClick()
        compose.onNodeWithTag("order-side-BUY").assertIsSelected()
        compose.onNodeWithTag("order-side-SELL").performClick()
        compose.onNodeWithTag("order-side-SELL").assertIsSelected()
        compose.onNodeWithTag("order-kind-LIMIT").assertIsSelected()
        compose.onNodeWithTag("order-entry").assertTextContains("5490.00")
        assertTrue(broker.placed.isEmpty(), "A menu selection cannot send an order")
        compose.onNodeWithTag("review-order").performClick()
        assertOrderReview("卖出", "限价")
        compose.onNodeWithTag("confirm-warning").assertTextEquals(MARKETABLE_LIMIT_WARNING)
        assertTrue(broker.placed.isEmpty(), "Nothing reaches the broker before the confirmation")
        compose.onNodeWithTag("confirm-action").assertIsEnabled().performClick()
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.SELL, OrderKind.LIMIT, 100, 549_000), broker.placed.single(), "the exact limit, not a market order or the current bid")
        assertTrue(runtime.drawings.drawings.isEmpty())
    }

    @Test fun aboveTheAskOnlySellLimitIsOfferedAndABuyStopStillUsesThePanelQuantity() {
        render(skipConfirmation = true)
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        compose.onNodeWithTag("order-quantity").performTextReplacement("3")
        compose.waitForIdle()
        rightClick(551_000)
        item("SELL-STOP").assertDoesNotExist()
        item("BUY-LIMIT").assertDoesNotExist()
        item("SELL-LIMIT").assertTextContains("卖出限价 3 张 @ 5510.00")
        item("BUY-STOP").assertTextContains("买入突破 3 张 @ 5510.00").performClick()
        compose.onNodeWithTag("order-entry").assertTextContains("5510.00")
        assertTrue(broker.placed.isEmpty(), "Skipping confirmation does not submit from the context menu")
        compose.onNodeWithTag("review-order").performClick()
        compose.waitUntil(5000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.BUY, OrderKind.STOP, 300, 551_000), broker.placed.single())
        compose.onNodeWithTag("confirm-action").assertDoesNotExist()
    }

    @Test fun anOrderTheBrokerRefusesNeverGoesOutEvenWithConfirmationsSkipped() {
        render(skipConfirmation = true)
        broker.refusal = "突破入场方向或距离无效"
        rightClick(549_000)
        item("SELL-STOP").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun aQuantityThatDoesNotParseLeavesTheLabelsWithoutItAndStopsTheOrder() {
        render(skipConfirmation = true)
        compose.onNodeWithTag("desktop-order").assertIsDisplayed()
        compose.onNodeWithTag("order-quantity").performTextReplacement("")
        compose.waitForIdle()
        rightClick(549_000)
        item("BUY-LIMIT").assertTextContains("买入限价 @ 5490.00").performClick()
        compose.waitForIdle()
        assertEquals("", compose.onNodeWithTag("order-quantity").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun withoutAQuoteTheDesktopMenuKeepsChartActions() {
        render()
        compose.runOnIdle { broker.market.value = broker.market.value.copy(quotes = emptyMap(), revision = 1) }
        compose.waitForIdle()
        rightClick(549_000)
        item("horizontal-line").assertDoesNotExist()
        compose.onNodeWithTag("plot-reset").assertExists()
        for (name in listOf("BUY-MARKET", "SELL-MARKET", "BUY-LIMIT", "SELL-LIMIT", "BUY-STOP", "SELL-STOP")) item(name).assertDoesNotExist()
    }
}
