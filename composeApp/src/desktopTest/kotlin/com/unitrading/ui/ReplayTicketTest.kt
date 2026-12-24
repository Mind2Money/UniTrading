package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ReplayTicketTest {
    private val spec = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minStopTicks = 1, minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private val terms = TicketTerms(risk = "50", ceiling = "5", sl = TicketUnit.TICKS, stop = "4", tp = TicketUnit.R, target = "2")

    @Test fun pricesTheSameOrderForTheChartAndTheSimulation() {
        fun price(t: TicketTerms) = replayTicket(spec, Quote(10000, 10000, 0), OrderDraft(quantity = "1"), t, AccountSnapshot("replay", 0))
        val result = price(terms)
        val order = assertNotNull(result.order, result.error)
        assertEquals(order, result.chart)
        assertEquals(500L, order.lotsHundredths)
        assertEquals(9900L, order.stopLoss)
        assertEquals(10200L, order.takeProfit)
        assertEquals(ORDER_SIZE_LIMIT, result.capacity.sizedUnder)
        assertNull(price(terms.copy(ceiling = "")).order)
        assertNull(price(terms.copy(stop = "")).order)
        assertEquals(1000L, price(terms.copy(ceiling = "15")).order?.lotsHundredths)
    }

    @Test fun normalAndFullscreenShareTheRiskTicket() = runDesktopComposeUiTest(width = 1440, height = 940) {
        val bars = (0..30).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme { HistoricalReplayDialog(ReplayInput(spec, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList())) {} }
            }
        }
        waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("desktop-order").assertIsDisplayed()
        onNodeWithTag("ticket-mode-risk").performScrollTo().performClick()
        onNodeWithTag("risk-preset-0").performScrollTo().performClick()
        onNodeWithTag("review-order").assertIsNotEnabled()
        onNodeWithTag("ticket-limit").performScrollTo().performTextReplacement("5")
        onNodeWithTag("order-sl-unit").performScrollTo().performClick()
        onNodeWithTag("order-sl-TICKS").performClick()
        onNodeWithTag("order-sl").performScrollTo().performTextReplacement("4")
        onNodeWithTag("order-tp-unit").performScrollTo().performClick()
        onNodeWithTag("order-tp-R").performClick()
        onNodeWithTag("review-order").assertIsEnabled()
        onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        onNodeWithTag("legend-buy").performClick()
        onNodeWithTag("fullscreen-ticket-drag").assertIsDisplayed()
        onNodeWithTag("ticket-mode-risk").performScrollTo().assertIsSelected()
        onNodeWithTag("ticket-limit").assertTextContains("5")
        onNodeWithTag("order-sl").assertTextContains("4")
        onNodeWithTag("order-tp").assertTextContains("2")
        onNodeWithTag("review-order").performClick()
        onNodeWithTag("replay-confirm-order").assertIsDisplayed()
    }
}
