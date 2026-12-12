package com.unitrading.broker

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Non-secret market data; implementations should replace each value atomically. */
interface CandleCacheStore {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String)
    suspend fun tail(key: String, limit: Int): String? = read(key)?.takeLast(limit)
    suspend fun keys(prefix: String): List<String> = emptyList()
    suspend fun delete(key: String) {}
    suspend fun update(key: String, transform: (String?) -> String?) {
        transform(read(key))?.let { write(key, it) }
    }
    suspend fun readSnapshot(key: String, priceDecimals: Int? = null): CandleCacheSnapshot? = decodeCandleCacheSnapshot(read(key))
    suspend fun writeSnapshot(key: String, value: CandleCacheSnapshot) = write(key, Json.encodeToString(value))
    suspend fun updateSnapshot(key: String, transform: (CandleCacheSnapshot?) -> CandleCacheSnapshot?) {
        update(key) { text -> transform(decodeCandleCacheSnapshot(text))?.let { Json.encodeToString(it) } }
    }
    /** A fresh writer may follow an explicit chart-cache reset. Stores without reset fencing share themselves. */
    suspend fun newSession(): CandleCacheStore = this
}

@Serializable
data class CandleHistorySpan(val start: Long, val end: Long)

data class CachedCandleHistory(val candles: List<Candle> = emptyList(), val coverage: List<CandleHistorySpan> = emptyList(),
    val sourceRevision: Long = 0, val removedBarTimes: Set<Long> = emptySet())

@Serializable
data class CandleCacheSnapshot(
    val version: Int = 1,
    val candles: List<Candle>,
    // null is the original, single chart snapshot format.
    val coverage: List<CandleHistorySpan>? = null,
    val priceDecimals: Int? = null,
    val provenance: String? = null,
    val sourceRevision: Long = 0,
    val removedBarTimes: Set<Long> = emptySet(),
    val contentStamp: String? = null,
)

private fun decodeCandleCacheSnapshot(text: String?): CandleCacheSnapshot? =
    try { text?.let { Json.decodeFromString<CandleCacheSnapshot>(it) } } catch (_: IllegalArgumentException) { null }

fun joinedHistorySpans(spans: List<CandleHistorySpan>): List<CandleHistorySpan> {
    val result = mutableListOf<CandleHistorySpan>()
    for (span in spans.sortedBy { it.start }) {
        val last = result.lastOrNull()
        if (last != null && last.end >= span.start) result[result.lastIndex] = last.copy(end = maxOf(last.end, span.end))
        else result.add(span)
    }
    return result
}

/** One bounded on-disk series for charts and replay. Separate verified ranges must never be joined across a gap. */
class CandleCache(private val store: CandleCacheStore?, private val namespace: String, private val maxBars: Int = 2500,
    private val priceDecimals: Int? = null, private val provenance: String? = null,
    private val requireExplicitCoverage: Boolean = false, private val allowNonPositivePrices: Boolean = false,
    private val stampContent: Boolean = false) {
    fun storageKey(series: Pair<String, Timeframe>): String =
        "candles-v1-$namespace-${series.first.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }}-${series.second.id}"

    private fun decode(saved: CandleCacheSnapshot?, frame: Timeframe, now: Long): CachedCandleHistory {
        if (saved == null) return CachedCandleHistory()
        if (saved.version != 1 || !validBars(saved.candles, now, allowNonPositivePrices) ||
            (provenance != null && saved.provenance != provenance) ||
            (requireExplicitCoverage && saved.coverage == null) ||
            (stampContent && saved.contentStamp != null && saved.contentStamp != candleContentStamp(saved))) return CachedCandleHistory()
        val bars = saved.candles.takeLast(maxBars)
        val oldest = bars.firstOrNull()?.timeMs
        val spans = saved.coverage ?: oldest?.let { listOf(CandleHistorySpan(it, candleEnd(bars.last().timeMs, frame))) }.orEmpty()
        val retained = spans.mapNotNull { span ->
            val from = if (saved.candles.size > maxBars && oldest != null) maxOf(span.start, oldest) else span.start
            if (from in 0 until span.end && span.end <= candleEnd(now, frame)) CandleHistorySpan(from, span.end) else null
        }
        val removed = saved.removedBarTimes.filterTo(mutableSetOf()) { time ->
            retained.any { time in it.start until it.end }
        }
        return CachedCandleHistory(bars, retained, saved.sourceRevision, removed)
    }

    suspend fun history(series: Pair<String, Timeframe>, now: Long): CachedCandleHistory = try {
        decode(store?.readSnapshot(storageKey(series), priceDecimals), series.second, now)
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { CachedCandleHistory() }

    /** Charts subscribe using only a single connected span, as their incremental fetch starts at its last candle. */
    suspend fun read(series: Pair<String, Timeframe>, now: Long): List<Candle> {
        val history = history(series, now)
        val last = history.candles.lastOrNull()?.timeMs ?: return emptyList()
        val span = history.coverage.lastOrNull { last in it.start until it.end } ?: return emptyList()
        return history.candles.subList(lowerBound(history.candles, span.start), history.candles.size)
    }

    suspend fun write(series: Pair<String, Timeframe>, candles: List<Candle>) {
        store?.writeSnapshot(storageKey(series), CandleCacheSnapshot(candles = candles, priceDecimals = priceDecimals))
    }

    suspend fun saveChart(series: Pair<String, Timeframe>, bars: List<Candle>, now: Long) {
        val first = bars.firstOrNull() ?: return
        merge(series, bars, listOf(CandleHistorySpan(first.timeMs, candleEnd(bars.last().timeMs, series.second))), now)
    }

    suspend fun saveRange(series: Pair<String, Timeframe>, bars: List<Candle>, span: CandleHistorySpan, now: Long) =
        merge(series, bars, listOf(span), now)

    /** Archive disjoint confirmed intervals together without claiming coverage between them. */
    suspend fun saveRanges(series: Pair<String, Timeframe>, bars: List<Candle>, spans: List<CandleHistorySpan>, now: Long) =
        merge(series, bars, spans, now)

    suspend fun saveVerifiedRanges(series: Pair<String, Timeframe>, bars: List<Candle>, spans: List<CandleHistorySpan>,
        removedBarTimes: Set<Long>, now: Long): CachedCandleHistory? =
        merge(series, bars, spans, now, authoritative = true, removed = removedBarTimes)

    /** Persist the configured limit and discard coverage for candles removed from the oldest edge. */
    suspend fun trim(series: Pair<String, Timeframe>, now: Long) {
        store?.updateSnapshot(storageKey(series)) { snapshot ->
            if (snapshot == null || snapshot.candles.size <= maxBars) return@updateSnapshot null
            val saved = decode(snapshot, series.second, now)
            if (saved.candles.isEmpty()) null
            else snapshot.copy(candles = saved.candles, coverage = saved.coverage, removedBarTimes = saved.removedBarTimes).stamped()
        }
    }

    private suspend fun merge(series: Pair<String, Timeframe>, bars: List<Candle>, spans: List<CandleHistorySpan>, now: Long,
        authoritative: Boolean = false, removed: Set<Long> = emptySet()): CachedCandleHistory? {
        if (bars.isEmpty() && removed.isEmpty() || !validBars(bars, now, allowNonPositivePrices)) return null
        var result: CachedCandleHistory? = null
        store?.updateSnapshot(storageKey(series)) { snapshot ->
            val saved = try { decode(snapshot, series.second, now) } catch (_: Exception) { CachedCandleHistory() }
            result = saved
            val former = if (removed.isEmpty()) saved.candles else saved.candles.filterNot { it.timeMs in removed }
            val incoming = if (!authoritative && saved.removedBarTimes.isNotEmpty())
                bars.filterNot { it.timeMs in saved.removedBarTimes } else bars
            if (incoming.isEmpty() && removed.isEmpty()) return@updateSnapshot null
            if (incoming.isNotEmpty() && former.size >= maxBars && incoming.last().timeMs < former.first().timeMs)
                return@updateSnapshot null
            val merged = mergeCandleHistory(former, incoming, maxBars)
            val oldest = merged.firstOrNull()?.timeMs
            val truncated = oldest != null && merged.size == maxBars &&
                (former.firstOrNull()?.timeMs?.let { it < oldest } == true || incoming.firstOrNull()?.timeMs?.let { it < oldest } == true)
            val coverage = joinedHistorySpans(saved.coverage + spans).mapNotNull {
                val start = if (truncated) maxOf(it.start, requireNotNull(oldest)) else it.start
                if (start < it.end) CandleHistorySpan(start, it.end) else null
            }
            val knownRemovals = when {
                !authoritative -> saved.removedBarTimes
                saved.removedBarTimes.isEmpty() -> removed
                else -> saved.removedBarTimes.filterTo(mutableSetOf()) { time ->
                    incoming.getOrNull(lowerBound(incoming, time))?.timeMs != time
                } + removed
            }
            val boundedRemovals = if (knownRemovals.size <= maxBars) knownRemovals
                else knownRemovals.sortedDescending().take(maxBars)
            val retainedRemovals = boundedRemovals.filterTo(mutableSetOf()) { time -> coverage.any { time in it.start until it.end } }
            if (provenance != null && merged == saved.candles && coverage == saved.coverage && retainedRemovals == saved.removedBarTimes)
                return@updateSnapshot null
            val revision = if (provenance == null) 0L else saved.sourceRevision + 1L
            result = CachedCandleHistory(merged, coverage, revision, retainedRemovals)
            CandleCacheSnapshot(candles = merged, coverage = coverage, priceDecimals = priceDecimals ?: snapshot?.priceDecimals,
                provenance = provenance, sourceRevision = revision, removedBarTimes = retainedRemovals).stamped()
        }
        return result
    }

    private fun CandleCacheSnapshot.stamped() = if (stampContent) copy(contentStamp = candleContentStamp(this)) else this
}

private fun candleContentStamp(value: CandleCacheSnapshot): String {
    var hash = 14695981039346656037UL
    fun add(number: Long) { hash = (hash xor number.toULong()) * 1099511628211UL }
    add(value.sourceRevision)
    add(value.provenance?.hashCode()?.toLong() ?: 0)
    for (bar in value.candles) {
        add(bar.timeMs); add(bar.open); add(bar.high); add(bar.low); add(bar.close); add(bar.volume ?: -1)
    }
    for (range in value.coverage.orEmpty()) { add(range.start); add(range.end) }
    value.removedBarTimes.sorted().forEach(::add)
    return hash.toString(16)
}

private fun candleEnd(time: Long, frame: Timeframe): Long =
    time + minOf(frame.millis, Long.MAX_VALUE - time)

private fun validBars(bars: List<Candle>, now: Long, allowNonPositivePrices: Boolean): Boolean = bars.indices.all { i ->
    val bar = bars[i]
    bar.timeMs in 0..now && (allowNonPositivePrices || bar.low > 0) && bar.high >= maxOf(bar.open, bar.close) &&
        bar.low <= minOf(bar.open, bar.close) && bar.volume?.let { it < 0 } != true &&
        (i == 0 || bars[i - 1].timeMs < bar.timeMs)
}

fun lowerBound(bars: List<Candle>, timestamp: Long): Int =
    bars.binarySearch { it.timeMs.compareTo(timestamp) }.let { if (it < 0) -it - 1 else it }

/** Inputs are sorted and unique. A newer read wins at the same time. */
fun mergeCandleHistory(older: List<Candle>, newer: List<Candle>, maxBars: Int = Int.MAX_VALUE): List<Candle> {
    if (older.isEmpty()) return newer.takeLast(maxBars)
    if (newer.isEmpty()) return older.takeLast(maxBars)
    val result = ArrayList<Candle>(minOf(maxBars.toLong(), older.size.toLong() + newer.size).toInt())
    var i = older.lastIndex
    var j = newer.lastIndex
    while ((i >= 0 || j >= 0) && result.size < maxBars) {
        result.add(when {
            i < 0 -> newer[j--]
            j < 0 || older[i].timeMs > newer[j].timeMs -> older[i--]
            older[i].timeMs < newer[j].timeMs -> newer[j--]
            else -> { i--; newer[j--] }
        })
    }
    result.reverse()
    return result
}
