package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class RiskLimitFieldTest {
    @Test fun editCapBesideRiskAndKeepBrokerLimitSeparate() = runDesktopComposeUiTest(width = 420, height = 720) {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker))
        val session = broker.openSession("100")
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true,
            tickValueMicrosPerLot = 500000L, maxLotsHundredths = 2000L)
        val editor = TicketEditor(runtime, broker, session.account, AccountBrackets())
        editor.terms = TicketTerms(risk = "100")
        val draft = OrderDraft(kind = OrderKind.LIMIT, quantity = "1", entry = "27826.75", stopLoss = "27815.00")
        val input = draft.request(spec)!!
        val quote = Quote(2783050, 2783100, broker.time)
        var maximum by mutableLongStateOf(2000L)
        var reducing by mutableStateOf(false)
        var busy by mutableStateOf(false)
        setContent {
            val brackets = editor.terms.brackets(editor.saved, spec)
            val order = if (reducing) input.copy(stopLoss = null) else try {
                editor.terms.price(input, spec, "USD", quote, AccountRiskRule(), session.state.value, false, maximum)
            } catch (_: IllegalArgumentException) { null }
            val cap = QuantityCapacityState(maximum, reducible = if (reducing) 100L else null,
                sizedUnder = order?.let { brackets.sizingLimit(it, spec, quote, capacity = maximum) })
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                    DesktopTicket(editor, spec, quote, broker.capabilities, draft, {}, order?.let { session.preview(it) },
                        busy, { error("preview only") }, Modifier.fillMaxSize(), BrokerEnvironment.REMOTE_DEMO,
                        cap, {}, false, {}, order, null, "Fundednext", null)
                }
            }
        }
        val field = onNodeWithTag("ticket-limit")
        val hint = onNodeWithTag("ticket-limit-hint")
        val review = onNodeWithTag("review-order")
        val size = onNodeWithTag("order-risk-sized-quantity")
        onNodeWithText("必填").assertIsDisplayed()
        hint.assertIsDisplayed().assertTextContains("自动计算手数", substring = true)
        review.assertIsNotEnabled()
        for (invalid in listOf("0", "1.5", "21")) {
            field.performTextReplacement(invalid)
            hint.assertTextContains("1–20 张", substring = true)
            review.assertIsNotEnabled()
        }
        field.performTextReplacement("1")
        hint.assertIsDisplayed().assertTextContains("4 张", substring = true).assertTextContains("本单 1 张", substring = true)
        size.assertTextContains("1 张")
        review.assertIsEnabled()
        field.performTextReplacement("4")
        size.assertTextContains("4 张")
        onNodeWithText("上限生效").assertDoesNotExist()
        runOnIdle { maximum = 200 }
        size.assertTextContains("2 张")
        onNodeWithText("受可下单上限限制").assertExists()
        onNodeWithText("上限生效").assertDoesNotExist()
        runOnIdle { busy = true }
        field.assertIsNotEnabled()
        runOnIdle { busy = false; reducing = true }
        field.assertDoesNotExist()
        runOnIdle { reducing = false }
        onNodeWithTag("ticket-mode-size").performClick()
        field.assertDoesNotExist()
        assertTrue(broker.placed.isEmpty())
    }
}
