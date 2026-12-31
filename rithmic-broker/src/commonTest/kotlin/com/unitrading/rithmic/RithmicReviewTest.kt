package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicReviewTest {
    private val symbol = "@MNQ"
    private val frame = Timeframe.M5
    private val key = symbol to frame
    private val step = frame.millis
    private val boundary = Instant.parse("2026-12-29T03:30:00Z").toEpochMilliseconds()
    private var clock = boundary + 15_000L
    private val disk = object : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }
    private val cache = CandleCache(disk, "rithmic-v4-check")
    private fun bar(at: Long) = Candle(at, 2823725, 2825775, 2822425, 2824650, 3200)
    private val native = (12 downTo 1).map { bar(boundary - it * step) }
    private val server = FakeRithmicServer().apply {
        frontMonthSuffix = "H7"
        knownSymbols["MNQH7"] = "CME"
        knownSymbols["MNQ"] = "CME"
        historyNow = { clock }
        replayOverride = { request -> reply(request) }
    }
    private fun reply(request: ProtoMessage, five: List<Candle> = native, basis: List<Candle> = native.flatMap(::minutes)): List<Candle> {
        val from = request.int(Rf.START_INDEX)!!.toLong() * 1_000
        val until = request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000
        val period = request.int(Rf.BAR_PERIOD)!!.toLong() * 60_000L
        val rows = when (period) { step -> five; 60_000L -> basis; else -> emptyList() }
        return rows.filter { it.timeMs + period in from..minOf(until, clock) }
    }
    private fun minutes(c: Candle) = List(5) { i ->
        val volume = c.volume ?: 0L
        c.copy(timeMs = c.timeMs + i * 60_000, volume = volume / 5 + if (i == 4) volume % 5 else 0L)
    }
    private fun journal() = RithmicCloseChecks(disk, "check", 120)
    private suspend fun saved() = journal().inspect(key, clock)
    private suspend fun TestScope.tick(ms: Long = 3_001) { advanceTimeBy(ms); runCurrent() }
    private suspend fun TestScope.close(b: RithmicBroker) { b.disconnect(); runCurrent() }
    private fun checks() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).filter {
        it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 5
    }
    private suspend fun TestScope.open(watchFrame: Timeframe = frame): RithmicBroker {
        val env = RithmicEnvironment.TEST
        val b = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "anon", "test"),
            server, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            { clock }, disk, 12, 120, cacheIdentity = "check", onDemandHistory = true)
        b.connect()
        b.searchInstruments("MNQ")
        b.watch(symbol, watchFrame)
        runCurrent()
        return b
    }

    @Test fun incompleteButPlausibleNativeBarIsNeverPersistedAndRetryRepairsOnlyIt() = runTest {
        val wrong = native[4].copy(low = 2823650, volume = 20)
        val incomplete = native.toMutableList().apply { set(4, wrong) }
        server.replayOverride = { reply(it, incomplete) }
        val b = open()
        assertTrue(wrong in b.history(symbol, frame))
        tick(2_999)
        assertTrue(saved().rows.isEmpty())
        tick(2)
        assertEquals(native - native[4], saved().rows)
        assertEquals(listOf(wrong.timeMs), saved().conflicts)
        assertTrue(disk.values.values.none { "2823650" in it })
        assertTrue(cache.read(key, clock).isEmpty())
        assertEquals(1, b.reviewStatus.value.single { it.timeframe == frame }.conflicts)
        server.replayOverride = { reply(it) }
        tick(7_000)
        val last = checks().last()
        assertEquals(wrong.timeMs / 1_000 + 1, last.long(Rf.START_INDEX))
        assertEquals((wrong.timeMs + step) / 1_000, last.long(Rf.FINISH_INDEX))
        assertEquals(native, saved().rows)
        assertEquals(native, b.history(symbol, frame))
        assertEquals(1, b.reviewStatus.value.single { it.timeframe == frame }.repaired)
        close(b)
    }

    @Test fun sameBadCandleAndV2MarkerAreBothQuarantinedAndAutomaticallyRepaired() = runTest {
        val bad = native.toMutableList().apply { set(4, native[4].copy(low = 2823650, volume = 20)) }
        cache.write(key, bad)
        CandleCache(disk, "rithmic-checked-v2-check").write(key, bad)
        assertEquals(native.map { it.timeMs }, saved().pending)
        assertTrue(saved().rows.isEmpty())
        server.replayOverride = { emptyList() }
        val first = open()
        tick()
        assertTrue(first.history(symbol, frame).isEmpty())
        assertTrue(first.cachedHistory(symbol, frame).candles.isEmpty())
        close(first)
        server.replayOverride = { reply(it) }
        val b = open()
        tick()
        assertEquals(native, b.cachedHistory(symbol, frame).candles)
        assertEquals(native, b.history(symbol, frame))
        close(b)
        assertEquals(native, saved().rows)
        assertTrue(saved().pending.isEmpty())
    }

    @Test fun coldStartRechecksTwelveEvenIfTheJournalIsInternallyConsistent() = runTest {
        val first = open()
        tick()
        close(first)
        val changed = native.toMutableList().apply { set(4, native[4].copy(volume = 891L)) }
        val count = checks().size
        server.replayOverride = { reply(it, changed, changed.flatMap(::minutes)) }
        val second = open()
        assertEquals(native, second.history(symbol, frame))
        tick()
        val call = checks().drop(count).single()
        assertEquals(native.first().timeMs / 1000 + 1, call.long(Rf.START_INDEX))
        assertEquals(boundary / 1000, call.long(Rf.FINISH_INDEX))
        assertEquals(changed, saved().rows)
        close(second)
    }

    @Test fun aMissingMinuteDoesNotCertifyTheOtherFourEvenAtTheNextClose() = runTest {
        val target = native[7]
        val missing = target.timeMs + 120_000
        server.replayOverride = { req -> reply(req, basis = native.flatMap(::minutes).filterNot { it.timeMs == missing }) }
        val b = open()
        tick(61_000)
        assertEquals(native - target, saved().rows)
        assertEquals(listOf(target.timeMs), saved().pending)
        assertTrue(b.cachedHistory(symbol, frame).coverage.none { target.timeMs in it.start until it.end })
        close(b)
        server.replayOverride = { reply(it) }
        val next = open()
        tick()
        assertEquals(native, saved().rows)
        close(next)
    }

    @Test fun legitimateShapeWithAnyWrongFieldOrMissingVolumeCannotBeCertified() {
        val c = native[2]
        val minute = minutes(c).associateBy { it.timeMs }
        assertNotNull(verifyClose(key, c, minute, clock))
        for (bad in listOf(c.copy(open = c.open + 25), c.copy(high = c.high + 25),
            c.copy(low = c.low - 25), c.copy(close = c.close - 25), c.copy(volume = 3199), c.copy(volume = null)))
            assertNull(verifyClose(key, bad, minute, clock))
        assertNull(verifyClose(key, c, minute, c.timeMs + step - 1))
        assertNull(verifyClose(key, c, minute + (c.timeMs to c.copy(volume = Long.MAX_VALUE)), clock))
        assertNull(verifyClose(key, c, minute + (c.timeMs to c.copy(volume = null)), clock))
    }

    @Test fun changingOneClosedRowInvalidatesJustThatRowAndNeverReusesTheV2Price() = runTest {
        val first = open()
        tick()
        close(first)
        val journalKey = disk.values.keys.filter { it.endsWith("-${frame.id}") && "v5-eth-index" !in it }
            .maxBy { kotlinx.serialization.json.Json.decodeFromString<CloseJournal>(disk.values.getValue(it)).generation }
        disk.values[journalKey] = disk.values.getValue(journalKey).replaceFirst("2822425", "2823650")
        assertEquals(native.drop(1), saved().rows)
        assertEquals(listOf(native.first().timeMs), saved().pending)
        val b = open()
        tick()
        assertEquals(native, saved().rows)
        close(b)
    }

    @Test fun failedManualRepairSurvivesRestartAndLeavesNeighboursUntouched() = runTest {
        val b = open()
        tick()
        val target = native[4]
        server.replayOverride = { emptyList() }
        b.reviewChart(symbol, frame, target.timeMs, target.timeMs + step)
        tick()
        close(b)
        assertEquals(native, saved().rows)
        assertEquals(listOf(target.timeMs), saved().pending)
        val changed = native.toMutableList().apply { set(4, target.copy(volume = 980)) }
        server.replayOverride = { reply(it, changed, changed.flatMap(::minutes)) }
        val next = open()
        tick()
        assertEquals(changed, next.history(symbol, frame))
        assertEquals(changed, saved().rows)
        close(next)
    }

    @Test fun partialReplyWithLastCloseCannotCertifyMiddleOrStopRetries() = runTest {
        val missing = native[5]
        val before = native.flatMap(::minutes)
        seedMinutes(disk, "check", symbol, before, clock)
        server.replayOverride = { reply(it, native - missing) }
        val first = open()
        tick()
        assertEquals(native - missing, saved().rows)
        assertEquals(listOf(missing.timeMs), saved().pending)
        server.replayOverride = { reply(it) }
        tick(7_000)
        assertEquals(native, saved().rows)
        close(first)
    }

    @Test fun oldMissingRowIsRepairedFromItsTimestampBeyondTheLastHour() = runTest {
        val long = (60 downTo 1).map { bar(boundary - it * step) }
        val missing = long[5]
        cache.write(key, long - missing)
        CandleCache(disk, "rithmic-checked-v1-check", 120).write(key, listOf(missing))
        server.replayOverride = { reply(it, long, long.flatMap(::minutes)) }
        val b = open()
        tick()
        assertEquals(long, saved().rows)
        close(b)
    }

    @Test fun periodicAuditBatchesThreeAndRapidSwitchesAreCoalesced() = runTest {
        val b = open()
        tick()
        val reads = checks().size
        b.watch(symbol, Timeframe.M1)
        runCurrent()
        b.watch(symbol, frame)
        tick(4_000)
        assertEquals(reads, checks().size)
        tick(15 * 60_000)
        val last = checks().drop(reads).single()
        assertEquals(native[9].timeMs / 1000 + 1, last.long(Rf.START_INDEX))
        close(b)
    }

    @Test fun correctionFromMinuteReplayRebuildsOpenM5AndDoesNotReverifyNeighbours() = runTest {
        val broker = open()
        tick()
        broker.watchAll(listOf(key, symbol to Timeframe.M1))
        runCurrent()
        tick()
        // The M1 viewport in this fixture holds just 12 rows.
        val target = native[10]
        val revised = native.toMutableList().apply { set(10, target.copy(high = target.high - 25, volume = 3050)) }
        val minuteRows = revised.flatMap(::minutes)
        val count = checks().size
        server.replayOverride = { reply(it, revised, minuteRows) }
        broker.reviewChart(symbol, Timeframe.M1, target.timeMs, target.timeMs + step)
        tick()
        assertEquals(revised, broker.history(symbol, frame))
        assertEquals(native - target, saved().rows)
        assertEquals(listOf(target.timeMs), saved().pending)
        tick()
        assertEquals(revised, saved().rows)
        assertEquals(count + 1, checks().size)
        assertEquals(target.timeMs / 1000 + 1, checks().last().long(Rf.START_INDEX))
        assertEquals((target.timeMs + step) / 1000, checks().last().long(Rf.FINISH_INDEX))
        close(broker)
    }

    @Test fun bothVisibleFramesUseOneTenMinuteSweepAndNoPerMinutePoll() = runTest {
        val broker = open()
        tick()
        broker.watchAll(listOf(key, symbol to Timeframe.M1, key))
        runCurrent()
        tick()
        fun allMinutes() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY)
            .filter { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 1 }
        fun minuteRequests() = allMinutes().filter { it.str(Rf.SYMBOL) == "MNQ" }
        val before = minuteRequests().size
        // Advance both clocks together, allowing the simulated heartbeat to run.
        repeat(28) { clock += 10_000; tick(10_000) }
        assertEquals(before, minuteRequests().size)
        // Both charts also lack the opening seconds. A silent history plant
        // must not be polled every five seconds by each pending chart.
        val prefix = allMinutes().filter { it.str(Rf.SYMBOL) == "MNQH7" }
        assertTrue(prefix.size in 1..6, "Empty prefix retries: ${prefix.size}")
        assertTrue(prefix.all { it.long(Rf.START_INDEX) == boundary / 1000 })
        repeat(3) { clock += 10_000; tick(10_000) }
        val calls = minuteRequests().drop(before)
        assertEquals(1, calls.size)
        assertEquals(1, calls.single().int(Rf.BAR_PERIOD))
        assertEquals((boundary - 10 * 60_000) / 1000 + 1, calls.single().long(Rf.START_INDEX))
        close(broker)
    }

    @Test fun explicitRangeCannotPromoteItsOwnPartialCandle() = runTest {
        val b = open()
        tick()
        val target = native.first()
        val partial = target.copy(volume = 1)
        b.cacheHistory(symbol, frame, CandleHistorySpan(target.timeMs, target.timeMs + step), listOf(partial))
        assertEquals(native, b.cachedHistory(symbol, frame).candles)
        tick()
        assertEquals(native, saved().rows)
        close(b)
    }

    @Test fun regularHistoryCannotPersistOrRecoverAnUnverifiedFiveMinutePrice() = runTest {
        val first = Instant.parse("2026-12-29T14:30:00Z").toEpochMilliseconds()
        clock = first + step + 15_000L
        val target = bar(first)
        val bad = target.copy(volume = 20L, low = 2823650)
        val old = CandleCache(disk, "rth-chi0830-1515-v1-rithmic-v4-check")
        old.write(key, listOf(bad))
        server.replayOverride = { reply(it, listOf(bad), minutes(target)) }
        val b = open()
        b.watchRegularHistory(listOf(key), emptyList())
        runCurrent()
        b.cacheHistory(symbol, frame, CandleHistorySpan(first, first + step), listOf(bad), regular = true)
        tick()
        // Reading through Dispatchers.Default here would let runTest advance past the next retry.
        assertTrue(saved().rows.isEmpty())
        assertEquals(listOf(first), saved().conflicts)
        server.replayOverride = { reply(it, listOf(target), minutes(target)) }
        tick(7_000)
        assertEquals(listOf(target), saved().rows)
        assertEquals(listOf(target), b.cachedHistory(symbol, frame, regular = true).candles)
        close(b)
        val next = open()
        assertEquals(listOf(target), next.cachedHistory(symbol, frame, regular = true).candles)
        close(next)
    }

    @Test fun missingVerifiedRecordIsRepairedFromItsIndexEvenOutsideStartupWindow() = runTest {
        val long = (36 downTo 1).map { bar(boundary - it * step) }
        val missing = long[6]
        val index = long.map { it.timeMs }
        val writer = journal()
        writer.accept(key, long.map { CheckedClose(it, it, clock) })
        writer.save(key, writer.capture(key))
        val name = disk.values.keys.single { "v5-eth-" in it && "index" !in it }
        val journal = kotlinx.serialization.json.Json.decodeFromString<CloseJournal>(disk.values.getValue(name))
        assertEquals(index, journal.opens)
        disk.values[name] = kotlinx.serialization.json.Json.encodeToString(journal.copy(verified = journal.verified.filterNot { it.native == missing }))
        assertEquals(listOf(missing.timeMs), saved().pending)
        assertEquals(long - missing, saved().rows)
        server.replayOverride = { reply(it, long, long.flatMap(::minutes)) }
        val b = open()
        tick(4_000)
        assertEquals(long, saved().rows)
        assertTrue(saved().pending.isEmpty())
        close(b)
    }

    @Test fun regularOnlyWindowRestartsMigrationWithNoInitialMinutePage() = runTest {
        val first = Instant.parse("2026-12-29T14:30:00Z").toEpochMilliseconds()
        clock = first + step + 15_000L
        val target = bar(first)
        val bad = target.copy(volume = 20L, low = 2823650)
        CandleCache(disk, "rth-chi0830-1515-v1-rithmic-v4-check").write(key, listOf(bad))
        server.replayOverride = { emptyList() }
        val b = open(Timeframe.M1)
        b.watchRegularHistory(listOf(key), emptyList())
        tick()
        assertTrue(checks().isNotEmpty())
        assertTrue(saved().rows.isEmpty())
        assertEquals(listOf(first), saved().pending)
        assertTrue(b.regularHistory.value[key].isNullOrEmpty())
        server.replayOverride = { reply(it, listOf(target), minutes(target)) }
        tick(7_000)
        assertEquals(listOf(target), saved().rows)
        assertEquals(listOf(target), b.regularHistory.value[key])
        close(b)
    }

    @Test fun correctionIsRetainedEvenWhenLegacyAndTargetShareVolume() = runTest {
        val bad = native[1].copy(high = native[1].high - 25)
        cache.write(key, native.toMutableList().apply { set(1, bad) })
        CandleCache(disk, "rithmic-checked-v2-check").write(key, listOf(bad))
        val b = open()
        tick()
        assertEquals(native, saved().rows)
        assertTrue(bad !in b.history(symbol, frame))
        close(b)
    }
}
