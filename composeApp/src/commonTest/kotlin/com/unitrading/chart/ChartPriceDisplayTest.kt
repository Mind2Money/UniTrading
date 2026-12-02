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

    @Test fun regularSessionUsesItsCloseOutsideTradingHoursEvenWhenQuotesMove() {
        val afterClose = timestamp("2026-01-16T21:15:00Z")
        val sunday = timestamp("2026-01-18T16:00:00Z")
        val overnightQuote = quote.copy(bid = 560_000, ask = 560_025)
        val expected = ChartPriceDisplay(closingPrice, null, true)

        assertEquals(expected, chartPriceDisplay(true, afterClose, closingPrice, quote))
        assertEquals(expected, chartPriceDisplay(true, sunday, closingPrice, overnightQuote))
        assertEquals(expected, chartPriceDisplay(true, afterClose, closingPrice, null))
    }

    @Test fun sessionBoundariesAndTimeframeSwitchRestoreBidAndAsk() {
        val beforeOpen = timestamp("2026-03-09T13:29:59Z")
        val open = timestamp("2026-03-09T13:30:00Z")
        val beforeClose = timestamp("2026-03-09T20:14:59Z")
        val close = timestamp("2026-03-09T20:15:00Z")
        val market = ChartPriceDisplay(quote.bid, quote.ask, false)
        val regularClose = ChartPriceDisplay(closingPrice, null, true)

        assertEquals(regularClose, chartPriceDisplay(true, beforeOpen, closingPrice, quote))
        assertEquals(market, chartPriceDisplay(true, open, closingPrice, quote))
        assertEquals(market, chartPriceDisplay(true, beforeClose, closingPrice, quote))
        assertEquals(regularClose, chartPriceDisplay(true, close, closingPrice, quote))
        assertEquals(market, chartPriceDisplay(false, close, closingPrice, quote))
    }

    @Test fun noHistoryDoesNotTurnAnAfterHoursQuoteIntoARegularClose() {
        val afterClose = timestamp("2026-01-16T21:15:00Z")
        val open = timestamp("2026-01-16T14:30:00Z")

        assertNull(chartPriceDisplay(true, afterClose, null, quote))
        assertNull(chartPriceDisplay(true, afterClose, null, null))
        assertNull(chartPriceDisplay(true, open, closingPrice, null))
        assertNull(chartPriceDisplay(false, afterClose, closingPrice, null))
        assertEquals(ChartPriceDisplay(closingPrice, null, true), chartPriceDisplay(true, null, closingPrice, quote))
    }
}
