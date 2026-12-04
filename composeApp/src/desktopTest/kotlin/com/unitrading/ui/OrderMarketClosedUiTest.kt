package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

class OrderMarketClosedUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun quoteTimeDiagnosticWrapsAndRemainsVisibleAboveDisabledOrderButton() {
        val alias = Instrument("@MES", "Micro E-mini S&P", "连续合约", 2, tickSize = 1,
            tickValueMicrosPerLot = 1_000_000, isContinuous = true, tradeSymbol = "MESZ6", quoteSymbol = "MESZ6")
        val message = "MESZ6 券商报价时间比电脑快约 5.1 秒，可能是电脑时间偏慢或行情时间异常，请同步系统时间；Bid 比本机快 5.1 秒，Ask 比本机快 5.1 秒"
        val preview = OrderPreview(null, errors = listOf(message))
        compose.setContent { TradingTheme {
            OrderForm(alias, null, BrokerCapabilities(), OrderDraft(), {}, preview, false, {},
                modifier = Modifier.requiredSize(280.dp, 650.dp), environment = BrokerEnvironment.REMOTE_DEMO,
                marketSession = MarketSessionState.OPEN)
        } }
        compose.onNodeWithTag("order-error").assertTextEquals(message).assertIsDisplayed()
        compose.onNodeWithTag("review-order").assertIsNotEnabled().assertIsDisplayed()
        val text = compose.onNodeWithTag("order-error").fetchSemanticsNode().boundsInRoot
        val button = compose.onNodeWithTag("review-order").fetchSemanticsNode().boundsInRoot
        assertTrue(text.bottom <= button.top, "Diagnostic text must not overlap the order button")
    }

    @Test fun closedShowsCenteredStatusButOtherErrorsRemainSpecific() {
        val alias = Instrument("@MCL", "Micro Crude Oil", "连续合约", 2, tickSize = 1,
            tickValueMicrosPerLot = 1_000_000, isContinuous = true, quoteSymbol = "MCLF7",
            tradeSymbolStatus = "收盘价匹配，待实时核对")
        val instrument = mutableStateOf(alias)
        val state = mutableStateOf(MarketSessionState.CLOSED)
        val preview = mutableStateOf<OrderPreview?>(null)
        compose.setContent { TradingTheme {
            OrderForm(instrument.value, null, BrokerCapabilities(), OrderDraft(), {}, preview.value, false, {},
                modifier = Modifier.requiredSize(400.dp, 700.dp), environment = BrokerEnvironment.REMOTE_DEMO,
                marketSession = state.value)
        } }
        compose.onNodeWithTag("order-error").assertTextEquals("已关盘")
        val error = compose.onNodeWithTag("order-error").fetchSemanticsNode().boundsInRoot
        val actions = compose.onNodeWithTag("order-actions").fetchSemanticsNode().boundsInRoot
        assertTrue(error.width > actions.width * .8f, "closed status spans the order panel for centered text")
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle { state.value = MarketSessionState.DELAYED }
        compose.onNodeWithTag("order-error").assertTextEquals("收盘价匹配，待实时核对，暂不可下单")
        compose.runOnIdle { state.value = MarketSessionState.DISCONNECTED }
        compose.onNodeWithTag("order-error").assertTextEquals("收盘价匹配，待实时核对，暂不可下单")
        compose.runOnIdle {
            instrument.value = alias.copy(tradeSymbol = "MCLF7", tradeSymbolStatus = null)
            state.value = MarketSessionState.CLOSED
            preview.value = OrderPreview(null, errors = listOf("保证金不足"))
        }
        compose.onNodeWithTag("order-error").assertTextEquals("保证金不足")
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
    }
}
