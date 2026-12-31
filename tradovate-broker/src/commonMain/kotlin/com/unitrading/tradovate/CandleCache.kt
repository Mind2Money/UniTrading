package com.unitrading.tradovate

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

/** The cache itself now lives in broker-api so every remote adapter shares one format. */
typealias CandleCacheStore = com.unitrading.broker.CandleCacheStore
internal typealias CandleCache = com.unitrading.broker.CandleCache

/** Enough bars for the first visible viewport before older pages arrive. */
internal const val INITIAL_VISIBLE_BARS = 256
/** Upper bound for the first recent time-bar gap, before paging towards the cached anchor. */
internal const val RECENT_GAP_BARS = 2_000

internal fun recentGapStart(frame: Timeframe, anchor: Long, now: Long): Long =
    maxOf(anchor, now - frame.millis * RECENT_GAP_BARS)

internal fun chartTimeRange(cached: List<Candle>, initialBars: Int = CHART_BARS) = buildJsonObject {
    // Cached subscriptions only establish the live stream; history is backfilled separately.
    put("asMuchAsElements", if (cached.isEmpty()) initialBars else 1)
}

internal fun chartBackfillRange(anchor: Long, closest: Long) = buildJsonObject {
    put("asFarAsTimestamp", Instant.fromEpochMilliseconds(anchor).toString())
    put("closestTimestamp", Instant.fromEpochMilliseconds(closest).toString())
}

internal fun mergeCandles(previous: List<Candle>, incoming: List<Candle>, maxBars: Int = CHART_BARS): List<Candle> {
    if (incoming.isEmpty()) return previous
    require(maxBars >= 0)
    if (maxBars == 0) return emptyList()
    // The live stream normally revises only the newest bar; avoid rebuilding a large map on every tick.
    val latest = previous.lastOrNull()
    val update = incoming.singleOrNull()
    if (latest != null && update != null && update.timeMs >= latest.timeMs) {
        if (latest == update) return previous
        val keep = previous.size - if (update.timeMs == latest.timeMs) 1 else 0
        val from = maxOf(0, keep + 1 - maxBars)
        val result = ArrayList<Candle>(minOf(maxBars, keep + 1))
        for (i in from until keep) result.add(previous[i])
        result.add(update)
        return result
    }
    // History pages arrive mostly in order, often older than the existing data. Merge them in linear time
    // instead of repeatedly building and sorting a map of the entire extended history.
    val ordered = if ((1 until incoming.size).all { incoming[it - 1].timeMs <= incoming[it].timeMs }) incoming
        else incoming.sortedBy(Candle::timeMs)
    val result = ArrayList<Candle>(minOf(maxBars.toLong(), previous.size.toLong() + ordered.size).toInt())
    var i = previous.lastIndex
    var j = ordered.lastIndex
    var lastTime: Long? = null
    while ((i >= 0 || j >= 0) && result.size < maxBars) {
        val bar = when {
            i < 0 -> ordered[j--]
            j < 0 -> previous[i--]
            previous[i].timeMs > ordered[j].timeMs -> previous[i--]
            previous[i].timeMs < ordered[j].timeMs -> ordered[j--]
            else -> { i--; ordered[j--] } // Incoming wins when a timestamp is revised.
        }
        if (bar.timeMs != lastTime) { result.add(bar); lastTime = bar.timeMs }
    }
    result.reverse()
    return result
}

/** How far a fresh chart reads back: four chart-widths of wall time cover weekends and holidays. */
internal fun chartHistoryFloor(timeframe: Timeframe, now: Long, targetBars: Int = CHART_BARS): Long =
    maxOf(0, now - timeframe.millis * targetBars * 4L)

/** Bounds a fresh chart's requests against the server's hourly chart budget, whatever a custom timeframe asks for. */
internal const val MAX_FRESH_HISTORY_PAGES = 24

/** How long a cached chart keeps showing its cached bars alone while the bars it lacks are read. */
internal const val CHART_JOIN_HOLD_MS = 5_000L
/** A full cache from versions that retained 2,000 bars can be extended in place. */
internal const val LEGACY_CHART_BARS = 2000

/** A background page that has not ended by then is given up, and its subscription cancelled. */
internal const val PRELOAD_PAGE_TIMEOUT_MS = 30_000L
/** How often an idle background reader looks for work without being woken. */
internal const val PRELOAD_IDLE_MS = 15_000L
/** Pause of the whole background reader after a series fails; doubles with each failure in a row. */
internal const val PRELOAD_PAUSE_MS = 30_000L
/** Pause after a background request went unanswered and the market connection was closed to release it. */
internal const val PRELOAD_RESET_PAUSE_MS = 10 * 60_000L
/** Before a failed series is read again; multiplied by its number of failures. */
internal const val PRELOAD_RETRY_MS = 5 * 60_000L
/** Before a series the server had no bars for is asked for again. */
internal const val PRELOAD_EMPTY_RETRY_MS = 60 * 60_000L

/**
 * A partial historical response must never become the next incremental checkpoint. One request returns only about
 * a month of intraday bars, so a fresh chart pages backward to [freshFloor] as well. It stays uncached until it
 * ends, because a cached series only ever grows at its end and a shallow one would stay shallow.
 */
internal class ChartLoad(cached: List<Candle>, freshFloor: Long? = null, val extended: Boolean = false,
    private val maxFreshPages: Int = if (extended) 240 else MAX_FRESH_HISTORY_PAGES,
    val requireRangeCoverage: Boolean = false, private val targetBars: Int = CHART_BARS,
    private val gapCapacity: Int = targetBars) {
    private val maxBars = if (extended) Int.MAX_VALUE else maxOf(targetBars, gapCapacity)
    private val cachedSnapshot = cached
    val anchor = cached.lastOrNull()?.timeMs
    private val cachedOldest = cached.firstOrNull()?.timeMs
    private val expandingCache = !extended && cached.isNotEmpty() && cached.size < targetBars &&
        (targetBars > CHART_BARS || cached.size >= LEGACY_CHART_BARS) &&
        freshFloor != null && cachedOldest != null && cachedOldest > freshFloor
    val floor = if (expandingCache) freshFloor else anchor ?: freshFloor
    var candles = cached
        private set
    private var historyJoined = anchor == null
    private var joinedCheckpointAvailable = false
    fun takeJoinedCheckpoint(frame: Timeframe, asOf: Long): List<Candle>? {
        if (!joinedCheckpointAvailable) return null
        joinedCheckpointAvailable = false
        val lastClosed = asOf - frame.millis
        return mergeCandles(cachedSnapshot.filter { it.timeMs <= lastClosed },
            history.filter { it.timeMs <= lastClosed }, maxBars).takeIf { it.isNotEmpty() }
    }
    fun visibleCandles(): List<Candle> = if (!historyJoined && !detachedWindow && (history.isNotEmpty() || realtime.isNotEmpty()))
        mergeCandles(history, realtime, maxBars) else candles
    var complete = false
        private set
    var nextPageBefore: Long? = null
        private set
    var failed = false
        private set
    // A full native window can be displayed independently. It must never certify
    // the old cache, even when the number of retained bars matches the target.
    private var atRetentionLimit = false
    val detachedWindow get() = atRetentionLimit && !invalidPacket
    private var rejectedBefore: Long? = null
    // Only this load's historical bars can establish a complete checkpoint.
    private var history = emptyList<Candle>()
    private var realtime = emptyList<Candle>()
    var pageBarCount = 0
        private set
    var pageEnded = false
        private set
    var invalidPacket = false
        private set
    private var pageOldest: Long? = null
    private var requestedFrom: Long? = null
    private var previousPageOldest: Long? = null
    private var freshPages = 0
    private var expansionStarted = false

    // Only an explicit refusal before a page acquired an ID can preserve the
    // previous EOH boundary. A timeout, malformed packet or partial page cannot.
    fun rejectUnopenedPage() {
        if (!failed && !extended && !complete && pageOldest == null && !pageEnded) {
            rejectedBefore = previousPageOldest
        }
        failed = true
        nextPageBefore = null
    }

    fun resumeRejectedPage(): Long? {
        val before = rejectedBefore ?: return null
        rejectedBefore = null
        if (!failed || invalidPacket || pageOldest != null || pageEnded) return null
        failed = false
        return before
    }

    // Retry with a clean history accumulator. Never promote a partial page to a
    // checkpoint or discard ticks already received on the live subscription.
    fun retryHistory(): ChartLoad {
        check(failed && !extended)
        return ChartLoad(cachedSnapshot, floor, maxFreshPages = maxFreshPages,
            targetBars = targetBars, gapCapacity = maxBars).also {
            it.accept(realtime, historical = false, endOfHistory = false, validPacket = true)
        }
    }

    fun beginPage(from: Long? = null) {
        pageOldest = null
        pageBarCount = 0
        pageEnded = false
        requestedFrom = from
        nextPageBefore = null
    }

    fun accept(incoming: List<Candle>, historical: Boolean, endOfHistory: Boolean, validPacket: Boolean, countForBackfill: Boolean = true) {
        if (historical && endOfHistory && countForBackfill) pageEnded = true
        if (!validPacket) {
            invalidPacket = true
            failed = true
            complete = false
            nextPageBefore = null
        }
        val shareHistory = historical && countForBackfill && history === candles && realtime.isEmpty()
        if (historical) {
            if (countForBackfill) {
                if (requireRangeCoverage) pageBarCount += incoming.size
                history = mergeCandles(history, incoming, maxBars)
                incoming.minOfOrNull(Candle::timeMs)?.let { oldest ->
                    pageOldest = minOf(pageOldest ?: oldest, oldest)
                }
            }
        } else realtime = mergeCandles(realtime, incoming, maxBars)
        candles = if (shareHistory) history else mergeCandles(mergeCandles(candles, incoming, maxBars), realtime, maxBars)
        if (!historical || !endOfHistory || !countForBackfill || failed) return

        val coveredEmptyAnchor = anchor != null && pageOldest == null && requestedFrom?.let { it <= anchor } == true
        val joinedAnchor = anchor == null || history.firstOrNull()?.let { it.timeMs <= anchor } == true || coveredEmptyAnchor
        if (joinedAnchor && !historyJoined) {
            historyJoined = true
            joinedCheckpointAvailable = true
        }
        val enough = if (anchor != null) joinedAnchor && (!expandingCache || candles.size >= targetBars) else history.size >= targetBars
        if (!joinedAnchor && history.size >= maxBars) {
            // Reaching the retention limit is not proof that a stale cache was joined.
            candles = mergeCandles(history, realtime, maxBars)
            atRetentionLimit = true
            failed = true
            nextPageBefore = null
            return
        }
        if (floor == null || history.firstOrNull()?.let { it.timeMs <= floor } == true || (!extended && enough)) {
            complete = true
            nextPageBefore = null
        } else {
            complete = false
            // After joining the recent tail, cached bars already cover the interior: continue from its oldest edge.
            val oldest = if (expandingCache && joinedAnchor && !expansionStarted) {
                expansionStarted = true
                requireNotNull(cachedOldest)
            } else pageOldest ?: requestedFrom?.takeIf { anchor != null && it > anchor }
            val previous = previousPageOldest
            val advanced = oldest != null && (previous == null || oldest < previous)
            if (advanced && (anchor != null && !expandingCache || ++freshPages < maxFreshPages)) {
                nextPageBefore = oldest
                previousPageOldest = oldest
            } else {
                nextPageBefore = null
                // A fresh chart has simply reached the start of what the server keeps; a cached one must join its anchor.
                // A repeated nonempty page or exhausted request budget does not prove coverage of an explicit range.
                if (advanced || requireRangeCoverage && oldest != null) failed = true
                else if (anchor == null || expandingCache && joinedAnchor) complete = true else failed = true
            }
        }
    }
}
