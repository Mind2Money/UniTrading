package com.unitrading.tradovate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Like a semaphore, but choose the focused symbol when a permit actually becomes free. */
internal class PrioritySlots(private val limit: Int) {
    private class Waiter(val preferred: () -> Boolean, val urgent: Boolean) {
        val ready = CompletableDeferred<Unit>()
    }

    private val mutex = Mutex()
    private val waiting = mutableListOf<Waiter>()
    private var active = 0

    private var urgentBurst = 0

    // Bound consecutive hand-offs when ordinary work is also waiting.
    private fun nextIndex(): Int {
        val urgent = waiting.indexOfFirst { it.urgent }
        if (urgent >= 0) {
            val ordinary = waiting.indexOfFirst { !it.urgent }
            if (ordinary >= 0 && urgentBurst >= 8) {
                urgentBurst = 0
                return ordinary
            }
            urgentBurst = (urgentBurst + 1).coerceAtMost(8)
            return urgent
        }
        urgentBurst = 0
        return waiting.indexOfFirst { it.preferred() }.coerceAtLeast(0)
    }

    suspend fun urgentWaiting(): Boolean = mutex.withLock { waiting.any { it.urgent } }

    suspend fun <T> withPermit(preferred: () -> Boolean, urgent: Boolean = false, block: suspend () -> T): T {
        val waiter = Waiter(preferred, urgent)
        mutex.withLock {
            if (active < limit) {
                active++
                waiter.ready.complete(Unit)
            } else waiting.add(waiter)
        }
        try {
            waiter.ready.await()
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    // Cancellation before assignment removes only this waiter. After assignment
                    // we own the permit even if cancellation won the race with await().
                    if (!waiting.remove(waiter)) {
                        if (waiting.isEmpty()) { active--; urgentBurst = 0 }
                        else {
                            val next = nextIndex()
                            waiting.removeAt(next).ready.complete(Unit)
                        }
                    }
                }
            }
        }
    }
}

/** Per broker connection. Space starts, not replies. Slow requests may overlap. */
internal class TradovateRestQueue(private val clock: TimeSource = TimeSource.Monotonic) {
    private companion object {
        const val MAX_IN_FLIGHT = 8
        const val REST_INTERVAL_MS = 100L
        const val STANDARD_INTERVAL_MS = 300L
    }

    private val slots = PrioritySlots(MAX_IN_FLIGHT)
    // Leave room at the transport gate even if every history read is slow.
    private val readers = PrioritySlots(MAX_IN_FLIGHT - 2)
    private val standard = PrioritySlots(1)
    private val pace = PrioritySlots(1)
    private var lastStandard: TimeMark? = null
    private var lastRequest: TimeMark? = null

    private val flattening = MutableStateFlow(0)
    private val executions = MutableStateFlow(0)

    // Cover the whole command, including the WS confirmation between cancel and OCO.
    // A read releases all shared trade permits before waiting. Writes never wait for this flow.
    suspend fun <T> duringExecution(block: suspend () -> T): T {
        executions.update { it + 1 }
        try { return block() } finally { executions.update { it - 1 } }
    }

    suspend fun <T> duringFlatten(block: suspend () -> T): T {
        flattening.update { it + 1 }
        try { return block() } finally { flattening.update { it - 1 } }
    }

    // No lock or REST permit is held here. Bound the wait even with overlapping flattens.
    suspend fun yieldBackground() {
        if (flattening.value > 0) withTimeoutOrNull(1_500) { flattening.first { it == 0 } }
    }

    suspend fun <T> request(preferred: () -> Boolean, urgent: Boolean = false, background: Boolean = false,
        metadata: Boolean = false, beforeStart: suspend () -> Unit = {}, send: suspend () -> T): T {
        // Keep the existing bounded flatten courtesy for other reads. User trades
        // still observe every route epoch, the global gate and the standard interval.
        if (background && !urgent) return readers.withPermit(preferred) {
            dispatch(preferred, urgent, background, metadata, beforeStart, send)
        }
        return dispatch(preferred, urgent, background, metadata, beforeStart, send)
    }

    private suspend fun <T> dispatch(preferred: () -> Boolean, urgent: Boolean, background: Boolean,
        metadata: Boolean, beforeStart: suspend () -> Unit, send: suspend () -> T): T {
        val defer = background && !urgent
        var yielded = false
        while (true) {
            if (defer) executions.first { it == 0 }
            if (background && !yielded && flattening.value > 0) {
                yieldBackground()
                yielded = true
            }
            val result = slots.withPermit(preferred, urgent) slot@{
                // An optional read may already have been waiting when the flatten began.
                if (defer && executions.value > 0) return@slot null
                if (background && !yielded && flattening.value > 0) return@slot null
                // All routes share the wire start gate. Only non-metadata requests
                // take the longer gate, so a pending trade does not stall chart discovery.
                suspend fun start(waitedFor: TimeMark?, yieldStandard: Boolean): Boolean = pace.withPermit(preferred, urgent) wire@{
                    lastRequest?.takeUnless { it === waitedFor }?.let {
                        val remaining = REST_INTERVAL_MS - it.elapsedNow().inWholeMilliseconds
                        if (remaining > 0) {
                            val mayYield = !urgent && !pace.urgentWaiting()
                            delay(remaining)
                            if (mayYield && pace.urgentWaiting()) return@wire false
                        }
                    }
                    // An urgent write can also arrive while this request waits behind
                    // the shared 100 ms gate. Re-check before any admission side effects.
                    if (yieldStandard && standard.urgentWaiting()) return@wire false
                    if (defer && executions.value > 0) return@wire false
                    beforeStart()
                    lastRequest = clock.markNow()
                    if (!metadata) lastStandard = lastRequest
                    true
                }
                val ready = if (metadata) start(null, false) else standard.withPermit(preferred, urgent) regular@{
                    // Keep the fairness turn when urgent requests were already waiting.
                    val mayYield = !urgent && !standard.urgentWaiting()
                    val previous = lastStandard
                    if (previous != null) {
                        val remaining = STANDARD_INTERVAL_MS - previous.elapsedNow().inWholeMilliseconds
                        if (remaining > 0) {
                            delay(remaining)
                            if (mayYield && standard.urgentWaiting()) return@regular false
                        }
                    }
                    start(previous, mayYield)
                }
                if (!ready) return@slot null
                currentCoroutineContext().ensureActive()
                Result.success(send())
            }
            if (result != null) return result.getOrThrow()
        }
    }
}
