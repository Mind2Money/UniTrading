package com.unitrading.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import com.unitrading.broker.*
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DesktopReviewTest {
    @Test fun destructiveActionsIgnoreBothEnterKeysButAllowExplicitClicks() = runDesktopComposeUiTest(width = 520, height = 480) {
        var resets = 0
        setContent { TradingTheme { ResetLayoutConfirmation({}, { resets++ }) } }
        val button = onNodeWithTag("confirm-reset-desktop-layout")
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        button.performKeyInput { pressKey(Key.Enter); pressKey(Key.NumPadEnter) }
        runOnIdle { assertEquals(0, resets) }
        button.performClick()
        runOnIdle { assertEquals(1, resets) }
    }

    @Test fun pendingTradeDoesNotCountAsBreakevenInNarrowAnalytics() = runDesktopComposeUiTest(width = 360, height = 720) {
        val time = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val trade = ClosedTrade("a", "p", "MNQ", Side.BUY, 100, 100, 110, time - 60000, time, 1000000L, "fixture")
        val trades = listOf(trade, trade.copy(id = "b", netPnlMicros = null))
        setContent { TradingTheme { AccountAnalyticsPage(AccountInfo("a", "Demo"), trades, androidx.compose.ui.Modifier) } }
        onNodeWithText("100.00%").assertExists()
        onNodeWithTag("account-analytics").performScrollToNode(hasTestTag("analytics-pending"))
        onNodeWithText("净盈亏 —").assertExists()
    }

    private val position = Position("pos", "MNQ", Side.BUY, 100L, 1000L, 0L, marginMicros = 0L)
    private fun exits(qty: Long) = listOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT).map { role ->
        PendingOrder(role.name, OrderRequest("MNQ", Side.SELL, OrderKind.LIMIT, qty, 1100L),
            0L, role = role, positionId = position.id)
    }

    @Test fun eachExitIsComparedToTheRemainingPositionIndependently() {
        assertEquals(ProtectionCheck.MATCH, protectionCheck(position, exits(100), true))
        assertEquals(ProtectionCheck.MISMATCH, protectionCheck(position, exits(200), true))
        assertEquals(ProtectionCheck.MISMATCH, protectionCheck(position.copy(lotsHundredths = 200), exits(100), true))
        assertEquals(ProtectionCheck.MISMATCH, protectionCheck(position, listOf(exits(100).first(), exits(200).last()), true))
        assertEquals(ProtectionCheck.NONE, protectionCheck(position, emptyList(), true))
    }

    @Test fun missingOrAmbiguousExitsAreNeverReportedAsAnExactMatch() {
        val pair = exits(100)
        val sl = pair.first()
        assertEquals(ProtectionCheck.UNVERIFIED, protectionCheck(position, pair, false))
        assertEquals(ProtectionCheck.UNVERIFIED, protectionCheck(position.copy(stopLoss = 900L), emptyList(), true))
        for (group in listOf(pair + sl, listOf(sl.copy(positionId = null)), listOf(sl.copy(filledLotsHundredths = 10L)),
            listOf(sl.copy(request = sl.request.copy(side = Side.BUY))), listOf(sl.copy(note = "pending")))) {
            assertEquals(ProtectionCheck.UNVERIFIED, protectionCheck(position, group, true))
        }
    }
}
