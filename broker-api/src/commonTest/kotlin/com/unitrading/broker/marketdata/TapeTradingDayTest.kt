package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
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
}
