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

class PineReportedIndicatorsTest {
    private val instrument = Instrument("MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val candles = List(200) { i ->
        val value = 10_000L + i * 10 + (i % 13 - 6) * 7
        Candle(i * 60_000L, value - 12, value + 40, value - 35, value, 100L + i)
    }

    @Test fun originalSmaRunsAndStringAndSourceInputsControlTheResult() {
        val script = compilePine(smaSource)
        val type = script.inputs.single { it.title == "Type" }
        val source = script.inputs.single { it.title == "Source" }
        assertEquals(PineInputKind.STRING, type.kind)
        assertTrue("SMA + Bollinger Bands" in type.stringOptions)
        assertEquals(PineInputKind.SOURCE, source.kind)
        val plain = runPine(script, candles, instrument, Timeframe.M1)
        assertEquals(candles.takeLast(9).map { it.close / 100.0 }.average(), plain.plots[0].values.last(), 1e-9)
        assertFalse(plain.plots[1].displayed)
        val configured = runPine(script, candles, instrument, Timeframe.M1,
            inputOverrides = mapOf(type.key to "SMA + Bollinger Bands", source.key to "high"))
        assertEquals(candles.takeLast(9).map { it.high / 100.0 }.average(), configured.plots[0].values.last(), 1e-9)
        assertTrue(configured.plots[1].displayed)
        assertTrue(configured.plots[2].values.last() > configured.plots[3].values.last())
        assertNotNull(configured.fills.single().colors.last())
        assertNotNull(pineInputError(script, mapOf(type.key to "invalid")))
    }

    @Test fun originalSupertrendAcceptsFillGapsAndComputesAlertConditions() {
        val script = compilePine("""
            //@version=6
            indicator("Supertrend", overlay = true, timeframe = "", timeframe_gaps = true)
            atrPeriod = input.int(10, "ATR Length", minval = 1)
            factor = input.float(3.0, "Factor", minval = 0.01, step = 0.01)
            [supertrend, direction] = ta.supertrend(factor, atrPeriod)
            supertrend := barstate.isfirst ? na : supertrend
            upTrend = plot(direction < 0 ? supertrend : na, "Up Trend", color = color.green, style = plot.style_linebr)
            downTrend = plot(direction < 0 ? na : supertrend, "Down Trend", color = color.red, style = plot.style_linebr)
            bodyMiddle = plot(barstate.isfirst ? na : (open + close) / 2, "Body Middle", display = display.none)
            fill(bodyMiddle, upTrend, title = "Uptrend background", color = color.new(color.green, 90), fillgaps = false)
            fill(bodyMiddle, downTrend, title = "Downtrend background", color = color.new(color.red, 90), fillgaps = false)
            alertcondition(direction[1] > direction, title = "Downtrend to Uptrend")
            alertcondition(direction[1] < direction, title = "Uptrend to Downtrend")
            alertcondition(direction[1] != direction, title = "Trend Change")
        """.trimIndent())
        val result = runPine(script, candles, instrument, Timeframe.M1)
        assertEquals(3, result.plots.size)
        assertFalse(result.plots.last().displayed)
        assertEquals(listOf(false, false), result.fills.map { it.fillGaps })
        assertTrue(result.alerts.last().values.any { it })
    }

    @Test fun sessionInputFiltersOvernightBarsInExchangeTimeAndAcceptsOverrides() {
        val script = compilePine("""
            //@version=6
            indicator("Session")
            hours = input.session("1700-1600", "Hours")
            plot(not na(time(timeframe.period, hours + ":2", syminfo.timezone)) ? 1 : 0)
            plot(time_close("60", hours + ":2"))
        """.trimIndent())
        val timestamps = listOf("2026-07-19T21:59:00Z", "2026-07-19T22:00:00Z",
            "2026-07-20T20:59:00Z", "2026-07-20T21:00:00Z", "2026-07-20T22:00:00Z")
            .map { kotlin.time.Instant.parse(it).toEpochMilliseconds() }
        val bars = timestamps.mapIndexed { index, time -> candles[index].copy(timeMs = time) }
        val result = runPine(script, bars, instrument, Timeframe.M1)
        assertEquals(listOf(0.0, 1.0, 1.0, 0.0, 0.0), result.plots[0].values.toList())
        assertEquals(timestamps[3].toDouble(), result.plots[1].values[2])
        val hours = script.inputs.single()
        assertNotNull(pineInputError(script, mapOf(hours.key to "2700-1600")))
        val configured = runPine(script, bars, instrument, Timeframe.M1,
            inputOverrides = mapOf(hours.key to "1530-1600"))
        assertEquals(listOf(0.0, 0.0, 1.0, 0.0, 0.0), configured.plots[0].values.toList())
    }

    @Test fun emaVariantRunsWithTheSameIndicatorDeclaration() {
        val emaSource = smaSource.replace("Simple moving average", "Exponential moving average")
            .replace("out = ta.sma(src, len)", "out = ta.ema(src, len)")
        val result = runPine(compilePine(emaSource), candles, instrument, Timeframe.M1)
        val independent = candles.foldIndexed(0.0) { index, previous, candle ->
            val close = candle.close / 100.0
            if (index == 0) close else 0.2 * close + 0.8 * previous
        }
        assertEquals(independent, result.plots.first().values.last(), 1e-9)
    }

    @Test fun originalBollingerBarsRetainsBothCandleLayersAndTheirColors() {
        val script = compilePine(bollingerBarsSource)
        assertTrue(script.explicitPlotZorder)
        assertEquals(false, script.behindChart)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        assertEquals(2, result.candlePlots.size)
        val (wicks, bodies) = result.candlePlots
        assertEquals(listOf(wicks.id, bodies.id), result.visualOrder)
        assertEquals(candles.last().high / 100.0, wicks.opens.last())
        assertEquals(candles.last().low / 100.0, wicks.closes.last())
        assertEquals(candles.last().open / 100.0, bodies.opens.last())
        assertEquals(candles.last().close / 100.0, bodies.closes.last())
        assertEquals(0xFF089981.toInt(), bodies.colors.last())
        assertEquals(null, wicks.wickColors.last())
    }

    @Test fun realtimeCandlePlotsRollBackAndHonorShowLast() {
        val script = compilePine("""
            //@version=6
            indicator("Candles", overlay=true)
            plotcandle(open, high, low, close, color=close > open ? color.green : color.red, show_last=2)
        """.trimIndent())
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val initial = candles.take(3)
        val first = assertNotNull(session.update(initial, true, false))
        assertTrue(first.candlePlots.single().opens.first().isNaN())
        val revised = initial.dropLast(1) + initial.last().copy(close = initial.last().open - 5)
        val tick = assertNotNull(session.update(revised, true, false))
        assertEquals(0xFFF23645.toInt(), tick.candlePlots.single().colors.last())
        assertEquals(0xFF4CAF50.toInt(), first.candlePlots.single().colors.last())
        val next = assertNotNull(session.update(revised + candles[3], true, false))
        assertTrue(next.candlePlots.single().opens.take(2).all(Double::isNaN))
        assertTrue(next.candlePlots.single().opens.takeLast(2).all(Double::isFinite))
    }

    @Test fun realtimeGradientAndAlertArraysDoNotMutatePreviousSnapshots() {
        val script = compilePine("""
            //@version=6
            indicator("Realtime", overlay=true)
            p = plot(close)
            q = plot(open)
            fill(p, q, high, low, top_color=color.green, bottom_color=color.red)
            alertcondition(close > open, "Rising", "Rising bar")
        """.trimIndent())
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val firstBars = candles.take(3)
        val first = assertNotNull(session.update(firstBars, true, false))
        val oldTop = assertNotNull(first.fills.single().gradient).top.last()
        assertTrue(first.alerts.single().values.last())
        val changedBars = firstBars.dropLast(1) + firstBars.last().copy(high = firstBars.last().high + 100, close = firstBars.last().open - 5)
        val updated = assertNotNull(session.update(changedBars, true, false))
        assertEquals(oldTop, first.fills.single().gradient!!.top.last())
        assertTrue(first.alerts.single().values.last())
        assertEquals(oldTop + 1.0, updated.fills.single().gradient!!.top.last(), 1e-9)
        assertFalse(updated.alerts.single().values.last())
    }

    @Test fun originalRsiCalculatesRendersGradientsAndDeclaresAlertConditions() {
        val script = compilePine(rsiSource)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        val expected = runPine(compilePine("//@version=6\nindicator(\"reference\")\nplot(ta.rsi(close, 14))"), candles, instrument, Timeframe.M1)
        assertEquals("price", result.valueFormat)
        assertEquals(2, result.precision)
        assertEquals(expected.plots.single().values.last(), result.plots.first().values.last(), 1e-8)
        assertEquals(2, result.fills.count { it.gradient != null })
        assertEquals(2, result.alerts.size)
        assertTrue(result.alerts.all { alert -> alert.values.none { it } })
        val type = script.inputs.single { it.title == "Type" }
        val divergence = script.inputs.single { it.title == "Calculate Divergence" }
        val bands = runPine(script, candles, instrument, Timeframe.M1,
            inputOverrides = mapOf(type.key to "SMA + Bollinger Bands", divergence.key to "true"))
        assertTrue(bands.plots.any { it.title == "Upper Bollinger Band" && it.displayed && it.values.last().isFinite() })
    }

    @Test fun invalidDeclarationTimeframesAreRejected() {
        val error = assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"X\", timeframe=\"1H\")\nplot(close)") }
        assertTrue(error.message.orEmpty().contains("timeframe"))
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"X\", timeframe_gaps=true)\nplot(close)") }
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"X\", timeframe=\"1D\")\nlabel.new(bar_index, close)") }
    }

    @Test fun providedFvgV6ExecutesAcrossFiveThousandBars() {
        val bars = List(5_000) { i ->
            val value = 10_000L + (i / 60) * 200L + (i % 5) * 8L
            Candle(i * 60_000L, value, value + 20, value - 20, value + 5, 200L)
        }
        val result = runPine(compilePine(fvgRegressionSource), bars, instrument, Timeframe.M1)
        assertEquals("FVG Order Blocks [BigBeluga]", result.title)
        assertTrue(result.drawings.any { it is PineDrawing.Box })
        assertTrue(result.drawings.filterIsInstance<PineDrawing.Box>().all { it.top.isFinite() && it.bottom.isFinite() })
    }
}

private val smaSource = """
//@version=6
indicator(title="Simple moving average", shorttitle="SMA", overlay=true, timeframe="", timeframe_gaps=true)
len = input.int(9, minval=1, title="Length")
src = input(close, title="Source")
offset = input.int(title="Offset", defval=0, minval=-500, maxval=500, display = display.none)
out = ta.sma(src, len)
plot(out, color=color.blue, title="MA", offset=offset)
GRP = "Smoothing"
TT_BB = "Only applies when 'SMA + Bollinger Bands' is selected. Determines the distance between the SMA and the bands."
maTypeInput = input.string("None", "Type", options = ["None", "SMA", "SMA + Bollinger Bands", "EMA", "SMMA (RMA)", "WMA", "VWMA"], group = GRP, display = display.none)
var isBB = maTypeInput == "SMA + Bollinger Bands"
maLengthInput = input.int(14, "Length", group = GRP, display = display.none, active = maTypeInput != "None")
bbMultInput = input.float(2.0, "BB StdDev", minval = 0.001, maxval = 50, step = 0.5, tooltip = TT_BB, group = GRP, display = display.none, active = isBB)
var enableMA = maTypeInput != "None"
ma(source, length, MAtype) =>
	switch MAtype
		"SMA"                   => ta.sma(source, length)
		"SMA + Bollinger Bands" => ta.sma(source, length)
		"EMA"                   => ta.ema(source, length)
		"SMMA (RMA)"            => ta.rma(source, length)
		"WMA"                   => ta.wma(source, length)
		"VWMA"                  => ta.vwma(source, length)
smoothingMA = enableMA ? ma(out, maLengthInput, maTypeInput) : na
smoothingStDev = isBB ? ta.stdev(out, maLengthInput) * bbMultInput : na
plot(smoothingMA, "SMA-based MA", color=color.yellow, display = enableMA ? display.all : display.none, editable = enableMA)
bbUpperBand = plot(smoothingMA + smoothingStDev, title = "Upper Bollinger Band", color=color.green, display = isBB ? display.all : display.none, editable = isBB)
bbLowerBand = plot(smoothingMA - smoothingStDev, title = "Lower Bollinger Band", color=color.green, display = isBB ? display.all : display.none, editable = isBB)
fill(bbUpperBand, bbLowerBand, color= isBB ? color.new(color.green, 90) : na, title="Bollinger Bands Background Fill", display = isBB ? display.all : display.none, editable = isBB)
""".trimIndent()

private val bollingerBarsSource = """
//@version=6
indicator("Bollinger Bars", shorttitle = "Bollinger bars", overlay = true, explicit_plot_zorder = true, behind_chart = false)
plotcandle(high, high, low, low, "Bollinger Bars Wicks", color = #0D349E, bordercolor = #0D349E, wickcolor = na, display = display.pane)
col = close > open ? #089981 : #F23645
plotcandle(open, high, low, close, "Bollinger Bars Body", color = col, bordercolor = col, wickcolor = na)
""".trimIndent()

private val rsiSource = """
//@version=6
indicator(title="Relative strength index", shorttitle="RSI", format=format.price, precision=2, timeframe="", timeframe_gaps=true)
rsiLengthInput = input.int(14, minval=1, title="RSI Length", group="RSI Settings")
rsiSourceInput = input.source(close, "Source", group="RSI Settings")
calculateDivergence = input.bool(false, title="Calculate Divergence", group="RSI Settings", display = display.none, tooltip = "Calculating divergences is needed in order for divergence alerts to fire.")
change = ta.change(rsiSourceInput)
up = ta.rma(math.max(change, 0), rsiLengthInput)
down = ta.rma(-math.min(change, 0), rsiLengthInput)
rsi = down == 0 ? 100 : up == 0 ? 0 : 100 - (100 / (1 + up / down))
rsiPlot = plot(rsi, "RSI", color=#7E57C2)
rsiUpperBand = hline(70, "RSI Upper Band", color=#787B86)
midline = hline(50, "RSI Middle Band", color=color.new(#787B86, 50))
rsiLowerBand = hline(30, "RSI Lower Band", color=#787B86)
fill(rsiUpperBand, rsiLowerBand, color=color.rgb(126, 87, 194, 90), title="RSI Background Fill")
midLinePlot = plot(50, color = na, editable = false, display = display.none)
fill(rsiPlot, midLinePlot, 100, 70, top_color = color.new(color.green, 0), bottom_color = color.new(color.green, 100),  title = "Overbought Gradient Fill")
fill(rsiPlot, midLinePlot, 30, 0, top_color = color.new(color.red, 100), bottom_color = color.new(color.red, 0), title = "Oversold Gradient Fill")
GRP = "Smoothing"
TT_BB = "Only applies when 'SMA + Bollinger Bands' is selected. Determines the distance between the SMA and the bands."
maTypeInput = input.string("SMA", "Type", options = ["None", "SMA", "SMA + Bollinger Bands", "EMA", "SMMA (RMA)", "WMA", "VWMA"], group = GRP, display = display.none)
var isBB = maTypeInput == "SMA + Bollinger Bands"
maLengthInput = input.int(14, "Length", group = GRP, display = display.none, active = maTypeInput != "None")
bbMultInput = input.float(2.0, "BB StdDev", minval = 0.001, maxval = 50, step = 0.5, tooltip = TT_BB, group = GRP, display = display.none, active = isBB)
var enableMA = maTypeInput != "None"
ma(source, length, MAtype) =>
	switch MAtype
		"SMA"                   => ta.sma(source, length)
		"SMA + Bollinger Bands" => ta.sma(source, length)
		"EMA"                   => ta.ema(source, length)
		"SMMA (RMA)"            => ta.rma(source, length)
		"WMA"                   => ta.wma(source, length)
		"VWMA"                  => ta.vwma(source, length)
smoothingMA = enableMA ? ma(rsi, maLengthInput, maTypeInput) : na
smoothingStDev = isBB ? ta.stdev(rsi, maLengthInput) * bbMultInput : na
plot(smoothingMA, "RSI-based MA", color=color.yellow, display = enableMA ? display.all : display.none, editable = enableMA)
bbUpperBand = plot(smoothingMA + smoothingStDev, title = "Upper Bollinger Band", color=color.green, display = isBB ? display.all : display.none, editable = isBB)
bbLowerBand = plot(smoothingMA - smoothingStDev, title = "Lower Bollinger Band", color=color.green, display = isBB ? display.all : display.none, editable = isBB)
fill(bbUpperBand, bbLowerBand, color= isBB ? color.new(color.green, 90) : na, title="Bollinger Bands Background Fill", display = isBB ? display.all : display.none, editable = isBB)
lookbackRight = 5
lookbackLeft = 5
rangeUpper = 60
rangeLower = 5
bearColor = color.red
bullColor = color.green
textColor = color.white
noneColor = color.new(color.white, 100)
_inRange(bool cond) =>
    bars = ta.barssince(cond)
    rangeLower <= bars and bars <= rangeUpper
plFound = false
phFound = false
bullCond = false
bearCond = false
rsiLBR = rsi[lookbackRight]
if calculateDivergence
    plFound := not na(ta.pivotlow(rsi, lookbackLeft, lookbackRight))
    rsiHL = rsiLBR > ta.valuewhen(plFound, rsiLBR, 1) and _inRange(plFound[1])
    lowLBR = low[lookbackRight]
    priceLL = lowLBR < ta.valuewhen(plFound, lowLBR, 1)
    bullCond := priceLL and rsiHL and plFound
    phFound := not na(ta.pivothigh(rsi, lookbackLeft, lookbackRight))
    rsiLH = rsiLBR < ta.valuewhen(phFound, rsiLBR, 1) and _inRange(phFound[1])
    highLBR = high[lookbackRight]
    priceHH = highLBR > ta.valuewhen(phFound, highLBR, 1)
    bearCond := priceHH and rsiLH and phFound
plot(
     plFound   ? rsiLBR : na,
     offset    = -lookbackRight,
     title     = "Regular Bullish",
     linewidth = 2,
     color     = (bullCond ? bullColor : noneColor),
     display   = display.pane,
     editable  = calculateDivergence)
plotshape(
     bullCond  ? rsiLBR : na,
     offset    = -lookbackRight,
     title     = "Regular Bullish Label",
     text      = " Bull ",
     style     = shape.labelup,
     location  = location.absolute,
     color     = bullColor,
     textcolor = textColor,
     display   = display.pane,
     editable  = calculateDivergence)
plot(
     phFound   ? rsiLBR : na,
     offset    = -lookbackRight,
     title     = "Regular Bearish",
     linewidth = 2,
     color     = (bearCond ? bearColor : noneColor),
     display   = display.pane,
     editable  = calculateDivergence)
plotshape(
     bearCond  ? rsiLBR : na,
     offset    = -lookbackRight,
     title     = "Regular Bearish Label",
     text      = " Bear ",
     style     = shape.labeldown,
     location  = location.absolute,
     color     = bearColor,
     textcolor = textColor,
     display   = display.pane,
     editable  = calculateDivergence)
alertcondition(bullCond, title='Regular Bullish Divergence', message="Found a new Regular Bullish Divergence, `Pivot Lookback Right` number of bars to the left of the current bar.")
alertcondition(bearCond, title='Regular Bearish Divergence', message='Found a new Regular Bearish Divergence, `Pivot Lookback Right` number of bars to the left of the current bar.')
""".trimIndent()
