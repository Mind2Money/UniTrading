package com.unitrading.broker

import kotlin.test.*
import kotlin.time.Instant

class TradeBubbleTapeTest {
    private val at = Instant.parse("2026-07-01T13:30:00Z").toEpochMilliseconds()

    @Test fun sweepHasWeightedPriceAndPriceSpan() {
        val tape = TradeBubbleTape()
        tape.add(at, 739600, 100, Side.BUY, "123", 42)
        tape.add(at + 1, 739750, 134, Side.BUY, "123", 43)
        tape.add(at + 2, 739900, 100, Side.BUY, "123", 44)
        val bubble = tape.snapshot().single()
        assertEquals(334L, bubble.size)
        assertEquals(739750L, bubble.averagePrice)
        assertEquals(12L, (bubble.high - bubble.low) / 25)
        assertEquals(BubbleBasis.ORDER, bubble.basis)
        assertTrue(bubble.usSession)
        assertEquals(at + 2, bubble.timeMs)
    }

    @Test fun sameMillisecondsAloneDoNotMergeAndUnknownSideBreaksGroups() {
        val tape = TradeBubbleTape()
        for (i in 1..2) tape.add(at, 100, 2, Side.BUY, null, null)
        tape.add(at, 100, 3, Side.BUY, null, 10)
        tape.add(at, 125, 4, Side.BUY, null, 10)
        tape.add(at, 125, 1, null, null, 10)
        tape.add(at, 125, 5, Side.BUY, null, 10)
        tape.add(at, 125, 6, Side.SELL, null, 10)
        val bubbles = tape.snapshot()
        assertEquals(listOf(2L, 2L, 7L, 5L, 6L), bubbles.map { it.size })
        assertEquals(BubbleBasis.TIME, bubbles[2].basis)
        assertEquals(BubbleBasis.PRINT, bubbles[0].basis)
        assertEquals(Side.SELL, bubbles.last().side)
    }

    @Test fun percentilesUseOnlyEarlierEventsInSameNewYorkSession() {
        val tape = TradeBubbleTape()
        for (qty in 1L..50L) tape.add(at + qty, 100, qty, Side.BUY, null, null)
        tape.add(at + 51, 100, 40, Side.BUY, null, null)
        assertEquals(80, tape.snapshot().last().percentile)
        val close = Instant.parse("2026-07-01T20:00:00Z").toEpochMilliseconds()
        tape.add(close, 100, 40, Side.BUY, null, null)
        assertFalse(tape.snapshot().last().usSession)
        assertNull(tape.snapshot().last().percentile)
        val winter = Instant.parse("2026-12-01T14:29:59Z").toEpochMilliseconds()
        tape.add(winter, 100, 4, Side.BUY, null, null)
        assertFalse(tape.snapshot().last().usSession)
        tape.add(winter + 1000, 100, 4, Side.BUY, null, null)
        assertTrue(tape.snapshot().last().usSession)
    }
}
