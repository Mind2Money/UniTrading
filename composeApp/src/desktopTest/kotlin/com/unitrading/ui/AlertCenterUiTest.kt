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
        tap("dismiss-alert-notice")
        tap("open-alerts")
        tap("alert-history")
        compose.onNodeWithText("Breakout").assertExists()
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
