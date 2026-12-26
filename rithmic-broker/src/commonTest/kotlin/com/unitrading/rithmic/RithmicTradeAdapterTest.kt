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
