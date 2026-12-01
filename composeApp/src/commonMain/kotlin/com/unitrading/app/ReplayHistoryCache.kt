package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.time.Clock

private const val DAY_MS = 86_400_000L

internal data class ReplayLoadedHistory(val result: HistoricalRangeResult, val cacheHits: Int, val downloaded: Int)

/** The replay clock consumes ETH source bars even when a chart displays RTH, so a session toggle can reuse the same clock. */
internal class ReplayHistoryCache(private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
    private val permits = Semaphore(2)
    private val resetLock = Mutex()
    private var generation = 0L
    private var allResetAt = 0L
    private val symbolResetAt = mutableMapOf<String, Long>()
    private val brokerResetAt = mutableMapOf<String, Long>()
    private val brokerSymbolResetAt = mutableMapOf<Pair<String, String>, Long>()

    suspend fun invalidate(symbols: Set<String>?, brokers: Set<String>? = null) = resetLock.withLock {
        generation++
        if (brokers == null) {
            if (symbols == null) { allResetAt = generation; symbolResetAt.clear(); brokerResetAt.clear(); brokerSymbolResetAt.clear() }
            else symbols.forEach { symbolResetAt[it] = generation }
        } else for (broker in brokers) {
            if (symbols == null) brokerResetAt[broker] = generation
            else symbols.forEach { brokerSymbolResetAt[broker to it] = generation }
        }
    }

    private fun current(broker: String, symbol: String, started: Long) =
        started >= allResetAt && started >= (symbolResetAt[symbol] ?: 0L) &&
            started >= (brokerResetAt[broker] ?: 0L) && started >= (brokerSymbolResetAt[broker to symbol] ?: 0L)

    suspend fun load(broker: BrokerPlugin, symbol: String, frame: Timeframe, start: Long, end: Long,
        enabled: Boolean = true,
        progress: (finished: Int, total: Int, cached: Int) -> Unit = { _, _, _ -> }): ReplayLoadedHistory = coroutineScope {
        require(start >= 0 && start < end) { "历史数据日期范围无效" }
        val started = resetLock.withLock { generation }
        val cacheAllowed = candleCacheProviderForBroker(broker.descriptor.id) != CandleCacheProvider.RITHMIC
        val saved = if (cacheAllowed && enabled) broker.cachedHistory(symbol, frame) else CachedCandleHistory()
        val completeTime = now() - frame.millis
        val slices = withContext(Dispatchers.Default) {
            val missing = mutableListOf<CandleHistorySpan>()
            var cursor = start
            var hits = 0
            // Refresh the forming candle. For a closed bar, coverage includes intervals with no trades.
            for (span in saved.coverage) {
                val from = maxOf(start, span.start)
                val to = minOf(end, span.end, completeTime + 1)
                if (from >= to || to <= cursor) continue
                if (from > cursor) missing.add(CandleHistorySpan(cursor, from))
                cursor = to
                hits++
            }
            if (cursor < end) missing.add(CandleHistorySpan(cursor, end))
            val chunkSize = if (frame.isSeconds) 6 * 60 * 60 * 1000L else 30 * DAY_MS
            val chunks = missing.flatMap { span ->
                buildList {
                    var from = span.start
                    while (from < span.end) {
                        val to = from + minOf(chunkSize, span.end - from)
                        add(CandleHistorySpan(from, to))
                        from = to
                    }
                }
            }
            Triple(saved.candles.subList(lowerBound(saved.candles, start), lowerBound(saved.candles, end)), hits, chunks)
        }
        val (cached, hits, chunks) = slices
        val progressLock = Mutex()
        var finished = 0
        progress(0, chunks.size, hits)
        val results = chunks.map { span -> async {
            val response = permits.withPermit { broker.historicalRange(symbol, frame, span.start, span.end) }
            val result = withContext(Dispatchers.Default) {
                val raw = response.candles.filter { it.timeMs in span.start until span.end }
                    .distinctBy(Candle::timeMs).sortedBy(Candle::timeMs)
                response.copy(candles = raw)
            }
            progressLock.withLock { finished++; progress(finished, chunks.size, hits) }
            span to result
        } }.awaitAll()

        // Save adjacent successful pages together, so one large replay does not rewrite a chart cache for every page.
        var batch: CandleHistorySpan? = null
        val batchBars = mutableListOf<Candle>()
        suspend fun flush() {
            val span = batch ?: return
            val confirmedEnd = minOf(span.end, completeTime + 1)
            if (span.start < confirmedEnd) {
                val confirmed = batchBars.subList(0, lowerBound(batchBars, confirmedEnd))
                try {
                    resetLock.withLock {
                        if (current(broker.descriptor.id, symbol, started)) broker.cacheHistory(symbol, frame, CandleHistorySpan(span.start, confirmedEnd), confirmed)
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* A failed cache write must not discard the downloaded history. */ }
            }
            batch = null
            batchBars.clear()
        }
        if (cacheAllowed) {
            for ((span, response) in results) {
                if (batch?.end != span.start) flush()
                if (response.cacheable) {
                    batch = CandleHistorySpan(batch?.start ?: span.start, span.end)
                    batchBars.addAll(response.candles)
                } else flush()
            }
            flush()
        }
        check(resetLock.withLock { current(broker.descriptor.id, symbol, started) }) { "该品种的 K 线已清理，请重新加载回放" }
        withContext(Dispatchers.Default) {
            val fresh = results.flatMap { it.second.candles }
            val candles = mergeCandleHistory(cached, fresh)
            val warnings = results.mapNotNull { it.second.warning }.distinct()
            ReplayLoadedHistory(HistoricalRangeResult(candles, warnings.takeIf { it.isNotEmpty() }?.joinToString("；"),
                cacheable = results.all { it.second.cacheable }), hits, chunks.size)
        }
    }
}
