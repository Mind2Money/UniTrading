package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.drawing.DrawingTool
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class AlertCenterUiTest {
    @get:Rule val compose = createComposeRule()
    private val broker = OfflineOrderBroker()
    private val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
    private fun show() {
        runBlocking { runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) { TradingScreen(runtime) } }
        compose.waitForIdle()
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun tap(tag: String) = node(tag).performClick()
    private fun list() = runtime.alerts.book.value.rules
    private fun waitForRule() {
        compose.waitUntil(5_000) { list().size == 1 }
        compose.waitForIdle()
    }

    @Test fun monitoringAndDeliveryWarningsCanBeDismissedWithoutClearingAPriceAlert() {
        show()
        compose.runOnIdle {
            runtime.alerts.popup.value = AlertEnvelope("live", "MNQ", "26600", "MNQ", 0, "26600", "UP", 60)
            runtime.alerts.monitorNotice.value = MonitorNotice(listOf(MonitorChange("feed", "MNQ", "行情已断开", false)), 123)
            runtime.alerts.deliveryFailure.value = AlertDeliveryFailure("live", "MNQ", AlertChannel.EMAIL, "发送结果未知")
        }
        node("alert-monitor-notice").assertTextContains("行情已断开", substring = true)
        node("alert-delivery-notice").assertTextContains("发送结果未知", substring = true)
        tap("dismiss-alert-monitor-notice")
        node("alert-monitor-notice").assertDoesNotExist()
        node("alert-delivery-notice").assertExists()
        tap("dismiss-alert-delivery-notice")
        node("alert-notice").assertTextEquals("26600")
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun emptyAlertsUseOneCreateButtonAndOnlyOpenAnEditor() {
        show()
        tap("open-alerts")
        compose.onAllNodesWithTag("alert-new").assertCountEquals(1)
        node("alert-new").assertIsDisplayed().assertTextContains("创建警报", substring = true).performClick()
        node("alert-schedule-always").assertIsSelected()
        assertTrue(list().isEmpty())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun customScheduleValidatesAndSurvivesEditingAndChannelSettings() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-schedule-always").assertIsSelected()
        node("alert-schedule-custom").performScrollTo().performClick()
        node("alert-schedule-start").performScrollTo().performTextReplacement("22:00")
        node("alert-schedule-end").performTextReplacement("22:00")
        tap("alert-save")
        node("alert-error").assertExists()
        assertTrue(list().isEmpty())
        node("alert-schedule-end").performScrollTo().performTextReplacement("0130")
        node("alert-days-all").performScrollTo().performClick()
        node("alert-day-7").performScrollTo().assertIsDisplayed().assertIsOn().performClick()
        node("alert-day-7").assertIsOff()
        node("alert-schedule-zone").performScrollTo().performClick()
        node("alert-schedule-zone-CHICAGO").performScrollTo().performClick()
        node("alert-configure").performScrollTo().performClick()
        tap("channels-cancel")
        node("alert-schedule-start").assertTextEquals("22:00")
        tap("alert-save")
        waitForRule()
        val saved = list().single()
        assertEquals(AlertSchedule(ChartTimeZone.CHICAGO, (1..6).toSet(), 1320, 90), saved.schedule)
        node("alert-edit-${saved.id}").performScrollTo().performClick()
        node("alert-schedule-end").assertTextEquals("01:30")
        node("alert-schedule-always").performScrollTo().performClick()
        node("alert-schedule-end").assertDoesNotExist()
        tap("alert-save")
        compose.waitUntil(5_000) { list().single().schedule == null }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun limitStopsNewAndDuplicateButAllowsEditing() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-price").performTextReplacement("5501.00")
        tap("alert-save")
        waitForRule()
        val first = list().single()
        runBlocking { repeat(29) { assertTrue(runtime.alerts.save(first.fresh())) } }
        compose.waitForIdle()
        compose.onNodeWithText("30/30").assertExists()
        val id = list().first().id
        tap("alert-new")
        node("alert-save").assertIsNotEnabled()
        node("alert-error").assertExists()
        tap("alert-cancel")
        node("alert-duplicate-$id").performScrollTo().performClick()
        node("alert-save").assertIsNotEnabled()
        tap("alert-cancel")
        node("alert-edit-$id").performScrollTo().performClick()
        node("alert-save").assertIsEnabled()
    }

    @Test fun chartEyeHidesOnlyAlertMarksAndLeavesTheRuleArmed() {
        val rule = AlertRule("eye", broker.descriptor.id, broker.spec.symbol, 2, 25, Timeframe.M1,
            "Price", AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
        runBlocking { assertTrue(runtime.alerts.save(rule)) }
        show()
        val saved = list().single()
        node("chart-alert-550100").assertExists()
        fun toggle() {
            node("drawing-hide-menu").performScrollTo().performClick()
            tap("drawing-hide-alerts")
            compose.waitForIdle()
        }
        toggle()
        node("chart-alert-550100").assertDoesNotExist()
        assertTrue(runtime.alerts.book.value.hiddenChartIds.isEmpty())
        assertEquals(saved, list().single())
        assertTrue(list().single().enabled)
        toggle()
        node("chart-alert-550100").assertExists()
    }

    @Test fun desktopEyeOnlyHidesItsOwnRuleAndKeepsBothArmed() {
        val first = AlertRule("low", broker.descriptor.id, broker.spec.symbol, 2, 25, Timeframe.M1,
            "First level", AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
        val second = first.copy(id = "high", name = "Second level", price = 551500)
        runBlocking {
            assertTrue(runtime.alerts.save(first))
            assertTrue(runtime.alerts.save(second))
        }
        show()
        node("chart-alert-550100").assertExists()
        node("chart-alert-551500").assertExists()
        tap("open-alerts")
        node("alert-chart-visibility").assertDoesNotExist()
        tap("alert-chart-visibility-low")
        compose.waitUntil(5_000) { runtime.alerts.book.value.hiddenChartIds == setOf("low") }
        node("chart-alert-550100").assertDoesNotExist()
        node("chart-alert-551500").assertExists()
        assertEquals(2, list().count { it.enabled })
        tap("alert-chart-visibility-low")
        compose.waitUntil(5_000) { runtime.alerts.book.value.hiddenChartIds.isEmpty() }
        node("chart-alert-550100").assertExists()
        node("chart-alert-551500").assertExists()
    }

    @Test fun desktopAlertsToggleInPlaceAndRestorePreviousPanel() {
        show()
        tap("rail-analytics")
        node("desktop-analytics").assertIsDisplayed()
        tap("open-alerts")
        node("desktop-alerts").assertIsDisplayed()
        node("desktop-analytics").assertDoesNotExist()
        node("desktop-chart").assertIsDisplayed()
        node("alert-list").assertIsSelected()
        tap("alert-history")
        node("alert-history").assertIsSelected()
        node("alert-clear").assertDoesNotExist()
        tap("open-alerts")
        node("desktop-alerts").assertDoesNotExist()
        node("desktop-analytics").assertIsDisplayed()
        tap("open-alerts")
        tap("rail-market")
        node("desktop-market").assertIsDisplayed()
        node("desktop-alerts").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun fullscreenBellOpensTheLogOnTheRight() {
        show()
        node("chart-fullscreen").performScrollTo().performClick()
        node("fullscreen-chart-workspace").assertIsDisplayed()
        node("open-alerts").performScrollTo().performClick()
        node("desktop-alerts").assertIsDisplayed()
        tap("alert-history")
        node("alert-history").assertIsSelected()
        tap("alert-close")
        node("desktop-alerts").assertDoesNotExist()
        node("fullscreen-chart-workspace").assertIsDisplayed()
    }

    @Test fun createFirePauseEditAndDelete() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-name").performTextReplacement("Breakout")
        node("alert-price").performTextReplacement("5501.01")
        tap("alert-save")
        node("alert-error").assertExists()
        assertTrue(list().isEmpty())
        node("alert-price").performTextReplacement("5501.00")
        node("alert-channel-SOUND").performScrollTo().performClick()
        tap("alert-save")
        waitForRule()
        val id = list().single().id
        assertEquals(550100L, list().single().price)
        assertEquals(setOf(AlertChannel.POPUP), list().single().channels)
        compose.waitUntil(5_000) { runtime.alerts.status.value[id] == "监控中" }
        tap("alert-close")
        node("chart-alert-550100").assertIsDisplayed().assertTextContains("5501.00")
        compose.runOnIdle {
            broker.market.value = broker.market.value.copy(quotes = mapOf("TESTZ6" to Quote(550125, 550150, broker.time + 1)))
        }
        compose.waitUntil(5_000) { runtime.alerts.popup.value != null }
        node("alert-notice").assertExists()
        assertFalse(list().single().enabled)
        node("chart-alert-550100").assertDoesNotExist()
        tap("open-alerts")
        node("alert-notice").assertIsDisplayed()
        tap("alert-history")
        compose.onNode(hasText("Breakout") and hasAnyAncestor(hasTestTag("alert-events"))).assertIsDisplayed()
        tap("dismiss-alert-notice")
        val event = runtime.alerts.book.value.history.single()
        compose.onNodeWithText(alertTime(event.time).substringBefore(' ')).assertIsDisplayed()
        tap("alert-event-${event.id}")
        tap("alert-search-toggle")
        node("alert-search").performTextReplacement("no-such-title")
        node("alert-event-${event.id}").assertDoesNotExist()
        node("alert-clear").assertDoesNotExist()
        node("alert-search").performTextReplacement("breakout")
        node("alert-event-${event.id}").assertIsDisplayed()
        tap("alert-list")
        node("alert-search").assertDoesNotExist()
        tap("alert-search-toggle")
        node("alert-search").performTextReplacement("TEST")
        node("alert-rule-$id").assertIsDisplayed()
        tap("alert-history")
        node("alert-search").assertTextContains("breakout")
        tap("alert-search-toggle")
        tap("alert-clear")
        assertEquals(1, runtime.alerts.book.value.history.size)
        tap("alert-confirm-remove")
        compose.waitUntil(5_000) { runtime.alerts.book.value.history.isEmpty() }
        tap("alert-list")
        tap("alert-toggle-$id")
        compose.waitUntil(5_000) { list().single().enabled }
        tap("alert-toggle-$id")
        compose.waitUntil(5_000) { !list().single().enabled }
        tap("alert-edit-$id")
        node("alert-price").performTextReplacement("5502.00")
        tap("alert-save")
        compose.waitUntil(5_000) { list().single().price == 550200L }
        tap("alert-delete-$id")
        tap("alert-confirm-remove")
        compose.waitUntil(5_000) { list().isEmpty() }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun chartLabelFollowsTheSymbolAndEditsTheExistingAlert() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-price").performTextReplacement("5501.00")
        tap("alert-save")
        waitForRule()
        val id = list().single().id
        tap("alert-close")
        node("chart-alert-550100").assertIsDisplayed()
        tap("interval-inline-1")
        node("chart-alert-550100").assertIsDisplayed()
        tap("chart-symbol")
        tap("symbol-option-OTHRZ6")
        node("chart-alert-550100").assertDoesNotExist()
        tap("chart-symbol")
        tap("symbol-option-TESTZ6")
        node("chart-alert-550100").assertIsDisplayed().performClick()
        node("alert-price").assertTextEquals("5501.00").performTextReplacement("5502.00")
        tap("alert-save")
        compose.waitUntil(5_000) { list().single().price == 550200L }
        tap("alert-close")
        node("chart-alert-550100").assertDoesNotExist()
        node("chart-alert-550200").assertIsDisplayed()
        assertEquals(id, list().single().id)
        runBlocking { runtime.alerts.toggle(id) }
        node("chart-alert-550200").assertDoesNotExist()
        runBlocking { runtime.alerts.toggle(id) }
        node("chart-alert-550200").assertIsDisplayed()
        runBlocking { runtime.alerts.delete(id) }
        node("chart-alert-550200").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun eachSplitPaneUsesItsOwnInstrumentAndInterval() {
        show()
        val rule = AlertEntry(broker.descriptor.id, "main", broker.spec, Timeframe.M1,
            null, 550100L).newRule()
        runBlocking { assertTrue(runtime.alerts.save(rule)) }
        node("chart-layout-menu").performScrollTo().performClick()
        tap("chart-layout-TWO_COLUMNS")
        val right = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("split-cell-split1")))
        right.performMouseInput { click() }
        fun choose(symbol: String) {
            tap("chart-symbol")
            tap("symbol-option-$symbol")
        }
        choose("OTHRZ6")
        val marker = hasTestTag("chart-alert-550100")
        compose.onNode(marker and hasAnyAncestor(hasTestTag("split-cell-main"))).assertIsDisplayed()
        compose.onNode(marker and hasAnyAncestor(hasTestTag("split-cell-split1"))).assertDoesNotExist()
        choose("TESTZ6")
        tap("interval-inline-15")
        compose.onAllNodes(marker).assertCountEquals(2)
        assertEquals(Timeframe.M1, list().single().frame)
        runBlocking { assertTrue(runtime.alerts.save(rule.copy(expires = alertNow() - 1))) }
        compose.onAllNodes(marker).assertCountEquals(0)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun legendCopiesNamedPineSignalBeforeChartIndicatorIsRemoved() {
        val config = IndicatorConfig("named", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Levels", overlay=true)
            plot(close)
            alertcondition(close > 5550, "Upper", "High {{close}}")
            alertcondition(close < 5450, "Lower", "Low {{close}}")
        """.trimIndent())
        runBlocking { assertTrue(runtime.indicators.apply(IndicatorSettings(listOf(config)))) }
        show()
        node("indicator-row-named").performMouseInput { moveTo(center) }
        compose.waitUntil(8000) {
            compose.onAllNodes(hasTestTag("indicator-row-alert-named") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        tap("indicator-row-alert-named")
        tap("alert-pine")
        tap("alert-pine-1")
        node("alert-message").assertTextEquals("Low {{close}}")
        tap("alert-save")
        waitForRule()
        tap("alert-close")
        runBlocking { assertTrue(runtime.indicators.apply(IndicatorSettings(emptyList()))) }
        assertEquals("Lower", list().single().signal?.pineTitle)
        assertEquals(config.pineSource, list().single().signal?.config?.pineSource)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun oneShotLeavesOnlyTheLogAndNoHistoryBell() {
        val rule = AlertRule("history", broker.descriptor.id, broker.spec.symbol, 2, 25, Timeframe.M1,
            "Trigger detail", AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
        runBlocking { assertTrue(runtime.alerts.save(rule)) }
        show()
        compose.waitUntil(5000) { runtime.alerts.status.value[rule.id] == "监控中" }
        broker.market.value = broker.market.value.copy(quotes = mapOf(rule.symbol to Quote(550125, 550150, broker.time + 1)))
        compose.waitUntil(5000) { runtime.alerts.book.value.history.isNotEmpty() }
        node("chart-alert-550100").assertDoesNotExist()
        val event = runtime.alerts.book.value.history.single()
        node("alert-hit-${event.id}").assertDoesNotExist()
        tap("dismiss-alert-notice")
        tap("open-alerts")
        tap("alert-history")
        node("alert-event-${event.id}").assertIsDisplayed().performClick()
        compose.onNodeWithTag("alert-log-price-${event.id}", useUnmergedTree = true)
            .assertIsDisplayed().assertTextContains("5501.25", substring = true)
        val logged = runtime.alerts.book.value.history.single()
        assertEquals(event.id, logged.id)
        assertEquals(event.price, logged.price)
        assertEquals(event.message, logged.message)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun singleConditionTemplateAndDuplicateRequireReview() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-price").performTextReplacement("5501.00")
        node("alert-add-clause").assertDoesNotExist()
        node("alert-logic-ANY").assertDoesNotExist()
        tap("alert-frame")
        node("alert-frame-${Timeframe.M15}").performScrollTo().performClick()
        tap("alert-save")
        waitForRule()
        val source = list().single()
        assertEquals(Timeframe.M15, source.frame)
        assertEquals(550100L, source.price)
        node("alert-health-${source.id}").performScrollTo().performClick()
        compose.onNodeWithText("最后行情", substring = true).assertExists()
        node("alert-preset-${source.id}").performScrollTo().performClick()
        compose.waitUntil(5000) { runtime.alerts.book.value.templates.size == 1 }
        val template = runtime.alerts.book.value.templates.single()
        tap("alert-open-templates")
        tap("template-use-${template.id}")
        node("alert-price").assertTextEquals("5501.00")
        node("alert-add-clause").assertDoesNotExist()
        assertEquals(1, list().size)
        tap("alert-cancel")
        node("alert-duplicate-${source.id}").performScrollTo().performClick()
        node("alert-price").assertTextEquals("5501.00")
        node("alert-add-clause").assertDoesNotExist()
        tap("alert-save")
        compose.waitUntil(5000) { list().size == 2 }
        assertNotEquals(source.id, list().first().id)
        assertEquals(source.frame, list().first().frame)
        assertEquals(source.price, list().first().price)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun newIndicatorAlertOffersCustomPineWithoutASeparateGapTab() {
        val config = IndicatorConfig("custom", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Signal assistant", overlay=true)
            tf = input.string("60", "Source")
            [prior, limit] = request.security(syminfo.tickerid, tf, [time[1], high[1]], lookahead=barmerge.lookahead_on)
            if close > limit
                alert("New signal", alert.freq_once_per_bar)
        """.trimIndent())
        runBlocking { assertTrue(runtime.indicators.apply(IndicatorSettings(listOf(config)))) }
        show()
        node("indicator-row-custom").performMouseInput { moveTo(center) }
        node("indicator-row-alert-custom").assertIsEnabled()
        tap("open-alerts")
        tap("alert-new")
        node("alert-type-0").assertExists()
        node("alert-type-2").assertDoesNotExist()
        tap("alert-type-1")
        tap("alert-kind")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("alert-kind-pine-0").fetchSemanticsNodes().isNotEmpty() }
        tap("alert-kind-pine-0")
        node("alert-pine").assertExists()
        tap("alert-save")
        waitForRule()
        val rule = list().single()
        assertEquals(config, rule.signal?.config)
        assertTrue(rule.signal?.dynamic == true)
        assertEquals(AlertFrequency.EVERY, rule.frequency)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun dynamicPineIsAvailableFromLegendWithoutANamedCondition() {
        val config = IndicatorConfig("calls", IndicatorKind.PINE, pineSource = """
            //@version=6
            indicator("Messages", overlay=true)
            plot(close)
            if close > 6000
                alert("Quote " + str.tostring(close), alert.freq_once_per_bar)
        """.trimIndent())
        runBlocking { assertTrue(runtime.indicators.apply(IndicatorSettings(listOf(config)))) }
        show()
        node("indicator-row-calls").performMouseInput { moveTo(center) }
        node("indicator-row-alert-calls").assertIsEnabled().performClick()
        node("alert-pine").assertExists()
        tap("alert-save")
        waitForRule()
        assertTrue(list().single().signal?.dynamic == true)
        assertEquals(AlertFrequency.EVERY, list().single().frequency)
        assertTrue(runtime.alerts.book.value.history.isEmpty())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun indicatorFormStoresInputsWithoutCreatingAPriceLine() {
        show()
        tap("open-alerts")
        tap("alert-new")
        tap("alert-type-1")
        tap("alert-kind")
        tap("alert-kind-RSI")
        node("alert-param-RSI-period").performTextReplacement("12")
        node("alert-threshold-RSI").performTextReplacement("")
        tap("alert-save")
        node("alert-error").assertExists()
        node("alert-threshold-RSI").performTextReplacement("30")
        tap("alert-condition")
        tap("alert-condition-DOWN")
        tap("alert-save")
        waitForRule()
        val rule = list().single()
        assertEquals(AlertCondition.DOWN, rule.condition)
        assertEquals(30.0, rule.signal?.level)
        assertEquals(12.0, rule.signal?.config?.param("period"))
        assertEquals(AlertFrequency.BAR, rule.frequency)
        tap("alert-close")
        node("chart-alert-${rule.price}").assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun markerDragConfirmsTickPriceAndLongPressPausesWithoutTrading() {
        val rule = AlertRule("drag", broker.descriptor.id, broker.spec.symbol, 2, 25, Timeframe.M1,
            "Reminder", AlertCondition.UP, 550000)
        runBlocking { assertTrue(runtime.alerts.save(rule)) }
        show()
        node("chart-alert-550000").performTouchInput { swipe(center, center + Offset(0f, -52f), 350) }
        assertEquals(550000L, list().single().price)
        node("alert-old-price").assertTextEquals("5500.00")
        node("alert-new-price").assertIsDisplayed()
        node("alert-review-name").assertTextContains("Reminder", substring = true)
        tap("alert-move-confirm")
        compose.waitUntil(5000) { list().single().price != rule.price }
        val changed = list().single().price
        assertEquals(0L, changed % rule.tick)
        assertTrue(changed > rule.price)
        node("chart-alert-$changed").performTouchInput { longClick() }
        tap("chart-alert-pause-drag")
        compose.waitUntil(5000) { !list().single().enabled }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun priceStepsAndMessageSurviveChannelConfiguration() {
        show()
        tap("open-alerts")
        tap("alert-new")
        node("alert-price").performTextReplacement("5500.00")
        tap("alert-price-plus")
        node("alert-price").assertTextEquals("5500.25")
        tap("alert-price-minus")
        node("alert-price").assertTextEquals("5500.00")
        tap("alert-tokens")
        tap("alert-token-ticker")
        node("alert-message").assertTextEquals("{{ticker}}")
        tap("alert-channel-TELEGRAM")
        tap("alert-configure")
        node("channel-bot").assertExists()
        tap("channels-cancel")
        node("alert-channel-TELEGRAM").assertIsOn()
        node("alert-message").assertTextEquals("{{ticker}}")
        node("alert-price").assertTextEquals("5500.00")
        node("alert-save").assertIsDisplayed()
        assertTrue(list().isEmpty())
    }

    @Test fun chartAndDrawingMenusUseTheRightTarget() {
        show()
        val chart = node("trading-chart")
        val size = chart.fetchSemanticsNode().size
        fun click(x: Float, y: Float, button: MouseButton = MouseButton.Primary) {
            chart.performMouseInput { moveTo(Offset(size.width * x, size.height * y)); press(button); release(button) }
            compose.waitForIdle()
        }
        click(.65f, .47f, MouseButton.Secondary)
        tap("plot-menu-alert")
        node("alert-price").assertExists()
        tap("alert-cancel")
        tap("alert-close")
        compose.runOnIdle { runtime.drawings.chooseTool(DrawingTool.HORIZONTAL_LINE) }
        click(.42f, .62f)
        val line = compose.runOnIdle { runtime.drawings.drawings.single() }
        click(.63f, .62f, MouseButton.Secondary)
        tap("drawing-menu-alert")
        node("alert-price").assertDoesNotExist()
        tap("alert-save")
        waitForRule()
        assertEquals(line.id, list().single().drawing?.id)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun channelEditorHasAllDestinationsAndRejectsHttpWithoutSending() {
        show()
        tap("open-alerts")
        tap("alert-settings")
        node("channel-smtp-host").assertExists()
        for (channel in listOf("TELEGRAM", "NTFY", "SYSTEM", "WEBHOOK")) {
            if (compose.onAllNodesWithTag("channel-type").fetchSemanticsNodes().isNotEmpty()) tap("channel-type")
            tap("channel-type-$channel")
        }
        node("channel-webhook").performTextReplacement("http://invalid.example")
        node("channel-test").performScrollTo().performClick()
        compose.onNodeWithText("请检查渠道配置").assertExists()
        assertTrue(broker.placed.isEmpty())
    }
}
