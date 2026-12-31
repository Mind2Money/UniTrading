package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.diagnostics.ApiRequestLog
import com.unitrading.broker.diagnostics.RequestJournal
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicLedgerTest {
    private class Disk : CandleCacheStore {
        val files = mutableMapOf<String, String>()
        val writes = mutableListOf<String>()
        var failCommit = false
        override suspend fun read(key: String) = files[key]
        override suspend fun write(key: String, value: String) {
            if (failCommit && "-index-" in key) error("interrupted")
            files[key] = value
            writes += key
        }
    }

    private val disk = Disk()
    private val symbol = "MNQH7"
    private val m1 = symbol to Timeframe.M1
    private val step = m1.second.millis
    private val t = Instant.parse("2026-12-29T15:00:00Z").toEpochMilliseconds()
    private val at = t + 10 * Timeframe.D1.millis
    private val old = Candle(t, 2800000, 2800500, 2799700, 2800300, 100)
    private val corrected = old.copy(high = 2800400, volume = 80)
    private fun ledger() = RithmicCloseChecks(disk, "test", 4000)
    private fun proof(bar: Candle, revision: Long = cacheRevision(), source: CloseSource = CloseSource.HISTORY) =
        CheckedClose(bar, bar, at, source, revision, revision)
    private suspend fun write(key: ReviewKey, vararg prices: CheckedClose) {
        val checks = ledger()
        checks.accept(key, prices.toList())
        checks.save(key, checks.capture(key))
    }

    @Test fun oldChartsAndOldMinuteBasisCanOnlySeedRepairTimes() = runTest {
        CandleCache(disk, "rithmic-v4-test").write(m1, listOf(old))
        CandleCache(disk, "rithmic-basis-v1-test").write(m1, listOf(old.copy(timeMs = t + step)))
        val first = ledger().inspect(m1, at)
        assertTrue(first.rows.isEmpty())
        assertEquals(listOf(t, t + step), first.pending)
        val key = symbol to Timeframe.M5
        val suffix = disk.files.keys.first().substringAfter("rithmic-v4-test-").substringBeforeLast("-")
        disk.files["candles-v1-rithmic-checked-v3-test-$suffix-5"] = Json.encodeToString(
            CloseJournal(3, symbol, key.second.millis, listOf(proof(old)), emptyList(), emptyList(), listOf(t)))
        assertEquals(CloseInspection(pending = listOf(t)), ledger().inspect(key, at))
        write(m1, proof(corrected))
        assertEquals(listOf(corrected), RithmicBasisCache(disk, "test", 4000, CandleCache(disk, "rithmic-v4-test"))
            .read(m1, at))
    }

    @Test fun olderRequestFinishingLastAndLateNativeCloseCannotRevertHistory() = runTest {
        val older = proof(old)
        write(m1, proof(corrected))
        write(m1, older)
        write(m1, proof(old, source = CloseSource.TAPE_AND_CLOSE))
        assertEquals(listOf(corrected), ledger().inspect(m1, at).rows)
        assertTrue(ledger().inspect("@MNQ" to Timeframe.M1, at).rows.isEmpty())
        assertTrue(ledger().inspect("MNQM7" to Timeframe.M1, at).rows.isEmpty())
    }

    @Test fun failedIndexWritePreservesLastCommittedSlotAndRetryPublishesCorrection() = runTest {
        write(m1, proof(old))
        disk.failCommit = true
        assertFailsWith<IllegalStateException> { write(m1, proof(corrected)) }
        assertEquals(listOf(old), ledger().inspect(m1, at).rows)
        disk.failCommit = false
        write(m1, proof(corrected))
        assertEquals(listOf(corrected), ledger().inspect(m1, at).rows)
    }

    @Test fun correctionWritesOnlyOneDayAndTruncatedPageCannotPoisonAnotherDay() = runTest {
        val second = old.copy(timeMs = t + Timeframe.D1.millis)
        write(m1, proof(old), proof(second))
        disk.writes.clear()
        write(m1, proof(corrected))
        assertEquals(2, disk.writes.size)
        assertTrue("20261229" in disk.writes.first())
        assertTrue("-index-" in disk.writes.last())
        disk.files[disk.writes.first()] = "{"
        val read = ledger().inspect(m1, at)
        assertEquals(listOf(second), read.rows)
        assertEquals(listOf(t), read.pending)
        assertEquals(listOf(t), read.conflicts)
    }

    @Test fun oneMinuteInvalidatesOnlyItsOwnParentsEvenIfTheyWereClosedAtTheTime() = runTest {
        val frames = listOf(3, 5, 15, 30, 60).map { Timeframe.ofMinutes(it) }
        write(m1, proof(old))
        for (frame in frames) write(symbol to frame, proof(old, source = CloseSource.NATIVE_AND_MINUTES),
            proof(old.copy(timeMs = t + frame.millis), source = CloseSource.NATIVE_AND_MINUTES))
        write(m1, proof(old))
        for (frame in frames) assertEquals(2, ledger().inspect(symbol to frame, at).rows.size)
        write(m1, proof(corrected))
        for (frame in frames) {
            val result = ledger().inspect(symbol to frame, at)
            assertEquals(listOf(t + frame.millis), result.rows.map { it.timeMs })
            assertEquals(listOf(t), result.pending)
            write(symbol to frame, proof(corrected, source = CloseSource.NATIVE_AND_MINUTES))
            assertEquals(corrected, ledger().inspect(symbol to frame, at).rows.first())
        }
    }

    @Test fun staleDerivedPagesAreRemovedAcrossSessionsWithoutReadingOtherContracts() = runTest {
        write(m1, proof(old))
        val pages = RithmicDerivedPages(disk, "test", 4000)
        val date = tradingDateMarker(symbol, t)!!
        val regular = RithmicDerivedPages(disk, "test", 4000, "rth")
        val keys = listOf(120, 240, 720, 1440, 10080).map { symbol to Timeframe.ofMinutes(it) }
        for (key in keys) {
            val start = when (key.second) {
                Timeframe.D1 -> date
                Timeframe.W1 -> tradingWeekStart(date)
                else -> CmeTradingCalendars.snapshots.value.session(symbol, t)!!.bucketStart(t, key.second)
            }
            pages.save(key, listOf(old.copy(timeMs = start)), at)
            assertEquals(1, pages.history(key, at).candles.size, key.toString())
        }
        val rth = symbol to Timeframe.M15
        regular.save(rth, listOf(old), at)
        assertEquals(listOf(old), regular.history(rth, at).candles)
        write(m1, proof(corrected))
        for (key in keys) assertTrue(pages.history(key, at).candles.isEmpty(), key.toString())
        assertTrue(regular.history(rth, at).candles.isEmpty())
    }

    @Test fun unknownMinuteStaysUncoveredAndNoFlatCandleIsInvented() = runTest {
        val last = old.copy(timeMs = t + 2 * step)
        write(m1, proof(old), proof(last))
        val rows = ledger().inspect(m1, at).rows
        assertEquals(listOf(CandleHistorySpan(t, t + step), CandleHistorySpan(t + 2 * step, t + 3 * step)),
            certifiedCoverage(m1, rows))
        assertNull(aggregateComplete(t, t + 3 * step, rows.associateBy { it.timeMs }))
        assertNull(aggregateComplete(t, t + step, mapOf(t to old.copy(volume = null))))
    }

    @Test fun exchangeAndCalendarChangeInvalidateProofButNotAnotherSymbol() = runTest {
        val checks = ledger()
        checks.pages.bind(symbol, "CME")
        checks.accept(m1, listOf(proof(old)))
        checks.save(m1, checks.capture(m1))
        val wrong = ledger()
        wrong.pages.bind(symbol, "OTHER")
        assertEquals(listOf(t), wrong.inspect(m1, at).pending)
        val page = disk.files.keys.single { "-index-" !in it }
        val journal = Json.decodeFromString<CloseJournal>(disk.files.getValue(page))
        disk.files[page] = Json.encodeToString(journal.copy(calendar = "obsolete"))
        assertEquals(listOf(t), ledger().inspect(m1, at).pending)
        assertTrue(ledger().inspect(m1, at).rows.isEmpty())
    }

    @Test fun nativeCloseCannotActAsItsOwnTradeWitness() {
        val source = RithmicIntraday(t - 1000)
        source.trade(MarketTrade(t, old.open, 40))
        source.trade(MarketTrade(t + 1000, old.high, 20))
        source.trade(MarketTrade(t + 2000, old.low, 30))
        source.trade(MarketTrade(t + 3000, old.close, 10))
        assertEquals(old, source.observedMinute(t))
        source.close(corrected)
        assertEquals(old, source.observedMinute(t))
        assertEquals(corrected, source.officialMinute(t))
        assertNull(RithmicIntraday(t + 23_000).observedMinute(t))
    }

    @Test fun concurrentReviewsCoalesceOnlyInsideOneContractAndConnection() = runTest {
        val pool = RithmicMinuteBatch()
        val session = Any()
        val calls = mutableListOf<CandleHistorySpan>()
        suspend fun query(start: Long, end: Long, name: String = symbol, epoch: Long = 1, retry: Int = 0) =
            pool.read(name, epoch, session, retry, CandleHistorySpan(start, end)) { span ->
                calls.add(span)
                listOf(old, old.copy(timeMs = t + step))
            }!!
        val a = async { query(t, t + step) }
        val b = async { query(t, t + 2 * step) }
        assertEquals(listOf(old), a.await().rows)
        assertEquals(2, b.await().rows.size)
        assertEquals(a.await().revision, b.await().revision)
        assertEquals(listOf(CandleHistorySpan(t, t + 2 * step)), calls)
        awaitAll(async { query(t, t + step, "@MNQ") }, async { query(t, t + step, epoch = 2) },
            async { query(t, t + step) }, async { query(t, t + step, retry = 1) })
        assertEquals(5, calls.size)
    }

    @Test fun singleBarTraceIsBoundedRedactedAndScopedToTheLogSession() {
        val previous = ApiRequestLog.journal
        try {
            ApiRequestLog.install(RequestJournal(10))
            repeat(520) { RithmicCacheDiagnostics.trace(m1, t, ReviewEvent.CORRECTED, old, corrected, CloseSource.HISTORY) }
            val rows = RithmicCacheDiagnostics.csvRows()
            assertEquals(512, rows.size)
            assertTrue(rows.all { symbol !in it && "2800500" !in it && ",CORRECTED,HISTORY,HV,1" in it })
            ApiRequestLog.install(RequestJournal(10))
            assertTrue(RithmicCacheDiagnostics.csvRows().isEmpty())
        } finally { ApiRequestLog.install(previous) }
    }
}
