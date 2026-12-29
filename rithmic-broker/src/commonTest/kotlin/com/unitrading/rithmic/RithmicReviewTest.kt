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
        replayOverride = { request ->
            val start = request.int(Rf.START_INDEX)!!.toLong() * 1_000
            val end = request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000
            if (request.int(Rf.BAR_PERIOD) != 5) emptyList()
            else (native + bar(boundary)).filter { it.timeMs + step in start..minOf(end, clock) }
        }
    }
    private fun checks() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).filter {
        it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 5
    }
    private suspend fun TestScope.open(): RithmicBroker {
        val env = RithmicEnvironment.TEST
        val b = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "anon", "test"),
            server, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            { clock }, disk, 12, 120, cacheIdentity = "check", onDemandHistory = true)
        b.connect()
        b.searchInstruments("MNQ")
        b.watch(symbol, frame)
        runCurrent()
        return b
    }

    @Test fun aCompleteNativeHourSurvivesSwitchAndColdReopenWithoutAnotherFiveMinuteRead() = runTest {
        val broker = open()
        assertEquals(native, broker.history(symbol, frame))
        val before = checks().size
        assertTrue(before > 0)
        broker.watch(symbol, Timeframe.M1)
        runCurrent()
        broker.watch(symbol, frame)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(before, checks().size)
        broker.disconnect(); runCurrent()
        val next = open()
        advanceTimeBy(5_000); runCurrent()
        assertEquals(native, next.history(symbol, frame))
        assertEquals(before, checks().size)
        assertNull(next.chartHistoryIssue(symbol, frame))
        next.disconnect()
    }

    @Test fun restartRequestsOnlyTheNewCloseAndDoesNotRevalidateItsPredecessors() = runTest {
        open().disconnect(); runCurrent()
        val before = checks().size
        clock += step
        val next = open()
        assertEquals((native + bar(boundary)).takeLast(12), next.history(symbol, frame))
        val request = checks().drop(before).single()
        assertTrue(request.long(Rf.START_INDEX)!! * 1_000 > boundary)
        next.disconnect()
    }

    @Test fun changingOneClosedRowInvalidatesJustThatRow() = runTest {
        open().disconnect(); runCurrent()
        val before = checks().size
        val stale = native[4].copy(open = 2824350, low = 2824225)
        cache.write(key, native.map { if (it.timeMs == stale.timeMs) stale else it })
        val next = open()
        val request = checks().drop(before).single()
        assertTrue(request.long(Rf.START_INDEX)!! * 1_000 > stale.timeMs)
        assertEquals(stale.timeMs + step, request.long(Rf.FINISH_INDEX)!! * 1_000)
        assertEquals(native, next.history(symbol, frame))
        next.disconnect()
    }

    @Test fun legacyProjectionAndEmptyReplayDoNotCreatePermanentChecks() = runTest {
        val stale = native.map { it.copy(low = 2823700) }
        cache.write(key, stale)
        val normal = server.replayOverride
        server.replayOverride = { emptyList() }
        open().disconnect(); runCurrent()
        server.replayOverride = normal
        val before = checks().size
        val next = open()
        assertEquals(before + 1, checks().size)
        assertEquals(native, next.history(symbol, frame))
        next.disconnect(); runCurrent()
        val again = open()
        assertEquals(before + 1, checks().size)
        again.disconnect()
    }
}
