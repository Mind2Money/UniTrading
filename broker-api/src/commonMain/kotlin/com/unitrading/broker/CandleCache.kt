package com.unitrading.broker

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Non-secret market data; implementations should replace each value atomically. */
interface CandleCacheStore {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String)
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
    val sourceRevision: Long = 0)

@Serializable
data class CandleCacheSnapshot(
    val version: Int = 1,
    val candles: List<Candle>,
    // null is the original, single chart snapshot format.
    val coverage: List<CandleHistorySpan>? = null,
    val priceDecimals: Int? = null,
    val provenance: String? = null,
    val sourceRevision: Long = 0,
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
    private val requireExplicitCoverage: Boolean = false) {
    private fun key(series: Pair<String, Timeframe>): String =
        "candles-v1-$namespace-${series.first.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }}-${series.second.id}"

    private fun decode(saved: CandleCacheSnapshot?, frame: Timeframe, now: Long): CachedCandleHistory {
        if (saved == null) return CachedCandleHistory()
        if (saved.version != 1 || !validBars(saved.candles, now) ||
            (provenance != null && saved.provenance != provenance) ||
            (requireExplicitCoverage && saved.coverage == null)) return CachedCandleHistory()
        val bars = saved.candles.takeLast(maxBars)
        val oldest = bars.firstOrNull()?.timeMs ?: return CachedCandleHistory()
        val last = bars.last().timeMs
        val spans = saved.coverage ?: listOf(CandleHistorySpan(oldest, candleEnd(last, frame)))
        val retained = spans.mapNotNull { span ->
            val from = if (saved.candles.size > maxBars) maxOf(span.start, oldest) else span.start
            if (from in 0 until span.end && span.end <= candleEnd(now, frame)) CandleHistorySpan(from, span.end) else null
        }
        return CachedCandleHistory(bars, retained, saved.sourceRevision)
    }

    suspend fun history(series: Pair<String, Timeframe>, now: Long): CachedCandleHistory = try {
        decode(store?.readSnapshot(key(series), priceDecimals), series.second, now)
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
        store?.writeSnapshot(key(series), CandleCacheSnapshot(candles = candles, priceDecimals = priceDecimals))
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

    /** Persist the configured limit and discard coverage for candles removed from the oldest edge. */
    suspend fun trim(series: Pair<String, Timeframe>, now: Long) {
        store?.updateSnapshot(key(series)) { snapshot ->
            if (snapshot == null || snapshot.candles.size <= maxBars) return@updateSnapshot null
            val saved = decode(snapshot, series.second, now)
            if (saved.candles.isEmpty()) null
            else snapshot.copy(candles = saved.candles, coverage = saved.coverage)
        }
    }

    private suspend fun merge(series: Pair<String, Timeframe>, bars: List<Candle>, spans: List<CandleHistorySpan>, now: Long): CachedCandleHistory? {
        if (bars.isEmpty() || !validBars(bars, now)) return null
        var result: CachedCandleHistory? = null
        store?.updateSnapshot(key(series)) { snapshot ->
            val saved = try { decode(snapshot, series.second, now) } catch (_: Exception) { CachedCandleHistory() }
            result = saved
            if (saved.candles.size >= maxBars && bars.last().timeMs < saved.candles.first().timeMs) return@updateSnapshot null
            val merged = mergeCandleHistory(saved.candles, bars, maxBars)
            val truncated = lowerBound(saved.candles, merged.first().timeMs) > 0 || bars.first().timeMs < merged.first().timeMs
            val coverage = joinedHistorySpans(saved.coverage + spans).mapNotNull {
                val start = if (truncated) maxOf(it.start, merged.first().timeMs) else it.start
                if (start < it.end) CandleHistorySpan(start, it.end) else null
            }
            if (provenance != null && merged == saved.candles && coverage == saved.coverage) return@updateSnapshot null
            val revision = if (provenance == null) 0L else saved.sourceRevision + 1L
            result = CachedCandleHistory(merged, coverage, revision)
            CandleCacheSnapshot(candles = merged, coverage = coverage, priceDecimals = priceDecimals ?: snapshot?.priceDecimals,
                provenance = provenance, sourceRevision = revision)
        }
        return result
    }
}

private fun candleEnd(time: Long, frame: Timeframe): Long =
    time + minOf(frame.millis, Long.MAX_VALUE - time)

private fun validBars(bars: List<Candle>, now: Long): Boolean = bars.indices.all { i ->
    val bar = bars[i]
    bar.timeMs in 0..now && bar.low > 0 && bar.high >= maxOf(bar.open, bar.close) &&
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
