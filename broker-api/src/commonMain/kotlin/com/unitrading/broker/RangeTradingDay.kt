package com.unitrading.broker

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Desktop history can request one session instead of a count-based Range page.
 * null means the feed could not verify the page. Empty means a verified empty interval. */
interface SessionRangeChartFeed : RangeChartFeed {
    suspend fun rangeDay(series: RangeSeries, boundary: List<RangeCandle>, day: CmeElectronicSession): List<RangeCandle>?
}

/** Read newest-first pages inside [day]. The wire adapters accept an inclusive upper bound.
 * Retain broker order within a timestamp. Never join across an unverified boundary. */
suspend fun readRangeTradingDay(
    boundary: List<RangeCandle>, day: CmeElectronicSession, limit: Int,
    read: suspend (Long, Long) -> List<RangeCandle>?,
): List<RangeCandle>? {
    val first = boundary.firstOrNull() ?: return null
    if (day.openMs < 0L || day.openMs >= day.closeMs || day.openMs > first.timeMs || limit < 2) return null
    val inside = day.contains(first.timeMs)
    val lastMs = day.closeMs - 1L
    // Include the first visible key for a partial day. A complete earlier day has
    // its own bounds: do not download Monday bars to prove an overlap on Friday.
    var end = if (inside) minOf(lastMs, first.timeMs / 1_000L * 1_000L + 999L) else lastMs
    val pages = ArrayList<List<RangeCandle>>()
    val seen = HashMap<String, RangeCandle>()
    var anchor: RangeCandle? = if (inside) first else null
    repeat(1_000) {
        currentCoroutineContext().ensureActive()
        val rows = read(day.openMs, end) ?: return null
        currentCoroutineContext().ensureActive()
        if (rows.size > limit || !rangeReplayKeysSafe(rows) ||
            rows.any { !it.valid() || it.timeMs !in day.openMs..end } ||
            rows.zipWithNext().any { (a, b) -> a.timeMs > b.timeMs }) return null
        val edge = anchor
        val cut = if (edge == null) rows.size else rows.indexOfFirst { it.key == edge.key }
        if (cut < 0 || edge != null && rows[cut] != edge) return null
        if (pages.isEmpty() && boundary.any { bar -> rows.any { it.key == bar.key && it != bar } }) return null
        if (rows.any { seen[it.key]?.let { known -> known != it } == true }) return null
        val newRows = rows.take(cut)
        for (bar in newRows) if (seen.put(bar.key, bar) != null) return null
        pages.add(newRows)
        if (rows.size < limit) {
            val result = pages.asReversed().flatten()
            return result.takeIf { rangeReplayKeysSafe(it + boundary) }
        }
        // A full page may have truncated bars in its first second. If we cannot
        // move the boundary while keeping the overlapping ID, fail closed.
        val oldest = newRows.firstOrNull() ?: return null
        val next = oldest.timeMs / 1_000L * 1_000L + 999L
        if (next >= end) return null
        anchor = oldest
        end = next
    }
    return null
}
