package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

class AnalyticsHistoryTest {
    private fun ms(s: String) = Instant.parse(s).toEpochMilliseconds()
    private val scope = LedgerAccount(BrokerDescriptor("tradovate-demo-42", "TDV", "", environment = BrokerEnvironment.REMOTE_DEMO), "Sim", "SIM-A")
    private val contract = "MNQH7"
    private val spec = Instrument(contract, "MNQ", "Futures", 2, 25, 500_000, lotStepHundredths = 100)
    private val specs = mapOf(contract to spec)
    private var now = ms("2026-12-28T02:00:00Z")
    private val clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(now) }
    private val storage = MemorySnapshotStore()
    private val history = AnalyticsHistoryStore(storage, clock)
    private val preview = previewStatement(STATEMENT_SAMPLE, scope, "USD", specs, emptyList(), nowMs = now)
    private val row = preview.additions.single().let { it.copy(evidence = it.evidence!!.copy(source = TradeMatch.TDV_PAIR)) }
    private val span = HistoryRange(ms("2026-12-15T00:00:00Z"), ms("2026-12-16T00:00:00Z"))
    private fun provider(fetch: suspend (Long, Long) -> HistoryBatch) = object : AnalyticsHistoryProvider {
        override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch =
            fetch(fromMs, untilMs)
    }
    private fun loaded(store: AnalyticsHistoryStore = history) = store.books.value[scope.broker.id]?.get(scope.accountId) ?: HistoryBook()
    private fun verified(from: Long, until: Long) = HistoryBatch(from, until, pagesComplete = true, pages = 1, gap = null)
    private fun calendar(): CmeSnapshot {
        val products = listOf("CME" to "ES MES NQ MNQ RTY M2K 6A 6B 6C 6E 6J 6N 6S", "NYMEX" to "CL QM MCL",
            "CBOT" to "YM MYM ZN ZC", "COMEX" to "GC MGC SI SIL")
            .flatMap { (v, list) -> list.split(" ").map { "\"$v:$it\"" } }.joinToString(",")
        val days = (0..155).map { LocalDate(2026, 9, 1).plus(it, DateTimeUnit.DAY) }
            .filter { it.dayOfWeek.isoDayNumber <= 5 }.joinToString(",") {
                val begin = LocalDateTime(it.minus(1, DateTimeUnit.DAY), LocalTime(17, 0)).toInstant(chicagoZone).toEpochMilliseconds()
                val end = LocalDateTime(it, if (it == LocalDate(2026,11,27)) LocalTime(12,45) else LocalTime(16,0))
                    .toInstant(chicagoZone).toEpochMilliseconds()
                "[${it.toString().replace("-", "")},$begin,$end]"
            }
        return CmeTradingCalendars.parse("a".repeat(64), """{"schema":1,"groups":[{"products":[$products],"days":[$days]}]}""")
    }

    @Test fun overnightMonthEndAndBrokerDateTakePriorityOverNaturalDay() {
        val calendar = calendar()
        val trading = AnalysisDates(true, chicagoZone, calendar)
        val t = ms("2026-11-30T23:01:00Z")
        val first = row.evidence!!.first
        val execution = row.evidence!!.second.copy(timeMs = t)
        val close = row.copy(closedAtMs = t, evidence = TradeEvidence(first, execution, TradeMatch.TDV_PAIR))
        assertEquals(AssignedDate(LocalDate(2026,12,1), DateBasis.EXCHANGE), trading.close(close))
        assertEquals(LocalDate(2026,11,30), AnalysisDates(false, chicagoZone, calendar).close(close).date)
        val dated = close.copy(evidence = TradeEvidence(first, execution.copy(tradingDay = "2026-11-30"), TradeMatch.TDV_PAIR))
        assertEquals(AssignedDate(LocalDate(2026,11,30), DateBasis.BROKER), trading.close(dated))
        val ledger = analyticsLedger(scope, null, listOf(close), contract, LocalDate(2026,12,1), chicagoZone, trading)
        assertEquals(2, ledger.fills.size)
        assertEquals(2, ledger.orders.size)
    }

    @Test fun dstHalfDayAndWeekendUseActualBoundaries() {
        val dates = AnalysisDates(true, chicagoZone, calendar())
        assertEquals(ms("2026-10-25T22:00:00Z"), dates.window(LocalDate(2026,10,26), contract)?.fromMs)
        assertEquals(ms("2026-11-01T23:00:00Z"), dates.window(LocalDate(2026,11,2), contract)?.fromMs)
        val early = ms("2026-11-27T18:45:00Z")
        assertEquals(early, dates.window(LocalDate(2026,11,27), contract)?.untilMs)
        assertEquals(DateBasis.EXCHANGE, dates.assign(contract, early - 1).basis)
        assertEquals(DateBasis.FALLBACK, dates.assign(contract, early).basis)
        assertNull(dates.window(LocalDate(2026,11,28), contract))
        assertEquals(DateBasis.TEMPLATE, dates.assign(contract, ms("2026-03-08T22:01:00Z")).basis)
        assertEquals(LocalDate(2026,3,9), dates.assign(contract, ms("2026-03-08T22:01:00Z")).date)
    }

    @Test fun allContractsUseCmeSessionsAcrossHolidaysAndUnknownSymbols() {
        val dates = AnalysisDates(true, chicagoZone, calendar())
        val holiday = LocalDate(2026,11,27)
        assertEquals(dates.window(holiday, contract), dates.window(holiday, null))
        assertEquals(ms("2026-11-27T18:45:00Z"), dates.window(holiday, null)?.untilMs)
        assertNull(dates.window(LocalDate(2026,11,28), null))
        val overnight = ms("2026-11-30T23:01:00Z")
        assertEquals(AssignedDate(LocalDate(2026,12,1), DateBasis.TEMPLATE), dates.assign("UNLISTEDZ6", overnight))
        val month = LocalDate(2026,12,1)
        val sundayMorning = ms("2026-12-27T11:18:26Z")
        val monthCheck = assertNotNull(dates.query(month, null, null, true, sundayMorning))
        assertFalse(monthCheck.archived)
        assertEquals("CME", monthCheck.basis)
        assertEquals(ms("2026-12-26T23:00:00Z"), monthCheck.fromMs)
    }

    @Test fun zeroFillsRequiresCompleteVerifiedHistoryForThatContract() {
        val d = LocalDate(2026,12,15)
        val dates = AnalysisDates(false, TimeZone.UTC, calendar())
        fun state(book: HistoryBook, fills: List<Execution> = emptyList()) =
            calendarCoverage(dates, book, contract, LocalDate(2026,12,1), now, emptyMap(), fills).getValue(d)
        val stamp = HistoryCheck(contract, span.fromMs, span.untilMs, now, 1, true, null, 0)
        assertEquals(DateCoverage.MISSING, state(HistoryBook()))
        assertEquals(DateCoverage.MISSING, state(HistoryBook(listOf(stamp.copy(symbol = "MESH7")))))
        for (bad in listOf(stamp.copy(pagesComplete = false), stamp.copy(untilMs = span.untilMs - 1),
            stamp.copy(gap = HistoryGap.FAILED), stamp.copy(gap = HistoryGap.WINDOW), stamp.copy(pages = 0))) {
            assertEquals(DateCoverage.PARTIAL, state(HistoryBook(listOf(bad))))
        }
        assertEquals(DateCoverage.EMPTY, state(HistoryBook(listOf(stamp.copy(symbol = null)))))
        assertEquals(DateCoverage.FILLS, state(HistoryBook(listOf(stamp)), listOf(row.evidence!!.first)))
        assertEquals(listOf(span), HistoryBook(listOf(stamp)).missing(null, span))
    }

    @Test fun monthAndOvernightNeighborsDoNotSupplyAnotherDatesResultOrCooldown() = runTest {
        now = ms("2026-12-27T11:18:26Z")
        val dates = AnalysisDates(true, chicagoZone, calendar())
        val month = LocalDate(2026, 12, 1)
        fun query(day: Int?) = checkNotNull(dates.query(month, day?.let { LocalDate(2026, 12, it) }, null, false, now))
        val calls = mutableListOf<HistoryRange>()
        val source = provider { a,b -> calls += HistoryRange(a,b); HistoryBatch(a, b, pages = 1) }
        for (day in listOf(null, 16, 25, 24)) {
            val selected = query(day)
            assertNull(loaded().last(selected))
            assertEquals(HistoryResult.SAVED, history.check(scope, selected, source))
            val last = assertNotNull(loaded().last(selected))
            assertEquals(selected.target.fromMs, last.fromMs)
            assertEquals(minOf(now, selected.target.untilMs), last.untilMs)
            now += 1000L
            assertEquals(HistoryResult.COOLDOWN, history.check(scope, query(day), source))
        }
        assertEquals(4, calls.size)
        assertEquals(ms("2026-12-15T23:00:00Z"), calls[1].fromMs)
        assertEquals(ms("2026-12-23T23:00:00Z"), calls.last().fromMs)
        assertEquals(ms("2026-12-24T22:00:00Z"), calls.last().untilMs)
        assertFalse(calls[2].overlaps(calls[3]))
        assertFalse(loaded().hasEvidence(null, query(23).target))
        val restored = AnalyticsHistoryStore(storage, clock)
        restored.load()
        assertEquals(HistoryResult.COOLDOWN, restored.check(scope, query(null), source))
        assertEquals(HistoryResult.COOLDOWN, restored.check(scope, query(25), source))
        assertNull(loaded(restored).last(query(25).copy(basis = "UTC")))
        assertEquals(HistoryResult.SAVED, restored.check(scope.copy(accountId = "SIM-B"), query(25), source))
        now += 30_000L
        assertEquals(HistoryResult.SAVED, restored.check(scope, query(25), source))
        assertEquals(6, calls.size)
        assertEquals(4, loaded(restored).checks.size)
    }

    @Test fun tdvSkipsArchivesAndSharesOnlyTheSameCurrentSessionRead() = runTest {
        val dates = AnalysisDates(true, chicagoZone, calendar())
        val month = LocalDate(2026, 12, 1)
        fun query(day: Int?) = checkNotNull(dates.query(month, day?.let { LocalDate(2026, 12, it) }, null, true, now))
        val calls = mutableListOf<HistoryRange>()
        val source = provider { a,b -> calls += HistoryRange(a,b); HistoryBatch(a, b, pages = 1) }
        now = ms("2026-12-27T11:18:26Z")
        for (day in listOf(16, 24, 25)) {
            assertTrue(query(day).archived)
            assertEquals(HistoryResult.ARCHIVED, history.check(scope, query(day), source))
        }
        assertTrue(calls.isEmpty())
        now = ms("2026-12-28T02:00:00Z") // Sunday evening in Chicago belongs to Monday.
        val open = ms("2026-12-27T23:00:00Z")
        assertNull(dates.query(month, LocalDate(2026,12,27), null, true, now)) // no Sunday CME trade date
        val civil = AnalysisDates(false, chicagoZone, calendar())
        val sunday = assertNotNull(civil.query(month, LocalDate(2026,12,27), null, true, now))
        assertEquals(open, sunday.fromMs)
        assertFalse(sunday.archived)
        assertEquals(HistoryResult.SAVED, history.check(scope, query(null), source))
        assertEquals(listOf(HistoryRange(open, now)), calls)
        now += 1_000L
        assertNull(loaded().last(query(28)))
        assertEquals(HistoryResult.COOLDOWN, history.check(scope, query(28), source))
        assertEquals(HistoryResult.COOLDOWN, history.check(scope, sunday, source))
        assertEquals(1, calls.size)
        now += 29_000L
        assertEquals(HistoryResult.SAVED, history.check(scope, query(28), source))
        assertEquals(2, calls.size)
        assertFalse(loaded().last(query(28))!!.complete)
    }

    @Test fun sessionRolloverAndClockRollbackDoNotReuseTheOldCooldown() = runTest {
        val dates = AnalysisDates(true, chicagoZone, calendar())
        val month = LocalDate(2026,12,1)
        fun query(day: LocalDate? = null) = checkNotNull(dates.query(month, day, null, true, now))
        now = ms("2026-12-28T22:59:59Z")
        val old = query()
        val source = provider { a,b -> HistoryBatch(a, b, pages = 1) }
        assertEquals(HistoryResult.SAVED, history.check(scope, old, source))
        assertTrue(loaded().retryAt(old, now) > now)
        assertEquals(0L, loaded().retryAt(old, now - 3_600_000L))
        now += 2000L
        assertTrue(query(LocalDate(2026,12,28)).archived)
        assertNotEquals(old.sessionStartMs, query().sessionStartMs)
        assertNull(loaded().last(query()))
        assertEquals(HistoryResult.SAVED, history.check(scope, query(), source))
        assertEquals(ms("2026-12-28T23:00:00Z"), loaded().last(query())?.fromMs)
    }

    @Test fun loginRateLimitStillSpansDatesAndExpiresWithoutAutomaticRetries() = runTest {
        var calls = 0
        val source = provider { a,b -> calls++; HistoryBatch(a, b, gap = HistoryGap.RATE_LIMIT) }
        val other = HistoryRange(span.untilMs, span.untilMs + 10_000L)
        assertEquals(HistoryResult.SAVED, history.check(scope, contract, span, source))
        now += 59_999L
        assertEquals(HistoryResult.COOLDOWN, history.check(scope, null, other, source))
        assertEquals(HistoryResult.COOLDOWN, history.check(scope, contract, span, source))
        assertEquals(1, calls)
        now++
        assertEquals(HistoryResult.SAVED, history.check(scope, null, other, source))
        assertEquals(2, calls)
    }

    @Test fun oldCacheWithoutSelectionKeepsCoverageButCannotBorrowStatus() = runTest {
        val old = HistoryCheck(null, span.fromMs, span.untilMs, now, 1, true, null, 0)
        val previous = mapOf(scope.broker.id to mapOf(scope.accountId to HistoryBook(listOf(old))))
        val json = kotlinx.serialization.json.Json.encodeToString(previous)
        assertFalse(json.contains("query"))
        storage.write("analytics-history-v1", json)
        history.load()
        assertNull(loaded().last(HistoryQuery(null, span)))
        assertTrue(loaded().missing(contract, span).isEmpty())
    }

    @Test fun overlappingQueriesOnlyFetchUncoveredTailAndDoNotResubmit() = runTest {
        val calls = mutableListOf<HistoryRange>()
        val source = provider { a, b -> calls += HistoryRange(a, b); verified(a,b) }
        val mid = span.fromMs + 100000
        assertEquals(HistoryResult.SAVED, history.check(scope, null, HistoryRange(span.fromMs,mid),source))
        now += 35_000
        assertEquals(HistoryResult.SAVED, history.check(scope, contract, span, source))
        assertEquals(HistoryResult.COVERED, history.check(scope, contract, span, source))
        assertEquals(listOf(HistoryRange(span.fromMs,mid), HistoryRange(mid,span.untilMs)), calls)
        val restored = AnalyticsHistoryStore(storage, clock)
        restored.load()
        assertTrue(loaded(restored).missing(contract, span).isEmpty())
        assertEquals(listOf(HistoryRange(mid, span.untilMs)), loaded(restored).missing("MESH7", span))
    }

    @Test fun startupAndRepeatedLoadsTrimFillsAndCoverageWithoutLosingEvidenceOrCertifyingAnEmptyDay() = runTest {
        val pair = checkNotNull(row.evidence)
        val source = provider { a,b -> verified(a,b).copy(trades = listOf(row), executions = listOf(pair.first, pair.second)) }
        assertEquals(HistoryResult.SAVED, history.check(scope, contract, span, source))
        now = ms("2027-06-15T15:05:00Z") // The close is exactly six months old. Its opening leg is older.
        val cache = AnalyticsTradeCache(storage, clock)
        cache.pruneInBackground().join()
        val retained = loaded(cache.history)
        assertEquals(listOf(row), retained.trades)
        assertEquals(listOf(pair.second), retained.executions)
        assertEquals(1, retained.checks.single().fills)
        assertEquals(listOf(HistoryRange(span.fromMs, row.closedAtMs)), retained.missing(contract, span))
        now++
        cache.history.load()
        val trimmed = loaded(cache.history)
        assertTrue(trimmed.trades.isEmpty() && trimmed.executions.isEmpty())
        assertEquals(0, trimmed.checks.single().fills)
        val dates = AnalysisDates(false, TimeZone.UTC, calendar())
        val statuses = calendarCoverage(dates, trimmed, contract, LocalDate(2026,12,1), now, emptyMap(), emptyList())
        assertEquals(DateCoverage.PARTIAL, statuses[LocalDate(2026,12,15)])
        now = ms("2027-06-16T00:00:00Z")
        cache.prune()
        assertTrue(cache.history.books.value.isEmpty())
        assertEquals("{}", storage.read("analytics-history-v1"))
    }

    @Test fun expiredQueriesAreLocalAndCrossingQueriesOnlyAskForTheRetainedInterval() = runTest {
        val requests = mutableListOf<HistoryRange>()
        val source = provider { a,b -> requests += HistoryRange(a,b); verified(a,b) }
        now = ms("2027-06-15T15:05:00Z")
        val expired = HistoryRange(span.fromMs, row.closedAtMs)
        assertEquals(HistoryResult.EXPIRED, history.check(scope, contract, expired, source))
        assertTrue(requests.isEmpty())
        assertEquals(HistoryResult.SAVED, history.check(scope, contract, span, source))
        assertEquals(listOf(HistoryRange(row.closedAtMs, span.untilMs)), requests)
        assertEquals(listOf(expired), loaded().missing(contract, span))
    }

    @Test fun statementExpiryIsRecheckedAtConfirmationAndPersistsAcrossRestarts() = runTest {
        suspend fun add() = history.confirm(scope, preview, STATEMENT_SAMPLE, "USD", specs, { emptyList() }, { emptyList() })
        now = ms("2027-06-15T15:05:00Z")
        assertEquals(HistoryResult.SAVED, add())
        assertEquals(preview.additions, loaded().trades)
        now++
        val restored = AnalyticsHistoryStore(storage, clock)
        restored.load()
        assertTrue(restored.books.value.isEmpty())
        assertEquals("{}", storage.read("analytics-history-v1"))
        assertEquals(HistoryResult.STALE, add())
        assertTrue(history.books.value.isEmpty())
    }

    @Test fun partialReadAndRetryNeverCountTheSamePairTwice() = runTest {
        val source = provider { a,b -> HistoryBatch(a,b,listOf(row), listOf(row.evidence!!.first), pages = 1) }
        assertEquals(HistoryResult.SAVED, history.check(scope, null, span, source))
        assertEquals(HistoryResult.COOLDOWN, history.check(scope, null, span, source))
        assertEquals(HistoryResult.SAVED, history.check(scope, contract, span, source))
        now += 60_000
        history.check(scope, null, span, source)
        val book = loaded()
        assertEquals(1, book.trades.size)
        assertEquals(1, book.executions.size)
        assertEquals(listOf(span), book.missing(contract, span))
        assertEquals(listOf(row), mergeHistory(listOf(row), book.trades).rows)
        val forged = row.copy(id = "renamed", netPnlMicros = 1L)
        val conflict = mergeHistory(book.trades, listOf(forged))
        assertEquals(1, conflict.conflicts)
        assertEquals(listOf(row), conflict.rows)
        assertEquals(listOf(row), mergeHistory(listOf(row.copy(feesMicros = null, netPnlMicros = null)), listOf(row)).rows)
        assertEquals(listOf(row), mergeHistory(listOf(row), preview.additions).rows)
    }

    @Test fun clippedRangeAndUnavailableOrFailedProviderKeepGapReasons() = runTest {
        val cut = span.fromMs + 5000L
        history.check(scope, contract, span, provider { _,b -> verified(cut,b) })
        assertEquals(HistoryGap.WINDOW, loaded().checks.first().gap)
        assertEquals(listOf(HistoryRange(span.fromMs,cut)), loaded().missing(contract,span))
        now += 60_000
        history.check(scope, contract, span, null)
        assertEquals(HistoryGap.UNAVAILABLE, loaded().checks.last().gap)
        now += 60_000
        history.check(scope, contract, span, provider { _,_ -> error("offline") })
        assertEquals(HistoryGap.FAILED, loaded().checks.last().gap)
        assertFalse(loaded().checks.last().complete)
    }

    @Test fun inFlightDedupAndForgettingALoginBlockLateResponses() = runTest {
        val entered = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val source = provider { a,b -> entered.complete(Unit); leave.await(); verified(a,b).copy(trades = listOf(row)) }
        val first = async { history.check(scope, contract, span, source) }
        entered.await()
        assertEquals(HistoryResult.BUSY, history.check(scope, contract, span, source))
        history.clear(scope.broker.id)
        leave.complete(Unit)
        assertEquals(HistoryResult.STALE, first.await())
        assertTrue(history.books.value.isEmpty())
    }

    @Test fun importChecksAgainIsAccountScopedAndCannotCertifyCoverage() = runTest {
        suspend fun add() = history.confirm(scope, preview, STATEMENT_SAMPLE, "USD", specs, { emptyList() }, { emptyList() })
        assertEquals(HistoryResult.SAVED, add())
        assertEquals(HistoryResult.STALE, add())
        assertEquals(1, loaded().trades.size)
        assertEquals(listOf(span), loaded().missing(contract, span))
        assertNull(history.books.value[scope.broker.id]?.get("SIM-B"))
        val other = scope.copy(broker = scope.broker.copy(id = "other"))
        history.check(other, null, span, provider { a,b -> verified(a,b) })
        assertTrue(history.books.value.getValue("other").getValue("SIM-A").trades.isEmpty())
        AnalyticsTradeCache(storage, clock).clear()
        val restart = AnalyticsHistoryStore(storage, clock)
        restart.load()
        assertTrue(restart.books.value.isEmpty())
    }
}
