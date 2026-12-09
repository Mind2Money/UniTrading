package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PinePhaseTwoCoreTest {
    private val instrument = Instrument("MESZ6", "Micro E-mini S&P 500", "Futures", 2, 25, 1)
    private val frame = Timeframe.M1
    private fun bars(vararg closes: Int) = closes.mapIndexed { index, close ->
        Candle(index * frame.millis, 1_000, maxOf(1_025, close.toLong()), minOf(975, close.toLong()), close.toLong(), 10)
    }
    private fun compile(code: String) = compilePine("//@version=6\nindicator(\"Phase 2\", overlay=true)\n" + code.trimIndent())
    private fun run(code: String, history: List<Candle> = bars(1_000, 1_100, 800)) = runPine(compile(code), history, instrument, frame)
    private fun realtime(code: String) = PineRealtimeSession(compile(code), instrument, frame, 0, 0, emptyMap())

    @Test fun splitAcceptsReferenceNamesAndPreservesEmptyFieldsOnTicks() {
        val code = """
            text = close > 10 ? "::" : "A::B"
            parts = str.split(string=text, separator=":")
            chars = str.split(source="AB", separator="")
            plot(array.size(parts))
            plot(str.length(array.get(parts, 0)))
            plot(array.size(chars))
        """
        val initial = run(code)
        assertEquals(listOf(1.0, 0.0, 1.0), initial.plots[1].values.toList())
        assertEquals(listOf(3.0, 3.0, 3.0), initial.plots[0].values.toList())
        assertEquals(2.0, initial.plots[2].values.last())
        val session = realtime(code)
        val a = assertNotNull(session.update(bars(1_000, 1_000), true, false))
        val b = assertNotNull(session.update(bars(1_000, 1_100), true, false))
        assertEquals(listOf(1.0, 1.0), a.plots[1].values.toList())
        assertEquals(listOf(1.0, 0.0), b.plots[1].values.toList())
        assertFailsWith<PineException> { compile("a = str.split(string=3, separator=\":\")") }
        assertFailsWith<PineException> { compile("a = str.split(source=\"a\", string=\"b\", separator=\":\")") }
    }

    @Test fun matchReturnsFirstMatchOrEmptyAndRejectsInvalidPatterns() {
        val code = """
            market = close > 10 ? "first MESZ6 then MNQZ6" : "no match"
            string symbol = str.match(regex="[A-Z]+Z6", source=market)
            string root = str.match("CME:MES1!", "(?<=:)[A-Z]+")
            plot(str.length(symbol))
            plot(str.length(root))
        """
        assertEquals(listOf(0.0, 5.0, 0.0), run(code).plots[0].values.toList())
        assertEquals(3.0, run(code).plots[1].values.last())
        val session = realtime(code)
        val before = assertNotNull(session.update(bars(1_000, 1_000), true, false))
        val after = assertNotNull(session.update(bars(1_000, 1_100), true, false))
        assertEquals(listOf(0.0, 0.0), before.plots[0].values.toList())
        assertEquals(listOf(0.0, 5.0), after.plots[0].values.toList())
        assertFailsWith<PineException> { compile("str.match(close, \"a\")") }
        assertFailsWith<PineException> { compile("str.match(\"a\", pattern=\"a\")") }
        assertFailsWith<PineException> { run("str.match(\"a\", \"[\")") }
    }

    @Test fun putAllOverwritesExistingKeysAndRollsBackTheMapOnTicks() {
        val code = """
            var a = map.new<string, float>()
            var b = map.new<string, float>()
            if barstate.isfirst
                a.put("first", 1)
                a.put("shared", 2)
                b.put("last", 9)
            if close > 10
                b.put("shared", close)
                map.put_all(id=a, id2=b)
                a.put_all(a)
            plot(a.get("shared"))
            plot(a.size())
            keys = a.keys()
            plot(str.length(keys.get(0)))
        """
        val reference = run(code)
        assertEquals(listOf(2.0, 11.0, 11.0), reference.plots[0].values.toList())
        assertEquals(listOf(2.0, 3.0, 3.0), reference.plots[1].values.toList())
        assertEquals(5.0, reference.plots[2].values.last())
        val session = realtime(code)
        val first = assertNotNull(session.update(bars(1_000, 1_100), true, false))
        val second = assertNotNull(session.update(bars(1_000, 800), true, false))
        assertEquals(3.0, first.plots[1].values.last())
        assertEquals(listOf(2.0, 2.0), second.plots[1].values.toList())
        assertEquals(listOf(2.0, 2.0), second.plots[0].values.toList())
        assertFailsWith<PineException> {
            compile("""
                a = map.new<string, float>()
                b = map.new<string, int>()
                a.put_all(b)
            """)
        }
        assertFailsWith<PineException> { run("a = map.new<string, int>()\nmap.put_all(a, na)") }
    }

    @Test fun logsKeepSeverityFormattingAndSpeculativeUpdates() {
        val source = """
            if barstate.isfirst
                log.info(message="literal {0}")
            log.warning(formatString="close {0}", arg0=close)
            log.error("{0}", array.from(1, 2))
            plot(close)
        """
        val initial = run(source, bars(1_000))
        assertEquals(listOf(PineLogLevel.INFO, PineLogLevel.WARNING, PineLogLevel.ERROR), initial.logs.map { it.level })
        assertEquals(listOf("literal {0}", "close 10", "[1, 2]"), initial.logs.map { it.message })
        assertTrue(initial.logs.none { it.realtime })
        val session = realtime(source)
        val a = assertNotNull(session.update(bars(1_000, 1_100), true, false))
        val b = assertNotNull(session.update(bars(1_000, 1_200), true, false))
        assertEquals(a.logs, b.logs.take(a.logs.size))
        assertEquals(listOf("close 11", "close 12"), b.logs.filter { it.realtime && it.level == PineLogLevel.WARNING }.map { it.message })
        for (level in listOf("info", "warning", "error")) {
            assertFailsWith<PineException> { compile("log.$level(5)") }
            assertFailsWith<PineException> { compile("log.$level(formatString=\"{0}\")") }
            assertFailsWith<PineException> { run("log.$level(\"{0\", 3)") }
        }
    }

    @Test fun tableTextSizeDefaultsToNormalInBothCallFormsAndRollsBack() {
        val code = """
            var t = table.new(position.top_left, 2, 1)
            if barstate.isfirst
                table.cell(t, 0, 0, "left", text_size=size.large)
                table.cell(t, 1, 0, "right", text_size=size.huge)
            if close > 10
                table.cell_set_text_size(t, 0, 0)
                t.cell_set_text_size(row=0, column=1)
        """
        fun PineResult.sizes() = priceTables.single().cells.entries.sortedBy { it.key }.map { it.value.size }
        assertEquals(listOf(14, 14), run(code, bars(1_000, 1_100)).sizes())
        val session = realtime(code)
        assertEquals(listOf(14, 14), assertNotNull(session.update(bars(1_000, 1_100), true, false)).sizes())
        assertEquals(listOf(20, 36), assertNotNull(session.update(bars(1_000, 900), true, false)).sizes())
        assertFailsWith<PineException> { compile("var t = table.new(position.top_left, 1, 1)\nt.cell_set_text_size(0)") }
    }

    @Test fun visualBarsAndArrowsHandleClippingDisplayAndRealtimeRollback() {
        val source = """
            plotbar(open=open, high=high, low=low, close=close, show_last=2, color=color.red, format=format.price, precision=2)
            plotarrow(close - open, colorup=color.green, colordown=color.red, minheight=5, maxheight=40, offset=1, display=display.pane)
        """
        val history = run(source)
        val plot = history.candlePlots.single()
        assertTrue(plot.ohlcBar)
        assertEquals("price", plot.valueFormat)
        assertEquals(2, plot.precision)
        assertTrue(plot.opens[0].isNaN())
        assertEquals(8.0, plot.closes.last())
        assertEquals(listOf(2, 3), history.marks.map { it.index })
        assertEquals(listOf(PineShape.ARROW_UP, PineShape.ARROW_DOWN), history.marks.map { it.shape })
        assertEquals(listOf(5f, 40f), history.marks.map { it.size })
        assertTrue(run("plotarrow(close, display=display.none)").marks.isEmpty())
        val missing = run("plotbar(na, high, low, close)").candlePlots.single()
        assertTrue(missing.closes.all(Double::isNaN))
        val session = realtime(source)
        assertEquals(PineShape.ARROW_UP, assertNotNull(session.update(bars(1_000, 1_100), true, false)).marks.single().shape)
        val updated = assertNotNull(session.update(bars(1_000, 800), true, false))
        assertEquals(PineShape.ARROW_DOWN, updated.marks.single().shape)
        assertEquals(8.0, updated.candlePlots.single().closes.last())
        assertFalse(updated.candlePlots.single().closes[0].isNaN())
        assertFailsWith<PineException> { compile("plotbar(true, high, low, close)") }
        assertFailsWith<PineException> { compile("plotbar(open, high, low, close, wickcolor=color.red)") }
        assertFailsWith<PineException> { compile("plotarrow(true)") }
        assertFailsWith<PineException> { run("plotarrow(close, minheight=10, maxheight=2)") }
    }
}
