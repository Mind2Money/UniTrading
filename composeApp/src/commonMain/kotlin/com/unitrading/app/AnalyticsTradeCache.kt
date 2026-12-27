package com.unitrading.app

import com.unitrading.broker.ClosedTrade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant

/** Inclusive lower bound shared by both analysis files, independent of the display zone and DST. */
internal fun analyticsCutoffMs(nowMs: Long): Long =
    Instant.fromEpochMilliseconds(nowMs).minus(6, DateTimeUnit.MONTH, TimeZone.UTC).toEpochMilliseconds()

/**
 * Closed trades this device has synchronized, per login and account, for the analytics page: what the broker returned
 * while the app ran with that account selected, kept for six months after the trade closed. It never asks the broker for
 * older history. The trades are stored as plain JSON (`analytics-trades-v1`) in the app's private data folder, not
 * encrypted like the saved logins; forgetting the saved logins clears them all. Disconnecting a saved login keeps its
 * part, as the login comes back at the next start and the broker would not return its older trades again; disconnecting
 * a login that is not saved (Rithmic without "remember") deletes its part. A login that is not saved and is still
 * connected when the app quits leaves its part until the six-month trim.
 */
internal class AnalyticsTradeCache(private val store: SnapshotStore, private val clock: Clock = Clock.System) {
    val history = AnalyticsHistoryStore(store, clock)
    val calendarBindings = CalendarBindings(store)
    private val mutex = Mutex()
    private var loaded = false
    private val mutableRows = MutableStateFlow<Map<String, Map<String, List<ClosedTrade>>>>(emptyMap())
    val rows = mutableRows.asStateFlow()
    private var persisted = mutableRows.value

    /**
     * Every caller trims before publishing and writing the result, including repeat calls in a long-running app.
     * A file that cannot be read counts as empty and is replaced by the next write.
     */
    private suspend fun load(): Map<String, Map<String, List<ClosedTrade>>> {
        if (!loaded) {
            persisted = withContext(Dispatchers.Default) {
                runCatching { store.read(KEY)?.let { Json.decodeFromString<Map<String, Map<String, List<ClosedTrade>>>>(it) } }.getOrNull().orEmpty()
            }
            loaded = true
            return persisted
        }
        return mutableRows.value
    }

    /** Prune both files even if this run never reaches a live login or opens the analytics page. */
    suspend fun prune() {
        mutex.withLock {
            val next = recent(load())
            mutableRows.value = next
            persist(next)
        }
        try { history.load() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Leave an unreadable history file intact. The page can retry and report the failure. */ }
    }

    /**
     * Starts [prune] off the caller's thread, for a start that may never reach the trading screen (the license screen,
     * or the real data folder under `--local-demo`). The job ends when the trim has been written, or its write failed.
     */
    fun pruneInBackground(): Job = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { prune() }

    /** Reconciles the account's cached trades with the broker's snapshot [fresh], as [mergeAnalyticsTrades] does, and stores the result. */
    suspend fun update(broker: String, account: String, fresh: List<ClosedTrade>) = mutex.withLock {
        val current = load()
        val latest = mergeAnalyticsTrades(current[broker]?.get(account).orEmpty(), fresh)
        // The snapshot can reach beyond six months, so the trim runs after reconciliation.
        val next = recent(current + (broker to (current[broker].orEmpty() + (account to latest))))
        mutableRows.value = next
        persist(next)
    }

    /** Deletes the cached trades of [broker], or of every login when it is null. The file is rewritten even when nothing was read from it. */
    suspend fun clear(broker: String? = null) = mutex.withLock {
        history.clear(broker)
        val next = if (broker == null) emptyMap() else recent(load() - broker)
        loaded = true
        mutableRows.value = next
        persist(next, force = true)
    }

    private fun recent(rows: Map<String, Map<String, List<ClosedTrade>>>): Map<String, Map<String, List<ClosedTrade>>> {
        val cutoff = analyticsCutoffMs(clock.now().toEpochMilliseconds())
        return rows.mapValues { (_, accounts) ->
            accounts.mapValues { (_, trades) -> trades.filter { it.closedAtMs >= cutoff } }.filterValues { it.isNotEmpty() }
        }.filterValues { it.isNotEmpty() }
    }

    private suspend fun persist(next: Map<String, Map<String, List<ClosedTrade>>>, force: Boolean = false) {
        if (!force && next == persisted) return
        withContext(Dispatchers.Default + NonCancellable) {
            if (runCatching { store.write(KEY, Json.encodeToString(next)) }.isSuccess) persisted = next
        }
    }

    private companion object { const val KEY = "analytics-trades-v1" }
}

/**
 * The trades to show and to keep for one account, reconciled contract by contract. For a contract the broker's
 * snapshot [fresh] has trades of, the snapshot is authoritative from that contract's earliest close in it on: a cached
 * trade of the contract in that range which the snapshot no longer has was withdrawn or paired again under another id,
 * so it is dropped instead of being counted beside its replacement. A contract the snapshot has no trades of keeps all
 * its cached trades: a broker can leave a whole contract out (Rithmic does when the replay of its fills does not end on
 * the server's position, or when the contract's details are missing), which says nothing about them. Cached trades that
 * closed before their contract's range stay, so a withdrawn trade that was its contract's earliest stays until the
 * six-month trim. A trade in the snapshot replaces the cached one with its id. An empty snapshot (nothing synchronized
 * yet) changes nothing.
 */
internal fun mergeAnalyticsTrades(cached: List<ClosedTrade>, fresh: List<ClosedTrade>): List<ClosedTrade> {
    if (cached.isEmpty()) return fresh
    if (fresh.isEmpty()) return cached
    val covered = fresh.groupBy { it.symbol }.mapValues { (_, trades) -> trades.minOf { it.closedAtMs } }
    val known = cached.associateBy { it.id }
    val merged = cached.filter { trade -> covered[trade.symbol].let { start -> start == null || trade.closedAtMs < start } }
        .associateByTo(linkedMapOf()) { it.id }
    fresh.forEach { trade ->
        val previous = known[trade.id]
        // The broker reports a trade again before its fees are loaded; the same trade keeps the net result cached for it.
        merged[trade.id] = if (previous?.netPnlMicros != null && trade.netPnlMicros == null &&
            previous.closedAtMs == trade.closedAtMs && previous.lotsHundredths == trade.lotsHundredths &&
            previous.symbol == trade.symbol && previous.side == trade.side &&
            previous.entryPrice == trade.entryPrice && previous.exitPrice == trade.exitPrice &&
            (trade.feesMicros == null || previous.feesMicros == trade.feesMicros) &&
            (trade.grossPnlMicros == null || previous.grossPnlMicros == trade.grossPnlMicros)) {
            trade.copy(netPnlMicros = previous.netPnlMicros, grossPnlMicros = trade.grossPnlMicros ?: previous.grossPnlMicros,
                feesMicros = trade.feesMicros ?: previous.feesMicros)
        } else trade
    }
    return merged.values.sortedWith(compareBy(ClosedTrade::closedAtMs, ClosedTrade::id))
}
