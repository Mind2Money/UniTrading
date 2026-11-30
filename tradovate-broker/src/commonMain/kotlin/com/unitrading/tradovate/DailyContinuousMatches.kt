package com.unitrading.tradovate

import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Beijing 08:00 is UTC midnight, independent of daylight saving and device time zone. */
internal fun matchingDay(timeMs: Long): String =
    Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(TimeZone.UTC).date.toString()

/** Start of the latest regular CME Globex trading week, in exchange time. */
internal fun latestWeeklyOpen(timeMs: Long): Long {
    val zone = TimeZone.of("America/Chicago")
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone)
    val daysSinceSunday = (local.date.dayOfWeek.ordinal + 1) % 7
    var sunday = local.date.plus(-daysSinceSunday, DateTimeUnit.DAY)
    if (daysSinceSunday == 0 && local.hour < 17) sunday = sunday.plus(-7, DateTimeUnit.DAY)
    return LocalDateTime(sunday, LocalTime(17, 0)).toInstant(zone).toEpochMilliseconds()
}

@Serializable
internal data class DailyContinuousMatch(
    val productId: Long, val contractId: Long, val contract: String, val expiry: Long, val matchedAt: Long,
    val liveConfirmed: Boolean = true,
)

@Serializable
private data class MatchSnapshot(val version: Int = 1, val matches: Map<String, DailyContinuousMatch> = emptyMap())

/** Accessed under the broker state lock after loading. */
internal class DailyContinuousMatches(private val store: CandleCacheStore?, private val key: String) {
    private val matches = mutableMapOf<String, DailyContinuousMatch>()
    private var loaded = false

    suspend fun load() {
        if (loaded) return
        loaded = true
        try {
            val data = store?.read(key)?.let { Json.decodeFromString<MatchSnapshot>(it) } ?: return
            if (data.version == 1) matches.putAll(data.matches)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { matches.clear() }
    }

    fun samePeriod(symbol: String, productId: Long, now: Long): DailyContinuousMatch? {
        val item = matches[symbol] ?: return null
        val pattern = Regex(Regex.escape(symbol.removePrefix("@")) + "[FGHJKMNQUVXZ][0-9]{1,4}")
        return item.takeIf { symbol.startsWith("@") && item.productId == productId && item.contractId > 0 &&
            item.contract.matches(pattern) && item.matchedAt in 0..now &&
            matchingDay(item.matchedAt) == matchingDay(now) && item.matchedAt >= latestWeeklyOpen(now) }
    }

    fun get(symbol: String, productId: Long, now: Long): DailyContinuousMatch? =
        samePeriod(symbol, productId, now)?.takeIf { now < it.expiry }

    fun hasMatches(): Boolean = matches.isNotEmpty()
    fun put(symbol: String, value: DailyContinuousMatch) { matches[symbol] = value }
    fun remove(symbol: String) { matches.remove(symbol) }
    fun snapshot(): String = Json.encodeToString(MatchSnapshot(matches = matches.toMap()))
    suspend fun save(snapshot: String) {
        try { store?.write(key, snapshot) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* A failed cache write falls back to a fresh match next time. */ }
    }
}
