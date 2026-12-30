package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Instant

class ReplaySessionTest {
    private val minute = Timeframe.M1.millis
    private val shanghai = TimeZone.of("Asia/Shanghai")
    private fun at(utc: String) = Instant.parse(utc).toEpochMilliseconds()
    private fun bar(time: Long, price: Long = 100) = Candle(time, price, price, price, price, 1)

    @Test fun customRthReplacesRatherThanIntersectsExchangeHours() {
        val custom = ReplaySession(9 * 60 + 10, 10 * 60 + 25, shanghai)
        val open = at("2026-07-06T01:10:00Z")
        val close = open + 75 * minute
        val bars = listOf(bar(open - minute, 500), bar(open), bar(open + 59 * minute, 102),
            bar(open + 60 * minute, 103), bar(close - minute, 104), bar(close, 600))
        assertFalse(custom.contains(open - 1))
        assertTrue(custom.contains(open))
        assertFalse(custom.contains(close))
        for (symbol in listOf("@MNQ", "@MES")) {
            val hours = replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.H1, symbol, true, custom = custom)
            assertEquals(listOf(Candle(open, 100, 102, 100, 102, 2), Candle(open + 60 * minute, 103, 104, 103, 104, 2)), hours)
            assertEquals(open + 59 * minute, replayStepThrough(open, Timeframe.H1, Timeframe.M1, symbol, true, false, custom))
            assertEquals(close - minute, replayStepThrough(open + 60 * minute, Timeframe.H1, Timeframe.M1, symbol, true, false, custom))
            assertEquals(bars, replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.M1, symbol, false, custom = custom))
            assertTrue(replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.M1, symbol, true).isEmpty())
        }
    }

    @Test fun midnightDoesNotSplitAnOvernightReplayDay() {
        val custom = ReplaySession(23 * 60 + 45, 75, shanghai)
        val open = at("2026-07-06T15:45:00Z")
        val tomorrow = open + Timeframe.D1.millis
        val bars = listOf(bar(open), bar(open + 15 * minute), bar(open + 89 * minute), bar(open + 90 * minute, 500), bar(tomorrow))
        val daily = replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.D1, "@MNQ", true, custom = custom)
        assertEquals(listOf(bar(open).copy(volume = 3), bar(tomorrow)), daily)
        assertEquals(listOf(3), tradingDayDividerSlots(bars.filter { custom.contains(it.timeMs) }, 0..3, "@MNQ", true, custom))
        assertEquals(open + 89 * minute, replayStepThrough(open + 15 * minute, Timeframe.D1, Timeframe.M1, "@MNQ", true, false, custom))
    }

    @Test fun pricesFollowTheReplayWindowEvenOnAChicagoWeekend() {
        val custom = ReplaySession(540, 660, shanghai)
        val open = at("2026-07-06T01:00:00Z")
        val quote = Quote(103, 105, open)
        assertEquals(ChartPriceDisplay(103, 105, false), chartPriceDisplay("@MNQ", true, open, 99, quote, custom, bidAskLines = true))
        assertEquals(ChartPriceDisplay(99), chartPriceDisplay("@MNQ", true, open, 99, quote, custom))
        assertEquals(ChartPriceDisplay(99, null, true), chartPriceDisplay("@MNQ", true, open + 120 * minute, 99, quote, custom))
    }

    @Test fun overnightCloseFollowsTheSetupZoneThroughDaylightSaving() {
        val custom = ReplaySession(22 * 60, 3 * 60 + 30, TimeZone.of("America/New_York"))
        for ((open, close) in listOf("2026-03-08T03:00:00Z" to "2026-03-08T07:30:00Z",
                "2026-11-01T02:00:00Z" to "2026-11-01T08:30:00Z")) {
            val window = assertNotNull(regularChartSession("@MNQ", at(close) - 1, custom))
            assertEquals(at(open), window.openMs)
            assertEquals(at(close), window.closeMs)
            assertFalse(custom.contains(at(close)))
        }
    }
}
