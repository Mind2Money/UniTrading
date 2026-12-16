package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.FloatingUnit
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ReplayRecords
import com.unitrading.broker.*
import org.junit.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PositionUnitUiTest {
    @Test fun terminalChangesBothSidesInPlaceWithoutChangingOrders() = runDesktopComposeUiTest(width = 1200, height = 700) {
        val broker = OfflineOrderBroker()
        val long = Position("long", broker.spec.symbol, Side.BUY, 300, 549_950, 0, marginMicros = 0)
        val short = long.copy(id = "short", side = Side.SELL)
        val account = AccountSnapshot("100", 25_000_000_000, positions = listOf(long, short))
        val unit = mutableStateOf(FloatingUnit.MONEY)
        setContent {
            CompositionLocalProvider(LocalFloatingUnit provides unit.value) {
                TradingTheme {
                    TradeTerminal(broker, account, broker.market.value, null, false, {}, {}, {}, {}, {}, {}, false)
                }
            }
        }
        onNodeWithText("+7.50").assertExists()
        runOnIdle { unit.value = FloatingUnit.TICKS }
        onNodeWithText("+2 ticks").assertExists()
        onNodeWithText("-3 ticks").assertExists()
        runOnIdle { unit.value = FloatingUnit.MONEY }
        onNodeWithText("+7.50").assertExists()
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun replayDisplaysSignedTicksAsTheMarkChanges() = runDesktopComposeUiTest(width = 1400, height = 900) {
        val instrument = OfflineOrderBroker().spec
        val bars = listOf(550_000L, 550_075L, 549_950L).mapIndexed { i, price ->
            Candle(replayOrderStartMs + 2 * Timeframe.M1.millis + i * Timeframe.M1.millis, price, price, price, price)
        }
        val records = ReplayRecords(MemorySnapshotStore())
        setContent {
            CompositionLocalProvider(LocalFloatingUnit provides FloatingUnit.TICKS) {
                TradingTheme {
                    HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                        bars, emptyList(), skipConfirmation = true), records = records) {}
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("review-order").performClick()
        onNodeWithTag("replay-floating").assertTextContains("0 ticks", substring = true)
        onNodeWithTag("replay-next").performClick()
        onNodeWithTag("replay-floating").assertTextContains("+3 ticks", substring = true)
        onNodeWithTag("replay-next").performClick()
        onNodeWithTag("replay-floating").assertTextContains("-2 ticks", substring = true)
    }
}
