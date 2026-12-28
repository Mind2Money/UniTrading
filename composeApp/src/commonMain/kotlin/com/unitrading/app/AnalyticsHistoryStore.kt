package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

@Serializable
internal data class HistoryCheck(
    val symbol: String?, val fromMs: Long, val untilMs: Long, val checkedMs: Long,
    val pages: Int, val pagesComplete: Boolean, val gap: HistoryGap?, val fills: Int,
    val query: HistoryQuery? = null, // Older caches have coverage but no selection identity.
) {
    fun coversContract(contract: String?) = symbol == null || symbol == contract
    val complete get() = pagesComplete && pages > 0 && gap == null && fromMs < untilMs
    fun intersects(range: HistoryRange) = untilMs > range.fromMs && fromMs < range.untilMs
}

@Serializable
internal data class HistoryBook(
    val checks: List<HistoryCheck> = emptyList(),
    val trades: List<ClosedTrade> = emptyList(),
    val executions: List<Execution> = emptyList(),
) {
    /** Subtract only positively established coverage, including adjacent completed pages. */
    fun missing(symbol: String?, range: HistoryRange): List<HistoryRange> {
        val result = mutableListOf<HistoryRange>()
        var cursor = range.fromMs
        for (check in checks.filter { it.complete && it.coversContract(symbol) && it.intersects(range) }.sortedBy { it.fromMs }) {
            if (check.fromMs > cursor) result += HistoryRange(cursor, check.fromMs)
            cursor = maxOf(cursor, check.untilMs)
            if (cursor >= range.untilMs) break
        }
        if (cursor < range.untilMs) result += HistoryRange(cursor, range.untilMs)
        return result
    }
    // Only verified coverage can be reused by arbitrary overlapping selections.
    fun hasEvidence(symbol: String?, window: HistoryRange) = checks.any {
        val target = it.query?.target
        it.coversContract(symbol) && it.intersects(window) && (it.complete ||
            target == window || target == null && it.fromMs >= window.fromMs && it.untilMs <= window.untilMs)
    }

    fun last(query: HistoryQuery) = checks.lastOrNull { it.query == query }

    fun retryAt(query: HistoryQuery, nowMs: Long): Long {
        // TDV's current day and month buttons can trigger exactly the same read. Share
        // that cooldown, never the other selection's result, page count or error.
        val previous = checks.lastOrNull {
            if (it.checkedMs > nowMs) return@lastOrNull false
            val prior = it.query ?: return@lastOrNull false
            prior == query || (query.sessionStartMs != null && query.sessionStartMs == prior.sessionStartMs &&
                prior.symbol == query.symbol && prior.fromMs == query.fromMs &&
                minOf(prior.target.untilMs, it.checkedMs) == minOf(query.target.untilMs, it.checkedMs))
        } ?: return 0L
        if (previous.complete && query.target.untilMs <= previous.checkedMs) return 0L
        return previous.checkedMs + if (previous.gap == HistoryGap.RATE_LIMIT) 60_000L else 30_000L
    }
}

internal enum class HistoryResult { SAVED, BUSY, COOLDOWN, COVERED, FAILED, STALE, EMPTY, EXPIRED, ARCHIVED }

private data class PairKey(val symbol: String, val a: String, val b: String)
private fun ClosedTrade.pairKey(): PairKey? {
    val pair = evidence ?: return null
    val a = pair.first.id
    val b = pair.second.id
    if (a.isBlank() || b.isBlank()) return null
    return PairKey(symbol, minOf(a, b), maxOf(a, b))
}

private data class AllocationKey(val symbol: String, val id: String)
private fun Execution.fillKey() = AllocationKey(symbol, id)
internal fun Execution.sameFill(other: Execution) =
    orderId == other.orderId && side == other.side && timeMs == other.timeMs &&
        price == other.price && lotsHundredths == other.lotsHundredths &&
        (tradingDay == null || other.tradingDay == null || tradingDay == other.tradingDay)

internal class HistoryMerge(val rows: List<ClosedTrade>, val conflicts: Int)

/** Repeated windows and statements are additive only. Original snapshots have priority over supplements.
 * An incomplete query may add a fee to an identical broker pair, never silently rewrite known economics. */
internal fun mergeHistory(base: List<ClosedTrade>, extra: List<ClosedTrade>): HistoryMerge {
    if (extra.isEmpty()) return HistoryMerge(base, 0)
    val rows = base.toMutableList()
    val ids = mutableMapOf<Pair<String, String>, Int>()
    val pairs = mutableMapOf<PairKey, Int>()
    val allocated = mutableMapOf<AllocationKey, Long>()
    val originals = mutableMapOf<AllocationKey, Execution>()
    var conflicts = 0
    fun index(i: Int, row: ClosedTrade) {
        ids[row.symbol to row.id] = i
        row.pairKey()?.let { pairs[it] = i }
        val legs = row.evidence ?: return
        for (leg in listOf(legs.first, legs.second)) {
            val key = leg.fillKey()
            originals[key] = leg
            allocated[key] = runCatching { checkedAdd(allocated[key] ?: 0, row.lotsHundredths) }.getOrDefault(Long.MAX_VALUE)
        }
    }
    base.forEachIndexed(::index)
    for (item in extra) {
        val key = item.pairKey()
        val pair = item.evidence
        if (key == null || pair == null || key.a == key.b || item.lotsHundredths <= 0 ||
            pair.first.symbol != item.symbol || pair.second.symbol != item.symbol ||
            pair.first.side == pair.second.side || pair.first.orderId.isBlank() || pair.second.orderId.isBlank()) {
            conflicts++
            continue
        }
        val byId = ids[item.symbol to item.id]
        val byPair = pairs[key]
        val slot = byId ?: byPair
        if (slot != null) {
            val old = rows[slot]
            val compatible = (byPair == null || byPair == slot) && (old.pairKey() == null || old.pairKey() == key) &&
                old.side == item.side && old.lotsHundredths == item.lotsHundredths &&
                old.openedAtMs == item.openedAtMs && old.closedAtMs == item.closedAtMs &&
                old.entryPrice == item.entryPrice && old.exitPrice == item.exitPrice &&
                (old.netPnlMicros == null || item.netPnlMicros == null || old.netPnlMicros == item.netPnlMicros) &&
                (old.grossPnlMicros == null || item.grossPnlMicros == null || old.grossPnlMicros == item.grossPnlMicros) &&
                (old.feesMicros == null || item.feesMicros == null || old.feesMicros == item.feesMicros) &&
                (old.evidence == null || old.evidence.let { p -> p != null && p.first.sameFill(pair.first) && p.second.sameFill(pair.second) })
            if (!compatible) { conflicts++; continue }
            if (pair.source != TradeMatch.STATEMENT && (old.evidence == null || old.evidence?.source == TradeMatch.STATEMENT ||
                old.netPnlMicros == null && item.netPnlMicros != null || old.evidence?.second?.tradingDay == null && pair.second.tradingDay != null)) {
                rows[slot] = item.copy(netPnlMicros = item.netPnlMicros ?: old.netPnlMicros,
                    grossPnlMicros = item.grossPnlMicros ?: old.grossPnlMicros, feesMicros = item.feesMicros ?: old.feesMicros)
                if (old.evidence == null) index(slot, rows[slot])
            }
            continue
        }
        val invalid = listOf(pair.first, pair.second).any { leg ->
            val original = originals[leg.fillKey()]
            !leg.sideKnown || (original != null && !leg.sameFill(original)) ||
                item.lotsHundredths > leg.lotsHundredths || (allocated[leg.fillKey()] ?: 0) > leg.lotsHundredths - item.lotsHundredths
        }
        if (invalid) { conflicts++; continue }
        index(rows.size, item)
        rows += item
    }
    return HistoryMerge(rows.sortedBy { it.closedAtMs }, conflicts)
}

private typealias Archive = Map<String, Map<String, HistoryBook>>

/** Keep both legs of a retained close. Standalone fills and verified intervals expire independently. */
private fun Archive.recent(cutoff: Long): Archive = mapValues { (_, accounts) ->
    accounts.mapValues { (_, book) ->
        val executions = book.executions.filter { it.timeMs >= cutoff }
        val checks = book.checks.mapNotNull { check ->
            when {
                check.untilMs <= cutoff -> null
                check.fromMs >= cutoff -> check
                // A session straddling the cutoff can no longer be reported as fully covered.
                else -> check.copy(fromMs = cutoff, fills = executions.count {
                    it.timeMs < check.untilMs && check.coversContract(it.symbol)
                })
            }
        }
        HistoryBook(checks, book.trades.filter { it.closedAtMs >= cutoff }, executions)
    }.filterValues { it.checks.isNotEmpty() || it.trades.isNotEmpty() || it.executions.isNotEmpty() }
}.filterValues { it.isNotEmpty() }

/** Separate analysis-only file. Forgotten logins and unsaved disconnects invalidate outstanding reads. */
internal class AnalyticsHistoryStore(private val store: SnapshotStore, private val clock: Clock = Clock.System) {
    private val lock = Mutex()
    private val data = MutableStateFlow<Archive>(emptyMap())
    val books = data.asStateFlow()
    private var loaded = false
    private var generation = 0L
    private val active = mutableSetOf<String>()
    private val retry = MutableStateFlow<Map<String, Long>>(emptyMap())
    val backoff = retry.asStateFlow()
    private val json = Json { ignoreUnknownKeys = true }

    private fun loadLocked() {
        val original = if (loaded) data.value else store.read(KEY)?.let { json.decodeFromString<Archive>(it) }.orEmpty()
        val next = original.recent(analyticsCutoffMs(clock.now().toEpochMilliseconds()))
        if (next != original) store.write(KEY, json.encodeToString(next))
        data.value = next
        loaded = true
    }

    suspend fun load() = withContext(Dispatchers.Default) { lock.withLock { loadLocked() } }

    private fun book(scope: LedgerAccount) = data.value[scope.broker.id]?.get(scope.accountId) ?: HistoryBook()
    private fun save(scope: LedgerAccount, value: HistoryBook) {
        val id = scope.broker.id
        val updated = data.value + (id to (data.value[id].orEmpty() + (scope.accountId to value)))
        // A slow response can arrive after the oldest requested records have expired.
        val next = updated.recent(analyticsCutoffMs(clock.now().toEpochMilliseconds()))
        store.write(KEY, json.encodeToString(next))
        data.value = next
    }

    suspend fun clear(login: String?) = withContext(Dispatchers.Default + NonCancellable) {
        lock.withLock {
            generation++
            retry.value = if (login == null) emptyMap() else retry.value - login
            if (!loaded && store.read(KEY) == null) { loaded = true; return@withLock }
            if (login != null) runCatching { loadLocked() }
            val next = if (login == null) emptyMap() else data.value - login
            data.value = next
            loaded = true
            store.write(KEY, json.encodeToString(next))
        }
    }

    suspend fun confirm(scope: LedgerAccount, preview: StatementPreview, text: String, currency: String,
        instruments: Map<String, Instrument>, current: () -> List<ClosedTrade>, fills: () -> List<Execution>): HistoryResult =
        withContext(Dispatchers.Default) {
            lock.withLock {
                loadLocked()
                val before = book(scope)
                val live = mergeHistory(current(), before.trades).rows
                val checked = previewStatement(text, scope, currency, instruments, live, fills() + before.executions, clock.now().toEpochMilliseconds())
                if (checked.additions.isEmpty() || checked.additions != preview.additions) return@withLock HistoryResult.STALE
                val updated = mergeHistory(before.trades, checked.additions)
                if (updated.conflicts > 0 || updated.rows.size != before.trades.size + checked.additions.size ||
                    mergeHistory(live, checked.additions).rows.size != live.size + checked.additions.size) return@withLock HistoryResult.STALE
                currentCoroutineContext().ensureActive()
                save(scope, before.copy(trades = updated.rows))
                HistoryResult.SAVED
            }
        }

    /** Each click takes just the newest uncovered interval. The adapter owns any required paging.
     * The app never retries a rate-limited call in a loop and never asks a disconnected login to trade. */
    suspend fun check(scope: LedgerAccount, symbol: String?, target: HistoryRange, provider: AnalyticsHistoryProvider?,
        current: () -> List<ClosedTrade> = { emptyList() }): HistoryResult =
        check(scope, HistoryQuery(symbol, target), provider, current)

    suspend fun check(scope: LedgerAccount, query: HistoryQuery, provider: AnalyticsHistoryProvider?,
        current: () -> List<ClosedTrade> = { emptyList() }): HistoryResult = withContext(Dispatchers.Default) {
        val login = scope.broker.id
        val symbol = query.symbol
        val target = query.target
        val (version, range) = lock.withLock {
            loadLocked()
            val now = clock.now().toEpochMilliseconds()
            val cutoff = analyticsCutoffMs(now)
            if (target.untilMs <= cutoff) return@withContext HistoryResult.EXPIRED
            if (query.archived) return@withContext HistoryResult.ARCHIVED
            if (query.fromMs >= now) return@withContext HistoryResult.EMPTY
            val request = HistoryRange(maxOf(query.fromMs, cutoff), minOf(now, target.untilMs))
            if (login in active) return@withContext HistoryResult.BUSY
            val book = book(scope)
            val gap = book.missing(symbol, request).lastOrNull() ?: return@withContext HistoryResult.COVERED
            if (now < maxOf(retry.value[login]?.takeIf { it - now <= 60_000L } ?: 0L, book.retryAt(query, now)))
                return@withContext HistoryResult.COOLDOWN
            active += login
            generation to gap
        }
        try {
            val batch = try {
                provider?.analyticsHistory(scope.accountId, symbol, range.fromMs, range.untilMs)
                    ?: HistoryBatch(range.fromMs, range.untilMs, gap = HistoryGap.UNAVAILABLE)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { HistoryBatch(range.fromMs, range.untilMs, gap = HistoryGap.FAILED) }
            lock.withLock {
                currentCoroutineContext().ensureActive()
                if (version != generation) return@withContext HistoryResult.STALE
                val before = book(scope)
                val start = maxOf(batch.fromMs, range.fromMs)
                val end = minOf(batch.untilMs, range.untilMs)
                val valid = start < end
                val rows = batch.trades.filter { valid && (symbol == null || it.symbol == symbol) && it.closedAtMs in start until end }
                val fills = batch.executions.filter { valid && (symbol == null || it.symbol == symbol) && it.timeMs in start until end }
                val merged = mergeHistory(before.trades, rows)
                val conflict = merged.conflicts > 0 || mergeHistory(current(), merged.rows).conflicts > 0
                val reason = when {
                    conflict -> HistoryGap.CONFLICT
                    batch.gap != null -> batch.gap
                    !valid || !batch.pagesComplete || batch.pages < 1 || rows.size != batch.trades.size || fills.size != batch.executions.size -> HistoryGap.PARTIAL
                    else -> null
                }
                val at = clock.now().toEpochMilliseconds()
                val checks = mutableListOf<HistoryCheck>()
                fun stamp(a: Long, b: Long, problem: HistoryGap?, returned: Boolean) {
                    if (a >= b) return
                    checks += HistoryCheck(symbol, a, b, at, if (returned) batch.pages else 0,
                        returned && batch.pagesComplete, problem, if (returned) fills.size else 0, query)
                }
                if (valid) {
                    stamp(range.fromMs, start, HistoryGap.WINDOW, false)
                    stamp(end, range.untilMs, HistoryGap.WINDOW, false)
                    stamp(start, end, reason, true)
                } else stamp(range.fromMs, range.untilMs, reason ?: HistoryGap.WINDOW, false)
                val prior = before.checks.filterNot { old ->
                    !old.complete && (old.query == query || old.query == null && old.symbol == symbol &&
                        old.fromMs == range.fromMs && old.untilMs == range.untilMs)
                }
                val all = (before.executions + fills).distinct()
                // Only transport and permission failures warrant a login-wide pause.
                retry.value = when (reason) {
                    HistoryGap.RATE_LIMIT -> retry.value + (login to at + 60_000L)
                    HistoryGap.FAILED, HistoryGap.NO_PERMISSION -> retry.value + (login to at + 30_000L)
                    else -> retry.value - login
                }
                save(scope, HistoryBook(prior + checks, merged.rows, all))
                HistoryResult.SAVED
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { active.remove(login) } }
        }
    }

    private companion object { const val KEY = "analytics-history-v1" }
}
