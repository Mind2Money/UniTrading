package com.unitrading.broker

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.*
import kotlin.time.Instant

class NativeFuturesTest {
    private fun ms(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun date(value: String) = LocalDate.parse(value)
    private val product = FuturesProductId("CME", "ES", "America/Chicago")
    private fun month(id: Long, name: String, expiry: String): DatedFuturesContract {
        val end = date(expiry)
        return DatedFuturesContract(product, BrokerFuturesId("mock", 1, id + 10, id, name), end.year,
            end.month.ordinal + 1, end, cmeIndexLastTradeAt(end), 2, 25L, 50.0, "USD", true)
    }
    private val june = month(10, "ESM6", "2026-06-18")
    private val september = month(11, "ESU6", "2026-09-18")
    private val december = month(12, "ESZ6", "2026-12-18")
    private val march = month(13, "ESH7", "2027-03-19")
    private fun boundary(old: DatedFuturesContract, next: DatedFuturesContract, time: String, trade: String, prior: String) =
        FuturesRollBoundary(old, next, ms(time), date(trade), date(prior), "CME_CALENDAR", "sample")
    private val first = boundary(june, september, "2026-06-14T22:00:00Z", "2026-06-15", "2026-06-12")
    private val second = boundary(september, december, "2026-09-13T22:00:00Z", "2026-09-14", "2026-09-11")
    private val third = boundary(december, march, "2026-12-13T23:00:00Z", "2026-12-14", "2026-12-11")
    private val timeline = FuturesTimeline(june, listOf(first, second, third))

    private fun record(id: Long, roll: FuturesRollBoundary, delta: Long, observed: Long = roll.effectiveAt - 1): FuturesRollRecord {
        fun quote(who: BrokerFuturesId, value: Long) = FuturesReferenceQuote(who, roll.referenceDate, FuturesReferencePriceType.DAILY_CLOSE,
            value, "ETH", "fixture", observed)
        return FuturesRollRecord(id, FuturesRollEvidence(roll, quote(roll.old.broker, 600_000), quote(roll.next.broker, 600_000 + delta)), observed)
    }

    private fun daily(owner: DatedFuturesContract, day: String, price: Long, volume: Long): DatedFuturesBar {
        val stamp = nativeDateStamp(date(day))
        return DatedFuturesBar(owner.broker, Candle(stamp, price, price + 25, price - 25, price, volume),
            date(day), stamp + Timeframe.D1.millis, stamp, "fixture")
    }
    private val daily = listOf(daily(june, "2026-06-12", 600_000, 11), daily(september, "2026-09-11", 610_000, 12),
        daily(december, "2026-09-14", 612_000, 13), daily(march, "2026-12-14", 620_000, 14))

    @Test fun cmeDateClockExpiryAndVolumeEvidenceHaveSeparateBoundaries() {
        fun session(day: String, open: String, close: String) = FuturesExchangeSession(date(day), ms(open), ms(close))
        val friday = session("2026-12-11", "2026-12-10T23:00:00Z", "2026-12-11T22:00:00Z")
        val monday = session("2026-12-14", "2026-12-13T23:00:00Z", "2026-12-14T22:00:00Z")
        val tuesday = session("2026-12-15", "2026-12-14T23:00:00Z", "2026-12-15T22:00:00Z")
        val expiry = session("2026-12-18", "2026-12-17T23:00:00Z", "2026-12-18T22:00:00Z")
        val calendar = FuturesExchangeCalendar("test", listOf(friday, monday, tuesday, expiry))
        val registry = FuturesContractRegistry(product, "mock", "v1", friday.opensAt, expiry.closesAt, listOf(december, march))
        assertEquals(date("2026-06-15"), cmeIndexRollDate(2026, 6))
        assertEquals(date("2026-09-14"), cmeIndexRollDate(2026, 9))
        assertEquals(ms("2026-12-18T14:30:00Z"), december.lastTradeAt)
        assertEquals(ms("2026-06-18T13:30:00Z"), june.lastTradeAt)
        assertEquals(monday.opensAt, cmeExpectedRollOpen(december))
        val run = cmeCalendarTimeline(registry, calendar)
        assertEquals(december, run.at(monday.opensAt - 1))
        assertEquals(march, run.at(monday.opensAt))
        assertEquals(friday.tradingDate, run.boundaries.single().referenceDate)
        val volume = listOf(ConfirmedFuturesVolume(friday.tradingDate, 10, 11, friday.closesAt),
            ConfirmedFuturesVolume(monday.tradingDate, 20, 22, monday.closesAt))
        assertEquals(tuesday.opensAt, volumeRoll(december, march, calendar, volume, 2)?.effectiveAt)
        assertNull(volumeRoll(december, march, calendar, volume.dropLast(1), 2))
        assertNull(volumeRoll(december, march, calendar, listOf(volume.first().copy(availableAt = friday.closesAt - 1), volume.last()), 2))
        assertEquals(tuesday.opensAt, fixedTradingDaysRoll(december, march, calendar, 1)?.effectiveAt)
        assertFailsWith<IllegalArgumentException> {
            FuturesContractRegistry(product, "mock", "v1", friday.opensAt, expiry.closesAt,
                listOf(december, march.copy(broker = march.broker.copy(contractId = december.broker.contractId))))
        }
    }

    @Test fun cumulativePricesKeepRawVolumeAndRejectOtherMonthsAtTheSameTimestamp() {
        val records = listOf(record(1, first, 6_225), record(2, second, -2_500), record(3, third, 0))
        val other = daily[1].copy(contract = december.broker, candle = daily[1].candle.copy(volume = 800))
        val data = NativeFuturesHistory(timeline, daily.take(1) + other + daily.drop(1), Timeframe.D1, emptyList(), records)
        val end = ms("2026-12-16T18:00:00Z")
        val raw = data.project(Timeframe.D1, NativeFuturesMode.UNADJUSTED, end)
        val adj = data.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, end)
        assertEquals(daily.map { it.candle }, raw.candles)
        assertTrue(adj.adjustmentComplete)
        assertEquals(march, adj.active)
        assertEquals(listOf(3_725L, -2_500L, 0L, 0L), adj.candles.zip(raw.candles).map { (a, b) ->
            assertEquals(a.timeMs, b.timeMs)
            assertEquals(a.volume, b.volume)
            val delta = a.close - b.close
            assertEquals(listOf(delta, delta, delta), listOf(a.open - b.open, a.high - b.high, a.low - b.low))
            delta
        })
        assertEquals(50L, data.project(Timeframe.ofSeconds(40 * Timeframe.DAY), NativeFuturesMode.BACK_ADJUSTED, end)
            .candles.sumOf { it.volume ?: 0L })
    }

    @Test fun replayFiltersEffectiveTimeObservationTimeAndReferenceRevisions() {
        val observed = ms("2026-09-17T23:00:00Z")
        val revised = observed + 60_000
        val data = NativeFuturesHistory(timeline, daily, Timeframe.D1, emptyList(),
            listOf(record(1, first, 6_225), record(2, second, -2_500, observed), record(3, second, -2_525, revised), record(4, third, 500)))
        fun show(at: Long) = data.project(Timeframe.D1, NativeFuturesMode.BACK_ADJUSTED, at)
        val before = show(second.effectiveAt - 1)
        assertEquals(listOf(606_225L, 610_000L), before.candles.map { it.close })
        assertEquals(listOf(612_000L), show(observed - 1).candles.map { it.close })
        assertFalse(show(observed - 1).adjustmentComplete)
        assertEquals(603_725L, show(observed).candles.first().close)
        assertEquals(603_700L, show(revised).candles.first().close)
        assertEquals(before, show(second.effectiveAt - 1))
    }

    @Test fun calendarBucketsUseRebasedComponentsAndDoNotHideMissingRanges() {
        val records = listOf(record(1, first, 6_225), record(2, second, -2_500), record(3, third, 500))
        val end = ms("2026-12-16T18:00:00Z")
        val month = Timeframe.ofSeconds(30 * Timeframe.DAY)
        val week = Timeframe.ofSeconds(7 * Timeframe.DAY)
        val history = NativeFuturesHistory(timeline, daily, Timeframe.D1, emptyList(), records)
        val september = history.project(month, NativeFuturesMode.BACK_ADJUSTED, end).candles[1]
        assertEquals(nativeDateStamp(date("2026-09-01")), september.timeMs)
        assertEquals(Candle(september.timeMs, 608_000, 612_525, 607_975, 612_500, 25), september)
        val weeks = history.project(week, NativeFuturesMode.BACK_ADJUSTED, end).candles
        assertEquals(listOf("2026-06-08", "2026-09-07", "2026-09-14", "2026-12-14").map { nativeDateStamp(date(it)) }, weeks.map { it.timeMs })
        val gap = CandleHistorySpan(nativeDateStamp(date("2026-09-12")), nativeDateStamp(date("2026-09-14")))
        assertEquals(2, history.copy(missing = listOf(gap)).project(month, NativeFuturesMode.BACK_ADJUSTED, end).candles.size)
        assertEquals(daily.map { it.candle }, history.project(Timeframe.D1, NativeFuturesMode.UNADJUSTED, end).candles)
    }

    @Test fun supportedIntradayFramesFollowTheDatedExchangeOpenAndEarlyClose() {
        val session = ms("2026-12-13T23:00:00Z")
        val earlyClose = session + 4 * Timeframe.HOUR * 1000L + 30_000L
        val rows = List(24) { index ->
            val time = session + index * Timeframe.M1.millis
            DatedFuturesBar(march.broker, Candle(time, 600_000L + index, 600_020L + index, 599_975L - index, 600_005L + index, 3),
                third.tradingDate, time + Timeframe.M1.millis, session, "fixture", earlyClose)
        }
        val history = NativeFuturesHistory(timeline, rows, Timeframe.M1, emptyList(), listOf(record(1, third, 500)))
        val unchanged = history.project(Timeframe.M1, NativeFuturesMode.BACK_ADJUSTED, earlyClose).candles
        assertEquals(rows.map { it.candle }, unchanged)
        for (minutes in listOf(5, 15, 60, 240)) {
            val bucket = Timeframe.ofMinutes(minutes)
            val expected = rows.chunked(minutes).map { batch -> Candle(batch.first().candle.timeMs,
                batch.first().candle.open, batch.maxOf { it.candle.high }, batch.minOf { it.candle.low }, batch.last().candle.close,
                batch.sumOf { it.candle.volume ?: 0 }) }
            assertEquals(expected, history.project(bucket, NativeFuturesMode.BACK_ADJUSTED, earlyClose).candles)
        }
        assertEquals(Timeframe.H1, nativeSourceFrame(Timeframe.ofMinutes(240)))
        assertEquals(Timeframe.M15, nativeSourceFrame(Timeframe.ofMinutes(45)))
        assertEquals(Timeframe.ofSeconds(1), nativeSourceFrame(Timeframe.ofSeconds(7)))
    }

    @Test fun restartAndRepeatedEvidenceDoNotAccumulateTheAdjustment() = runTest {
        val store = object : CandleCacheStore {
            val values = mutableMapOf<String, String>()
            var fail = false
            override suspend fun read(key: String) = values[key]
            override suspend fun write(key: String, values: String) {
                check(!fail)
                this.values[key] = values
            }
        }
        val one = record(1, first, 6_225)
        val two = record(2, second, -2_500)
        val ledger = FuturesRollLedger(store, "ES")
        assertEquals(one, ledger.record(one.evidence, one.recordedAt))
        val resumed = FuturesRollLedger(store, "ES")
        val duplicated = one.evidence.copy(next = one.evidence.next.copy(availableAt = one.recordedAt + 500))
        assertEquals(one, resumed.record(duplicated, one.recordedAt + 500))
        store.fail = true
        assertFailsWith<IllegalStateException> { resumed.record(two.evidence, two.recordedAt) }
        assertEquals(listOf(one), resumed.snapshot())
        store.fail = false
        assertEquals(two, resumed.record(two.evidence, two.recordedAt))
        assertEquals(listOf(one, two), FuturesRollLedger(store, "ES").snapshot())
        assertFailsWith<IllegalArgumentException> { one.evidence.copy(next = one.evidence.next.copy(contract = march.broker)) }
        assertFailsWith<IllegalArgumentException> { one.evidence.copy(next = one.evidence.next.copy(type = FuturesReferencePriceType.SETTLEMENT)) }
    }

    @Test fun rollBatchHasOneCommitPointAndSeparateWritersKeepEarlierRows() = runTest {
        val store = object : CandleCacheStore {
            var document: String? = null
            var fail = false
            override suspend fun read(key: String) = document
            override suspend fun write(key: String, value: String) {
                check(!fail)
                document = value
            }
        }
        val a = FuturesRollLedger(store, "ES")
        val b = FuturesRollLedger(store, "ES")
        assertTrue(b.snapshot().isEmpty())
        val firstRecord = record(1, first, 40)
        val nextRecords = listOf(record(2, second, 50), record(3, third, -50))
        a.record(firstRecord.evidence, firstRecord.recordedAt)
        val cutoff = third.effectiveAt
        store.fail = true
        assertFailsWith<IllegalStateException> { b.commit(nextRecords.map { it.evidence }, cutoff) }
        assertEquals(listOf(firstRecord), FuturesRollLedger(store, "ES").snapshot())
        store.fail = false
        val committed = b.commit(nextRecords.map { it.evidence }, cutoff)
        assertEquals(listOf(2L, 3L), committed.map { it.generation })
        assertEquals(listOf(firstRecord) + committed, FuturesRollLedger(store, "ES").snapshot())
    }

    @Test fun revisingAnEarlierReferenceRebuildsOnlyTheAffectedCumulativePrefix() = runTest {
        val store = object : CandleCacheStore {
            var saved: String? = null
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, value: String) { saved = value }
        }
        val at = ms("2026-10-02T12:00:00Z")
        val ledger = FuturesRollLedger(store, "ES")
        val original = ledger.commit(listOf(record(1, first, 4_000).evidence, record(2, second, 5_000).evidence), at)
        val revisedEvidence = record(3, first, 4_500, at + 1_000).evidence
        val revised = ledger.record(revisedEvidence, at + 1_000)
        assertEquals(1L, revised.supersedes)
        assertEquals(revised, ledger.record(revisedEvidence, at + 2_000))
        val verified = FuturesRollLedger(store, "ES").snapshot()
        fun offsets(records: List<FuturesRollRecord>, end: Long) =
            timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, end).let { basis ->
                listOf(june, september, december).map { basis.offset(it.broker) }
            }
        assertEquals(listOf(9_000L, 5_000L, 0L), offsets(original, at))
        assertEquals(listOf(9_000L, 5_000L, 0L), offsets(verified, at))
        assertEquals(listOf(9_500L, 5_000L, 0L), offsets(verified, at + 1_000))
        assertEquals(original, verified.take(2))
        val data = NativeFuturesHistory(timeline, daily.take(3), Timeframe.D1, emptyList(), verified)
        assertEquals(daily.take(3).map { it.candle }, data.project(Timeframe.D1, NativeFuturesMode.UNADJUSTED, at + 1_000).candles)
    }

    @Test fun documentedMarketPublicationAndRevisionPublicationAreDistinctFromObservation() = runTest {
        val store = object : CandleCacheStore {
            var saved: String? = null
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, value: String) { saved = value }
        }
        val ledger = FuturesRollLedger(store, "ES")
        val cut = first.effectiveAt
        val original = record(1, first, 4_000, cut + 40_000).evidence.let {
            it.copy(old = it.old.copy(marketAvailableAt = cut - 500), next = it.next.copy(marketAvailableAt = cut - 500))
        }
        ledger.record(original, cut + 41_000)
        fun revision(release: Long?) = original.copy(
            old = original.old.copy(availableAt = cut + 80_000, revisionAvailableAt = release),
            next = original.next.copy(price = original.next.price + 500, availableAt = cut + 80_000, revisionAvailableAt = release))
        val withoutProof = ledger.record(revision(null), cut + 81_000)
        fun at(time: Long, records: List<FuturesRollRecord>) =
            timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, time).offset(june.broker)
        assertEquals(0L, at(cut - 1, ledger.snapshot()))
        assertEquals(4_000L, at(cut, ledger.snapshot()))
        assertEquals(4_000L, at(cut + 50_000, ledger.snapshot()))
        assertEquals(cut + 80_000, withoutProof.pointInTimeAvailableAt)
        val proof = revision(cut + 55_000)
        val documented = ledger.record(proof, cut + 82_000)
        assertEquals(cut + 55_000, documented.pointInTimeAvailableAt)
        assertEquals(4_000L, at(cut + 54_999, ledger.snapshot()))
        assertEquals(4_500L, at(cut + 55_000, ledger.snapshot()))
    }

    @Test fun anyStaleAccountMonthGenerationQuoteOrProductionRouteIsRefused() {
        val descriptor = BrokerDescriptor("mock", "Fixture", "", environment = BrokerEnvironment.REMOTE_DEMO)
        val cut = third.effectiveAt
        val before = NativeContinuousStatus(1, NativeRollPhase.ACTIVE, december.broker, march.broker, cut, cut,
            demoOrders = true, backAdjusted = true)
        val draft = OrderRequest(december.broker.symbol, Side.BUY, OrderKind.LIMIT, 100, 600_000, 599_000, 601_000,
            sourceSymbol = "ES1!", nativePin = before.executionPin("ES1!", "100"))
        assertEquals(december.broker, resolveNativeExecution(draft, before, descriptor, "100", cut - 1, 12, true, true))
        fun reject(status: NativeContinuousStatus? = before, venue: BrokerDescriptor = descriptor, account: String = "100",
            at: Long = cut - 1, id: Long = 12, quote: Boolean = true) {
            assertFailsWith<NativeExecutionRejected> { resolveNativeExecution(draft, status, venue, account, at, id, quote, true) }
        }
        reject(at = cut)
        reject(status = before.copy(generation = 2L))
        reject(status = before.copy(phase = NativeRollPhase.SWITCHING))
        reject(venue = descriptor.copy(environment = BrokerEnvironment.LIVE))
        reject(account = "101")
        reject(id = 13)
        reject(quote = false)
        reject(status = null)
    }

    @Test fun anAdjustedChartPriceIsAcceptedOnlyWhenTheBarBelongsToTheActualExecutionMonth() {
        val at = third.effectiveAt
        assertFalse(nativeChartPriceUsesExecutionMonth(timeline, march.broker, Timeframe.M1, at - 1))
        assertTrue(nativeChartPriceUsesExecutionMonth(timeline, march.broker, Timeframe.M1, at))
        assertFalse(nativeChartPriceUsesExecutionMonth(timeline, december.broker, Timeframe.M1, at))
        assertFalse(nativeChartPriceUsesExecutionMonth(null, march.broker, Timeframe.M1, at))
        assertFalse(nativeChartPriceUsesExecutionMonth(timeline, march.broker, Timeframe.M1, null))
        assertFalse(nativeChartPriceUsesExecutionMonth(timeline, march.broker, Timeframe.D1, nativeDateStamp(third.referenceDate)))
        assertTrue(nativeChartPriceUsesExecutionMonth(timeline, march.broker, Timeframe.D1, nativeDateStamp(third.tradingDate)))
    }
}
