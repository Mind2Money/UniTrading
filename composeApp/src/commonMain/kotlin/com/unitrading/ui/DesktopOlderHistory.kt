package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.HistoryProgress
import kotlinx.coroutines.withContext
import com.unitrading.broker.lowerBound
import com.unitrading.broker.mergeCandleHistory
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Additional pages are temporary: the broker's recent, bounded cache stays anchored to the latest bars. */
internal class DesktopOlderHistory(private val broker: BrokerPlugin, private val symbol: String, private val frame: Timeframe,
    private val regular: Boolean, private val scope: CoroutineScope, private val useCache: Boolean = true,
    private val fetchRange: suspend (Timeframe, Long, Long) -> HistoricalRangeResult = { source, from, until ->
        broker.historicalRange(symbol, source, from, until)
    },
    private val writeCache: (suspend (CandleHistorySpan, List<Candle>, Boolean) -> Unit)? = null,
    private val earliest: Long = 0L) {
    var older by mutableStateOf(emptyList<Candle>())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    private val unified = symbol.endsWith("1!")
    private val basis = broker.seriesVersion(symbol)
    private var previous = emptyList<Candle>()
    private var job: Job? = null
    private var awaitingBoundary = false
    private var attempted: Long? = null
    private var failedAt: Long? = null
    private var sourceLimit: Long? = null
    var detached by mutableStateOf(false)
        private set
    var canRetry by mutableStateOf(false)
        private set

    private fun prepend(rows: List<Candle>) {
        if (rows.isEmpty()) return
        val merged = mergeCandleHistory(rows, older)
        // Drop the far right edge when browsing deep history. Never bridge it to the live tail.
        val capacity = if (frame.isSeconds) 180_000 else 50_000
        if (unified && merged.size > capacity) {
            detached = true
            older = merged.take(capacity)
        } else older = merged
    }

    fun recent() {
        dispose()
        older = emptyList()
        detached = false
        sourceLimit = null
        notice = null
    }

    fun retry() {
        val edge = failedAt ?: return
        if (job?.isActive == true) return
        request(edge,manual = true)
    }

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs ?: return
        if (!detached && older.isNotEmpty() && previous.isNotEmpty() && first > previous.first().timeMs) {
            val displaced = previous.takeWhile { it.timeMs < first }
            if (displaced.isNotEmpty()) prepend(displaced)
        }
        previous = current
    }

    fun displayed(recent: List<Candle>): List<Candle> {
        val available = recent.ifEmpty { previous }
        return if (detached) older else if (older.isEmpty()) available else mergeCandleHistory(older, available)
    }

    fun request(before: Long, manual: Boolean = false) {
        if (before <= earliest || job?.isActive == true || sourceLimit == before || awaitingBoundary && !manual) return
        fun valid() = !unified || broker.seriesVersion(symbol) == basis
        if (!valid() || unified && older.firstOrNull()?.timeMs?.let { before > it } == true) return
        attempted = before
        canRetry = false
        var stop = "READING"
        var hits = 0
        var cursor = before
        fun report() {
            if (!unified) return
            val visible = displayed(previous)
            broker.historyPageState(symbol,frame,regular,attempted,awaitingBoundary,
                visible.firstOrNull()?.timeMs,visible.size,detached,stop,cursor,hits)
        }
        report()
        notice = "正在读取更早的历史 K 线…"
        job = scope.launch {
            try {
                if (manual) {
                    awaitingBoundary = false
                    broker.retryHistoricalEvidence(symbol)
                    if (!valid()) return@launch
                }
                val rth = regular && frame.seconds <= Timeframe.DAY
                val saved = if (useCache) broker.cachedHistory(symbol,frame,rth) else null
                val connected = saved?.coverage?.lastOrNull { it.start < before && it.end >= before }
                if (!valid()) return@launch
                if (saved != null && connected != null) {
                    val until = lowerBound(saved.candles,before)
                    val from = maxOf(0,until-3000,lowerBound(saved.candles,connected.start))
                    if (from < until) {
                        val cached = saved.candles.subList(from,until)
                        hits = cached.size
                        prepend(cached)
                        cursor = cached.first().timeMs
                        if (!unified || hits == 3000) {
                            stop = "TARGET_REACHED"
                            notice = null
                            return@launch
                        }
                    }
                }
                val source = if (rth) if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else frame
                val day = 86_400_000L
                val window = if (rth) (if (frame.isSeconds) day else 14*day) else (frame.millis*3000L).coerceIn(day,180*day)
                val floor = if (hits == 0) earliest else maxOf(earliest,before-window)
                var end = cursor
                var probes = 0
                // RTH and second charts page by the original session window, not the cache count.
                val limit = if (unified && !rth && !frame.isSeconds) 3000-hits else null
                while (end > floor && probes++ < 3) {
                    val start = (end-window).coerceAtLeast(0).let { if (rth) it/day*day else it }.coerceAtLeast(floor)
                    fun select(rows: List<Candle>, covered: Long): List<Candle> {
                        val bars = if (rth) aggregateRegularMinutes(symbol,frame,rows,covered)
                            .filter { regularBucketEnd(it.timeMs,frame) <= end } else rows
                        return bars.filter { it.timeMs in covered until end }.distinctBy { it.timeMs }
                            .sortedBy { it.timeMs }.let { if (limit == null) it else it.takeLast(limit) }
                    }
                    val response = if (unified) withContext(HistoryProgress { batch ->
                        if (valid() && !rth && batch.isNotEmpty()) prepend(select(batch,start))
                    }) { fetchRange(source,start,end) } else fetchRange(source,start,end)
                    if (!valid()) return@launch
                    hits += response.cacheHits
                    val covered = if (response.cacheable) start else response.nextBefore ?: response.candles.firstOrNull()?.timeMs ?: end
                    val found = select(response.candles,covered.coerceIn(start,end))
                    stop = response.stopReason
                    if (found.isNotEmpty() && (response.cacheable || unified)) {
                        prepend(found)
                        cursor = found.first().timeMs
                        if (useCache) try {
                            val span = CandleHistorySpan(if (found.size == limit || !response.cacheable) cursor else start,end)
                            if (writeCache != null) writeCache.invoke(span,found,rth)
                            else broker.cacheHistory(symbol,frame,span,found,rth)
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* Keep the verified page on screen. */ }
                    }
                    if (stop == "SOURCE_LIMIT") {
                        sourceLimit = cursor
                        notice = "已到已核实的历史起点"
                        return@launch
                    }
                    if (!response.cacheable) {
                        awaitingBoundary = response.awaitingBoundary
                        notice = response.warning ?: "历史尚未核实，请重试"
                        canRetry = true
                        return@launch
                    }
                    if (found.isNotEmpty()) {
                        notice = null
                        return@launch
                    }
                    end = start
                }
                stop = if (hits == 0) "EMPTY_WINDOW" else "WINDOW_COMPLETE"
                canRetry = hits == 0
                notice = if (canRetry) "本次窗口未返回行情，可重试" else null
            } catch (cancel: CancellationException) {
                stop = "CANCELLED"
                notice = null
                throw cancel
            } catch (_: Exception) {
                stop = "REQUEST_FAILED"
                canRetry = true
                notice = "更早历史加载失败，请重试"
            } finally {
                attempted = null
                failedAt = if (canRetry) cursor else null
                if (valid()) report()
            }
        }
    }

    fun dispose() {
        job?.cancel()
        attempted = null
        awaitingBoundary = false
        if (!canRetry) notice = null
    }
}
