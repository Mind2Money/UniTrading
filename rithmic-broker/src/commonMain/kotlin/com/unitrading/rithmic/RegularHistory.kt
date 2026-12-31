package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** RTH bars have their own per-period cache and are built only from verified source ranges. */
internal class RegularHistory(
    store: CandleCacheStore?, private val namespace: String, private val capacity: Int,
    private val scope: CoroutineScope, private val now: () -> Long,
    private val cacheLimit: Int = capacity,
    private val requestPriority: (Pair<String, Timeframe>, Boolean) -> Int = { _, _ -> 1 },
    private val auditedRead: (suspend (ReviewKey) -> CachedCandleHistory)? = null,
    private val auditedWrite: (suspend (ReviewKey, List<Candle>) -> Unit)? = null,
    private val identity: String? = null,
    private val read: suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult,
) {
    private var cache = CandleCache(store, "rth-chi0830-1515-v1-$namespace", cacheLimit)
    private var regularPages = identity?.let { RithmicDerivedPages(store, it, cacheLimit, "rth") }
    private val guard = Mutex()
    private val mutable = MutableStateFlow<Map<Pair<String, Timeframe>, List<Candle>>>(emptyMap())
    val history = mutable.asStateFlow()
    /** Verified historical snapshots; sourceChanged may also show live-only bars. */
    private val verified = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    private var targets = emptyList<Pair<String, Timeframe>>()
    private var visibleTargets = emptySet<Pair<String, Timeframe>>()
    private var job: Job? = null
    private val updateJobs = mutableMapOf<Pair<String, Timeframe>, Job>()
    private val resetState = MutableStateFlow(false)
    private var resetting: Boolean
        get() = resetState.value
        set(value) { resetState.value = value }

    fun symbols(): Set<String> = targets.mapTo(mutableSetOf()) { it.first }

    suspend fun clearHistory(symbols: Set<String>?, store: CandleCacheStore?) {
        resetting = true
        val jobs = listOfNotNull(job) + updateJobs.values.toList()
        jobs.forEach { it.cancel() }
        jobs.joinAll()
        updateJobs.clear()
        job = null
        guard.withLock {
            verified.keys.removeAll { symbols == null || it.first in symbols }
            mutable.value = mutable.value.filterKeys { symbols != null && it.first !in symbols }
            cache = CandleCache(store, "rth-chi0830-1515-v1-$namespace", cacheLimit)
            regularPages = identity?.let { RithmicDerivedPages(store, it, cacheLimit, "rth") }
        }
        resetting = false
        reconnected()
    }

    private fun audited(key: ReviewKey) =
        (key.second == Timeframe.M5 || key.second == Timeframe.M1 && identity != null) &&
            auditedRead != null && auditedWrite != null
    private fun pages(key: ReviewKey) = regularPages?.takeUnless { key.second.isSeconds }
    suspend fun cached(key: ReviewKey) = if (audited(key)) auditedRead!!.invoke(key)
        else pages(key)?.history(key, now()) ?: cache.history(key, now())
    private suspend fun saved(key: ReviewKey) = if (audited(key) || pages(key) != null) cached(key).candles
        else cache.read(key, now())

    suspend fun saveRange(key: ReviewKey, bars: List<Candle>, span: CandleHistorySpan) {
        if (audited(key)) auditedWrite!!.invoke(key, bars)
        else pages(key)?.save(key, bars, now()) ?: cache.saveRange(key, bars, span, now())
    }

    fun minutesChanged(symbol: String, changed: List<Long>, known: Map<Long, Candle>) {
        for (key in targets.filter { it.first == symbol && !it.second.isSeconds }) {
            val starts = changed.mapNotNull { regularChartBucket(symbol, key.second, it) }.toSet()
            if (starts.isEmpty()) continue
            updateJobs.remove(key)?.cancel()
            scope.launch {
                guard.withLock {
                    if (key !in targets || resetting) return@withLock
                    val corrected = starts.mapNotNull { aggregateComplete(it, regularBucketEnd(it, key.second), known) }
                    verified[key] = verified[key].orEmpty().filterNot { it.timeMs in starts }
                    mutable.value = mutable.value + (key to merge(
                        mutable.value[key].orEmpty().filterNot { it.timeMs in starts }, corrected))
                }
            }
        }
    }

    fun verifiedCloses(key: ReviewKey, rows: List<Candle>) {
        if (key !in targets || !audited(key)) return
        val corrected = rows.filter { regularChartBucket(key.first, key.second, it.timeMs) == it.timeMs }
        if (corrected.isEmpty()) return
        scope.launch {
            guard.withLock {
                if (key !in targets || resetting) return@withLock
                verified[key] = merge(verified[key].orEmpty(), corrected)
                mutable.value = mutable.value + (key to merge(mutable.value[key].orEmpty(), corrected))
            }
        }
    }

    /** Discard live-only RTH bars when coverage is lost, regardless of their wall-clock age. */
    suspend fun connectionLost() {
        job?.cancel()
        job = null
        updateJobs.values.forEach { it.cancel() }
        updateJobs.clear()
        guard.withLock { mutable.value = mutable.value.mapValues { (key, _) -> verified[key].orEmpty() } }
    }

    fun reconnected() {
        val wanted = targets
        val visible = wanted.filter { it in visibleTargets }
        val prefetch = wanted.filterNot { it in visibleTargets }
        targets = emptyList()
        visibleTargets = emptySet()
        if (wanted.isNotEmpty()) watch(visible, prefetch)
    }

    fun watch(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>) {
        val next = (visible + prefetch).distinct().filter { supportsRegularHistory(it.first, it.second) }
        val nextVisible = visible.toSet()
        if (next == targets && nextVisible == visibleTargets && !resetting) return
        targets = next
        visibleTargets = nextVisible
        job?.cancel()
        if (resetting) return
        job = scope.launch {
            // Disk cache is shown before any network requests.
            for (key in next) {
                val saved = saved(key)
                // A regular-only view may have no electronic five-minute subscription.
                // Resume pending repairs even if the first history page contains no minutes.
                if (audited(key)) auditedWrite!!.invoke(key, emptyList())
                guard.withLock {
                    if (key in targets && saved.isNotEmpty()) {
                        verified[key] = saved
                        mutable.value = mutable.value + (key to merge(saved, mutable.value[key].orEmpty()))
                    }
                }
            }
            val completed = mutableSetOf<Pair<String, Timeframe>>()
            while (next == targets) {
                for (key in next) {
                    if (key in completed || key !in targets) continue
                    try { if (fill(key)) completed.add(key) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* Retain verified bars and retry after reconnect. */ }
                }
                if (completed.size == next.size) break
                delay(60_000)
            }
        }
    }

    private suspend fun fill(key: Pair<String, Timeframe>): Boolean {
        val (symbol, frame) = key
        val source = if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
        val day = 86_400_000L
        // Only a verified on-disk checkpoint may anchor a historical gap; live-only bars are not one.
        val cached = saved(key)
        var end = now()
        var start = ((end / day - if (frame.isSeconds) 1 else 3) * day).coerceAtLeast(0)
        var fresh = emptyList<Candle>()
        var needOverlap = cached.isNotEmpty()
        var empty = 0
        while (start < end && key in targets) {
            val ticket = cacheRevision()
            val response = withContext(HistoryRequestContext { requestPriority(key, key !in visibleTargets) }) {
                read(symbol, source, start, end)
            }
            check(response.cacheable) { response.warning ?: "无法确认历史范围" }
            val aggregated = aggregateRegularMinutes(symbol, frame, response.candles.filter { it.timeMs in start until end }, start)
            val closed = aggregated.filter { regularBucketEnd(it.timeMs, frame) <= end }
            fresh = merge(closed, fresh)
            var olderEdge = start
            if (needOverlap && start <= cached.last().timeMs && closed.any { bar -> cached.binarySearchBy(bar.timeMs, selector = Candle::timeMs) >= 0 }) {
                fresh = merge(cached.filter { it.timeMs < start }, fresh)
                olderEdge = minOf(start, (cached.first().timeMs / day + 1) * day)
                needOverlap = false
            }
            if (closed.isNotEmpty() && !needOverlap) {
                guard.withLock {
                    // Live data always wins when a historical page and a live candle overlap.
                    val merged = merge(fresh, mutable.value[key].orEmpty().filter { regularBucketEnd(it.timeMs, frame) > now() })
                    mutable.value = mutable.value + (key to merged)
                    if (!audited(key)) {
                        val durable = pages(key)
                        if (durable == null) {
                            verified[key] = fresh
                            cache.saveChart(key, fresh, now())
                        } else {
                            val basis = response.candles.associateBy { it.timeMs }
                            val complete = closed.filter { bar ->
                                regularChartBucket(symbol, frame, bar.timeMs) == bar.timeMs &&
                                    aggregateComplete(bar.timeMs, regularBucketEnd(bar.timeMs, frame), basis) == bar
                            }
                            verified[key] = merge(verified[key].orEmpty(), complete)
                            durable.save(key, complete, now(), ticket)
                        }
                    }
                }
                if (audited(key)) auditedWrite!!.invoke(key, closed.takeLast(capacity))
                if (fresh.size >= capacity) return true
            }
            if (needOverlap && fresh.size >= capacity) {
                // The recent tail is useful to the chart, but it has not joined the old cache.
                // Do not replace the verified checkpoint with this incomplete interval.
                guard.withLock {
                    val live = mutable.value[key].orEmpty().filter { regularBucketEnd(it.timeMs, frame) > now() }
                    mutable.value = mutable.value + (key to merge(fresh, live))
                }
                return true
            }
            empty = if (closed.isEmpty()) empty + 1 else 0
            if (empty >= if (frame.isSeconds) 7 else 3) return false
            end = olderEdge
            start = (end - (if (frame.isSeconds) day else 14 * day)).coerceAtLeast(0)
        }
        return false
    }

    /** Merge the live source into all active RTH display periods without replacing older history. */
    fun sourceChanged(source: Pair<String, Timeframe>, bars: List<Candle>, allowForming: Boolean = true) {
        if (resetting) return
        for (key in targets.filter { it.first == source.first && source.second == if (it.second.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 }) {
            updateJobs.remove(key)?.cancel()
            updateJobs[key] = scope.launch {
                val sourceSeconds = source.second.seconds
                val needed = key.second.seconds / sourceSeconds + 2
                val recent = aggregateRegularMinutes(key.first, key.second, bars.takeLast(needed))
                    .filter { allowForming || regularBucketEnd(it.timeMs, key.second) <= now() }
                guard.withLock {
                    if (key in targets) {
                        val existing = mutable.value[key].orEmpty().filter { allowForming || regularBucketEnd(it.timeMs, key.second) <= now() }
                        mutable.value = mutable.value + (key to merge(existing, recent))
                    }
                }
            }
        }
    }

    private fun merge(a: List<Candle>, b: List<Candle>): List<Candle> =
        (a + b).associateBy(Candle::timeMs).values.sortedBy(Candle::timeMs).takeLast(capacity)
}
