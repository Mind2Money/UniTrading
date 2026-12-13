package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

internal fun historyFailure(error: Throwable) = when {
    error is TimeoutCancellationException -> "TIMEOUT"
    error is CancellationException -> "CANCELLED"
    error is TradovateRemoteException && error.status in listOf(401,403) -> "PERMISSION_DENIED"
    error is TradovateRemoteException && error.status == 429 ||
        error.message.orEmpty().let { "限流" in it || "simultaneous chart" in it || "rate limit" in it.lowercase() } -> "RATE_LIMIT"
    error is TradovateRemoteException -> "BROKER_${error.status}"
    error.message?.contains("历史行情处于延迟模式") == true -> "PERMISSION_DENIED"
    error.message?.contains("历史通道缺失") == true -> "HISTORY_CHANNEL_MISSING"
    error.message?.contains("未能取消") == true -> "CANCEL_UNCONFIRMED"
    else -> "REQUEST_FAILED"
}

internal fun historyWarning(reason: String) = when(reason) {
    "TIMEOUT" -> "历史响应超时"
    "RATE_LIMIT" -> "历史请求受限"
    "PERMISSION_DENIED" -> "没有所需行情权限"
    "PARSE_ERROR" -> "历史数据格式或时间标签无效"
    "BUDGET_EXHAUSTED" -> "已达本次历史读取限额"
    "NO_PROGRESS" -> "历史回包没有向前推进"
    "CANCEL_UNCONFIRMED" -> "历史订阅取消尚未确认"
    else -> "历史读取未完成（$reason）"
} + "，已保留有效行情，可重试"

/** Merge adjacent writes outside the request/paint path. Disjoint spans stay separate. */
internal class HistoryWrites(private val scope: CoroutineScope) {
    private data class Pending(val id: String, val cache: CandleCache, val key: Pair<String,Timeframe>,
        val span: CandleHistorySpan, val bars: List<Candle>, val time: Long)
    private val guard = Mutex()
    private val writer = Mutex()
    private val pending = mutableListOf<Pending>()
    private var worker: Job? = null
    var lastWriteMs = 0L
        private set

    suspend fun save(id: String, cache: CandleCache, key: Pair<String,Timeframe>,
        span: CandleHistorySpan, bars: List<Candle>, time: Long) {
        if (bars.isEmpty()) return
        val full = guard.withLock {
            val index = pending.indexOfLast { it.id == id && it.key == key &&
                it.span.start <= span.end && it.span.end >= span.start && it.bars.size + bars.size <= 6000 }
            if (index < 0) pending.add(Pending(id,cache,key,span,bars,time))
            else {
                val old = pending[index]
                pending[index] = old.copy(span = CandleHistorySpan(minOf(old.span.start,span.start),maxOf(old.span.end,span.end)),
                    bars = mergeCandleHistory(old.bars,bars),time = time)
            }
            if (worker == null) worker = scope.launch { delay(30); flush() }
            pending.size >= 16
        }
        if (full) flush()
    }

    suspend fun flush() = writer.withLock {
        while (true) {
            val item = guard.withLock {
                if (pending.isEmpty()) { worker = null; null } else pending.removeAt(0)
            } ?: break
            val start = TimeSource.Monotonic.markNow()
            try { item.cache.saveRange(item.key,item.bars,item.span,item.time) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* The verified memory copy remains available. */ }
            lastWriteMs = start.elapsedNow().inWholeMilliseconds
        }
    }
}

/** A bounded trace for one range, containing only chart parameters and counters. */
internal class PageTrace : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PageTrace>
    private val events = kotlinx.coroutines.flow.MutableStateFlow<List<kotlinx.serialization.json.JsonObject>>(emptyList())
    val batches get() = events.value
    fun record(item: kotlinx.serialization.json.JsonObject) {
        while (true) {
            val seen = events.value
            if (events.compareAndSet(seen, (seen + item).takeLast(256))) return
        }
    }
}
