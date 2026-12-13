package com.unitrading.tradovate

import kotlinx.serialization.json.JsonObject
import com.unitrading.broker.Candle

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
