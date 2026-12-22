package com.unitrading.ui

import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ReplayIndicatorPanesTest {
    @Test fun editsAndVisibilityStayInTheirOwnSlotAndSurviveLayoutChanges() = runBlocking<Unit> {
        val original = IndicatorConfig("ma", IndicatorKind.MA)
        val seed = mutableListOf(original)
        val panes = ReplayIndicatorPanes(IndicatorLibrary(MemorySnapshotStore()), seed)
        val first = panes.forSlot("main")
        val second = panes.forSlot("p1")
        assertNotSame(first.layers, second.layers)
        val rsi = IndicatorConfig("r", IndicatorKind.RSI, params = mapOf("period" to 9.0))
        assertTrue(second.indicators.update { listOf(rsi) })
        assertTrue(first.indicators.update { it.map { item -> item.copy(visible = false) } })
        assertEquals(listOf(original), seed)
        assertEquals(listOf(original), panes.forSlot("p2").indicators.settings.value.indicators)
        assertEquals(listOf(rsi), panes.forSlot("p1").indicators.settings.value.indicators)
        assertEquals(listOf(original.copy(visible = false)), panes.forSlot("main").indicators.settings.value.indicators)
        assertTrue(first.indicators.update { emptyList() })
        assertEquals(listOf(rsi), second.indicators.settings.value.indicators)
    }
}
