package com.unitrading.tradovate

import kotlinx.serialization.json.JsonObject
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe

/** Select the first three unexpired broker-listed maturities, ordered by expiration. */
internal fun nearestThreeMaturities(rows: List<JsonObject>, productId: Long, now: Long): List<JsonObject> =
    unexpiredMaturities(rows, productId, now).take(3)

internal fun unexpiredMaturities(rows: List<JsonObject>, productId: Long, now: Long): List<JsonObject> {
    require(rows.all { it.long("productId") == productId }) { "月份所属品种不一致" }
    val dated = rows.map { row ->
        val id = requireNotNull(row.long("id")) { "月份标识缺失" }
        val end = requireNotNull(row.str("expirationDate")?.let(::timestamp)) { "月份到期时间缺失" }
        Triple(end, id, row)
    }
    require(dated.map { it.second }.distinct().size == dated.size) { "月份重复" }
    val active = dated.filter { it.first > now }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
    require(active.isNotEmpty()) { "没有可用月份" }
    return active
}

// Give the server a short interval after a bucket boundary to finish publishing its historical bar.
internal const val CONTINUOUS_CLOSE_GRACE_MS = 2_000L

internal data class ContinuousCloseWindow(val end: Long, val rollover: Boolean) {
    val frame: Timeframe get() = Timeframe.M5
    val count: Int get() = if (rollover) 5 else 2
    val start: Long get() = end - count * frame.millis
    val times: List<Long> get() = List(count) { start + it * frame.millis }
    val requiredCloses: Int get() = if (rollover) 3 else 1
}

internal fun continuousCloseWindow(now: Long, rollover: Boolean): ContinuousCloseWindow {
    val millis = Timeframe.M5.millis
    val end = ((now - CONTINUOUS_CLOSE_GRACE_MS) / millis) * millis
    return ContinuousCloseWindow(end, rollover)
}

internal data class ContinuousCloseMatch(val month: String?, val rollover: Boolean)

internal fun matchContinuousCloses(window: ContinuousCloseWindow, continuous: List<Candle>,
    dated: Map<String, List<Candle>>, previousMonth: String? = null): ContinuousCloseMatch {
    val timestamps = window.times
    val reference = continuous.associateBy(Candle::timeMs)
    val prices = timestamps.map { reference[it]?.close?.takeIf { close -> close > 0 } }
    val available = prices.indices.filter { prices[it] != null }
    if (available.size < window.requiredCloses) return ContinuousCloseMatch(null, false)
    val candidates = dated.mapValues { (_, candles) ->
        val byTime = candles.associateBy(Candle::timeMs)
        timestamps.map { byTime[it]?.close?.takeIf { close -> close > 0 } }
    }
    if (window.rollover) {
        val match = candidates.filterValues { values ->
            available.count { index -> values[index] == prices[index] } >= window.requiredCloses
        }.keys.singleOrNull()
        return ContinuousCloseMatch(match, match != null && previousMonth != null && match != previousMonth)
    }
    fun unique(indices: List<Int>): String? {
        // A missing price can still match. Only an observed difference rules out that month.
        val possible = candidates.filterValues { values -> indices.all { values[it] == null || values[it] == prices[it] } }
        val (name, values) = possible.entries.singleOrNull() ?: return null
        return name.takeIf { indices.all { values[it] != null } }
    }
    val fullMatch = unique(available)
    val singleMatches = available.mapNotNull { unique(listOf(it)) }.distinct()
    val singleMatch = singleMatches.singleOrNull()
    // A second close that only matches other months is evidence against the single match.
    val conflictingCloses = singleMatches.size > 1 || singleMatch != null && available.any { index ->
        candidates.getValue(singleMatch)[index] != prices[index] && candidates.values.any { it[index] == prices[index] }
    }
    val month = fullMatch ?: singleMatch.takeIf { !conflictingCloses }
    val conflictingMonth = previousMonth != null && if (month != null) {
        month != previousMonth
    } else {
        candidates[previousMonth]?.let { values ->
            available.any { values[it] != null && values[it] != prices[it] }
        } == true
    }
    return ContinuousCloseMatch(month, conflictingMonth || conflictingCloses)
}

/** Closed-session matching is display-only; never accepts missing, different-day or tied prices. */
internal fun matchCompletedCloses(day: Long, continuous: List<Candle>, dated: Map<String, List<Candle>>): String? {
    val time = dailyBarTimestamp(day)
    fun close(bars: List<Candle>): Long? = bars.singleOrNull { it.timeMs == time }?.close?.takeIf { it > 0 }
    val reference = close(continuous) ?: return null
    if (dated.isEmpty() || dated.size > 3) return null
    val prices = dated.mapValues { (_, bars) -> close(bars) ?: return null }
    return prices.filterValues { it == reference }.keys.singleOrNull()
}

internal fun usesContinuousPriceMatching(symbol: String): Boolean = symbol.startsWith("@")
