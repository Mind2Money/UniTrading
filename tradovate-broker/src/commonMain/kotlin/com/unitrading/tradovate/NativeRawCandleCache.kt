package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val NATIVE_RAW_BAR_LIMIT = 150_000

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

internal data class NativeRawSlice(val result: HistoricalRangeResult, val sourceRevision: String)

/** Range reads share the existing snapshot store. A symbol alias never identifies a raw series. */
internal class NativeRawCandleCache(private val store: CandleCacheStore, private val brokerId: String,
    private val now: () -> Long, private val marketHost: () -> String, private val legacyHost: String?,
    private val historyChanged: (String) -> Unit = {},
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    // Bounded locks also coalesce overlapping chart, MTF and replay requests for the same raw series.
    private val locks = Array(32) { Mutex() }
    private val legacy = CandleCache(store, "native-dated-v1-$brokerId", NATIVE_RAW_BAR_LIMIT, requireExplicitCoverage = true)

    private fun cache(key: NativeRawSeries) = CandleCache(store, key.namespace, NATIVE_RAW_BAR_LIMIT,
        key.contract.priceDecimals, key.provenance, requireExplicitCoverage = true)

    private fun lock(key: NativeRawSeries) = locks[(key.provenance.hashCode() and Int.MAX_VALUE) % locks.size]

    suspend fun archive(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bars: List<Candle>, repairs: Map<Long, Candle>) = lock(key).withLock {
        val time = now()
        val cache = cache(key)
        val saved = cache.history(key.series, time).candles
        val valid = bars.filter { bar ->
            val previous = saved.getOrNull(lowerBound(saved, bar.timeMs))?.takeIf { it.timeMs == bar.timeMs }
            confirmed(key, calendar, bar, time) && (previous == null || previous == repairs[bar.timeMs])
        }
        val spans = valid.map { bar ->
            val end = if (key.frame.isDaily) bar.timeMs + key.frame.millis else
                minOf(bar.timeMs + key.frame.millis, requireNotNull(calendar.at(bar.timeMs)).closesAt)
            CandleHistorySpan(bar.timeMs, end)
        }
        cache.saveRanges(key.series, valid, spans, time)
    }

    suspend fun read(contract: DatedFuturesContract, frame: Timeframe, calendar: FuturesExchangeCalendar, span: CandleHistorySpan,
        refresh: Boolean = false): NativeRawSlice {
        require(contract.broker.brokerId == brokerId && !contract.broker.symbol.startsWith('@') &&
            nativeFuturesProduct(contract.broker.symbol) == null)
        val key = NativeRawSeries(contract, marketHost(), frame)
        return lock(key).withLock {
            val cache = cache(key)
            val time = now()
            var saved = cache.history(key.series, time)
            if (!refresh && saved.coverage.isEmpty()) saved = migrate(key, cache, calendar, span, time)
            val gaps = if (refresh) listOf(span) else rawMissingSpans(span, saved.coverage)
            var rows = saved.candles.inSpan(span).filter { confirmed(key, calendar, it, time) }
            val warnings = linkedSetOf<String>()
            var complete = true
            var requests = 0
            var largestReply = 0
            for (gap in gaps) {
                val response = try { download(contract, frame, gap.start, gap.end) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { HistoricalRangeResult(emptyList(), "券商未提供月份历史") }
                response.requestStatistics?.let { requests += it.requests; largestReply = maxOf(largestReply, it.largestReply) }
                response.warning?.let(warnings::add)
                // Never archive a forming candle, even if the broker returned it on the historical channel.
                val received = response.candles.inSpan(gap)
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
                if (response.cacheable && valid.isNotEmpty() && marketHost() == key.marketHost) {
                    try {
                        if (verifiedEnd > gap.start) {
                            val persisted = cache.saveRange(key.series, valid.filter { it.timeMs < verifiedEnd },
                                CandleHistorySpan(gap.start, verifiedEnd), time)
                            if (persisted != null) {
                                if (pastCandleChanged(saved.candles, valid, verifiedEnd)) historyChanged(contract.product.root)
                                saved = persisted
                            }
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { warnings += "原始月份行情未能写入磁盘缓存" }
                } else complete = false
                if (marketHost() == key.marketHost) rows = mergeCandleHistory(rows, valid)
                else { complete = false; warnings += "行情来源已变化，已丢弃迟到数据" }
            }
            val warning = warnings.joinToString("；").ifEmpty { null }
            val stats = HistoricalRequestStatistics(requests, largestReply)
            NativeRawSlice(HistoricalRangeResult(rows, warning, complete && rows.isNotEmpty(), stats),
                "${key.provenance}:${saved.sourceRevision}:${rows.hashCode()}")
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

    private fun confirmed(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bar: Candle, at: Long): Boolean {
        val session = if (key.frame.isDaily) calendar.session(nativeUtcDate(bar.timeMs)) else calendar.at(bar.timeMs)
        return session != null && bar.timeMs < key.contract.lastTradeAt &&
            (if (key.frame.isDaily) session.closesAt else minOf(session.closesAt, bar.timeMs + key.frame.millis)) <= at
    }
}

/** New candles and forming-bar ticks are ordinary updates. Replacements or inserts before the tail change history. */
internal fun pastCandleChanged(before: List<Candle>, incoming: List<Candle>, end: Long): Boolean {
    val latest = before.lastOrNull()?.timeMs ?: return false
    val from = before.first().timeMs
    return incoming.any { it.timeMs >= from && it.timeMs <= latest && it.timeMs < end &&
        before.getOrNull(lowerBound(before, it.timeMs)) != it }
}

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
