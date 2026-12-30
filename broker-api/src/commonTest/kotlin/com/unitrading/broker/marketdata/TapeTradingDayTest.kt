package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TapeTradingDayTest {
    private val mes = Instrument("MESZ6", "MES", "Future", 2, 25, 1_250_000)
    private fun ms(text: String) = Instant.parse(text).toEpochMilliseconds()
    private val open = ms("2026-12-27T23:00:00Z")
    private val close = ms("2026-12-28T22:00:00Z")
    private fun print(at: Long, id: Long, size: Long = 1) = MarketTrade(at, 100, size, Side.BUY, id)

    @Test fun usesChicagoSessionAcrossMidnightDaylightSavingAndWeekend() {
        val expected = CmeElectronicSession(open, close)
        assertNull(tapeTradingDay(mes, open - 1))
        assertEquals(expected, tapeTradingDay(mes, open))
        assertEquals(expected, tapeTradingDay(mes, ms("2026-12-28T14:00:00Z")))
        assertEquals(expected, tapeTradingDay(mes, close))
        assertEquals(open + 86_400_000L, tapeTradingDay(mes, close + 3_600_000L)?.openMs)
        assertNull(tapeTradingDay(mes, ms("2026-12-26T12:00:00Z")))
        assertEquals(ms("2026-03-08T22:00:00Z"), tapeTradingDay(mes, ms("2026-03-09T12:00:00Z"))?.openMs)
        assertEquals(ms("2026-11-01T23:00:00Z"), tapeTradingDay(mes, ms("2026-11-02T12:00:00Z"))?.openMs)
    }

    @Test fun datedCalendarHasPriorityAndAClosedHolidayCannotReachBackToFriday() {
        val early = CmeElectronicSession(open + 60_000, close - 3_600_000)
        val friday = CmeElectronicSession(open - 259_200_000, close - 259_200_000)
        val next = CmeElectronicSession(open + 86_400_000, close + 86_400_000)
        assertEquals(early, tapeTradingDay(mes, open + 120_000, listOf(friday, early, next)))
        assertNull(tapeTradingDay(mes, open + 120_000, listOf(friday, next)))
        assertNull(tapeTradingDay(mes, open + 30_000, listOf(friday, early, next)))
        assertNull(tapeTradingDay(mes, open + 30_000, listOf(early)))
        assertEquals(early, tapeTradingDay(mes, early.closeMs + 1, listOf(early)))
    }

    @Test fun currentDayIncludesTheOpeningPrintBeyondTwentyThousandAndIgnoresOldIds() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { open + 60_000 }) {}
        feed.connected()
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { feed.orderFlow(mes.symbol).toList(frames) }
        runCurrent()
        val source = feed.current(mes.symbol)!!
        source.offer { TradePacket(listOf(print(open - 1, 1, 500), print(close, 2, 600))) }
        source.offer { TradePacket(List(20_005) { print(open + it + 1, it + 2L) }) }
        advanceTimeBy(100)
        assertTrue(frames.last().analysis.totalVolume in 1L..20_000L)
        advanceTimeBy(100)
        assertEquals(20_005L, frames.last().analysis.totalVolume)
        source.offer { TradePacket(listOf(print(open, 1, 40), print(open + 1, 2))) }
        advanceTimeBy(100)
        val result = frames.last()
        assertEquals(20_045L, result.analysis.totalVolume)
        assertEquals(20_045L, result.analysis.bars.last().cumulativeDelta)
        assertEquals(open, result.bubbles.single().firstMs)
        assertFalse(result.truncated)
        val late = mutableListOf<TradeBatch>()
        backgroundScope.launch { feed.trades(mes.symbol).toList(late) }
        runCurrent()
        assertEquals(20_006, late.single().added.size)
        assertEquals(open, late.single().added.first().trade.timeMs)
        assertEquals(open + 20_005, late.single().added.last().trade.timeMs)
    }

    @Test fun switchesWithoutATickClearsAllViewsAndRejectsLatePackets() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        var base = open - 1_000L
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { base + currentTime }) {}
        feed.connected()
        val frames = mutableListOf<OrderFlowFrame>()
        backgroundScope.launch { feed.orderFlow(mes.symbol).toList(frames) }
        runCurrent()
        assertEquals(TapeStatus.CLOSED, frames.last().status)
        assertTrue(feed.requested().isEmpty())
        advanceTimeBy(1_001)
        val first = feed.current(mes.symbol)!!
        first.offer { TradePacket(listOf(print(open, 3, 60))) }
        advanceTimeBy(100)
        assertEquals(60L, frames.last().analysis.delta)
        base += 86_400_000
        advanceTimeBy(1_001)
        val second = feed.current(mes.symbol)!!
        assertNotSame(first, second)
        assertTrue(frames.last().bubbles.isEmpty())
        assertEquals(0L, frames.last().analysis.totalVolume)
        first.offer { TradePacket(listOf(print(open, 3, 60))) }
        second.offer { TradePacket(listOf(print(open, 3, 60), print(open + 86_400_000, 3, 10))) }
        advanceTimeBy(100)
        assertEquals(10L, frames.last().analysis.delta)
    }

    @Test fun chartGetsLiveAndNewestHistoryBeforeCompletionThenReplacesThemWithoutDuplicates() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { open + 45_000 }) {}
        feed.connected()
        val chart = mutableListOf<TradeBatch>()
        val atomic = mutableListOf<TradeBatch>()
        backgroundScope.launch { feed.chartTrades(mes.symbol).toList(chart) }
        backgroundScope.launch { feed.trades(mes.symbol).toList(atomic) }
        runCurrent()
        val stream = feed.current(mes.symbol)!!
        stream.expectHistory()
        stream.offer { TradePacket(listOf(print(open + 44_000, 3))) }
        advanceTimeBy(100)
        assertEquals(3L, chart.last().added.single().trade.tradeId)
        assertTrue(atomic.last().added.isEmpty())
        stream.sendHistory { TradePacket(listOf(print(open + 20_000, 2))) }
        advanceTimeBy(100)
        assertEquals(2L, chart.last().added.single().trade.tradeId)
        assertTrue(atomic.last().added.isEmpty())
        assertEquals(TapeReplayStatus.LOADING, stream.replayStatus.value)
        stream.sendHistory { TradePacket(listOf(print(open, 1))) }
        stream.finishHistory()
        advanceTimeBy(150)
        assertTrue(chart.last().reset)
        assertEquals(listOf(1L, 2L, 3L), chart.last().added.map { it.trade.tradeId })
        assertEquals(atomic.last(), chart.last())
    }

    @Test fun collectsNewestFirstPagesAndLiveThenPublishesOneOrderedResetToAllReaders() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { open + 45_000 }) {}
        feed.connected()
        val a = mutableListOf<TradeBatch>()
        val b = mutableListOf<TradeBatch>()
        backgroundScope.launch { feed.trades(mes.symbol).toList(a) }
        runCurrent()
        val source = feed.current(mes.symbol)!!
        source.expectHistory()
        source.offer { TradePacket(listOf(print(open + 43_000, 43_000))) }
        source.sendHistory { TradePacket(List(20_001) { print(open + 20_000 + it, 20_000L + it) }) }
        advanceTimeBy(200)
        backgroundScope.launch { feed.trades(mes.symbol).toList(b) }
        runCurrent()
        assertTrue((a + b).all { it.added.isEmpty() })
        source.sendHistory { TradePacket(listOf(print(open, 1), print(open + 20_000, 20_000))) }
        source.historyState(TapeReplayStatus.FINISHED)
        advanceTimeBy(100)
        assertEquals(TapeReplayStatus.FINISHED, source.replayStatus.value)
        for (frames in listOf(a, b)) {
            val reset = frames.single { it.added.isNotEmpty() }
            assertTrue(reset.reset)
            assertEquals(20_003, reset.added.size)
            assertEquals(open, reset.added.first().trade.timeMs)
            assertEquals(open + 43_000, reset.added.last().trade.timeMs)
        }
        source.offer { TradePacket(listOf(print(open + 44_000, 44_000))) }
        advanceTimeBy(100)
        assertFalse(a.last().reset)
        assertEquals(44_000, a.last().added.single().trade.tradeId)
    }

    @Test fun resumeUsesOnlyCompleteSameDayWindowAndPreservesRealIdenticalTrades() = runTest {
        var at = open + 50_000
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { at }) {}
        feed.connected()
        val first = backgroundScope.launch { feed.trades(mes.symbol).collect {} }
        runCurrent()
        val source = feed.current(mes.symbol)!!
        assertEquals(open, source.historyFromMs)
        val identical = MarketTrade(open + 30_000, 100, 4, Side.SELL)
        source.expectHistory()
        source.sendHistory { TradePacket(listOf(identical, identical)) }
        source.finishHistory()
        advanceTimeBy(100)
        first.cancelAndJoin()
        assertTrue(feed.requested().isEmpty())
        feed.disconnected()
        feed.connected()
        val frames = mutableListOf<TradeBatch>()
        val second = backgroundScope.launch { feed.trades(mes.symbol).toList(frames) }
        runCurrent()
        val resumed = feed.current(mes.symbol)!!
        assertNotSame(source.contract.session, resumed.contract.session)
        assertEquals(open + 30_001, resumed.historyFromMs)
        resumed.expectHistory()
        resumed.sendHistory { TradePacket(listOf(identical, print(open + 40_000, 30))) }
        advanceTimeBy(100)
        assertTrue(frames.last().added.isEmpty())
        resumed.finishHistory()
        runCurrent()
        val snapshot = frames.last()
        assertSame(resumed.contract.session, snapshot.contract!!.session)
        assertEquals(listOf(4L, 4L, 1L), snapshot.added.map { it.trade.size })
        second.cancelAndJoin()
        at += 86_400_000
        advanceTimeBy(1_010)
        backgroundScope.launch { feed.trades(mes.symbol).toList(frames) }
        runCurrent()
        assertEquals(open + 86_400_000, feed.current(mes.symbol)!!.historyFromMs)
        assertTrue(frames.last().added.isEmpty())
    }

    @Test fun failedChartSurvivesDisconnectButItsPreviewCannotBecomeATrustedPrefix() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        var at = open + 360 * 60_000L
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { at }) {}
        feed.connected()
        val chart = mutableListOf<TradeBatch>()
        val atomic = mutableListOf<TradeBatch>()
        val original = List(1_071) { print(open + it * 20_000L, it.toLong()) }
        val tail = List(9) { print(open + (1071L + it) * 20_000L, 1071L + it) }
        backgroundScope.launch { feed.chartTrades(mes.symbol).toList(chart) }
        runCurrent()
        val first = feed.current(mes.symbol)!!
        first.expectHistory()
        first.offerHistory { TradePacket(original) }
        first.finishHistory(TapeReplayStatus.TIMEOUT)
        advanceTimeBy(160)
        feed.disconnected()
        runCurrent()
        assertEquals(TapeStatus.DISCONNECTED, chart.last().status)
        assertEquals(1071, chart.last().added.size)
        assertTrue(chart.last().gap)
        feed.connected()
        backgroundScope.launch { feed.trades(mes.symbol).toList(atomic) }
        runCurrent()
        val second = feed.current(mes.symbol)!!
        assertEquals(open, second.historyFromMs)
        second.expectHistory()
        second.offer { TradePacket(tail) }
        second.finishHistory(TapeReplayStatus.TIMEOUT)
        advanceTimeBy(180)
        assertEquals(1080, chart.last().added.size)
        assertTrue(chart.last().gap)
        assertEquals(tail, atomic.last().added.map { it.trade })
        assertTrue(feed.diagnosticLog().contains("TIMEOUT"))
        second.expectHistory()
        second.offerHistory { TradePacket(original) }
        second.finishHistory()
        advanceTimeBy(180)
        assertEquals(original + tail, chart.last().added.map { it.trade })
        assertEquals(atomic.last(), chart.last())
        assertFalse(chart.last().gap)
        feed.disconnected()
        runCurrent()
        at += 86_400_000
        advanceTimeBy(1200)
        assertTrue(chart.last().added.isEmpty())
    }

    @Test fun onlyDecodedRangesSkipReplayAndIdenticalAnonymousPrintsStayDistinct() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.RITHMIC, backgroundScope, catalog, now = { open + 200_000 }) {}
        val chart = mutableListOf<TradeBatch>()
        feed.connected()
        backgroundScope.launch { feed.chartTrades(mes.symbol).toList(chart) }
        runCurrent()
        val a = print(open + 51_000, 3).copy(tradeId = null)
        val b = print(open + 121_000, 4).copy(tradeId = null)
        val first = feed.current(mes.symbol)!!
        first.expectHistory()
        first.sendHistoryPage(open + 50_000, open + 70_000) { TradePacket(listOf(a, a)) }
        first.offerHistoryPage(open + 70_000, open + 80_000) { TradePacket(listOf(a.copy(timeMs = open + 78_000))) }
        first.offer { TradePacket(listOf(b, b)) }
        first.finishHistory(TapeReplayStatus.TIMEOUT)
        advanceTimeBy(210)
        feed.connected()
        runCurrent()
        val second = feed.current(mes.symbol)!!
        assertEquals(listOf(open until open + 50_000, open + 80_000 until open + 200_000),
            second.missingHistory(open, open + 200_000))
        assertEquals(5, chart.last().added.size)
        second.expectHistory()
        second.sendHistory { TradePacket(listOf(a, a, b, b)) }
        advanceTimeBy(160)
        assertEquals(5, chart.last().added.size)
        assertTrue(chart.last().gap)
        second.finishHistory()
        advanceTimeBy(160)
        assertEquals(5, chart.last().added.size)
        assertFalse(chart.last().gap)
        assertEquals(2, chart.last().added.count { it.trade == a })
        assertEquals(2, chart.last().added.count { it.trade == b })
    }

    @Test fun anExplicitReloadCannotResurrectAnIncompleteChart() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { open + 50_000 }) {}
        val chart = mutableListOf<TradeBatch>()
        feed.connected()
        backgroundScope.launch { feed.chartTrades(mes.symbol).toList(chart) }
        runCurrent()
        val stream = feed.current(mes.symbol)!!
        stream.expectHistory()
        stream.offerHistoryPage(open, open + 20_000) { TradePacket(listOf(print(open + 1, 7)), incomplete = true) }
        stream.finishHistory(TapeReplayStatus.INVALID)
        advanceTimeBy(160)
        feed.connected()
        runCurrent()
        assertTrue(feed.current(mes.symbol)!!.recoveredRanges.isEmpty())
        assertTrue(chart.last().gap)
        feed.current(mes.symbol)!!.reloadFromOpen()
        runCurrent()
        assertTrue(chart.last().added.isEmpty())
        assertEquals(open, feed.current(mes.symbol)!!.historyFromMs)
    }

    @Test fun delayedAndFailedReplaysNeverCacheAnIncompletePrefix() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { open + 20_000 }) {}
        feed.connected()
        for (status in listOf(null, TapeReplayStatus.TIMEOUT, TapeReplayStatus.FINISHED)) {
            val reader = backgroundScope.launch { feed.trades(mes.symbol).collect {} }
            runCurrent()
            val stream = feed.current(mes.symbol)!!
            assertEquals(open, stream.historyFromMs)
            stream.expectHistory()
            stream.offerHistory { TradePacket(listOf(print(open + 10_000, 1)), incomplete = status == TapeReplayStatus.FINISHED) }
            if (status != null) stream.finishHistory(status)
            advanceTimeBy(100)
            reader.cancelAndJoin()
        }
        backgroundScope.launch { feed.trades(mes.symbol).collect {} }
        runCurrent()
        assertEquals(open, feed.current(mes.symbol)!!.historyFromMs)
    }

    @Test fun asynchronousEndOfHistoryCannotOvertakeAFullSocketQueue() = runTest {
        val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
        val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { open + 50_000 }) {}
        feed.connected()
        val updates = mutableListOf<TradeBatch>()
        backgroundScope.launch { feed.trades(mes.symbol).toList(updates) }
        runCurrent()
        val stream = feed.current(mes.symbol)!!
        stream.expectHistory()
        repeat(4_110) { i -> stream.offerHistory { TradePacket(listOf(print(open + 4_110 - i, i.toLong()))) } }
        stream.finishHistory()
        advanceTimeBy(250)
        val day = updates.single { it.added.isNotEmpty() }
        assertEquals(4_110, day.added.size)
        assertTrue(day.reset)
        assertFalse(day.gap)
        assertEquals(open + 1, day.added.first().trade.timeMs)
    }

    @Test fun calendarBreakRetainsTheWholeTradeDateAndSkipsNonTradingPrints() = runTest {
        val before = CmeTradingCalendars.snapshots.value
        val early = CmeElectronicSession(open, open + 60_000)
        val late = CmeElectronicSession(open + 120_000, open + 180_000)
        val next = CmeElectronicSession(open + 172_800_000, close + 172_800_000)
        val schedule = CmeSchedule(listOf(
            CmeTradeDate(kotlinx.datetime.LocalDate(2026, 12, 28), listOf(early, late)),
            CmeTradeDate(kotlinx.datetime.LocalDate(2026, 12, 30), listOf(next)),
        ))
        try {
            CmeTradingCalendars.install(CmeSnapshot("tape", mapOf("MES" to schedule)))
            assertEquals(CmeElectronicSession(early.openMs, late.closeMs), tapeTradingDay(mes, open + 90_000))
            assertNull(tapeTradingDay(mes, open + 86_400_000))
            val catalog = MutableStateFlow(BrokerCatalog(listOf(mes), emptyList()))
            val feed = SharedTradeFeed(MarketProvider.TRADOVATE, backgroundScope, catalog, now = { late.openMs + 1_000 }) {}
            feed.connected()
            val frames = mutableListOf<TradeBatch>()
            backgroundScope.launch { feed.trades(mes.symbol).toList(frames) }
            runCurrent()
            val stream = feed.current(mes.symbol)!!
            assertEquals(listOf(early, late), stream.historyIntervals)
            stream.expectHistory()
            stream.offerHistory { TradePacket(listOf(print(late.openMs, 3), print(early.closeMs, 2), print(open, 1))) }
            stream.finishHistory()
            advanceTimeBy(100)
            assertEquals(listOf(1L, 3L), frames.last().added.map { it.trade.tradeId })
        } finally {
            CmeTradingCalendars.install(before)
        }
    }
}
