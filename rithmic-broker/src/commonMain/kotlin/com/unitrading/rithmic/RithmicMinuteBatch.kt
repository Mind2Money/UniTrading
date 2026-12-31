package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal data class MinuteReply(val rows: List<Candle>, val revision: Long)

/** Exact M1 reviews only. Collapse overlapping windows queued in the same dispatch
 * turn (e.g. simultaneous M5 and H1 closes). No TTL reuse on a deliberate retry. */
internal class RithmicMinuteBatch {
    private class Batch(val symbol: String, val epoch: Long, val owner: Any, val retry: Int,
                        var span: CandleHistorySpan) {
        val reply = CompletableDeferred<MinuteReply?>()
        var sent = false
        val revision = cacheRevision()

        fun covers(other: CandleHistorySpan): Boolean {
            if (sent) return span.start <= other.start && span.end >= other.end
            if (other.start > span.end || other.end < span.start) return false
            val union = CandleHistorySpan(minOf(span.start, other.start), maxOf(span.end, other.end))
            if (union.end - union.start > 899 * 60_000L) return false
            span = union
            return true
        }
    }

    private val guard = Mutex()
    private val pending = mutableSetOf<Batch>()

    suspend fun read(symbol: String, epoch: Long, owner: Any, retry: Int, span: CandleHistorySpan,
                     fetch: suspend (CandleHistorySpan) -> List<Candle>?): MinuteReply? {
        var leader = false
        val batch = guard.withLock {
            pending.firstOrNull { it.symbol == symbol && it.epoch == epoch && it.owner === owner &&
                it.retry == retry && it.covers(span) } ?: Batch(symbol, epoch, owner, retry, span).also {
                pending.add(it)
                leader = true
            }
        }
        if (leader) {
            try {
                yield()
                val window = guard.withLock { batch.sent = true; batch.span }
                val rows = fetch(window)
                batch.reply.complete(rows?.let { MinuteReply(it, batch.revision) })
            } finally {
                // The caller may have closed just one panel. Other panels can retry.
                withContext(NonCancellable) {
                    guard.withLock { pending.remove(batch) }
                    batch.reply.complete(null)
                }
            }
        }
        val reply = batch.reply.await() ?: return null
        return reply.copy(rows = reply.rows.filter { it.timeMs in span.start until span.end })
    }
}
