package com.unitrading.broker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Priority is evaluated at dispatch time, so changing tabs also changes queued work. */
class HistoryRequestContext(val priority: () -> Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HistoryRequestContext>
}

/** A bounded priority queue; background work reserves capacity for foreground charts. */
class HistoryReplayScheduler(private val maximum: Int = 2, private val backgroundLimit: Int = 1) {
    init { require(maximum > 0 && backgroundLimit in 0..maximum) }
    private val mutex = Mutex()
    private val waiting = mutableListOf<Waiter>()
    private var active = 0
    private var background = 0
    private var nonFocused = 0
    private var activeRanges = 0
    private val nonFocusedLimit = if (maximum > 1) maximum - 1 else 1

    private class Waiter(val priority: () -> Int, val range: Boolean) {
        val signal = CompletableDeferred<Lease>()
        var lease: Lease? = null
    }

    class Lease internal constructor(private val owner: HistoryReplayScheduler, internal val background: Boolean,
        internal val nonFocused: Boolean, internal val range: Boolean) {
        internal var released = false
        suspend fun release() = withContext(NonCancellable) { owner.release(this@Lease) }
    }

    private fun drain() {
        while (active < maximum) {
            val next = waiting.withIndex().map { it.index to it.value.priority().coerceIn(0, 2) }
                .filter { (index, priority) -> (priority == 0 || nonFocused < nonFocusedLimit) &&
                    (priority < 2 || background < backgroundLimit) && (!waiting[index].range || activeRanges == 0) }
                .minWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first }) ?: return
            val waiter = waiting.removeAt(next.first)
            val lease = Lease(this, next.second == 2, next.second != 0, waiter.range)
            active++
            if (lease.background) background++
            if (lease.nonFocused) nonFocused++
            if (lease.range) activeRanges++
            waiter.lease = lease
            waiter.signal.complete(lease)
        }
    }

    suspend fun acquire(range: Boolean = false, priority: () -> Int): Lease {
        val waiter = Waiter(priority, range)
        mutex.withLock { waiting.add(waiter); drain() }
        return try { waiter.signal.await() }
        catch (error: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (!waiting.remove(waiter)) waiter.lease?.let(::releaseLocked)
                    drain()
                }
            }
            throw error
        }
    }

    suspend fun reconsider() = mutex.withLock { drain() }

    private suspend fun release(lease: Lease) = mutex.withLock { releaseLocked(lease); drain() }

    private fun releaseLocked(lease: Lease) {
        if (lease.released) return
        lease.released = true
        active--
        if (lease.background) background--
        if (lease.nonFocused) nonFocused--
        if (lease.range) activeRanges--
    }
}
