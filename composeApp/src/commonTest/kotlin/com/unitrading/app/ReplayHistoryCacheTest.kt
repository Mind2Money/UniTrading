package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private const val DAY = 86_400_000L

class ReplayHistoryCacheTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun clearingDuringReplayCannotRestoreOldHistory() = runTest {
        val disk = MemorySnapshotStore()
        val cache = CandleCache(SnapshotCandleCacheStore(disk), "demo")
        val broker = Broker(cache, now)
        val loader = ReplayHistoryCache { now }
        val pending = async { runCatching { loader.load(broker, series.first, series.second, DAY, 2 * DAY) } }
        runCurrent()
        loader.invalidate(setOf(series.first))
        advanceTimeBy(10); runCurrent()
        assertTrue(pending.await().isFailure)
        assertTrue(cache.read(series, now).isEmpty())
    }
    private class Broker(private val cache: CandleCache, private val clock: Long) : BrokerPlugin {
        override val descriptor = BrokerDescriptor("test-replay", "Test", "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = listOf(Instrument("MESZ6", "MES", "期货", 2, tickValueMicrosPerLot = 1))
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        val requests = mutableListOf<CandleHistorySpan>()
        var cacheable = true
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean) =
            cache.history(symbol to timeframe, clock)
        override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
            candles: List<Candle>, regular: Boolean) = cache.saveRange(symbol to timeframe, candles, span, clock)
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            requests += CandleHistorySpan(startMs, endMs)
            delay(5)
            return HistoricalRangeResult(listOf(bar(startMs)), cacheable = cacheable)
        }
    }

    private val series = "MESZ6" to Timeframe.M1
    private val now = 200 * DAY

    @Test fun chartCacheIsReadFirstAndOnlyMissingSpansAreFetchedAndShared() = runTest {
        val cache = CandleCache(SnapshotCandleCacheStore(MemorySnapshotStore()), "demo", 4)
        val from = 60_000L
        val until = 240_000L
        cache.saveChart(series, listOf(bar(120_000), bar(180_000)), now)
        val broker = Broker(cache, now)
        val history = ReplayHistoryCache { now }

        val loaded = history.load(broker, series.first, series.second, from, until)
        assertEquals(1, loaded.cacheHits)
        assertEquals(listOf(CandleHistorySpan(from, 120_000)), broker.requests)
        assertEquals(listOf(bar(from), bar(120_000), bar(180_000)), loaded.result.candles)
        assertEquals(loaded.result.candles, cache.read(series, now))

        val repeated = ReplayHistoryCache { now }.load(broker, series.first, series.second, from, until)
        assertEquals(0, repeated.downloaded)
        assertEquals(loaded.result.candles, repeated.result.candles)
        assertEquals(1, broker.requests.size)
    }

    @Test fun isolatedReplayRangesCannotBridgeAGapInTheLiveChart() = runTest {
        val cache = CandleCache(SnapshotCandleCacheStore(MemorySnapshotStore()), "demo", 2)
        cache.saveChart(series, listOf(bar(5 * DAY)), now)
        val broker = Broker(cache, now)
        val loader = ReplayHistoryCache { now }
        loader.load(broker, series.first, series.second, DAY, 2 * DAY)
        assertEquals(listOf(bar(5 * DAY)), cache.read(series, now))
        assertEquals(listOf(bar(DAY), bar(5 * DAY)), cache.history(series, now).candles)
        // The chart's next save evicts the oldest range. A re-opened replay fetches it again.
        cache.saveChart(series, listOf(bar(5 * DAY), bar(5 * DAY + 60_000)), now)
        assertEquals(listOf(bar(DAY)), loader.load(broker, series.first, series.second, DAY, 2 * DAY).result.candles)
        assertEquals(2, broker.requests.size)
        assertEquals(listOf(bar(5 * DAY), bar(5 * DAY + 60_000)), cache.history(series, now).candles)
    }

    @Test fun unconfirmedReadsDoNotBecomeCacheHitsAndForceReloadBypassesLocalData() = runTest {
        val cache = CandleCache(SnapshotCandleCacheStore(MemorySnapshotStore()), "demo")
        val broker = Broker(cache, now).apply { cacheable = false }
        val loader = ReplayHistoryCache { now }
        repeat(2) { loader.load(broker, series.first, series.second, DAY, 2 * DAY) }
        assertEquals(2, broker.requests.size)
        broker.cacheable = true
        loader.load(broker, series.first, series.second, DAY, 2 * DAY)
        loader.load(broker, series.first, series.second, DAY, 2 * DAY, enabled = false)
        assertEquals(4, broker.requests.size)
    }

    private companion object {
        fun bar(time: Long) = Candle(time, 100, 100, 100, 100)
    }
}
