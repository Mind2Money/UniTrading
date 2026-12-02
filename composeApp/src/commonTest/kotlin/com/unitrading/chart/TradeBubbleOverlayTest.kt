package com.unitrading.chart

import com.unitrading.app.*
import com.unitrading.broker.*
import kotlin.test.*

class TradeBubbleOverlayTest {
    private val manual = TradeBubbleSettings(enabled = true, automatic = false)
    private val limits = manual.limits(bubbleProduct("ESZ6"))
    private fun bubble(at: Long, size: Long, regular: Boolean = false) =
        TradeBubble(at, Side.BUY, size, 100, 100, 100, regular, null, BubbleBasis.PRINT)

    @Test fun mapsMultipleEventsToOneCandleAndSkipsMissingBars() {
        val bars = listOf(0L, 120_000L).map { Candle(it, 100, 100, 100, 100) }
        val events = listOf(bubble(0, 120), bubble(500, 334), bubble(60_000, 441),
            bubble(120_000, 441), bubble(180_000, 441))
        assertEquals(listOf(0, 0, 1), positionTradeBubbles(bars, events, manual, limits, Timeframe.M1, false).map { it.slot })
    }

    @Test fun thresholdsUseTheProductAndSession() {
        assertEquals("ES", bubbleProduct("ES1!"))
        assertFalse(manual.accepts(bubble(0, 334, regular = true), limits))
        assertTrue(manual.accepts(bubble(0, 334), limits))
        assertTrue(manual.accepts(bubble(0, 350, regular = true), limits))
        val auto = manual.copy(automatic = true)
        assertFalse(auto.accepts(bubble(0, 334, true).copy(percentile = 79), limits))
        assertTrue(auto.accepts(bubble(0, 334, true).copy(percentile = 80), limits))
    }
}
