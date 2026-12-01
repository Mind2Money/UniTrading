package com.unitrading.broker

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryReplaySchedulerTest {
    @Test fun focusedWorkPrecedesOtherTabsAndOneSlotStaysAvailableForIt() = runTest {
        val scheduler = HistoryReplayScheduler()
        val background = scheduler.acquire { 2 }
        val otherBackground = async { scheduler.acquire { 2 } }
        runCurrent()
        assertFalse(otherBackground.isCompleted)
        val active = scheduler.acquire { 0 }
        var focused = "A"
        val a = async { scheduler.acquire { if (focused == "A") 0 else 1 } }
        val b = async { scheduler.acquire { if (focused == "B") 0 else 1 } }
        runCurrent()
        focused = "B"
        active.release(); runCurrent()
        assertTrue(b.isCompleted)
        assertFalse(a.isCompleted)
        assertFalse(otherBackground.isCompleted)
        b.await().release(); runCurrent()
        assertFalse(a.isCompleted, "a nonfocused request must not occupy the reserved slot")
        background.release(); runCurrent()
        assertTrue(a.isCompleted)
        a.await().release()
        runCurrent()
        assertTrue(otherBackground.isCompleted)
        otherBackground.await().release()
    }

    @Test fun cancellingAQueuedRequestDoesNotLeakCapacity() = runTest {
        val scheduler = HistoryReplayScheduler()
        val a = scheduler.acquire { 0 }
        val b = scheduler.acquire { 1 }
        val pending = async { scheduler.acquire { 0 } }
        runCurrent(); pending.cancel(); runCurrent()
        a.release(); a.release()
        val next = scheduler.acquire { 0 }
        next.release(); b.release()
    }

    @Test fun rangeSerializesInsideTheSamePriorityQueueAsTimeHistory() = runTest {
        val scheduler = HistoryReplayScheduler()
        val background = scheduler.acquire { 2 }
        val oldRange = async { scheduler.acquire(range = true) { 1 } }
        runCurrent()
        assertFalse(oldRange.isCompleted)
        val selectedRange = async { scheduler.acquire(range = true) { 0 } }
        runCurrent()
        assertTrue(selectedRange.isCompleted)
        assertFalse(oldRange.isCompleted)
        background.release(); runCurrent()
        assertFalse(oldRange.isCompleted, "only one server Range replay may be active")
        selectedRange.await().release(); runCurrent()
        assertTrue(oldRange.isCompleted)
        oldRange.await().release()
    }
}
