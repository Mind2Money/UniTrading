package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TicketDisplayTest {
    @Test fun stopAndTargetFollowTheSettingWithoutEditingTheDraft() = runDesktopComposeUiTest(width = 430, height = 1050) {
        val broker = OfflineOrderBroker()
        val spec = broker.spec
        val unit = mutableStateOf(FloatingUnit.MONEY)
        val original = OrderDraft(Side.SELL, OrderKind.LIMIT, "2", "5500.00", "5501.00", "5498.50")
        val draft = mutableStateOf(original)
        val preview = OrderPreview(550000, marginMicros = 150000000, stopLossPnlMicros = -11000000, takeProfitPnlMicros = 14000000)
        setContent {
            CompositionLocalProvider(LocalFloatingUnit provides unit.value) {
                TradingTheme {
                    OrderTicket(spec, broker.market.value.quotes[spec.symbol], broker.capabilities, draft.value,
                        { draft.value = it }, preview, false, { error("No submit") }, capacity = QuantityCapacityState(300))
                }
            }
        }
        onNodeWithText("-11.00 USD").assertExists()
        onNodeWithText("+14.00 USD").assertExists()
        runOnIdle { unit.value = FloatingUnit.TICKS }
        onNodeWithText("-4 ticks").assertExists()
        onNodeWithText("+6 ticks").assertExists()
        onNodeWithText("150.00 USD").assertExists()
        onNodeWithText("5501.00").assertExists()
        onNodeWithText("5498.50").assertExists()
        onNodeWithTag("order-quantity-preset-500").assertDoesNotExist()
        onNodeWithTag("order-quantity-preset-300").performClick().assertIsSelected()
        onNodeWithText("-4 ticks").assertExists()
        onNodeWithText("+6 ticks").assertExists()
        runOnIdle {
            assertEquals(original.copy(quantity = "3"), draft.value)
            unit.value = FloatingUnit.MONEY
        }
        onNodeWithText("-11.00 USD").assertExists()
        onNodeWithText("+14.00 USD").assertExists()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun marketProtectionUsesTheCorrectEntrySideWithoutCashEstimates() =
        runDesktopComposeUiTest(width = 450, height = 950) {
            val broker = OfflineOrderBroker()
            val spec = broker.spec
            val draft = mutableStateOf(OrderDraft(Side.BUY, quantity = "1", stopLoss = "5499.50", takeProfit = "5501.00"))
            setContent {
                CompositionLocalProvider(LocalFloatingUnit provides FloatingUnit.TICKS) {
                    TradingTheme {
                        OrderTicket(spec, Quote(550000, 550025, 1), broker.capabilities, draft.value, {}, null, false,
                            { error("No submit") }, showEstimates = false)
                    }
                }
            }
            onNodeWithText("-3 ticks").assertExists()
            onNodeWithText("+3 ticks").assertExists()
            runOnIdle { draft.value = draft.value.copy(side = Side.SELL, stopLoss = "5501.00", takeProfit = "5499.50") }
            onNodeWithText("-4 ticks").assertExists()
            onNodeWithText("+2 ticks").assertExists()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun panelStyleIsScopedAndTheUnitIsStillChangedInSettings() =
        runDesktopComposeUiTest(width = 1500, height = 920) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
            runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
            setContent { TradingScreen(runtime) }
            onNodeWithTag("terminal-floating-TICKS").assertDoesNotExist()
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_ACCOUNT").assertIsSelected()
            onNodeWithTag("settings-nav-SETTINGS_RISK").assertDoesNotExist()
            onNodeWithTag("settings-nav-SETTINGS_LOGINS").assertDoesNotExist()
            onNodeWithTag("settings-account").assertIsDisplayed()
            onNodeWithTag("settings-skip-confirmation").assertDoesNotExist()
            onNodeWithTag("settings-appearance-section").assertDoesNotExist()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick().assertIsSelected()
            onNodeWithTag("settings-language-CHINESE").assertIsDisplayed()
            onNodeWithTag("settings-floating-TICKS").assertDoesNotExist()
            onNodeWithTag("settings-account").assertDoesNotExist()
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick().assertIsSelected()
            onNodeWithTag("settings-language-CHINESE").assertDoesNotExist()
            onNodeWithTag("settings-floating-MONEY").assertIsSelected()
            onNodeWithTag("settings-skip-confirmation").assertIsDisplayed()
            onNodeWithTag("settings-keyboard-trading").assertIsDisplayed()
            onNodeWithTag("settings-trade-sounds").assertIsDisplayed()
            onNodeWithText("子账户风控").assertExists()
            onNodeWithTag("settings-floating-TICKS").performClick()
            waitUntil { runtime.tradingPreferences.preferences.value.floatingUnit == FloatingUnit.TICKS }
            onNodeWithTag("settings-nav-SETTINGS_TRADING").assertIsSelected()
            onNodeWithTag("edit-account-risk").performScrollTo().assertIsDisplayed()
            onNodeWithTag("edit-account-order-limits").performScrollTo().assertIsDisplayed()
            onNodeWithTag("edit-account-brackets").assertDoesNotExist()
            onNodeWithTag("close-settings").performClick()
            onNodeWithTag("trading-chart").assertExists()
            onNodeWithTag("desktop-sidebar").assertExists()
        }

    @Test fun panelThemeDoesNotReplaceChartThemeOrUserOverrides() = runDesktopComposeUiTest {
        val settings = ThemeSettings(ThemePreset.DARK, mapOf("RISE" to "#129955"))
        setContent {
            TradingTheme(settings) {
                assertEquals("#0C0D10", colorHex(TradingColors.Shell))
                DesktopPanelTheme {
                    assertEquals("#121721", colorHex(TradingColors.Surface))
                    assertEquals("#129955", colorHex(TradingColors.Up))
                }
                assertEquals(themePalette(settings), TradingColors)
            }
        }
    }
}
