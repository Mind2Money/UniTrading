package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SharedTradeFeedTest {
    private val front = Instrument("MESZ6", "MES", "Future", 2, 25, 1_250_000)
    private val next = front.copy(symbol = "MESH7")
    private val alias = front.copy(symbol = "@MES", isContinuous = true, tradeSymbol = front.symbol)
    private fun catalog(route: Instrument = alias) = BrokerCatalog(listOf(front, next, route), emptyList())

    @Test fun aliasAndDatedReadersShareOneSourceAndLateJoinersGetAReset() = runTest {
        var changes = 0
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, MutableStateFlow(catalog()), now = { 1000L }) { changes++ }
        feed.connected()
        val first = mutableListOf<TradeBatch>()
        val one = backgroundScope.launch { feed.trades("@MES").toList(first) }
        runCurrent()
        val stream = feed.requested().values.single()
        val print = MarketTrade(1000, 100, 3, Side.BUY)
        repeat(2) { stream.offer { TradePacket(listOf(print)) } }
        advanceTimeBy(76)
        assertEquals(2, first.last().added.size)
        assertFalse(first.last().reset)
        val second = mutableListOf<TradeBatch>()
        val two = backgroundScope.launch { feed.trades(front.symbol).toList(second) }
        runCurrent()
        assertTrue(second.single().reset)
        assertEquals(first.last().added, second.single().added)
        assertEquals(1, changes)
        one.cancelAndJoin()
        assertSame(stream, feed.current(front.symbol))
        two.cancelAndJoin()
        assertTrue(feed.requested().isEmpty())
        assertEquals(2, changes)
    }

    @Test fun unknownMonthSwitchAndReconnectDiscardStaleCallbacks() = runTest {
        val catalog = MutableStateFlow(catalog(alias.copy(tradeSymbol = null, quoteSymbol = front.symbol)))
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { 1000L }) {}
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { feed.orderFlow("@MES").toList(frames) }
        runCurrent()
        assertEquals(TapeStatus.DISCONNECTED, frames.last().status)
        feed.connected()
        runCurrent()
        assertEquals(TapeStatus.WAITING_FOR_CONTRACT, frames.last().status)
        assertTrue(feed.requested().isEmpty())
        catalog.value = catalog()
        runCurrent()
        val old = feed.requested().values.single()
        old.offer { TradePacket(listOf(MarketTrade(1000, 100, 50))) }
        advanceTimeBy(76)
        assertEquals(50L, frames.last().analysis.totalVolume)
        catalog.value = catalog(alias.copy(tradeSymbol = next.symbol))
        runCurrent()
        val current = feed.requested().values.single()
        assertEquals(next, current.contract.instrument)
        assertTrue(frames.last().bubbles.isEmpty())
        old.offer { TradePacket(listOf(MarketTrade(2000, 100, 99))) }
        current.offer { TradePacket(listOf(MarketTrade(2000, 100, 4))) }
        advanceTimeBy(76)
        assertEquals(4L, frames.last().analysis.totalVolume)
        feed.disconnected()
        runCurrent()
        assertTrue(feed.requested().isEmpty())
        assertNull(frames.last().contract)
        feed.connected()
        runCurrent()
        assertNotSame(current.contract.session, frames.last().contract?.session)
        assertEquals(0L, frames.last().analysis.totalVolume)
    }

    @Test fun slowConsumerCatchesUpWithAnAtomicSnapshot() = runTest {
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, MutableStateFlow(catalog()), now = { 1000L }) {}
        feed.connected()
        val frames = mutableListOf<OrderFlowFrame>()
        val hold = CompletableDeferred<Unit>()
        backgroundScope.launch {
            feed.orderFlow(front.symbol).collect {
                frames.add(it)
                if (it.analysis.totalVolume == 1L) hold.await()
            }
        }
        runCurrent()
        val source = feed.requested().values.single()
        repeat(10) { i ->
            source.offer { TradePacket(listOf(MarketTrade(1000L + i, 100, 1, Side.BUY))) }
            advanceTimeBy(76)
        }
        hold.complete(Unit)
        runCurrent()
        assertEquals(10L, frames.last().analysis.totalBuy)
        assertTrue(frames.size < 10)
    }

    @Test fun historyAtTheDecodeBoundaryAndTheNextSuspendedPageBothReachTheChart() = runTest {
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, MutableStateFlow(catalog()), now = { 121_000L }) {}
        feed.connected()
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { feed.orderFlow(front.symbol, OrderFlowSettings(bubbles = null)).toList(frames) }
        runCurrent()
        val stream = feed.requested().values.single()
        val live = TradePacket(listOf(MarketTrade(121_000L, 100, 1, Side.BUY)))
        stream.offer { live }
        runCurrent() // The worker holds packet 1 and is waiting for its first publication.
        repeat(4095) { stream.offer { live } }
        // Packet 4097 fills the final queue slot. It must not be consumed by a lookahead
        // after the worker has already decoded its 4096th packet.
        stream.sendHistory { TradePacket(listOf(MarketTrade(1_000L, 100, 7, Side.SELL))) }
        val nextPage = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            stream.sendHistory { TradePacket(listOf(MarketTrade(61_000L, 100, 9, Side.SELL))) }
        }
        assertTrue(nextPage.isActive)
        advanceTimeBy(301)
        assertTrue(nextPage.isCompleted && !nextPage.isCancelled)
        val frame = frames.last()
        assertFalse(frame.gap)
        assertEquals(listOf(7L, 9L, 4096L), frame.analysis.bars.map { it.totalVolume })
    }

    @Test fun closingTheLastReaderCancelsASuspendedHistoryPage() = runTest {
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, MutableStateFlow(catalog()), now = { 1000L }) {}
        feed.connected()
        val reader = backgroundScope.launch { feed.trades(front.symbol).collect() }
        runCurrent()
        val stream = feed.requested().values.single()
        stream.offer { TradePacket() }
        runCurrent()
        repeat(4096) { stream.offer { TradePacket() } }
        var decoded = false
        val pending = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            stream.sendHistory { decoded = true; TradePacket() }
        }
        assertTrue(pending.isActive)
        reader.cancelAndJoin()
        runCurrent()
        assertTrue(pending.isCancelled)
        assertFalse(decoded)
        assertTrue(feed.requested().isEmpty())
    }

    @Test fun concurrentSourcesAndContractsNeverShareState() = runTest {
        val catalog = MutableStateFlow(catalog())
        val a = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { 1000L }) {}
        val b = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { 1000L }) {}
        val frames = mutableListOf<OrderFlowFrame>()
        for (feed in listOf(a, b)) {
            feed.connected()
            for (symbol in listOf(front.symbol, next.symbol))
                backgroundScope.launch { feed.orderFlow(symbol).collect { if (it.status == TapeStatus.LIVE) frames.add(it) } }
        }
        runCurrent()
        a.current(next.symbol)!!.offer { TradePacket(listOf(MarketTrade(1, 100, 1))) }
        advanceTimeBy(76)
        assertEquals(next, frames.single().contract?.instrument)
        assertEquals(MarketProvider.TRADOVATE, frames.single().contract?.session?.provider)
    }
}
