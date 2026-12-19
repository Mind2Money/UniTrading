package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.RegularChartDay
import com.unitrading.broker.lowerBound
import com.unitrading.chart.regularChartDay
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

    private var cachedDay: RegularChartDay? = null

    /** Jump over closed windows by timestamp without consuming the bars needed by ETH charts. */
    fun next(from: Long, regular: Boolean): Candle? {
        val loaded = bars
        var index = lowerBound(loaded, from)
        while (index < loaded.size) {
            val bar = loaded[index]
            if (!regular) return bar
            val day = cachedDay?.takeIf { it.contains(bar.timeMs) }
                ?: regularChartDay(instrument.symbol, bar.timeMs).also { cachedDay = it }
            if (day.sessionAt(bar.timeMs) != null) return bar
            index = lowerBound(loaded, day.nextOpenOrEnd(bar.timeMs))
        }
        return null
    }

    fun revealed(until: Long): List<Candle> {
        val end = lowerBound(bars, until)
        val loaded = bars.subList(0, end)
        return if (earlier.isEmpty()) loaded else JoinedCandles(earlier, loaded)
    }

    fun earlierUntil(replayEnd: Long): Long? {
        if (earlierExhausted || earlierJob?.isActive == true) return null
        val left = earlier.firstOrNull() ?: bars.firstOrNull()
        return left?.timeMs?.coerceAtMost(replayEnd)?.takeIf { window != null && it > window.bounds.start }
    }

    fun aheadLimit(replayEnd: Long): Int = REPLAY_MINUTE_BATCH - (bars.size - lowerBound(bars, replayEnd))

    fun append(page: ReplayHistoryPage) {
        if (page.candles.isNotEmpty()) {
            bars = bars + page.candles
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

/** Read both pages without copying the entire visible history for every replay step. */
private class JoinedCandles(private val earlier: List<Candle>, private val loaded: List<Candle>) : AbstractList<Candle>() {
    override val size: Int get() = earlier.size + loaded.size
    override fun get(index: Int): Candle {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Candle index: $index")
        return if (index < earlier.size) earlier[index] else loaded[index - earlier.size]
    }
}
