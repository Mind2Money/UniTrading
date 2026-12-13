package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.*
import kotlinx.serialization.json.*
import kotlin.time.Instant
import kotlin.time.TimeSource

internal data class RawIdentity(val name: String, val product: Long, val contract: Long, val version: Long = 0) {
    fun namespace(env: String) = "tradovate-raw-$env-$product-$contract-$version"
}

internal data class ReadResult(val candles: List<Candle>, val hits: Int, val requests: Int = 0, val largest: Int = 0,
    val reason: String? = null, val next: Long? = null, val cacheMs: Long = 0)
internal typealias OnPage = suspend (List<Candle>, Long, Long) -> Unit
internal typealias DisplayRead = suspend (String, Timeframe, Long, Long, OnPage) -> HistoricalRangeResult
internal typealias ReadRange = suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult

/** Same source key for a direct chart and an alias. Only unshifted bars can enter this store. */
internal class SourceCandles(private val store: CandleCacheStore?, private val env: String,
    private val now: () -> Long, capacity: Int,
    private val writes: HistoryWrites? = null, private val display: DisplayRead? = null,
    private val fetch: ReadRange) {
    private val limit = capacity.coerceIn(6_000, 50_000)
    private val memory = linkedMapOf<Pair<RawIdentity, Timeframe>, CachedCandleHistory>()
    private val guard = Mutex()
    private val reads = List(16) { Mutex() }
    private fun disk(id: RawIdentity) = CandleCache(store, id.namespace(env), limit, allowSigned = true)

    private suspend fun saved(id: RawIdentity, frame: Timeframe): CachedCandleHistory {
        val key = id to frame
        return guard.withLock { memory[key] } ?: disk(id).history(id.name to frame, now()).also { remember(key, it) }
    }
    private suspend fun remember(key: Pair<RawIdentity, Timeframe>, value: CachedCandleHistory) = guard.withLock {
        memory.remove(key)
        memory[key] = value
        if (memory.size > 24) memory.remove(memory.keys.first())
    }

    suspend fun snapshot(id: RawIdentity, frame: Timeframe) =
        reads[((id to frame).hashCode() and Int.MAX_VALUE) % reads.size].withLock { saved(id, frame) }

    private suspend fun merge(id: RawIdentity, frame: Timeframe, span: CandleHistorySpan, rows: List<Candle>) {
        if (rows.isEmpty()) return
        val previous = saved(id, frame)
        val combined = mergeCandleHistory(previous.candles, rows)
        val spans = compactSpans(previous.coverage + span, 0)
        val value = if (combined.size <= limit * 2) CachedCandleHistory(combined, spans) else {
            // Keep a bounded page near the user's cursor in addition to the most recent data.
            val tail = combined.size - limit
            val index = lowerBound(combined, span.start).coerceAtMost(tail - limit)
            val first = combined[index].timeMs
            val stop = combined[index + limit].timeMs
            val latest = combined[tail].timeMs
            val kept = spans.flatMap { part ->
                listOf(CandleHistorySpan(maxOf(first,part.start),minOf(stop,part.end)),
                    CandleHistorySpan(maxOf(latest,part.start),part.end)).filter { it.start < it.end }
            }
            CachedCandleHistory(combined.subList(index,index+limit) + combined.takeLast(limit), compactSpans(kept,0))
        }
        remember(id to frame, value)
        try {
            if (writes == null) disk(id).saveRange(id.name to frame, rows, span, now())
            else writes.save(id.namespace(env), disk(id), id.name to frame, span, rows, now())
        }
        catch (c: CancellationException) { throw c }
        catch (_: Exception) { /* the bounded memory copy remains usable */ }
    }

    suspend fun save(id: RawIdentity, frame: Timeframe, rows: List<Candle>, span: CandleHistorySpan) =
        reads[((id to frame).hashCode() and Int.MAX_VALUE) % reads.size].withLock {
            require(rows.all { it.timeMs in span.start until span.end })
            merge(id, frame, span, rows)
        }

    suspend fun read(id: RawIdentity, frame: Timeframe, from: Long, until: Long, refresh: Boolean = false,
        chart: Boolean = false, progress: (suspend (List<Candle>) -> Unit)? = null): ReadResult {
        if (until <= from) return ReadResult(emptyList(), 0)
        return reads[((id to frame).hashCode() and Int.MAX_VALUE) % reads.size].withLock {
            val timer = TimeSource.Monotonic.markNow()
            val cache = if (refresh || !chart && display != null) CachedCandleHistory() else saved(id, frame)
            val rows = cache.candles.subList(lowerBound(cache.candles, from), lowerBound(cache.candles, until))
            val cacheMs = timer.elapsedNow().inWholeMilliseconds
            var all = rows
            var requests = 0
            var largest = 0
            var cursor = from
            val gaps = mutableListOf<CandleHistorySpan>()
            for (s in cache.coverage) {
                if (s.start >= until || cursor >= until) break
                if (s.end <= cursor) continue
                if (s.start > cursor) gaps.add(CandleHistorySpan(cursor, s.start))
                cursor = maxOf(cursor, s.end)
            }
            if (cursor < until) gaps.add(CandleHistorySpan(cursor, until))
            require(gaps.size <= 32) { "缓存分段过多，请缩小查询范围" }
            for (span in gaps.asReversed()) {
                var connected = span.end
                val accept: OnPage = { batch, a, b ->
                    check(b == connected && a in span.start until b && batch.all { it.timeMs in a until b })
                    val end = minOf(b, now())
                    if (end > a) merge(id, frame, CandleHistorySpan(a,end), batch.filter { it.timeMs < end })
                    connected = a
                    all = mergeCandleHistory(all,batch)
                    if (batch.isNotEmpty()) progress?.invoke(all.dropWhile { it.timeMs < connected })
                }
                val result = try {
                    if (chart && display != null) display.invoke(id.name,frame,span.start,span.end,accept)
                    else fetch(id.name,frame,span.start,span.end)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!chart) throw e
                    HistoricalRangeResult(emptyList(),stopReason = historyFailure(e))
                }
                requests += result.requestStatistics?.requests ?: 1
                largest = maxOf(largest, result.requestStatistics?.largestReply ?: result.candles.size)
                if (connected == span.end && result.candles.isNotEmpty()) {
                    val start = if (result.cacheable) span.start else result.nextBefore ?: result.candles.first().timeMs
                    accept(result.candles,start,span.end)
                }
                if (result.cacheable && connected > span.start && connected < span.end) {
                    // A completed non-empty response also covers the leading closed hours.
                    val first = result.candles.firstOrNull()
                    if (first != null && first.timeMs == connected)
                        merge(id,frame,CandleHistorySpan(span.start,connected+1),listOf(first))
                }
                if (!result.cacheable) {
                    check(chart) { "原始核实行情尚未完成" }
                    val suffix = all.dropWhile { it.timeMs < connected }
                    return@withLock ReadResult(suffix,rows.count { it.timeMs >= connected },requests,largest,
                        result.stopReason,connected.takeIf { it < until },cacheMs)
                }
            }
            ReadResult(all, rows.size, requests, largest, cacheMs = cacheMs)
        }
    }
}

internal fun compactSpans(input: List<CandleHistorySpan>, floor: Long): List<CandleHistorySpan> {
    val merged = mutableListOf<CandleHistorySpan>()
    for (s in input.sortedBy { it.start }) {
        if (s.end <= floor) continue
        val last = merged.lastOrNull()
        if (last == null || last.end < s.start) merged += CandleHistorySpan(maxOf(floor, s.start), s.end)
        else merged[merged.lastIndex] = CandleHistorySpan(last.start, maxOf(last.end, s.end))
    }
    return merged
}

internal fun ContinuousConfig.datedKey() = RawIdentity(main.symbol, product.id, main.id)
internal fun ContinuousConfig.officialKey() = RawIdentity(product.official, product.id, 0, officialVersion)

internal fun ContinuousConfig.withCloses(official: List<Candle>, dated: List<Candle>): ContinuousConfig {
    val cut = requireNotNull(boundary).stamp
    val byTime = dated.associateBy(Candle::timeMs)
    val referenceBar = official.filter { it.timeMs < cut && it.timeMs in byTime && it.timeMs % DAY_MS_FUTURES == 0L }
        .maxByOrNull(Candle::timeMs) ?: error("未取得分界前共同交易日收盘价")
    val current = byTime.getValue(referenceBar.timeMs)
    require(referenceBar.close != Long.MIN_VALUE)
    val delta = checkedAdd(current.close, -referenceBar.close)
    val date = Instant.fromEpochMilliseconds(referenceBar.timeMs).toString().take(10).replace("-", "").toLong()
    return copy(reference = date, officialClose = referenceBar.close, mainClose = current.close, offset = delta, issue = null)
}

internal fun compatibleOfficial(previous: List<Candle>, fresh: List<Candle>): Boolean {
    if (previous.size < 3 || fresh.size < 3) return false
    val other = fresh.associateBy { it.timeMs }
    return previous.map { it.timeMs }.distinct().size >= 3 && previous.all { other[it.timeMs] == it }
}

internal fun Candle.translate(delta: Long): Candle = copy(open = checkedAdd(open, delta), high = checkedAdd(high, delta),
    low = checkedAdd(low, delta), close = checkedAdd(close, delta))

/** Daily bars carry UTC date labels. Do the two-source cut before aggregating a calendar bucket. */
internal fun dailyBucket(time: Long, frame: Timeframe): Long {
    val n = frame.seconds / Timeframe.DAY
    val date = Instant.fromEpochMilliseconds(time).toLocalDateTime(TimeZone.UTC).date
    return when (n) {
        7 -> time - date.dayOfWeek.ordinal * DAY_MS_FUTURES
        30 -> time - (date.dayOfMonth - 1) * DAY_MS_FUTURES
        else -> time - time % frame.millis
    }
}

internal fun groupDays(rows: List<Candle>, frame: Timeframe): List<Candle> {
    if (!frame.isDaily || frame == Timeframe.D1) return rows
    return rows.groupBy { dailyBucket(it.timeMs, frame) }.map { (start, group) ->
        val volume = if (group.any { it.volume == null }) null else group.fold(0L) { a, c -> checkedAdd(a, requireNotNull(c.volume)) }
        Candle(start, group.first().open, group.maxOf { it.high }, group.minOf { it.low }, group.last().close, volume)
    }
}

internal data class Composition(val rows: List<Candle>, val warning: String?, val stats: HistoricalRequestStatistics,
    val hits: Int, val traces: List<JsonObject>, val reason: String?, val next: Long?)

internal class ContinuousSeriesComposer(private val raw: SourceCandles) {
    suspend fun compose(c: ContinuousConfig, frame: Timeframe, from: Long, until: Long, adjusted: Boolean = true): Composition {
        val source = if (frame.isDaily) Timeframe.D1 else frame
        val cut = c.cut(source)
        val delta = if (adjusted) c.offset else 0L
        val stream = currentCoroutineContext()[HistoryProgress]?.accept?.takeIf { frame == source }
        val (current,historical) = coroutineScope {
            val recent = async {
                raw.read(c.datedKey(),source,maxOf(from,cut),until,chart = true,progress = stream)
            }
            val prior = if (from >= cut || c.boundary == null) ReadResult(emptyList(),0) else {
                // Only an all-official request can independently advance the left edge.
                val emit = stream?.takeIf { until <= cut && delta != null && source.seconds <= Timeframe.HOUR }
                raw.read(c.officialKey(),source,from,minOf(until,cut),chart = true,progress = if (emit == null) null else
                    { batch -> emit(batch.map { it.translate(requireNotNull(delta)) }) })
            }
            recent.await() to prior
        }
        var reason = current.reason ?: when {
            from >= cut -> null
            c.boundary == null -> "BOUNDARY_PENDING"
            delta == null -> "PRICE_OFFSET_PENDING"
            else -> historical.reason
        }
        var earlier = if (delta == null || current.reason != null) emptyList()
            else historical.candles.map { it.translate(delta) }
        val parts = mutableListOf(historical to c.officialKey(), current to c.datedKey())
        // Retain the broker's native bucket anchor. Only a bucket actually straddling the cut
        // needs finer data, never a whole chart of lower-timeframe bars.
        val edge = earlier.lastOrNull()?.timeMs
        if (!frame.isDaily && frame.seconds > Timeframe.HOUR && edge != null &&
            edge < cut && edge + frame.millis > cut && current.candles.firstOrNull()?.timeMs != cut) {
            val unit = if ((cut-edge) % Timeframe.H1.millis == 0L) Timeframe.H1 else Timeframe.M1
            val end = minOf(edge+frame.millis,current.candles.firstOrNull()?.timeMs ?: Long.MAX_VALUE)
            val a = raw.read(c.officialKey(),unit,edge,cut,chart=true)
            val b = raw.read(c.datedKey(),unit,cut,end,chart=true)
            parts += a to c.officialKey()
            parts += b to c.datedKey()
            val sub = a.candles.map { it.translate(requireNotNull(delta)) } + b.candles
            if (a.reason != null || b.reason != null || sub.isEmpty()) {
                reason = a.reason ?: b.reason ?: "NO_PROGRESS"
                earlier = emptyList()
            } else {
                val volume = if (sub.any { it.volume == null }) null else sub.fold(0L) { n,bar -> checkedAdd(n,bar.volume!!) }
                earlier = earlier.dropLast(1) + Candle(edge,sub.first().open,sub.maxOf { it.high },
                    sub.minOf { it.low },sub.last().close,volume)
            }
        }
        val warning = when(reason) {
            null -> null
            "BOUNDARY_PENDING" -> c.issue ?: "历史分界未核实"
            "PRICE_OFFSET_PENDING" -> c.issue ?: "收盘价差未核实，已保留官方原始行情"
            else -> historyWarning(reason)
        }
        val cursor = current.next ?: historical.next ?: if (reason != null && from < cut) cut else null
        val merged = groupDays(mergeCandleHistory(earlier,current.candles),frame)
        val rows = merged.filter { it.timeMs in from until until && (cursor == null || it.timeMs >= cursor) }
        val trace = parts.take(2).mapNotNull { (part,identity) ->
            if (part.candles.isEmpty() && part.requests == 0 && part.reason == null) null else buildJsonObject {
                put("source",identity.name); put("frame",source.id)
                put("from",if (identity.contract == 0L) from else maxOf(from,cut))
                put("until",if (identity.contract == 0L) minOf(until,cut) else until)
                put("cacheHits",part.hits); put("requests",part.requests); put("cacheReadMs",part.cacheMs)
                put("rawBars",part.candles.size); put("reason",part.reason)
            }
        }
        return Composition(rows,warning,HistoricalRequestStatistics(parts.sumOf { it.first.requests },
            parts.maxOf { it.first.largest }),parts.sumOf { it.first.hits },trace,reason,cursor)
    }
}
