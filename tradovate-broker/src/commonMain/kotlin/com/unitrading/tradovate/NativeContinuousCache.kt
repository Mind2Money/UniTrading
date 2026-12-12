package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val NATIVE_CONTINUOUS_CACHE_PREFIX = "native-continuous-v1-"
internal const val CACHE_SCHEMA = 2
private const val CACHE_POLICY = "daily-close-15/v1;verified-session-segments/v2"
internal const val NATIVE_PREVIEW_BARS = 384

/** Deterministic corruption detection for local data. This is not an authentication token. */
internal fun nativeCacheDigest(text: String): String {
    var hash = 14695981039346656037UL
    for (char in text) hash = (hash xor char.code.toULong()) * 1099511628211UL
    return hash.toString(16)
}

@Serializable
internal data class NativeCacheSeries(val broker: String, val market: String, val symbol: String, val frame: Timeframe,
    val sourceFrame: Timeframe = nativeSourceFrame(frame), val session: String = "ETH") {
    private val alias = symbol.encodeToByteArray().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private val prefix = "$NATIVE_CONTINUOUS_CACHE_PREFIX$broker-${nativeCacheDigest(market)}-"
    private val ending = "-$alias-${frame.id}"
    val manifestKey get() = prefix + "index" + ending
    fun chunkKey(digest: String) = prefix + "block-$digest" + ending
    fun ownsChunk(key: String) = key.startsWith(prefix + "block-") && key.endsWith(ending)
}

@Serializable
internal data class NativeCacheBlock(val digest: String, val source: DatedFuturesContract, val span: CandleHistorySpan,
    val l1Stamp: String, val calendarStamp: String, val count: Int, val bytes: Int, val adjustment: Long?)

@Serializable
internal data class OfficialSourceSegment(val span: CandleHistorySpan, val rawDigest: String, val normalization: Long)

@Serializable
internal data class NativeCachedReference(val symbol: String, val officialId: Long, val anchor: BrokerFuturesId,
    val fingerprint: String, val segments: List<OfficialSourceSegment>, val bridgeOffset: Long,
    val rollOffset: Long, val observedAt: Long, val referenceDate: String, val boundary: Long) {
    val ranges get() = joinedHistorySpans(segments.map { it.span })
    fun intersects(start: Long, end: Long) = segments.any { it.span.start < end && it.span.end > start }
    fun merge(other: NativeCachedReference): NativeCachedReference? {
        if (symbol != other.symbol || officialId != other.officialId || fingerprint != other.fingerprint ||
            anchor != other.anchor || bridgeOffset != other.bridgeOffset || rollOffset != other.rollOffset) return null
        val original = segments.flatMap { old ->
            withoutHistoryGaps(old.span, other.ranges).map { old.copy(span = it) }
        }
        return copy(segments = (original + other.segments).sortedBy { it.span.start })
    }
}

internal fun NativeFuturesHistory.cachedReference(frame: Timeframe, at: Long): NativeCachedReference? {
    val reference = official ?: return null
    val roll = timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, at).offset(reference.anchor) ?: return null
    val rows = reference.bars
    if (rows.isEmpty()) return null
    val segments = mutableListOf<OfficialSourceSegment>()
    var i = 0
    while (i < rows.size) {
        val first = rows[i]
        var next = i + 1
        while (next < rows.size && rows[next].contentRevision == first.contentRevision &&
            rows[next].normalization == first.normalization) next++
        val run = CandleHistorySpan(first.candle.timeMs, rows[next-1].candle.timeMs + sourceFrame.millis)
        for (span in clipSpans(reference.verifiedCoverage, run)) {
            segments += OfficialSourceSegment(span, first.contentRevision, first.normalization)
        }
        i = next
    }
    val id = reference.officialId ?: return null
    val date = reference.referenceDay ?: return null
    val boundary = reference.boundary ?: return null
    return NativeCachedReference(reference.symbol, id, reference.anchor, reference.fingerprint, segments, reference.bridgeOffset,
        roll, reference.observedAt, date.toString(), if (frame.isDaily) nativeDateStamp(boundary.tradingDate) else boundary.opensAt)
}

@Serializable
internal data class NativeCachedPreview(val mode: String, val until: Long, val candles: List<Candle>,
    val priceBasis: BrokerFuturesId, val ledger: String, val reference: NativeCachedReference? = null,
    val missing: List<CandleHistorySpan> = emptyList(), val contentStamp: String = "")

@Serializable
internal data class NativeCacheRoll(val old: Long, val next: Long, val effective: Long, val tradingDate: Long, val fingerprint: String)

@Serializable
internal data class NativeCacheIndex(val schemaVersion: Int, val series: NativeCacheSeries, val adjustmentMethod: String,
    val ruleVersion: String, val active: DatedFuturesContract, val ledger: String, val blocks: List<NativeCacheBlock>,
    val coverage: List<CandleHistorySpan>, val missing: List<CandleHistorySpan>, val lastCompleted: Long,
    val preview: NativeCachedPreview?, val applied: List<NativeCacheRoll> = emptyList(),
    val alternatePreview: NativeCachedPreview? = null)

internal data class NativeCacheWrite(val owner: DatedFuturesContract, val span: CandleHistorySpan,
    val rows: List<Candle>, val l1Stamp: String, val calendar: FuturesExchangeCalendar)

internal class NativeCacheRead(val rows: List<Candle>, val coverage: List<CandleHistorySpan>)
internal class NativeCacheCycle(val cache: NativeContinuousCache, val series: NativeCacheSeries, val index: NativeCacheIndex?) {
    val writes = mutableListOf<NativeCacheWrite>()
    val damagedChunks = mutableSetOf<String>()
    val changedStamps = mutableMapOf<Pair<BrokerFuturesId, String>, String>()
}

/** L2 stores owned, unadjusted source blocks exactly once. Its index references immutable checksummed files. */
internal class NativeContinuousCache(private val store: CandleCacheStore, private val capacity: Int) {
    private val locks = Array(16) { Mutex() }
    private val maxBytes = 32L * 1024 * 1024

    suspend fun index(series: NativeCacheSeries): NativeCacheIndex? = read<NativeCacheIndex>(series.manifestKey)?.takeIf {
        it.schemaVersion == CACHE_SCHEMA && it.series == series && it.adjustmentMethod == "DAILY_CLOSE" &&
            it.ruleVersion == cachePolicy(series) && it.active.validFor(series) &&
            it.blocks.size <= 32_768 && it.blocks.all { block ->
                block.digest.isDigest() && block.source.validFor(series) &&
                    block.source.broker.productId == it.active.broker.productId && block.span.valid() &&
                    block.l1Stamp.isDigest() && block.calendarStamp.isDigest() && block.count in 1..2048 &&
                    block.bytes.toLong() in 1..maxBytes
            }
    }

    fun preview(index: NativeCacheIndex, mode: NativeFuturesMode, now: Long): NativeCachedPreview? =
        listOfNotNull(index.preview, index.alternatePreview).firstOrNull { p -> p.mode == mode.name && p.priceBasis == index.active.broker && p.ledger == index.ledger &&
            p.candles.size in 1..NATIVE_PREVIEW_BARS && p.contentStamp == previewStamp(p) &&
            p.missing.none { it.start <= p.candles.last().timeMs && it.end > p.candles.first().timeMs } && p.until in 0..now &&
            validRows(p.candles, CandleHistorySpan(0, p.until + 1)) &&
            p.reference?.let { ref ->
                ref.symbol == FuturesProductRegistry[index.active.product.root]?.spec?.officialHistorySymbol &&
                    ref.anchor.productId == p.priceBasis.productId && ref.anchor.brokerId == index.series.broker &&
                    ref.fingerprint.isDigest() && ref.officialId > 0 && ref.segments.isNotEmpty() &&
                    ref.segments.all { it.span.valid() && it.rawDigest.isDigest() } &&
                    ref.intersects(p.candles.first().timeMs, p.candles.last().timeMs + index.series.frame.millis) && ref.observedAt <= now
            } != false }

    suspend fun read(cycle: NativeCacheCycle, owner: DatedFuturesContract, span: CandleHistorySpan, stamp: String?,
        calendar: FuturesExchangeCalendar): NativeCacheRead {
        if (stamp == null) return NativeCacheRead(emptyList(), emptyList())
        var rows = emptyList<Candle>()
        val covers = mutableListOf<CandleHistorySpan>()
        for (ref in cycle.index?.blocks.orEmpty()) {
            if (!ref.source.sameSource(owner) || ref.l1Stamp != stamp || !ref.span.overlaps(span)) continue
            if (calendarStamp(cycle.series, owner, ref.span, calendar) != ref.calendarStamp) continue
            val key = cycle.series.chunkKey(ref.digest)
            val body = readText(key)?.takeIf { it.length == ref.bytes && nativeCacheDigest(it) == ref.digest }
            val block = body?.let { decode<List<Candle>>(it) }
            if (block == null || block.size != ref.count || !validRows(block, ref.span)) {
                cycle.damagedChunks += key
                continue
            }
            val range = CandleHistorySpan(maxOf(span.start, ref.span.start), minOf(span.end, ref.span.end))
            rows = mergeCandleHistory(rows, block.subList(lowerBound(block, range.start), lowerBound(block, range.end)))
            covers += range
        }
        return NativeCacheRead(rows, joinedHistorySpans(covers))
    }

    suspend fun commit(cycle: NativeCacheCycle, history: NativeFuturesHistory, mode: NativeFuturesMode, now: Long,
        recent: List<Candle>? = null, authoritative: List<FuturesRollRecord> = history.records,
        alternate: List<Candle>? = null, reference: NativeCachedReference? = null, current: () -> Boolean) {
        val active = history.timeline.observedContract(now) ?: return
        val series = cycle.series
        if (!active.validFor(series)) return
        val lock = locks[(series.manifestKey.hashCode() and Int.MAX_VALUE) % locks.size]
        lock.withLock {
            if (!current()) return
            val previous = index(series)?.takeIf { it.active.broker.productId == active.broker.productId }
            val basis = history.timeline.priceBasis(history.records, NativeFuturesMode.BACK_ADJUSTED, now)
            val currentCuts = history.timeline.observedRolls(now).map { cut ->
                val evidence = history.records.asSequence().filter { it.evidence.boundary.matches(cut) && it.pointInTimeAvailableAt <= now }
                    .maxByOrNull { it.generation }
                rollIdentity(cut, evidence)
            }
            val l1Rolls = authoritative.filter { it.pointInTimeAvailableAt <= now && it.evidence.boundary.effectiveAt <= now }
                .groupBy { it.evidence.boundary.old.broker.contractId to it.evidence.boundary.next.broker.contractId }
                .mapValues { (_, entries) -> entries.maxBy { it.generation }.let { rollIdentity(it.evidence.boundary, it) } }
            val anchorDelta = previous?.takeIf { old -> old.applied.all { l1Rolls[it.old to it.next] == it } }
                ?.let { basis.offset(it.active.broker) }
            val applied = (if (anchorDelta == null) currentCuts else (previous?.applied.orEmpty() + currentCuts)
                .distinctBy { it.old to it.next }).sortedBy { it.effective }
            val fingerprint = nativeCacheDigest(Json.encodeToString(applied))
            val payloads = mutableMapOf<String, String>()
            val updated = previous?.blocks.orEmpty().mapNotNull { block ->
                // Previously covered data remains reusable only when the current timeline names the same owner.
                fun owner(time: Long) = if (history.sourceFrame.isDaily) history.timeline.forDate(nativeUtcDate(time))?.broker
                    else history.timeline.at(time)?.broker
                val first = owner(block.span.start)
                val last = owner(block.span.end - 1)
                val beforeCoverage = block.span.end <= (history.coverage?.start ?: 0)
                if (!beforeCoverage && (first != block.source.broker || last != first)) null
                else {
                    val adjustment = basis.offset(block.source.broker) ?: block.adjustment?.let { prior ->
                        anchorDelta?.let { checkedAdd(prior, it) }.takeIf { beforeCoverage }
                    }
                    block.copy(l1Stamp = cycle.changedStamps[block.source.broker to block.l1Stamp] ?: block.l1Stamp,
                        adjustment = adjustment)
                }
            }.toMutableList()
            for (write in cycle.writes) {
                val duration = minOf(14 * Timeframe.D1.millis, minOf(2048, capacity) * series.sourceFrame.millis)
                val groups = write.rows.groupBy { it.timeMs / duration }
                for ((bucket, rows) in groups) {
                    val span = CandleHistorySpan(maxOf(write.span.start, bucket * duration), minOf(write.span.end, (bucket + 1) * duration))
                    if (!span.valid() || !validRows(rows, span)) continue
                    val body = Json.encodeToString(rows)
                    val digest = nativeCacheDigest(body)
                    val block = NativeCacheBlock(digest, write.owner, span, write.l1Stamp,
                        calendarStamp(series, write.owner, span, write.calendar), rows.size, body.length, basis.offset(write.owner.broker))
                    updated.removeAll { it.source.broker == write.owner.broker && it.span.overlaps(span) }
                    updated += block
                    payloads[series.chunkKey(digest)] = body
                }
            }
            var bytes = 0L
            val blocks = updated.sortedByDescending { it.span.end }.takeWhile {
                bytes += it.bytes
                bytes <= maxBytes
            }.asReversed()
            val lastSource = history.sourceBars.lastOrNull()?.candle?.timeMs ?: -1
            val last = maxOf(lastSource, previous?.lastCompleted ?: -1, recent?.lastOrNull()?.timeMs ?: -1)
            fun freshPreview(mode: NativeFuturesMode, rows: List<Candle>?): NativeCachedPreview? {
                val candles = rows?.takeLast(NATIVE_PREVIEW_BARS)?.takeIf { it.isNotEmpty() } ?: return null
                val window = CandleHistorySpan(candles.first().timeMs, candles.last().timeMs + series.frame.millis)
                val official = reference?.let { ref -> ref.copy(segments = ref.segments.flatMap { segment ->
                    clipSpans(listOf(segment.span), window).map { segment.copy(span = it) }
                }).takeIf { it.segments.isNotEmpty() } }
                val p = NativeCachedPreview(mode.name, maxOf(last, candles.last().timeMs), candles, active.broker, fingerprint,
                    official, clipSpans(history.missing, window))
                return p.copy(contentStamp = previewStamp(p))
            }
            fun savedPreview(p: NativeCachedPreview): NativeCachedPreview? {
                if (p.priceBasis != active.broker) return null
                // A page repair changes an intersecting snapshot. A disjoint prefix does not.
                val first = p.candles.first().timeMs
                val end = p.candles.last().timeMs + 1
                val repaired = history.coverage?.let { it.start < end && it.end > first } == true &&
                    (cycle.damagedChunks.isNotEmpty() || cycle.changedStamps.isNotEmpty())
                if (repaired) return null
                fun affectsPreview(cut: NativeCacheRoll) = (if (series.sourceFrame.isDaily) cut.tradingDate else cut.effective) >= first
                return if (p.ledger == fingerprint || (history.coverage?.end ?: Long.MAX_VALUE) <= first &&
                    previous?.applied.orEmpty().filter(::affectsPreview) == applied.filter(::affectsPreview)) p.copy(ledger = fingerprint).let { it.copy(contentStamp = previewStamp(it)) }
                else null
            }
            val otherMode = if (mode == NativeFuturesMode.UNADJUSTED) NativeFuturesMode.BACK_ADJUSTED else NativeFuturesMode.UNADJUSTED
            val previews = listOfNotNull(freshPreview(mode, recent), freshPreview(otherMode, alternate)) +
                listOfNotNull(previous?.preview, previous?.alternatePreview).mapNotNull(::savedPreview)
            val preview = previews.firstOrNull { it.mode == mode.name } ?: previews.firstOrNull()
            val manifest = NativeCacheIndex(CACHE_SCHEMA, series, "DAILY_CLOSE", cachePolicy(series), active, fingerprint, blocks,
                joinedHistorySpans(blocks.map { it.span }),
                joinedHistorySpans(previous?.missing.orEmpty().flatMap { rawMissingSpans(it, blocks.map { block -> block.span }) } + history.missing).takeLast(128),
                last, preview, applied, previews.firstOrNull { it.mode != preview?.mode })
            if (manifest == previous && cycle.damagedChunks.isEmpty()) {
                currentCoroutineContext()[NativeHistoryTrace]?.outcome = "CONTINUOUS_CACHE_ALREADY_CURRENT"
                return
            }
            if (blocks.isEmpty() && preview == null) return
            val referenced = blocks.mapTo(mutableSetOf()) { series.chunkKey(it.digest) }
            val old = previous?.blocks.orEmpty().mapTo(mutableSetOf()) { series.chunkKey(it.digest) }
            for ((key, body) in payloads) if (key in referenced && (key !in old || key in cycle.damagedChunks)) {
                if (!current()) return
                writeText(key, body)
            }
            // One atomic index write commits all the immutable blocks. Old or interrupted writes are never followed.
            var committed = false
            val text = Json.encodeToString(manifest)
            val encoded = "${nativeCacheDigest(text)}\n$text"
            val trace = currentCoroutineContext()[NativeHistoryTrace]
            trace.timed("continuousDiskWrite") {
                store.update(series.manifestKey) {
                    if (!current()) null else { committed = true; encoded }
                }
            }
            if (committed && trace != null) {
                trace.diskWriteBytes += encoded.length
                trace.outcome = "CONTINUOUS_CACHE_COMMITTED"
            }
            if (committed) store.keys(NATIVE_CONTINUOUS_CACHE_PREFIX).filter {
                series.ownsChunk(it) && it !in referenced
            }.forEach { store.delete(it) }
        }
    }

    private suspend inline fun <reified T> read(key: String): T? {
        val value = readText(key) ?: return null
        val header = value.substringBefore('\n')
        val text = value.substringAfter('\n', "")
        return if (header == nativeCacheDigest(text)) decode(text) else null
    }

    private suspend fun readText(key: String): String? {
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        return try { trace.timed("continuousDiskRead") { store.read(key) }?.also {
            if (trace != null) trace.diskReadBytes += it.length
        } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    private suspend fun writeText(key: String, text: String) {
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        trace.timed("continuousDiskWrite") { store.write(key, text) }
        if (trace != null) trace.diskWriteBytes += text.length
    }

    private inline fun <reified T> decode(text: String): T? = try { Json.decodeFromString<T>(text) }
        catch (_: IllegalArgumentException) { null }
}

private fun previewStamp(preview: NativeCachedPreview) =
    nativeCacheDigest(Json.encodeToString(preview.copy(contentStamp = "")))

private fun cachePolicy(series: NativeCacheSeries): String =
    "$CACHE_POLICY:${nativeFuturesProduct(series.symbol)?.let(::nativeFuturesRule)}"

private fun DatedFuturesContract.validFor(series: NativeCacheSeries) =
    broker.brokerId == series.broker && nativeFuturesSymbol(product.root) == series.symbol &&
        product.exchange == nativeFuturesRule(product.root)?.exchange && product.timeZone == "America/Chicago"

private fun DatedFuturesContract.sameSource(other: DatedFuturesContract) =
    broker == other.broker && product == other.product && year == other.year && month == other.month &&
        expirationDate == other.expirationDate && lastTradeAt == other.lastTradeAt && priceDecimals == other.priceDecimals &&
        tickSize == other.tickSize && currency == other.currency

private fun String.isDigest() = length in 1..16 && all { it in '0'..'9' || it in 'a'..'f' }
private fun CandleHistorySpan.valid() = start in 0 until end
private fun CandleHistorySpan.overlaps(other: CandleHistorySpan) = start < other.end && other.start < end
private fun validRows(rows: List<Candle>, span: CandleHistorySpan) = rows.withIndex().all { (i, bar) ->
    bar.timeMs in span.start until span.end && (i == 0 || rows[i - 1].timeMs < bar.timeMs) &&
        bar.high >= maxOf(bar.open, bar.close) && bar.low <= minOf(bar.open, bar.close) && bar.volume?.let { it < 0 } != true
}

private fun calendarStamp(series: NativeCacheSeries, owner: DatedFuturesContract, span: CandleHistorySpan,
    live: FuturesExchangeCalendar): String {
    val daily = series.sourceFrame.isDaily
    val first = historicalTradingDate(span.start, daily)
    val last = historicalTradingDate(span.end - 1, daily)
    val calendar = scopedNativeSessions(owner.product, live, first.minus(1, DateTimeUnit.DAY), last)
    return nativeCacheDigest(buildString {
        append(calendar.revision)
        calendar.sessions.forEach { append('|'); append(it) }
        calendar.unknownTradingDates.sorted().forEach { append('|'); append(it) }
    })
}

private fun rollIdentity(cut: FuturesRollBoundary, record: FuturesRollRecord?): NativeCacheRoll {
    val evidence = record?.evidence
    val stamp = nativeCacheDigest(listOf(cut.old.broker, cut.next.broker, cut.effectiveAt, cut.policy, cut.policyVersion,
        cut.referenceDate, cut.volume?.oldVolume, cut.volume?.newVolume, evidence?.old?.price, evidence?.next?.price,
        evidence?.old?.sourceRevision, evidence?.next?.sourceRevision, record?.pointInTimeAvailableAt).joinToString("|"))
    return NativeCacheRoll(cut.old.broker.contractId, cut.next.broker.contractId, cut.effectiveAt, nativeDateStamp(cut.tradingDate), stamp)
}
