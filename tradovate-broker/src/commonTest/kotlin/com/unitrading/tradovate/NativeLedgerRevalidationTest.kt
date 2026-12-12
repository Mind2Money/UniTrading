package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.*
import kotlin.time.Instant

class NativeLedgerRevalidationTest {
    private fun ms(value: String) = Instant.parse(value).toEpochMilliseconds()
    private val product = FuturesProductId("CME", "MES", "America/Chicago")
    private val market = "fixture-market"
    private fun month(id: Long, name: String, expiry: String): DatedFuturesContract {
        val end = LocalDate.parse(expiry)
        return DatedFuturesContract(product, BrokerFuturesId("demo-fixture", 2, id + 100, id, name), end.year,
            end.month.ordinal + 1, end, cmeIndexLastTradeAt(end), 2, 25L, 5.0, "USD", true)
    }
    private fun session(day: String, open: String, close: String) = FuturesExchangeSession(LocalDate.parse(day), ms(open), ms(close))

    @Test fun onlyTheChosenReferenceIsDownloadedAndItsOldValueRemainsReplayable() = runTest {
        val contracts = listOf(month(13, "MESU6", "2026-09-18"), month(14, "MESZ6", "2026-12-18"), month(15, "MESH7", "2027-03-19"))
        val sessions = listOf(
            session("2026-09-11", "2026-09-10T22:00:00Z", "2026-09-11T21:00:00Z"),
            session("2026-09-14", "2026-09-13T22:00:00Z", "2026-09-14T21:00:00Z"),
            session("2026-12-11", "2026-12-10T23:00:00Z", "2026-12-11T22:00:00Z"),
            session("2026-12-14", "2026-12-13T23:00:00Z", "2026-12-14T22:00:00Z"))
        var clock = ms("2026-12-15T12:00:00Z")
        val directory = NativeTradovateDirectory(FuturesContractRegistry(product, "demo-fixture", "fixture", clock,
            clock + 300_000, contracts), FuturesExchangeCalendar("fixture", sessions), emptyMap())
        val first = directory.timeline.boundaries.first()
        val second = directory.timeline.boundaries.last()
        assertNotEquals(first, second)
        var revision = false
        val reads = mutableListOf<Pair<Long, Long>>()
        val store = object : CandleCacheStore {
            val values = mutableMapOf<String, String>()
            override suspend fun read(key: String) = values[key]
            override suspend fun write(key: String, value: String) { values[key] = value }
        }
        val history = TradovateNativeHistory(store, "demo-fixture", { clock }, { market }, market) { dated, frame, from, until ->
            assertEquals(Timeframe.D1, frame)
            assertEquals(Timeframe.D1.millis, until - from)
            val id = dated.broker.contractId
            reads += id to from
            val close = 550_000L + when {
                id == 13L -> 0
                id == 14L && from == nativeDateStamp(first.referenceDate) -> if (revision) 4_500 else 4_000
                id == 14L -> 2_000
                else -> 7_000
            }
            HistoricalRangeResult(listOf(Candle(from, close, close, close, close, 1_500)), cacheable = true)
        }
        val before = history.refreshLedger(directory, clock, refreshLatest = false)
        assertEquals(listOf(4_000L, 5_000L), before.map { it.evidence.difference })
        val oldClock = clock
        clock += 12_000
        revision = true
        reads.clear()
        val after = history.refreshLedger(directory, clock, refreshLatest = false, revalidateAt = first.effectiveAt)
        assertEquals(listOf(13L, 14L).map { it to nativeDateStamp(first.referenceDate) }, reads)
        assertEquals(before, after.take(2))
        assertEquals(4_500L, after.last().evidence.difference)
        assertEquals(before.first().generation, after.last().supersedes)
        assertEquals(9_000L, directory.timeline.priceBasis(after, NativeFuturesMode.BACK_ADJUSTED, oldClock).offset(contracts.first().broker))
        val new = directory.timeline.priceBasis(after, NativeFuturesMode.BACK_ADJUSTED, clock)
        assertEquals(9_500L, new.offset(contracts.first().broker))
        assertEquals(5_000L, new.offset(contracts[1].broker))
        assertEquals(15L, new.active?.broker?.contractId)
        assertEquals(after, history.refreshLedger(directory, clock, refreshLatest = false, revalidateAt = first.effectiveAt))
        assertFailsWith<IllegalArgumentException> { history.refreshLedger(directory, clock, false, first.effectiveAt + 1) }
    }
}
