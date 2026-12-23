package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.*

class PineSyntheticFeedTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val bars = listOf(
        Candle(0, 1000, 1600, 800, 1200, 10),
        Candle(60_000, 1600, 2000, 1500, 1800, 11),
        Candle(120_000, 705, 810, 510, 678, 12),
    )
    private fun script(body: String) = compilePine("//@version=6\nindicator(\"Prices\")\n" + body.trimIndent())
    private fun execute(body: String) = runPine(script(body), bars, instrument, Timeframe.M1)

    @Test fun sameFrameUsesFractionalPricesAndDoesNotMutateSource() {
        val result = execute("""
            t = ticker.heikinashi(symbol = syminfo.tickerid)
            [o, h, l, c, v, previous, flag] = request.security(t, timeframe.period, [open, high, low, close, volume, close[1], chart.is_heikinashi])
            plot(o)
            plot(h)
            plot(l)
            plot(c)
            plot(v)
            plot(previous)
            plot(flag ? 1 : 0)
            plot(request.security(ticker.standard(t), "", close))
            plot(close)
        """)
        val expected = listOf(
            doubleArrayOf(11.0, 11.25, 14.25), doubleArrayOf(16.0, 20.0, 14.25),
            doubleArrayOf(8.0, 11.25, 5.1), doubleArrayOf(11.5, 17.25, 6.7575),
            doubleArrayOf(10.0, 11.0, 12.0), doubleArrayOf(Double.NaN, 11.5, 17.25),
            doubleArrayOf(1.0, 1.0, 1.0), doubleArrayOf(12.0, 18.0, 6.78), doubleArrayOf(12.0, 18.0, 6.78))
        expected.forEachIndexed { index, values -> assertContentEquals(values, result.plots[index].values, "plot $index") }
    }

    @Test fun derivedSeriesAndImplicitTaInputsUseTheSameFeed() {
        val result = execute("""
            t = ticker.heikinashi(syminfo.tickerid)
            [a, b, c, d, e, f] = request.security(t, "", [ta.tr, ta.highest(2), ta.sma(close, 2), ohlc4, ta.obv, ta.atr(1)])
            plot(a)
            plot(b)
            plot(c)
            plot(d)
            plot(e)
            plot(f)
        """)
        val last = result.plots.map { it.values.last() }
        assertEquals(12.15, last[0], 1e-12)
        assertEquals(20.0, last[1])
        assertEquals((17.25 + 6.7575) / 2, last[2], 1e-12)
        assertEquals((14.25 + 14.25 + 5.1 + 6.7575) / 4, last[3], 1e-12)
        assertEquals(-1.0, last[4])
        assertEquals(12.15, last[5], 1e-12)
    }

    @Test fun modifiersAndNestedStandardRequestsRoundTripAndDoNotTransformTwice() {
        val plots = execute("""
            t = ticker.heikinashi(syminfo.tickerid)
            t2 = ticker.inherit(ticker.modify(t, session = session.regular), syminfo.tickerid)
            plot(request.security(ticker.heikinashi(t2), "", close))
            plot(request.security(t2, "", request.security(ticker.standard(syminfo.tickerid), "", close)))
            plot(request.security(t, "", request.security("", "", close)))
            plot(request.security(t, "", open, calc_bars_count = 1))
        """).plots
        assertEquals(6.7575, plots[0].values.last())
        assertEquals(6.78, plots[1].values.last())
        assertEquals(6.7575, plots[2].values.last())
        assertContentEquals(doubleArrayOf(Double.NaN, Double.NaN, 14.25), plots[3].values)
        assertFailsWith<PineException> { script("plot(request.security(ticker.heikinashi(5), \"\", close))") }
    }

    @Test fun singleDynamicCallAlternatesBetweenStandardAndHeikinWithoutContamination() {
        val input = List(15) { bars[it % 3].copy(timeMs = it * 60_000L) }
        val target = bars.mapIndexed { i, candle -> candle.copy(timeMs = i * 300_000L) }
        val context = PineSecurityContext(mapOf(Timeframe.M5 to target))
        val result = runPine(script("""
            sym = bar_index % 2 == 0 ? ticker.heikinashi(syminfo.tickerid) : syminfo.tickerid
            plot(request.security(sym, "5", close))
        """), input, instrument, Timeframe.M1, security = context)
        val v = result.plots.single().values
        assertTrue(v.take(4).all { it.isNaN() })
        assertEquals(11.5, v[4])
        assertEquals(12.0, v[5])
        assertEquals(18.0, v[9])
        assertEquals(17.25, v[10])
        assertEquals(6.7575, v[14])
        assertEquals(setOf(Timeframe.M5), context.requested)
        assertTrue(context.crossRequested.isEmpty())
    }

    @Test fun inheritedCrossSymbolKeepsItsOwnPriceScaleAndOnlyRequestsTheBrokerSymbol() {
        val other = instrument.copy(symbol = "OTHER", priceDecimals = 3)
        val key = other.symbol to Timeframe.M1
        val data = PineSecurityContext(emptyMap(), instruments = listOf(other), crossFeeds = mapOf(key to bars))
        val result = runPine(script("""
            t = ticker.inherit(ticker.heikinashi(syminfo.tickerid), "OTHER")
            plot(request.security(t, "1", close))
            plot(request.security(ticker.standard(t), "1", close))
            plot(close)
        """), bars, instrument, Timeframe.M1, security = data)
        assertEquals(0.67575, result.plots[0].values.last(), 1e-12)
        assertEquals(0.678, result.plots[1].values.last(), 1e-12)
        assertEquals(6.78, result.plots[2].values.last())
        assertEquals(setOf(key), data.crossRequested)
        assertTrue(data.requested.isEmpty())
    }

    @Test fun lowerTimeframeAndReplayReadOnlyRevealedIntrabars() {
        val chart = listOf(bars.first())
        val code = script("""
            t = ticker.heikinashi(syminfo.tickerid)
            prices = request.security_lower_tf(t, "1", close)
            plot(array.size(prices))
            plot(array.sum(prices))
        """)
        val data = PineSecurityContext(mapOf(Timeframe.M1 to bars), replay = true, asOf = 120_001L)
        val result = runPine(code, chart, instrument, Timeframe.M5, security = data)
        assertEquals(2.0, result.plots[0].values.single())
        assertEquals(28.75, result.plots[1].values.single())
    }

    @Test fun liveRevisionsReuseOnlyTheConfirmedPrefix() {
        val source = script("""
            t = ticker.heikinashi(syminfo.tickerid)
            [a,b] = request.security(t, "5", [open, ta.ema(close, 2)])
            plot(a)
            plot(b)
        """)
        val cache = PineTargetCache()
        val feed = bars.mapIndexed { i, c -> c.copy(timeMs = i * 300_000L) }
        val chart = List(11) { bars[it % 3].copy(timeMs = it * 60_000L) }
        fun compare(input: List<Candle>) {
            fun compute(store: PineTargetCache?) = runPine(source, chart, instrument, Timeframe.M1,
                lastBarConfirmed = false, security = PineSecurityContext(mapOf(Timeframe.M5 to input), asOf = 630_000, targetCache = store))
            val reference = compute(null)
            val actual = compute(cache)
            actual.plots.forEachIndexed { i, plot -> assertContentEquals(reference.plots[i].values, plot.values) }
        }
        compare(feed)
        compare(feed.dropLast(1) + feed.last().copy(close = 755))
        compare(feed.toMutableList().also { it[0] = it[0].copy(high = 1817) })
    }

    @Test fun screenerOnlyDoesNotLeakIntoChartAndCanBeRemovedFromAll() {
        val plots = execute("""
            plot(close, display = display.pine_screener)
            plot(close, display = display.all - display.pine_screener)
            plot(open, display = display.data_window + display.pine_screener)
        """).plots
        assertFalse(plots[0].displayed || plots[0].dataWindow || plots[0].statusLine)
        assertTrue(plots[1].displayed && plots[1].dataWindow && plots[1].statusLine)
        assertFalse(plots[2].displayed || plots[2].statusLine)
        assertTrue(plots[2].dataWindow)
    }

    @Test fun runtimeModePropagatesToRequestsAndNeverReusesTheOtherModesResult() {
        val script = script("""
            simple string mode = runtime.calculation.mode
            plot(mode == runtime.calculation.mode.chart ? 1 : 0)
            plot(request.security("", "5", runtime.calculation.mode == runtime.calculation.mode.alert ? 1 : 0))
        """)
        val cache = PineTargetCache()
        val input = List(5) { bars.first().copy(timeMs = it * 60_000L) }
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        for (alert in listOf(false, true, false)) {
            val context = PineSecurityContext(mapOf(Timeframe.M5 to listOf(bars.first())), targetCache = cache, alertCalculation = alert)
            val plots = assertNotNull(session.update(input, false, true, context)).plots
            assertEquals(if (alert) 0.0 else 1.0, plots[0].values.last())
            assertEquals(if (alert) 1.0 else 0.0, plots[1].values.last())
        }
    }
}
