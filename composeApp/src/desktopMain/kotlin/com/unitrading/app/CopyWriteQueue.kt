package com.unitrading.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class CopyPriority { CLOSE, CANCEL, STOP, REDUCE, TARGET, ENTRY, ADD }

/** One non-preemptible writer per login. Only waiting writes may be reordered,
 * FIFO within each class. Never interrupt a broker call that might be on the wire. */
internal class CopyWriteQueue(private val shared: Mutex? = null) {
    private val waiting = CopyPriority.entries.map { ArrayDeque<CompletableDeferred<Unit>>() }
    private var owner: CompletableDeferred<Unit>? = null
    val isLocked get() = synchronized(this) { owner != null }

    private fun enroll(priority: CopyPriority) = synchronized(this) {
        val ticket = CompletableDeferred<Unit>()
        if (owner == null) {
            owner = ticket
            ticket.complete(Unit)
        } else waiting[priority.ordinal].addLast(ticket)
        ticket
    }

    private fun release(priority: CopyPriority, ticket: CompletableDeferred<Unit>) {
        val next = synchronized(this) {
            if (owner !== ticket) {
                waiting[priority.ordinal].remove(ticket)
                return
            }
            waiting.firstNotNullOfOrNull { it.removeFirstOrNull() }.also { owner = it }
        }
        next?.complete(Unit)
    }

    suspend inline fun <T> withLock(priority: CopyPriority, action: () -> T): T {
        val ticket = enroll(priority)
        try {
            ticket.await()
            currentCoroutineContext().ensureActive()
            return if (shared == null) action() else shared.withLock { action() }
        } finally {
            // Also runs when cancellation races the hand-off to this ticket.
            release(priority, ticket)
        }
    }
}
