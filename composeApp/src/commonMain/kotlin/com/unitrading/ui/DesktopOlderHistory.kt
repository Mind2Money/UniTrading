package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.broker.HistoricalRangeStatus
import com.unitrading.broker.NativeHistoryVersion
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

/** A recent snapshot can rebuild without changing any prices in pages already on screen. */
internal fun NativeHistoryVersion.paginationVersion() = copy(ready = true, routeGeneration = 0, sourceRevisionFingerprint = 0)

/** Additional pages are temporary: the broker's recent, bounded cache stays anchored to the latest bars. */
internal class DesktopOlderHistory(private val broker: BrokerPlugin, private val symbol: String, private val frame: Timeframe,
    private val regular: Boolean, private val scope: CoroutineScope, private val useCache: Boolean = true,
    private val fetchRange: suspend (Timeframe, Long, Long) -> HistoricalRangeResult = { source, from, until ->
        broker.historicalRange(symbol, source, from, until)
    },
    private val writeCache: (suspend (CandleHistorySpan, List<Candle>, Boolean) -> Unit)? = null,
    private val earliest: Long = 0L, private val barLimit: Int = Int.MAX_VALUE) {
    var older by mutableStateOf(emptyList<Candle>())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    private var previous = emptyList<Candle>()
    private var job: Job? = null
    private var attempted: Long? = null
    private var emptySearch: Pair<Long, Long>? = null

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs ?: return
        if (older.isNotEmpty() && previous.isNotEmpty() && first > previous.first().timeMs) {
            val displaced = previous.takeWhile { it.timeMs < first }
            if (displaced.isNotEmpty()) older = mergeCandleHistory(older, displaced)
                .takeLast((barLimit - current.size).coerceAtLeast(0))
        }
        previous = current
    }

    fun displayed(recent: List<Candle>): List<Candle> {
        val available = recent.ifEmpty { previous }
        return if (older.isEmpty()) available else mergeCandleHistory(older, available)
    }

    fun request(before: Long) {
        if (before <= earliest || job?.isActive == true || attempted == before) return
        if (older.size >= barLimit - previous.size) {
            notice = "已达到图表可保留的历史 K 线数量上限。"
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

    fun dispose() { job?.cancel() }

    private fun prepend(page: List<Candle>) {
        older = mergeCandleHistory(page, older).takeLast((barLimit - previous.size).coerceAtLeast(0))
    }
}
