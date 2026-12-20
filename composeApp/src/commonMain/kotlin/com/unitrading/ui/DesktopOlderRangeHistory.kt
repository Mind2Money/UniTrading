package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeChartFeed
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.SessionRangeChartFeed
import com.unitrading.broker.mergeRangeCandles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Older Range pages stay in the chart, separate from verified live cache checkpoints. */
internal class DesktopOlderRangeHistory(private val feed: RangeChartFeed, private val series: RangeSeries,
    private val scope: CoroutineScope, private val initialTarget: Int? = null) {
    var older by mutableStateOf(emptyList<RangeCandle>())
        private set
    private var job: Job? = null
    private var disposed = false
    private var initialChecked = false
    private var manual = false
    private var generation by mutableLongStateOf(0L)
    private var verifiedStart: Long? = null
    private var previous = emptyList<RangeCandle>()

    fun displayed(recent: List<RangeCandle>): List<RangeCandle> =
        if (older.isEmpty()) recent else mergeRangeCandles(older, recent, Int.MAX_VALUE)

    private fun session(at: Long) = tradingSessionAtOrBefore(series.symbol, at, false,
        (feed as? BrokerPlugin)?.market?.value?.sessionCalendar?.takeIf { it.ready }
            ?.byContract?.get(series.symbol).orEmpty())

    /** Preserve bars displaced by live updates while a page is being read or displayed. */
    fun retainAndAlign(recent: List<RangeCandle>) {
        val target = initialTarget ?: return
        if (feed !is SessionRangeChartFeed || disposed || recent.isEmpty()) return
        val first = recent.first()
        if (previous.isNotEmpty() && previous.first().key != first.key && (older.isNotEmpty() || job?.isActive == true)) {
            val moved = previous.indexOfFirst { it.key == first.key }
            if (moved > 0) {
                val floor = if (manual || job?.isActive == true) 0L else session(first.timeMs)?.openMs ?: 0L
                older = mergeRangeCandles(older, previous.take(moved), Int.MAX_VALUE).dropWhile { it.timeMs < floor }
                if ((verifiedStart ?: floor) < floor) verifiedStart = null
            } else if (moved < 0 && recent.none { it.key == previous.first().key }) {
                // A replacement stream without an overlap cannot inherit the old checkpoint.
                job?.cancel()
                verifiedStart = null
                older = emptyList()
                generation++
            }
        }
        previous = recent
        if (initialChecked || recent.size < target) return
        initialChecked = true
        val day = session(first.timeMs) ?: return
        if (day.contains(first.timeMs) && day.openMs < first.timeMs) begin(recent, initial = true)
    }

    fun dragAction(recent: List<RangeCandle>): ((Long) -> Unit)? {
        if (feed !is SessionRangeChartFeed) return null
        val captured = generation
        return { if (generation == captured) request(recent) }
    }

    fun request(recent: List<RangeCandle>, automatic: Boolean = false) {
        if (automatic && manual) return
        begin(recent, initial = false)
    }

    private fun begin(recent: List<RangeCandle>, initial: Boolean) {
        if (disposed || job?.isActive == true) return
        val boundary = displayed(recent).take(2)
        val first = boundary.firstOrNull() ?: return
        generation++
        initialChecked = true
        if (!initial) manual = true
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (feed is SessionRangeChartFeed) {
                    val edge = minOf(verifiedStart ?: first.timeMs, first.timeMs)
                    if (edge <= 0) return@launch
                    val day = session(edge - 1) ?: return@launch
                    val page = feed.rangeDay(series, boundary, day) ?: return@launch
                    ensureActive()
                    // An empty prefix is valid. An entirely empty earlier day is not proof
                    // that we may skip through it into another session on this gesture.
                    if (page.isEmpty() && !day.contains(first.timeMs)) return@launch
                    verifiedStart = day.openMs
                    if (page.isNotEmpty()) older = mergeRangeCandles(page, older, Int.MAX_VALUE)
                } else {
                    val page = feed.olderRange(series, boundary)
                    ensureActive()
                    if (page.isNotEmpty()) older = mergeRangeCandles(page, older, Int.MAX_VALUE)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Keep the boundary for the next explicit gesture. */ }
        }
        job = task
        task.start()
    }

    fun dispose() { disposed = true; job?.cancel() }
}
