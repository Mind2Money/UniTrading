package com.unitrading.tradovate

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TradovateTradeAdapterTest {
    private val spec = Instrument("MESZ6", "MES", "Future", 6, 250_000, 1_250_000)
    private val clock = 1_798_589_000_000L
    private val buy = """{"t":0,"p":0,"s":32,"b":-1,"a":0,"bs":900,"as":1900,"id":120}"""
    private val sell = """{"t":-2,"p":-1,"s":15,"b":-1,"a":0,"id":119}"""
    private fun packet(rows: String, channel: String = "12.5") =
        """{"id":$channel,"bp":22001,"bt":$clock,"ts":0.25,"tks":[$rows]}"""
    private fun parse(json: String) = parseTradePacket(Json.parseToJsonElement(json).jsonObject, spec)

    @Test fun exactOffsetsAndTradeSizeOnly() {
        val result = parse(packet("$buy,$sell"))
        assertFalse(result.incomplete)
        assertEquals(MarketTrade(clock, 5_500_250_000L, 32, Side.BUY, 120, 5_500_000_000L, 5_500_250_000L,
            DirectionSource.BID_ASK_INFERRED), result.trades.first())
        assertEquals(clock - 2, result.trades.last().timeMs)
        assertEquals(Side.SELL, result.trades.last().aggressor)
        assertEquals(47L, result.trades.sumOf { it.size })
    }

    @Test fun noDirectionFromCrossedLockedInsideOrMissingQuotes() {
        val rows = listOf(""""b":2,"a":1""", """"b":0,"a":0""", """"b":-1,"a":1""", """"a":0""", """"b":0""")
        for (quote in rows) {
            val trade = parse(packet("""{"p":0,"s":6,"t":0,$quote}""")).trades.single()
            assertNull(trade.aggressor)
            assertEquals(DirectionSource.UNKNOWN, trade.directionSource)
        }
    }

    @Test fun filtersBadRowsAndNeverFabricatesTradesFromBarsOrQuotes() {
        val invalid = """{"t":0,"p":1,"s":1.5},{"p":1,"t":3,"s":0},{"s":1,"p":0,"t":9223372036854775807},null"""
        val result = parse(packet("$invalid,$buy"))
        assertTrue(result.incomplete)
        assertEquals(1, result.trades.size)
        assertTrue(parse(packet(buy).replace("0.25", "0.5")).incomplete)
        assertTrue(parse("""{"bars":[{"close":5500,"volume":99}]}""").trades.isEmpty())
        assertTrue(parse("""{"entries":{"Trade":{"size":300}}}""").trades.isEmpty())
        assertFalse(parse("""{"eoh":true}""").incomplete)
    }

    /** Wire sends real-time and historical packets before the request acknowledgement. */
    private inner class TapeWire(val mock: MockTradovateWire = MockTradovateWire(), val deny: Boolean = false,
        val script: (suspend TapeWire.(Int) -> String)? = null) :
        TradovateWire by mock {
        val starts = mutableListOf<JsonObject>()
        val cancels = mutableListOf<String>()

        suspend fun push(charts: String) {
            mock.market.queue.send("""a[{"e":"chart","d":{"charts":[$charts]}}]""")
        }

        override suspend fun socket(url: String): TradovateWireSocket {
            val delegate = mock.socket(url)
            if (delegate !== mock.market) return delegate
            return object : TradovateWireSocket by delegate {
                override suspend fun send(text: String) {
                    val route = text.substringBefore('\n')
                    if (route == "md/cancelChart") {
                        cancels.add(Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject["subscriptionId"].toString())
                    }
                    if (route != "md/getChart" || "UnderlyingUnits" !in text || "Tick" !in text) return delegate.send(text)
                    starts.add(Json.parseToJsonElement(text.substringAfter("\n\n")).jsonObject)
                    val id = text.split('\n')[1]
                    if (deny) {
                        mock.market.queue.send("""a[{"s":403,"i":$id,"d":{"errorCode":"AccessDenied"}}]""")
                        return
                    }
                    val response = script?.invoke(this@TapeWire, starts.size) ?: run {
                        val opening = sell.replace("-2,", "-3800000,")
                        push(packet(buy, "13.5") + "," + packet("$opening,$buy", "1.25e1") + """,{"id":12.5,"eoh":true}""")
                        """{"historicalId":12.5,"realtimeId":13.5}"""
                    }
                    mock.market.queue.send("""a[{"s":200,"i":$id,"d":$response}]""")
                }
            }
        }
    }

    private suspend fun TestScope.broker(wire: TapeWire, now: () -> Long = { clock }): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4_102_444_800_000)
        return TradovateBroker(session, wire, backgroundScope, now = now,
            budgets = TradovateRequestBudgets(testScheduler.timeSource)).also { it.connect() }
    }

    @Test fun oneSubscriptionForMultipleViewsAcceptsEarlyPagesAndReleasesOnlyItsOwnIds() = runTest {
        val wire = TapeWire()
        val broker = broker(wire)
        runCurrent()
        assertTrue(wire.starts.isEmpty())
        val first = mutableListOf<OrderFlowFrame>()
        val second = mutableListOf<OrderFlowFrame>()
        val one = backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(first) }
        val two = backgroundScope.launch { broker.marketData.orderFlow("MESZ6", OrderFlowSettings(Timeframe.M5)).toList(second) }
        advanceTimeBy(250)
        val start = wire.starts.single()
        assertEquals("MESZ6", start.str("symbol"))
        val range = start.getValue("timeRange").jsonObject
        assertEquals("2026-12-29T23:00:00Z", range.str("asFarAsTimestamp"))
        assertEquals(setOf("asFarAsTimestamp"), range.keys)
        assertEquals(1L, start.getValue("chartDescription").jsonObject.long("elementSize"))
        assertEquals("UnderlyingUnits", start.getValue("chartDescription").jsonObject.str("elementSizeUnit"))
        for (frame in listOf(first.last(), second.last())) {
            assertEquals(TapeStatus.LIVE, frame.status)
            assertEquals(47L, frame.analysis.totalVolume)
            assertEquals(17L, frame.analysis.delta)
            assertEquals(32L, frame.bubbles.single().size)
            assertFalse(frame.gap)
        }
        assertTrue("md/subscribeDOM" !in wire.mock.market.sent)
        assertTrue(broker.history("MESZ6", Timeframe.M1).isEmpty())
        one.cancelAndJoin()
        runCurrent()
        assertTrue(wire.cancels.isEmpty())
        wire.push(packet("""{"t":-86400000,"p":0,"s":900,"id":121}""", "12.5"))
        wire.push(packet("""{"t":50,"p":0,"s":40,"id":121}""", "13.5"))
        advanceTimeBy(100)
        assertEquals(40L, second.last().analysis.totalUnknown)
        assertEquals(87L, second.last().analysis.totalVolume)
        two.cancelAndJoin()
        advanceTimeBy(500)
        assertEquals(setOf("12.5", "13.5"), wire.cancels.toSet())
        assertTrue(wire.mock.requests.none { it.path.startsWith("order/") })
        assertTrue(broker.market.value.tradingReady)
    }

    private val opening = """{"t":-3799500,"p":0,"s":17,"b":-1,"a":0}"""
    private val recent = """{"t":-1000,"p":-1,"s":22,"b":-1,"a":0}"""
    private val live = """{"t":0,"p":0,"s":33,"b":-1,"a":0}"""

    @Test fun liveOnlyReplyRecoversASeparateBoundedPageWithoutDuplicatingAnonymousTrades() = runTest {
        val wire = TapeWire { request ->
            if (request == 1) {
                push(packet(live, "13"))
                """{"realtimeId":13}"""
            } else {
                push(packet("$opening,$opening,$live", "22") + """,{"id":22,"eoh":true}""")
                """{"historicalId":22,"realtimeId":23}"""
            }
        }
        val broker = broker(wire)
        val data = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(data) }
        advanceTimeBy(6_000)
        assertEquals(2, wire.starts.size)
        val range = wire.starts.last().getValue("timeRange").jsonObject
        assertEquals("2026-12-29T23:00:00Z", range.str("asFarAsTimestamp"))
        assertNotNull(range.str("closestTimestamp"))
        assertEquals(67L, data.last().analysis.totalVolume)
        assertEquals(2, data.last().analysis.bars.size)
        assertFalse(data.last().gap)
        assertEquals(setOf("22", "23"), wire.cancels.toSet())
        wire.push(packet("""{"t":50,"p":0,"s":40}""", "13"))
        advanceTimeBy(100)
        assertEquals(107L, data.last().analysis.totalVolume)
        assertTrue(broker.market.value.tradingReady)
    }

    @Test fun aRecentOnlyPageWalksBackWithAnExclusiveCursorWhileLiveStaysSubscribed() = runTest {
        val wire = TapeWire { request ->
            if (request == 1) {
                push(packet(recent, "12") + """,{"id":12,"eoh":true}""")
                """{"historicalId":12,"realtimeId":13}"""
            } else {
                push(packet(live, "13") + "," + packet("$opening,$recent", "22") + """,{"id":22,"eoh":true}""")
                """{"historicalId":22}"""
            }
        }
        val broker = broker(wire)
        val data = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(data) }
        advanceTimeBy(6_000)
        assertEquals(2, wire.starts.size)
        assertEquals("2026-12-30T00:03:19Z", wire.starts.last().getValue("timeRange").jsonObject.str("closestTimestamp"))
        assertEquals(72L, data.last().analysis.totalVolume)
        assertEquals(22L, data.last().analysis.totalSell)
        assertFalse(data.last().gap)
        assertEquals(listOf("22"), wire.cancels)
    }

    @Test fun invalidOrEmptyEohDoesNotCacheLiveAsFullHistoryAndRetryKeepsOnlyOneLiveLeg() = runTest {
        val wire = TapeWire { request ->
            when (request) {
                1 -> {
                    push(packet(live, "13") + """,{"id":12,"tks":[{}]},{"id":12,"eoh":true}""")
                    """{"historicalId":12,"realtimeId":13}"""
                }
                2 -> {
                    push("""{"id":22,"eoh":true}""")
                    """{"historicalId":22}"""
                }
                else -> {
                    push(packet(opening, "32") + """,{"id":32,"eoh":true}""")
                    """{"historicalId":32}"""
                }
            }
        }
        val broker = broker(wire)
        val data = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(data) }
        advanceTimeBy(10_000)
        val replay = assertNotNull((broker.marketData as TapeReplaySource).replayFor(data.last().contract!!))
        assertEquals(TapeReplayStatus.EMPTY, replay.replayStatus.value)
        assertEquals(33L, data.last().analysis.totalVolume)
        assertTrue(data.last().gap)
        assertEquals(2, wire.starts.size)
        replay.retryReplay()
        replay.retryReplay()
        advanceTimeBy(5_000)
        assertEquals(3, wire.starts.size)
        assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
        assertEquals(50L, data.last().analysis.totalVolume)
        assertFalse(data.last().gap)
        assertEquals(setOf("22", "32"), wire.cancels.toSet())
        assertTrue(wire.mock.requests.none { it.path.startsWith("order/") })
    }

    @Test fun sharedIdKeepsLivePacketsFollowingEarlyEohInsideTheSameFrame() = runTest {
        val wire = TapeWire {
            push(packet(opening, "12") + """,{"id":12,"eoh":true},""" + packet(live, "12"))
            """{"historicalId":12,"realtimeId":12}"""
        }
        val broker = broker(wire)
        val data = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(data) }
        advanceTimeBy(3_000)
        assertEquals(1, wire.starts.size)
        assertEquals(50L, data.last().analysis.totalVolume)
        assertFalse(data.last().gap)
    }

    @Test fun timedOutHistoryCanBeReplacedWithoutKeepingThePartialPageOrLatePackets() = runTest {
        val wire = TapeWire { request ->
            if (request == 1) {
                push(packet(recent, "12") + "," + packet(live, "13"))
                """{"historicalId":12,"realtimeId":13}"""
            } else {
                push(packet("$opening,$recent", "22") + """,{"id":22,"eoh":true}""")
                """{"historicalId":22}"""
            }
        }
        val broker = broker(wire)
        val data = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(data) }
        advanceTimeBy(36_000)
        assertEquals(2, wire.starts.size)
        wire.push(packet(recent, "12") + """,{"id":12,"eoh":true}""")
        advanceTimeBy(150)
        assertEquals(72L, data.last().analysis.totalVolume)
        assertFalse(data.last().gap)
        assertEquals(listOf("22"), wire.cancels)
    }

    @Test fun historyTimeoutRetriesOnlyTheMissingCursorOnceAndKeepsTheSameLiveChannel() = runTest {
        for (recover in listOf(true, false)) {
            val wire = TapeWire { request ->
                when (request) {
                    1 -> {
                        push(packet(recent, "12") + """,{"id":12,"eoh":true}""")
                        """{"historicalId":12,"realtimeId":13}"""
                    }
                    2 -> """{"historicalId":22}"""
                    else -> {
                        if (recover) push(packet(opening, "32") + """,{"id":32,"eoh":true}""")
                        """{"historicalId":32}"""
                    }
                }
            }
            val broker = broker(wire)
            val source = broker.marketData as SharedTradeFeed
            val data = mutableListOf<OrderFlowFrame>()
            val sub = backgroundScope.launch { source.orderFlow("MESZ6").toList(data) }
            advanceTimeBy(85_000)
            assertEquals(3, wire.starts.size)
            assertEquals(wire.starts[1]["timeRange"], wire.starts[2]["timeRange"])
            assertTrue(source.diagnosticLog().contains("automatic retry after=TIMEOUT"))
            assertFalse(source.diagnosticLog().contains("test-access-token"))
            assertEquals(if (recover) TapeReplayStatus.FINISHED else TapeReplayStatus.TIMEOUT,
                source.current("MESZ6")!!.replayStatus.value)
            wire.push(packet(live, "13"))
            advanceTimeBy(200)
            assertEquals(if (recover) 72L else 55L, data.last().analysis.totalVolume)
            assertEquals(!recover, data.last().gap)
            assertTrue(wire.mock.requests.none { it.path.startsWith("order/") })
            sub.cancelAndJoin()
        }
    }

    @Test fun reopeningAfterAnEmptyReplyReusesTheVerifiedRecentPageOnly() = runTest {
        val wire = TapeWire { request ->
            when (request) {
                1 -> {
                    push(packet(recent, "12") + """,{"id":12,"eoh":true}""")
                    """{"historicalId":12,"realtimeId":13}"""
                }
                2 -> {
                    push("""{"id":22,"eoh":true}""")
                    """{"historicalId":22}"""
                }
                3 -> {
                    val next = live.replace("\"t\":0", "\"t\":1000")
                    push(packet("$recent,$next", "32") + """,{"id":32,"eoh":true}""")
                    """{"historicalId":32,"realtimeId":33}"""
                }
                else -> {
                    push(packet("$opening,$recent", "42") + """,{"id":42,"eoh":true}""")
                    """{"historicalId":42}"""
                }
            }
        }
        var at = clock
        val source = broker(wire) { at }.marketData as SharedTradeFeed
        val frames = mutableListOf<TradeBatch>()
        val first = backgroundScope.launch { source.chartTrades("MESZ6").toList(frames) }
        advanceTimeBy(5_000)
        assertEquals(TapeReplayStatus.EMPTY, source.current("MESZ6")!!.replayStatus.value)
        assertEquals(2, wire.starts.size)
        first.cancelAndJoin()
        advanceTimeBy(2_500)
        at += 2_500
        backgroundScope.launch { source.chartTrades("MESZ6").toList(frames) }
        advanceTimeBy(6_000)
        assertEquals(4, wire.starts.size)
        assertEquals(wire.starts[1]["timeRange"], wire.starts[3]["timeRange"])
        assertTrue(wire.starts[0]["timeRange"] != wire.starts[2]["timeRange"])
        assertEquals(TapeReplayStatus.FINISHED, source.current("MESZ6")!!.replayStatus.value)
        assertEquals(listOf(17L, 22L, 33L), frames.last().added.map { it.trade.size })
        assertFalse(frames.last().gap)
    }

    @Test fun denialLeavesQuotesTradingAndAccountSessionIntact() = runTest {
        val wire = TapeWire(deny = true)
        val broker = broker(wire)
        runCurrent()
        val before = broker.market.value.tradingReady
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        advanceTimeBy(500)
        assertEquals(TapeStatus.UNAVAILABLE, frames.last().status)
        assertTrue(frames.last().bubbles.isEmpty())
        assertEquals(before, broker.market.value.tradingReady)
        assertTrue(broker.market.value.connected)
        assertEquals(1, wire.starts.size)
        assertTrue(wire.mock.requests.none { it.path.startsWith("order/") })
    }
}
