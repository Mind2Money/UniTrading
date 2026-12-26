package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicTradeAdapterTest {
    private suspend fun TestScope.connect(server: FakeRithmicServer): RithmicBroker {
        val credentials = RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY, "Rithmic Test", "u", "p")
        return RithmicBroker(credentials, server, backgroundScope, { FAKE_TIME }).also { it.connect() }
    }

    private fun FakeRithmicServer.print(side: Int?, offset: Int = 0, size: Int = 32, snapshot: Boolean = false) {
        plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE)
            string(Rf.SYMBOL, "MESZ6")
            double(Rf.TRADE_PRICE, 5500.25)
            int32(Rf.TRADE_SIZE, size)
            int32(Rf.SSBOE, (FAKE_TIME / 1000).toInt() + offset)
            side?.let { int32(Rf.TRANSACTION_TYPE, it) }
            bool(Rf.IS_SNAPSHOT, snapshot)
        }
    }

    private fun tick(second: Int, size: Int = 12, sell: Boolean = false): ProtoWriter.() -> Unit = {
        string(Rf.SYMBOL, "MESZ6")
        string(Rf.EXCHANGE, "CME")
        int32(Rf.BAR_TYPE, 1)
        string(RangeBarFields.SPECIFIER, "1")
        int32(RangeBarFields.BAR_SECONDS, second)
        int32(RangeBarFields.BAR_USECS, 0)
        double(Rf.CLOSE_PRICE, 5500.25)
        int32(RangeBarFields.VOLUME, size)
        int32(119204, 1)
        int32(if (sell) 119213 else 119214, size)
    }

    @Test fun readsOnlyTheCurrentSessionOnceAndJoinsTheTickerAtAnExclusiveCut() = runTest {
        val open = 1_762_297_200
        val now = (FAKE_TIME / 1000).toInt()
        val server = FakeRithmicServer().apply {
            tapeRows = listOf(tick(open - 1, 999), tick(open), tick(open), tick(now - 1, 35, true), tick(now, 40))
        }
        val broker = connect(server)
        runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TICK_BAR_REPLAY).isEmpty())
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        server.print(RithmicEnums.BUY, size = 40)
        advanceTimeBy(100)
        val frame = frames.last()
        assertEquals(99L, frame.analysis.totalVolume)
        assertEquals(29L, frame.analysis.delta)
        assertEquals(listOf(35L, 40L), frame.bubbles.map { it.size })
        assertFalse(frame.gap)
        val another = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6", OrderFlowSettings(Timeframe.M5)).toList(another) }
        broker.watchQuotes(setOf("MESZ6"))
        runCurrent()
        val request = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).single()
        assertEquals(1, request.int(Rf.BAR_TYPE))
        assertEquals("1", request.str(RangeBarFields.SPECIFIER))
        assertEquals(open, request.int(Rf.START_INDEX))
        assertEquals(now, request.int(Rf.FINISH_INDEX))
        assertEquals(99L, another.last().analysis.totalVolume)
    }

    @Test fun splitSecondIsRereadInFullAndASaturatedSecondStopsWithAGap() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun row(at: Int) = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .apply(tick(at)).toByteArray())
        val end = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .string(Rf.RP_CODE, "0").toByteArray())
        val a = tapePage(listOf(row(10), row(11), row(11), end), spec, 10_000, 20_000, limit = 3)
        assertEquals(11_000L, a.next)
        assertEquals(1, a.trades.size)
        val b = tapePage(listOf(row(11), row(11), end), spec, 11_000, 20_000, limit = 3)
        assertEquals(2, b.trades.size)
        assertNull(b.next)
        val c = tapePage(listOf(row(11), row(11), row(11), end), spec, 11_000, 20_000, limit = 3)
        assertTrue(c.incomplete)
        assertNull(c.next)
    }

    @Test fun earlyLiveAndLateHistoryDoNotDoubleCountTheBoundaryMillisecond() {
        val join = TapeJoin(CmeElectronicSession(1_000, 5_000))
        fun print(at: Long) = MarketTrade(at, 100, 5, Side.SELL)
        fun live(at: Long) = join.live(TradePacket(listOf(print(at)))).trades
        assertTrue(live(999).isEmpty())
        assertEquals(listOf(print(3_000)), live(3_000))
        val page = TapePage(listOf(print(2_999), print(2_999), print(3_000), print(3_001)), null, false)
        assertEquals(listOf(print(2_999), print(2_999)), join.history(page).trades)
        assertTrue(live(2_999).isEmpty())
        assertEquals(listOf(print(3_000)), live(3_000))
    }

    @Test fun historyDenialDoesNotDisableLiveTapeOrTrading() = runTest {
        val server = FakeRithmicServer().apply { denyTapeHistory = true }
        val broker = connect(server)
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        server.print(RithmicEnums.SELL, offset = -1)
        advanceTimeBy(100)
        assertTrue(frames.last().gap)
        assertEquals(32L, frames.last().analysis.totalSell)
        assertTrue(broker.market.value.tradingReady)
        assertTrue(broker.openSession("ACC1").preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
    }

    @Test fun twoViewsReuseTickerWithoutDepthAndKeepRealIdenticalPrints() = runTest {
        val server = FakeRithmicServer().apply { denyDepth = true }
        val broker = connect(server)
        val fast = mutableListOf<OrderFlowFrame>()
        val slow = mutableListOf<OrderFlowFrame>()
        val one = backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(fast) }
        val two = backgroundScope.launch { broker.marketData.orderFlow("MESZ6", OrderFlowSettings(Timeframe.M5)).toList(slow) }
        runCurrent()
        val request = server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).single()
        assertEquals((RithmicEnums.UPDATE_LAST_TRADE or RithmicEnums.UPDATE_BBO).toLong(), request.long(Rf.UPDATE_BITS))
        server.print(RithmicEnums.BUY, snapshot = true)
        server.print(RithmicEnums.SELL, size = 0)
        server.print(null, offset = 1)
        repeat(2) { server.print(RithmicEnums.BUY) }
        server.print(RithmicEnums.SELL, offset = 2)
        advanceTimeBy(100)
        for (frame in listOf(fast.last(), slow.last())) {
            assertEquals(128L, frame.analysis.totalVolume)
            assertEquals(32L, frame.analysis.delta)
            assertEquals(32L, frame.analysis.totalUnknown)
            assertEquals(4, frame.bubbles.size)
            assertEquals(listOf(Side.BUY, Side.BUY, null, Side.SELL), frame.bubbles.map { it.side })
            assertEquals(DirectionSource.NATIVE, frame.bubbles.first().parts.single().trade.directionSource)
            assertEquals(DirectionSource.UNKNOWN, frame.bubbles[2].parts.single().trade.directionSource)
        }
        assertTrue(broker.market.value.tradingReady)
        one.cancelAndJoin()
        runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        two.cancelAndJoin()
        runCurrent()
        assertEquals(RithmicEnums.REQUEST_UNSUBSCRIBE, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).last().int(Rf.REQUEST))
    }

    @Test fun releasingTapeLeavesTheExistingQuoteWatcherAndOrderPreviewUsable() = runTest {
        val server = FakeRithmicServer()
        val broker = connect(server)
        broker.watchQuotes(setOf("MESZ6"))
        runCurrent()
        val before = server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size
        val frames = mutableListOf<OrderFlowFrame>()
        val reader = backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        server.print(RithmicEnums.BUY)
        advanceTimeBy(100)
        assertEquals(32L, frames.last().analysis.totalVolume)
        reader.cancelAndJoin()
        runCurrent()
        assertEquals(before, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        assertNotNull(broker.market.value.quotes["MESZ6"])
        assertTrue(broker.openSession("ACC1").preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
    }
}
