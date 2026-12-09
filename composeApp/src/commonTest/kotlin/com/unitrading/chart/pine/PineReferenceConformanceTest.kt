package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PineReferenceConformanceTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val history = listOf(bar(0, 100), bar(1, 101))

    private fun bar(index: Int, close: Int): Candle {
        val price = close * 100L
        return Candle(index * 60_000L, price, price, price, price, 1)
    }

    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Reference graph\", overlay=true)\n${body.trimIndent()}")

    @Test fun shallowCopiesAndSeparateCollectionsKeepSharedBoxIdentityThroughRollback() {
        val script = compile("""
            type Cell
                array<box> drawings
                int writes = 0
            type Page
                Cell cell
                int revision = 0
            var box original = box.new(0, 100, 1, 90)
            var Cell node = Cell.new(array.from(original))
            var Page owner = Page.new(node)
            var Page duplicate = owner.copy()
            var array<box> separate = array.from(original)
            var map<int, Cell> lookup = map.new<int, Cell>()
            if barstate.isfirst
                lookup.put(5, node)
            owner.revision += 1
            node.writes += 1
            if close > 105
                original.delete()
                node.drawings.set(0, box.new(bar_index, close, bar_index + 1, 90))
            node.drawings.get(0).set_top(close)
            plot(duplicate.revision)
            plot(duplicate.cell.writes)
            plot(lookup.get(5).drawings.get(0).get_top())
            plot(close > 105 ? 0 : separate.get(0).get_top())
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        fun tick(close: Int, confirmed: Boolean = false) = assertNotNull(session.update(history + bar(2, close),
            realtime = true, lastConfirmed = confirmed))
        val replacement = tick(110)
        assertEquals(listOf(0.0, 3.0, 110.0, 0.0), replacement.plots.map { it.values.last() })
        assertEquals(110.0, assertIs<PineDrawing.Box>(replacement.drawings.single()).top)
        val rollback = tick(103)
        assertEquals(listOf(0.0, 3.0, 103.0, 103.0), rollback.plots.map { it.values.last() })
        assertEquals(103.0, assertIs<PineDrawing.Box>(rollback.drawings.single()).top)
        val close = tick(109, confirmed = true)
        assertEquals(listOf(0.0, 3.0, 109.0, 0.0), close.plots.map { it.values.last() })
    }

    @Test fun numericAndReferenceNaUseExplicitTests() {
        val script = compile("""
            box ref = na
            float value = na
            plot(na(ref) and na(value) ? 1 : 0)
        """)
        val result = runPine(script, history, instrument, Timeframe.M1)
        assertEquals(1.0, result.plots.single().values.last())
        val error = assertFailsWith<PineException> { compile("plot(close != na ? 1 : 0)") }
        assertEquals(3, error.line)
        assertTrue(error.detail.contains("na()"))
    }
}
