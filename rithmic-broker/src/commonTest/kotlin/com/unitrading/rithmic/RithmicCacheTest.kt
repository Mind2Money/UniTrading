package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicCacheTest {
    private class Store : CandleCacheStore {
        val rows = mutableMapOf<String, String>()
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, value: String) { rows[key] = value }
    }

    private val start = barStart(FAKE_TIME, Timeframe.H1)
    private val symbol = "MESZ6"
    private val minute = 60_000L
    private val creds = RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY, "Rithmic Test", "tester", "test-password")
    private val namespace = "rithmic-v4-test"
    private fun bar(t: Long, n: Long = 1) = Candle(t, 550000, 551000 + n, 549000, 550025, n)
    private fun TestScope.client(server: FakeRithmicServer, store: CandleCacheStore, depth: Int = 10,
                                 at: () -> Long = { start + currentTime }): RithmicBroker {
        server.historyNow = at
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        return RithmicBroker(creds, server, scope, at, store, depth, maxOf(120, depth),
            cacheIdentity = "test", onDemandHistory = true)
    }

    @Test fun diskWarmupDoesNotRequestUnopenedOrRegularPeriods() = runTest {
        val disk = Store()
        val key = symbol to Timeframe.M5
        val cache = CandleCache(disk, namespace)
        val prior = listOf(bar(start - Timeframe.M5.millis))
        cache.write(key, prior)
        RithmicCloseChecks(disk, "test", 120).apply {
            accept(key, prior.map { CheckedClose(it, it, start) })
            save(key, capture(key))
        }
        val server = FakeRithmicServer()
        val broker = client(server, disk)
        broker.connect()
        val wanted = listOf(key, symbol to Timeframe.M15, symbol to Timeframe.H1)
        broker.preloadHistory(wanted)
        broker.watchRegularHistory(emptyList(), wanted)
        runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).isEmpty())
        assertEquals(prior, broker.history(symbol, Timeframe.M5))
        assertTrue(broker.history(symbol, Timeframe.H1).isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun coldRestartRechecksLastHourInOneRequestAndCountsActualRequests() = runTest {
        val disk = Store()
        val first = FakeRithmicServer().apply { bars = 10; filterHistoryRange = true }
        val before = client(first, disk)
        before.connect(); before.watch(symbol, Timeframe.M1); runCurrent()
        // Keep the initial snapshot and request count on the test clock. The public
        // history reader dispatches to Default and lets scheduled prefix repairs run.
        val cache = RithmicCloseChecks(disk, "test", 120)
        val old = cache.inspect(symbol to Timeframe.M1, start).rows
        assertEquals(10, old.size)
        before.disconnect(); runCurrent()
        val server = FakeRithmicServer().apply { bars = 30; filterHistoryRange = true }
        val restored = client(server, disk) { start + minute * 3 + currentTime }
        val previous = ApiRequestLog.journal
        val log = RequestJournal(4)
        ApiRequestLog.install(log)
        try {
            restored.connect(); restored.watchAll(List(4) { symbol to Timeframe.M1 }); runCurrent()
            val request = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).single()
            assertEquals(old.first().timeMs / 1_000, request.long(Rf.START_INDEX))
            val fresh = cache.inspect(symbol to Timeframe.M1, start + minute * 3).rows
            assertEquals(old.map { it.timeMs }, fresh.take(10).map { it.timeMs })
            assertEquals(1300L, fresh.first().volume)
            assertEquals(400L, fresh.single { it.timeMs == old.last().timeMs }.volume)
            assertEquals(start + 2 * minute, fresh.last().timeMs)
            assertEquals(13, fresh.map { it.timeMs }.distinct().size)
            assertEquals(RithmicCacheStats(1, 1, 0, 1, 1), log.snapshot().rithmicCache)
            assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        } finally {
            restored.disconnect(); runCurrent()
            ApiRequestLog.install(previous)
        }
    }

    @Test fun completeBasisDisplaysImmediatelyButDisconnectCannotCertifyAnUncheckedProjection() = runTest {
        val disk = Store()
        val source = List(50) { i -> bar(start - (50 - i) * minute, i.toLong() + 1) }
        seedMinutes(disk, "test", symbol, source, start)
        val server = FakeRithmicServer().apply {
            replayOverride = { req -> if (req.int(Rf.BAR_PERIOD) == 1) listOf(source.last()) else emptyList() }
        }
        val broker = client(server, disk)
        broker.connect(); broker.watch(symbol, Timeframe.M1); runCurrent()
        val calls = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        broker.watchAll(listOf(symbol to Timeframe.M5, symbol to Timeframe.M1)); runCurrent()
        assertEquals(calls, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size)
        val five = broker.history(symbol, Timeframe.M5)
        assertEquals(10, five.size)
        assertEquals(240L, five.last().volume)
        assertEquals(551050L, five.last().high)
        assertEquals(start - 5 * minute, five.last().timeMs)
        broker.disconnect(); runCurrent()
        assertTrue(CandleCache(disk, namespace).read(symbol to Timeframe.M5, start).isEmpty())
        val exact = five.map { it.copy(open = 549975, volume = 902) }
        server.replayOverride = { req ->
            when (req.int(Rf.BAR_PERIOD)) {
                5 -> exact
                1 -> exact.flatMap { c -> List(5) { i -> c.copy(timeMs = c.timeMs + i * minute, volume = if (i == 4) 182 else 180) } }
                else -> emptyList()
            }
        }
        val next = client(server, disk)
        next.connect(); next.watch(symbol, Timeframe.M5); runCurrent()
        advanceTimeBy(3_001); runCurrent()
        assertEquals(exact, next.history(symbol, Timeframe.M5))
        next.disconnect(); runCurrent()
        assertEquals(exact, RithmicCloseChecks(disk, "test", 120).inspect(symbol to Timeframe.M5, start).rows)
    }

    @Test fun retryOfFailedReplayStillChecksTheServerAfterTheBasisWarmsUp() = runTest {
        val disk = Store()
        val source = List(50) { i -> bar(start - (50 - i) * minute) }
        seedMinutes(disk, "test", symbol, source, start)
        val server = FakeRithmicServer().apply {
            rejectTimeReplayCode = "14"
            rejectTimeReplay = { it.int(Rf.BAR_PERIOD) == 5 }
            replayOverride = { request ->
                if (request.int(Rf.BAR_PERIOD) == 1) listOf(source.last())
                else listOf(bar(start - 5 * minute, 97))
            }
        }
        val broker = client(server, disk)
        broker.connect()
        broker.watch(symbol, Timeframe.M5)
        runCurrent()
        assertEquals(ChartHistoryIssue.UNAVAILABLE, broker.chartHistoryIssue(symbol, Timeframe.M5))
        broker.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5))
        runCurrent()
        assertEquals(ChartHistoryIssue.UNAVAILABLE, broker.chartHistoryIssue(symbol, Timeframe.M5))
        server.rejectTimeReplay = null
        broker.retryChartHistory(symbol, Timeframe.M5)
        runCurrent()
        assertEquals(2, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 })
        assertNull(broker.chartHistoryIssue(symbol, Timeframe.M5))
        assertEquals(97L, broker.history(symbol, Timeframe.M5).last().volume)
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        broker.disconnect()
    }

    @Test fun sparseOrUnfinishedBasisNeverPromotesAnIncompleteBucket() {
        val source = List(15) { i -> bar(start - (15 - i) * minute) }
        val frame = Timeframe.M5
        val gapped = source.filterNot { it.timeMs == start - 8 * minute }
        val tail = projectedTail(gapped + bar(start), frame, start + 30_000, 100)
        assertEquals(listOf(start - 5 * minute), tail.map { it.timeMs })
        assertEquals(5L, tail.single().volume)
        val checkpoint = listOf(bar(start - 15 * minute))
        assertEquals(checkpoint, joinVerifiedTail(checkpoint, tail, frame, 100))
        assertTrue(projectedTail(source.dropLast(1), frame, start, 100).isEmpty())
        assertEquals(1, verifiedPrefix(gapped, start - 9 * minute, start, minute).size)
    }

    @Test fun verifiedOpeningSecondsSurviveRestartAndOnlyTheMissingSuffixIsRequested() = runTest {
        val disk = Store()
        fun server() = FakeRithmicServer().apply {
            replayOverride = { req -> if (req.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND)
                List(60) { i -> bar(start + i * 1_000L) } else emptyList() }
        }
        val first = server()
        val broker = client(first, disk) { start + 23_200L + currentTime }
        broker.connect(); broker.watch(symbol, Timeframe.M1)
        advanceTimeBy(2_200); runCurrent()
        assertEquals(24L, broker.history(symbol, Timeframe.M1).single().volume)
        assertTrue(CandleCache(disk, namespace).read(symbol to Timeframe.M1, start + 26_000L).isEmpty())
        broker.disconnect(); runCurrent()
        val next = server()
        val reconnected = currentTime
        val restored = client(next, disk) { start + 32_000L + currentTime - reconnected }
        restored.connect(); restored.watch(symbol, Timeframe.M1)
        advanceTimeBy(2_200); runCurrent()
        val req = next.requests(Rt.REQUEST_TIME_BAR_REPLAY).single { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND }
        assertEquals(start / 1_000 + 24, req.long(Rf.START_INDEX))
        assertEquals(33L, restored.history(symbol, Timeframe.M1).single().volume)
        assertTrue(restored.cachedHistory(symbol, Timeframe.M1).candles.isEmpty())
        restored.disconnect(); runCurrent()
    }

    @Test fun nativeMinuteFromFiveMinuteChartCanSeedAnHourButCannotCrossContracts() = runTest {
        val disk = Store()
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val broker = client(server, disk) { start + minute + currentTime }
        broker.connect(); broker.watch(symbol, Timeframe.M5); runCurrent()
        fun push(high: Double, volume: Long) = server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
            int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "60")
            int32(Rf.BAR_MARKER, (start / 1_000 + 60).toInt())
            double(Rf.OPEN_PRICE, 5500.0); double(Rf.HIGH_PRICE, high); double(Rf.LOW_PRICE, 5499.0)
            double(Rf.CLOSE_PRICE, 5500.25); int64(Rf.BAR_VOLUME, volume)
        }
        push(5590.0, 400); runCurrent()
        push(5501.0, 100); runCurrent()
        assertTrue(RithmicCloseChecks(disk, "test", 120).inspect(symbol to Timeframe.M1, start + minute).rows.isEmpty())
        server.replayOverride = { request -> if (request.int(Rf.BAR_PERIOD) == 1)
            listOf(bar(start, 100).copy(high = 550100)) else emptyList() }
        advanceTimeBy(3_100); runCurrent()
        broker.disconnect(); runCurrent()
        val base = RithmicBasisCache(disk, "test", 120, CandleCache(disk, namespace))
        val row = base.read(symbol to Timeframe.M1, start + minute).single()
        assertEquals(550100L, row.high)
        assertEquals(100L, row.volume)
        for (name in listOf("MESH7", "@MES")) assertTrue(base.read(name to Timeframe.M1, start + minute).isEmpty())
        val next = FakeRithmicServer().apply {
            replayOverride = { req -> if (req.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND)
                List(10) { i -> bar(start + minute + i * 1_000L) } else emptyList() }
        }
        val reopened = currentTime
        val restored = client(next, disk) { start + minute + currentTime - reopened }
        restored.connect(); restored.watch(symbol, Timeframe.H1)
        advanceTimeBy(2_100); runCurrent()
        assertTrue(next.requests(Rt.REQUEST_TIME_BAR_REPLAY).none {
            it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 1 })
        assertEquals(101L, restored.history(symbol, Timeframe.H1).single().volume)
        restored.disconnect(); runCurrent()
    }

    @Test fun diskFailureDoesNotBlockInitialHistoryOrAnOfficialCorrection() = runTest {
        val broken = object : CandleCacheStore {
            override suspend fun read(key: String): String? = error("offline")
            override suspend fun write(key: String, value: String) = error("full")
        }
        val server = FakeRithmicServer().apply { bars = 10; filterHistoryRange = true }
        val broker = client(server, broken)
        broker.connect(); broker.watch(symbol, Timeframe.M1); runCurrent()
        assertEquals(10, broker.history(symbol, Timeframe.M1).size)
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
            int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "60")
            int32(Rf.BAR_MARKER, (start / 1_000).toInt())
            double(Rf.OPEN_PRICE, 5500.0); double(Rf.HIGH_PRICE, 5502.0); double(Rf.LOW_PRICE, 5499.0)
            double(Rf.CLOSE_PRICE, 5500.25); int64(Rf.BAR_VOLUME, 555)
        }
        runCurrent()
        assertEquals(100L, broker.history(symbol, Timeframe.M1).last().volume)
        server.replayOverride = { listOf(bar(start - minute, 555)) }
        advanceTimeBy(3_100); runCurrent()
        assertEquals(555L, broker.history(symbol, Timeframe.M1).last().volume)
        assertTrue(broker.market.value.connected)
        broker.disconnect(); runCurrent()
    }

    @Test fun desktopOlderFourHourPagesPersistOnlySessionAlignedClosedBuckets() = runTest {
        val disk = Store()
        val open = kotlin.time.Instant.parse("2026-12-01T23:00:00Z").toEpochMilliseconds()
        val frame = Timeframe.ofMinutes(240)
        val hour = Timeframe.H1.millis
        val at = open + 5 * hour
        val broker = client(FakeRithmicServer(), disk) { at }
        broker.cacheHistory(symbol, frame, CandleHistorySpan(open, at),
            listOf(bar(open), bar(open + hour), bar(open + 4 * hour)))
        assertEquals(listOf(bar(open)), broker.cachedHistory(symbol, frame).candles)
        assertTrue(broker.cachedHistory(symbol, Timeframe.H1).candles.isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun basisBoundsCoverageAndRejectsUnclosedMisalignedOrWrongContractWrites() = runTest {
        val disk = Store()
        val base = RithmicBasisCache(disk, "test", 10, CandleCache(disk, namespace))
        val rows = List(3_601) { bar(start - (3_601 - it) * 1000L) }
        base.remember(symbol, ONE_SECOND, rows, start)
        assertEquals(rows.drop(1), base.read(symbol to ONE_SECOND, start))
        val last = List(11) { bar(start - (11 - it) * minute) }
        base.remember(symbol, Timeframe.M1, last, start)
        base.remember(symbol, Timeframe.M1, listOf(bar(start)), start)
        base.remember(symbol, Timeframe.M1, listOf(bar(start - 1)), start + minute)
        base.remember("@MES", Timeframe.M1, last, start)
        assertEquals(last.drop(1), base.read(symbol to Timeframe.M1, start))
        assertTrue(base.read("@MES" to Timeframe.M1, start).isEmpty())
        val sec = Timeframe.ofSeconds(30)
        assertEquals(List(3) { 30L }, projectedTail(rows, sec, start, 3).map { it.volume })
    }
}

internal suspend fun seedMinutes(store: CandleCacheStore, id: String, symbol: String, rows: List<Candle>, at: Long) {
    val key = symbol to Timeframe.M1
    val checks = RithmicCloseChecks(store, id, 120)
    checks.accept(key, rows.map { CheckedClose(it, it, at, CloseSource.HISTORY) })
    checks.save(key, checks.capture(key))
}
