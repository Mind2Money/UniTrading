package com.unitrading.chart

import com.unitrading.broker.Quote
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class ChartPriceDisplayTest {
    private val quote = Quote(bid = 550_000, ask = 550_025, timeMs = 1_000)
    private val closingPrice = 548_000L

    private fun timestamp(value: String): Long = Instant.parse(value).toEpochMilliseconds()

    @Test fun liveCandleIgnoresQuotesUntilTheUserSelectsBidAsk() {
        val moving = quote.copy(bid = 550_200, ask = 550_225, lastTrade = 550_175)
        val price = ChartPriceDisplay(closingPrice)
        assertEquals(price, chartPriceDisplay("@MES", false, null, closingPrice, quote))
        assertEquals(price, chartPriceDisplay("@MES", false, null, closingPrice, moving))
        assertEquals(price, chartPriceDisplay("@MES", false, null, closingPrice, null))
        assertNull(chartGuide(false, null, quote))
        assertEquals(ChartPriceDisplay(550_200, 550_225), chartGuide(true, closingPrice, moving))
        assertNull(chartGuide(true, closingPrice, null))
        assertNull(chartGuide(true, closingPrice, moving.copy(bid = 0)))
        assertNull(chartGuide(true, closingPrice, moving.copy(ask = 0)))
        assertNull(chartGuide(true, closingPrice, moving.copy(ask = moving.bid - 25)))
        val locked = chartGuide(true, closingPrice, moving.copy(ask = moving.bid))!!
        assertEquals("Bid/Ask", locked.side)
        assertNull(locked.distinctAsk)
    }

    @Test fun regularSessionUsesItsCloseOutsideTradingHoursEvenWhenQuotesMove() {
        val afterClose = timestamp("2026-01-16T21:15:00Z")
        val sunday = timestamp("2026-01-18T16:00:00Z")
        val overnightQuote = quote.copy(bid = 560_000, ask = 560_025)
        val expected = ChartPriceDisplay(closingPrice, null, true)

        assertEquals(expected, chartPriceDisplay("@MES", true, afterClose, closingPrice, quote))
        assertEquals(expected, chartPriceDisplay("@MES", true, sunday, closingPrice, overnightQuote))
        assertEquals(expected, chartPriceDisplay("@MES", true, afterClose, closingPrice, null))
        assertNull(chartPriceDisplay("@MES", true, afterClose, closingPrice, overnightQuote, bidAskLines = true))
    }

    @Test fun earlyCloseAndSkippedDatesUseOnlyTheAffectedProductsRegularClose() {
        val close = timestamp("2026-11-27T18:15:00Z")
        val last = ChartPriceDisplay(closingPrice, null, true)
        val market = ChartPriceDisplay(quote.bid, quote.ask, false)
        assertEquals(market, chartPriceDisplay("@MES", true, close - 1, closingPrice, quote, bidAskLines = true))
        assertEquals(last, chartPriceDisplay("@MES", true, close, closingPrice, quote))
        assertEquals(last, chartPriceDisplay("MNQZ6", true, timestamp("2026-11-26T16:00:00Z"), closingPrice, quote))
        assertEquals(market, chartPriceDisplay("@MCL", true, close, closingPrice, quote, bidAskLines = true))
        assertEquals(market, chartPriceDisplay("@MES", false, close, closingPrice, quote, bidAskLines = true))
    }

    @Test fun sessionBoundariesAndTimeframeSwitchRestoreBidAndAsk() {
        val beforeOpen = timestamp("2026-03-09T13:29:59Z")
        val open = timestamp("2026-03-09T13:30:00Z")
        val beforeClose = timestamp("2026-03-09T20:14:59Z")
        val close = timestamp("2026-03-09T20:15:00Z")
        val market = ChartPriceDisplay(quote.bid, quote.ask, false)
        val regularClose = ChartPriceDisplay(closingPrice, null, true)

        assertEquals(regularClose, chartPriceDisplay("@MES", true, beforeOpen, closingPrice, quote))
        assertEquals(market, chartPriceDisplay("@MES", true, open, closingPrice, quote, bidAskLines = true))
        assertEquals(market, chartPriceDisplay("@MES", true, beforeClose, closingPrice, quote, bidAskLines = true))
        assertEquals(regularClose, chartPriceDisplay("@MES", true, close, closingPrice, quote))
        assertEquals(market, chartPriceDisplay("@MES", false, close, closingPrice, quote, bidAskLines = true))
    }

    @Test fun noHistoryDoesNotTurnAnAfterHoursQuoteIntoARegularClose() {
        val afterClose = timestamp("2026-01-16T21:15:00Z")
        val open = timestamp("2026-01-16T14:30:00Z")

        assertNull(chartPriceDisplay("@MES", true, afterClose, null, quote))
        assertNull(chartPriceDisplay("@MES", true, afterClose, null, null))
        assertNull(chartPriceDisplay("@MES", true, open, closingPrice, null, bidAskLines = true))
        assertNull(chartPriceDisplay("@MES", false, afterClose, closingPrice, null, bidAskLines = true))
        assertEquals(ChartPriceDisplay(closingPrice, null, true), chartPriceDisplay("@MES", true, null, closingPrice, quote))
    }
}
