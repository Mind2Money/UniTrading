package com.unitrading.broker

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class SavedRangeHistory(val version: Int = 1, val candles: List<RangeCandle>)

/** Broker-native Range bars have their own keys: never put them in a time-candle cache. */
class RangeHistoryCache(private val store: CandleCacheStore?, private val namespace: String, private val capacity: Int) {
    init { require(capacity > 0) }
    private fun key(series: RangeSeries): String {
        val symbol = series.symbol.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return "range-candles-v1-$namespace-$symbol-${series.ticks}"
    }

    /** Same-time fallback keys are rejected: they cannot safely identify bars across replays. */
    private fun valid(bars: List<RangeCandle>, now: Long): Boolean {
        if (!rangeReplayKeysSafe(bars)) return false
        val keys = HashSet<String>(bars.size)
        var lastTime = Long.MIN_VALUE
        for (bar in bars) {
            if (!bar.valid() || bar.timeMs !in 0..now || bar.timeMs < lastTime ||
                !keys.add(bar.key)) return false
            lastTime = bar.timeMs
        }
        return true
    }

    suspend fun read(series: RangeSeries, now: Long): List<RangeCandle> = try {
        val saved = store?.read(key(series))?.let { Json.decodeFromString<SavedRangeHistory>(it) }
        if (saved?.version == 1 && valid(saved.candles, now)) saved.candles.takeLast(capacity) else emptyList()
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { emptyList() }

    /** Caller supplies complete, confirmed history; forming bars and partial replays stay out. */
    suspend fun writeVerified(series: RangeSeries, bars: List<RangeCandle>, now: Long) {
        if (bars.isEmpty() || rangeHasFallbackKeys(bars) && bars.size < 2 || !valid(bars, now)) return
        val bounded = bars.takeLast(capacity)
        store?.update(key(series)) { text ->
            val previous = try { text?.let { Json.decodeFromString<SavedRangeHistory>(it) } } catch (_: Exception) { null }
            val last = previous?.takeIf { it.version == 1 && valid(it.candles, now) }?.candles?.lastOrNull()
            if (last != null && (last.timeMs > bounded.last().timeMs ||
                    last.timeMs == bounded.last().timeMs && last.key != bounded.last().key && bounded.none { it.key == last.key })) null
            else Json.encodeToString(SavedRangeHistory(candles = bounded))
        }
    }
}

/** Fallback keys are reusable only when each bar has a distinct millisecond timestamp. */
fun rangeReplayKeysSafe(bars: List<RangeCandle>): Boolean {
    var fallback = false
    val keys = HashSet<String>(bars.size)
    for (bar in bars) {
        if (!keys.add(bar.key)) return false
        when {
            bar.key.startsWith("seq:") || bar.key.startsWith("id:") -> Unit
            bar.key.startsWith("time:") && bar.key.endsWith(":1") -> fallback = true
            bar.key.startsWith("bar:") && ":duplicate:" !in bar.key -> fallback = true
            else -> return false
        }
    }
    return !fallback || bars.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs }
}

fun rangeHasFallbackKeys(bars: List<RangeCandle>) = bars.any { it.key.startsWith("time:") || it.key.startsWith("bar:") }

/** Merge broker-ordered ranges by stable IDs; later snapshots replace the same candle. */
fun mergeRangeCandles(older: List<RangeCandle>, newer: List<RangeCandle>, capacity: Int): List<RangeCandle> {
    val merged = LinkedHashMap<String, RangeCandle>()
    older.forEach { merged[it.key] = it }
    newer.forEach { merged[it.key] = it }
    return merged.values.sortedBy { it.timeMs }.takeLast(capacity)
}
