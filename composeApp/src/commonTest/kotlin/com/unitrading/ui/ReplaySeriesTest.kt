package com.unitrading.ui

import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplaySeriesTest {
    private val minute = Timeframe.M1.millis
    private val spec = Instrument("MES", "MES", "期货", 2, 25, 1_250_000)
    private fun candle(index: Int) = Candle(index * minute, 10_000, 10_025, 9_975, 10_000)

    @Test fun advancementKeepsLoadedHistoryAndRestartRestoresInitialPages() {
        val start = 10_000
        val before = (start - REPLAY_MINUTE_BATCH until start).map(::candle)
        val after = (start until start + REPLAY_MINUTE_BATCH).map(::candle)
        val window = ReplayMinuteWindow(CandleHistorySpan(0, 30_000 * minute),
            ReplayHistoryPage(before, hasMore = true), ReplayHistoryPage(after, hasMore = true))
        val series = ReplaySeries(spec, window.candles, window)

        assertEquals(before, series.revealed(start * minute))
        assertEquals(0, series.aheadLimit(start * minute))
        series.earlier = (4_990 until 5_000).map(::candle)
        series.append(ReplayHistoryPage((15_000 until 15_100).map(::candle), hasMore = true))
        val visible = series.revealed(15_001 * minute)
        assertEquals(4_990 * minute, visible.first().timeMs)
        assertEquals(15_000 * minute, visible.last().timeMs)
        assertEquals(10_011, visible.size)
        assertFalse(visible.any { it.timeMs >= 15_001 * minute })
        assertEquals(4_990 * minute, series.earlierUntil(15_001 * minute))

        series.earlierNotice = "loading"
        series.earlierExhausted = true
        series.reset(null)
        assertEquals(window.candles, series.bars)
        assertEquals(before, series.revealed(start * minute))
        assertTrue(series.earlier.isEmpty())
        assertNull(series.earlierNotice)
        assertFalse(series.earlierExhausted)
        assertTrue(series.moreAhead)
    }
}
