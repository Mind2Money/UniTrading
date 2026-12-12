package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

private const val DAY_MS = 86_400_000L
private const val TRADOVATE_MINUTE_SEGMENT_MS = 15 * DAY_MS
private const val LIMIT_KEY = "replay-history-limit-v1"
internal const val REPLAY_PREFIX = "replay-"
internal const val REPLAY_MINUTE_BATCH = 5_000

internal data class ReplayHistoryCounts(val fromCache: Int, val fromBroker: Int, val requests: HistoricalRequestStatistics?,
    val fromArchive: Int = 0) {
    val total: Int get() = fromCache + fromBroker + fromArchive
}
internal data class ReplayLoadedHistory(val result: HistoricalRangeResult, val counts: ReplayHistoryCounts, val native: NativeFuturesHistory? = null)
internal data class ReplayHistoryPage(
    val candles: List<Candle> = emptyList(),
    val hasMore: Boolean = false,
    val counts: ReplayHistoryCounts = ReplayHistoryCounts(0, 0, null),
    val warnings: List<String> = emptyList(),
    val retired: Map<BrokerFuturesId, List<Candle>> = emptyMap(),
    val timeline: FuturesTimeline? = null,
    val marketSource: String? = null,
    val rawHistoryRevision: Long? = null,
)

internal class ReplayHistorySegmentFailure(
    val counts: ReplayHistoryCounts, symbol: String, frame: Timeframe, span: CandleHistorySpan,
    completed: Int, total: Int, cause: Exception,
) : IllegalStateException(
    "$symbol ${frame.label} 第 ${completed + 1}/$total 段读取失败。" +
        "区间 ${Instant.fromEpochMilliseconds(span.start)} 至 ${Instant.fromEpochMilliseconds(span.end)}（结束时间不含）。" +
        "已完成 $completed 段。${cause.message ?: "请重试"}", cause,
)

/** The replay clock consumes ETH source bars even when a chart displays RTH, so a session toggle can reuse the same clock. */
internal class ReplayHistoryCache(
    private val store: SnapshotStore = MemorySnapshotStore(),
    private val archive: ReplayHistoryArchive? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val permits = Semaphore(2)
    private val diskLock = Mutex()
    private val symbolRevisions = mutableMapOf<String, Long>()
    private val configuredLimit by lazy {
        MutableStateFlow(try { store.read(LIMIT_KEY)?.toIntOrNull()?.takeIf { it > 0 } } catch (_: Exception) { null })
    }
    val limit: StateFlow<Int?> get() = configuredLimit
    private val mutableUsage = MutableStateFlow<Map<String, Long>>(emptyMap())
    val usage = mutableUsage.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()

    // Callers hold diskLock. The prefix also isolates replay when a runtime shares its SnapshotStore.
    private val disk = (store as? KxzReplayCacheStore)?.candles ?: object : CandleCacheStore {
        override suspend fun read(key: String): String? = store.read(REPLAY_PREFIX + key)
        override suspend fun write(key: String, value: String) = store.write(REPLAY_PREFIX + key, value)
    }

    private data class StoredSeries(val key: String, val namespace: String, val symbol: String, val frame: Timeframe)

    private fun storedSeries(): List<StoredSeries> = store.keys().mapNotNull { key ->
        val prefix = "${REPLAY_PREFIX}candles-v1-"
        if (!key.startsWith(prefix)) return@mapNotNull null
        val parts = key.removePrefix(prefix).split('-')
        if (parts.size != 3) return@mapNotNull null
        val symbol = symbolForCacheKey(key.removePrefix(REPLAY_PREFIX)) ?: return@mapNotNull null
        val frameId = parts[2]
        val count = frameId.removeSuffix("s").toIntOrNull() ?: return@mapNotNull null
        val frame = Timeframe.of(count, if (frameId.endsWith('s')) 1 else Timeframe.MINUTE) ?: return@mapNotNull null
        StoredSeries(key, parts[0], symbol, frame)
    }

    private fun cache(namespace: String, priceDecimals: Int? = null) =
        CandleCache(disk, namespace, configuredLimit.value ?: Int.MAX_VALUE, priceDecimals)
    private fun namespace(broker: BrokerPlugin) = Sha256.digest(broker.descriptor.id.encodeToByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private suspend fun updateStorage(failure: String, action: suspend () -> Unit): Boolean = try {
        withContext(Dispatchers.Default) {
            diskLock.withLock {
                action()
                val usage = mutableMapOf<String, Long>()
                for (series in storedSeries()) {
                    val bytes = store.sizeBytes(series.key) ?: continue
                    usage[series.symbol] = (usage[series.symbol] ?: 0L) + bytes
                }
                mutableUsage.value = usage.entries.sortedBy { it.key }.associate { it.toPair() }
            }
        }
        mutableError.value = null
        true
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { mutableError.value = failure; false }

    suspend fun refresh() = updateStorage("无法读取回放缓存列表，请重试。") {
        (store as? KxzReplayCacheStore)?.migrateLegacy()
    }

    /** Null retains all verified bars made available by the broker. A custom limit applies per series. */
    suspend fun setLimit(keep: Int?): Boolean {
        if (keep != null && keep <= 0) {
            mutableError.value = "请输入大于 0 的根数，或留空使用券商可用范围。"
            return false
        }
        return updateStorage("回放缓存上限未能完整应用，请重试。") {
            store.write(LIMIT_KEY, keep?.toString() ?: "auto")
            configuredLimit.value = keep
            if (keep != null) {
                val asOf = now()
                for (series in storedSeries()) cache(series.namespace).trim(series.symbol to series.frame, asOf)
            }
        }
    }

    /** Delete every period and broker login for this instrument. In-flight reads must not restore it. */
    suspend fun clear(symbol: String) = updateStorage("无法完整删除该品种的回放缓存，请重试。") {
        symbolRevisions[symbol] = (symbolRevisions[symbol] ?: 0L) + 1
        storedSeries().filter { it.symbol == symbol }.forEach { store.delete(it.key) }
    }

    suspend fun firstMinute(symbol: String): Long? = archive?.firstMinute(symbol)
    suspend fun firstDaily(symbol: String): Long? = archive?.firstDaily(symbol)

    /** Exclusive upper bound for candle opens. The minute that is still forming must never be replayed. */
    fun minuteHistoryEnd(): Long = now() / Timeframe.M1.millis * Timeframe.M1.millis

    /** Walk the requested interval in order, retaining at most one batch even for years of local history. */
    suspend fun loadMinutePage(broker: BrokerPlugin, symbol: String, from: Long, until: Long, backward: Boolean,
        cacheEnabled: Boolean, useCache: Boolean, limit: Int = REPLAY_MINUTE_BATCH,
        progress: (finished: Int, total: Int, local: Int) -> Unit = { _, _, _ -> },
    ): ReplayHistoryPage {
        require(limit in 1..REPLAY_MINUTE_BATCH)
        val end = minOf(until, minuteHistoryEnd())
        val candles = mutableListOf<Candle>()
        val warnings = linkedSetOf<String>()
        val retired = mutableMapOf<BrokerFuturesId, MutableList<Candle>>()
        var timeline: FuturesTimeline? = null
        var marketSource: String? = null
        var rawHistoryRevision: Long? = null
        var counts = ReplayHistoryCounts(0, 0, null)
        var cursor = if (backward) end else from
        while (from < end && cursor in (if (backward) from + 1..end else from until end) && candles.size < limit) {
            val width = (limit - candles.size).coerceAtLeast(1_440) * Timeframe.M1.millis
            val start = if (backward) maxOf(from, cursor - width) else cursor
            val stop = if (backward) cursor else minOf(end, cursor + width)
            val loaded = load(broker, symbol, Timeframe.M1, start, stop, cacheEnabled, useCache, includeRetired = !backward, progress = progress)
            val remaining = limit - candles.size
            val page = loaded.result.candles
            if (backward) candles.addAll(page.takeLast(remaining).asReversed())
            else candles.addAll(page.take(remaining))
            counts += loaded.counts
            loaded.result.warning?.let(warnings::add)
            cursor = if (page.size > remaining) {
                if (backward) candles.last().timeMs else candles.last().timeMs + Timeframe.M1.millis
            } else if (backward) start else stop
            loaded.native?.let { data ->
                require(timeline?.matches(data.timeline) != false) { "月份时间线已更新，请重新准备回放" }
                require(marketSource == null || marketSource == data.marketSource) { "月份行情来源已更新，请重新准备回放" }
                require(rawHistoryRevision == null || rawHistoryRevision == data.rawHistoryRevision) { "原始月份历史已修订，请重新准备回放" }
                timeline = data.timeline
                marketSource = data.marketSource
                rawHistoryRevision = data.rawHistoryRevision
                data.retired.forEach { (id, bars) -> retired.getOrPut(id) { mutableListOf() }.addAll(bars.filter { it.timeMs < cursor }) }
            }
        }
        return ReplayHistoryPage(if (backward) candles.asReversed() else candles,
            if (backward) cursor > from else cursor < end, counts, warnings.toList(), retired, timeline, marketSource, rawHistoryRevision)
    }

    suspend fun load(broker: BrokerPlugin, symbol: String, frame: Timeframe, from: Long, until: Long,
        cacheEnabled: Boolean = true, useCache: Boolean = true, includeRetired: Boolean = false,
        progress: (finished: Int, total: Int, local: Int) -> Unit = { _, _, _ -> }): ReplayLoadedHistory {
        require(from >= 0 && from < until) { "历史数据日期范围无效" }
        val asOf = now()
        val minute = frame == Timeframe.M1
        val completeEnd = if (minute) asOf / frame.millis * frame.millis else asOf - frame.millis + 1
        // A span describes bar opens. Legacy cache coverage could end inside a minute whose open it covered.
        fun minuteBoundary(at: Long) = at + (frame.millis - at % frame.millis) % frame.millis
        val start = if (minute) minuteBoundary(from) else from
        val end = if (minute) minOf(minuteBoundary(until), completeEnd) else until
        if (start >= end) {
            progress(0, 0, 0)
            return ReplayLoadedHistory(HistoricalRangeResult(emptyList()), ReplayHistoryCounts(0, 0, null))
        }
        if (broker is NativeContinuousMarket && nativeFuturesProduct(symbol) != null) {
            val raw = broker.nativeHistory(symbol, frame, start, end, includeRetired)
                ?: error("自建连续合约的月份映射或原始数据不可用")
            val candles = raw.project(frame, NativeFuturesMode.UNADJUSTED, asOf).candles
            progress(1, 1, 0)
            return ReplayLoadedHistory(HistoricalRangeResult(candles, raw.warning, requestStatistics = raw.statistics),
                ReplayHistoryCounts(0, candles.size, raw.statistics), raw)
        }
        val instrument = broker.catalog.value.instruments.firstOrNull { it.symbol == symbol }
        val priceDecimals = instrument?.priceDecimals
        val archived = if (archive != null && broker.descriptor.environment.remote && instrument?.isContinuous == true &&
            replayArchiveProduct(symbol) != null && (frame == Timeframe.M1 || frame == Timeframe.D1)) {
            archive.read(symbol, frame, instrument.priceDecimals, CandleHistorySpan(start, end))
        } else ArchivedReplayHistory()
        val local = archived.history
        if (local.coverage.singleOrNull()?.let { it.start <= start && it.end >= end } == true) {
            progress(0, 0, local.candles.size)
            return ReplayLoadedHistory(HistoricalRangeResult(local.candles, archived.warning),
                ReplayHistoryCounts(0, 0, null, local.candles.size))
        }
        val namespace = if (cacheEnabled) namespace(broker) else null
        val (revision, saved) = if (namespace == null) null to CachedCandleHistory() else withContext(Dispatchers.Default) {
            diskLock.withLock {
                val history = if (useCache) cache(namespace, priceDecimals).history(symbol to frame, asOf) else CachedCandleHistory()
                (symbolRevisions[symbol] ?: 0L) to history
            }
        }
        val slices = withContext(Dispatchers.Default) {
            val missing = mutableListOf<CandleHistorySpan>()
            var cursor = start
            // For a closed bar, coverage includes intervals with no trades.
            val spans = saved.coverage.map {
                CandleHistorySpan(if (minute) minuteBoundary(it.start) else it.start,
                    minOf(if (minute) minuteBoundary(it.end) else it.end, completeEnd))
            } + local.coverage
            for (span in spans.sortedBy { it.start }) {
                val from = maxOf(start, span.start)
                val to = minOf(end, span.end)
                if (from >= to || to <= cursor) continue
                if (from > cursor) missing.add(CandleHistorySpan(cursor, from))
                cursor = to
            }
            if (cursor < end) missing.add(CandleHistorySpan(cursor, end))
            val chunkSize = when {
                frame.isSeconds -> 6 * 60 * 60 * 1000L
                frame == Timeframe.M1 && candleCacheProviderForBroker(broker.descriptor.id) == CandleCacheProvider.TRADOVATE ->
                    TRADOVATE_MINUTE_SEGMENT_MS
                else -> 30 * DAY_MS
            }
            val chunks = missing.flatMap { span ->
                buildList {
                    var from = span.start
                    while (from < span.end) {
                        val to = from + minOf(chunkSize, span.end - from)
                        add(CandleHistorySpan(from, to))
                        from = to
                    }
                }
            }
            val savedBars = saved.candles.subList(lowerBound(saved.candles, start), lowerBound(saved.candles, end))
            val cached = if (local.coverage.isEmpty()) savedBars else {
                var spanIndex = 0
                savedBars.filter { candle ->
                    while (spanIndex < local.coverage.size && local.coverage[spanIndex].end <= candle.timeMs) spanIndex++
                    candle.timeMs < (local.coverage.getOrNull(spanIndex)?.start ?: Long.MAX_VALUE)
                }
            }
            cached to chunks
        }
        val (cached, chunks) = slices
        val hits = cached.size + local.candles.size
        progress(0, chunks.size, hits)
        val results = mutableListOf<Pair<CandleHistorySpan, HistoricalRangeResult>>()
        var failed: Pair<CandleHistorySpan, Exception>? = null
        for (span in chunks) {
            val response = try {
                permits.withPermit { broker.historicalRange(symbol, frame, span.start, span.end) }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                failed = span to IllegalStateException("券商历史请求超时", timeout)
                break
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                failed = span to failure
                break
            }
            val result = withContext(Dispatchers.Default) {
                val raw = response.candles.filter { it.timeMs in span.start until span.end }
                    .distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                response.copy(candles = raw)
            }
            results.add(span to result)
            progress(results.size, chunks.size, hits)
        }

        // Save adjacent successful pages together, so one large replay does not rewrite the series for every page.
        var batch: CandleHistorySpan? = null
        val batchBars = mutableListOf<Candle>()
        suspend fun flush() {
            val span = batch ?: return
            val confirmedEnd = minOf(span.end, completeEnd)
            if (span.start < confirmedEnd) {
                val confirmed = batchBars.subList(0, lowerBound(batchBars, confirmedEnd))
                try {
                    withContext(Dispatchers.Default) {
                        diskLock.withLock {
                            if (namespace != null && revision == (symbolRevisions[symbol] ?: 0L)) {
                                cache(namespace, priceDecimals).saveRange(symbol to frame, confirmed, CandleHistorySpan(span.start, confirmedEnd), asOf)
                            }
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* A failed cache write must not discard the downloaded history. */ }
            }
            batch = null
            batchBars.clear()
        }
        if (namespace != null) {
            for ((span, response) in results) {
                if (batch?.end != span.start) flush()
                if (response.cacheable) {
                    batch = CandleHistorySpan(batch?.start ?: span.start, span.end)
                    batchBars.addAll(response.candles)
                } else flush()
            }
            flush()
            check(diskLock.withLock { revision == (symbolRevisions[symbol] ?: 0L) }) { "该品种的回放缓存已清理，请重新加载回放" }
        }
        return withContext(Dispatchers.Default) {
            val fresh = results.flatMap { it.second.candles }
            val supplemental = mergeCandleHistory(cached, fresh)
            val candles = if (local.candles.isEmpty()) supplemental else mergeCandleHistory(supplemental, local.candles)
            val warnings = (listOfNotNull(archived.warning) + results.mapNotNull { it.second.warning }).distinct()
            val replies = results.mapNotNull { it.second.requestStatistics }
            val requests = replies.takeIf { it.isNotEmpty() }?.let {
                HistoricalRequestStatistics(it.sumOf { reply -> reply.requests }, it.maxOf { reply -> reply.largestReply })
            }
            val counts = ReplayHistoryCounts(supplemental.size - fresh.size, fresh.size, requests, local.candles.size)
            failed?.let { (span, cause) -> throw ReplayHistorySegmentFailure(counts, symbol, frame, span, results.size, chunks.size, cause) }
            ReplayLoadedHistory(HistoricalRangeResult(candles, warnings.takeIf { it.isNotEmpty() }?.joinToString("；"),
                cacheable = results.all { it.second.cacheable }, requestStatistics = requests),
                counts)
        }
    }
}

internal operator fun ReplayHistoryCounts.plus(other: ReplayHistoryCounts): ReplayHistoryCounts {
    val statistics = listOfNotNull(requests, other.requests)
    val combined = statistics.takeIf { it.isNotEmpty() }?.let {
        HistoricalRequestStatistics(it.sumOf(HistoricalRequestStatistics::requests),
            it.maxOf(HistoricalRequestStatistics::largestReply))
    }
    return ReplayHistoryCounts(fromCache + other.fromCache, fromBroker + other.fromBroker, combined,
        fromArchive + other.fromArchive)
}
