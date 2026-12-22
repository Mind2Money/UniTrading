package com.unitrading.ui

import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.OrderTagButtons
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TradingRiskInteractionTest {
    @Test fun resultTapTogglesUnitsOnly() = runDesktopComposeUiTest(width = 1440, height = 960) {
        val store = MemorySnapshotStore()
        val broker = RiskFixture()
        broker.hold("100", listOf(riskPosition(Side.BUY, 200, stop = 549_000, target = 551_000)))
        val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
        setContent { TradingScreen(runtime) }
        val chart = onNodeWithTag("trading-chart")
        fun tap(tag: String, unit: FloatingUnit, touch: Boolean) {
            val labels = chart.fetchSemanticsNode().config[OrderTagButtons]
            val hint = if (unit == FloatingUnit.TICKS) "切换为 Ticks" else "切换为金额"
            val at = assertNotNull(labels["$tag · $hint"], labels.keys.toString()).center
            if (touch) chart.performTouchInput { click(at) } else chart.performMouseInput { click(at) }
            waitUntil(timeoutMillis = 5000) { runtime.tradingPreferences.preferences.value.floatingUnit == unit }
            waitForIdle()
            assertEquals(unit, TradingPreferencesController(store).preferences.value.floatingUnit)
            assertTrue(broker.events.isEmpty())
            onNodeWithTag("confirm-action").assertDoesNotExist()
        }
        for (label in listOf("买入", "SL", "TP")) {
            tap(label, FloatingUnit.TICKS, false)
            tap(label, FloatingUnit.MONEY, true)
        }
    }

    @Test fun aFlatSnapshotAloneNeverClearsAnUnknownClose() {
        val pos = riskPosition(Side.BUY, 100)
        val notice = PendingCloseNotice(1L, "100", pos, "demo", "unknown")
        val flat = AccountSnapshot("100", 0)
        val market = MarketSnapshot()
        assertEquals(CloseNoticePhase.UNKNOWN, notice.status(flat.copy(positions = listOf(pos)), market, false, true))
        assertEquals(CloseNoticePhase.UNKNOWN, notice.status(flat.copy(accountId = "101"), market, false, true))
        assertEquals(CloseNoticePhase.UNKNOWN, notice.status(flat.copy(holdingsComplete = false), market, false, true))
        assertEquals(CloseNoticePhase.UNKNOWN, notice.status(flat, market.copy(connected = false), false, true))
        assertEquals(CloseNoticePhase.UNKNOWN, notice.status(flat, market, false, false))
        assertEquals(CloseNoticePhase.PAUSED, notice.status(flat, market, true, true))
        assertEquals(CloseNoticePhase.PAUSED, notice.status(flat, market.copy(tradingReady = false), false, true))
        val stop = riskOrder("sl", Side.SELL, OrderKind.STOP, 100, 549_000)
        assertEquals(CloseNoticePhase.ORDERS, notice.status(flat.copy(orders = listOf(stop)), market, false, true))
        assertEquals(CloseNoticePhase.CLEAR, notice.status(flat, market, false, true))
    }
}
