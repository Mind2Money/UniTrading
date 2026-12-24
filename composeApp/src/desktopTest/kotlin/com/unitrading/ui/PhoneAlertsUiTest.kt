package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneAlertsUiTest {
    private fun phone(platform: ChartPlatform, width: Int, height: Int,
        verify: suspend DesktopComposeUiTest.(TradingRuntime, OfflineOrderBroker) -> Unit
    ) = runDesktopComposeUiTest(width = width, height = height) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply {
            paused.value = true
            theme.settings.value = ThemeSettings(preset = ThemePreset.LIGHT)
        }
        val rule = AlertRule("phone", broker.descriptor.id, broker.spec.symbol, 2, 25, Timeframe.M1,
            "开盘区间突破", AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
        runBlocking { assertTrue(runtime.alerts.save(rule)) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
            }
        }
        waitForIdle()
        if (width > height) onNodeWithTag("expand-chart-accounts").performClick()
        onNodeWithTag("open-alerts").performClick()
        waitForIdle()
        verify(runtime, broker)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun hidingChartMarkersStillTriggersAndRecordsTheAlert() = phone(ChartPlatform.ANDROID, 390, 844) { runtime, broker ->
        fun tap(tag: String) = onNodeWithTag(tag).performClick()
        fun drag(distance: Float) {
            onNodeWithTag("phone-alert-handle").performTouchInput {
                down(center)
                moveBy(Offset(0f, distance / 2))
                moveBy(Offset(0f, distance / 2))
                up()
            }
            waitForIdle()
        }
        val panel = onNodeWithTag("phone-alert-sheet")
        val normal = panel.fetchSemanticsNode().boundsInRoot.height
        assertTrue(normal in 515f..550f)
        drag(-140f)
        assertTrue(panel.fetchSemanticsNode().boundsInRoot.height > 760f)
        drag(140f)
        assertEquals(normal, panel.fetchSemanticsNode().boundsInRoot.height, 2f)
        tap("alert-chart-visibility-phone")
        waitUntil(timeoutMillis = 5_000) { "phone" in runtime.alerts.book.value.hiddenChartIds }
        drag(140f)
        panel.assertDoesNotExist()
        onNodeWithTag("chart-alert-550100").assertDoesNotExist()
        assertTrue(runtime.alerts.book.value.rules.single().enabled)
        waitUntil(timeoutMillis = 5_000) { runtime.alerts.status.value["phone"] == "监控中" }
        runOnIdle {
            broker.market.value = broker.market.value.copy(quotes = mapOf("TESTZ6" to Quote(550125, 550150, broker.time + 1)))
        }
        waitUntil(timeoutMillis = 5_000) { runtime.alerts.popup.value != null }
        val event = runtime.alerts.book.value.history.single()
        tap("dismiss-alert-notice")
        onNodeWithTag("alert-hit-${event.id}").assertDoesNotExist()
        tap("open-alerts")
        tap("alert-history")
        onNodeWithTag("alert-event-${event.id}").assertIsDisplayed().performClick()
        tap("alert-list")
        tap("alert-chart-visibility-phone")
        waitUntil(timeoutMillis = 5_000) { "phone" !in runtime.alerts.book.value.hiddenChartIds }
        tap("alert-close")
        onNodeWithTag("alert-hit-${event.id}").assertDoesNotExist()
        // Delivery status and retry counters can change while the panel is open.
        val logged = runtime.alerts.book.value.history.single()
        assertEquals(event.id, logged.id)
        assertEquals(event.price, logged.price)
        assertEquals(event.message, logged.message)
    }

    @Test fun smallPhoneExpandsOneRuleAndPreservesTheEditor() = phone(ChartPlatform.IOS, 320, 640) { runtime, _ ->
        fun tap(tag: String) = onNodeWithTag(tag).assertIsDisplayed().performClick()
        onNodeWithTag("alert-edit-phone").assertDoesNotExist()
        tap("alert-rule-phone")
        tap("alert-edit-phone")
        onNodeWithTag("alert-price").assertTextEquals("5501.00")
        tap("alert-cancel")
        tap("alert-toggle-phone")
        waitUntil(timeoutMillis = 5_000) { !runtime.alerts.book.value.rules.single().enabled }
        tap("alert-delete-phone")
        assertEquals(1, runtime.alerts.book.value.rules.size)
        tap("alert-confirm-remove")
        waitUntil(timeoutMillis = 5_000) { runtime.alerts.book.value.rules.isEmpty() }
        tap("alert-new")
        onNodeWithTag("alert-editor").assertIsDisplayed()
    }

    @Test fun landscapeSearchAndTabsRemainReachable() = phone(ChartPlatform.ANDROID, 780, 360) { _, _ ->
        onNodeWithTag("alert-search-toggle").performClick()
        onNodeWithTag("alert-search").performTextReplacement("TEST")
        onNodeWithTag("alert-rule-phone").assertIsDisplayed()
        onNodeWithTag("alert-history").performClick()
        onNodeWithTag("alert-history").assertIsSelected()
        onNodeWithTag("alert-close").performClick()
        onNodeWithTag("phone-alert-sheet").assertDoesNotExist()
    }
}
