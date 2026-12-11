package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.*

class NativeRawCandleCacheTest {
    private class Store : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }

    private val frame = Timeframe.M1
    private val step = frame.millis
    private val day = LocalDate(2026, 12, 11)
    private val start = nativeDateStamp(day)
    private val calendar = FuturesExchangeCalendar("test", listOf(FuturesExchangeSession(day, start, start + 100 * step)))
    private val provider = "tradovate-demo-42"
    private val host = "md-demo.tradovateapi.com"

    private fun contract(id: Long = 1, symbol: String = "MESZ6", brokerId: String = provider) = DatedFuturesContract(
        FuturesProductId("CME", "MES", "America/Chicago"), BrokerFuturesId(brokerId, 2, id + 10, id, symbol),
        2026, 12, LocalDate(2026, 12, 18), start + 200 * step, 6, 250_000, 5.0, "USD", true)

    private fun rows(id: Long, from: Long, until: Long) = (from until until step step).map { time ->
        val price = 100L + id + (time - start) / step
        Candle(time, price, price + 5, price - 5, price + 1, 17)
    }

    @Test fun datedIdsAndMarketSourcesNeverShareAndAdjacentGapsAreFetchedOnce() = runTest {
        val store = Store()
        var source = host
        val calls = mutableListOf<Pair<Long, CandleHistorySpan>>()
        val fixture = NativeRawCandleCache(store, provider, { start + 70 * step }, { source }, host) { month, _, a, b ->
            delay(1)
            calls += month.broker.contractId to CandleHistorySpan(a, b)
            HistoricalRangeResult(rows(month.broker.contractId, a, b), cacheable = true)
        }
        val from = CandleHistorySpan(start, start + 5 * step)
        val wider = CandleHistorySpan(start, start + 8 * step)
        val first = fixture.read(contract(), frame, calendar, from)
        val concurrent = List(5) { async { fixture.read(contract(), frame, calendar, wider) } }.awaitAll()
        assertTrue(concurrent.all { it.result.candles == rows(1, wider.start, wider.end) })
        assertEquals(listOf(1L to from, 1L to CandleHistorySpan(from.end, wider.end)), calls)
        assertNotEquals(first.sourceRevision, concurrent.first().sourceRevision)
        assertEquals(rows(2, from.start, from.end), fixture.read(contract(2), frame, calendar, from).result.candles)
        source = "md.custom.tradovateapi.com"
        fixture.read(contract(), frame, calendar, from)
        assertEquals(4, calls.size)
        assertEquals(3, store.values.keys.count { "native-dated-v2" in it })
    }

    @Test fun stagedAndCachedBarsNeedTheTradingCalendarEvenAfterRestart() = runTest {
        val store = Store()
        val span = CandleHistorySpan(start, start + 5 * step)
        val other = LocalDate(2026, 12, 14)
        val later = nativeDateStamp(other)
        val missing = FuturesExchangeCalendar("later-broker-only", listOf(FuturesExchangeSession(other, later, later + 100 * step)), setOf(day))
        var downloads = 0
        fun cache() = NativeRawCandleCache(store, provider, { later + 200 * step }, { host }, host) { month, _, from, until ->
            downloads++
            HistoricalRangeResult(rows(month.broker.contractId, from, until), cacheable = true)
        }
        val raw = cache()
        val staged = raw.stage(contract(), frame, span)
        assertEquals(5, staged.candles.size)
        assertTrue(raw.read(contract(), frame, missing, span).result.candles.isEmpty())
        assertEquals(1, downloads)

        val reopened = cache()
        assertEquals(staged.candles, reopened.read(contract(), frame, calendar, span).result.candles)
        assertTrue(reopened.read(contract(), frame, missing, span).result.candles.isEmpty())
        assertEquals(staged.candles, cache().read(contract(), frame, calendar, span).result.candles)
        assertEquals(1, downloads)
    }

    @Test fun onlyVerifiedLegacyNativeOverlapMigratesAndOriginalFileRemains() = runTest {
        val range = CandleHistorySpan(start, start + 5 * step)
        for (match in listOf(true, false)) {
            val store = Store()
            val legacy = CandleCache(store, "native-dated-v1-$provider", NATIVE_RAW_BAR_LIMIT)
            val now = start + 70 * step
            val old = rows(1, range.start, range.end)
            legacy.saveRange("MESZ6#1" to frame, old, range, now)
            CandleCache(store, "v2-demo-42").saveRange("@MES" to frame, rows(50, range.start, range.end), range, now)
            val calls = mutableListOf<CandleHistorySpan>()
            val fixture = NativeRawCandleCache(store, provider, { now }, { host }, host) { _, _, a, b ->
                calls += CandleHistorySpan(a, b)
                HistoricalRangeResult(rows(if (match) 1 else 100, a, b), cacheable = true)
            }
            val result = fixture.read(contract(), frame, calendar, range).result
            assertEquals(if (match) 1 else 2, calls.size)
            assertEquals(if (match) old else rows(100, range.start, range.end), result.candles)
            assertEquals(old, legacy.history("MESZ6#1" to frame, now).candles)
            assertTrue(store.values.getValue("native-cache-migration-v2-$provider").contains(if (match) "已验证" else "未通过"))
        }
    }

    @Test fun restartReusesOnlyConfirmedBarsAndRepairsAdvanceSourceRevision() = runTest {
        val store = Store()
        var now = start + 3 * step + 10_000
        var edited = false
        val calls = mutableListOf<CandleHistorySpan>()
        fun reader() = NativeRawCandleCache(store, provider, { now }, { host }, host) { _, _, a, b ->
            calls += CandleHistorySpan(a, b)
            HistoricalRangeResult(rows(if (edited) 7 else 1, a, b), cacheable = true)
        }
        val first = reader().read(contract(), frame, calendar, CandleHistorySpan(start, now))
        assertEquals(3, first.result.candles.size)
        val closed = CandleHistorySpan(start, start + 3 * step)
        assertEquals(first.result.candles, reader().read(contract(), frame, calendar, closed).result.candles)
        assertEquals(1, calls.size)
        now += step
        val next = reader().read(contract(), frame, calendar, CandleHistorySpan(start, start + 4 * step))
        assertEquals(CandleHistorySpan(start + 3 * step, start + 4 * step), calls.last())
        assertEquals(4, next.result.candles.size)
        edited = true
        val repair = reader().read(contract(), frame, calendar, closed, refresh = true)
        assertNotEquals(first.sourceRevision, repair.sourceRevision)
        assertEquals(repair, reader().read(contract(), frame, calendar, closed).let { it.copy(result = it.result.copy(requestStatistics = repair.result.requestStatistics)) })
    }

    @Test fun streamingArchivesDisjointIntervalsAndRejectsAStaleRepairOfVerifiedHistory() = runTest {
        val store = Store()
        val now = start + 7 * step + 5_000
        val handle = NativeRawSeries(contract(), host, frame)
        val calls = mutableListOf<CandleHistorySpan>()
        val fixture = NativeRawCandleCache(store, provider, { now }, { host }, host) { _, _, a, b ->
            calls += CandleHistorySpan(a, b)
            HistoricalRangeResult(rows(1, a, b), cacheable = true)
        }
        val bars = rows(1, start, start + 8 * step)
        fixture.archive(handle, calendar, listOf(bars[0], bars[2], bars[7]), emptyMap())
        val closed = CandleHistorySpan(start, start + 3 * step)
        assertEquals(bars.take(3), fixture.read(contract(), frame, calendar, closed).result.candles)
        assertEquals(listOf(CandleHistorySpan(start + step, start + 2 * step)), calls)
        val stale = bars[0].copy(volume = 1)
        fixture.archive(handle, calendar, listOf(stale), mapOf(stale.timeMs to stale.copy(volume = 99)))
        assertEquals(bars.take(3), fixture.read(contract(), frame, calendar, closed).result.candles)
        fixture.archive(handle, calendar, listOf(stale), mapOf(stale.timeMs to bars[0]))
        assertEquals(listOf(stale) + bars.subList(1, 3), fixture.read(contract(), frame, calendar, closed).result.candles)
    }

    private inner class Changes {
        val store = Store()
        val events = mutableListOf<NativeRawRevision>()
        var source = host
        var publishedThrough = -1L
        var publishedFrom = 0L
        val month = contract()
        val identity = NativeRawSeries(month, host, frame)
        val bars = rows(1, start, start + 10 * step)
        val range = CandleHistorySpan(start, start + 10 * step)
        var reply: suspend (DatedFuturesContract, Long, Long) -> HistoricalRangeResult = { dated, from, until ->
            HistoricalRangeResult(rows(dated.broker.contractId, from, until), cacheable = true)
        }
        fun cache() = NativeRawCandleCache(store, provider, { start + 80 * step }, { source }, host,
            { events += it }, { publishedThrough }, { publishedFrom }) { dated, _, from, until -> reply(dated, from, until) }
        val raw = cache()
        suspend fun archive(vararg indexes: Int) {
            raw.archive(identity, calendar, indexes.map { bars[it] }, emptyMap())
        }
        suspend fun repair() = raw.read(month, frame, calendar, range, refresh = true)
    }

    @Test fun formingTickChangesOnlyTheLiveColumn() {
        val bar = rows(1, start, start + step).single()
        assertEquals(NativeCandleChange.LIVE_UPDATE, nativeCandleChange(bar, bar.copy(volume = 18), start, closed = false))
        assertEquals(NativeCandleChange.NO_CHANGE, nativeCandleChange(bar, bar, start, closed = false))
    }

    @Test fun ordinaryAppendDoesNotAdvanceHistoricalVersion() = runTest {
        val fixture = Changes()
        fixture.archive(0, 1)
        fixture.publishedThrough = fixture.bars[1].timeMs
        fixture.archive(2, 3)
        assertEquals(NativeCandleChange.APPEND_BAR, nativeCandleChange(null, fixture.bars[3], fixture.bars[2].timeMs, closed = true))
        assertTrue(fixture.events.isEmpty())
    }

    @Test fun websocketInsertBehindTheArchivedTailPublishesItsOwnRawIdentity() = runTest {
        val f = Changes()
        f.archive(0, 2)
        f.raw.archive(f.identity, calendar, listOf(f.bars[1]), mapOf(f.bars[1].timeMs to null))
        val change = f.events.single()
        assertEquals(f.identity, change.series)
        assertEquals(setOf(NativeCandleChange.HISTORICAL_INSERT), change.changes)
        assertEquals(f.bars[1].timeMs, change.firstAffected)
        assertEquals(change.firstAffected, change.lastAffected)
        assertTrue(change.sourceRevision > 1L)
    }

    @Test fun anEarlierHistoryDownloadUpdatesThePrewarmPrefix() = runTest {
        val f = Changes()
        f.archive(5, 6, 7, 8, 9)
        assertEquals(f.bars, f.raw.read(f.month, frame, calendar, f.range).result.candles)
        assertEquals(setOf(NativeCandleChange.HISTORICAL_INSERT), f.events.single().changes)
        assertEquals(start, f.events.single().firstAffected)
        assertEquals(f.bars[4].timeMs, f.events.single().lastAffected)
    }

    @Test fun aDisjointPageBeforeTheVisiblePrefixKeepsTheCurrentChartVersion() = runTest {
        val f = Changes()
        f.archive(5, 7, 8, 9)
        f.publishedThrough = f.bars.last().timeMs
        f.publishedFrom = f.bars[5].timeMs
        val prefix = CandleHistorySpan(start, f.publishedFrom)
        assertEquals(f.bars.take(5), f.raw.read(f.month, frame, calendar, prefix).result.candles)
        assertTrue(f.events.isEmpty())
        assertEquals(0, f.raw.read(f.month, frame, calendar, prefix).result.requestStatistics?.requests)

        assertEquals(f.bars, f.raw.read(f.month, frame, calendar, f.range).result.candles)
        assertEquals(f.bars[6].timeMs, f.events.single().firstAffected)
    }

    @Test fun disjointDownloadedGapsCoalesceIntoOneHistoricalEvent() = runTest {
        val f = Changes()
        f.archive(0, 2, 4, 6, 8, 9)
        assertEquals(f.bars, f.raw.read(f.month, frame, calendar, f.range).result.candles)
        val event = f.events.single()
        assertEquals(f.bars[1].timeMs, event.firstAffected)
        assertEquals(f.bars[7].timeMs, event.lastAffected)
    }

    @Test fun historicalCorrectionAndInsertionInTheSameReplyAdvanceOnce() = runTest {
        val f = Changes()
        f.archive(0, 2, 9)
        f.reply = { _, _, _ -> HistoricalRangeResult(f.bars.mapIndexed { i, bar -> if (i == 2) bar.copy(volume = 25) else bar },
            cacheable = true) }
        f.repair()
        val event = f.events.single()
        assertEquals(setOf(NativeCandleChange.HISTORICAL_CORRECTION, NativeCandleChange.HISTORICAL_INSERT), event.changes)
        assertEquals(f.bars[1].timeMs, event.firstAffected)
        assertEquals(f.bars[8].timeMs, event.lastAffected)
    }

    @Test fun duplicateHistoricalReplyDoesNotAdvanceAnyVersion() = runTest {
        val f = Changes()
        val original = f.repair()
        val again = f.repair()
        assertEquals(original.sourceRevision, again.sourceRevision)
        assertEquals(original.result.copy(requestStatistics = null), again.result.copy(requestStatistics = null))
        assertEquals(0, original.result.requestStatistics?.cachedBars)
        assertEquals(original.result.candles.size, again.result.requestStatistics?.cachedBars)
        assertTrue(f.events.isEmpty())
    }

    @Test fun confirmedRetractionSurvivesRestartAndStaleWebsocketTraffic() = runTest {
        val f = Changes()
        f.repair()
        val retracted = f.bars[3].timeMs
        val remaining = f.bars.filterNot { it.timeMs == retracted }
        f.reply = { _, _, _ -> HistoricalRangeResult(remaining, cacheable = true, removedBarTimes = setOf(retracted)) }
        assertEquals(remaining, f.repair().result.candles)
        assertEquals(setOf(NativeCandleChange.HISTORICAL_DELETE), f.events.single().changes)
        val restarted = f.cache()
        restarted.archive(f.identity, calendar, listOf(f.bars[3]), mapOf(retracted to null))
        assertEquals(remaining, restarted.read(f.month, frame, calendar, f.range).result.candles)
        assertEquals(1, f.events.size)
    }

    @Test fun sparseAndIncompleteRepliesCannotRetractVerifiedBars() = runTest {
        val f = Changes()
        f.repair()
        val missing = f.bars[3].timeMs
        val sparse = f.bars.filterNot { it.timeMs == missing }
        f.reply = { _, _, _ -> HistoricalRangeResult(sparse, cacheable = true) }
        assertEquals(f.bars, f.repair().result.candles)
        f.reply = { _, _, _ -> HistoricalRangeResult(sparse, removedBarTimes = setOf(missing)) }
        assertEquals(f.bars, f.repair().result.candles)
        assertTrue(f.events.isEmpty())
    }

    @Test fun verifiedBackfillCanRestoreAnExplicitlyRetractedBar() = runTest {
        val f = Changes()
        f.repair()
        val missing = f.bars[3].timeMs
        f.reply = { _, _, _ -> HistoricalRangeResult(emptyList(), cacheable = true, removedBarTimes = setOf(missing)) }
        f.repair()
        f.reply = { _, _, _ -> HistoricalRangeResult(f.bars, cacheable = true) }
        assertEquals(f.bars, f.repair().result.candles)
        assertEquals(listOf(NativeCandleChange.HISTORICAL_DELETE, NativeCandleChange.HISTORICAL_INSERT),
            f.events.map { it.changes.single() })
    }

    @Test fun previouslyUncachedOldMonthIsHistoricalWhenItsProductAlreadyHasAPublishedView() = runTest {
        val f = Changes()
        f.archive(8, 9)
        f.publishedThrough = f.bars[8].timeMs
        val old = contract(21, "MESU6").copy(year = 2026, month = 9)
        val window = CandleHistorySpan(start, start + 4 * step)
        val backfill = f.raw.read(old, frame, calendar, window)
        assertEquals(rows(old.broker.contractId, window.start, window.end), backfill.result.candles)
        assertEquals(old.broker, f.events.single().series.contract.broker)
        assertEquals(f.bars.drop(8), f.raw.read(f.month, frame, calendar, CandleHistorySpan(f.bars[8].timeMs, f.range.end)).result.candles)
    }

    @Test fun obsoleteProviderReplyCannotRevisePublishedHistory() = runTest {
        val f = Changes()
        f.repair()
        f.reply = { _, _, _ ->
            f.source = "md.new.tradovateapi.com"
            HistoricalRangeResult(f.bars.map { it.copy(volume = 999) }, cacheable = true)
        }
        assertTrue(f.repair().result.candles.isEmpty())
        assertTrue(f.events.isEmpty())
        f.source = host
        assertEquals(f.bars, f.raw.read(f.month, frame, calendar, f.range).result.candles)
    }
}
