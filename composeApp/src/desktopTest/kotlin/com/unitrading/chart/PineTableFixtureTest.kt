package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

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

    @Test fun cellSettersPreserveOtherPropertiesAndCanPopulateEmptyCells() {
        val script = compilePine("""
            //@version=6
            indicator("Cell updates")
            var table panel = table.new(position.top_right, 2, 2)
            panel.cell(0, 0, "Before", width=25, height=12, text_color=#334455,
                text_halign=text.align_left, text_valign=text.align_top, text_size=17, tooltip="Old hint")
            table.cell_set_text(panel, 0, 0, text="After")
            panel.cell_set_bgcolor(0, 0, bgcolor=#123456)
            table.cell_set_tooltip(panel, 0, 0, tooltip="Updated hint")
            panel.cell(1, 0, "Reset", bgcolor=#FFFFFF, tooltip="Discarded hint")
            table.cell(panel, 1, 0)
            panel.cell_set_tooltip(0, 1, "Populated by setter")
            table.cell_set_bgcolor(panel, 1, 1, #FFFFFF)
            panel.cell_set_text(1, 1, "Kept text")
            panel.cell_set_tooltip(1, 1, "Cleared hint")
            panel.cell_set_tooltip(1, 1, na)
            panel.cell_set_bgcolor(1, 1, na)
        """.trimIndent())
        val cells = runPine(script, candles(Timeframe.M1, 1), instrument, Timeframe.M1).paneTables.single().cells
        assertEquals(PineTableCell("After", 0xFF334455.toInt(), 0xFF123456.toInt(), 17,
            PineTextAlign.LEFT, PineTextVertical.TOP, 25f, 12f, "Updated hint"), cells[0])
        val empty = cells.getValue(1)
        assertEquals("", empty.text)
        assertEquals("", empty.tooltip)
        assertNull(empty.background)
        assertEquals(empty.copy(tooltip = "Populated by setter"), cells[2])
        assertEquals(empty.copy(text = "Kept text"), cells[3])
    }

    @Test fun originalVolumeDeltaTableDisplaysItsTooltipAndFootprint() {
        val script = fixture("volume-delta-table")
        val start = Instant.parse("2026-11-02T07:40:00Z").toEpochMilliseconds()
        val opens = listOf(10_000L, 10_000L, 10_025L, 10_000L, 10_000L)
        val closes = listOf(10_000L, 10_025L, 10_000L, 10_000L, 10_050L)
        val volumes = listOf(5L, 4L, 3L, 2L, 10L)
        val minutes = opens.indices.map { i ->
            Candle(start + i * Timeframe.M1.millis, opens[i], maxOf(opens[i], closes[i]), minOf(opens[i], closes[i]), closes[i], volumes[i])
        }
        val frame = Timeframe.M5
        val bars = aggregateCmeElectronicBars(minutes, frame, start)
        val context = PineSecurityContext(mapOf(Timeframe.M1 to minutes), replay = true, asOf = start + frame.millis)
        val result = runPine(script, bars, instrument, frame, security = context)
        val cells = result.priceTables.single().cells
        val title = cells.getValue(3)
        val timeframe = cells.getValue(4)
        assertEquals("Last candle", title.text)
        assertEquals("5m", timeframe.text)
        assertTrue(title.tooltip.contains("CVD accumulates over the session"))
        assertEquals(title.tooltip, timeframe.tooltip)
        // This script displays classified volume as buy + sell. The initial flat minute's
        // five contracts have unknown direction but remain in footprint.total_volume().
        assertEquals(listOf("19", "14", "5", "+9"), listOf(7, 10, 13, 16).map { cells.getValue(it).text })

        val withoutFootprint = runPine(script, bars, instrument, frame).priceTables.single().cells
        assertEquals(title.tooltip, withoutFootprint.getValue(3).tooltip)
        assertEquals("-", withoutFootprint.getValue(16).text)
    }
}
