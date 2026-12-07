package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class PineTextFormatsTest {
    private val instrument = Instrument("@MES", "Test CME", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val bars = listOf("2026-03-08T07:59:00Z", "2026-03-08T08:00:00Z").map { timestamp ->
        Candle(Instant.parse(timestamp).toEpochMilliseconds(), 1_000, 1_100, 900, 1_000, 10)
    }

    private fun run(body: String) = runPine(
        compilePine("//@version=6\nindicator(\"Formatting\", overlay=true)\n${body.trimIndent()}"),
        bars, instrument, Timeframe.M1,
    )

    @Test fun preservesEnglishFvgAndIfvgTimeframeLabels() {
        val captions = listOf("1m FVG", "5m FVG", "15m FVG", "4h FVG", "1D FVG", "5m iFVG", "1m FVG*")
        assertEquals(captions, captions.map(::pineChineseDrawingText))
        assertEquals("扫单 纽约高点", pineChineseDrawingText("RAID NYH"))
    }

    @Test fun timeUsesTheExchangeZoneAndHandlesDaylightSavingAndFixedOffsets() {
        val result = run("""
            label.new(bar_index, high, str.format_time(time))
            if barstate.islast
                label.new(bar_index, low, str.format_time(time, "EEE MMM dd 'at' HH:mm Z", "UTC+5:30"))
                label.new(bar_index, high, str.format_time(time, "HH:mm z", "America/Chicago"))
                label.new(bar_index, low, str.format_time(na, "yyyy-MM-dd HH:mm Z", "UTC0"))
        """)
        assertEquals(listOf("2026-03-08T01:59:00-0600", "2026-03-08T03:00:00-0500",
            "Sun Mar 08 at 13:30 +0530", "03:00 CDT", "1970-01-01 00:00 +0000"),
            result.drawings.filterIsInstance<PineDrawing.Label>().map { it.text })
    }

    @Test fun formatsIndexedValuesNumbersAndUtcDates() {
        val result = run("""
            if barstate.islast
                label.new(bar_index, high, str.format("'{0}' {1} {0,number,00} {2,number,#,###.00} {3,number,percent} {4,date,yyyy-MM-dd} {4,time,HH:mm}", 5, true, 1234.5, 0.25, time))
                label.new(bar_index, low, str.format("{0,number,currency} {1} {2}", -12.5, na, 1234.5))
                label.new(bar_index, high, str.format("{0,number,'$',###.0000}", 1234.5))
        """)
        assertEquals(listOf("{0} true 05 1,234.50 25% 2026-03-08 08:00", "-$12.50 NaN 1,234.5", "$1,234.5000"),
            result.drawings.filterIsInstance<PineDrawing.Label>().map { it.text })
        assertFailsWith<PineException> { run("""label.new(bar_index, high, str.format("{0,number,garbage}", 5))""") }
        assertFailsWith<PineException> { run("""label.new(bar_index, high, str.format_time(time, "yyyy-MM", "Unknown/Zone"))""") }
    }

    @Test fun sizeAndLabelStyleConstantsCanPassThroughTypedStrings() {
        val result = run("""
            make(string textSize, string styleName) =>
                label.new(bar_index, high, "test", size=textSize, style=styleName)
            var table info = table.new(position.top_right, 1, 1)
            if barstate.islast
                l = make(size.tiny, label.style_label_up)
                label.set_style(l, label.style_label_left)
                label.set_size(l, 17)
                box.new(bar_index, high, bar_index + 1, low, text_size=size.small)
                table.cell(info, 0, 0, "small", text_size=size.small)
            plotshape(true, size=size.large)
        """)
        val label = result.drawings.filterIsInstance<PineDrawing.Label>().single()
        assertEquals(PineShape.LABEL_LEFT, label.shape)
        assertEquals(17f, label.size)
        assertEquals(10f, result.drawings.filterIsInstance<PineDrawing.Box>().single().textSize)
        assertEquals(10, result.priceTables.single().cells.values.single().size)
        assertEquals(16f, result.marks.last().size)
    }
}
