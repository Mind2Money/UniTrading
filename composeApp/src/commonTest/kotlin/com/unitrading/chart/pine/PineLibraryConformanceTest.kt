package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PineLibraryConformanceTest {
    private val path = "Author/Signals/1"
    private val source = "//@version=6\nindicator(\"Consumer\")\nimport $path as sig\nplot(sig.read())"
    private val bars = List(5) { index -> Candle(index * 60_000L, 10, 10, 10, 10, 1) }
    private val instrument = Instrument("TEST", "Test", "Test", 0, tickValueMicrosPerLot = 1)
    private fun library(body: String) = "//@version=6\nlibrary(\"Signals\")\n${body.trimIndent()}"

    @Test fun discardsMutableDemoGlobalsWithoutTreatingTheirInitializersAsConst() {
        val bodies = listOf("""
            state = 2
            if barstate.isfirst
                state := 3
            export read() => state
        """, """
            state = 2
            demo = if barstate.isfirst
                state := 3
                state
            else
                0
            export read() => state
        """)
        for (body in bodies) {
            val error = assertFailsWith<PineException> { compilePine(source, mapOf(path to library(body))) }
            assertEquals(path, error.library)
            assertEquals(library(body).lineSequence().count(), error.line)
            assertTrue(error.detail.contains("const") && error.detail.contains("state"), error.detail)
        }
    }

    @Test fun localShadowAndExportedPersistentCallsStayIndependentAcrossConsumers() {
        val script = compilePine(source + "\nplot(sig.read())", mapOf(path to library("""
            state = 2
            if barstate.isfirst
                int state = 10
                state += 1
            export read() =>
                var int ticks = 0
                ticks += state
                ticks
        """)))
        val expected = listOf(2.0, 4.0, 6.0, 8.0, 10.0)
        fun evaluate() = runPine(script, bars, instrument, Timeframe.M1).plots.map { it.values.toList() }
        assertEquals(listOf(expected, expected), evaluate())
        assertEquals(listOf(expected, expected), evaluate())
    }
}
