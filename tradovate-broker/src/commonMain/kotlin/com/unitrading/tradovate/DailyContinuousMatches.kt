package com.unitrading.tradovate

import kotlinx.coroutines.CancellationException
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Beijing 08:00 is UTC midnight, independent of daylight saving and device time zone. */
internal fun matchingDay(timeMs: Long): String =
    Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(TimeZone.UTC).date.toString()

@Serializable
internal data class DailyContinuousMatch(
    val productId: Long, val contractId: Long, val contract: String, val expiry: Long, val matchedAt: Long,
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

    fun get(symbol: String, productId: Long, now: Long): DailyContinuousMatch? {
        val item = matches[symbol] ?: return null
        val pattern = Regex(Regex.escape(symbol.removePrefix("@")) + "[FGHJKMNQUVXZ][0-9]{1,4}")
        return item.takeIf { symbol.startsWith("@") && item.productId == productId && item.contractId > 0 &&
            item.contract.matches(pattern) && item.matchedAt in 0..now && now < item.expiry &&
            matchingDay(item.matchedAt) == matchingDay(now) }
    }

    fun put(symbol: String, value: DailyContinuousMatch) { matches[symbol] = value }
    fun remove(symbol: String) { matches.remove(symbol) }
    fun snapshot(): String = Json.encodeToString(MatchSnapshot(matches = matches.toMap()))
    suspend fun save(snapshot: String) {
        try { store?.write(key, snapshot) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* A failed cache write falls back to a fresh match next time. */ }
    }
}
