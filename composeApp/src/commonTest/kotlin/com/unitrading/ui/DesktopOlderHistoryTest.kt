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

    @Test fun unavailableBoundaryStopsEmptyPagingAndANewSeriesLoadsFullPages() = runTest {
        var version = 1L
        var calls = 0
        val broker = object : BrokerPlugin by Broker() {
            override fun seriesVersion(symbol: String) = version
        }
        fun loader() = DesktopOlderHistory(broker, "ES1!", Timeframe.M1, false, backgroundScope,
            fetchRange = { _, from, end ->
                calls++
                if (version == 1L) HistoricalRangeResult(emptyList(), "历史分界未核实", awaitingBoundary = true)
                else HistoricalRangeResult((from until end step 60000).map(::bar), cacheable = true)
            })
        val old = loader()
        val before = 1_800_000_000L
        repeat(36) { old.request(before - it * 60000L); runCurrent() }
        assertEquals(1, calls)
        assertEquals("历史分界未核实", old.notice)
        assertTrue(old.older.isEmpty())
        version++
        val restored = loader()
        restored.request(before)
        runCurrent()
        val first = before - 3000 * 60000L
        assertEquals((first until before step 60000).map(::bar), restored.older)
        restored.request(first)
        runCurrent()
        assertEquals(6000, restored.older.size)
        assertEquals(3, calls)
        assertNull(restored.notice)
    }

    @Test fun incompleteBrokerResultsAreNotShownAsConfirmedHistory() = runTest {
        val broker = Broker().apply { available = false }
        val loader = DesktopOlderHistory(broker, "@ES", Timeframe.M1, false, backgroundScope)
        loader.request(1_000_000_000)
        runCurrent()
        assertTrue(loader.older.isEmpty())
        assertNotNull(loader.notice)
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

    @Test fun transientEmptyAndManualRetryDoNotPinTheCursorOrInventSourceLimits() = runTest {
        val edge = 1800000000000L
        var calls = 0
        val loader = DesktopOlderHistory(Broker(),"NQ1!",Timeframe.M1,false,backgroundScope,
            fetchRange = { _,_,end ->
                when (++calls) {
                    1 -> HistoricalRangeResult(emptyList(),"待核实",awaitingBoundary=true)
                    2,3,4,5 -> HistoricalRangeResult(emptyList(),cacheable=true)
                    6 -> HistoricalRangeResult(listOf(bar(end-60000)),cacheable=true)
                    else -> HistoricalRangeResult(emptyList(),cacheable=true,stopReason="SOURCE_LIMIT")
                }
            })
        loader.request(edge)
        runCurrent()
        loader.retry()
        runCurrent()
        assertEquals(4,calls)
        assertTrue(loader.canRetry)
        loader.request(edge)
        runCurrent()
        val next = edge-3001*60000L
        assertEquals(listOf(bar(next)),loader.older)
        assertEquals(6,calls)
        repeat(4) { loader.request(next); runCurrent() }
        assertEquals(7,calls)
        assertFalse(loader.canRetry)
    }

    @Test fun regularMinuteNetworkWindowAndCachePageHaveIndependentDepth() = runTest {
        val day = 86_400_000L
        val edge = 20_000L * day
        val from = edge - 14 * day
        val raw = (from until edge step 60_000).map(::bar)
        val expected = aggregateRegularMinutes("ES1!",Timeframe.M1,raw,from)
        assertTrue(expected.size > 3000)
        val broker = Broker()
        val fresh = DesktopOlderHistory(broker,"ES1!",Timeframe.M1,true,backgroundScope,
            fetchRange = { frame, a, b ->
                assertEquals(Timeframe.M1,frame)
                assertEquals(from,a)
                assertEquals(edge,b)
                HistoricalRangeResult(raw,cacheable = true)
            })
        fresh.request(edge)
        runCurrent()
        assertEquals(expected,fresh.older)
        broker.saved = CachedCandleHistory(expected,listOf(CandleHistorySpan(from,edge)))
        val restored = DesktopOlderHistory(broker,"ES1!",Timeframe.M1,true,backgroundScope)
        restored.request(edge)
        runCurrent()
        assertEquals(0,broker.calls)
        assertEquals(expected.takeLast(3000),restored.older)
    }
}
