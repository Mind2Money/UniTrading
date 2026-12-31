package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

// Multiple logins may point at the same chart cache. Allocate a ticket BEFORE a
// request starts. A slow answer cannot become newer by finishing or saving last.
private val serial = MutableStateFlow(0L)
internal fun cacheRevision(): Long {
    val wall = Clock.System.now().toEpochMilliseconds() * 1000
    while (true) {
        val old = serial.value
        val next = maxOf(wall, old + 1)
        if (serial.compareAndSet(old, next)) return next
    }
}

internal fun CheckedClose.supersedes(old: CheckedClose?): Boolean {
    if (old == null) return true
    if (revision <= old.revision || checkedAt < old.checkedAt) return false
    if (source == CloseSource.TAPE_AND_CLOSE && old.source == CloseSource.HISTORY) return false
    return true
}

private val pageWriter = Mutex()
private val pageFormat = Json { encodeDefaults = true }

@Serializable
private data class PageRef(val slot: Int, val generation: Long, val opens: List<CandleHistorySpan>)

@Serializable
private data class SeriesIndex(
    val symbol: String, val step: Long, val scope: String, val pages: Map<Int, PageRef>,
    // A minute change becomes visible atomically with the corresponding price.
    val corrections: Map<Long, Long> = emptyMap(), val floor: Long = 0,
)

private fun ReviewKey.block(time: Long): Int {
    val date = yyyymmdd(time)
    return when {
        second.isDaily -> date / 10000
        second.millis > Timeframe.H1.millis -> date / 100
        else -> date
    }
}

internal fun ReviewKey.closeAt(start: Long, regular: Boolean = false): Long = when {
    regular -> regularBucketEnd(start, second)
    second.isDaily -> start + second.millis
    second.millis > Timeframe.H1.millis -> CmeTradingCalendars.snapshots.value.session(first, start)
        ?.bucketEnd(start, second) ?: (start + second.millis)
    else -> minOf(start + second.millis, CmeTradingCalendars.schedule(first)?.at(start)?.closeMs ?: Long.MAX_VALUE)
}

/** Reduce revisions to a single lookup per parent. Scanning the entire
 * correction log for every H1 candle is quadratic on a long history. */
private fun SeriesIndex.parentRevisions(series: ReviewKey, regular: Boolean): Map<Long, Long> {
    val revisions = mutableMapOf<Long, Long>()
    val (symbol, frame) = series
    for ((t, revision) in corrections) {
        val bucket = when {
            regular -> regularChartBucket(symbol, frame, t)
            frame.isDaily -> tradingDateMarker(symbol, t)?.let {
                if (frame == Timeframe.W1) tradingWeekStart(it) else it
            }
            frame.millis > Timeframe.H1.millis ->
                CmeTradingCalendars.snapshots.value.session(symbol, t)?.bucketStart(t, frame)
            else -> barStart(t, frame)
        } ?: continue
        revisions[bucket] = maxOf(revisions[bucket] ?: 0, revision)
    }
    return revisions
}

/**
 * One small index per series. The inactive slot is written first and a single
 * atomic index replacement publishes a batch. A missing page is a repair list,
 * never a reason to return the previous slot. All keys keep the chart-reset suffix.
 */
internal class RithmicPages(
    private val store: CandleCacheStore?, private val identity: String, private val capacity: Int,
    private val scope: String = "eth",
) {
    private val exchanges = MutableStateFlow(emptyMap<String, String>())
    fun bind(symbol: String, exchange: String) {
        if (exchange.isNotBlank() && exchanges.value[symbol] != exchange)
            exchanges.update { it + (symbol to exchange) }
    }

    private fun key(series: ReviewKey, name: String, view: String = scope): String {
        val symbol = series.first.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val prefix = if (view == "rth") "rth-chi0830-1515-v1-" else ""
        return "candles-v1-${prefix}rithmic-v5-$view-$name-$identity-$symbol-${series.second.id}"
    }

    private suspend inline fun <reified T> decode(name: String): T? {
        val text = store?.read(name) ?: return null
        return try { Json.decodeFromString<T>(text) } catch (_: IllegalArgumentException) { null }
    }

    private suspend fun index(series: ReviewKey, view: String = scope) =
        decode<SeriesIndex>(key(series, "index", view))?.takeIf {
            it.symbol == series.first && it.step == series.second.millis && it.scope == view
        }

    private suspend fun page(series: ReviewKey, id: Int, ref: PageRef): CloseJournal? {
        val exchange = exchanges.value[series.first]
        return decode<CloseJournal>(key(series, "$id-${ref.slot}"))?.takeIf {
            it.version == 5 && it.symbol == series.first && it.step == series.second.millis &&
                it.generation == ref.generation && it.calendar == CmeTradingCalendars.snapshots.value.revision &&
                (exchange == null || it.exchange.isEmpty() || exchange == it.exchange)
        }
    }

    private fun PageRef.times(series: ReviewKey, id: Int): Set<Long> {
        val step = series.second.millis
        return opens.asReversed().asSequence().filter { range ->
            range.start >= 0 && range.end > range.start && (range.end - range.start) % step == 0L &&
                series.block(range.start) == id && series.block(range.end - step) == id
        }.flatMap { range -> (range.end - step downTo range.start step step).asSequence() }
            .take(capacity).toSet()
    }

    suspend fun read(series: ReviewKey): CloseJournal? {
        if (store == null) return null
        return try { pageWriter.withLock {
            val index = index(series) ?: return@withLock null
            val m1 = if (series.second.millis > Timeframe.M1.millis || scope == "rth")
                index(series.first to Timeframe.M1, "eth") else null
            val affected = m1?.parentRevisions(series, scope == "rth").orEmpty()
            val proofs = mutableListOf<CheckedClose>()
            val pending = mutableSetOf<Long>()
            val bad = mutableSetOf<Long>()
            val opens = mutableSetOf<Long>()
            val step = series.second.millis
            for (id in index.pages.keys.sortedDescending()) {
                val ref = index.pages.getValue(id)
                val expected = ref.times(series, id)
                val page = page(series, id, ref)
                if (page == null) {
                    RithmicCacheDiagnostics.trace(series, expected.firstOrNull() ?: 0L, ReviewEvent.CORRUPT,
                        count = expected.size)
                    pending.addAll(expected)
                    bad.addAll(expected)
                    continue
                }
                val recorded = page.opens.toSet()
                pending.addAll(page.pending.filter { it in expected })
                bad.addAll(page.conflicts.filter { it in expected })
                opens.addAll(recorded.intersect(expected))
                bad.addAll(expected - recorded - pending)
                for (p in page.verified) {
                    val start = p.native.timeMs
                    if (start !in expected || start !in recorded) continue
                    val stale = maxOf(m1?.floor ?: 0L, affected[start] ?: 0L) > p.dependencyRevision
                    if (stale || p.revision <= 0 || p.dependencyRevision <= 0 ||
                        p.end != series.closeAt(start, scope == "rth") ||
                        p.end <= start || p.native != p.minutes || !p.native.sane() ||
                        (series.second == Timeframe.M1 && scope == "eth" &&
                            p.source != CloseSource.HISTORY && p.source != CloseSource.TAPE_AND_CLOSE)) bad.add(start)
                    else proofs.add(p)
                }
                if (proofs.size >= capacity && pending.size >= capacity) break
            }
            // A truncated list may still be valid JSON. Compare to both indexes.
            val found = proofs.mapTo(mutableSetOf()) { it.native.timeMs }
            bad.addAll(opens - found)
            pending.addAll(bad)
            CloseJournal(5, series.first, step, proofs.filterNot { it.native.timeMs in bad },
                pending.toList(), bad.toList(), opens.toList())
        } } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    suspend fun write(series: ReviewKey, change: RithmicCloseChecks.Update) {
        if (store == null) return
        val times = change.times + change.pending + change.bad
        if (times.isEmpty()) return
        val step = series.second.millis
        val pending = change.pending.toSet()
        val conflicts = change.bad.toSet()
        val calendar = CmeTradingCalendars.snapshots.value.revision
        pageWriter.withLock {
            val previous = index(series)
            val refs = previous?.pages.orEmpty().toMutableMap()
            val corrections = previous?.corrections.orEmpty().toMutableMap()
            var floor = previous?.floor ?: 0L
            val generation = cacheRevision()
            val blocks = mutableMapOf<Long, Int>()
            for ((id, delta) in times.groupBy { t -> blocks.getOrPut(t / Timeframe.D1.millis) { series.block(t) } }) {
                val ref = refs[id]
                val old = ref?.let { page(series, id, it) }
                val rows = old?.verified.orEmpty().associateByTo(mutableMapOf()) { it.native.timeMs }
                val todo = old?.pending.orEmpty().toMutableSet()
                val bad = old?.conflicts.orEmpty().toMutableSet()
                val invalid = old?.invalidated.orEmpty().toMutableMap()
                if (ref != null) todo.addAll(ref.times(series, id) - rows.keys)
                for (time in delta) {
                    val prior = rows[time]
                    if (time in change.times) {
                        val value = change.values[time]
                        val revision = value?.revision ?: change.revision
                        if (revision <= (invalid[time] ?: 0L) || revision <= (prior?.revision ?: 0L)) continue
                        if (value != null && (!value.supersedes(prior) || !value.native.sane() ||
                                value.native.timeMs != time || value.native != value.minutes)) continue
                        if (scope == "eth" && series.second == Timeframe.M1 && prior != null && value?.native != prior.native)
                            corrections[time] = revision
                        if (value == null) {
                            rows.remove(time)
                            invalid[time] = revision
                        } else {
                            rows[time] = value.copy(end = series.closeAt(time, scope == "rth"),
                                dependencyRevision = value.dependencyRevision.takeIf { it > 0 } ?: revision)
                            invalid.remove(time)
                        }
                        todo.remove(time)
                        bad.remove(time)
                    }
                    if (time in pending) todo.add(time)
                    if (time in conflicts && time !in rows) bad.add(time)
                }
                val all = (rows.keys + todo + bad).sorted().takeLast(capacity)
                val kept = all.toSet()
                val verified = all.mapNotNull { rows[it] }
                val next = CloseJournal(5, series.first, step, verified, all.filter { it in todo },
                    all.filter { it in bad }, verified.map { it.native.timeMs }, generation, calendar,
                    exchanges.value[series.first] ?: old?.exchange.orEmpty(), invalid.filterKeys { it in kept })
                if (old != null && next.copy(generation = old.generation) == old) continue
                val slot = 1 - (ref?.slot ?: 1)
                store.write(key(series, "$id-$slot"), pageFormat.encodeToString(next))
                refs[id] = PageRef(slot, generation, reviewWindows(all, step))
            }
            if (calendar != CmeTradingCalendars.snapshots.value.revision) error("Calendar changed during cache write")
            var count = 0L
            val retained = refs.keys.sortedDescending().takeWhile { id ->
                val keep = count < capacity
                count += refs.getValue(id).opens.sumOf { (it.end - it.start) / step }
                keep
            }.associateWith { refs.getValue(it) }
            if (corrections.size > capacity) {
                for (t in corrections.keys.sorted().take(corrections.size - capacity))
                    floor = maxOf(floor, corrections.remove(t)!!)
            }
            val next = SeriesIndex(series.first, step, scope, retained, corrections, floor)
            if (next != previous) store.write(key(series, "index"), Json.encodeToString(next))
            // Only after the index commits may old data slots be retired.
            for (id in refs.keys - retained.keys)
                for (slot in 0..1) store.write(key(series, "$id-$slot"), "")
        }
    }
}

/** Historical electronic/RTH pages are projections. Never let their contents
 * flow in the opposite direction, into the minute ledger. */
internal class RithmicDerivedPages(store: CandleCacheStore?, identity: String, private val capacity: Int,
                                  private val scope: String = "derived") {
    private val pages = RithmicPages(store, identity, capacity, scope)
    suspend fun save(key: ReviewKey, rows: List<Candle>, at: Long, ticket: Long = cacheRevision()) {
        val values = rows.filter { row ->
            row.sane() && when {
                scope == "rth" -> regularChartBucket(key.first, key.second, row.timeMs) == row.timeMs &&
                    regularBucketEnd(row.timeMs, key.second) <= at
                key.second == Timeframe.D1 -> dayClosed(key.first, row.timeMs, at)
                else -> key.closeAt(row.timeMs) <= at
            }
        }.associate { it.timeMs to CheckedClose(it, it, at, CloseSource.DERIVED, ticket, ticket) }
        if (values.isNotEmpty()) pages.write(key, RithmicCloseChecks.Update(values.keys, values, emptyList(), emptyList()))
    }

    suspend fun history(key: ReviewKey, at: Long): CachedCandleHistory {
        val journal = pages.read(key) ?: return CachedCandleHistory()
        val rows = journal.verified.asSequence().filter { p ->
            p.source == CloseSource.DERIVED && p.checkedAt <= at && p.native.timeMs !in journal.conflicts
        }.map { it.native }.sortedBy { it.timeMs }.toList().takeLast(capacity)
        val coverage = rows.map { CandleHistorySpan(it.timeMs, key.closeAt(it.timeMs, scope == "rth")) }
        return CachedCandleHistory(rows, coverage)
    }
}
