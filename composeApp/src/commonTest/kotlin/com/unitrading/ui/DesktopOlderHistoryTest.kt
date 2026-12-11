package com.unitrading.ui

import com.unitrading.broker.*
import kotlinx.coroutines.CompletableDeferred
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
        var gate: CompletableDeferred<Unit>? = null
        var writes = 0
        var saved = CachedCandleHistory()
        override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean) = saved
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
            candles: List<Candle>, regular: Boolean) { writes++ }
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            calls++
            gate?.await()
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

    @Test fun aRecentViewRebuildRetainsPagesOnTheSamePriceBasis() = runTest {
        val original = NativeHistoryVersion("ES1!", 24_324, 7, NativeFuturesMode.UNADJUSTED, true,
            routeGeneration = 3, ledgerRevision = 1, sourceRevisionFingerprint = 987, marketSource = "fixture")
        val rebuilding = original.copy(ready = false, routeGeneration = 4, sourceRevisionFingerprint = 0)
        assertEquals(original.paginationVersion(), rebuilding.paginationVersion())
        assertNotEquals(original.paginationVersion(), rebuilding.copy(historyRevision = 8).paginationVersion())
        assertNotEquals(original.paginationVersion(), rebuilding.copy(adjustmentMode = NativeFuturesMode.BACK_ADJUSTED).paginationVersion())

        val loader = DesktopOlderHistory(Broker(), "ES1!", Timeframe.M1, false, backgroundScope, useCache = false)
        val recent = listOf(bar(1_000_000_000), bar(1_000_060_000))
        loader.retainDisplaced(recent)
        loader.request(recent.first().timeMs)
        runCurrent()
        val expected = loader.displayed(recent)
        loader.retainDisplaced(emptyList())
        assertEquals(expected, loader.displayed(emptyList()))
        val updated = recent.drop(1) + bar(1_000_120_000)
        loader.retainDisplaced(updated)
        assertEquals(expected + updated.last(), loader.displayed(updated))
    }

    @Test fun panningReadsTheLocalPageBeforeRequestingMoreFromTheBroker() = runTest {
        val before = 1_000_000_000L
        val earliest = before - 120_000
        val broker = Broker().apply {
            saved = CachedCandleHistory(listOf(bar(earliest), bar(before - 60_000)),
                listOf(CandleHistorySpan(earliest, before)))
        }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(before)
        runCurrent()
        assertEquals(0, broker.calls)
        assertEquals(listOf(earliest, before - 60_000), loader.older.map { it.timeMs })

        loader.request(earliest)
        runCurrent()
        assertEquals(1, broker.calls)
        assertEquals(earliest - 120_000, loader.older.first().timeMs)
    }

    @Test fun incompleteBrokerResultsAreNotShownAsConfirmedHistory() = runTest {
        val broker = Broker().apply { available = false }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertNotNull(loader.notice)
    }

    @Test fun aVerifiedContinuousPageBeforeDecemberEightIsUsableWithoutDiskCache() = runTest {
        val broker = Broker()
        val before = nativeDateStamp(kotlinx.datetime.LocalDate(2026, 12, 8))
        val loader = DesktopOlderHistory(broker, "ES1!", Timeframe.M1, false, backgroundScope,
            fetchRange = { _, _, until -> HistoricalRangeResult(listOf(bar(until - 60_000)), status = HistoricalRangeStatus.COMPLETE) })
        loader.request(before)
        runCurrent()
        assertEquals(listOf(before - 60_000), loader.older.map(Candle::timeMs))
        assertEquals(0, broker.writes)
        assertNull(loader.notice)
    }

    @Test fun missingAdjustmentDoesNotBlockRetryOrPretendThatHistoryHasEnded() = runTest {
        val broker = Broker()
        val before = 1_000_000_000L
        var available = false
        val loader = DesktopOlderHistory(broker, "ES1!", Timeframe.M1, false, backgroundScope,
            fetchRange = { _, _, until -> if (available)
                HistoricalRangeResult(listOf(bar(until - 60_000)), status = HistoricalRangeStatus.COMPLETE)
            else HistoricalRangeResult(emptyList(), status = HistoricalRangeStatus.MISSING_ADJUSTMENT) })
        loader.request(before)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertContains(assertNotNull(loader.notice), "换月参考价")
        available = true
        loader.request(before)
        runCurrent()
        assertEquals(before - 60_000, loader.older.single().timeMs)
        assertNull(loader.notice)
    }

    @Test fun anotherDragScansBeyondThreeConfirmedEmptyWindows() = runTest {
        val before = 1_000_000_000L
        val windows = mutableListOf<CandleHistorySpan>()
        val loader = DesktopOlderHistory(Broker(), "MESZ6", Timeframe.M1, false, backgroundScope,
            fetchRange = { _, from, until ->
                windows += CandleHistorySpan(from, until)
                val bars = if (windows.size <= 3) emptyList() else listOf(bar(until - 60_000))
                HistoricalRangeResult(bars, cacheable = true)
            })
        loader.request(before)
        runCurrent()
        assertEquals(3, windows.size)
        assertContains(assertNotNull(loader.notice), "继续向左拖动")
        loader.request(before)
        runCurrent()
        assertEquals(4, windows.size)
        assertEquals(windows[2].start, windows[3].end)
        assertEquals(windows[3].end - 60_000, loader.older.single().timeMs)
    }

    @Test fun boundedHistoryKeepsTheNearestOlderBarsAndReportsTheApplicationLimit() = runTest {
        val broker = Broker()
        val before = 1_000_000_000L
        val loader = DesktopOlderHistory(broker, "ES1!", Timeframe.M1, false, backgroundScope, barLimit = 2)
        loader.retainDisplaced(listOf(bar(before)))
        loader.request(before)
        runCurrent()
        assertEquals(before - 60_000, loader.older.single().timeMs)
        loader.request(loader.older.single().timeMs)
        runCurrent()
        assertContains(assertNotNull(loader.notice), "数量上限")
        assertEquals(1, broker.calls)
    }

    @Test fun disposingAnOlderPageDuringClearCancelsItsWriteAndDisplay() = runTest {
        val broker = Broker().apply { gate = CompletableDeferred() }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000); runCurrent()
        loader.dispose()
        broker.gate?.complete(Unit)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertEquals(0, broker.writes)
    }
}
