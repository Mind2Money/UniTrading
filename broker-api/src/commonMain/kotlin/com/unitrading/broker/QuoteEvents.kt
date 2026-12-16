package com.unitrading.broker

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional, bounded, read-only stream for local price monitors. A null symbol resets all baselines.
 * [timeMs] is the event time, distinct from Quote.timeMs (the older side of the order book for risk checks).
 */
data class QuoteEvent(val sequence: Long, val symbol: String?, val quote: Quote?, val timeMs: Long,
    val trade: Boolean, val book: Boolean, val snapshot: Boolean)

/** Called under the broker's market lock. A slow alert consumer must never block quotes or trading. */
class QuoteEvents {
    private val stream = MutableSharedFlow<QuoteEvent>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events = stream.asSharedFlow()
    private var sequence = 0L
    private val ready = MutableStateFlow(false)
    val connection = ready.asStateFlow()
    fun connected(value: Boolean) {
        if (ready.value == value) return
        ready.value = value
        stream.tryEmit(QuoteEvent(++sequence, null, null, 0L, false, false, true))
    }
    fun publish(symbol: String, quote: Quote?, timeMs: Long, trade: Boolean, book: Boolean, snapshot: Boolean = false) {
        if (ready.value && stream.subscriptionCount.value != 0) {
            stream.tryEmit(QuoteEvent(++sequence, symbol, quote, timeMs, trade, book, snapshot))
        }
    }
}
