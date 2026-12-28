package com.unitrading.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import kotlinx.datetime.LocalDate
import kotlin.test.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WorkspaceRefinementTest {
    @Test fun chartToolsShiftOnlyWhenTheTicketIntersectsAndTheMoveFits() {
        val box = Rect(150f, 0f, 350f, 460f)
        val origin = Offset(180f, 270f)
        assertEquals(Offset(62f, 270f), clearTicket(origin, 80f, 36f, 370f, 424f, listOf(box), 8f))
        assertEquals(origin, clearTicket(origin, 80f, 36f, 370f, 424f, emptyList(), 8f))
        assertEquals(origin, clearTicket(origin, 80f, 36f, 370f, 424f, listOf(Rect(0f, 0f, 450f, 460f)), 8f))
    }
    @Test fun rolloverNoticeUsesOnlyTheConfirmedTradingContract() {
        val today = LocalDate(2026, 12, 28)
        val expiry = LocalDate(2027, 1, 4)
        val dated = Instrument("ESF7", "ES", "CME", 2, tickValueMicrosPerLot = 1,
            futures = FuturesContractSpec("ES", "CME", 50.0, expiry))
        val contracts = mapOf(dated.symbol to dated)
        val chart = dated.copy(symbol = "@ES", isContinuous = true, quoteSymbol = dated.symbol, futures = null)
        assertNull(watchExpiry(chart, contracts, today))
        assertEquals(expiry, watchExpiry(chart.copy(tradeSymbol = dated.symbol), contracts, today))
        assertNull(watchExpiry(dated, contracts, LocalDate(2026, 12, 27)))
    }
    @Test fun marketViewChoicesDoNotEditTheWatchlistOrTheAccount() = runDesktopComposeUiTest(width = 1500, height = 900) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        val broker = runtime.registry.plugins.first()
        setContent { TradingScreen(runtime) }
        val original = runtime.marketWatch.lists.value
        val acct = broker.openSession(broker.accounts.first().id)
        val before = acct.state.value
        onNodeWithTag("watch-mode-1").assertIsDisplayed().performClick()
        onNodeWithTag("watch-mode-1").assertIsSelected()
        onNodeWithTag("watch-group").assertIsDisplayed().performClick()
        onNodeWithTag("watch-group").assertIsSelected()
        assertEquals(original, runtime.marketWatch.lists.value)
        assertEquals(before, acct.state.value)
    }
}
