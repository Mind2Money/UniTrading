package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.lowerBound
import kotlinx.coroutines.Job

/** The loaded pages for a product are shared by its chart cells. Only advancing the replay updates its mark. */
internal class ReplaySeries(val instrument: Instrument, val initialBars: List<Candle>, val window: ReplayMinuteWindow?) {
    var bars by mutableStateOf(initialBars)
    var mark by mutableStateOf<Candle?>(null)
    var moreAhead by mutableStateOf(window?.after?.hasMore == true)
        private set
    var earlier by mutableStateOf(emptyList<Candle>())
    var earlierNotice by mutableStateOf<String?>(null)
    var earlierExhausted = false
    var earlierJob: Job? = null

    fun next(from: Long): Candle? = bars.getOrNull(lowerBound(bars, from))

    private fun recentFrom(until: Int): Int = if (window == null) 0 else (until - REPLAY_MINUTE_BATCH).coerceAtLeast(0)

    fun revealed(until: Long): List<Candle> {
        val end = lowerBound(bars, until)
        val recent = bars.subList(recentFrom(end), end)
        return if (earlier.isEmpty()) recent else earlier + recent
    }

    fun earlierUntil(replayEnd: Long): Long? {
        if (earlierExhausted || earlierJob?.isActive == true) return null
        val left = earlier.firstOrNull() ?: bars.getOrNull(recentFrom(lowerBound(bars, replayEnd)))
        return left?.timeMs?.coerceAtMost(replayEnd)?.takeIf { window != null && it > window.bounds.start }
    }

    fun aheadLimit(replayEnd: Long): Int = REPLAY_MINUTE_BATCH - (bars.size - lowerBound(bars, replayEnd))

    fun append(page: ReplayHistoryPage, replayEnd: Long) {
        if (page.candles.isNotEmpty()) {
            val from = recentFrom(lowerBound(bars, replayEnd))
            if (earlier.isNotEmpty()) {
                // Keep the join with the older pages intact while prefetch runs in the background.
                val boundary = earlier.last().timeMs + Timeframe.M1.millis
                val first = lowerBound(bars, boundary)
                if (first < from) earlier = earlier + bars.subList(first, from)
            }
            bars = bars.drop(from) + page.candles
        }
        moreAhead = page.hasMore
    }

    fun clearEarlier() {
        earlierJob?.cancel()
        earlierJob = null
        earlier = emptyList()
        earlierNotice = null
        earlierExhausted = false
    }

    fun reset(initialMark: Candle?) {
        clearEarlier()
        bars = initialBars
        mark = initialMark
        moreAhead = window?.after?.hasMore == true
    }
}
