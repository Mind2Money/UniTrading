package com.unitrading.tradovate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Like a semaphore, but choose the focused symbol when a permit actually becomes free. */
internal class PrioritySlots(private val limit: Int) {
    private class Waiter(val preferred: () -> Boolean) {
        val ready = CompletableDeferred<Unit>()
    }

    private val mutex = Mutex()
    private val waiting = mutableListOf<Waiter>()
    private var active = 0

    suspend fun <T> withPermit(preferred: () -> Boolean, block: suspend () -> T): T {
        val waiter = Waiter(preferred)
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
                        if (waiting.isEmpty()) active--
                        else {
                            val next = waiting.indexOfFirst { it.preferred() }.coerceAtLeast(0)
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
        const val MIN_INTERVAL_MS = 100L
    }

    private val slots = PrioritySlots(MAX_IN_FLIGHT)
    private val pace = PrioritySlots(1)
    private var lastRequest: TimeMark? = null

    suspend fun <T> request(preferred: () -> Boolean, send: suspend () -> T): T = slots.withPermit(preferred) {
        pace.withPermit(preferred) {
            lastRequest?.let {
                val remaining = MIN_INTERVAL_MS - it.elapsedNow().inWholeMilliseconds
                if (remaining > 0) delay(remaining)
            }
            lastRequest = clock.markNow()
        }
        currentCoroutineContext().ensureActive()
        send()
    }
}
