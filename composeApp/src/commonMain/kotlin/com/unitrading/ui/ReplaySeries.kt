package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.*
import kotlinx.coroutines.Job

/** The loaded pages for a product are shared by its chart cells. Only advancing the replay updates its mark. */
internal class ReplaySeries(val instrument: Instrument, val initialBars: List<Candle>, val window: ReplayMinuteWindow?) {
    private var loadedBars by mutableStateOf(initialBars)
    var historyRevision by mutableStateOf(0L)
        private set
    var bars: List<Candle>
        get() = loadedBars
        set(value) {
            if (loadedBars !== value) historyRevision++
            loadedBars = value
        }
    var mark by mutableStateOf<Candle?>(null)
    var moreAhead by mutableStateOf(window?.after?.hasMore == true)
        private set
    private var earlierBars by mutableStateOf(emptyList<Candle>())
    var earlier: List<Candle>
        get() = earlierBars
        set(value) {
            if (earlierBars !== value) historyRevision++
            earlierBars = value
        }
    var earlierNotice by mutableStateOf<String?>(null)
    var earlierExhausted = false
    var earlierJob: Job? = null
    val native get() = window?.native
    val actualMarks = mutableStateMapOf<BrokerFuturesId, Candle>()
    private var retired by mutableStateOf(window?.after?.retired.orEmpty())

    fun nextRetired(id: BrokerFuturesId, from: Long): Candle? {
        val rows = retired[id].orEmpty()
        return rows.getOrNull(lowerBound(rows, from))
    }

    fun displayed(until: Long, adjustmentOverride: Boolean? = null): List<Candle> {
        val plan = native ?: return revealed(until)
        return plan.rebase(revealed(until - Timeframe.M1.millis + 1), Timeframe.M1, until, adjustmentOverride)
    }

    fun next(from: Long): Candle? = bars.getOrNull(lowerBound(bars, from))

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
        native?.checkPage(page)
        retired = retired + page.retired.mapValues { (id, rows) -> retired[id].orEmpty() + rows }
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
        actualMarks.clear()
        retired = window?.after?.retired.orEmpty()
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
