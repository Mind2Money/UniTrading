package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeChartFeed
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.mergeRangeCandles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Older Range pages stay in the chart until their contiguous history can be verified. */
internal class DesktopOlderRangeHistory(private val feed: RangeChartFeed, private val series: RangeSeries,
    private val scope: CoroutineScope) {
    var older by mutableStateOf(emptyList<RangeCandle>())
        private set
    private var job: Job? = null
    private var attempted: String? = null

    fun displayed(recent: List<RangeCandle>): List<RangeCandle> =
        if (older.isEmpty()) recent else mergeRangeCandles(older, recent, Int.MAX_VALUE)

    fun request(recent: List<RangeCandle>) {
        val boundary = displayed(recent).take(2)
        val first = boundary.firstOrNull() ?: return
        if (job?.isActive == true || attempted == first.key) return
        attempted = first.key
        job = scope.launch {
            try {
                val page = feed.olderRange(series, boundary)
                if (page.isNotEmpty()) older = mergeRangeCandles(page, older, Int.MAX_VALUE)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { attempted = null }
        }
    }

    fun dispose() { job?.cancel() }
}
