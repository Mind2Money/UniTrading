package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val NATIVE_RAW_BAR_LIMIT = 150_000
private val NATIVE_RAW_STAMP = Regex(""""contentStamp":"([0-9a-f]{1,16})"}$""")

/** The provider's daily close and intraday ETH bars have distinct price bases. */
internal data class NativeRawSeries(val contract: DatedFuturesContract, val marketHost: String, val frame: Timeframe) {
    val priceBasis = if (frame.isDaily) "daily-close" else "trades"
    private val id = contract.broker
    private val month = "${contract.year}-${contract.month}"
    val provenance = listOf(id.brokerId, marketHost, contract.product.exchange, contract.product.root, id.productId,
        id.maturityId, id.contractId, id.symbol, month, contract.priceDecimals, "ETH", priceBasis, frame.id).joinToString("/")
    val namespace = "native-dated-v2-${id.brokerId}-${marketHost.hashCode().toUInt().toString(16)}-" +
        "${contract.product.exchange}-${id.productId}-${id.maturityId}-${id.contractId}-$month-$priceBasis"
    val series = id.symbol to frame
    val legacy = "${id.symbol}#${id.contractId}" to frame
}

internal data class NativeRawSlice(val result: HistoricalRangeResult, val sourceRevision: String, val diskStamp: String? = null,
    val diskCoverage: List<CandleHistorySpan> = emptyList())

internal enum class NativeCandleChange {
    LIVE_UPDATE, APPEND_BAR, HISTORICAL_INSERT, HISTORICAL_CORRECTION, HISTORICAL_DELETE, NO_CHANGE
}

internal fun nativeCandleChange(previous: Candle?, incoming: Candle?, historyThrough: Long, closed: Boolean): NativeCandleChange = when {
    previous == incoming -> NativeCandleChange.NO_CHANGE
    !closed -> NativeCandleChange.LIVE_UPDATE
    incoming == null -> NativeCandleChange.HISTORICAL_DELETE
    incoming.timeMs > historyThrough -> NativeCandleChange.APPEND_BAR
    previous == null -> NativeCandleChange.HISTORICAL_INSERT
    else -> NativeCandleChange.HISTORICAL_CORRECTION
}

internal data class NativeRawRevision(val series: NativeRawSeries, val firstAffected: Long, val lastAffected: Long,
    val changes: Set<NativeCandleChange>, val sourceRevision: Long)

private class NativeRawChangeBatch(private val series: NativeRawSeries) {
    private val kinds = linkedSetOf<NativeCandleChange>()
    private var first = Long.MAX_VALUE
    private var last = -1L
    private var revision = 0L

    fun record(before: CachedCandleHistory, after: CachedCandleHistory, bars: List<Candle>, removed: Set<Long>, historyThrough: Long,
        newPrefix: Boolean = false) {
        if (before.sourceRevision == after.sourceRevision) return
        val through = maxOf(historyThrough, before.candles.lastOrNull()?.timeMs ?: -1L)
        for (bar in bars) {
            if (after.candles.atTime(bar.timeMs) != bar) continue
            when (val change = nativeCandleChange(before.candles.atTime(bar.timeMs), bar, through, closed = true)) {
                NativeCandleChange.HISTORICAL_INSERT -> if (!newPrefix) add(change, bar.timeMs)
                NativeCandleChange.HISTORICAL_CORRECTION -> add(change, bar.timeMs)
                else -> Unit
            }
        }
        for (time in removed) {
            if (before.candles.atTime(time) != null && time in after.removedBarTimes)
                add(NativeCandleChange.HISTORICAL_DELETE, time)
        }
        revision = after.sourceRevision
    }

    private fun add(change: NativeCandleChange, time: Long) {
        kinds += change
        first = minOf(first, time)
        last = maxOf(last, time)
    }

    fun event(): NativeRawRevision? = if (kinds.isEmpty()) null else NativeRawRevision(series, first, last, kinds.toSet(), revision)
}

/** Range reads share the existing snapshot store. A symbol alias never identifies a raw series. */
internal class NativeRawCandleCache(private val store: CandleCacheStore, private val brokerId: String,
    private val now: () -> Long, private val marketHost: () -> String, private val legacyHost: String?,
    private val historyChanged: (NativeRawRevision) -> Unit = {},
    private val publishedThrough: (NativeRawSeries) -> Long = { -1L },
    private val publishedFrom: (NativeRawSeries) -> Long = { 0L },
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    // Bounded locks also coalesce overlapping chart, MTF and replay requests for the same raw series.
    private val locks = Array(32) { Mutex() }
    private val measured = object : CandleCacheStore {
        override suspend fun read(key: String): String? {
            val trace = currentCoroutineContext()[NativeHistoryTrace]
            return store.read(key)?.also { if (trace != null) trace.diskReadBytes += it.length }
        }
        override suspend fun write(key: String, value: String) {
            val trace = currentCoroutineContext()[NativeHistoryTrace]
            store.write(key, value)
            if (trace != null) trace.diskWriteBytes += value.length
        }
        override suspend fun update(key: String, transform: (String?) -> String?) {
            val trace = currentCoroutineContext()[NativeHistoryTrace]
            store.update(key) { before ->
                if (trace != null) trace.diskReadBytes += before?.length ?: 0
                transform(before)?.also { if (trace != null) trace.diskWriteBytes += it.length }
            }
        }
    }
    private val legacy = CandleCache(measured, "native-dated-v1-$brokerId", NATIVE_RAW_BAR_LIMIT, requireExplicitCoverage = true)

    private fun cache(key: NativeRawSeries) = CandleCache(measured, key.namespace, NATIVE_RAW_BAR_LIMIT,
        key.contract.priceDecimals, key.provenance, requireExplicitCoverage = true, allowNonPositivePrices = signed(key), stampContent = true)

    private fun pending(key: NativeRawSeries) = CandleCache(measured, "${key.namespace}-pending", NATIVE_RAW_BAR_LIMIT,
        key.contract.priceDecimals, "${key.provenance}/pending-v1", requireExplicitCoverage = true, allowNonPositivePrices = signed(key))

    private fun signed(key: NativeRawSeries) = nativeFuturesRule(key.contract.product.root)?.allowsNonPositiveHistory == true

    suspend fun stamp(contract: DatedFuturesContract, frame: Timeframe): String? {
        val key = datedSeries(contract, frame)
        return lock(key).withLock { stamp(key, cache(key)) }
    }

    private suspend fun stamp(key: NativeRawSeries, cache: CandleCache): String? {
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        return try {
            trace.timed("rawIdentityRead") {
                val storageKey = cache.storageKey(key.series)
                val suffix = store.tail(storageKey, 64) ?: return@timed null
                if (trace != null) trace.diskReadBytes += suffix.length
                val persisted = NATIVE_RAW_STAMP.find(suffix)?.groupValues?.get(1)
                persisted ?: store.read(storageKey)?.let {
                    if (trace != null) trace.diskReadBytes += it.length
                    nativeCacheDigest(it)
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    private fun lock(key: NativeRawSeries) = locks[(key.provenance.hashCode() and Int.MAX_VALUE) % locks.size]

    private fun datedSeries(contract: DatedFuturesContract, frame: Timeframe): NativeRawSeries {
        require(contract.broker.brokerId == brokerId && !contract.broker.symbol.startsWith('@') &&
            nativeFuturesProduct(contract.broker.symbol) == null)
        return NativeRawSeries(contract, marketHost(), frame)
    }

    suspend fun archive(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bars: List<Candle>, repairs: Map<Long, Candle?>) {
        lock(key).withLock {
            if (marketHost() != key.marketHost) return@withLock
            val time = now()
            val cache = cache(key)
            val saved = cache.history(key.series, time)
            val valid = bars.filter { bar ->
                val previous = saved.candles.atTime(bar.timeMs)
                confirmed(key, calendar, bar, time) && bar.timeMs !in saved.removedBarTimes &&
                    (previous == null || previous == repairs[bar.timeMs])
            }
            val spans = valid.map { bar ->
                val end = if (key.frame.isDaily) bar.timeMs + key.frame.millis else
                    requireNotNull(calendar.at(bar.timeMs)).candleEnd(bar.timeMs, key.frame.millis)
                CandleHistorySpan(bar.timeMs, end)
            }
            withContext(NonCancellable) {
                val through = maxOf(publishedThrough(key), repairs.keys.maxOrNull() ?: -1L)
                val after = cache.saveRanges(key.series, valid, spans, time) ?: return@withContext
                val changes = NativeRawChangeBatch(key)
                changes.record(saved, after, valid, emptySet(), through)
                changes.event()?.let(historyChanged)
            }
        }
    }

    suspend fun stage(contract: DatedFuturesContract, frame: Timeframe, span: CandleHistorySpan): HistoricalRangeResult {
        val key = datedSeries(contract, frame)
        return lock(key).withLock {
            val at = now()
            staged(key, span, at) ?: download(contract, frame, span.start, span.end).also { reply ->
                savePending(key, span, at, reply)
            }
        }
    }

    private suspend fun staged(key: NativeRawSeries, span: CandleHistorySpan, at: Long): HistoricalRangeResult? {
        val saved = pending(key).history(key.series, at)
        if (saved.coverage.none { it.start <= span.start && it.end >= span.end }) return null
        return HistoricalRangeResult(saved.candles.inSpan(span), cacheable = true)
    }

    private suspend fun savePending(key: NativeRawSeries, span: CandleHistorySpan, at: Long, response: HistoricalRangeResult) {
        val bars = response.candles.inSpan(span)
        if (!response.cacheable || bars.isEmpty() || marketHost() != key.marketHost) return
        try { pending(key).saveRange(key.series, bars, span, at) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* An unfinished store write cannot certify these rows. */ }
    }

    suspend fun read(contract: DatedFuturesContract, frame: Timeframe, calendar: FuturesExchangeCalendar, span: CandleHistorySpan,
        refresh: Boolean = false, trackDiskIdentity: Boolean = false, cachedOnly: Boolean = false,
        noTrade: Set<kotlinx.datetime.LocalDate> = emptySet()): NativeRawSlice {
        val key = datedSeries(contract, frame)
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        return lock(key).withLock {
            val cache = cache(key)
            val time = now()
            var saved = trace.timed("rawDiskRead") { cache.history(key.series, time) }
            val changes = NativeRawChangeBatch(key)
            fun recordRead(before: CachedCandleHistory, after: CachedCandleHistory, candles: List<Candle>, removed: Set<Long>, downloadedUntil: Long) {
                val firstBar = minOf(publishedFrom(key), before.candles.firstOrNull()?.timeMs ?: Long.MAX_VALUE)
                val firstCoverage = before.coverage.firstOrNull()?.start ?: Long.MAX_VALUE
                // Extending before any known rows changes the disk snapshot without invalidating the visible tail.
                val newPrefix = !refresh && downloadedUntil <= minOf(firstBar, firstCoverage)
                changes.record(before, after, candles, removed, publishedThrough(key), newPrefix = newPrefix)
            }
            val localOnly = cachedOnly || currentCoroutineContext()[NativeChartBudget]?.localOnly == true
            if (!localOnly && !refresh && saved.coverage.isEmpty()) {
                val migrated = migrate(key, cache, calendar, span, time)
                recordRead(saved, migrated, migrated.candles, emptySet(), span.end)
                saved = migrated
            }
            val absent = unobservedSessions(calendar, frame, span, saved.candles, time, noTrade)
            val savedProof = coverageWithout(clipSpans(saved.coverage, span), absent)
            val gaps = if (refresh) listOf(span) else joinSessionOutages(rawMissingSpans(span, savedProof), calendar, frame)
            var wireCoverage = emptyList<CandleHistorySpan>()
            val cached = saved.candles.inSpan(span)
            var rows = cached.filter { confirmed(key, calendar, it, time) }
            trace?.let { it.calendarFiltered += cached.count { session(key, calendar, it) == null } }
            val cachedBars = rows.size
            val warnings = linkedSetOf<String>()
            var complete = rows.size == cached.size
            var persistedComplete = true
            var requests = 0
            var largestReply = 0
            var downloadedBars = 0
            try {
                for (gap in gaps) {
                    if (localOnly) { complete = false; break }
                    val staged = if (refresh) null else staged(key, gap, time)
                    val response = try { staged ?: trace.timed("rawNetwork") { download(contract, frame, gap.start, gap.end) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { HistoricalRangeResult(emptyList(),
                        "${key.contract.broker.symbol} 历史读取失败 · ${safeMessage(error.message ?: "请重试")}") }
                    response.requestStatistics?.let { requests += it.requests; largestReply = maxOf(largestReply, it.largestReply) }
                    response.warning?.let(warnings::add)
                    // Never archive a forming candle, even if the broker returned it on the historical channel.
                    val received = response.candles.inSpan(gap)
                    if (staged == null) downloadedBars += received.size
                    val noSession = received.count { session(key, calendar, it) == null }
                    trace?.let {
                        it.calendarFiltered += noSession
                        it.unattributed += received.count { it.timeMs >= key.contract.lastTradeAt }
                        if (staged != null) it.pendingBars += received.size
                    }
                    if (noSession > 0 && staged == null) savePending(key, gap, time, response)
                    val valid = received.filter { confirmed(key, calendar, it, time) }
                    val firstOpen = received.firstOrNull { !confirmed(key, calendar, it, time) }?.timeMs ?: gap.end
                    val unconfirmedAt = if (frame.isDaily) {
                        calendar.sessions.firstOrNull { it.closesAt > time }?.let { nativeDateStamp(it.tradingDate) } ?: gap.end
                    } else {
                        calendar.at(time)?.let { session ->
                            val lastEnd = valid.lastOrNull()?.let { bar -> minOf(time, bar.timeMs + frame.millis) } ?: session.opensAt
                            maxOf(lastEnd, time - frame.millis, session.opensAt)
                        } ?: time
                    }
                    val verifiedEnd = minOf(gap.end, unconfirmedAt, firstOpen)
                    val removed = response.removedBarTimes.filterTo(mutableSetOf()) { stamp ->
                        stamp in gap.start until verifiedEnd && received.atTime(stamp) == null &&
                            saved.candles.atTime(stamp)?.let { confirmed(key, calendar, it, time) } == true
                    }
                    val sameSource = marketHost() == key.marketHost
                    val extent = if (verifiedEnd > gap.start) CandleHistorySpan(gap.start, verifiedEnd) else null
                    val reported = extent?.let { requested ->
                        if (response.verifiedCoverage.isNotEmpty()) clipSpans(response.verifiedCoverage, requested)
                        else listOf(requested).takeIf { response.cacheable }.orEmpty()
                    }.orEmpty()
                    val unobserved = unobservedSessions(calendar, frame, gap, valid, time, noTrade)
                    val pieces = coverageWithout(reported, unobserved)
                    val provedStart = pieces.firstOrNull()?.start ?: verifiedEnd
                    val verified = sameSource && provedStart < verifiedEnd && (valid.isNotEmpty() || removed.isNotEmpty())
                    if (sameSource) wireCoverage += pieces
                    if (extent != null && rawMissingSpans(extent, pieces).isNotEmpty()) complete = false
                    if (provedStart > gap.start) complete = false
                    if (sameSource && (verified || response.status == HistoricalRangeStatus.PARTIAL)) {
                        rows = mergeCandleHistory(rows, valid.filter { it.timeMs < unconfirmedAt && it.timeMs !in saved.removedBarTimes })
                    }
                    if (noSession > 0) complete = false
                    if (verified) {
                        try {
                            if (verifiedEnd > gap.start) {
                                withContext(NonCancellable) {
                                    val accepted = valid.filter { row -> pieces.any { row.timeMs in it.start until it.end } }
                                    val persisted = trace.timed("rawDiskWrite") { cache.saveVerifiedRanges(key.series, accepted,
                                        pieces, removed, time) }
                                    if (persisted != null) {
                                        recordRead(saved, persisted, accepted, removed, verifiedEnd)
                                        saved = persisted
                                        if (removed.isNotEmpty()) rows = rows.filterNot { it.timeMs in persisted.removedBarTimes }
                                        rows = mergeCandleHistory(rows, accepted.filterNot { it.timeMs in persisted.removedBarTimes })
                                    } else persistedComplete = false
                                }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { persistedComplete = false; warnings += "原始月份行情未能写入磁盘缓存" }
                    } else complete = false
                    if (marketHost() != key.marketHost) {
                        rows = emptyList()
                        complete = false
                        warnings += "行情来源已变化，已丢弃迟到数据"
                    }
                }
            } finally {
                changes.event()?.let(historyChanged)
            }
            val warning = warnings.joinToString("；").ifEmpty { null }
            val stats = HistoricalRequestStatistics(requests, largestReply, cachedBars, downloadedBars)
            val status = if (complete && rows.isNotEmpty()) HistoricalRangeStatus.COMPLETE
                else if (rows.isNotEmpty()) HistoricalRangeStatus.PARTIAL else HistoricalRangeStatus.RETRY
            val diskStamp = if (trackDiskIdentity && persistedComplete && rows.isNotEmpty()) stamp(key, cache) else null
            val diskCoverage = if (diskStamp == null) emptyList() else saved.coverage.mapNotNull {
                val start = maxOf(span.start, it.start)
                val end = minOf(span.end, it.end)
                if (start < end) CandleHistorySpan(start, end) else null
            }
            val coverage = joinedHistorySpans((savedProof + wireCoverage).mapNotNull {
                val begin = maxOf(span.start, it.start)
                val end = minOf(span.end, it.end)
                if (begin < end) CandleHistorySpan(begin, end) else null
            })
            NativeRawSlice(HistoricalRangeResult(rows, warning, status == HistoricalRangeStatus.COMPLETE && persistedComplete, stats,
                status = status, verifiedCoverage = coverage),
                "${key.provenance}:${saved.sourceRevision}:${rows.hashCode()}", diskStamp, coverageWithout(diskCoverage, unobservedSessions(calendar, frame, span, rows, time, noTrade)))
        }
    }

    private suspend fun migrate(key: NativeRawSeries, cache: CandleCache, calendar: FuturesExchangeCalendar,
        range: CandleHistorySpan, time: Long): CachedCandleHistory {
        val saved = legacy.history(key.legacy, time)
        if (saved.candles.isEmpty()) return CachedCandleHistory()
        // V1 keys identify the dated symbol and numerical ID but omit the MD endpoint. Reuse only on the
        // canonical environment endpoint after a numeric-ID overlap check. Other v1 keys stay quarantined.
        val verified = saved.candles.inSpan(range).filter { confirmed(key, calendar, it, time) }
        if (key.marketHost != legacyHost || verified.isEmpty()) {
            migrationNote(key, "隔离旧月份缓存，待重新获取")
            return CachedCandleHistory()
        }
        val anchor = verified.last()
        val overlap = try { download(key.contract, key.frame, anchor.timeMs, anchor.timeMs + key.frame.millis) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { HistoricalRangeResult(emptyList()) }
        if (!overlap.cacheable || overlap.candles.singleOrNull { it.timeMs == anchor.timeMs } != anchor ||
            marketHost() != key.marketHost) {
            migrationNote(key, "旧月份缓存未通过数值合约 ID 重叠验证，待重新获取")
            return CachedCandleHistory()
        }
        var migrated = CachedCandleHistory()
        try {
            for (span in saved.coverage) {
                val rows = saved.candles.inSpan(span)
                val invalid = rows.firstOrNull { !confirmed(key, calendar, it, time) }?.timeMs ?: span.end
                if (span.start >= invalid) continue
                val valid = rows.takeWhile { it.timeMs < invalid }
                migrated = cache.saveRange(key.series, valid, CandleHistorySpan(span.start, invalid), time) ?: migrated
            }
            migrationNote(key, "已验证月份身份和原始 OHLCV 重叠，迁移 ${migrated.candles.size} 根已确认柱")
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { migrationNote(key, "旧月份缓存迁移写入失败，保留旧文件") }
        return migrated
    }

    private suspend fun migrationNote(key: NativeRawSeries, note: String) {
        try {
            val line = "${key.series.first} ${key.frame.id} ${key.marketHost} $note"
            store.update("native-cache-migration-v2-$brokerId") { old ->
                val recent = old.orEmpty().lines().filter { it.isNotBlank() }
                if (line in recent) null else (recent.takeLast(63) + line).joinToString("\n")
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* A diagnostic failure is not a validation decision. */ }
    }

    private fun session(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bar: Candle) =
        if (key.frame.isDaily) calendar.session(nativeUtcDate(bar.timeMs)) else calendar.at(bar.timeMs)

    private fun confirmed(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bar: Candle, at: Long): Boolean {
        val session = session(key, calendar, bar) ?: return false
        return bar.timeMs < key.contract.lastTradeAt &&
            minOf(key.contract.lastTradeAt, if (key.frame.isDaily) session.closesAt else session.candleEnd(bar.timeMs, key.frame.millis)) <= at
    }
}

private fun List<Candle>.atTime(time: Long): Candle? = getOrNull(lowerBound(this, time))?.takeIf { it.timeMs == time }

private fun List<Candle>.inSpan(span: CandleHistorySpan): List<Candle> =
    subList(lowerBound(this, span.start), lowerBound(this, span.end))

internal fun rawMissingSpans(span: CandleHistorySpan, coverage: List<CandleHistorySpan>): List<CandleHistorySpan> = buildList {
    var start = span.start
    for (covered in coverage) {
        if (start >= span.end || covered.start >= span.end) break
        if (covered.end <= start) continue
        if (covered.start > start) add(CandleHistorySpan(start, covered.start))
        start = maxOf(start, covered.end)
    }
    if (start < span.end) add(CandleHistorySpan(start, span.end))
}
