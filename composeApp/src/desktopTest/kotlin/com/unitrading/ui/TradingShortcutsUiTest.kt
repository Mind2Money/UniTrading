package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TradingShortcutsUiTest {
    private val broker = RiskFixture()
    private val held = riskPosition(Side.BUY, 200)
    private val pending = riskOrder("one", Side.BUY, OrderKind.LIMIT, 100, 540000)

    private fun ComposeUiTest.render(vararg keys: Pair<TradingAction, String>, saved: String? = null): TradingRuntime {
        val store = MemorySnapshotStore()
        if (saved != null) store.write(TradingPreferencesController.KEY, saved)
        val runtime = TradingRuntime(store, listOf(broker))
        runtime.paused.value = true
        runBlocking {
            runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE)
            runtime.tradingPreferences.finishGuide(InterfaceGuide.SETTINGS)
            if (keys.isNotEmpty()) {
                assertTrue(runtime.tradingPreferences.setShortcuts(TradingShortcuts(keys.toMap())))
                runtime.tradingPreferences.setKeyboardTrading(true)
                runtime.tradingPreferences.setSkipConfirmation(true)
            }
        }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) { TradingScreen(runtime) } }
        waitForIdle()
        return runtime
    }

    private fun ComposeUiTest.focus() {
        onNodeWithTag("trading-chart").performMouseInput { moveTo(center * 1.4f); press(); release() }
        waitForIdle()
    }
    private fun ComposeUiTest.press(key: Key, ctrl: Boolean = false, ms: Long = 50) {
        onAllNodes(isRoot()).onLast().performKeyInput {
            if (ctrl) withKeyDown(Key.CtrlLeft) { pressKey(key, ms) } else pressKey(key, ms)
        }
        waitForIdle()
    }
    private fun ComposeUiTest.ready() = waitUntil(timeoutMillis = 5000) {
        onAllNodes(hasTestTag("review-order") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun modifierKeysAndChordsCannotBindOrClearTradingOrReplay() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val runtime = render()
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
            for (tag in listOf("shortcut-BUY", "shortcut-replay-record")) {
                for (key in listOf(Key.CtrlLeft, Key.CtrlRight, Key.ShiftLeft, Key.ShiftRight,
                    Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight)) {
                    onNodeWithTag(tag).performClick()
                    press(key)
                    onNodeWithTag("shortcuts-status").assertTextContains("新快捷键不能包含", substring = true)
                    onNodeWithTag("shortcuts-save").assertIsNotEnabled()
                    onAllNodes(isRoot()).onLast().performKeyInput { withKeyDown(key) { pressKey(Key.B) } }
                    onNodeWithTag("shortcuts-status").assertTextContains("新快捷键不能包含", substring = true)
                    onNodeWithTag("shortcuts-save").assertIsNotEnabled()
                    press(Key.Escape)
                    onNodeWithTag(tag).assertTextContains(if (tag == "shortcut-BUY") "W" else "Space")
                }
                onNodeWithTag(tag).performClick()
                press(Key.ShiftRight, ctrl = true)
                onNodeWithTag("shortcuts-status").assertTextContains("新快捷键不能包含", substring = true)
                onNodeWithTag("shortcuts-save").assertIsNotEnabled()
                press(Key.Backspace, ctrl = true)
                press(Key.Delete, ctrl = true)
                onNodeWithTag("shortcuts-save").assertIsNotEnabled()
                if (tag == "shortcut-BUY") press(Key.B) else press(Key.F8)
            }
            onNodeWithTag("shortcuts-save").performClick()
            waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.shortcuts != null }
            val saved = runtime.tradingPreferences.preferences.value.effectiveShortcuts
            assertEquals("B", saved.bindings[TradingAction.BUY])
            assertEquals("F8", saved.replayHoldKey)
            assertTrue(broker.events.isEmpty())
        }

    @Test fun oldCombinationsStayOnTheirOriginalActionsWhenEditingAnotherKey() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val runtime = render(saved = """{"shortcuts":{"bindings":{"BUY":"Ctrl+B"},"replayHoldKey":"Shift+F8"}}""")
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
            for (tag in listOf("shortcut-BUY", "shortcut-replay-record")) {
                onNodeWithTag(tag).performClick()
                press(Key.K, ctrl = true)
                onNodeWithTag("shortcuts-save").assertIsNotEnabled()
                press(Key.Escape)
            }
            onNodeWithTag("shortcut-BUY").assertTextContains("Ctrl+B")
            onNodeWithTag("shortcut-replay-record").assertTextContains("Shift+F8")
            onNodeWithTag("shortcut-SELL").performClick()
            press(Key.F6)
            onNodeWithTag("shortcuts-save").performClick()
            waitUntil(timeoutMillis = 5000) {
                runtime.tradingPreferences.preferences.value.effectiveShortcuts.bindings[TradingAction.SELL] == "F6"
            }
            val profile = runtime.tradingPreferences.preferences.value
            assertFalse(profile.keyboardTrading)
            assertEquals("Ctrl+B", profile.effectiveShortcuts.bindings[TradingAction.BUY])
            assertEquals("Shift+F8", profile.effectiveShortcuts.replayHoldKey)
            onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
            onNodeWithTag("shortcut-clear-BUY").performClick()
            onNodeWithTag("shortcuts-status").assertTextContains("将无法重新绑定", substring = true)
            onNodeWithTag("shortcuts-back").performClick()
            assertEquals(profile, runtime.tradingPreferences.preferences.value)
            assertTrue(broker.events.isEmpty())
        }

    @Test fun editDetectsConflictsClearsAndCommitsOnlyOnSave() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val runtime = render()
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
        onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
        TradingAction.entries.forEach { onNodeWithTag("shortcut-${it.name}").assertExists() }
        onNodeWithTag("shortcut-BUY").performClick()
        press(Key.S)
        onNodeWithTag("shortcuts-status").assertTextContains("快捷键已占用 · S · 市价卖出", substring = true)
        onNodeWithTag("shortcuts-save").assertIsNotEnabled()
        onAllNodes(isRoot()).onLast().performKeyInput { withKeyDown(Key.AltLeft) { pressKey(Key.H) } }
        onNodeWithTag("shortcuts-status").assertTextContains("新快捷键不能包含", substring = true)
        onNodeWithTag("shortcuts-save").assertIsNotEnabled()
        press(Key.B)
        onNodeWithTag("shortcut-BUY").assertTextContains("B")
        onNodeWithTag("shortcut-clear-SELL").performClick()
        onNodeWithTag("shortcut-SELL").assertTextContains("设置快捷键")
        onNodeWithTag("shortcut-quantity-PRESET_1").performScrollTo().performTextReplacement("0")
        onNodeWithTag("shortcuts-save").assertIsNotEnabled()
        onNodeWithTag("shortcut-quantity-PRESET_1").performTextReplacement("8")
        assertNull(runtime.tradingPreferences.preferences.value.shortcuts)
        onNodeWithTag("shortcuts-save").performClick()
        waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.shortcuts != null }
        val saved = runtime.tradingPreferences.preferences.value
        assertEquals(mapOf(TradingAction.BUY to "B"), saved.effectiveShortcuts.bindings)
        assertEquals("8", saved.effectiveShortcuts.quantities.first())
        assertFalse(saved.keyboardTrading)
        onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
        onNodeWithTag("shortcuts-reset").performClick()
        onNodeWithTag("shortcut-BUY").assertTextContains("W")
        onNodeWithTag("shortcuts-back").performClick()
        assertEquals(saved, runtime.tradingPreferences.preferences.value)
        assertTrue(broker.events.isEmpty())
    }

    @Test fun clearingAnOldArrowProfileDoesNotReactivateEitherPreset() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val runtime = render()
            runBlocking {
                runtime.tradingPreferences.setTradingKeys(TradingKeys.ARROWS)
                runtime.tradingPreferences.setKeyboardTrading(true)
                runtime.tradingPreferences.setSkipConfirmation(true)
            }
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_TRADING").performClick()
            onNodeWithTag("settings-shortcuts").performScrollTo().performClick()
            onNodeWithTag("shortcut-BUY").assertTextContains("↑")
            onNodeWithTag("shortcut-SELL").assertTextContains("↓")
            onNodeWithTag("shortcut-clear-BUY").performClick()
            onNodeWithTag("shortcut-clear-SELL").performClick()
            onNodeWithTag("shortcuts-save").performClick()
            waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.effectiveShortcuts.bindings.isEmpty() }
            onNodeWithTag("close-settings").performClick()
            focus()
            for (key in listOf(Key.W, Key.S, Key.DirectionUp, Key.DirectionDown)) press(key)
            assertTrue(broker.events.isEmpty())
        }

    @Test fun focusedChartUsesExactChordLiveQuotesAndPanelQuantityOnlyOncePerPress() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val runtime = render(saved = """{"keyboardTrading":true,"skipConfirmation":true,
                "shortcuts":{"bindings":{"BUY":"Ctrl+B","BID":"J","ASK":"K","PRESET_3":"P","INCREASE":"I","DECREASE":"D"}}}""")
            focus()
            press(Key.W)
            press(Key.B)
            press(Key.P)
            press(Key.I)
            onNodeWithTag("order-quantity").assertTextContains("4")
            press(Key.D)
            assertTrue(broker.events.isEmpty())
            press(Key.B, ctrl = true, ms = 1800)
            ready()
            assertEquals(listOf(broker.request.copy(lotsHundredths = 300)), broker.placed)
            broker.quote(549000, 549025)
            press(Key.J)
            ready()
            press(Key.K)
            ready()
            assertEquals(3, broker.placed.size)
            assertEquals(OrderRequest("TESTZ6", Side.BUY, OrderKind.LIMIT, 300, 549000), broker.placed[1])
            assertEquals(OrderRequest("TESTZ6", Side.SELL, OrderKind.LIMIT, 300, 549025), broker.placed[2])
            onNodeWithTag("order-quantity").performClick()
            press(Key.J)
            runBlocking { runtime.tradingPreferences.setKeyboardTrading(false) }
            focus()
            press(Key.K)
            assertEquals(3, broker.placed.size)
        }

    @Test fun breakEvenOnFiveShortContractsRoundsDownAndKeepsTheTarget() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            // Three fills at 5500.00 and two at 5500.25 give a non-tradable average of 5500.10.
            val short = riskPosition(Side.SELL, 500, stop = 552725, target = 534975).copy(entryPrice = 550010)
            broker.hold("100", listOf(short))
            broker.quote(547400, 547425)
            render(TradingAction.BREAK_EVEN to "E")
            focus()
            press(Key.E)
            ready()
            assertEquals(listOf("protect:held:550000:534975"), broker.events)

            broker.hold("100", listOf(short.copy(stopLoss = 550000, version = 2)))
            focus()
            press(Key.E)
            assertEquals(1, broker.events.size)
        }

    @Test fun breakEvenCannotCrossTheCurrentQuoteAfterRounding() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            broker.hold("100", listOf(held.copy(entryPrice = 550010, stopLoss = 549000, takeProfit = 551000)))
            broker.quote(550025, 550050)
            render(TradingAction.BREAK_EVEN to "E")
            focus()
            press(Key.E)
            onNodeWithText("买入仓位的止损须低于当前 Bid 5500.25", substring = true).assertIsDisplayed()
            assertTrue(broker.events.isEmpty())
        }

    @Test fun stopAndCloseAffectOnlyTheCurrentPosition() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val other = held.copy(id = "other", symbol = broker.source.other.symbol)
            broker.hold("100", listOf(held.copy(stopLoss = 548000, takeProfit = 555000), other))
            broker.quote(551000, 551025)
            render(TradingAction.BREAK_EVEN to "E", TradingAction.CLOSE to "Q")
            focus()
            press(Key.E)
            waitUntil(timeoutMillis = 5000) { broker.events.isNotEmpty() }
            assertEquals("protect:held:550000:555000", broker.events.single())
            ready()
            press(Key.Q)
            waitUntil(timeoutMillis = 5000) { broker.events.size == 2 }
            assertEquals("close:held", broker.events.last())
            assertEquals(listOf(other), broker.snapshots.getValue("100").value.positions)
        }

    @Test fun closeHotkeyAndOffsettingSellClearLinkedStopsAndTargetsOnlyAfterFlat() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            val position = held.copy(lotsHundredths = 100)
            val stop = riskOrder("sl", Side.SELL, OrderKind.STOP, 100, 548000, OrderRole.STOP_LOSS).copy(positionId = held.id)
            val target = riskOrder("tp", Side.SELL, OrderKind.LIMIT, 100, 555000, OrderRole.TAKE_PROFIT).copy(positionId = held.id)
            val orders = listOf(stop, target, pending)
            broker.hold("100", listOf(position), orders)
            render(TradingAction.CLOSE to "Q", TradingAction.SELL to "S")
            focus()
            press(Key.Q)
            waitUntil(timeoutMillis = 5000) { broker.events.size >= 3 }
            ready()
            assertEquals(listOf("close:held", "cancel:sl", "cancel:tp"), broker.events)
            assertEquals(listOf(pending), broker.snapshots.getValue("100").value.orders)
            broker.hold("100", listOf(position), orders)
            focus()
            press(Key.S)
            waitUntil(timeoutMillis = 5000) { broker.placed.isNotEmpty() }
            assertEquals("place:100", broker.events.last())
            broker.hold("100", orders = orders)
            waitUntil(timeoutMillis = 5000) { broker.events.size >= 6 }
            assertEquals(listOf("place:100", "cancel:sl", "cancel:tp"), broker.events.takeLast(3))
            assertEquals(listOf(pending), broker.snapshots.getValue("100").value.orders)
        }

    @Test fun returnToLatestKeepsZoomAndDoesNotTrade() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            render(TradingAction.LATEST to "F8")
            focus()
            val chart = onNodeWithTag("trading-chart")
            fun view(key: String) = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                .substringAfter("$key:").substringBefore(";").toDouble()
            chart.performMouseInput { moveTo(center); scroll(-4f) }
            waitForIdle()
            val zoom = view("bars")
            chart.performMouseInput { moveTo(center); press(); moveBy(Offset(90f, 0f)); release() }
            waitForIdle()
            assertTrue(view("offset") != 0.0)
            press(Key.F8)
            assertEquals(0.0, view("offset"))
            assertEquals(zoom, view("bars"))
            assertTrue(broker.events.isEmpty())
        }

    @Test fun reversalAlwaysReviewsSizeAndRejectsStaleHoldings() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            broker.hold("100", listOf(held))
            render(TradingAction.REVERSE to "R")
            focus()
            press(Key.R)
            onNodeWithTag("confirm-action").assertIsEnabled()
            assertTrue(broker.placed.isEmpty())
            broker.hold("100", listOf(held.copy(lotsHundredths = 100)))
            onNodeWithTag("confirm-action").performClick()
            waitForIdle()
            assertTrue(broker.placed.isEmpty())
            focus()
            press(Key.R)
            onNodeWithTag("confirm-action").performClick()
            waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
            assertEquals(broker.request.copy(side = Side.SELL, lotsHundredths = 200), broker.placed.single())
        }

    @Test fun bulkActionsAlwaysAskAndOnlyApplyToTheActiveSubaccount() =
        runDesktopComposeUiTest(width = 1400, height = 900) {
            broker.hold("100", listOf(held), listOf(pending))
            broker.hold("200", listOf(held), listOf(pending.copy(id = "other")))
            render(TradingAction.CANCEL_ALL to "K", TradingAction.FLATTEN to "F")
            focus()
            press(Key.K)
            assertTrue(broker.events.isEmpty())
            onNodeWithTag("confirm-cancel-all").performClick()
            waitUntil(timeoutMillis = 5000) { broker.orderIds("100").isEmpty() }
            ready()
            assertEquals(listOf("cancel:one"), broker.events)
            focus()
            press(Key.F)
            onNodeWithTag("confirm-bulk-flatten").performClick()
            waitUntil(timeoutMillis = 5000) { broker.snapshots.getValue("100").value.positions.isEmpty() }
            assertEquals(listOf("other"), broker.orderIds("200"))
            assertEquals(listOf(held), broker.snapshots.getValue("200").value.positions)
        }

    @Test fun guardVerifiesTheReviewedPositionAndOrderUnderTheAccountLock() = runBlocking {
        val session = AccountRiskController(MemorySnapshotStore()).guard(broker, broker.openSession("100"))
        broker.hold("100", listOf(held.copy(lotsHundredths = 100)))
        val reversal = broker.request.copy(side = Side.SELL, lotsHundredths = 400)
        assertFalse(session.placeReviewedOrder("stale", reversal, held).accepted)
        broker.hold("100", orders = listOf(pending.copy(version = 2)))
        assertFalse(session.cancelReviewedOrder("changed", pending).accepted)
        assertTrue(broker.events.isEmpty())
    }

    @Test fun modifiedOrdersAndUnknownResultsStopTheBatch() = runBlocking {
        val before = listOf(pending, pending.copy(id = "two"))
        val session = AccountRiskController(MemorySnapshotStore()).guard(broker, broker.openSession("100"))
        broker.hold("100", orders = before + pending.copy(id = "new"))
        assertFalse(cancelReviewedOrders(session, before) { true }.accepted)
        assertTrue(broker.events.isEmpty())
        broker.hold("100", orders = before)
        broker.rejectCancel = true
        assertEquals(CommandOutcome.UNKNOWN, cancelReviewedOrders(session, before) { true }.outcome)
        assertEquals(listOf("cancel:one"), broker.events)
    }

    @Test fun ambiguousHedgedOrProtectedPositionsCannotBeReversed() {
        val state = AccountSnapshot("100", 0, positions = listOf(held))
        fun reverse(snapshot: AccountSnapshot, hedge: Boolean = false, sizing: Boolean = false) =
            reversalRequest(snapshot, snapshot.positions.first(), broker.source.spec, hedge, sizing)
        assertEquals(400L, reverse(state)?.lotsHundredths)
        assertNull(reverse(state, hedge = true))
        assertNull(reverse(state, sizing = true))
        assertNull(reverse(state.copy(orders = listOf(pending))))
        assertNull(reverse(state.copy(positions = listOf(held.copy(stopLoss = 549000)))))
        val multiple = state.copy(positions = listOf(held, held.copy(id = "other")))
        assertNull(reverse(multiple))
        assertNull(multiple.shortcutPosition("TESTZ6", null))
        assertEquals(held, multiple.shortcutPosition("TESTZ6", held.id))
    }
}
