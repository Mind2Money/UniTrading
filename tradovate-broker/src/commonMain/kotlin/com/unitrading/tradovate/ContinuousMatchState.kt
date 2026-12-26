package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class MatchPhase {
    NEW, RUNNING, MATCHED, COOLDOWN, NETWORK, PERMISSION, INCOMPLETE, AMBIGUOUS, MANUAL, BOUND
}

internal data class MatchAttempt(
    val phase: MatchPhase = MatchPhase.NEW,
    val route: String? = null,
    val retryAt: Long? = null,
    val recoveries: Int = 0,
    // Only a refusal received from the service counts towards the shared stop.
    val refusedRecovery: Boolean = false,
    // A previously unavailable publication may resolve an unbound fallback attempt once.
    val retryOnPublication: Boolean = false,
)

/** One explicit refresh supersedes an automatic read. Concurrent callers for the
 * same refresh share completion. A waiter's cancellation never cancels its owner. */
internal class MatchFlights<K, V> {
    private val lock = Mutex()
    private val flights = mutableMapOf<K, CompletableDeferred<V>>()

    suspend fun read(key: K, fetch: suspend () -> V): V {
        val mine = CompletableDeferred<V>()
        val flight = lock.withLock { flights.getOrPut(key) { mine } }
        if (flight !== mine) return flight.await()
        try {
            return fetch().also { mine.complete(it) }
        } catch (failure: Throwable) {
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            withContext(NonCancellable) {
                lock.withLock { if (flights[key] === mine) flights.remove(key) }
            }
        }
    }
}

internal data class DailyReadKey(
    val socket: TradovateSocket, val symbol: String, val session: CompletedSession, val generation: Long,
)

/** A short, memory-only cache for an interrupted match, never proof of a route.
 * A recovery must still get the reference day and recheck the selected contract.
 * The calendar tail, manual refresh and a new socket always use fresh evidence. */
internal class DailyMatchCache {
    private val rows = linkedMapOf<DailyReadKey, Pair<Long, DailyFingerprint>>()
    fun get(key: DailyReadKey, now: Long, elapsed: Long): DailyFingerprint? {
        rows.entries.removeAll { (k, v) -> now !in k.session.end until k.session.validUntil || elapsed - v.first !in 0..30_000 }
        return rows[key]?.second
    }
    fun put(key: DailyReadKey, elapsed: Long, value: DailyFingerprint) {
        if (key.session.refreshCompletedVolume || key.symbol.startsWith("@")) return
        rows[key] = elapsed to value
        if (rows.size > 128) rows.remove(rows.keys.first())
    }
    fun clear() = rows.clear()
}
