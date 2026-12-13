package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.HistoricalRangeResult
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

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs ?: return
        if (older.isNotEmpty() && previous.isNotEmpty() && first > previous.first().timeMs) {
            val displaced = previous.takeWhile { it.timeMs < first }
            if (displaced.isNotEmpty()) older = mergeCandleHistory(older, displaced)
        }
        previous = current
    }

    fun displayed(recent: List<Candle>): List<Candle> {
        val available = recent.ifEmpty { previous }
        return if (older.isEmpty()) available else mergeCandleHistory(older, available)
    }

    fun request(before: Long) {
        if (awaitingBoundary || before <= earliest || job?.isActive == true || attempted == before) return
        if (unified && (broker.seriesVersion(symbol) != basis || older.firstOrNull()?.timeMs?.let { before > it } == true)) return
        attempted = before
        notice = "正在读取更早的历史 K 线…"
        job = scope.launch {
            try {
                val regularIntraday = regular && frame.seconds <= Timeframe.DAY
                val saved = if (useCache) broker.cachedHistory(symbol, frame, regularIntraday) else null
                var cached = emptyList<Candle>()
                val connected = saved?.coverage?.lastOrNull { it.start < before && it.end >= before }
                if (saved != null && connected != null) {
                    val until = lowerBound(saved.candles, before)
                    val from = maxOf(0, until - 3_000, lowerBound(saved.candles, connected.start))
                    if (unified && broker.seriesVersion(symbol) != basis) return@launch
                    if (from < until) {
                        cached = saved.candles.subList(from, until)
                        older = mergeCandleHistory(cached, older)
                    }
                    if (cached.isNotEmpty() && (!unified || cached.size >= 3_000)) {
                        notice = null
                        return@launch
                    }
                }
                val source = if (regularIntraday) if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else frame
                val day = 86_400_000L
                val window = if (regularIntraday) (if (frame.isSeconds) day else 14 * day) else (frame.millis * 3_000L).coerceIn(day, 180 * day)
                var end = cached.firstOrNull()?.timeMs ?: before
                val floor = if (cached.isEmpty()) earliest else maxOf(earliest, before - window)
                if (end <= floor) { notice = null; return@launch }
                var found = emptyList<Candle>()
                var attempts = 0
                while (found.isEmpty() && end > floor && attempts++ < 3) {
                    val start = (end - window).coerceAtLeast(0L).let { if (regularIntraday) it / day * day else it }.coerceAtLeast(floor)
                    val response = fetchRange(source, start, end)
                    if (unified && broker.seriesVersion(symbol) != basis) return@launch
                    if (unified && !response.cacheable) {
                        val partial = if (regularIntraday) aggregateRegularMinutes(symbol, frame, response.candles, start)
                            .filter { regularBucketEnd(it.timeMs, frame) <= end } else response.candles
                        if (partial.isNotEmpty()) older = mergeCandleHistory(partial, older, 50_000)
                        awaitingBoundary = response.awaitingBoundary
                        attempted = null
                        notice = response.warning ?: "连续历史尚未核实，请重试"
                        return@launch
                    }
                    check(response.cacheable) { response.warning ?: "数据源无法确认更早历史" }
                    found = if (regularIntraday) aggregateRegularMinutes(symbol, frame, response.candles, start)
                        else response.candles
                    found = found.filter { it.timeMs in start until end }.distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                    if (found.isNotEmpty()) {
                        val closed = if (regularIntraday) found.filter { regularBucketEnd(it.timeMs, frame) <= end } else found
                        if (regularIntraday) found = closed
                        if (useCache) try {
                            val span = CandleHistorySpan(start, end)
                            if (writeCache != null) writeCache.invoke(span, closed, regularIntraday)
                            else broker.cacheHistory(symbol, frame, span, closed, regularIntraday)
                        }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* The page can still be displayed. */ }
                    }
                    end = start
                }
                if (found.isEmpty()) notice = if (cached.isEmpty()) "券商未返回更早的历史 K 线。" else null
                else {
                    if (unified && broker.seriesVersion(symbol) != basis) return@launch
                    older = if (unified) mergeCandleHistory(found.takeLast(3000 - cached.size), older, 50_000) else mergeCandleHistory(found, older)
                    notice = null
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { attempted = null; notice = "更早历史加载失败，请稍后重新拖动重试。" }
        }
    }

    fun dispose() { job?.cancel(); attempted = null }

}
