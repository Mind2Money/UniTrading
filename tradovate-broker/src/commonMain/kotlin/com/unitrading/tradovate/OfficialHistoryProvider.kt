package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.datetime.minus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.TimeMark
import kotlin.time.TimeSource

const val OFFICIAL_RAW_CACHE_PREFIX = "candles-v1-official-history-"
internal const val OFFICIAL_HISTORY_LIMIT = "已到达券商当前可用历史起点。"
internal const val OFFICIAL_HISTORY_UNAVAILABLE = "官方连续参考历史暂不可用"
internal const val OFFICIAL_BASIS_CHANGED = "官方历史重叠区间不一致，已保留原缓存"

/** Digests identify immutable raw replies. Neither a normalized price nor a self-built roll is written to a raw block. */
@Serializable
internal data class OfficialPriceBridge(val broker: String, val source: String, val symbol: String, val officialId: Long,
    val owner: DatedFuturesContract, val reference: LocalDate, val boundary: FuturesExchangeSession,
    val nativeClose: Long, val samples: List<Candle>, val observedAt: Long, val confirmedRoll: Boolean,
    val specVersion: Int, val method: String = "ADDITIVE_DAILY_CLOSE") {
    val officialClose get() = samples.single { it.timeMs == nativeDateStamp(reference) }.close
    val offset get() = difference(nativeClose, officialClose)
}

@Serializable
private data class OfficialBlock(val span: CandleHistorySpan, val digest: String, val normalization: Long,
    val count: Int, val bytes: Int, val fetchedAt: Long)
@Serializable
private data class OfficialIndex(val basis: String, val blocks: List<OfficialBlock>,
    val limitBefore: Long? = null, val checkedAt: Long = 0L)

internal data class HybridPrefix(val history: OfficialReferenceHistory?, val spans: List<CandleHistorySpan>,
    val end: Long, val status: HistoricalRangeStatus, val notice: String?, val cached: Int = 0)

private fun difference(a: Long, b: Long): Long {
    val delta = a - b
    require(((a xor b) and (a xor delta)) >= 0) { "价差超出范围" }
    return delta
}

/** Positive, negative and zero shifts are valid. A missing timestamp, changed volume or candle shape rejects the batch. */
internal fun officialNormalization(reference: List<Candle>, incoming: List<Candle>): Long? {
    if (reference.size < 3 || reference.size != incoming.size) return null
    val delta = difference(reference.first().close, incoming.first().close)
    return delta.takeIf { reference.indices.all { i -> incoming[i].shiftPrices(delta) == reference[i] } }
}

private fun clean(rows: List<Candle>, span: CandleHistorySpan): Boolean =
    rows.withIndex().all { (i, bar) -> bar.timeMs in span.start until span.end &&
        (i == 0 || rows[i-1].timeMs < bar.timeMs) && bar.low <= minOf(bar.open, bar.close) &&
        bar.high >= maxOf(bar.open, bar.close) && bar.volume?.let { it >= 0 } != false }

internal class OfficialHistoryProvider(private val store: CandleCacheStore, private val now: () -> Long,
    private val resolve: suspend (NativeTradovateDirectory, String) -> Long?,
    private val fetch: suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult,
    private val earlierExists: suspend (String, Timeframe, Long) -> Boolean?) {
    private val locks = Array(16) { Mutex() }
    private data class Witness(val basis: String, val active: BrokerFuturesId?, val cohort: NativeChartBudget?,
        val completed: TimeMark, val shift: Long?)
    private val witnesses = Array(locks.size) { mutableMapOf<String, Witness>() }
    private val bridges = Array(locks.size) { mutableMapOf<String, OfficialPriceBridge>() }

    private suspend inline fun <reified T> load(key: String): T? {
        val body = store.read(key) ?: return null
        val data = body.substringAfter('\n', "")
        if (nativeCacheDigest(data) != body.substringBefore('\n')) return null
        return runCatching { Json.decodeFromString<T>(data) }.getOrNull()
    }
    private suspend inline fun <reified T> save(key: String, value: T, crossinline current: () -> Boolean) {
        val data = Json.encodeToString(value)
        store.update(key) { if (current()) "${nativeCacheDigest(data)}\n$data" else null }
    }

    suspend fun page(series: NativeCacheSeries, directory: NativeTradovateDirectory, frame: Timeframe,
        from: Long, end: Long, records: List<FuturesRollRecord>, preferOwned: Boolean,
        daily: suspend (DatedFuturesContract, CandleHistorySpan, FuturesExchangeCalendar) -> List<Candle>,
        current: () -> Boolean): HybridPrefix? {
        val spec = requireNotNull(FuturesProductRegistry[directory.registry.product.root])
        val official = spec.spec.officialHistorySymbol
        val timeline = directory.timeline
        val first = timeline.firstSession ?: return null
        val cut = timeline.observedRolls(now()).firstOrNull()?.takeUnless { preferOwned }
        val owner = cut?.next ?: timeline.first
        val boundaryDate = cut?.tradingDate ?: first.tradingDate
        val boundaryAt = cut?.effectiveAt ?: first.opensAt
        val wantedEdge = if (frame.isDaily) nativeDateStamp(boundaryDate) else boundaryAt
        fun edge(day: FuturesExchangeSession) = if (frame.isDaily) nativeDateStamp(day.tradingDate) else day.opensAt
        if (from >= wantedEdge) return null
        val key = series.copy(frame = Timeframe.D1, sourceFrame = Timeframe.D1).manifestKey.replace("index-", "official-bridge-")
        val stripe = (key.hashCode() and Int.MAX_VALUE) % locks.size
        val requestedAt = TimeSource.Monotonic.markNow()
        val budget = currentCoroutineContext()[NativeChartBudget]
        val localOnly = budget?.localOnly == true
        return locks[stripe].withLock {
            if (!current()) return@withLock null
            val product = directory.registry.contracts.first().broker.productId
            val persisted = bridges[stripe][key] ?: load<OfficialPriceBridge>(key)?.also { bridges[stripe][key] = it }
            val saved = persisted?.takeIf { it.source == series.market && it.broker == series.broker &&
                it.symbol == official && it.owner.product == owner.product && it.owner.broker.productId == product &&
                it.owner.priceDecimals == owner.priceDecimals && it.owner.tickSize == owner.tickSize && it.specVersion == spec.specVersion &&
                it.method == spec.template.adjustmentMethod && it.samples.size >= 3 &&
                it.samples.count { row -> row.timeMs == nativeDateStamp(it.reference) } == 1 &&
                timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, now()).covers(it.owner.broker) &&
                (!it.confirmedRoll || timeline.boundaries.any { roll -> roll.next.broker == it.owner.broker &&
                    roll.effectiveAt == it.boundary.opensAt && roll.referenceDate == it.reference }) }
            if (persisted != null && saved == null && persisted.source == series.market && persisted.owner.broker.productId == product &&
                !timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, now()).covers(persisted.owner.broker)) return@withLock null
            val bridge = saved ?: run {
                if (localOnly) return@withLock null
                val id = resolve(directory, official) ?: return@withLock null
                val ref = cut?.referenceDate ?: first.tradingDate.minus(1, DateTimeUnit.DAY)
                val tail = if (cut == null) minOf(historicalTradingDate(now()), boundaryDate.plus(12, DateTimeUnit.DAY)) else boundaryDate
                val cal = scopedNativeSessions(owner.product, directory.calendar, ref.minus(16, DateTimeUnit.DAY), tail)
                val sessions = cal.sessions.filter { it.closesAt <= now() && it.opensAt < owner.lastTradeAt }
                val days = sessions.filter { it.tradingDate <= ref }.takeLast(7) +
                    if (cut == null) sessions.filter { it.tradingDate >= boundaryDate }.take(5) else emptyList()
                if (days.size < 3) return@withLock null
                val span = CandleHistorySpan(nativeDateStamp(days.first().tradingDate), nativeDateStamp(days.last().tradingDate) + Timeframe.D1.millis)
                val response = fetch(official, Timeframe.D1, span.start, span.end)
                if (response.status != HistoricalRangeStatus.COMPLETE || !clean(response.candles, span)) return@withLock null
                val native = daily(owner, span, cal).associateBy { it.timeMs }
                val officialRows = response.candles.associateBy { it.timeMs }
                val samples = days.mapNotNull { officialRows[nativeDateStamp(it.tradingDate)]?.takeIf { bar -> native[bar.timeMs] != null } }
                if (samples.size < 3) return@withLock null
                val sample = if (cut != null) samples.singleOrNull { it.timeMs == nativeDateStamp(cut.referenceDate) }
                    else samples.lastOrNull { it.timeMs < nativeDateStamp(boundaryDate) } ?: samples.firstOrNull()
                if (sample == null) return@withLock null
                val day = nativeUtcDate(sample.timeMs)
                val next = cal.session(boundaryDate) ?: return@withLock null
                if (next.opensAt != boundaryAt) return@withLock null
                if (cut != null && (cal.sessions.firstOrNull { it.tradingDate > day } != next ||
                        cal.unknownTradingDates.any { it > day && it <= next.tradingDate })) return@withLock null
                OfficialPriceBridge(series.broker, series.market, official, id, owner, day, next,
                    native.getValue(sample.timeMs).close, samples, now(), cut != null, spec.specVersion).also {
                    save(key, it, current)
                    if (current()) bridges[stripe][key] = it
                }
            }
            val until = minOf(end, edge(bridge.boundary), wantedEdge)
            if (from >= until) return@withLock null
            val basis = nativeCacheDigest(Json.encodeToString(bridge))
            val source = series.copy(frame = frame, sourceFrame = frame)
            val indexKey = source.manifestKey.replace("index-", "official-index-")
            val blobKey = { hash: String -> source.chunkKey(hash).replace(NATIVE_CONTINUOUS_CACHE_PREFIX, OFFICIAL_RAW_CACHE_PREFIX) }
            val previousIndex = load<OfficialIndex>(indexKey)
            val index = previousIndex?.takeIf { it.basis == basis }
            val references = index?.blocks.orEmpty().toMutableList()
            val wanted = CandleHistorySpan(from, until)
            val spans = mutableListOf<CandleHistorySpan>()
            var rows = emptyList<Candle>()
            var cached = 0
            suspend fun block(ref: OfficialBlock): List<Candle>? {
                val body = store.read(blobKey(ref.digest)) ?: return null
                if (body.length != ref.bytes || nativeCacheDigest(body) != ref.digest) return null
                val raw = runCatching { Json.decodeFromString<List<Candle>>(body) }.getOrNull() ?: return null
                return raw.takeIf { it.size == ref.count && clean(it, ref.span) }?.map { it.shiftPrices(ref.normalization) }
            }
            for (ref in references.toList()) {
                if (ref.span.start >= until || ref.span.end <= from) continue
                val decoded = block(ref)
                if (decoded == null) { references.remove(ref); continue }
                val selected = decoded.filter { it.timeMs in from until until }
                rows = mergeCandleHistory(rows, selected)
                cached += selected.size
                spans += CandleHistorySpan(maxOf(ref.span.start, from), minOf(ref.span.end, until))
            }
            val gaps = rawMissingSpans(wanted, joinedHistorySpans(spans))
            var status = HistoricalRangeStatus.COMPLETE
            var notice: String? = null
            var limit = index?.limitBefore
            var limitChecked = index?.checkedAt ?: 0L
            val ended = budget != null && !localOnly && limit?.let { until <= it && now() - limitChecked in 0 until Timeframe.D1.millis } == true
            if (gaps.isNotEmpty() && localOnly) status = HistoricalRangeStatus.PARTIAL
            if (ended && gaps.isNotEmpty()) {
                status = HistoricalRangeStatus.SOURCE_LIMIT
                notice = OFFICIAL_HISTORY_LIMIT
            }
            if (gaps.isNotEmpty() && !localOnly && !ended) {
                if (resolve(directory, official) != bridge.officialId) {
                    status = HistoricalRangeStatus.RETRY
                    notice = OFFICIAL_HISTORY_UNAVAILABLE
                }
                val active = timeline.observedContract(now())?.broker
                val known = witnesses[stripe][key]?.takeIf {
                    it.basis == basis && it.active == active &&
                        ((budget != null && it.cohort === budget) || requestedAt.elapsedNow() >= it.completed.elapsedNow())
                }
                val normalization = when {
                    status == HistoricalRangeStatus.RETRY -> null
                    saved == null -> 0L
                    known != null -> {
                        currentCoroutineContext()[NativeHistoryTrace]?.sharedFlight = true
                        known.shift
                    }
                    else -> {
                        // A new independent request revalidates the daily reference; coalesced requests
                        // still verify their own intraday overlap below.
                        val refStart = bridge.samples.first().timeMs
                        val refEnd = bridge.samples.last().timeMs + Timeframe.D1.millis
                        val check = fetch(official, Timeframe.D1, refStart, refEnd)
                        val stamps = bridge.samples.mapTo(mutableSetOf(), Candle::timeMs)
                        val cal = scopedNativeSessions(bridge.owner.product, directory.calendar, bridge.reference, bridge.reference)
                        val ref = nativeDateStamp(bridge.reference)
                        val native = daily(bridge.owner, CandleHistorySpan(ref, ref + Timeframe.D1.millis), cal)
                            .singleOrNull { it.timeMs == ref }
                        if ((native == null || native.close == bridge.nativeClose) && check.status == HistoricalRangeStatus.COMPLETE)
                            officialNormalization(bridge.samples, check.candles.filter { it.timeMs in stamps }) else null
                    }
                }
                witnesses[stripe][key] = Witness(basis, active, budget, TimeSource.Monotonic.markNow(), normalization)
                if (normalization == null && status != HistoricalRangeStatus.RETRY) {
                    status = HistoricalRangeStatus.RETRY
                    notice = OFFICIAL_BASIS_CHANGED
                }
                try {
                    for (gap in gaps) {
                        if (status != HistoricalRangeStatus.COMPLETE || !current()) break
                        val pool = references.filter { it.count >= 3 }.ifEmpty { references }
                        val adjacent = pool.minByOrNull { minOf(kotlin.math.abs(it.span.start - gap.end), kotlin.math.abs(it.span.end - gap.start)) }
                        val old = adjacent?.let { block(it) }
                        val witness = old?.let { if (it.first().timeMs >= gap.end) it.take(8) else it.takeLast(8) }
                        if (adjacent != null && witness == null) { status = HistoricalRangeStatus.RETRY; notice = OFFICIAL_BASIS_CHANGED; break }
                        val canJoin = witness != null && budget != null && witness.first().timeMs >= gap.end &&
                            witness.last().timeMs + 1 - gap.end <= 10 * frame.millis
                        // Prove a distant overlap before the new range can consume the rest of this budget.
                        val separateOverlapMatches = if (witness != null && !canJoin) {
                            val check = fetch(official, frame, witness.first().timeMs, witness.last().timeMs + 1)
                            check.status == HistoricalRangeStatus.COMPLETE && officialNormalization(witness, check.candles) == normalization
                        } else true
                        val queryEnd = if (canJoin) requireNotNull(witness).last().timeMs + 1 else gap.end
                        val response = fetch(official, frame, gap.start, queryEnd)
                        val requested = response.candles.filter { it.timeMs in gap.start until gap.end }
                        val suffix = response.verifiedCoverage.lastOrNull { it.end >= gap.end }?.start?.coerceAtLeast(gap.start)
                        val covered = when {
                            response.status == HistoricalRangeStatus.COMPLETE -> gap
                            suffix != null && suffix < gap.end -> CandleHistorySpan(suffix, gap.end)
                            else -> null
                        }
                        if (covered == null || !clean(response.candles, CandleHistorySpan(gap.start, queryEnd))) {
                            status = HistoricalRangeStatus.RETRY
                            notice = OFFICIAL_HISTORY_UNAVAILABLE
                            break
                        }
                        if (requested.isEmpty()) {
                            val atStart = response.status == HistoricalRangeStatus.COMPLETE &&
                                earlierExists(official, frame, gap.end) == false
                            status = if (atStart) HistoricalRangeStatus.SOURCE_LIMIT else HistoricalRangeStatus.RETRY
                            notice = if (atStart) OFFICIAL_HISTORY_LIMIT else OFFICIAL_HISTORY_UNAVAILABLE
                            if (atStart && budget != null) {
                                limit = gap.end
                                limitChecked = now()
                            }
                            break
                        }
                        val overlapMatches = if (canJoin && witness != null) {
                            val actual = response.candles.filter { it.timeMs in witness.first().timeMs..witness.last().timeMs }
                            officialNormalization(witness, actual) == normalization
                        } else separateOverlapMatches
                        if (!overlapMatches) {
                            witnesses[stripe].remove(key)
                            status = HistoricalRangeStatus.RETRY
                            notice = OFFICIAL_BASIS_CHANGED
                            break
                        }
                        val delta = requireNotNull(normalization)
                        val usable = requested.filter { it.timeMs >= covered.start }
                        rows = mergeCandleHistory(rows, usable.map { it.shiftPrices(delta) })
                        spans += covered
                        if (covered.start > gap.start) status = HistoricalRangeStatus.PARTIAL
                        val chunks = usable.chunked(1024)
                        withContext(NonCancellable) {
                            for ((i, chunk) in chunks.withIndex()) {
                                val span = CandleHistorySpan(if (i == 0) covered.start else chunk.first().timeMs,
                                    chunks.getOrNull(i + 1)?.first()?.timeMs ?: covered.end)
                                val body = Json.encodeToString(chunk)
                                val digest = nativeCacheDigest(body)
                                store.update(blobKey(digest)) { prior -> body.takeIf { current() && prior != body } }
                                references += OfficialBlock(span, digest, delta, chunk.size, body.length, now())
                            }
                        }
                    }
                } finally {
                    if ((references != index?.blocks.orEmpty() || limit != index?.limitBefore) && current()) {
                        withContext(NonCancellable) {
                            var bytes = 0L
                            val retained = references.sortedByDescending { it.fetchedAt }.filter { ref ->
                                if (bytes + ref.bytes > 32L * 1024 * 1024) false else { bytes += ref.bytes; true }
                            }
                            save(indexKey, OfficialIndex(basis, retained, limit, limitChecked), current)
                            if (current()) {
                                val keys = retained.mapTo(mutableSetOf()) { blobKey(it.digest) }
                                val prefix = blobKey("").substringBeforeLast("block-") + "block-"
                                val suffix = blobKey("").substringAfterLast("block-")
                                for (keyToCheck in store.keys(prefix)) {
                                    if (keyToCheck.endsWith(suffix) && keyToCheck !in keys && current()) store.delete(keyToCheck)
                                }
                            }
                        }
                    }
                }
            }
            val cal = scopedNativeSessions(owner.product, directory.calendar, historicalTradingDate(from, frame.isDaily).minus(2, DateTimeUnit.DAY),
                historicalTradingDate(until - 1, frame.isDaily))
            val verified = rows.mapNotNull { bar ->
                val session = if (frame.isDaily) cal.session(nativeUtcDate(bar.timeMs)) else cal.at(bar.timeMs)
                session?.let { OfficialReferenceBar(bar, it.tradingDate, it.opensAt, it.closesAt) }
            }
            val gapsInHours = cal.unknownTradingDates.mapNotNull { day ->
                val a = maxOf(from, historicalDayStart(day, frame.isDaily))
                val b = minOf(until, historicalDayStart(day.plus(1, DateTimeUnit.DAY), frame.isDaily))
                if (a < b) CandleHistorySpan(a, b) else null
            }
            val validSpans = joinedHistorySpans(spans.flatMap { rawMissingSpans(it, gapsInHours.sortedBy { gap -> gap.start }) })
            currentCoroutineContext()[NativeHistoryTrace]?.apply {
                officialSymbol = official; officialContractId = bridge.officialId; officialReferenceDay = bridge.reference.toString()
                officialOffset = bridge.offset; officialBoundary = if (bridge.confirmedRoll) "VOLUME_ROLL" else "PRICE_REFERENCE"
                officialCached = cached; officialRows = verified.size; officialStatus = notice ?: status.name
            }
            HybridPrefix(OfficialReferenceHistory(official, bridge.owner.broker, bridge.offset, bridge.observedAt, basis, verified),
                validSpans, until, status, notice, cached)
        }
    }
}
