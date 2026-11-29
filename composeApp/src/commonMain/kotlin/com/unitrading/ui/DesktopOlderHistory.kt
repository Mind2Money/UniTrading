package com.unitrading.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Additional pages are temporary: the broker's recent, bounded cache stays anchored to the latest bars. */
internal class DesktopOlderHistory(private val broker: BrokerPlugin, private val symbol: String, private val frame: Timeframe,
    private val regular: Boolean, private val scope: CoroutineScope) {
    var older by mutableStateOf(emptyList<Candle>())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    private var previous = emptyList<Candle>()
    private var job: Job? = null
    private var attempted: Long? = null

    /** Keep bars evicted by the rolling recent window while a user is looking at older pages. */
    fun retainDisplaced(current: List<Candle>) {
        val first = current.firstOrNull()?.timeMs
        if (older.isNotEmpty() && first != null && previous.isNotEmpty() && first > previous.first().timeMs) {
            val displaced = previous.takeWhile { it.timeMs < first }
            if (displaced.isNotEmpty()) older = merge(older, displaced)
        }
        previous = current
    }

    fun displayed(recent: List<Candle>): List<Candle> = if (older.isEmpty()) recent else merge(older, recent)

    fun request(before: Long) {
        if (before <= 0 || job?.isActive == true || attempted == before) return
        attempted = before
        notice = "正在读取更早的历史 K 线…"
        job = scope.launch {
            try {
                val regularIntraday = regular && frame.seconds <= Timeframe.DAY
                val source = if (regularIntraday) if (frame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else frame
                val day = 86_400_000L
                val window = if (regularIntraday) (if (frame.isSeconds) day else 14 * day) else (frame.millis * 3_000L).coerceIn(day, 180 * day)
                var end = before
                var found = emptyList<Candle>()
                var attempts = 0
                while (found.isEmpty() && end > 0 && attempts++ < 3) {
                    val start = (end - window).coerceAtLeast(0L).let { if (regularIntraday) it / day * day else it }
                    val response = broker.historicalRange(symbol, source, start, end)
                    check(response.cacheable) { response.warning ?: "数据源无法确认更早历史" }
                    found = if (regularIntraday) aggregateRegularMinutes(symbol, frame, response.candles, start)
                        else response.candles
                    found = found.filter { it.timeMs < before }
                    end = start
                }
                if (found.isEmpty()) notice = "券商未返回更早的历史 K 线。"
                else {
                    older = merge(found, older)
                    notice = null
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { attempted = null; notice = "更早历史加载失败，请稍后重新拖动重试。" }
        }
    }

    fun dispose() { job?.cancel() }

    private fun merge(older: List<Candle>, newer: List<Candle>): List<Candle> =
        (older + newer).associateBy(Candle::timeMs).values.sortedBy(Candle::timeMs)
}
