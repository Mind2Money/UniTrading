package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicClosedBarTest {
    private val symbol = "@MNQ"
    private val contract = "MNQH7"
    private val frame = Timeframe.M5
    private val start = Instant.parse("2026-12-29T03:20:00Z").toEpochMilliseconds()
    private val end = start + frame.millis
    // Conflicting feeds are synthetic. The exact-period bar owns all fields, including volume.
    private val exact = Candle(start, 2823725, 2825775, 2822425, 2824650, 3200)
    private val aggregate = Candle(start, 2824350, 2825775, 2824225, 2824650, 2320)
    private val previous = exact.copy(timeMs = start - frame.millis, close = 2823775)
    private val key = symbol to frame
    private val env = RithmicEnvironment.TEST
    private val store = object : CandleCacheStore {
        private val data = mutableMapOf<String, String>()
        override suspend fun read(key: String) = data[key]
        override suspend fun write(key: String, value: String) { data[key] = value }
    }
    private var clock = start - 3_000L
    private val server = FakeRithmicServer().apply {
        frontMonthSuffix = "H7"
        knownSymbols[contract] = "CME"
        knownSymbols["MNQ"] = "CME" // Product-code history for the continuous chart.
        historyNow = { clock }
        replayOverride = { request ->
            when (request.int(Rf.BAR_PERIOD)) {
                5 -> listOf(previous, exact)
                1 -> listOf(previous, exact).flatMap(::consistentMinutes)
                else -> emptyList()
            }
        }
    }

    private suspend fun TestScope.openMinuteChart(): RithmicBroker {
        val broker = RithmicBroker(RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "fixture", "offline"),
            server, backgroundScope, { clock }, store, 10, 120, cacheIdentity = "fixture", onDemandHistory = true)
        broker.connect()
        broker.searchInstruments("MNQ")
        broker.watch(symbol, Timeframe.M1)
        runCurrent()
        return broker
    }

    private suspend fun TestScope.openChart(): RithmicBroker {
        val broker = openMinuteChart()
        for (i in 0..1) {
            clock = start + (i + 1) * 60_000L
            push(minute(i), 60)
            runCurrent()
        }
        assertEquals(minute(1), broker.history(symbol, Timeframe.M1).last())
        broker.watchAll(listOf(key, key))
        runCurrent()
        assertEquals(previous, broker.history(symbol, frame).first())
        return broker
    }

    private fun push(bar: Candle, period: Int) = server.plant(RithmicEnums.INFRA_HISTORY).push {
        int32(Rf.TEMPLATE_ID, Rt.TIME_BAR)
        string(Rf.SYMBOL, contract); string(Rf.EXCHANGE, "CME")
        int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, period.toString())
        int32(Rf.BAR_MARKER, (bar.timeMs / 1000 + period).toInt())
        double(Rf.OPEN_PRICE, bar.open / 100.0); double(Rf.HIGH_PRICE, bar.high / 100.0)
        double(Rf.LOW_PRICE, bar.low / 100.0); double(Rf.CLOSE_PRICE, bar.close / 100.0)
        int64(Rf.BAR_VOLUME, checkNotNull(bar.volume))
    }

    private fun consistentMinutes(candle: Candle) = List(5) { i -> candle.copy(timeMs = candle.timeMs + i * 60_000L, volume = 640L) }
    private fun minute(i: Int) = aggregate.copy(timeMs = start + i * 60_000L, volume = 464)
    private fun replays() = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count {
        it.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && it.int(Rf.BAR_PERIOD) == 5
    }

    @Test fun fiveMinuteCloseIsCheckedEvenWithoutTheNextTradeAndSurvivesLateMinutes() = runTest {
        val broker = openChart()
        val before = replays()
        for (i in 2..4) {
            clock = start + (i + 1) * 60_000L
            push(minute(i), 60)
            runCurrent()
        }
        assertEquals(aggregate, broker.history(symbol, frame).last())
        push(minute(4), 60)
        runCurrent()
        clock = end + 3_000L
        advanceTimeBy(3_000L); runCurrent()
        assertEquals(exact, broker.history(symbol, frame).last())
        push(minute(0), 60)
        advanceTimeBy(4_000L); runCurrent()
        assertEquals(before + 1, replays())
        assertEquals(listOf(previous, exact), broker.history(symbol, frame))
        assertEquals(exact, broker.cachedHistory(symbol, frame).candles.last())
        broker.disconnect()
    }

    @Test fun nativeFiveMinutePushWinsForDisplayButStillNeedsIndependentReplay() = runTest {
        val broker = openChart()
        val before = replays()
        clock = end
        for (i in 2..3) push(minute(i), 60)
        push(exact, 300)
        push(minute(4), 60)
        advanceTimeBy(5_001L); runCurrent()
        assertEquals(exact, broker.history(symbol, frame).last())
        assertEquals(before + 1, replays())
        assertEquals(exact, broker.cachedHistory(symbol, frame).candles.last())
        broker.disconnect()
    }

    @Test fun delayedNativeReplayPreservesTheNewBarAndDoesNotDoubleVolume() = runTest {
        val broker = openChart()
        clock = end
        for (i in 2..4) push(minute(i), 60)
        val before = replays()
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, contract)
            int32(Rf.SSBOE, (end / 1000).toInt()); double(Rf.TRADE_PRICE, 28246.25)
            int32(Rf.TRADE_SIZE, 7)
        }
        runCurrent()
        clock = end + 3_000L
        advanceTimeBy(3_000L); runCurrent()
        assertEquals(before + 1, replays())
        assertEquals(listOf(exact, Candle(end, 2824625, 2824625, 2824625, 2824625, 7)),
            broker.history(symbol, frame).takeLast(2))
        broker.disconnect()
    }

    @Test fun basisTailCannotUndoAnExactCloseOnReload() {
        val next = aggregate.copy(timeMs = end)
        assertEquals(listOf(previous, exact, next),
            joinVerifiedTail(listOf(previous, exact), listOf(aggregate, next), frame, 10))
    }

    @Test fun switchingAt1133ChecksThe1120BarEvenWithACompleteMinuteCache() = runTest {
        clock = end + frame.millis + 180_000L
        val minutes = (0 until 50).map { minute(it - 40) }
        val next = exact.copy(timeMs = end, open = 2824625, close = 2824300)
        seedMinutes(store, "fixture", symbol, minutes, clock)
        server.replayOverride = { request ->
            when (request.int(Rf.BAR_PERIOD)) {
                1 -> listOf(exact, next).flatMap(::consistentMinutes)
                5 -> listOf(exact, next)
                else -> emptyList()
            }
        }
        val broker = openMinuteChart()
        val before = replays()
        broker.watch(symbol, frame)
        runCurrent()
        assertEquals(before, replays(), "the chart should open from the minute cache immediately")
        // The M1 foreground request already corrected the previous hour before switching.
        assertEquals(exact, broker.history(symbol, frame).single { it.timeMs == start })
        advanceTimeBy(4_000L); runCurrent()
        assertEquals(listOf(exact, next), broker.history(symbol, frame).takeLast(2))
        assertEquals(listOf(exact, next), broker.cachedHistory(symbol, frame).candles.takeLast(2))
        assertTrue(replays() > before)
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).any { it.int(Rf.BAR_PERIOD) == 1 &&
            it.long(Rf.FINISH_INDEX) == (end + frame.millis) / 1000L })
        assertEquals("MNQ", server.requests(Rt.REQUEST_TIME_BAR_REPLAY).last { it.int(Rf.BAR_PERIOD) == 5 }.str(Rf.SYMBOL))
        broker.disconnect()
    }
}
