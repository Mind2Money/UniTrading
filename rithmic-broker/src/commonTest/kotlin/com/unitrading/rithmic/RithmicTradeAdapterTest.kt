package com.unitrading.rithmic

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import kotlinx.datetime.LocalDate
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicTradeAdapterTest {
    private suspend fun TestScope.connect(server: FakeRithmicServer, now: Long = FAKE_TIME): RithmicBroker {
        val credentials = RithmicCredentials(RithmicEnvironment.TEST, FAKE_GATEWAY, "Rithmic Test", "u", "p")
        return RithmicBroker(credentials, server, backgroundScope, { now }).also { it.connect() }
    }

    private fun FakeRithmicServer.print(side: Int?, offset: Int = 0, size: Int = 32, snapshot: Boolean = false, symbol: String = "MESZ6") {
        plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE)
            string(Rf.SYMBOL, symbol)
            double(Rf.TRADE_PRICE, 5500.25)
            int32(Rf.TRADE_SIZE, size)
            int32(Rf.SSBOE, (FAKE_TIME / 1000).toInt() + offset)
            side?.let { int32(Rf.TRANSACTION_TYPE, it) }
            bool(Rf.IS_SNAPSHOT, snapshot)
        }
    }

    private fun tick(second: Int, size: Int = 12, sell: Boolean = false, micros: Int = 0, symbol: String = "MESZ6"): ProtoWriter.() -> Unit = {
        string(Rf.SYMBOL, symbol)
        string(Rf.EXCHANGE, "CME")
        int32(Rf.BAR_TYPE, 1)
        string(RangeBarFields.SPECIFIER, "1")
        int32(RangeBarFields.BAR_SECONDS, second)
        int32(RangeBarFields.BAR_USECS, micros)
        double(Rf.CLOSE_PRICE, 5500.25)
        int32(RangeBarFields.VOLUME, size)
        int32(119204, 1)
        int32(if (sell) 119214 else 119213, size)
    }

    @Test fun addingEsAfterLoginRecoversAnEmptyOlderPrefixWhileShowingTheLiveTail() = runTest {
        val server = FakeRithmicServer()
        val broker = connect(server)
        runCurrent()
        val source = broker.marketData as SharedTradeFeed
        val engine = OrderFlowEngine()
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { source.chartTrades("@ES").collect { frames.add(engine.apply(it)) } }
        runCurrent()
        assertEquals(TapeStatus.WAITING_FOR_CONTRACT, frames.last().status)
        val open = 1_762_297_200
        val now = (FAKE_TIME / 1000).toInt()
        server.knownSymbols["ESZ6"] = "CME"
        server.tapeRows = listOf(tick(now - 3, 7, symbol = "ESZ6"))
        broker.searchInstruments("@ES")
        broker.watchQuotes(setOf("@ES"))
        runCurrent()
        server.print(RithmicEnums.BUY, size = 5, symbol = "ESZ6")
        advanceTimeBy(1_000)
        val replay = assertNotNull(source.replayFor(frames.last().contract!!))
        assertEquals("ESZ6", frames.last().contract!!.instrument.symbol)
        assertEquals(12L, frames.last().analysis.totalVolume)
        assertEquals(TapeReplayStatus.RETRYING, replay.replayStatus.value)
        server.tapeRows = listOf(tick(open - 1, 999, symbol = "ESZ6"), tick(open, 3, symbol = "ESZ6"),
            tick(now - 181, 11, symbol = "ESZ6"), tick(now - 3, 7, symbol = "ESZ6"))
        advanceTimeBy(3_500)
        assertEquals(26L, frames.last().analysis.totalVolume)
        assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).count { it.int(Rf.FINISH_INDEX) == now })
        val subscriptions = server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size
        server.tapeRows = server.tapeRows + tick(now - 1, 5, symbol = "ESZ6")
        source.current("ESZ6")!!.reloadFromOpen()
        advanceTimeBy(1_300)
        assertEquals(26L, frames.last().analysis.totalVolume)
        assertEquals(2, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).count { it.int(Rf.FINISH_INDEX) == now })
        assertEquals(subscriptions, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        assertTrue(broker.market.value.tradingReady)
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
        advanceTimeBy(1_100)
        val frame = frames.last()
        assertEquals(99L, frame.analysis.totalVolume)
        assertEquals(29L, frame.analysis.delta)
        assertEquals(listOf(35L, 40L), frame.bubbles.map { it.size })
        assertFalse(frame.gap)
        val another = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6", OrderFlowSettings(Timeframe.M5)).toList(another) }
        broker.watchQuotes(setOf("MESZ6"))
        runCurrent()
        val requests = server.requests(Rt.REQUEST_TICK_BAR_REPLAY)
        assertEquals(listOf(now - 180, now - 1080, open), requests.map { it.int(Rf.START_INDEX) })
        assertEquals(listOf(now, now - 180, now - 1080), requests.map { it.int(Rf.FINISH_INDEX) })
        val request = requests.first()
        assertEquals(1, request.int(Rf.DIRECTION))
        assertFalse(request.has(Rf.USER_MAX_COUNT))
        assertEquals(1, request.int(153642))
        assertEquals(RithmicEnums.TIME_ORDER_FORWARDS, request.int(Rf.TIME_ORDER))
        assertEquals(1, request.int(Rf.BAR_TYPE))
        assertEquals("1", request.str(RangeBarFields.SPECIFIER))
        assertEquals(open, requests.last().int(Rf.START_INDEX))
        assertEquals(now, request.int(Rf.FINISH_INDEX))
        assertEquals(99L, another.last().analysis.totalVolume)
    }

    @Test fun fittedHistoryKeepsSubMillisecondOrderAndDoesNotGuessMixedDirection() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun row(micros: Int, sell: Boolean, mixed: Boolean = false) =
            decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
                .apply(tick(10, 40, sell, micros)).apply { if (mixed) int32(119214, 1) }.toByteArray())
        val end = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .string(Rf.RP_CODE, "0").toByteArray())
        val page = tapePage(listOf(row(241, false), row(292, true), row(301, false, true), end),
            spec, 10_000, 11_000)
        assertEquals(listOf(10_000_241L, 10_000_292L, 10_000_301L), page.trades.map { it.timeUs })
        assertEquals(listOf(Side.BUY, Side.SELL, null), page.trades.map { it.aggressor })
    }

    @Test fun suspectCapsSplitWithoutAppendingThePartialPageAndSingleSecondsMarkAGap() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun row(at: Int) = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .apply(tick(at)).toByteArray())
        val end = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .string(Rf.RP_CODE, "0").toByteArray())
        val a = tapePage(listOf(row(10), row(11), row(11), end), spec, 10_000, 20_000, limit = 3)
        assertEquals(15_000L, a.splitAt)
        assertTrue(a.trades.isEmpty())
        val b = tapePage(listOf(row(10), end), spec, 10_000, 11_000, limit = 3)
        assertEquals(listOf(10_000L), b.trades.map { it.timeMs })
        assertNull(b.splitAt)
        val c = tapePage(listOf(row(11), row(11), row(11), end), spec, 11_000, 12_000, limit = 3)
        assertTrue(c.incomplete)
        assertNull(c.splitAt)
    }

    @Test fun closeStampAcceptsDistinctOpenAndCloseAndPackedVarints() {
        val spec = RithmicSpec(Instrument("MESZ6", "MES", "CME", 2, 25, 1_250_000), "CME", PriceScale(2), "MES", null)
        fun row(packed: Boolean) = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .apply(tick(10)).apply {
                if (packed) {
                    string(RangeBarFields.BAR_SECONDS, "\u000a\u000b")
                    string(RangeBarFields.BAR_USECS, "\u0000\u007b")
                } else {
                    int32(RangeBarFields.BAR_SECONDS, 11)
                    int32(RangeBarFields.BAR_USECS, 123)
                }
            }.toByteArray())
        val end = decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TICK_BAR_REPLAY)
            .string(Rf.RP_CODE, "0").toByteArray())
        val page = tapePage(listOf(row(true), row(false), end), spec, 11_000, 12_000)
        assertFalse(page.incomplete)
        assertEquals(listOf(11_000_123L, 11_000_123L), page.trades.map { it.timeUs })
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
        advanceTimeBy(1_000)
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
        advanceTimeBy(1_000)
        assertEquals(32L, frames.last().analysis.totalVolume)
        reader.cancelAndJoin()
        runCurrent()
        assertEquals(before, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        assertNotNull(broker.market.value.quotes["MESZ6"])
        assertTrue(broker.openSession("ACC1").preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
    }

    @Test fun emptyHistoryRecoversWithoutClosingThePanelOrDoublingLivePrints() = runTest {
        val server = FakeRithmicServer()
        val broker = connect(server)
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        val replay = assertNotNull((broker.marketData as TapeReplaySource).replayFor(frames.last().contract!!))
        val now = (FAKE_TIME / 1000).toInt()
        server.print(RithmicEnums.BUY, size = 40)
        advanceTimeBy(1_000)
        assertEquals(1, frames.last().analysis.bars.size)
        assertEquals(TapeReplayStatus.RETRYING, replay.replayStatus.value)
        server.tapeRows = listOf(tick(now - 240, 11), tick(now - 120, 21), tick(now, 40))
        advanceTimeBy(2_500)
        assertEquals(3, frames.last().analysis.bars.size)
        assertEquals(72L, frames.last().analysis.totalVolume)
        assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
        assertFalse(frames.last().gap)
        val requests = server.requests(Rt.REQUEST_TICK_BAR_REPLAY)
        assertEquals(6, requests.size)
        assertEquals(2, requests.count { it.int(Rf.FINISH_INDEX) == now })
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
    }

    @Test fun newestChartsRenderBeforeTheFullSessionAndNeverDoubleCountBoundaries() = runTest {
        val now = (FAKE_TIME / 1000).toInt()
        val split = now - 180
        val open = 1_762_297_200
        val server = FakeRithmicServer().apply {
            tapeRows = listOf(tick(open - 1, 999), tick(open, 2), tick(split - 1, 3),
                tick(split, 7), tick(split, 7), tick(now - 2, 11), tick(now, 5))
        }
        val broker = connect(server)
        val source = broker.marketData as SharedTradeFeed
        val engine = OrderFlowEngine()
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { source.chartTrades("MESZ6").collect { frames.add(engine.apply(it)) } }
        runCurrent()
        server.print(RithmicEnums.BUY, size = 5)
        advanceTimeBy(150)
        val replay = assertNotNull(source.replayFor(frames.last().contract!!))
        assertEquals(TapeReplayStatus.LOADING, replay.replayStatus.value)
        assertEquals(30L, frames.last().analysis.totalVolume)
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        advanceTimeBy(1_200)
        assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
        assertEquals(35L, frames.last().analysis.totalVolume)
        assertFalse(frames.last().gap)
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
    }

    @Test fun emptyNewestSegmentDoesNotHidePrintsBeforeAnIntradayRecess() = runTest {
        val old = CmeTradingCalendars.snapshots.value
        val calendar = CmeTradingCalendars.parse("e".repeat(64), rithmicHolidayCalendar())
        val day = assertNotNull(calendar.schedule("MES")).days.single { it.date == LocalDate(2026, 11, 27) }
        val (first, second) = day.intervals
        val open = (first.openMs / 1_000).toInt()
        val recess = (first.closeMs / 1_000).toInt()
        try {
            CmeTradingCalendars.install(calendar)
            val server = FakeRithmicServer().apply {
                tapeRows = listOf(tick(open + 5, 40), tick(recess, 999))
            }
            val broker = connect(server, now = second.openMs + 100_000)
            val frames = mutableListOf<OrderFlowFrame>()
            val job = backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
            advanceTimeBy(15_000)
            val replay = assertNotNull((broker.marketData as TapeReplaySource).replayFor(frames.last().contract!!))
            assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
            assertEquals(40L, frames.last().analysis.totalVolume)
            assertEquals(open, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).last().int(Rf.START_INDEX))
            job.cancelAndJoin()
        } finally {
            CmeTradingCalendars.install(old)
        }
    }

    @Test fun historyRejectionPausesForOneExplicitRetryOnTheSameTicker() = runTest {
        val server = FakeRithmicServer().apply { denyTapeHistory = true }
        val broker = connect(server)
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        server.print(RithmicEnums.BUY, size = 5)
        advanceTimeBy(8_000)
        val replay = assertNotNull((broker.marketData as TapeReplaySource).replayFor(frames.last().contract!!))
        assertEquals(TapeReplayStatus.REJECTED, replay.replayStatus.value)
        assertTrue(frames.last().gap)
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        server.denyTapeHistory = false
        server.tapeRows = listOf(tick(1_762_297_200, 6))
        repeat(4) { replay.retryReplay() }
        advanceTimeBy(2_000)
        assertEquals(TapeReplayStatus.FINISHED, replay.replayStatus.value)
        assertFalse(frames.last().gap)
        assertEquals(2, frames.last().analysis.bars.size)
        assertEquals(11L, frames.last().analysis.totalVolume)
        assertEquals(4, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        assertEquals(1, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).size)
        assertTrue(broker.market.value.tradingReady)
    }

    @Test fun persistentEmptyReplyStopsAndClosingTheLastReaderInvalidatesRetry() = runTest {
        val server = FakeRithmicServer()
        val broker = connect(server)
        val frames = mutableListOf<OrderFlowFrame>()
        val reader = backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        runCurrent()
        advanceTimeBy(10_000)
        val replay = assertNotNull((broker.marketData as TapeReplaySource).replayFor(frames.last().contract!!))
        assertEquals(TapeReplayStatus.EMPTY, replay.replayStatus.value)
        assertEquals(6, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        reader.cancelAndJoin()
        replay.retryReplay()
        advanceTimeBy(1_000)
        assertEquals(6, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
    }

    @Test fun keyOnADataRowIsNotAStandaloneResumeRequest() = runTest {
        val server = FakeRithmicServer()
        val second = (FAKE_TIME / 1000).toInt() - 60
        val row = tick(second, 6)
        server.tapeRows = listOf({
            row()
            string(Rf.REQUEST_KEY, "continuation")
            server.tapeRows = listOf(row)
        })
        val broker = connect(server)
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { broker.marketData.orderFlow("MESZ6").toList(frames) }
        advanceTimeBy(1_500)
        val requests = server.requests(Rt.REQUEST_TICK_BAR_REPLAY)
        assertEquals(3, requests.size)
        assertTrue(server.requests(210).isEmpty())
        assertEquals(6L, frames.last().analysis.totalVolume)
        assertFalse(frames.last().gap)
    }
}
