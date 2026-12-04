package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

/** All broker state here is an offline fixture; no network orders are sent. */
class MarketOrderExistingPositionUiTest {
    @get:Rule val compose = createComposeRule()

    private fun render(broker: RiskFixture, brackets: AccountBrackets) {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply {
            paused.value = true
            runBlocking {
                assertNull(accountRisk.configureBrackets(broker, "100", brackets))
                assertTrue(tradingPreferences.setSkipConfirmation(true))
                assertTrue(tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE))
            }
        }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.6f)) {
            Box(Modifier.fillMaxSize()) { TradingScreen(runtime) }
        } }
        compose.waitForIdle()
    }

    @Test fun cashBracketMarketAddKeepsTheAccountRuleAndDoesNotChangeOldOrders() {
        val broker = RiskFixture().apply {
            hold("100", listOf(riskPosition(Side.BUY, 200)), listOf(
                riskOrder("sl", Side.SELL, OrderKind.STOP, 200, 548_000, OrderRole.STOP_LOSS, group = "pair"),
                riskOrder("tp", Side.SELL, OrderKind.LIMIT, 200, 552_000, OrderRole.TAKE_PROFIT, group = "pair")))
        }
        val old = broker.snapshots.getValue("100").value.orders
        render(broker, AccountBrackets(loss = 100_000_000, profit = 200_000_000))
        compose.onNodeWithTag("order-account-brackets").assertTextEquals("子账户自动保护 · SL 5480.25 · TP 5540.25")
        compose.onNodeWithTag("review-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.BUY, OrderKind.MARKET, 100,
            stopLoss = 548_025, takeProfit = 554_025), broker.placed.single())
        assertEquals(old, broker.snapshots.getValue("100").value.orders)
        assertTrue(broker.events.none { it.startsWith("cancel:") || it.startsWith("protect:") })
    }

    @Test fun riskSizingKeepsItsOriginalMarketAddAndReductionBehavior() {
        val broker = RiskFixture().apply { hold("100", listOf(riskPosition(Side.BUY, 200))) }
        render(broker, AccountBrackets(sizingRisk = 99_000_000, sizingMaxLots = 500))
        compose.onNodeWithTag("order-risk-sizing-sl").performTextReplacement("5495.25")
        compose.onNodeWithTag("order-risk-sized-quantity").assertTextEquals("自动手数 3 张 · 风险 99.00 USD")
        compose.onNodeWithTag("review-order").assertIsEnabled()
        compose.onNodeWithTag("order-side-SELL").performClick()
        compose.onNodeWithTag("review-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.placed.size == 1 }
        assertEquals(OrderRequest("TESTZ6", Side.SELL, OrderKind.MARKET, 100), broker.placed.single())
    }

    @Test fun aNewMarketTicketClearsTheOldPreviewButCanBeEditedAgain() {
        val broker = RiskFixture()
        render(broker, AccountBrackets())
        compose.onNodeWithTag("order-sl-enabled").performClick()
        compose.onNodeWithTag("order-tp-enabled").performClick()
        compose.onNodeWithTag("review-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.placed.size == 1 }
        assertNotNull(broker.placed.first().stopLoss)
        assertNotNull(broker.placed.first().takeProfit)

        // Simulate the broker confirming the first fill. The next ticket must not reuse the old preview.
        broker.hold("100", listOf(riskPosition(Side.BUY, 100)))
        compose.onNodeWithTag("order-sl-enabled").assertIsOff()
        compose.onNodeWithTag("order-tp-enabled").assertIsOff()
        compose.onNodeWithTag("review-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.placed.size == 2 }
        assertNull(broker.placed.last().stopLoss)
        assertNull(broker.placed.last().takeProfit)

        // This fixture permits manual re-selection. Live broker restrictions are checked by their own adapters.
        compose.onNodeWithTag("order-sl-enabled").performClick()
        compose.onNodeWithTag("review-order").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { broker.placed.size == 3 }
        assertNotNull(broker.placed.last().stopLoss)
    }
}
