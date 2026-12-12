package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.HistoricalRangeStatus
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.NativeHistoryPriceBasis
import com.unitrading.broker.NATIVE_HISTORY_PAGE_BARS
import com.unitrading.broker.joinedHistorySpans
import com.unitrading.broker.shiftPrices
import com.unitrading.broker.lowerBound
import com.unitrading.broker.mergeCandleHistory
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

internal class NativePagingFeed(val chartIdentity: String, val version: () -> NativeHistoryVersion?,
    val shared: MarketSeriesRepository.Series = MarketSeriesRepository.Series(),
    val restore: (suspend (Long, Int) -> HistoricalRangeResult)? = null,
    val priceShift: (NativeHistoryPriceBasis, NativeHistoryPriceBasis, Long, Long) -> Long? = { _, _, _, _ -> null },
    val repairRange: (NativeHistoryPriceBasis, NativeHistoryPriceBasis, Long, Long) -> CandleHistorySpan? = { _, _, _, _ -> null },
    val log: (JsonObject) -> Unit)

/** Owns demand and progress for one chart. The repository owns the prices and coverage. */
internal class DesktopOlderHistory(private val broker: BrokerPlugin, private val symbol: String, private val frame: Timeframe,
    private val regular: Boolean, private val scope: CoroutineScope, private val useCache: Boolean = true,
    private val fetchRange: suspend (Timeframe, Long, Long) -> HistoricalRangeResult = { source, from, until ->
        broker.historicalRange(symbol, source, from, until)
    },
    private val writeCache: (suspend (CandleHistorySpan, List<Candle>, Boolean) -> Unit)? = null,
    private val earliest: Long = 0L, private val barLimit: Int = Int.MAX_VALUE,
    private val native: NativePagingFeed? = null) {
    private val history = native?.shared ?: MarketSeriesRepository.Series()
    var older: List<Candle>
        get() = history.older
        private set(value) { history.older = value }
    private var progress by mutableStateOf<String?>(null)
    var notice: String?
        get() = progress ?: history.warning
        private set(value) { history.warning = value; progress = null }
    private var previous: List<Candle>
        get() = history.recent
        set(value) { history.recent = value }
    private var leased = false
    private var job: Job? = null
    private var attempted: Long? = null
    private var emptySearch: Pair<Long, Long>? = null
    private val loaderId = if (native != null) Random.nextLong().toULong().toString(16) else ""
    private var disposed = false
    private var cancellationReason: String? = null
    private val displayedBasis get() = history.version?.priceBasis()
    private var previousVersion: NativeHistoryVersion?
        get() = history.version
        set(value) { history.version = value }
    private var observed: NativeHistoryVersion? = null
    private var recent = emptyList<Candle>()
    private val retained: CandleHistorySpan?
        get() {
            val start = older.firstOrNull()?.timeMs ?: return null
            val end = previous.firstOrNull()?.timeMs ?: return null
            return if (start < end) CandleHistorySpan(start, end) else null
        }
    private var restoration: Pair<Long, Int>? = null
    private var demand: Demand? = null
    private var staged: Projection? = null
    private var retryAfter: NativeHistoryVersion? = null
    private var rebaseFailed: NativeHistoryPriceBasis? = null
    private var requests = 0L

    private data class Demand(val id: String, val range: CandleHistorySpan, val before: NativeHistoryVersion?, val patch: Boolean = false)
    private data class Projection(val request: Demand, val range: CandleHistorySpan, val version: NativeHistoryVersion,
        val candles: List<Candle>, val replace: Boolean, val returnedBars: Int, val warning: String?,
        val coverage: List<CandleHistorySpan>, val nextBefore: Long?, val restored: Boolean = false,
        val connected: CandleHistorySpan? = null, val gaps: List<CandleHistorySpan> = emptyList())

    init { log("loaderCreated") }

    fun activate() {
        if (!leased && !disposed) { history.activate(); leased = true }
    }

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs ?: return
        if (older.isNotEmpty() && previous.isNotEmpty() && first > previous.first().timeMs) {
            val displaced = previous.takeWhile { it.timeMs < first }
            if (displaced.isNotEmpty()) older = mergeCandleHistory(older, displaced)
                .takeLast((barLimit - current.size).coerceAtLeast(0))
        }
        previous = current
        if (native != null) history.changed()
    }

    fun displayed(recent: List<Candle>, version: NativeHistoryVersion? = null): List<Candle> {
        if (history.viewport.isNotEmpty()) return history.viewport
        val matching = native == null || version?.ready == true && version.priceBasis() == displayedBasis
        val available = if ((matching || previous.isEmpty() && version?.cachedThrough != null) && recent.isNotEmpty()) recent else previous
        return if (older.isEmpty()) available else mergeCandleHistory(older, available)
    }

    fun displayedVersion(version: NativeHistoryVersion?): NativeHistoryVersion? =
        if (native == null || version?.ready == true && version.priceBasis() == displayedBasis) version
        else previousVersion ?: version?.takeIf { it.cachedThrough != null }

    /** Observe publications after composition. A transient rebuild leaves the last coherent display intact. */
    fun observeRecent(candles: List<Candle>, version: NativeHistoryVersion?) {
        if (native == null) { retainDisplaced(candles); return }
        if (disposed) return
        if (observed?.ready != true && version?.ready == true) retryAfter = null
        observed = version
        recent = candles
        val basis = version?.takeIf { it.ready }?.priceBasis() ?: return
        activate()
        val current = native.version()
        val fresh = current?.ready == true && current.priceBasis() == basis
        if (fresh && candles.isNotEmpty()) {
            if (displayedBasis != null && displayedBasis != basis) returnToLatest()
            if (displayedBasis != null && displayedBasis?.officialPriceBasis != basis.officialPriceBasis &&
                displayedBasis?.officialPriceBasis != null) {
                // Drop prices from the incompatible view. Raw pages remain available for bounded reprojection.
                older = emptyList()
                previous = emptyList()
                previousVersion = null
                history.coverage = emptyList()
                history.cursor = null
                history.sourceStart = null
            }
            staged?.let { page ->
                if (page.version.priceBasis() == basis && projectionRange(page.request, basis) == page.range) {
                    commitNative(page)
                } else {
                    log("retry", page.request, page.range, version, "projection_basis_or_range_changed", page.returnedBars)
                    staged = null
                }
            }
            val previousBasis = displayedBasis
            val from = older.firstOrNull()?.timeMs
            val until = older.lastOrNull()?.timeMs?.plus(1)
            if (previousBasis != null && previousBasis != basis && from != null && until != null) {
                native.priceShift(previousBasis, basis, from, until)?.let { delta ->
                    if (delta != 0L) older = older.map { it.shiftPrices(delta) }
                    previous = candles
                    previousVersion = version
                    history.changed()
                    log("repriced", after = version, committed = older.size)
                }
            }
            if (displayedBasis == basis || older.isEmpty() && demand == null) {
                retainDisplaced(candles)
                previousVersion = version
            }
        }
        startRestore()
        startNative()
    }

    fun returnToLatest() {
        history.viewport = emptyList()
        history.viewportCoverage = null
        restoration = null
    }

    fun restore(at: Long, bars: Int) {
        if (native?.restore == null || disposed || at < earliest) return
        if (displayed(emptyList()).let { rows -> rows.isNotEmpty() && rows.any { it.timeMs == at } }) return
        restoration = at to bars
        startRestore()
    }

    private fun startRestore() {
        val feed = native ?: return
        val load = feed.restore ?: return
        val (at, count) = restoration ?: return
        val version = feed.version()?.takeIf { it.ready && observed?.priceBasis() == it.priceBasis() } ?: return
        if (job?.isActive == true || disposed) return
        restoration = null
        job = scope.launch {
            val end = (at + frame.millis).coerceAtLeast(at + 1)
            val request = Demand("$loaderId-${++requests}", CandleHistorySpan(at, end), version)
            try {
                val result = load(at, count)
                currentCoroutineContext().ensureActive()
                if (disposed || result.nativeVersion?.priceBasis() != feed.version()?.priceBasis()) return@launch
                if (result.candles.isNotEmpty() && observed?.priceBasis() == result.nativeVersion?.priceBasis()) {
                    val tagged = requireNotNull(result.nativeVersion)
                    commitNative(Projection(request, request.range, tagged, result.candles, false, result.candles.size,
                        result.warning, result.verifiedCoverage, result.nextBefore, restored = true, connected = result.connectedCoverage, gaps = result.missingCoverage))
                } else log("viewportCacheMiss", request, reason = "local_index_does_not_cover_viewport")
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { log("viewportCacheMiss", request, reason = "local_index_unavailable") }
        }
    }

    fun request(before: Long) {
        if (disposed) return
        if (before <= earliest || job?.isActive == true) return
        if (native != null && demand != null && retryAfter != null) {
            retryAfter = null
            startNative()
            return
        }
        if (attempted == before) return
        if (history.viewport.isEmpty() && older.size >= barLimit - previous.size) {
            notice = "已达到图表可保留的历史 K 线数量上限。"
            return
        }
        if (native != null) {
            if (staged != null || demand != null) return
            if (history.sourceStart?.let { before <= it } == true) return
            val end = (history.viewportCoverage?.start ?: history.cursor)?.takeIf { cursor -> cursor < before } ?: emptySearch?.takeIf { it.first == before }?.second ?: before
            val from = pageStart(end)
            if (from >= end) return
            attempted = before
            retryAfter = null
            rebaseFailed = null
            demand = Demand("$loaderId-${++requests}", CandleHistorySpan(from, end), native.version() ?: observed)
            startNative()
            return
        }
        attempted = before
        notice = "正在读取更早的历史 K 线…"
        job = scope.launch {
            try {
                val regularIntraday = regular && frame.seconds <= Timeframe.DAY
                val saved = if (useCache) broker.cachedHistory(symbol, frame, regularIntraday) else null
                val connected = saved?.coverage?.lastOrNull { it.start < before && it.end >= before }
                if (saved != null && connected != null) {
                    val until = lowerBound(saved.candles, before)
                    val from = maxOf(0, until - 3_000, lowerBound(saved.candles, connected.start))
                    if (from < until) {
                        prepend(saved.candles.subList(from, until))
                        notice = null
                        return@launch
                    }
                }
                val source = if (regularIntraday) if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else frame
                val day = 86_400_000L
                val window = if (regularIntraday) (if (frame.isSeconds) day else 14 * day) else (frame.millis * 3_000L).coerceIn(day, 180 * day)
                var end = emptySearch?.takeIf { it.first == before }?.second ?: before
                var found = emptyList<Candle>()
                var attempts = 0
                while (found.isEmpty() && end > earliest && attempts++ < 3) {
                    val start = (end - window).coerceAtLeast(0L).let { if (regularIntraday) it / day * day else it }.coerceAtLeast(earliest)
                    val response = fetchRange(source, start, end)
                    if (response.status == HistoricalRangeStatus.RETRY || response.status == HistoricalRangeStatus.SOURCE_LIMIT) {
                        if (response.status == HistoricalRangeStatus.RETRY) attempted = null
                        notice = response.warning ?: if (response.status == HistoricalRangeStatus.SOURCE_LIMIT)
                            "已到达券商可提供的历史范围。" else "数据源无法确认更早历史，请稍后重新拖动重试。"
                        return@launch
                    }
                    found = if (regularIntraday) aggregateRegularMinutes(symbol, frame, response.candles, start)
                        else response.candles
                    found = found.filter { it.timeMs in start until end }.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                    if (found.isNotEmpty()) {
                        val closed = if (regularIntraday) found.filter { regularBucketEnd(it.timeMs, frame) <= end } else found
                        if (regularIntraday) found = closed
                        if (useCache && response.cacheable) try {
                            val span = CandleHistorySpan(start, end)
                            if (writeCache != null) writeCache.invoke(span, closed, regularIntraday)
                            else broker.cacheHistory(symbol, frame, span, closed, regularIntraday)
                        }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* The page can still be displayed. */ }
                    }
                    if (response.status != HistoricalRangeStatus.COMPLETE) {
                        if (found.isNotEmpty()) prepend(found)
                        attempted = null
                        notice = response.warning ?: when (response.status) {
                            HistoricalRangeStatus.MISSING_ADJUSTMENT -> "更早的历史缺少已核实的换月参考价。"
                            else -> "更早的历史仅部分可用，请稍后重试。"
                        }
                        return@launch
                    }
                    end = start
                    emptySearch = if (found.isEmpty()) before to end else null
                }
                if (found.isNotEmpty()) {
                    prepend(found)
                    notice = null
                } else if (end > earliest) {
                    attempted = null
                    notice = "已查询的区间未返回 K 线，继续向左拖动可查询更早日期。"
                } else {
                    notice = "已查询至可用日期范围起点，未返回更多 K 线。"
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { attempted = null; notice = "更早历史加载失败，请稍后重新拖动重试。" }
        }
    }

    private fun pageStart(end: Long): Long {
        val regularIntraday = regular && frame.seconds <= Timeframe.DAY
        val day = Timeframe.D1.millis
        val window = if (regularIntraday) (if (frame.isSeconds) day else 14 * day)
            else (frame.millis * 3_000L).coerceIn(day, 180 * day)
        return (end - window).coerceAtLeast(0L).let { if (regularIntraday) it / day * day else it }.coerceAtLeast(earliest)
    }

    private fun projectionRange(request: Demand, basis: NativeHistoryPriceBasis): CandleHistorySpan {
        if (displayedBasis == basis || request.patch && request.before?.priceBasis() == basis) return request.range
        val latestEdge = recent.firstOrNull()?.timeMs?.takeIf { observed?.let { it.ready && it.priceBasis() == basis } == true }
        return CandleHistorySpan(minOf(request.range.start, retained?.start ?: request.range.start),
            maxOf(request.range.end, retained?.end ?: request.range.end, latestEdge ?: request.range.end))
    }

    private fun startNative() {
        val feed = native ?: return
        if (disposed || job?.isActive == true || staged != null) return
        val initial = feed.version()?.takeIf { it.ready && it.seriesId == symbol } ?: return
        if (retryAfter?.let { it.priceBasis() == initial.priceBasis() && it.coverageStart == initial.coverageStart } == true) return
        val before = displayedBasis
        val saved = retained
        val request = demand ?: if (saved != null && before != null && before != initial.priceBasis() &&
            rebaseFailed != initial.priceBasis()) {
            val patch = feed.repairRange(before, initial.priceBasis(), saved.start, saved.end)
            Demand("$loaderId-${++requests}", patch ?: saved, initial, patch != null)
        } else return
        demand = request
        progress = "正在读取更早的历史 K 线…"
        job = scope.launch {
            var range = request.range
            try {
                repeat(6) { retry ->
                    currentCoroutineContext().ensureActive()
                    val basis = feed.version()?.takeIf { it.ready && it.seriesId == symbol }
                    if (basis != null) {
                        val requestedBasis = basis.priceBasis()
                        val replace = displayedBasis != requestedBasis && retained != null
                        range = projectionRange(request, requestedBasis)
                        log("requested", request, range, basis)
                        val regularIntraday = regular && frame.seconds <= Timeframe.DAY
                        val source = if (!regularIntraday) frame else if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
                        val response = fetchRange(source, range.start, range.end)
                        currentCoroutineContext().ensureActive()
                        val returned = response.nativeVersion
                        val current = feed.version()
                        log("returned", request, range, returned ?: current, returned = response.candles.size)
                        when {
                            returned?.seriesId != symbol || current?.ready != true ||
                                returned.priceBasis() != current.priceBasis() -> {
                                log("retry", request, range, current, "price_basis_or_coverage_changed", response.candles.size)
                            }
                            returned.priceBasis() != requestedBasis && retained != null ||
                                projectionRange(request, returned.priceBasis()) != range -> {
                                log("retry", request, range, current, "rebuild_retained_range", response.candles.size)
                            }
                            else -> {
                                val bars = (if (regularIntraday) aggregateRegularMinutes(symbol, frame, response.candles, range.start)
                                    else response.candles).filter {
                                    it.timeMs in range.start until range.end && (!regularIntraday || regularBucketEnd(it.timeMs, frame) <= range.end)
                                }.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                                val patch = request.patch && request.before?.priceBasis() == returned.priceBasis() &&
                                    response.verifiedCoverage.any { it.start <= range.start && it.end >= range.end }
                                val lostOnPartialRebuild = replace && !patch && response.status != HistoricalRangeStatus.COMPLETE &&
                                    older.any { row -> bars.getOrNull(lowerBound(bars, row.timeMs))?.timeMs != row.timeMs }
                                if (bars.isEmpty() && !replace && response.status == HistoricalRangeStatus.COMPLETE) {
                                    val edge = attempted ?: request.range.end
                                    emptySearch = edge to (response.nextBefore ?: range.start)
                                    history.cursor = response.nextBefore
                                    demand = null
                                    attempted = null
                                    notice = "已查询的区间未返回 K 线，继续向左拖动可查询更早日期。"
                                    log("notCommitted", request, range, returned, "source_returned_no_bars", response.candles.size)
                                    return@launch
                                }
                                if ((bars.isEmpty() && !patch) || (request.patch && !patch) || lostOnPartialRebuild || response.status == HistoricalRangeStatus.SOURCE_LIMIT ||
                                    response.status == HistoricalRangeStatus.RETRY) {
                                    notice = response.warning ?: "该区间暂时没有可核实的历史 K 线。"
                                    log("notCommitted", request, range, returned,
                                        if (lostOnPartialRebuild) "incomplete_rebuild" else "no_usable_data", response.candles.size)
                                    demand = null
                                    if (replace) rebaseFailed = returned.priceBasis()
                                    if (response.status == HistoricalRangeStatus.SOURCE_LIMIT) history.sourceStart = range.end
                                    else attempted = null
                                } else {
                                    val projection = Projection(request, range, returned, bars, replace, response.candles.size, response.warning,
                                        response.verifiedCoverage, response.nextBefore, connected = response.connectedCoverage, gaps = response.missingCoverage)
                                    if (recent.isNotEmpty() && observed?.let { it.ready && it.priceBasis() == returned.priceBasis() } == true)
                                        commitNative(projection)
                                    else {
                                        staged = projection
                                        progress = "正在同步历史页与图表价格基准…"
                                    }
                                }
                                return@launch
                            }
                        }
                    }
                    delay(150L * (retry + 1))
                }
                retryAfter = feed.version()?.takeIf { it.ready }
                progress = "等待行情版本稳定，稍后继续加载早期历史。"
                log("deferred", request, range, retryAfter, "waiting_for_consistent_basis")
            } catch (cancel: CancellationException) {
                log("cancelled", request, range, feed.version(), cancellationReason ?: "scope_cancelled")
                throw cancel
            } catch (_: Exception) {
                demand = null
                attempted = null
                notice = "更早历史加载失败，请稍后重新拖动重试。"
                log("notCommitted", request, range, feed.version(), "request_failed")
            }
        }
    }

    private fun commitNative(page: Projection) {
        val earliestBefore = earliestDisplayed()
        previous = recent.ifEmpty { previous }
        val end = previous.firstOrNull()?.timeMs ?: page.range.end
        val bars = page.candles.takeWhile { it.timeMs < end }
        history.missing = joinedHistorySpans(history.missing.flatMap { com.unitrading.broker.withoutHistoryGaps(it, page.coverage) } + page.gaps)
        val proof = page.connected
        val visibleEdge = history.viewportCoverage?.start ?: older.firstOrNull()?.timeMs ?: end
        if (proof != null && (page.restored && proof.end < visibleEdge || history.viewport.isNotEmpty())) {
            val viewport = history.viewportCoverage
            val adjoining = viewport != null && proof.end >= viewport.start && viewport.end >= proof.start
            history.viewport = mergeCandleHistory(if (adjoining) history.viewport else emptyList(), page.candles).takeLast(barLimit)
            history.viewportCoverage = if (adjoining) CandleHistorySpan(minOf(proof.start, viewport!!.start), maxOf(proof.end, viewport.end)) else proof
            previousVersion = page.version
            demand = null
            staged = null
            attempted = null
            history.changed()
            log("viewportRestoredFromDisk", page.request, page.range, page.version, returned = page.returnedBars, committed = page.candles.size)
            return
        }
        val existing = if (page.request.patch && page.request.before?.priceBasis() == page.version.priceBasis())
            older.filterNot { it.timeMs in page.range.start until page.range.end } else if (page.replace) emptyList() else older
        val combined = mergeCandleHistory(existing, bars)
        val safeStart = history.missing.filter { it.start < end }.maxOfOrNull { it.end } ?: Long.MIN_VALUE
        older = combined.dropWhile { it.timeMs < safeStart }.takeLast((barLimit - previous.size).coerceAtLeast(0))
        previousVersion = observed ?: page.version
        val proved = page.coverage
        history.coverage = joinedHistorySpans((if (page.replace) emptyList() else history.coverage) + proved)
            .filter { it.end > (older.firstOrNull()?.timeMs ?: end) }
        history.cursor = page.nextBefore
        history.updatedAt = page.version.cachedThrough ?: page.candles.lastOrNull()?.timeMs
        history.changed()
        if (page.restored) attempted = null
        notice = page.warning
        demand = null
        staged = null
        emptySearch = null
        retryAfter = null
        rebaseFailed = null
        val committed = bars.size - lowerBound(bars, older.firstOrNull()?.timeMs ?: end)
        log(if (page.restored) "viewportRestoredFromDisk" else "committed", page.request, page.range, page.version, returned = page.returnedBars,
            committed = committed, earliestBefore = earliestBefore)
    }

    private fun earliestDisplayed() = older.firstOrNull()?.timeMs ?: previous.firstOrNull()?.timeMs

    private fun log(event: String, request: Demand? = null, range: CandleHistorySpan? = request?.range,
        after: NativeHistoryVersion? = observed, reason: String? = null, returned: Int = 0, committed: Int = 0,
        earliestBefore: Long? = earliestDisplayed()) {
        val feed = native ?: return
        feed.log(buildJsonObject {
            put("event", event)
            put("requestId", request?.id)
            put("loaderId", loaderId)
            put("chartIdentity", feed.chartIdentity)
            put("requestedFrom", range?.start)
            put("requestedUntil", range?.end)
            put("historyRevisionBefore", request?.before?.historyRevision)
            put("historyRevisionAfter", after?.historyRevision)
            put("ledgerRevisionBefore", request?.before?.ledgerRevision)
            put("ledgerRevisionAfter", after?.ledgerRevision)
            put("historyCoverageStartBefore", request?.before?.coverageStart)
            put("historyCoverageStartAfter", after?.coverageStart)
            put("loaderCreated", event == "loaderCreated")
            put("loaderDisposed", event == "loaderDisposed")
            put("cancellationReason", reason.takeIf { event == "cancelled" || event == "loaderDisposed" })
            put("reason", reason)
            put("returnedBars", returned)
            put("committedBars", committed)
            put("earliestDisplayedBefore", earliestBefore)
            put("earliestDisplayedAfter", earliestDisplayed().takeUnless { event == "loaderDisposed" })
        })
    }

    fun dispose(reason: String = "chart_closed") {
        if (disposed) return
        disposed = true
        cancellationReason = reason
        staged?.let { log("notCommitted", it.request, it.range, it.version, reason, it.returnedBars) }
        job?.cancel()
        if (leased) { leased = false; history.release() }
        log("loaderDisposed", demand, reason = reason)
    }

    private fun prepend(page: List<Candle>) {
        older = mergeCandleHistory(page, older).takeLast((barLimit - previous.size).coerceAtLeast(0))
    }
}
