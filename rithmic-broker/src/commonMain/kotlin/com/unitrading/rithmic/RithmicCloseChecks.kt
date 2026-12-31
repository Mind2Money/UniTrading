package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal typealias ReviewKey = Pair<String, Timeframe>

/** A native push alone never certifies a price. */
@Serializable
internal enum class CloseSource { TAPE_AND_CLOSE, HISTORY, NATIVE_AND_MINUTES, DERIVED }

@Serializable
internal data class CheckedClose(
    val native: Candle, val minutes: Candle, val checkedAt: Long,
    val source: CloseSource = CloseSource.NATIVE_AND_MINUTES,
    val revision: Long = 0, val dependencyRevision: Long = 0, val end: Long = 0,
)

@Serializable
internal data class CloseJournal(
    val version: Int, val symbol: String, val step: Long,
    val verified: List<CheckedClose>, val pending: List<Long>, val conflicts: List<Long>,
    val opens: List<Long>,
    val generation: Long = 0, val calendar: String = "", val exchange: String = "",
    val invalidated: Map<Long, Long> = emptyMap(),
)

data class RithmicReviewStatus(
    val symbol: String, val timeframe: Timeframe, val verified: Int, val pending: Int,
    val conflicts: Int, val repaired: Int,
)

internal data class CloseInspection(
    val proofs: List<CheckedClose> = emptyList(), val pending: List<Long> = emptyList(),
    val conflicts: List<Long> = emptyList(),
) {
    val rows get() = proofs.map { it.native }
}

internal fun Candle.sane() = low > 0 && high >= maxOf(open, close) && low <= minOf(open, close) &&
    volume?.let { it >= 0L } == true

internal fun aggregateComplete(start: Long, end: Long, minutes: Map<Long, Candle>): Candle? {
    if (start >= end || (end - start) % 60_000L != 0L) return null
    var result: Candle? = null
    for (t in start until end step 60_000L) {
        val row = minutes[t]?.takeIf { it.sane() && it.timeMs == t } ?: return null
        result = result?.addLater(row) ?: row
        if (result.volume == null) return null
    }
    return result
}

/** Unknown minutes, including an empty minute without explicit evidence of no trades,
 * cannot certify a close. Never bridge an exchange break or invent a zero-volume bar. */
internal fun verifyClose(series: ReviewKey, native: Candle, minuteRows: Map<Long, Candle>, at: Long): CheckedClose? {
    val (symbol, frame) = series
    val start = native.timeMs
    if (!frame.composedFromMinutes() || start < 0 || start % frame.millis != 0L ||
        !native.sane() || start > closedThrough(symbol, frame, at)) return null
    val schedule = CmeTradingCalendars.schedule(symbol)
    val interval = schedule?.at(start)
    if (interval == null && schedule?.covers(start) == true) return null
    val end = minOf(start + frame.millis, interval?.closeMs ?: Long.MAX_VALUE)
    if (end <= start || end > at || end % 60_000L != 0L) return null
    val aggregate = aggregateComplete(start, end, minuteRows) ?: return null
    return if (aggregate == native) CheckedClose(native, aggregate, at) else null
}

/** The broker mutex protects the live state. The cache writer serializes atomic updates.
 * v1/v2 were copies of the same reply. Their timestamps can seed repair, never a price. */
internal class RithmicCloseChecks(private val store: CandleCacheStore?, private val identity: String, private val capacity: Int,
    private val status: MutableStateFlow<List<RithmicReviewStatus>> = MutableStateFlow(emptyList()),
) {
    internal val pages = RithmicPages(store, identity, capacity)
    private val oldMinutes = CandleCache(store, "rithmic-basis-v1-$identity", capacity)
    private val former = CandleCache(store, "rithmic-checked-v2-$identity", capacity)
    private val legacy = CandleCache(store, "rithmic-checked-v1-$identity", 30)
    private val oldChart = CandleCache(store, "rithmic-v4-$identity", capacity)
    private val oldRegular = CandleCache(store, "rth-chi0830-1515-v1-rithmic-v4-$identity", capacity)
    private val confirmed = mutableMapOf<ReviewKey, MutableMap<Long, CheckedClose>>()
    private val queue = mutableMapOf<ReviewKey, MutableSet<Long>>()
    private val conflicts = mutableMapOf<ReviewKey, MutableSet<Long>>()
    private val repaired = mutableMapOf<ReviewKey, Int>()
    private val loaded = mutableSetOf<ReviewKey>()
    private val changed = mutableMapOf<ReviewKey, MutableSet<Long>>()
    private val newPending = mutableMapOf<ReviewKey, MutableSet<Long>>()
    private val offered = mutableMapOf<ReviewKey, Pair<Long, MutableMap<Long, Candle>>>()

    fun offer(series: ReviewKey, rows: List<Candle>, generation: Long) {
        if (rows.isEmpty()) return
        val candidates = offered[series]?.takeIf { it.first == generation }?.second ?: mutableMapOf()
        for (row in rows) candidates[row.timeMs] = row
        if (candidates.size > capacity) candidates.keys.sorted().take(candidates.size - capacity).forEach { candidates.remove(it) }
        offered[series] = generation to candidates
    }

    fun forgetOffered(series: ReviewKey, times: Collection<Long>? = null) {
        if (times == null) offered.remove(series) else times.forEach { offered[series]?.second?.remove(it) }
    }

    fun takeOffered(series: ReviewKey, span: CandleHistorySpan, generation: Long): List<Candle>? {
        val candidates = offered[series]?.takeIf { it.first == generation }?.second ?: return null
        val rows = (span.start until span.end step series.second.millis).mapNotNull { candidates.remove(it) }
        return rows.takeIf { it.size * series.second.millis == span.end - span.start }
    }

    private fun key(series: ReviewKey, name: String): String {
        val symbol = series.first.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return "candles-v1-rithmic-$name-$identity-$symbol-${series.second.id}"
    }

    private fun decodeLegacy(series: ReviewKey, value: String?): CloseJournal? {
        if (value == null) return null
        return try {
            Json.decodeFromString<CloseJournal>(value).takeIf {
                it.version == 3 && it.symbol == series.first && it.step == series.second.millis
            }
        } catch (_: IllegalArgumentException) { null }
    }

    private suspend fun read(key: String): String? = try { store?.read(key) }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }

    private fun validTime(series: ReviewKey, start: Long, at: Long) =
        start >= 0L && start % series.second.millis == 0L && start <= closedThrough(series.first, series.second, at)

    suspend fun inspect(series: ReviewKey, at: Long): CloseInspection {
        val journal = pages.read(series)
        if (journal == null) {
            // Even a v3 proof lacks a link to the revision of its constituent minutes.
            val prior = decodeLegacy(series, read(key(series, "checked-v3")))
            val regular = if (series.second == Timeframe.M5) oldRegular.history(series, at).candles else emptyList()
            val basis = if (series.second == Timeframe.M1) oldMinutes.history(series, at).candles else emptyList()
            val times = (oldChart.history(series, at).candles + former.history(series, at).candles +
                legacy.history(series, at).candles + regular + basis).map { it.timeMs } + restorePending(series, at) +
                prior?.opens.orEmpty() + prior?.pending.orEmpty() + prior?.conflicts.orEmpty()
            if (times.isNotEmpty()) RithmicCacheDiagnostics.trace(series, times.last(), ReviewEvent.LEGACY, count = times.size)
            return CloseInspection(pending = times.distinct().filter { validTime(series, it, at) }.sorted().takeLast(capacity))
        }
        val pending = journal.pending.toMutableSet()
        val bad = journal.conflicts.toMutableSet()
        val good = mutableMapOf<Long, CheckedClose>()
        for (p in journal.verified) {
            val t = p.native.timeMs
            if (p.native != p.minutes || !p.native.sane() || !validTime(series, t, minOf(p.checkedAt, at)) ||
                t in good || t in bad) {
                good.remove(t)
                bad.add(t)
                if (p.minutes.timeMs != t) bad.add(p.minutes.timeMs)
            } else good[t] = p
        }
        journal.opens.filterNotTo(bad) { it in good }
        for (t in bad) good.remove(t)
        pending.addAll(bad)
        val todo = pending.filter { validTime(series, it, at) }.sorted().takeLast(capacity)
        return CloseInspection(good.values.sortedBy { it.native.timeMs }.takeLast(capacity), todo, todo.filter { it in bad })
    }

    fun restored(series: ReviewKey) = series in loaded
    fun restore(series: ReviewKey, snapshot: CloseInspection) {
        if (!loaded.add(series)) return
        val seen = confirmed.getOrPut(series) { mutableMapOf() }
        for (proof in snapshot.proofs) {
            val t = proof.native.timeMs
            if (t !in changed[series].orEmpty() && (seen[t]?.revision ?: 0L) < proof.revision) seen[t] = proof
        }
        val fresh = changed[series].orEmpty()
        conflicts.getOrPut(series) { mutableSetOf() }.addAll(snapshot.conflicts.filterNot { it in fresh })
        enqueue(series, snapshot.pending.filterNot { it in fresh })
        publish(series)
    }

    fun trusted(series: ReviewKey) = confirmed[series].orEmpty().values.map { it.native }.sortedBy { it.timeMs }
    fun matching(series: ReviewKey, chart: List<Candle>): List<Candle> {
        val known = confirmed[series] ?: return emptyList()
        return chart.filter { known[it.timeMs]?.native == it }
    }

    fun proof(series: ReviewKey, time: Long) = confirmed[series]?.get(time)
    fun accept(series: ReviewKey, proofs: List<CheckedClose>) {
        val seen = confirmed.getOrPut(series) { mutableMapOf() }
        val dirty = changed.getOrPut(series) { mutableSetOf() }
        for (p in proofs) {
            val t = p.native.timeMs
            val next = if (p.revision > 0) p else p.copy(revision = cacheRevision())
            if (!next.supersedes(seen[t])) {
                RithmicCacheDiagnostics.trace(series, t, ReviewEvent.STALE, seen[t]?.native, p.native, next.source)
                continue
            }
            val previous = seen.put(t, next)
            if (conflicts[series]?.remove(t) == true || previous != null && previous.native != p.native) {
                repaired[series] = (repaired[series] ?: 0) + 1
                RithmicCacheDiagnostics.trace(series, t, if (previous == null) ReviewEvent.REBUILT else ReviewEvent.CORRECTED,
                    previous?.native, next.native, next.source)
            }
            dirty.add(t)
            queue[series]?.remove(t)
        }
        if (seen.size > capacity) seen.keys.sorted().take(seen.size - capacity).forEach { seen.remove(it) }
        publish(series)
    }

    fun reject(series: ReviewKey, times: List<Long>) {
        if (times.isEmpty()) return
        val bad = conflicts.getOrPut(series) { mutableSetOf() }
        val dirty = changed.getOrPut(series) { mutableSetOf() }
        for (t in times) {
            confirmed[series]?.remove(t)
            dirty.add(t)
            bad.add(t)
        }
        enqueue(series, times)
    }

    fun enqueue(series: ReviewKey, times: Collection<Long>) {
        if (times.isEmpty()) return
        val todo = queue.getOrPut(series) { mutableSetOf() }
        val delta = newPending.getOrPut(series) { mutableSetOf() }
        for (t in times) if (todo.add(t)) delta.add(t)
        if (todo.size > capacity) {
            val expired = todo.sorted().take(todo.size - capacity).toSet()
            todo.removeAll(expired)
            delta.removeAll(expired)
            conflicts[series]?.removeAll(expired)
        }
        publish(series)
    }

    private fun publish(series: ReviewKey) {
        if (!series.second.composedFromMinutes() && series.second != Timeframe.M1) return
        val n = conflicts[series]?.size ?: 0
        val state = RithmicReviewStatus(series.first, series.second, confirmed[series]?.size ?: 0,
            ((queue[series]?.size ?: 0) - n).coerceAtLeast(0), n, repaired[series] ?: 0)
        status.value = status.value.filterNot { it.symbol == series.first && it.timeframe == series.second } + state
    }

    fun done(series: ReviewKey, times: Collection<Long>) {
        queue[series]?.removeAll(times.toSet())
        publish(series)
    }
    fun pending(series: ReviewKey) = queue[series].orEmpty().sorted()
    fun tracked() = queue.keys.toSet() + confirmed.keys + changed.keys
    fun hasWork(series: ReviewKey) = !queue[series].isNullOrEmpty()
    fun requested(series: ReviewKey, time: Long) = queue[series]?.contains(time) == true

    /** Freeze the delta while holding the broker lock. Never write an old entire chart
     * over a correction made by another account sharing this data environment. */
    data class Update(
        val times: Set<Long>, val values: Map<Long, CheckedClose>, val pending: List<Long>,
        val bad: List<Long>, val revision: Long = cacheRevision(),
    )
    fun capture(series: ReviewKey): Update {
        val dirty = changed.remove(series).orEmpty()
        val seen = confirmed[series].orEmpty()
        val pending = (newPending.remove(series).orEmpty() + dirty).filter { requested(series, it) }
        return Update(dirty, dirty.mapNotNull { t -> seen[t]?.let { t to it } }.toMap(),
            pending, pending.filter { it in conflicts[series].orEmpty() })
    }
    fun retry(series: ReviewKey, change: Update) {
        changed.getOrPut(series) { mutableSetOf() }.addAll(change.times)
        newPending.getOrPut(series) { mutableSetOf() }.addAll(change.pending)
    }

    suspend fun save(series: ReviewKey, change: Update) {
        pages.write(series, change)
    }

    private suspend fun restorePending(series: ReviewKey, at: Long): List<Long> =
        read(key(series, "pending-v1"))?.split(',').orEmpty().mapNotNull { it.toLongOrNull() }
            .filter { it in 0 until at && it % series.second.millis == 0L }.takeLast(capacity)
}

/** Coalesce adjacent opens only. A completed last bar says nothing about earlier holes. */
internal fun reviewWindows(times: List<Long>, step: Long, limit: Int = 899): List<CandleHistorySpan> {
    val result = mutableListOf<CandleHistorySpan>()
    for (time in times) {
        val last = result.lastOrNull()
        if (last != null && last.end == time && time - last.start < step * limit)
            result[result.lastIndex] = last.copy(end = time + step)
        else result.add(CandleHistorySpan(time, time + step))
    }
    return result
}

/** A gap between native opens can be a planned exchange break. Re-request an interior
 * open only when the cache or a review explicitly identifies it as missing. */
internal fun uncheckedWindows(from: Long, until: Long, frame: Timeframe, verified: List<Candle>,
                              pending: List<Long>): List<CandleHistorySpan> {
    if (from >= until) return emptyList()
    if (verified.isEmpty()) return listOf(CandleHistorySpan(from, until))
    val result = mutableListOf<CandleHistorySpan>()
    val first = minOf(verified.first().timeMs, until)
    val end = minOf(verified.last().timeMs + frame.millis, until)
    if (from < first) result.add(CandleHistorySpan(from, first))
    result.addAll(reviewWindows(pending.filter { it in first until end }, frame.millis))
    if (end < until) result.add(CandleHistorySpan(end, until))
    return result
}

/** Closed exchange breaks contain no missing candles. A gap inside any published session,
 * or outside the calendar, must stay uncovered (including gaps across a weekend). */
internal fun certifiedCoverage(series: ReviewKey, rows: List<Candle>): List<CandleHistorySpan> {
    val step = series.second.millis
    val schedule = CmeTradingCalendars.schedule(series.first)
    val ranges = mutableListOf<CandleHistorySpan>()
    var start = rows.firstOrNull()?.timeMs ?: return emptyList()
    var end = start
    for (bar in rows) {
        if (bar.timeMs > end) {
            val day = schedule?.dayAtOrBefore(bar.timeMs)
            val contiguous = day != null && schedule.covers(end) && day.intervals.any { it.openMs == bar.timeMs } &&
                schedule.at(end - 1L)?.closeMs == end &&
                schedule.days.asSequence().dropWhile { it.end <= end }.takeWhile { it.start < bar.timeMs }
                    .none { d -> d.intervals.any { it.openMs < bar.timeMs && it.closeMs > end } }
            if (!contiguous) {
                ranges.add(CandleHistorySpan(start, end))
                start = bar.timeMs
            }
        }
        end = minOf(bar.timeMs + step, schedule?.at(bar.timeMs)?.closeMs ?: Long.MAX_VALUE)
    }
    return ranges + CandleHistorySpan(start, end)
}
