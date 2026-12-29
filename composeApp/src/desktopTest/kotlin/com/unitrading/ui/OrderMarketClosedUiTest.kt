package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.app.AccountBrackets
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.RiskPresets
import com.unitrading.app.TicketTerms
import com.unitrading.app.UiLanguage
import com.unitrading.broker.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue

class OrderMarketClosedUiTest {
    @get:Rule val compose = createComposeRule()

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
        val status = compose.onNodeWithTag("order-market-closed")
        status.assertTextEquals("已休市")
        compose.onNodeWithTag("order-error").assertDoesNotExist()
        val actions = compose.onNodeWithTag("order-actions").fetchSemanticsNode().boundsInRoot
        assertTrue(status.fetchSemanticsNode().boundsInRoot.width > actions.width * .8f, "closed status spans the order panel for centered text")
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle { state.value = MarketSessionState.DELAYED }
        status.assertDoesNotExist()
        compose.onNodeWithTag("order-error").assertTextEquals("收盘价匹配，待实时核对，暂不可下单")
        compose.runOnIdle { state.value = MarketSessionState.DISCONNECTED }
        status.assertDoesNotExist()
        compose.onNodeWithTag("order-error").assertTextEquals("收盘价匹配，待实时核对，暂不可下单")
        compose.runOnIdle {
            instrument.value = alias.copy(tradeSymbol = "MCLF7", tradeSymbolStatus = null)
            state.value = MarketSessionState.CLOSED
            preview.value = OrderPreview(null, errors = listOf("保证金不足"))
        }
        status.assertIsDisplayed().assertTextEquals("已休市")
        compose.onNodeWithTag("order-error").assertTextEquals("保证金不足")
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
    }

    @Test fun matchedCurrencyWithLastBidAskKeepsStatusAndSuppressesOnlyQuoteWaits() {
        val fx = Instrument("@6A", "AUD", "连续合约", 5, tickValueMicrosPerLot = 1_000_000,
            isContinuous = true, tradeSymbol = "6AH7")
        val stale = "买价或卖价超过 15 秒未更新，请检查行情连接和系统时间"
        val quote = Quote(64525, 64535, 1L)
        val errors = mutableStateOf(listOf(stale))
        val lang = mutableStateOf(UiLanguage.CHINESE)
        val closed = mutableStateOf(true)
        compose.setContent { TradingTheme {
            CompositionLocalProvider(LocalLanguage provides lang.value) {
                val now = kotlin.time.Instant.parse(if (closed.value) "2026-12-20T09:00:00Z" else "2026-12-20T23:00:00Z").toEpochMilliseconds()
                val state = marketSessionState(fx, quote, true, now, 1L, MarketSessionCalendar(true, emptyMap()))
                OrderForm(fx, quote, BrokerCapabilities(), OrderDraft(), {}, OrderPreview(null, errors = errors.value), false, {},
                    modifier = Modifier.requiredSize(400.dp, 700.dp), environment = BrokerEnvironment.REMOTE_DEMO,
                    marketSession = state)
            }
        } }
        val status = compose.onNodeWithTag("order-market-closed")
        val error = compose.onNodeWithTag("order-error")
        status.assertTextEquals("已休市")
        error.assertDoesNotExist()
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle { lang.value = UiLanguage.ENGLISH }
        status.assertTextEquals("Market closed")
        compose.runOnIdle { lang.value = UiLanguage.CHINESE; errors.value = listOf(stale, "保证金不足") }
        status.assertTextEquals("已休市")
        error.assertTextEquals("保证金不足")
        compose.runOnIdle { errors.value = listOf("报价时间领先本机超过 5 秒，请同步系统时间") }
        status.assertTextEquals("已休市")
        error.assertTextEquals("报价时间领先本机超过 5 秒，请同步系统时间")
        compose.runOnIdle { closed.value = false; errors.value = listOf(stale) }
        status.assertDoesNotExist()
        error.assertTextEquals(stale)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
    }

    @Test fun desktopClosedRemainsVisibleWithMissingRiskStopPausedCapacityAndValidManualPreview() {
        val broker = OfflineOrderBroker()
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true,
            tickValueMicrosPerLot = 500_000, maxLotsHundredths = 2000)
        val editor = TicketEditor(RiskPresets(MemorySnapshotStore()), broker, broker.accounts.single(), AccountBrackets())
        editor.terms = TicketTerms(risk = "500", ceiling = "20")
        val draft = OrderDraft(quantity = "1")
        val quote = Quote(2823625, 2825000, broker.time)
        val paused = "自动核对暂停，请稍后刷新"
        val missingStop = "请输入有效止损价 SL"
        val state = mutableStateOf(MarketSessionState.CLOSED)
        compose.setContent { TradingTheme {
            val risk = editor.terms.risk != null
            val preview = if (risk) OrderPreview(null, errors = listOf(missingStop)) else OrderPreview(quote.ask)
            DesktopTicket(editor, spec, quote, broker.capabilities, draft, {}, preview, false, { error("preview only") },
                Modifier.requiredSize(420.dp, 720.dp), BrokerEnvironment.REMOTE_DEMO,
                QuantityCapacityState(2000, message = paused, referenceOnly = true), {}, false, {},
                if (risk) null else draft.request(spec), null, "Fundednext", state.value)
        } }
        val status = compose.onNodeWithTag("order-market-closed")
        status.assertIsDisplayed().assertTextEquals("已休市")
        compose.onNodeWithText(paused).assertExists()
        compose.onNodeWithTag("order-error").assertIsDisplayed().assertTextEquals(missingStop)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle { editor.terms = TicketTerms() }
        status.assertIsDisplayed().assertTextEquals("已休市")
        compose.onNodeWithTag("order-error").assertDoesNotExist()
        compose.onNodeWithTag("review-order").assertIsEnabled()
        compose.runOnIdle { state.value = MarketSessionState.OPEN }
        status.assertDoesNotExist()
        compose.onNodeWithTag("review-order").assertIsEnabled()
        assertTrue(broker.placed.isEmpty())
    }
}
