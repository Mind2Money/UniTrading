package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PineSignatureConformanceTest {
    private val instrument = Instrument("MESZ6", "Micro E-mini S&P 500", "Futures", 2, 25, 1)
    private val bars = listOf(Candle(0L, 100, 200, 100, 150), Candle(300_000L, 150, 250, 150, 200))
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Signature test\", overlay=true)\n" + body.trimIndent())

    @Test fun documentedTableDefaultsResetPropertiesThroughFunctionsAndMethods() {
        val script = compile("""
            var t = table.new(position.top_left, 1, 1, bgcolor=color.blue, frame_color=color.red,
                              frame_width=2, border_color=color.red, border_width=3)
            if barstate.isfirst
                t.cell(0, 0, "Persist", text_formatting=text.format_bold)
            if close > 1.5
                table.set_bgcolor(t)
                t.set_frame_color()
                table.set_frame_width(t)
                t.set_border_color()
                table.set_border_width(t)
                t.cell_set_text_formatting(0,0)
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M5, 0, 0, emptyMap())
        val reset = assertNotNull(session.update(bars, realtime = true, lastConfirmed = false)).priceTables.single()
        assertNull(reset.background)
        assertNull(reset.frameColor)
        assertNull(reset.borderColor)
        assertEquals(0, reset.frameWidth)
        assertEquals(0, reset.borderWidth)
        assertEquals("Persist", reset.cells.getValue(0).text)
        assertEquals(0, reset.cells.getValue(0).textFormatting)
        val revised = bars.toMutableList().also { it[1] = it[1].copy(close = 150) }
        val restored = assertNotNull(session.update(revised, realtime = true, lastConfirmed = false)).priceTables.single()
        assertEquals(2, restored.frameWidth)
        assertEquals(3, restored.borderWidth)
        assertEquals(1, restored.cells.getValue(0).textFormatting)
    }

    @Test fun threeFillSignaturesBindTheirOwnPositionsAndReferenceTypes() {
        val setup = "p=plot(close)\nq=plot(open)\nx=hline(1)\ny=hline(3)\n"
        val result = runPine(compile(setup + """
            fill(x, y, color.red, "Levels", true, false, display.all)
            fill(p, q, color.green, "Plots", true, 1, false, display.all)
            fill(p, q, close, open, color.red, color.blue, "Gradient", display.none, false, true)
            bgcolor(color.red, display=display.none)
        """.trimIndent()), bars, instrument, Timeframe.M5)
        assertEquals(3, result.fills.size)
        assertEquals(2, result.fills[0].colors.count { it != null })
        assertEquals(1, result.fills[1].colors.count { it != null })
        assertTrue(result.fills[2].colors.all { it == null })
        assertTrue(result.priceBackgrounds.all { it == null })
        val mixed = assertFailsWith<PineException> { compile(setup + "fill(p, y, color.red)") }
        assertTrue(mixed.detail.contains("plot2 需要 plot"))
    }

    @Test fun sessionOptionsAndSourceConfirmationArePreservedInInputSpecs() {
        val script = compile("""
            selected = input.session("0930-1600", "Session", ["0930-1600", "1800-1700"], group="Market")
            seriesInput = input.source(close, "Price", confirm=true)
            plot(time(timeframe.period, selected) > 0 ? seriesInput : na)
        """)
        val session = script.inputs.first()
        assertEquals(listOf("0930-1600", "1800-1700"), session.stringOptions)
        assertEquals("Market", session.group)
        assertEquals("1800-1700", session.parse("1800-1700"))
        assertNull(session.parse("0000-2359"))
        assertTrue(script.inputs.last().confirm)
        assertFailsWith<PineException> { compile("s = input.session(\"0930-1600\", options=[\"invalid\"])") }
    }

    @Test fun pointDefaultsAndOfficialNamedArrayArgumentsExecute() {
        val result = runPine(compile("""
            p = chart.point.now()
            a = array.from(2)
            b = array.from(3)
            array.concat(id1=a, id2=b)
            c = array.from(4)
            a.concat(id2=c)
            plot(p.price)
            plot(a.get(0) + a.get(1) + a.get(2))
        """), bars, instrument, Timeframe.M5)
        assertContentEquals(doubleArrayOf(1.5, 2.0), result.plots[0].values)
        assertContentEquals(doubleArrayOf(9.0, 9.0), result.plots[1].values)
    }

    @Test fun boxWrapRespectsBothSetterFormsAndRealtimeRollback() {
        val code = compile("""
            var b = box.new(0, 3, 1, 1, text="Long box text", text_wrap=text.wrap_none)
            if barstate.isfirst
                box.set_text_wrap(id=b, text_wrap=text.wrap_auto)
            if close > 1.5
                b.set_text_wrap(text.wrap_none)
        """)
        val session = PineRealtimeSession(code, instrument, Timeframe.M5, 0, 0, emptyMap())
        val changed = assertNotNull(session.update(bars, realtime=true, lastConfirmed=false)).drawings.single() as PineDrawing.Box
        assertEquals(false, changed.wrapText)
        val correctedBars = listOf(bars.first(), bars.last().copy(close = 150))
        val restored = assertNotNull(session.update(correctedBars, realtime=true, lastConfirmed=false)).drawings.single() as PineDrawing.Box
        assertTrue(restored.wrapText)
        assertEquals(changed.text, restored.text)
        assertFailsWith<PineException> { compile("box.new(0, 3, 1, 1, text_wrap=true)") }
    }

    @Test fun formattedMarkersAndCandlesExposeDataWithoutDrawingWhenHidden() {
        val result = runPine(compile("""
            plotcandle(open, high, low, close, format=format.price, precision=3, display=display.status_line)
            plotchar(barstate.isfirst, format=format.price, precision=2, display=display.status_line)
            plotshape(close, format=format.percent, precision=1, display=display.data_window)
        """), bars, instrument, Timeframe.M5)
        val candle = result.candlePlots.single()
        assertEquals(false, candle.displayed)
        assertTrue(candle.statusLine)
        assertEquals(3, candle.precision)
        assertContentEquals(doubleArrayOf(1.5, 2.0), candle.closes)
        val (character, shape) = result.plots
        assertEquals("price", character.valueFormat)
        assertEquals("percent", shape.valueFormat)
        assertEquals(2, character.precision)
        assertEquals(1, shape.precision)
        assertTrue(character.statusLine && !character.dataWindow && !shape.statusLine && shape.dataWindow)
        assertContentEquals(doubleArrayOf(1.0, 0.0), character.values)
        assertContentEquals(doubleArrayOf(1.5, 2.0), shape.values)
        assertTrue(result.marks.isEmpty())
    }

    @Test fun requestsCheckCurrencyBeforeReturningAnySeries() {
        val original = runPine(compile("""plot(request.security(syminfo.tickerid, "", close, currency="NONE"))"""),
            bars, instrument, Timeframe.M5)
        assertContentEquals(doubleArrayOf(1.5, 2.0), original.plots.single().values)
        val convert = assertFailsWith<PineException> {
            runPine(compile("""plot(request.security(syminfo.tickerid, "", close, currency="JPY"))"""),
                bars, instrument, Timeframe.M5)
        }
        assertTrue(convert.detail.contains("没有汇率数据"))
        val intrabar = assertFailsWith<PineException> {
            runPine(compile("""plot(array.size(request.security_lower_tf(syminfo.tickerid, "1", close, currency="JPY")))"""),
                bars, instrument, Timeframe.M5)
        }
        assertTrue(intrabar.detail.contains("没有汇率数据"))
        assertFailsWith<PineException> { compile("""plot(request.security(syminfo.tickerid, "", close, currency=true))""") }
        compile("plot(request.earnings(syminfo.tickerid))\nplot(request.dividends(syminfo.tickerid))")
    }

    @Test fun formattingRetainsNamedArgumentsAndRejectsExcessOrInvalidPlaceholders() {
        val result = runPine(compile("""
            log.info(formatString="{0} {1}", arg0="Price", arg1=close)
            plot(str.length(str.format("{0}/{1}", 1, true)))
        """), bars, instrument, Timeframe.M5)
        assertEquals("Price 2", result.logs.last().message)
        assertEquals(6.0, result.plots.single().values.last())
        assertFailsWith<PineException> { compile("str.format(\"x\", ${List(MAX_PINE_FORMAT_ARGUMENTS + 1) { "1" }.joinToString()})") }
        assertFailsWith<PineException> {
            runPine(compile("log.info(\"{bad}\", 1)"), bars, instrument, Timeframe.M5)
        }
    }
}
