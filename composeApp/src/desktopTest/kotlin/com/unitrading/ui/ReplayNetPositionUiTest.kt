package com.unitrading.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.ChartTimeZone
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.OrderTagButtons
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplayNetPositionUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sameSideOrdersShareOneChartPositionAndOppositeOrdersReduceIt() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0, quantityUnit = "张")
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent {
            TradingTheme {
                HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                    bars, emptyList(), skipConfirmation = true)) {}
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }

        fun positionHints(): List<String> = compose.onNodeWithTag("trading-chart").fetchSemanticsNode()
            .config[OrderTagButtons].keys.filter { it.startsWith("平仓 ") }
        fun submit() { compose.onNodeWithTag("review-order").performClick(); compose.waitForIdle() }

        submit()
        assertEquals(1, positionHints().size)
        assertTrue(positionHints().single().contains("买入 1 张"), positionHints().toString())
        submit()
        assertEquals(1, positionHints().size)
        assertTrue(positionHints().single().contains("买入 2 张"), positionHints().toString())

        compose.onNodeWithTag("order-side-SELL").performScrollTo().performClick()
        submit()
        assertEquals(1, positionHints().size)
        assertTrue(positionHints().single().contains("买入 1 张"), positionHints().toString())
        submit()
        assertTrue(positionHints().isEmpty(), positionHints().toString())
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 2 笔", substring = true)
    }
}
