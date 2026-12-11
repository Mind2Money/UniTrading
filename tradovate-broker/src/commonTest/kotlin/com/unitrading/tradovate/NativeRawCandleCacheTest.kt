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
}
