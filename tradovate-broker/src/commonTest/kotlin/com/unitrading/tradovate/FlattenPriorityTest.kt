package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class FlattenPriorityTest {
    @Test fun saturatedQueueCancellationAndFairness() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        var active = 0
        val all = mutableListOf<Job>()
        fun submit(label: String, urgent: Boolean = false) = launch {
            queue.request({ true }, urgent = urgent) {
                order += label
                assertTrue(++active <= 8)
                try { gate.await() } finally { active-- }
            }
        }.also { all += it }
        repeat(8) { submit("busy") }
        advanceTimeBy(8 * 300L)
        assertEquals(8, active)
        repeat(100) { submit("normal") }
        val cancelled = submit("never", true)
        repeat(24) { submit("urgent", true) }
        runCurrent()
        cancelled.cancelAndJoin()
        gate.complete(Unit)
        all.joinAll()
        assertEquals("urgent", order[8])
        assertTrue(order.indexOf("normal") in 9..24, "Both slot and pacing hand-offs must give ordinary traffic a turn: $order")
        assertEquals(100, order.count { it == "normal" })
        assertEquals(24, order.count { it == "urgent" })
        assertFalse("never" in order)
        assertEquals(0, active)
        // All permits can still be used concurrently, including after cancellation in pace and in flight.
        val hold = List(8) { launch { queue.request({ true }) { active++; try { awaitCancellation() } finally { active-- } } } }
        advanceTimeBy(450)
        assertEquals(1, active)
        hold.forEach { it.cancelAndJoin() }
        val last = List(8) { launch { queue.request({ true }) { active++; try { awaitCancellation() } finally { active-- } } } }
        advanceTimeBy(8 * 300L); runCurrent()
        assertEquals(8, active)
        last.forEach { it.cancelAndJoin() }
    }

    @Test fun scopedYieldHandlesOverlapFailureTimeoutCancellationAndRestoresPacing() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val a = launch { queue.duringFlatten { awaitCancellation() } }
        val b = launch { withTimeoutOrNull(400) { queue.duringFlatten { awaitCancellation() } } }
        runCurrent()
        val times = mutableListOf<Long>()
        val jobs = List(10) { launch { queue.request({ true }, background = true) { times += currentTime } } }
        val essential = async { queue.request({ true }) { currentTime } }
        assertEquals(0L, essential.await())
        a.cancelAndJoin()
        advanceTimeBy(399)
        assertTrue(times.isEmpty())
        b.join()
        jobs.joinAll()
        assertEquals(List(10) { 400L + it * 300 }, times)
        assertFailsWith<IllegalArgumentException> { queue.duringFlatten { throw IllegalArgumentException() } }
        queue.request({ true }, background = true) { assertEquals(3400L, currentTime) }
        queue.duringFlatten {
            queue.request({ true }, background = true) { assertEquals(4900L, currentTime) }
        }
    }
}
