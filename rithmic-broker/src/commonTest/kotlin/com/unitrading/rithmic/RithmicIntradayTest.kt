package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.orderflow.OrderFlowFrame
import com.unitrading.broker.orderflow.orderFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicIntradayTest {
    private val symbol = "MESZ6"
    private val start = barStart(FAKE_TIME, Timeframe.H1)

    private fun TestScope.client(server: FakeRithmicServer, clock: () -> Long): RithmicBroker {
        val env = RithmicEnvironment.TEST
        val credentials = RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "tester", "test-password")
        server.historyNow = clock
        return RithmicBroker(credentials, server, backgroundScope, clock)
    }

    private fun FakeRithmicServer.print(at: Long, price: Double, size: Int, snapshot: Boolean = false,
                                        contract: String = symbol) = plant(RithmicEnums.INFRA_TICKER).push {
        int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, contract); string(Rf.EXCHANGE, "CME")
        int32(Rf.SSBOE, (at / 1_000L).toInt()); int32(Rf.USECS, ((at % 1_000) * 1_000).toInt())
        double(Rf.TRADE_PRICE, price); int64(Rf.TRADE_SIZE_64, size.toLong())
        int32(Rf.TRANSACTION_TYPE, RithmicEnums.BUY)
        bool(Rf.IS_SNAPSHOT, snapshot)
    }

    private fun FakeRithmicServer.minute(time: Long, high: Double, size: Long, low: Double = 5499.0) =
        plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
            int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "60")
            int32(Rf.BAR_MARKER, (time / 1_000 + 60).toInt())
            double(Rf.OPEN_PRICE, 5500.0); double(Rf.HIGH_PRICE, high); double(Rf.LOW_PRICE, low)
            double(Rf.CLOSE_PRICE, 5500.25); int64(Rf.BAR_VOLUME, size)
        }

    @Test fun matchedTapeWaitsThreeSecondsAndNeedsNoNativeReplayPerMinute() = runTest {
        val store = object : CandleCacheStore {
            val rows = mutableMapOf<String, String>()
            override suspend fun read(key: String) = rows[key]
            override suspend fun write(key: String, value: String) { rows[key] = value }
        }
        val env = RithmicEnvironment.TEST
        val clock = { start - 1_000L + currentTime }
        val server = FakeRithmicServer().apply { historyNow = clock; replayOverride = { emptyList() } }
        // Finish the previous subscription minute so no unrelated recovery timer
        // fires while counting requests for the fully observed minute.
        server.replayOverride = { req ->
            if (req.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE)
                listOf(Candle(start - 60_000, 550000, 550100, 549900, 550025, 15))
            else emptyList()
        }
        val broker = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "tester", "offline"),
            server, backgroundScope, clock, store, 10, 120, cacheIdentity = "audit", onDemandHistory = true)
        val key = symbol to Timeframe.M1
        val checks = RithmicCloseChecks(store, "audit", 120)
        broker.connect()
        broker.watch(symbol, Timeframe.M1)
        runCurrent()
        advanceTimeBy(1_000)
        for ((i, price) in listOf(5500.0, 5501.0, 5499.0, 5500.25).withIndex()) {
            server.print(clock(), price, i + 1)
            runCurrent()
            advanceTimeBy(1_000)
        }
        advanceTimeBy(56_000)
        fun minuteReads() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count {
            it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 1
        }
        val reads = minuteReads()
        server.minute(start, 5501.0, 10L)
        runCurrent()
        assertEquals(10L, broker.history(symbol, Timeframe.M1).last().volume)
        advanceTimeBy(2_999)
        assertTrue(checks.inspect(key, clock()).rows.none { it.timeMs == start })
        assertTrue(start in checks.inspect(key, clock()).pending)
        advanceTimeBy(2_002)
        runCurrent()
        assertEquals(10L, checks.inspect(key, clock()).rows.single { it.timeMs == start }.volume)
        assertEquals(reads, minuteReads())
        broker.disconnect()
    }

    @Test fun unconfirmedCloseSurvivesDisconnectAsTimeOnlyAndReplaysOnReconnect() = runTest {
        val store = object : CandleCacheStore {
            val files = mutableMapOf<String, String>()
            override suspend fun read(key: String) = files[key]
            override suspend fun write(key: String, value: String) { files[key] = value }
        }
        val env = RithmicEnvironment.TEST
        val clock = { start + 60_000L + currentTime }
        val server = FakeRithmicServer().apply { historyNow = clock; replayOverride = { emptyList() } }
        val key = symbol to Timeframe.M1
        fun open(wire: FakeRithmicServer) = RithmicBroker(
            RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "tester", "offline"),
            wire, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            clock, store, 10, 120, cacheIdentity = "disconnect", onDemandHistory = true)
        val b = open(server)
        b.connect()
        b.watch(symbol, Timeframe.M1)
        runCurrent()
        server.minute(start, 5588.0, 100)
        runCurrent()
        b.disconnect()
        runCurrent()
        val inspect = RithmicCloseChecks(store, "disconnect", 120)
        assertEquals(listOf(start), inspect.inspect(key, clock()).pending)
        assertTrue(store.files.values.none { "558800" in it })
        val expected = Candle(start, 550000, 550100, 549900, 550025, 75)
        val next = open(FakeRithmicServer().apply {
            historyNow = clock
            replayOverride = { request -> if (request.int(Rf.BAR_PERIOD) == 1) listOf(expected) else emptyList() }
        })
        next.connect()
        next.watch(symbol, Timeframe.M1)
        runCurrent()
        assertEquals(listOf(expected), inspect.inspect(key, clock()).rows)
        assertTrue(inspect.inspect(key, clock()).pending.isEmpty())
        next.disconnect()
    }

    private fun row(offset: Long, price: Double, size: Long, contract: String = symbol,
                    count: Int = 1, key: String? = null): ProtoWriter.() -> Unit = {
        string(Rf.SYMBOL, contract); string(Rf.EXCHANGE, "CME")
        int32(Rf.BAR_TYPE, 1); int32(RangeBarFields.SUBTYPE, 1); string(RangeBarFields.SPECIFIER, "1")
        int32(119204, count); int64(RangeBarFields.VOLUME, size)
        int32(RangeBarFields.BAR_SECONDS, ((start + offset) / 1_000).toInt())
        int32(RangeBarFields.BAR_USECS, ((offset % 1_000) * 1_000).toInt())
        double(Rf.OPEN_PRICE, price); double(Rf.CLOSE_PRICE, price)
        double(Rf.HIGH_PRICE, price); double(Rf.LOW_PRICE, price)
        if (key != null) string(Rf.REQUEST_KEY, key)
    }

    @Test fun watchListHasTheMinuteBeforeAChartIsOpenedAndReusesItAcrossFrames() = runTest {
        var clock = start - 4_000
        val server = FakeRithmicServer().apply { filterHistoryRange = true }
        val broker = client(server) { clock }
        broker.connect(); broker.watchQuotes(setOf(symbol)); runCurrent()
        clock = start + 23_000
        server.print(start, 5688.0, 900, snapshot = true)
        server.print(start + 200, 5500.0, 2)
        server.print(start + 3_000, 5507.25, 9)
        server.print(start + 8_000, 5490.0, 3)
        server.print(clock, 5501.0, 4)
        runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).isEmpty())
        broker.watch(symbol, Timeframe.M1); runCurrent()
        val expected = Candle(start, 550000, 550725, 549000, 550100, 18)
        assertEquals(expected, broker.history(symbol, Timeframe.M1).last())
        val frames = listOf(Timeframe.M1, Timeframe.M5, Timeframe.M15, Timeframe.H1, Timeframe.ofSeconds(30))
        broker.watchAll(frames.map { symbol to it }); runCurrent()
        for (frame in frames) assertEquals(expected, broker.history(symbol, frame).last(), frame.id)
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        assertTrue(server.requests(Rt.REQUEST_TICK_BAR_REPLAY).isEmpty())
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).none {
            it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND && it.int(Rf.BAR_PERIOD) == 1 })
        val count = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        broker.watch(symbol, Timeframe.M5); runCurrent()
        clock += 1_000
        server.print(clock, 5500.5, 1); runCurrent()
        broker.watch(symbol, Timeframe.M1); runCurrent()
        assertEquals(expected.copy(close = 550050, volume = 19), broker.history(symbol, Timeframe.M1).last())
        assertEquals(count, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size, "a hot switch needs no history")
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        broker.watchAll(emptyList()); runCurrent()
        assertEquals(RithmicEnums.REQUEST_UNSUBSCRIBE, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).last().int(Rf.REQUEST))
        broker.disconnect(); runCurrent()
    }

    @Test fun quickReplayAtThreeSecondsPaintsOneJoinedMinuteWithoutAPartialFlash() = runTest {
        val clock = { start + 3_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply {
            silentTimeReplay = { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND }
            replayOverride = { request ->
                if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND)
                    List(4) { i -> Candle(start + i * 1_000L, 550000, 550125, 549900, 550025, 2) }
                else emptyList()
            }
        }
        val b = client(server, clock)
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        advanceTimeBy(100)
        server.print(clock(), 5500.25, 2); runCurrent()
        fun reads() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).filter { it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND }
        advanceTimeBy(899); runCurrent()
        assertTrue(reads().isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(start / 1_000, reads().single().long(Rf.START_INDEX))
        assertEquals(start / 1_000 + 4, reads().single().long(Rf.FINISH_INDEX))
        advanceTimeBy(20)
        server.print(clock(), 5502.0, 3); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        advanceTimeBy(80)
        server.silentTimeReplay = null
        server.finishHeldReplays(); runCurrent()
        assertEquals(1_100L, testScheduler.currentTime)
        assertEquals(Candle(start, 550000, 550200, 549900, 550200, 11), b.history(symbol, Timeframe.M1).single())
        advanceTimeBy(1_000); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertEquals(1, reads().size)
        b.disconnect(); runCurrent()
    }

    @Test fun firstPrintAtThreeSecondsPaintsAfterTheShortWaitWhileHistoryIsDelayed() = runTest {
        val clock = { start + 3_000L + testScheduler.currentTime }
        var reads = 0
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND && ++reads == 4)
                    List(4) { i -> Candle(start + i * 1_000L, 550000, 550125, 549900, 550025, 2) }
                else emptyList()
            }
            tickRows = { emptyList() }
        }
        val b = client(server, clock)
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        server.print(clock(), 5700.0, 90, snapshot = true); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        advanceTimeBy(100)
        server.print(clock(), 5500.25, 2); runCurrent()
        advanceTimeBy(1_399); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(Candle(start, 550025, 550025, 550025, 550025, 2), b.minutePreviews.value[symbol])
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        server.print(clock(), 5502.0, 3); runCurrent()
        advanceTimeBy(4_000); runCurrent()
        assertEquals(3, reads)
        assertEquals(Candle(start, 550025, 550200, 550025, 550200, 5), b.minutePreviews.value[symbol])
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        advanceTimeBy(5_000); runCurrent()
        assertEquals(4, reads)
        assertTrue(b.minutePreviews.value.isEmpty())
        // The 03.100 print is already owned by second replay. Only 04.500 is appended.
        assertEquals(Candle(start, 550000, 550200, 549900, 550200, 11), b.history(symbol, Timeframe.M1).single())
        b.disconnect(); runCurrent()
    }

    @Test fun emptyReplayKeepsPreviewOutOfHistoryUntilTheNativeClose() = runTest {
        val clock = { start + 3_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() }; tickRows = { emptyList() } }
        val b = client(server, clock)
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        advanceTimeBy(500)
        server.print(clock(), 5501.0, 2); runCurrent()
        advanceTimeBy(55_000)
        server.print(clock(), 5500.25, 3); runCurrent()
        assertEquals(Candle(start, 550100, 550100, 550025, 550025, 5), b.minutePreviews.value[symbol])
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        advanceTimeBy(1_500)
        server.minute(start, 5505.0, 41); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertEquals(Candle(start, 550000, 550500, 549900, 550025, 41), b.history(symbol, Timeframe.M1).single())
        b.disconnect(); runCurrent()
    }

    @Test fun previewFollowsTheActualWatchAndIsDiscardedAtRollover() = runTest {
        var clock = start + 3_000L
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server) { clock }
        b.connect(); b.searchInstruments("@MES")
        b.watchQuotes(setOf(symbol)); runCurrent()
        clock += 200
        server.print(clock, 5501.0, 2); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        clock = start + 4_600L
        b.watch("@MES", Timeframe.M1); runCurrent()
        assertEquals(setOf("@MES"), b.minutePreviews.value.keys)
        b.watch(symbol, Timeframe.M5); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertTrue(b.history(symbol, Timeframe.M5).isEmpty())
        b.watch(symbol, Timeframe.M1); runCurrent()
        assertEquals(setOf(symbol), b.minutePreviews.value.keys)
        clock = start + 60_200L
        server.print(clock, 5498.0, 7); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertEquals(Candle(start + 60_000L, 549800, 549800, 549800, 549800, 7),
            b.history(symbol, Timeframe.M1).single())
        b.disconnect(); runCurrent()
    }

    @Test fun disconnectDropsThePartialMinute() = runTest {
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server) { start + 3_000 + testScheduler.currentTime }
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        server.print(start + 3_000, 5501.0, 2); runCurrent()
        advanceTimeBy(1_500); runCurrent()
        assertNotNull(b.minutePreviews.value[symbol])
        b.disconnect(); runCurrent()
        assertTrue(b.minutePreviews.value.isEmpty())
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
    }

    @Test fun firstOpenAt23SecondsReplaysOnlyThePrefixOnceAcrossWindows() = runTest {
        val clock = { start + 23_200L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_TYPE) == 1) List(25) { i ->
                    Candle(start + i * 1000L, 550000, if (i == 7) 557500 else 550000, 548000, 550000, 2)
                } else emptyList()
            }
        }
        val b = client(server, clock)
        b.connect(); b.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5, symbol to Timeframe.H1)); runCurrent()
        server.print(start + 23_500, 5599.0, 100) // in the subscription second, owned by replay
        server.print(start + 24_000, 5503.0, 3)
        server.print(start + 24_123, 5505.0, 4)
        runCurrent()
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        advanceTimeBy(2_100); runCurrent()
        val expected = Candle(start, 550000, 557500, 548000, 550500, 55)
        for (frame in listOf(Timeframe.M1, Timeframe.M5, Timeframe.H1))
            assertEquals(expected, b.history(symbol, frame).single())
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_TYPE) == 1 })
        assertTrue(server.requests(Rt.REQUEST_TICK_BAR_REPLAY).isEmpty())
        assertFalse(b.market.value.statusMessage.contains("补齐"))
        b.disconnect(); runCurrent()
    }

    @Test fun chartPrefixAndFullSessionTapeShareTheTickerButNeverImportEachOthersHistory() = runTest {
        // The fixture's first hour begins at the session open. Keep the older trade in the same session.
        val offset = Timeframe.M5.millis
        val minute = start + offset
        val clock = { minute + 23_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply {
            replayOverride = { emptyList() }
            tapeRows = listOf(row(offset - 60_000, 5499.0, 11), row(offset + 3_000, 5500.0, 5))
            tickRows = { listOf(row(offset + 3_000, 5500.0, 5), row(offset + 23_800, 5490.0, 2), row(offset + 24_005, 5502.0, 3)) }
        }
        val broker = client(server, clock)
        broker.connect()
        val frames = mutableListOf<OrderFlowFrame>()
        val reader = backgroundScope.launch { broker.marketData.orderFlow(symbol).toList(frames) }
        broker.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5))
        runCurrent()
        server.print(minute + 23_800, 5490.0, 2)
        server.print(minute + 24_005, 5502.0, 3)
        server.print(minute + 24_100, 5501.0, 4)
        advanceTimeBy(2_101); runCurrent()
        val expected = Candle(minute, 550000, 550200, 549000, 550100, 14)
        assertEquals(expected, broker.history(symbol, Timeframe.M1).single())
        assertEquals(expected, broker.history(symbol, Timeframe.M5).single())
        assertEquals(25L, frames.last().analysis.totalVolume)
        val history = server.requests(Rt.REQUEST_TICK_BAR_REPLAY)
        assertTrue(history.any { !it.has(Rf.USER_MAX_COUNT) })
        assertEquals(1, history.count { it.has(Rf.USER_MAX_COUNT) })
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).count { it.long(Rf.UPDATE_BITS) == 3L })
        reader.cancel(); runCurrent()
        server.print(minute + 26_000, 5501.0, 2); runCurrent()
        assertEquals(16L, broker.history(symbol, Timeframe.M1).single().volume)
        broker.disconnect()
    }

    @Test fun sparseSecondsRecoverThroughTickReplayWithoutDuplicatingOrderFlowOrEqualTrades() = runTest {
        val clock = { start + 23_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply {
            replayOverride = { emptyList() }
            tickRows = { listOf(row(350, 5500.0, 1), row(350, 5500.0, 1),
                row(3_700, 5510.0, 5), row(23_800, 5490.0, 2), row(24_005, 5502.0, 3)) }
        }
        val b = client(server, clock)
        b.connect(); b.watchOrderFlow(symbol); b.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5)); runCurrent()
        server.print(start + 23_800, 5490.0, 2); server.print(start + 24_005, 5502.0, 3)
        server.print(start + 24_100, 5501.0, 4)
        advanceTimeBy(2_101); runCurrent()
        val request = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).single()
        assertEquals(1, request.int(Rf.BAR_TYPE))
        assertEquals("1", request.str(RangeBarFields.SPECIFIER))
        assertEquals(start / 1_000, request.long(Rf.START_INDEX))
        assertEquals(start / 1_000 + 25, request.long(Rf.FINISH_INDEX))
        val expected = Candle(start, 550000, 551000, 549000, 550100, 16)
        assertEquals(expected, b.history(symbol, Timeframe.M1).single())
        assertEquals(expected, b.history(symbol, Timeframe.M5).single())
        assertEquals(listOf(2L, 3L, 4L), b.orderFlow.value.trades.map { it.size })
        assertTrue(b.orderFlow.value.trades.all { it.aggressor == Side.BUY })
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).count { it.long(Rf.UPDATE_BITS) == 3L })
        b.disconnect(); runCurrent()
    }

    @Test fun truncatedMalformedOrStaleTicksNeverPublishAFalseOpen() = runTest {
        val clock = { start + 23_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server, clock)
        val witness = row(24_000, 5501.0, 3)
        val invalid = listOf(listOf(row(2_000, 5500.0, 1, key = "more"), witness),
            listOf(row(500, 5500.0, 1, contract = "OTHER"), witness),
            listOf(row(1_000, 5500.0, 1, count = 2), witness))
        var attempt = 0
        server.tickRows = { invalid[attempt++] }
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        server.print(start + 24_000, 5501.0, 3)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(3, attempt)
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        assertTrue(b.market.value.statusMessage.contains("补齐"))
        b.disconnect(); runCurrent()
    }

    @Test fun minuteCorrectionRebuildsHigherBarsAndNeverAddsVolumeTwice() = runTest {
        var clock = start - 3_000L
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server) { clock }
        b.connect(); b.watchQuotes(setOf(symbol)); runCurrent()
        clock = start + 23_000L
        server.print(start + 500, 5590.0, 100)
        server.print(start + 1_000, 5410.0, 200)
        b.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5)); runCurrent()
        clock = start + 61_000L
        server.print(clock, 5502.0, 5); runCurrent()
        server.minute(start, 5503.0, 30); server.minute(start, 5503.0, 30); runCurrent()
        assertEquals(Candle(start, 550000, 550300, 549900, 550200, 35), b.history(symbol, Timeframe.M5).single())
        assertEquals(30L, b.history(symbol, Timeframe.M1).first().volume)
        server.minute(start, 5508.0, 42, 5497.0); runCurrent()
        assertEquals(Candle(start, 550000, 550800, 549700, 550200, 47), b.history(symbol, Timeframe.M5).single())
        b.disconnect(); runCurrent()
    }

    @Test fun boundedTapeKeepsCurrentBarsAndDoesNotInventNoTradeBuckets() {
        val local = RithmicIntraday(start - 2_000L)
        repeat(ORDER_FLOW_TRADE_LIMIT + 5) { local.trade(MarketTrade(start, 550000, 1)) }
        assertEquals(ORDER_FLOW_TRADE_LIMIT, local.recent(start).size)
        assertEquals(ORDER_FLOW_TRADE_LIMIT + 5L, local.bucket(Timeframe.M1, start, start)?.candle?.volume)
        assertNull(local.bucket(Timeframe.M1, start + 60_000, start + 80_000)?.candle)
        local.trade(MarketTrade(start + 120_000, 550100, 2))
        assertEquals(1, local.recent(start + 120_000).size)
        local.trade(MarketTrade(start + 3_600_000, 550125, 1))
        assertNull(local.bucket(ONE_SECOND, start, start + 3_600_000))
        assertEquals(ORDER_FLOW_TRADE_LIMIT + 5L, local.bucket(Timeframe.M1, start, start)?.candle?.volume)
    }

    @Test fun aLateFirstPrintCanVerifySparseRecoveryBeforeTheMinuteCloses() = runTest {
        val clock = { start + 23_000L + testScheduler.currentTime }
        val server = FakeRithmicServer().apply {
            replayOverride = { emptyList() }
            tickRows = { listOf(row(1_005, 5503.0, 4), row(37_005, 5505.0, 3)) }
        }
        val b = client(server, clock)
        b.connect(); b.watch(symbol, Timeframe.M1); runCurrent()
        advanceTimeBy(14_005); runCurrent()
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        assertTrue(server.requests(Rt.REQUEST_TICK_BAR_REPLAY).isEmpty())
        server.print(clock(), 5505.0, 3)
        advanceTimeBy(1_100); runCurrent()
        assertEquals(Candle(start, 550300, 550500, 550300, 550500, 7), b.history(symbol, Timeframe.M1).single())
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        b.disconnect(); runCurrent()
    }

    @Test fun aliasAndDatedChartShareTheFeedAndReleaseItOnlyAfterTheLastWindow() = runTest {
        var clock = start - 5_000L
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server) { clock }
        b.connect(); b.searchInstruments("@MES")
        b.watchQuotes(setOf(symbol)); runCurrent()
        clock = start + 29_000L
        server.print(start + 3_000L, 5500.0, 2)
        server.print(clock, 5500.25, 4)
        runCurrent()
        b.watchAll(listOf("@MES" to Timeframe.M5, symbol to Timeframe.M1)); runCurrent()
        val expected = Candle(start, 550000, 550025, 550000, 550025, 6)
        assertEquals(expected, b.history("@MES", Timeframe.M5).single())
        assertEquals(expected, b.history(symbol, Timeframe.M1).single())
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        b.watch("@MES", Timeframe.M5); runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        b.watchAll(emptyList()); runCurrent()
        assertEquals(listOf(RithmicEnums.REQUEST_SUBSCRIBE, RithmicEnums.REQUEST_UNSUBSCRIBE),
            server.requests(Rt.REQUEST_TIME_BAR_UPDATE).map { it.int(Rf.REQUEST) })
        b.disconnect(); runCurrent()
    }

    @Test fun quoteUnsubscribeBreaksCoverageEvenIfTheSymbolIsImmediatelyOpenedAgain() = runTest {
        var clock = start - 4_000L
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val b = client(server) { clock }
        b.connect(); b.watchQuotes(setOf(symbol)); runCurrent()
        clock = start + 4_000L
        server.print(clock, 5600.0, 111); runCurrent()
        b.watchQuotes(emptySet()); runCurrent()
        clock = start + 23_000L
        b.watch(symbol, Timeframe.M1); runCurrent()
        server.print(start + 24_000L, 5501.0, 2); runCurrent()
        assertTrue(b.history(symbol, Timeframe.M1).isEmpty())
        assertTrue(b.market.value.statusMessage.contains("补齐"))
        b.disconnect(); runCurrent()
    }

    @Test fun correctionAlsoReplacesTheCachedPrefixForSubsequentTrades() {
        val local = RithmicIntraday(start - 4_000)
        local.trade(MarketTrade(start, 559000, 100))
        local.trade(MarketTrade(start + 61_000, 550200, 5))
        assertEquals(559000L, local.forming(Timeframe.M5, start + 61_000)?.high)
        local.close(Candle(start, 550000, 550300, 549900, 550025, 30))
        local.trade(MarketTrade(start + 61_500, 550250, 4))
        assertEquals(Candle(start, 550000, 550300, 549900, 550250, 39),
            local.forming(Timeframe.M5, start + 61_500))
        assertFalse(local.bucket(Timeframe.M5, start, start + 300_000)!!.confirmed)
        for (i in 1..4) local.close(Candle(start + 60_000L * i, 550000, 550300, 549900, 550025, 10))
        val closed = assertNotNull(local.bucket(Timeframe.M5, start, start + 300_000))
        assertTrue(closed.confirmed)
        assertEquals(70L, closed.candle?.volume)
    }
}
