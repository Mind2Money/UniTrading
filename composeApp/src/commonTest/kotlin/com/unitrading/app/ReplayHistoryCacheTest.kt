package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.tradovate.ApiDiagnostics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Instant

class ReplayHistoryCacheTest {
    private val series = "MESZ6" to Timeframe.M1
    private val now = 20_000_000_000L

    @Test fun replayReadsOwnCacheFirstAndRequestsOnlyMissingHistory() = runTest {
        val disk = MemorySnapshotStore()
        val chart = CandleCache(SnapshotCandleCacheStore(disk), "tradovate-demo-test")
        val chartBars = listOf(bar(120_000, 110), bar(180_000, 110))
        chart.saveChart(series, chartBars, now)
        val broker = Broker()
        val loader = ReplayHistoryCache(disk) { now }

        val initial = loader.load(broker, series.first, series.second, 120_000, 240_000)
        assertEquals(ReplayHistoryCounts(0, 2, HistoricalRequestStatistics(1, 2)), initial.counts)
        val extended = loader.load(broker, series.first, series.second, 60_000, 240_000)
        assertEquals(ReplayHistoryCounts(2, 1, HistoricalRequestStatistics(1, 1)), extended.counts)
        assertEquals(listOf(120_000L, 60_000L), broker.requests.map { it.start })
        assertEquals(listOf(240_000L, 120_000L), broker.requests.map { it.end })
        assertEquals(listOf(bar(60_000), bar(120_000), bar(180_000)), extended.result.candles)

        val reopened = ReplayHistoryCache(disk) { now }
        assertEquals(ReplayHistoryCounts(3, 0, null),
            reopened.load(broker, series.first, series.second, 60_000, 240_000).counts)
        assertEquals(chartBars, chart.read(series, now))
        assertTrue(reopened.clear(series.first))
        assertEquals(chartBars, chart.read(series, now))
    }

    @Test fun chartClearLeavesReplayFilesAndCoverageIntact() = runTest {
        val disk = MemorySnapshotStore()
        val chart = CandleCache(SnapshotCandleCacheStore(disk), "tradovate-demo-test")
        chart.saveChart(series, listOf(bar(60_000)), now)
        val broker = Broker()
        val runtime = TradingRuntime(disk, additionalPlugins = listOf(broker))
        runtime.replayHistory.load(broker, series.first, series.second, 60_000, 180_000)
        assertTrue(runtime.clearCandleCache(setOf(series.first), CandleCacheProvider.TRADOVATE))
        assertTrue(chart.read(series, now).isEmpty())
        assertEquals(2, runtime.replayHistory.load(broker, series.first, series.second, 60_000, 180_000).counts.fromCache)
        assertEquals(1, broker.requests.size)
    }

    @Test fun rithmicCanUseReplayCacheButPhoneLoadsNeitherReadNorWriteIt() = runTest {
        val disk = MemorySnapshotStore()
        val broker = Broker("rithmic-paper-test")
        val loader = ReplayHistoryCache(disk) { now }
        val other = "MNQZ6"
        loader.load(broker, series.first, series.second, 60_000, 180_000)
        assertEquals(2, loader.load(broker, series.first, series.second, 60_000, 180_000).counts.fromCache)
        val files = disk.keys()
        assertEquals(1, files.size)
        assertTrue(files.single().startsWith("replay-candles-v1-"))
        val phoneWithExistingCache = loader.load(broker, series.first, series.second, 60_000, 180_000, cacheEnabled = false)
        assertEquals(0, phoneWithExistingCache.counts.fromCache)
        assertEquals(2, phoneWithExistingCache.counts.fromBroker)
        loader.load(broker, other, series.second, 60_000, 180_000, cacheEnabled = false)
        assertEquals(files, disk.keys())
    }

    @Test fun defaultKeepsBrokerHistoryAndCustomLimitTrimsDiskWithoutLimitingPlayback() = runTest {
        val disk = MemorySnapshotStore()
        val broker = Broker()
        val loader = ReplayHistoryCache(disk) { now }
        val start = 60_000L
        val end = start + 2_600 * Timeframe.M1.millis
        assertNull(loader.limit.value)
        val full = loader.load(broker, series.first, series.second, start, end, useCache = false)
        assertEquals(2_600, full.result.candles.size)
        assertEquals(2_600, loader.load(broker, series.first, series.second, start, end).counts.fromCache)
        assertTrue(loader.setLimit(2))
        val reopened = ReplayHistoryCache(disk) { now }
        assertEquals(2, reopened.limit.value)
        assertTrue(reopened.setLimit(null))
        val recovered = reopened.load(broker, series.first, series.second, start, end)
        assertEquals(ReplayHistoryCounts(2, 2_598, HistoricalRequestStatistics(1, 2_598)), recovered.counts)
        assertEquals(full.result.candles, recovered.result.candles)
    }

    @Test fun clearingOneInstrumentIncludesAllItsPeriodsAndLeavesOtherInstruments() = runTest {
        val broker = Broker()
        val otherBroker = Broker("rithmic-paper-test")
        val loader = ReplayHistoryCache(MemorySnapshotStore()) { now }
        loader.load(broker, series.first, Timeframe.M5, 60_000, 660_000)
        loader.load(otherBroker, series.first, Timeframe.M1, 60_000, 180_000)
        loader.load(broker, "MNQZ6", Timeframe.M1, 60_000, 180_000)
        assertTrue(loader.refresh())
        assertEquals(setOf(series.first, "MNQZ6"), loader.usage.value.keys)
        assertTrue(loader.clear(series.first))
        assertEquals(setOf("MNQZ6"), loader.usage.value.keys)
        assertEquals(0, loader.load(broker, series.first, Timeframe.M5, 60_000, 660_000).counts.fromCache)
        assertEquals(0, loader.load(otherBroker, series.first, Timeframe.M1, 60_000, 180_000).counts.fromCache)
        assertEquals(2, loader.load(broker, "MNQZ6", Timeframe.M1, 60_000, 180_000).counts.fromCache)
    }

    @Test fun clearingDuringReplayCannotRestoreOldHistory() = runTest {
        val disk = MemorySnapshotStore()
        val requested = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val broker = Broker().apply {
            beforeReply = { requested.complete(Unit); resume.await() }
        }
        val loader = ReplayHistoryCache(disk) { now }
        val pending = async { runCatching { loader.load(broker, series.first, series.second, 60_000, 180_000) } }
        requested.await()
        assertTrue(loader.clear(series.first))
        resume.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertTrue(disk.keys().isEmpty())
    }

    @Test fun unconfirmedReadsDoNotBecomeCacheHitsAndForceReloadBypassesLocalData() = runTest {
        val broker = Broker().apply { cacheable = false }
        val loader = ReplayHistoryCache { now }
        repeat(2) { loader.load(broker, series.first, series.second, 60_000, 180_000) }
        assertEquals(2, broker.requests.size)
        broker.cacheable = true
        loader.load(broker, series.first, series.second, 60_000, 180_000)
        val reloaded = loader.load(broker, series.first, series.second, 60_000, 180_000, useCache = false)
        assertEquals(ReplayHistoryCounts(0, 2, HistoricalRequestStatistics(1, 2)), reloaded.counts)
        assertEquals(4, broker.requests.size)
    }

    @Test fun longTradovateMinuteRangesArePaginatedInFifteenDaySegments() = runTest {
        val start = 1_767_225_600_000L
        val day = Timeframe.D1.millis
        val end = start + 31 * day
        val loader = ReplayHistoryCache { end + day }
        val tradovate = Broker()
        val rithmic = Broker("rithmic-paper-test")

        val history = loader.load(tradovate, series.first, Timeframe.M1, start, end, cacheEnabled = false)
        assertEquals(listOf(15 * day, 15 * day, day), tradovate.requests.map { it.end - it.start })
        assertEquals(listOf(start, start + 15 * day, start + 30 * day), tradovate.requests.map { it.start })
        assertEquals(44_640, history.result.candles.size)
        assertEquals(HistoricalRequestStatistics(3, 21_600), history.counts.requests)

        loader.load(rithmic, series.first, Timeframe.M1, start, end, cacheEnabled = false)
        assertEquals(listOf(30 * day, day), rithmic.requests.map { it.end - it.start })
    }

    @Test fun archiveWinsOverExistingBrokerCacheAndOnlyMissingBarsAreSaved() = runTest {
        val disk = MemorySnapshotStore()
        val broker = Broker()
        val symbol = "@MES"
        val period = Timeframe.M1
        // Simulate a pre-existing cached bar whose interval is now covered by the archive.
        ReplayHistoryCache(disk) { now }.load(broker, symbol, period, 60_000, 120_000)
        broker.requests.clear()
        val archive = ReplayHistoryArchive { _, _, _, range ->
            val start = maxOf(range.start, 60_000)
            val end = minOf(range.end, 180_000)
            ArchivedReplayHistory(CachedCandleHistory(
                listOf(bar(60_000, 150), bar(120_000, 160)).filter { it.timeMs in start until end },
                listOf(CandleHistorySpan(start, end)),
            ))
        }
        val loader = ReplayHistoryCache(disk, archive) { now }
        val local = loader.load(broker, symbol, period, 60_000, 180_000, useCache = false)
        assertEquals(listOf(150L, 160L), local.result.candles.map { it.open })
        assertEquals(ReplayHistoryCounts(0, 0, null, fromArchive = 2), local.counts)
        assertTrue(broker.requests.isEmpty())

        val mixed = loader.load(broker, symbol, period, 60_000, 300_000)
        assertEquals(listOf(150L, 160L, 100L, 100L), mixed.result.candles.map { it.open })
        assertEquals(ReplayHistoryCounts(0, 2, HistoricalRequestStatistics(1, 2), fromArchive = 2), mixed.counts)
        assertEquals(listOf(CandleHistorySpan(180_000, 300_000)), broker.requests)

        val reopened = ReplayHistoryCache(disk, archive) { now }
        assertEquals(ReplayHistoryCounts(2, 0, null, fromArchive = 2), reopened.load(broker, symbol, period, 60_000, 300_000).counts)
        assertEquals(1, broker.requests.size)
        assertTrue(reopened.clear(symbol))
        assertEquals(2, reopened.load(broker, symbol, period, 60_000, 180_000).counts.fromArchive)
        assertEquals(1, broker.requests.size)
        assertTrue(disk.keys().isEmpty())
    }

    @Test fun timeoutReportsTheFailedSegmentAndRetryReusesTheConfirmedPrefix() = runTest {
        val start = 1_767_225_600_000L
        val day = Timeframe.D1.millis
        val boundary = start + 15 * day
        val end = start + 16 * day
        val disk = MemorySnapshotStore()
        val broker = Broker().apply {
            beforeReply = { span -> if (span.start == boundary) withTimeout(1) { delay(100) } }
        }
        val loader = ReplayHistoryCache(disk) { end + day }

        val failure = assertFailsWith<ReplayHistorySegmentFailure> {
            loader.load(broker, series.first, series.second, start, end, useCache = false)
        }
        assertContains(failure.message.orEmpty(), "第 2/2 段")
        assertContains(failure.message.orEmpty(), "2026-01-16T00:00:00Z")
        assertContains(failure.message.orEmpty(), "券商历史请求超时")
        assertEquals(ReplayHistoryCounts(0, 21_600, HistoricalRequestStatistics(1, 21_600)), failure.counts)

        broker.beforeReply = {}
        broker.requests.clear()
        val reopened = ReplayHistoryCache(disk) { end + day }
        val retry = reopened.load(broker, series.first, series.second, start, end)
        assertEquals(listOf(CandleHistorySpan(boundary, end)), broker.requests)
        assertEquals(ReplayHistoryCounts(21_600, 1_440, HistoricalRequestStatistics(1, 1_440)), retry.counts)
        assertEquals(23_040, retry.result.candles.size)
    }

    @Test fun archiveAndLegacyCacheTailRequestOnlyClosedWholeMinutes() = runTest {
        fun at(iso: String) = Instant.parse(iso).toEpochMilliseconds()
        val broker = Broker()
        val disk = MemorySnapshotStore()
        val start = at("2026-12-02T12:00:00Z")
        val archiveEnd = at("2026-12-02T13:00:00Z")
        val cachedEnd = at("2026-12-02T18:17:10.075Z")
        val alignedEnd = at("2026-12-02T18:18:00Z")
        val now = at("2026-12-03T03:42:32Z")
        val completedEnd = at("2026-12-03T03:42:00Z")
        val selectedEnd = at("2026-12-03T16:00:00Z")
        val namespace = Sha256.digest(broker.descriptor.id.encodeToByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val oldDisk = object : CandleCacheStore {
            override suspend fun read(key: String) = disk.read(REPLAY_PREFIX + key)
            override suspend fun write(key: String, value: String) = disk.write(REPLAY_PREFIX + key, value)
        }
        val minute = Timeframe.M1.millis
        val cached = (archiveEnd until alignedEnd step minute).map { bar(it) }
        CandleCache(oldDisk, namespace).saveRange("@MES" to Timeframe.M1, cached, CandleHistorySpan(archiveEnd, cachedEnd), now)
        val archive = ReplayHistoryArchive { _, _, _, range ->
            val until = minOf(range.end, archiveEnd)
            if (range.start >= until) ArchivedReplayHistory() else ArchivedReplayHistory(CachedCandleHistory(
                (range.start until until step minute).map { bar(it) }, listOf(CandleHistorySpan(range.start, until))))
        }
        val loader = ReplayHistoryCache(disk, archive) { now }
        val loaded = loader.load(broker, "@MES", Timeframe.M1, start, selectedEnd)
        assertEquals(listOf(CandleHistorySpan(alignedEnd, completedEnd)), broker.requests)
        assertEquals(cached.size, loaded.counts.fromCache)
        assertEquals((start until completedEnd step minute).toList(), loaded.result.candles.map(Candle::timeMs))
        assertEquals(0, loader.load(broker, "@MES", Timeframe.M1, start, selectedEnd).counts.fromBroker)
        assertTrue(loader.load(broker, "@MES", Timeframe.M1, completedEnd, selectedEnd).result.candles.isEmpty())
        assertEquals(1, broker.requests.size)
    }

    @Test fun replayPagesLimitReadsAndMeetWithoutGapsOrDuplicateBars() = runTest {
        val minute = Timeframe.M1.millis
        val start = 15_000 * minute
        val end = start + 80_000 * minute
        val broker = Broker()
        val loader = ReplayHistoryCache { end + minute }
        val initial = loader.loadMinutePage(broker, "@MES", start, end, false, false, true)
        assertEquals(5_000, initial.candles.size)
        assertTrue(initial.hasMore)
        assertEquals(listOf(CandleHistorySpan(start, start + 5_000 * minute)), broker.requests)
        val next = loader.loadMinutePage(broker, "@MES", initial.candles.last().timeMs + minute, end, false, false, true)
        assertEquals(initial.candles.last().timeMs + minute, next.candles.first().timeMs)
        val before = loader.loadMinutePage(broker, "@MES", start - 10_000 * minute, start, true, false, true)
        assertEquals(5_000, before.candles.size)
        assertEquals(start - minute, before.candles.last().timeMs)
        assertTrue(before.hasMore)
        val earliest = loader.loadMinutePage(broker, "@MES", start, start, true, false, true)
        assertTrue(earliest.candles.isEmpty())
        assertFalse(earliest.hasMore)
    }

    @Test fun rapidReplayStepsOnlyCountCoveredSpansAsHits() = runTest {
        val broker = Broker()
        val loader = ReplayHistoryCache(MemorySnapshotStore()) { now }
        ApiDiagnostics.enable {}
        try {
            loader.load(broker, series.first, Timeframe.M1, 60_000, 6_060_000)
            repeat(100) { i ->
                val start = 60_000L * (i + 1)
                loader.load(broker, series.first, Timeframe.M1, start, start + 60_000)
            }
            assertEquals(1, broker.requests.size)
            assertContains(ApiDiagnostics.summary(), "cache REPLAY hits=100/101")
        } finally { ApiDiagnostics.disable() }
    }

    private class Broker(id: String = "tradovate-demo-test") : BrokerPlugin {
        override val descriptor = BrokerDescriptor(id, "Test", "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = listOf(Instrument("MESZ6", "MES", "期货", 2, tickValueMicrosPerLot = 1),
            Instrument("@MES", "MES 连续", "期货", 2, tickValueMicrosPerLot = 1, isContinuous = true))
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        val requests = mutableListOf<CandleHistorySpan>()
        var cacheable = true
        var beforeReply: suspend (CandleHistorySpan) -> Unit = {}
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean): CachedCandleHistory =
            error("Replay read the chart cache")
        override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
            candles: List<Candle>, regular: Boolean) = error("Replay wrote the chart cache")
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            val span = CandleHistorySpan(startMs, endMs)
            requests += span
            beforeReply(span)
            val bars = (startMs until endMs step timeframe.millis).map { bar(it) }
            return HistoricalRangeResult(bars, cacheable = cacheable, requestStatistics = HistoricalRequestStatistics(1, bars.size))
        }
    }

    private companion object {
        fun bar(time: Long, price: Long = 100) = Candle(time, price, price, price, price)
    }
}
