package com.unitrading.ui

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DesktopOlderHistoryTest {
    private class Broker : BrokerPlugin {
        override val descriptor = BrokerDescriptor("history-test", "Test", "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = emptyList<Instrument>()
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        var calls = 0
        var available = true
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            calls++
            if (!available) return HistoricalRangeResult(emptyList(), "历史不可用", cacheable = false)
            return HistoricalRangeResult(listOf(bar(endMs - 120_000), bar(endMs - 60_000)), cacheable = true)
        }
        override fun disconnect() {}
    }
    companion object { private fun bar(time: Long) = Candle(time, 100, 102, 99, 101) }

    @Test fun aUserRequestPrependsOlderBarsAndKeepsRollingRecentHistory() = runTest {
        val broker = Broker()
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        val recent = listOf(bar(1_000_000_000), bar(1_000_060_000), bar(1_000_120_000))
        loader.retainDisplaced(recent)
        assertEquals(0, broker.calls)
        loader.request(recent.first().timeMs)
        runCurrent()
        assertEquals(1, broker.calls)
        assertEquals(5, loader.displayed(recent).size)
        loader.retainDisplaced(recent.drop(1) + bar(1_000_180_000))
        assertEquals(6, loader.displayed(recent.drop(1) + bar(1_000_180_000)).size)
        assertTrue(loader.displayed(recent).zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
    }

    @Test fun incompleteBrokerResultsAreNotShownAsConfirmedHistory() = runTest {
        val broker = Broker().apply { available = false }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertNotNull(loader.notice)
    }
}
