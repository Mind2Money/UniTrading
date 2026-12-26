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
    private inner class TapeWire(val mock: MockTradovateWire = MockTradovateWire(), val deny: Boolean = false) :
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
                    push(packet(buy, "13.5") + "," + packet("$sell,$buy", "1.25e1") + """,{"id":12.5,"eoh":true}""")
                    mock.market.queue.send("""a[{"s":200,"i":$id,"d":{"historicalId":12.5,"realtimeId":13.5}}]""")
                }
            }
        }
    }

    private suspend fun TestScope.broker(wire: TapeWire): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4_102_444_800_000)
        return TradovateBroker(session, wire, backgroundScope, now = { clock }).also { it.connect() }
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
