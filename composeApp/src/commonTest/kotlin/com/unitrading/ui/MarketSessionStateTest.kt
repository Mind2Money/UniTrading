package com.unitrading.ui

import com.unitrading.broker.Instrument
import com.unitrading.broker.Quote
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.MarketSessionCalendar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class MarketSessionStateTest {
    private fun at(value: String) = Instant.parse(value).toEpochMilliseconds()
    private val instrument = Instrument("@MCL", "Micro WTI", "连续合约", 2, tickValueMicrosPerLot = 1000)

    @Test fun cmeScheduleUsesChicagoTimeInSummerAndWinter() {
        assertFalse(scheduledCmeClosed("@MCL", at("2026-07-10T20:59:00Z"))!!)
        assertTrue(scheduledCmeClosed("@MCL", at("2026-07-10T21:01:00Z"))!!)
        assertTrue(scheduledCmeClosed("MESZ6", at("2026-12-11T22:01:00Z"))!!)
        assertTrue(scheduledCmeClosed("@NQ", at("2026-07-12T21:59:00Z"))!!)
        assertFalse(scheduledCmeClosed("@NQ", at("2026-07-12T22:00:00Z"))!!)
        assertTrue(scheduledCmeClosed("@GC", at("2026-07-08T21:30:00Z"))!!)
        assertNull(scheduledCmeClosed("EURUSD", at("2026-07-08T21:30:00Z")))
    }

    @Test fun staleOrMissingQuotesDoNotMistakeAnOpenSessionOrDisconnectedFeedForClosed() {
        val open = at("2026-07-08T19:00:00Z")
        val closed = at("2026-07-10T21:01:00Z")
        val fresh = Quote(8000, 8001, open - 1_000)
        assertEquals(MarketSessionState.OPEN, marketSessionState(instrument, fresh, true, open, open - 60_000))
        assertEquals(MarketSessionState.DELAYED, marketSessionState(instrument, fresh.copy(timeMs = open - 15_001), true, open, open - 60_000))
        assertEquals(MarketSessionState.WAITING, marketSessionState(instrument, null, true, closed, closed - 14_999))
        assertEquals(MarketSessionState.CLOSED, marketSessionState(instrument, null, true, closed, closed - 15_000))
        assertEquals(MarketSessionState.CLOSED, marketSessionState(instrument, fresh, true, closed, closed - 60_000))
        assertEquals(MarketSessionState.DISCONNECTED, marketSessionState(instrument, fresh, false, closed, closed - 60_000))
        assertEquals(MarketSessionState.DELAYED, marketSessionState(instrument.copy(symbol = "EURUSD"), null, true, closed, closed - 60_000))
    }

    private val fx = instrument.copy(symbol = "@6A", isContinuous = true, tradeSymbol = "6AH7")
    private val noRows = MarketSessionCalendar(true, emptyMap())
    private fun status(t: String, clock: MarketSessionCalendar = noRows, product: Instrument = fx): MarketSessionState {
        val instant = at(t)
        return marketSessionState(product, Quote(64525, 64535, instant - 60_000), true, instant, instant - 120_000, clock)
    }

    @Test fun weekendWithStaleBidAndAskIncludesCurrenciesMetalsAndIndexContracts() {
        for (product in listOf("6A","6B","6C","SI","SIL","YM","M2K","MGC","ES","MNQ","MCL")) {
            val alias = fx.copy(symbol = "@$product", tradeSymbol = "${product}H7")
            assertEquals(MarketSessionState.CLOSED, status("2026-12-20T09:00:00Z", product = alias), product)
            assertEquals(MarketSessionState.DELAYED, status("2026-12-20T23:00:00Z", product = alias), product)
        }
        assertEquals(MarketSessionState.CLOSED, status("2026-07-12T21:59:59Z"))
        assertEquals(MarketSessionState.DELAYED, status("2026-07-12T22:00:00Z"))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-20T09:00:00Z", product = instrument.copy(symbol = "EURUSD")))
        assertEquals(MarketSessionState.DISCONNECTED, status("2026-12-20T09:00:00Z", noRows.copy(ready = false)))
    }

    @Test fun actualCalendarHandlesHolidayBreakDelayedReopenAndMonthIsolation() {
        val last = CmeElectronicSession(at("2026-12-23T23:00:00Z"), at("2026-12-24T18:00:00Z"))
        val next = CmeElectronicSession(at("2026-12-27T23:00:00Z"), at("2026-12-28T22:00:00Z"))
        val cal = MarketSessionCalendar(true, mapOf("6AH7" to listOf(last, next)))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-24T17:59:59Z", cal))
        assertEquals(MarketSessionState.CLOSED, status("2026-12-24T18:00:00Z", cal))
        assertEquals(MarketSessionState.CLOSED, status("2026-12-25T17:00:00Z", cal))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-25T17:00:00Z", cal, fx.copy(tradeSymbol = "6AM7")))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-27T23:00:00Z", cal))
        val tail = MarketSessionCalendar(true, mapOf("6AH7" to listOf(last)))
        assertEquals(MarketSessionState.CLOSED, status("2026-12-24T19:00:00Z", tail))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-28T01:00:00Z", tail))
    }

    @Test fun specialSessionOverridesWeeklyTemplateAndKnownHolidayHasLocalFallback() {
        val open = CmeElectronicSession(at("2026-12-20T21:00:00Z"), at("2026-12-21T22:00:00Z"))
        val calendar = MarketSessionCalendar(true, mapOf("6AH7" to listOf(open)))
        assertEquals(MarketSessionState.DELAYED, status("2026-12-20T21:30:00Z", calendar))
        assertEquals(MarketSessionState.CLOSED, status("2026-11-26T19:00:00Z", product = fx.copy(symbol = "@ES", tradeSymbol = "ESZ6")))
        assertEquals(MarketSessionState.DELAYED, status("2026-11-26T23:00:00Z", product = fx.copy(symbol = "@ES", tradeSymbol = "ESZ6")))
    }
}
