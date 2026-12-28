package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PinePriceChartTest {
    private val instrument = Instrument("TEST", "Test", "Stock", 0, tickValueMicrosPerLot = 1)
    private val bars = List(3) { i -> Candle(i * 60_000L, 10, 15, 8, i + 11L, 1) }
    private val kagi = PinePriceChart(PineChartType.KAGI, 2.0)
    private val renko = PinePriceChart(PineChartType.RENKO, 14.0, "ATR", "OHLC", wicks = true)
    private fun key(chart: PinePriceChart) = PineSyntheticFeed("TEST", PineResolution.fromChart(Timeframe.M1), false, chart)
    private fun row(i: Int, price: Long) = PineCalendarBar(
        Candle(i * 60_000L, price - 1, price + 3, price - 2, price, 9), PineSecurityWindow(i * 60_000L, (i + 1) * 60_000L))
    private fun compile(body: String) = compilePine("//@version=6\nindicator(\"Chart IDs\")\n" + body.trimIndent())
    private fun execute(body: String, context: PineSecurityContext? = null) =
        runPine(compile(body), bars, instrument, Timeframe.M1, security = context).plots

    @Test fun overloadsModifiersAndDefaultsKeepDistinctCanonicalIdentifiers() {
        val plots = execute("""
            simple string a = ticker.kagi(symbol=syminfo.tickerid, reversal=1.5)
            b = ticker.kagi(syminfo.tickerid, 1.5, "Traditional")
            c = ticker.renko(syminfo.tickerid, "ATR", 14)
            d = ticker.renko(syminfo.tickerid, "ATR", 14, request_wicks=false, source="Close")
            e = ticker.pointfigure(syminfo.tickerid, "hl", "PercentageLTP", 0.5, 3)
            f = ticker.linebreak(number_of_lines=3, symbol=syminfo.tickerid)
            plot(a == b and c == d and a != c and e != f ? 1 : 0)
            plot(ticker.inherit(ticker.modify(e, session=session.regular), "OTHER") == ticker.pointfigure(ticker.new("", "OTHER"), "hl", "PercentageLTP", 0.5, 3) ? 1 : 0)
            plot(ticker.standard(e) == "TEST" and ticker.heikinashi(f) == ticker.heikinashi("TEST") ? 1 : 0)
            plot(ticker.renko("TEST", "ATR", 14, true) != c and ticker.renko("TEST", "ATR", 14, source="OHLC") != c ? 1 : 0)
            plot(ticker.kagi("TEST", bar_index + 1) == ticker.kagi("TEST", 2) ? 1 : 0)
        """)
        for (i in 0..3) assertContentEquals(doubleArrayOf(1.0, 1.0, 1.0), plots[i].values)
        assertContentEquals(doubleArrayOf(0.0, 1.0, 0.0), plots[4].values)
    }

    @Test fun invalidOverloadTypeSourceStyleAndSizeAreRejected() {
        for (call in listOf(
            """ticker.kagi("TEST", param=3)""", """ticker.kagi("TEST", reversal=2, style="ATR")""",
            """ticker.linebreak("TEST", 1.5)""", """ticker.pointfigure("TEST", close, "ATR", 3, 1)""",
            """ticker.renko("TEST", "ATR", 14, 1)""", """ticker.renko("TEST", "ATR", 14, source=close)""",
        )) assertFailsWith<PineException>(call) { compile("$call\nplot(0)") }
        for (call in listOf(
            """ticker.kagi("TEST", 0)""", """ticker.kagi("TEST", 3, line.style_solid)""",
            """ticker.renko("TEST", "ATR", 1.5)""", """ticker.renko("TEST", "ATR", 14, source="hl")""",
            """ticker.pointfigure("TEST", "OHLC", "ATR", 3, 1)""", """ticker.linebreak("TEST", -1)""",
        )) assertFailsWith<PineException>(call) { execute("$call\nplot(0)") }
    }

    @Test fun suppliedBarsDriveExpressionsFlagsHistoryAndNestedStandardPrices() {
        val context = PineSecurityContext(emptyMap(), externalData = PineExternalData(synthetic = mapOf(
            key(renko) to listOf(row(0, 31), row(0, 32), row(2, 35)),
        )))
        val plots = execute("""
            t = ticker.renko(syminfo.tickerid, "ATR", 14, true, "OHLC")
            [c, p, h, flag, avg, v] = request.security(t, "", [close, close[1], high, chart.is_renko, ta.sma(close, 2), volume])
            plot(c)
            plot(p)
            plot(h)
            plot(flag ? 1 : 0)
            plot(avg)
            plot(v)
            plot(request.security(t, "", request.security(ticker.standard(syminfo.tickerid), "", close)))
            plot(request.security(t, "", request.security("", "", close)))
            plot(request.security(t, "", close, gaps=barmerge.gaps_on))
            plot(close)
        """, context)
        val expected = listOf(
            doubleArrayOf(32.0, 32.0, 35.0), doubleArrayOf(31.0, 31.0, 32.0), doubleArrayOf(35.0, 35.0, 38.0),
            doubleArrayOf(1.0, 1.0, 1.0), doubleArrayOf(31.5, 31.5, 33.5), doubleArrayOf(9.0, 9.0, 9.0),
            doubleArrayOf(11.0, 11.0, 13.0), doubleArrayOf(32.0, 32.0, 35.0), doubleArrayOf(32.0, Double.NaN, 35.0),
            doubleArrayOf(11.0, 12.0, 13.0),
        )
        expected.forEachIndexed { i, values -> assertContentEquals(values, plots[i].values, "plot $i") }
        assertTrue(context.requested.isEmpty() && context.crossRequested.isEmpty())
    }

    @Test fun absentDataNeverFallsBackToOrdinaryCandlesOrStartsBrokerRequests() {
        val context = PineSecurityContext(mapOf(Timeframe.M1 to bars))
        for (chart in listOf("""ticker.linebreak("TEST", 3)""", """ticker.kagi("TEST", 1)""",
                """ticker.renko("TEST", "ATR", 14)""", """ticker.pointfigure("TEST", "close", "ATR", 14, 3)""")) {
            val failure = assertFailsWith<PineException> { execute("""plot(request.security($chart, "1", close))""", context) }
            assertTrue("非标准图表" in failure.detail)
        }
        assertTrue(context.requested.isEmpty() && context.crossRequested.isEmpty())
        val empty = PineSecurityContext(emptyMap(), externalData = PineExternalData(synthetic = mapOf(key(kagi) to emptyList())))
        assertTrue(execute("""plot(request.security(ticker.kagi("TEST", 2), "", close))""", empty).single().values.all { it.isNaN() })
    }

    @Test fun snapshotsValidateIntervalsPricesAndPreserveDistinctTransformedFeeds() {
        val first = row(0, 2)
        val second = row(1, 4)
        for (invalid in listOf(listOf(second, first), listOf(first.copy(window = PineSecurityWindow(1L, 60_000L))),
                listOf(first.copy(candle = first.candle.copy(high = 0L))))) {
            assertFailsWith<IllegalArgumentException> { PineExternalData(synthetic = mapOf(key(kagi) to invalid)) }
        }
        val lines = mutableListOf(first, second)
        val data = PineExternalData(synthetic = mapOf(
            key(PinePriceChart(PineChartType.LINE_BREAK, 3.0)) to lines,
            key(PinePriceChart(PineChartType.POINT_AND_FIGURE, 1.0, source = "hl", reversal = 3)) to listOf(row(0, 77)),
        ))
        lines.clear()
        val plots = execute("""
            lb = ticker.linebreak("TEST", 3)
            pf = ticker.pointfigure("TEST", "hl", "Traditional", 1, 3)
            plot(request.security(lb, "", chart.is_linebreak ? close : -1))
            plot(request.security(pf, "", chart.is_pnf ? close : -1))
        """, PineSecurityContext(emptyMap(), asOf = 60_000L, externalData = data))
        assertContentEquals(doubleArrayOf(2.0, 2.0, 2.0), plots[0].values)
        assertContentEquals(doubleArrayOf(77.0, 77.0, 77.0), plots[1].values)
    }

    @Test fun replayIncludesEveryCompletedBrickWithDuplicateStartsAndNoFutureValues() {
        val context = PineSecurityContext(emptyMap(), replay = true, asOf = 90_000L,
            externalData = PineExternalData(synthetic = mapOf(key(kagi) to listOf(row(0, 4), row(0, 5), row(0, 6), row(1, 100)))))
        val result = runPine(compile("""
            t = ticker.kagi("TEST", 2)
            a = request.security_lower_tf(t, "1", close)
            plot(array.size(a))
            plot(array.sum(a))
        """), bars.take(1), instrument, Timeframe.M5, security = context)
        assertEquals(3.0, result.plots[0].values.single())
        assertEquals(15.0, result.plots[1].values.single())
    }

    @Test fun aDynamicSiteSeparatesSizingParametersIncludingStrictWarmup() {
        val data = PineExternalData(synthetic = mapOf(
            key(kagi) to listOf(row(0, 31)), key(kagi.copy(param = 3.0)) to listOf(row(0, 55))))
        val plots = execute("""
            s = ticker.kagi("TEST", 2 + bar_index % 2)
            plot(request.security(s, "", close))
        """, PineSecurityContext(emptyMap(), externalData = data))
        assertContentEquals(doubleArrayOf(31.0, 55.0, 31.0), plots.single().values)
        val script = compile("""
            s = ticker.kagi("TEST", barstate.isrealtime ? 3 : 2)
            plot(request.security(s, "", close))
        """)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, mapOf(PINE_STRICT_REQUESTS_INPUT to "true"))
        val error = assertFailsWith<PineException> {
            session.update(bars, true, false, PineSecurityContext(emptyMap(), asOf = 125_000L, externalData = data))
        }
        assertTrue("历史柱" in error.detail)
    }
}
