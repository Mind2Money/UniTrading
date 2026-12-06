package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineTableFixtureTest {
    private val instrument = Instrument("@MES", "Micro E-mini", "Futures", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private fun candles(frame: Timeframe, count: Int = 300): List<Candle> = List(count) { index ->
        val close = 520_000L + (index % 19 - 9) * 25 + index * 5
        Candle(index * frame.millis, close - 25, close + 50, close - 50, close, 100L + index)
    }
    private fun fixture(name: String) = compilePine(
        checkNotNull(javaClass.getResourceAsStream("/pine-v6/$name.pine")).bufferedReader().use { it.readText() }
    )

    @Test fun marketDashboardUsesItsConfiguredCornerAndCurrentBar() {
        val script = fixture("market-dashboard")
        val corner = script.inputs.single { it.title == "Position" }
        val result = runPine(script, candles(Timeframe.M1), instrument, Timeframe.M1,
            inputOverrides = mapOf(corner.key to "Bottom left"))
        val table = result.priceTables.single()
        assertEquals(PineTablePosition.BOTTOM_LEFT, table.position)
        assertEquals(14, table.cells.size)
        assertEquals("Close", table.cells.getValue(2).text)
        assertTrue(table.cells.getValue(3).text.isNotBlank())
        assertTrue(result.paneTables.isEmpty())
    }

    @Test fun rsiKeepsItsTableInTheIndicatorPane() {
        val result = runPine(fixture("rsi"), candles(Timeframe.M1), instrument, Timeframe.M1)
        assertTrue(result.priceTables.isEmpty())
        val table = result.paneTables.single()
        assertEquals("RSI", table.cells.getValue(0).text)
        assertEquals("Status", table.cells.getValue(2).text)
        assertTrue(table.cells.getValue(1).text.toDouble() in 0.0..100.0)
    }

    @Test fun trendHubDisplaysThreeRequestedTimeframes() {
        val context = PineSecurityContext(listOf(5, 15, 240).associate { minutes ->
            val frame = Timeframe.ofMinutes(minutes)
            frame to candles(frame)
        })
        val result = runPine(fixture("trend-hub"), candles(Timeframe.M1, 8000).takeLast(5000), instrument, Timeframe.M1,
            security = context)
        val table = result.priceTables.single()
        assertEquals(3, table.merges.size)
        assertEquals("TF", table.cells.getValue(4).text)
        assertEquals(listOf("4H", "15m", "5m"), listOf(8, 12, 16).map { table.cells.getValue(it).text })
        assertEquals(3, context.requested.size)
    }

    @Test fun dataOnlyPlotKeepsValuesAndDoesNotDraw() {
        val script = compilePine("""
            //@version=6
            indicator("Display")
            plot(close, "Hidden", display = display.none)
            plot(close, "Data", display = display.all - display.pane - display.status_line - display.price_scale)
        """.trimIndent())
        val result = runPine(script, candles(Timeframe.M1), instrument, Timeframe.M1)
        assertFalse(result.plots[0].dataWindow)
        assertFalse(result.plots[1].displayed)
        assertTrue(result.plots[1].dataWindow)
        assertTrue(result.plots[1].values.last().isFinite())
    }

    @Test fun tableClearDeleteAndRepeatedMergeAreBounded() {
        val script = compilePine("""
            //@version=6
            indicator("Table lifecycle")
            var table panel = table.new(position.top_right, 2, 2)
            var table removed = table.new(position.middle_right, 1, 1)
            table.cell(removed, 0, 0, "Delete")
            table.cell(panel, 0, 0, "Header")
            table.merge_cells(panel, 0, 0, 1, 0)
            table.cell(panel, 0, 1, "Clear")
            table.clear(panel, 0, 1)
            if barstate.islast
                table.delete(removed)
        """.trimIndent())
        val table = runPine(script, candles(Timeframe.M1), instrument, Timeframe.M1).paneTables.single()
        assertEquals(listOf(PineTableRegion(0, 0, 1, 0)), table.merges)
        assertEquals("Header", table.cells.getValue(0).text)
        assertNull(table.cells[2])
    }
}
