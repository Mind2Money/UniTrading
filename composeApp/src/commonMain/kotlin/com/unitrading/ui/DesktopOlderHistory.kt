package com.unitrading.ui

import com.unitrading.tradovate.ApiDiagnostics
import com.unitrading.tradovate.ApiSource
import com.unitrading.tradovate.HistoryStep
import com.unitrading.tradovate.traceOlderHistory
import com.unitrading.tradovate.observedHistory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.lowerBound
import com.unitrading.broker.mergeCandleHistory
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.chart.aggregateChartMinutes
import com.unitrading.chart.regularChartSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Additional pages are temporary: the broker's recent, bounded cache stays anchored to the latest bars. */
internal class DesktopOlderHistory(private val broker: BrokerPlugin, private val symbol: String, private val frame: Timeframe,
    private val regular: Boolean, private val scope: CoroutineScope, private val useCache: Boolean = true,
    private val fetchRange: (suspend (Timeframe, Long, Long) -> HistoricalRangeResult)? = null,
    private val writeCache: (suspend (CandleHistorySpan, List<Candle>, Boolean) -> Unit)? = null,
    private val earliest: Long = 0L,
    private val weeklyTarget: Int? = null) {
    var older by mutableStateOf(emptyList<Candle>())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    // Only a passive page (viewport restoration or first-week alignment) may
    // recover on its own. A user drag still arms exactly one page.
    private var passive = false
    private var alignment = false
    private var recovered = false
    var recoveryEdge by mutableStateOf<Long?>(null)
        private set

    fun recover(edge: Long) {
        if (disposed || recoveryEdge != edge || retryBefore != edge || job?.isActive == true) return
        recoveryEdge = null
        val left = older.firstOrNull()?.timeMs ?: previous.firstOrNull()?.timeMs
        if (left != edge) return
        recovered = true
        begin(edge, initial = alignment)
    }

    fun expireFailure(edge: Long) {
        if (retryBefore == edge) notice = null
    }

    private var previous = emptyList<Candle>()
    private var job: Job? = null
    private var attempted: Long? = null
    private var disposed = false
    private var initialChecked = false
    private var generation by mutableLongStateOf(0L)
    private var verifiedStart: Long? = null
    private var requireGesture = false
    var retryBefore by mutableStateOf<Long?>(null)
        private set

    private fun trace(step: HistoryStep, start: Long? = null, end: Long? = null) {
        if (!ApiDiagnostics.enabled) return
        val total = older.size + previous.size - (older.lastOrNull()?.let { lowerBound(previous, it.timeMs + 1) } ?: 0)
        traceOlderHistory(symbol, frame.seconds, regular, step, total,
            older.firstOrNull()?.timeMs ?: previous.firstOrNull()?.timeMs, attempted, job?.isActive == true, start, end)
    }

    /** The chart snapshots this action once, at drag start. A failure mid-drag cannot arm that drag. */
    fun dragAction(): ((Long) -> Unit)? {
        val failed = retryBefore
        if (weeklyTarget != null) {
            val atStart = generation
            return { before ->
                trace(HistoryStep.DRAG, end = before)
                if (atStart == generation) request(before)
            }
        }
        if (failed == null && !ApiDiagnostics.enabled) return null
        return { before ->
            trace(HistoryStep.DRAG, end = before)
            if (failed == before && retryBefore == before) request(before)
        }
    }

    fun wheelAction(): ((Long) -> Unit)? = if (weeklyTarget != null) dragAction() else null

    private fun failed(before: Long, message: String, reason: HistoryStep) {
        attempted = null
        retryBefore = before
        if (passive && !recovered && reason != HistoryStep.EMPTY_WINDOWS) recoveryEdge = before
        notice = message
        trace(reason, end = before)
    }

    private fun secondsSession(at: Long): CmeElectronicSession? {
        val calendar = broker.market.value.sessionCalendar?.takeIf { it.ready }
        val hours = calendar?.let {
            val contract = if (symbol.startsWith("@")) broker.instruments.firstOrNull { spec ->
                spec.symbol == symbol
            }?.executionSymbol else symbol
            it.byContract[contract]
        }
        return tradingSessionAtOrBefore(symbol, at, regular, hours.orEmpty())
    }

    private fun pageFloor(time: Long): Long = if (frame.isSeconds)
        secondsSession(time)?.takeIf { it.contains(time) }?.openMs ?: time
    else tradingWeekStart(time, frame, regular)

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs ?: return
        if ((older.isNotEmpty() || weeklyTarget != null && initialChecked) &&
            previous.isNotEmpty() && first > previous.first().timeMs) {
            // Keep a live, untouched chart bounded by its current left-hand session or week. Explicit
            // panning keeps displaced bars, including pages beyond the persisted cache size.
            val floor = if (weeklyTarget != null && !requireGesture && job?.isActive != true)
                pageFloor(first) else 0L
            if (floor > 0) {
                if (older.firstOrNull()?.timeMs?.let { it < floor } == true)
                    older = older.drop(lowerBound(older, floor))
                if (verifiedStart?.let { it < floor } == true) verifiedStart = null
            }
            val displaced = previous.subList(lowerBound(previous, floor), lowerBound(previous, first))
            if (displaced.isNotEmpty()) older = mergeCandleHistory(older, displaced)
        }
        previous = current
        // A late initial download may have filled the requested left edge already.
        if (retryBefore?.let { first < it } == true) {
            retryBefore = null
            recoveryEdge = null
            notice = null
            if (passive) requireGesture = false
        }
    }

    fun displayed(recent: List<Candle>): List<Candle> {
        val available = recent.ifEmpty { previous }
        return if (older.isEmpty()) available else mergeCandleHistory(older, available)
    }

    /** Called after retaining the visible series. Never expand a 256-bar first paint or a background list. */
    fun alignInitialWeek() {
        val target = weeklyTarget ?: return
        if (disposed || initialChecked || previous.size < target) return
        initialChecked = true
        val edge = previous.first().timeMs
        if (edge > earliest && pageFloor(edge) < edge)
            begin(edge, initial = true)
    }

    fun request(before: Long, automatic: Boolean = false) {
        if (automatic && requireGesture) return trace(HistoryStep.WAIT_FOR_DRAG, end = before)
        begin(before, automatic)
    }

    private fun begin(before: Long, automatic: Boolean = false, initial: Boolean = false) {
        if (disposed || !scope.isActive) return trace(HistoryStep.DISPOSED, end = before)
        if (job?.isActive == true) return trace(HistoryStep.BUSY, end = before)
        if (before <= earliest || attempted == before) return trace(HistoryStep.DUPLICATE, end = before)
        if (automatic && retryBefore == before) return trace(HistoryStep.WAIT_FOR_DRAG, end = before)
        if (weeklyTarget != null) {
            initialChecked = true
            generation++
            // A short page (e.g. five daily bars) can leave the viewport inside the trigger zone.
            // The next page needs a new pan, not just a re-composition of the changed history.
            if (!initial) requireGesture = true
        }
        recoveryEdge = null
        passive = initial || automatic
        alignment = initial
        // Install the owner before launch, even with an immediate dispatcher or a synchronous cache hit.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            attempted = before
            retryBefore = null
            if (!initial) notice = "正在读取更早的历史 K 线…"
            try {
                trace(HistoryStep.START, end = before)
                val regularIntraday = regular && (frame.seconds <= Timeframe.DAY || frame == Timeframe.W1)
                val saved = if (useCache) broker.cachedHistory(symbol, frame, regularIntraday) else null
                ensureActive()
                if (weeklyTarget != null || frame == Timeframe.W1) {
                    readCalendarPage(before, regularIntraday, saved, initial)
                    return@launch
                }
                val connected = saved?.coverage?.lastOrNull { it.start < before && it.end >= before }
                if (saved != null && connected != null) {
                    val until = lowerBound(saved.candles, before)
                    val from = maxOf(0, until - 3_000, lowerBound(saved.candles, connected.start))
                    if (from < until) {
                        older = mergeCandleHistory(saved.candles.subList(from, until), older)
                        notice = null
                        trace(HistoryStep.CACHE_HIT, end = before)
                        return@launch
                    }
                }
                val source = if (regularIntraday) if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else frame
                val day = 86_400_000L
                val window = if (regularIntraday) (if (frame.isSeconds) day else 14 * day) else (frame.millis * 3_000L).coerceIn(day, 180 * day)
                var end = before
                var found = emptyList<Candle>()
                var attempts = 0
                while (found.isEmpty() && end > earliest && attempts++ < 3) {
                    val start = (end - window).coerceAtLeast(0L).let { if (regularIntraday) it / day * day else it }.coerceAtLeast(earliest)
                    val response = fetchRange?.invoke(source, start, end)
                        ?: broker.observedHistory(symbol, source, start, end, ApiSource.USER)
                    ensureActive()
                    if (!response.cacheable) {
                        failed(before, "更早历史加载失败，请稍后重新拖动重试。", HistoryStep.INCOMPLETE)
                        return@launch
                    }
                    found = if (regularIntraday) aggregateChartMinutes(symbol, frame, response.candles, start)
                        else response.candles
                    found = found.filter { it.timeMs in start until end }.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                    if (found.isNotEmpty()) {
                        val closed = if (regularIntraday) found.filter { bar ->
                            regularChartSession(symbol, bar.timeMs)?.bucketEnd(bar.timeMs, frame)?.let { it <= end } == true
                        } else found
                        if (regularIntraday) found = closed
                        save(start, end, closed, regularIntraday)
                    }
                    end = start
                }
                if (found.isEmpty()) failed(before, "券商未返回更早的历史 K 线，可重新拖动重试。", HistoryStep.EMPTY_WINDOWS)
                else {
                    older = mergeCandleHistory(found, older)
                    notice = null
                    trace(HistoryStep.MERGED, end, before)
                }
            } catch (cancel: CancellationException) {
                if (job === owner) {
                    attempted = null
                    notice = null
                    trace(HistoryStep.CANCELLED, end = before)
                }
                throw cancel
            } catch (_: Exception) {
                ensureActive()
                if (job === owner) failed(before, "更早历史加载失败，请稍后重新拖动重试。", HistoryStep.FAILED)
            } finally {
                if (job === owner) {
                    job = null
                    trace(HistoryStep.FINISHED, end = before)
                }
            }
        }
        job = task
        task.start()
    }

    private suspend fun save(start: Long, end: Long, closed: List<Candle>, rth: Boolean) {
        if (useCache) try {
            val span = CandleHistorySpan(start, end)
            if (writeCache != null) writeCache.invoke(span, closed, rth)
            else broker.cacheHistory(symbol, frame, span, closed, rth)
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { trace(HistoryStep.CACHE_WRITE_FAILED, start, end) }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun readCalendarPage(before: Long, rth: Boolean,
        saved: CachedCandleHistory?, initial: Boolean) {
        // A verified prefix may have no trade at the exact open. Do not request it twice.
        val edge = minOf(before, verifiedStart ?: before)
        val page = if (frame.isSeconds) {
            secondsSession(edge - 1)?.let { CandleHistorySpan(it.openMs, minOf(edge, it.closeMs)) }
        } else CandleHistorySpan(tradingWeekStart(edge - 1, frame, rth), edge)
        if (page == null || page.end <= maxOf(earliest, page.start)) {
            failed(before, "券商未返回更早的历史 K 线，可重新拖动重试。", HistoryStep.EMPTY_WINDOWS)
            return
        }
        val start = page.start.coerceAtLeast(earliest)
        val end = page.end
        val span = saved?.coverage?.lastOrNull { it.start < end && it.end >= end }
        val split = span?.start?.coerceAtLeast(start) ?: end
        val cached = if (saved != null && span != null) saved.candles.subList(
            lowerBound(saved.candles, split), lowerBound(saved.candles, end)) else emptyList()
        val fresh = if (split == start) {
            trace(HistoryStep.CACHE_HIT, start, end)
            emptyList()
        } else {
            val source = if (!rth) frame else if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
            val response = fetchRange?.invoke(source, start, split) ?: broker.observedHistory(
                symbol, source, start, split, if (initial) ApiSource.PRELOAD else ApiSource.USER)
            currentCoroutineContext().ensureActive()
            if (!response.cacheable) {
                failed(before, "更早历史加载失败，请稍后重新拖动重试。", HistoryStep.INCOMPLETE)
                return
            }
            val rows = response.candles
            fun select(): List<Candle> {
                val bars = if (rth) aggregateChartMinutes(symbol, frame, rows, start) else rows
                return bars.filter { it.timeMs in start until split && (if (frame == Timeframe.W1)
                    it.timeMs + frame.millis <= split else !rth ||
                    regularChartSession(symbol, it.timeMs)?.bucketEnd(it.timeMs, frame)?.let { t -> t <= split } == true)
                }.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
            }
            val closed = if (rows.size > 10_000) withContext(Dispatchers.Default) { select() } else select()
            if (closed.isNotEmpty()) save(start, split, closed, rth)
            closed
        }
        currentCoroutineContext().ensureActive()
        if (fresh.isEmpty() && cached.isEmpty()) {
            // A short, confirmed empty prefix may precede a late first trade. Never infer
            // a permanent end, or skip an entire empty session or week after a transient empty reply.
            if (start == pageFloor(before) && before > start) verifiedStart = start
            if (initial) attempted = null
            else failed(before, "券商未返回更早的历史 K 线，可重新拖动重试。", HistoryStep.EMPTY_WINDOWS)
            return
        }
        verifiedStart = start
        older = mergeCandleHistory(mergeCandleHistory(fresh, cached), older)
        notice = null
        trace(HistoryStep.MERGED, start, end)
    }

    fun dispose() {
        disposed = true
        recoveryEdge = null
        job?.cancel()
        job = null
        attempted = null
        retryBefore = null
        notice = null
    }

}
