package com.unitrading.ui

import com.unitrading.tradovate.CapacityCause
import kotlin.test.*

class CapacityTriggersTest {
    @Test fun changingOrdersAndPositionsDoNotInventRestarts() {
        val recorded = mutableListOf<CapacityCause>()
        val triggers = CapacityTriggers { recorded.add(it) }
        triggers.restart(1, 2, 3, 4, 5, true, 0)
        repeat(101) { i ->
            val snapshot = listOf(0, listOf(1, 2, i), listOf(1, 2, 3, i, 5, 6, 7))
            triggers.holdings(snapshot)
            triggers.holdings(snapshot)
        }
        assertEquals(100, recorded.count { it == CapacityCause.POSITION })
        assertEquals(100, recorded.count { it == CapacityCause.ORDER })
        assertFalse(CapacityCause.RESTART in recorded)
        triggers.restart(2, 3, 4, 5, 6, false, 1)
        triggers.holdings(listOf(1))
        triggers.holdings(listOf(2))
        for (cause in CapacityCause.entries - setOf(CapacityCause.POSITION, CapacityCause.ORDER))
            assertEquals(1, recorded.count { it == cause }, cause.name)
    }
}
