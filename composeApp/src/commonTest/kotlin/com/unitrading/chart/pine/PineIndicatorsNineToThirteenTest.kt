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
import kotlin.time.Instant

class PineIndicatorsNineToThirteenTest {
    private val instrument = Instrument("TEST", "Test", "期货", 2, tickSize = 1, tickValueMicrosPerLot = 1)
    private val candles = List(150) { i ->
        val price = 10_000L + i * 3 + (i % 17 - 8) * 7
        Candle(i * 60_000L, price - 5, price + 25 + (i % 4) * 3, price - 25, price, (i % 7 + 1).toLong())
    }

    @Test fun stochasticScriptCalculatesRawAndSmoothedValues() {
        val result = runPine(compilePine(stochSource), candles, instrument, Timeframe.M1)
        val latest = candles.takeLast(14)
        val high = latest.maxOf { it.high } / 100.0
        val low = latest.minOf { it.low } / 100.0
        val expected = 100.0 * (candles.last().close / 100.0 - low) / (high - low)
        assertEquals(expected, result.plots[0].values.last(), 1e-9)
        assertTrue(result.plots[0].values.take(13).all(Double::isNaN))
        assertEquals(result.plots[0].values.takeLast(3).average(), result.plots[1].values.last(), 1e-9)
    }

    @Test fun dmiScriptAndBuiltinProduceTheSameSeries() {
        val scripted = runPine(compilePine(dmiSource), candles, instrument, Timeframe.M1)
        val builtin = runPine(compilePine("//@version=6\nindicator(\"DMI\")\n[p, m, a] = ta.dmi(14, 14)\nplot(a)\nplot(p)\nplot(m)"), candles, instrument, Timeframe.M1)
        for ((left, right) in scripted.plots.zip(builtin.plots)) {
            for ((actual, expected) in left.values.zip(right.values)) {
                if (actual.isNaN()) assertTrue(expected.isNaN()) else assertEquals(actual, expected, 1e-8)
            }
        }
    }

    @Test fun userAdxFunctionAndGenericIntegerInputsRun() {
        val script = compilePine(adxSource)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        val dmi = runPine(compilePine(dmiSource), candles, instrument, Timeframe.M1)
        assertEquals(dmi.plots.first().values.last(), result.plots.single().values.last(), 1e-8)
        assertTrue(script.inputs.any { it.title == "ADX Smoothing" && it.kind == PineInputKind.INT })
    }

    @Test fun fixnanFillsValuesButDoesNotAcceptBooleanInputs() {
        val script = compilePine("//@version=6\nindicator(\"X\")\nplot(fixnan(bar_index == 1 ? 7 : na))")
        val result = runPine(script, candles.take(5), instrument, Timeframe.M1).plots.single().values
        assertTrue(result[0].isNaN()); assertEquals(listOf(7.0, 7.0, 7.0, 7.0), result.drop(1))
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"X\")\nplot(fixnan(true) ? 1 : 0)") }
    }

    @Test fun vwapAnchorsAndWeightsPricesAndBands() {
        val bars = listOf(Candle(0, 100, 100, 100, 100, 1), Candle(60_000, 300, 300, 300, 300, 3),
            Candle(120_000, 500, 500, 500, 500, 2))
        val script = compilePine("""
            //@version=6
            indicator("VWAP")
            [v, upper, lower] = ta.vwap(close, bar_index == 0 or bar_index == 2, 1)
            plot(v)
            plot(upper)
            plot(lower)
        """.trimIndent())
        val result = runPine(script, bars, instrument, Timeframe.M1)
        assertEquals(1.0, result.plots[0].values[0]); assertEquals(2.5, result.plots[0].values[1])
        assertEquals(2.5 + kotlin.math.sqrt(.75), result.plots[1].values[1], 1e-9)
        assertEquals(2.5 - kotlin.math.sqrt(.75), result.plots[2].values[1], 1e-9)
        assertEquals(5.0, result.plots[0].values[2]); assertEquals(5.0, result.plots[1].values[2])
    }

    @Test fun realtimeVwapRecomputesTheOpenBarWithoutDoubleCountingItsVolume() {
        val script = compilePine("//@version=6\nindicator(\"X\")\nplot(ta.vwap(close, barstate.isfirst))")
        val firstBars = listOf(Candle(0, 100, 100, 100, 100, 1), Candle(60_000, 300, 300, 300, 300, 3))
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val first = assertNotNull(session.update(firstBars, true, false))
        assertEquals(2.5, first.plots.single().values.last())
        val revised = firstBars.dropLast(1) + firstBars.last().copy(high=500, close=500)
        val next = assertNotNull(session.update(revised, true, false))
        assertEquals(4.0, next.plots.single().values.last())
        assertEquals(2.5, first.plots.single().values.last())
        val extended = revised + Candle(120_000, 700, 700, 700, 700, 1)
        val newBar = assertNotNull(session.update(extended, true, false))
        assertEquals(4.6, newBar.plots.single().values.last(), 1e-10)
    }

    @Test fun userVwapScriptRunsWithSelectableInputsAndExplicitUnavailableEvents() {
        val script = compilePine(vwapSource)
        val result = runPine(script, candles, instrument, Timeframe.M1)
        val weighted = candles.sumOf { (it.high + it.low + it.close) / 300.0 * it.volume!! } / candles.sumOf { it.volume!! }
        assertEquals(weighted, result.plots[0].values.last(), 1e-8)
        assertTrue(result.plots[1].displayed)
        assertFalse(result.plots[3].displayed)
        val anchor = script.inputs.single { it.title == "Anchor Period" }
        // The script explicitly opts into ignore_invalid_symbol. No issuer event
        // may be invented for a futures contract to start an otherwise empty VWAP.
        for (period in listOf("Earnings", "Dividends", "Splits")) {
            val missing = runPine(script, candles, instrument, Timeframe.M1, inputOverrides = mapOf(anchor.key to period))
            assertTrue(missing.plots[0].values.all { it.isNaN() }, period)
            assertTrue(missing.logs.single().let { it.level == PineLogLevel.WARNING && "财报" in it.message })
        }
        assertTrue(script.inputs.any { it.title == "Hide VWAP on 1D or Above" })
    }

    @Test fun cmeSessionResetUsesChicagoTradingDayAcrossDaylightSavingTime() {
        val mes = Instrument("@MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
        fun c(iso: String, price: Long) = Candle(Instant.parse(iso).toEpochMilliseconds(), price, price, price, price, 1)
        val bars = listOf(c("2026-03-06T21:59:00Z", 100), c("2026-03-08T22:00:00Z", 200),
            c("2026-03-09T00:00:00Z", 400), c("2026-03-09T22:00:00Z", 600))
        val script = compilePine("//@version=6\nindicator(\"X\")\nnew = timeframe.change(\"D\")\n[v, u, l] = ta.vwap(close, new or barstate.isfirst, 1)\nplot(v)")
        val values = runPine(script, bars, mes, Timeframe.M1).plots.single().values
        assertEquals(listOf(1.0, 2.0, 3.0, 6.0), values.toList())
    }

    @Test fun regularSessionIntradayBoundariesStartAtTheRegularOpen() {
        val mes = Instrument("@MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
        fun c(iso: String) = Candle(Instant.parse(iso).toEpochMilliseconds(), 100, 100, 100, 100, 1)
        val bars = listOf(c("2026-07-01T13:30:00Z"), c("2026-07-01T14:00:00Z"),
            c("2026-07-01T14:29:00Z"), c("2026-07-01T14:30:00Z"))
        val script = compilePine("//@version=6\nindicator(\"X\")\nplot(timeframe.change(\"60\") ? 1 : 0)")
        val result = runPine(script, bars, mes, Timeframe.M1, security = PineSecurityContext(emptyMap(), regular = true))
        assertEquals(listOf(0.0, 0.0, 0.0, 1.0), result.plots.single().values.toList())
    }

    @Test fun requestedRegularSessionPreservesIntradayBoundaries() {
        val mes = Instrument("@MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
        val open = Instant.parse("2026-07-01T13:30:00Z").toEpochMilliseconds()
        fun c(time: Long) = Candle(time, 100, 100, 100, 100, 1)
        val bars = List(70) { c(open + it * 60_000L) }
        val feed = List(14) { c(open + it * 300_000L) }
        val script = compilePine("//@version=6\nindicator(\"X\")\nplot(request.security(syminfo.tickerid, \"5\", timeframe.change(\"60\")) ? 1 : 0)")
        val context = PineSecurityContext(mapOf(Timeframe.M5 to feed), regular = true)
        val result = runPine(script, bars, mes, Timeframe.M1, security = context).plots.single().values
        assertEquals(0.0, result[40])
        assertTrue(result.drop(60).any { it == 1.0 })
    }

    @Test fun ignoredConditionalBranchesDoNotNeedMatchingReturnTypes() {
        val source = """
            //@version=6
            indicator("FVG", overlay=true)
            var array<box> boxes = array.new<box>()
            if barstate.isfirst
                boxes.push(box.new(bar_index, high, bar_index + 1, low))
            int i = 0
            while i < boxes.size()
                box b = boxes.get(i)
                if close > open
                    box.delete(b)
                    boxes.remove(i)
                else
                    i += 1
            plot(boxes.size())
        """.trimIndent()
        val result = runPine(compilePine(source), candles.take(2), instrument, Timeframe.M1)
        assertEquals(0.0, result.plots.single().values.last())
        assertFailsWith<PineException> { compilePine("//@version=6\nindicator(\"bad\")\nval = if close > open\n    box.new(0, 1, 1, 0)\nelse\n    1\nplot(close)") }
    }

    @Test fun userOrderBlocksScriptCompilesBeyondNinetySixVariables() {
        val script = compilePine(orderBlocksSource)
        assertEquals("Order B&B's", script.title)
    }

    @Test fun providedFvgV6RunsItsFullLoopAndDrawsZones() {
        val bars = List(5_000) { i ->
            val value = 10_000L + (if (i / 80 % 2 == 0) 0 else 1_000) + (i / 160) * 5L
            Candle(i * 60_000L, value, value + 20, value - 20, value + 5, 200L)
        }
        val result = runPine(compilePine(fvgUserV6), bars, instrument, Timeframe.M1)
        assertTrue(result.drawings.any { it is PineDrawing.Box })
        assertTrue(result.drawings.size <= 500)
    }

    @Test fun userOrderBlocksDrawsWithMultipleSecurityFeeds() {
        val script = compilePine(orderBlocksSource)
        val chart = List(5_000) { i -> Candle(i * 60_000L, 11_000, 11_025, 10_975, 11_010, 100) }
        fun feed(duration: Long, count: Int) = List(count) { i ->
            if (i % 2 == 0) Candle(i * duration, 10_200, 10_300, 9_900, 10_000, 100)
            else Candle(i * duration, 10_000, 10_600, 9_900, 10_500, 100)
        }
        val feeds = mapOf(Timeframe.H1 to feed(3_600_000, 84),
            Timeframe.ofMinutes(240) to feed(14_400_000, 21), Timeframe.D1 to feed(86_400_000, 4))
        val security = PineSecurityContext(feeds)
        val result = runPine(script, chart, instrument, Timeframe.M1, security = security)
        assertTrue(result.drawings.any { it is PineDrawing.Box })
        assertTrue(result.drawings.any { it is PineDrawing.Label && it.shape == PineShape.LABEL_LEFT })
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val first = requireNotNull(session.update(chart, true, false, PineSecurityContext(feeds)))
        val nextBars = chart.dropLast(1) + chart.last().copy(high = chart.last().high + 20)
        val next = requireNotNull(session.update(nextBars, true, false, PineSecurityContext(feeds)))
        assertEquals(first.drawings.size, next.drawings.size)
        assertTrue(next.drawings.any { it is PineDrawing.Box })
    }
}

private val stochSource = """
//@version=6
indicator(title="Stochastic", shorttitle="Stoch", format=format.price, precision=2, timeframe="", timeframe_gaps=true)
periodK = input.int(14, title="%K Length", minval=1)
smoothK = input.int(1, title="%K Smoothing", minval=1)
periodD = input.int(3, title="%D Smoothing", minval=1)
k = ta.sma(ta.stoch(close, high, low, periodK), smoothK)
d = ta.sma(k, periodD)
plot(k, title="%K", color=#2962FF)
plot(d, title="%D", color=#FF6D00)
h0 = hline(80, "Upper Band", color=#787B86)
hline(50, "Middle Band", color=color.new(#787B86, 50))
h1 = hline(20, "Lower Band", color=#787B86)
fill(h0, h1, color=color.rgb(33, 150, 243, 90), title="Background")
""".trimIndent()

private val dmiSource = """
//@version=6
indicator(title="Directional movement index", shorttitle="DMI", format=format.price, precision=4, timeframe="", timeframe_gaps=true)
TT_ADX_LEN = "The time period to be used in calculating the ADX which has a smoothing component."
TT_DI_LEN = "The time period to be used in calculating the DI (Directional Indicator)."
lensig = input.int(14, "ADX Smoothing", minval=1, tooltip=TT_ADX_LEN)
len = input.int(14, "DI Length", minval=1, tooltip=TT_DI_LEN)
up = ta.change(high)
down = -ta.change(low)
plusDM = na(up) ? na : (up > down and up > 0 ? up : 0)
minusDM = na(down) ? na : (down > up and down > 0 ? down : 0)
trur = ta.rma(ta.tr, len)
plus = fixnan(100 * ta.rma(plusDM, len) / trur)
minus = fixnan(100 * ta.rma(minusDM, len) / trur)
sum = plus + minus
adx = 100 * ta.rma(math.abs(plus - minus) / (sum == 0 ? 1 : sum), lensig)
plot(adx, color=#F50057, title="ADX")
plot(plus, color=#2962FF, title="+DI")
plot(minus, color=#FF6D00, title="-DI")
""".trimIndent()

private val adxSource = """
//@version=6
indicator("Average directional index", shorttitle="ADX", format=format.price, precision=2, timeframe="", timeframe_gaps=true)
adxlen = input(14, title="ADX Smoothing")
dilen = input(14, title="DI Length")
dirmov(len) =>
    up = ta.change(high)
    down = -ta.change(low)
    plusDM = na(up) ? na : (up > down and up > 0 ? up : 0)
    minusDM = na(down) ? na : (down > up and down > 0 ? down : 0)
    truerange = ta.rma(ta.tr, len)
    plus = fixnan(100 * ta.rma(plusDM, len) / truerange)
    minus = fixnan(100 * ta.rma(minusDM, len) / truerange)
    [plus, minus]
adx(dilen, adxlen) =>
    [plus, minus] = dirmov(dilen)
    sum = plus + minus
    adx = 100 * ta.rma(math.abs(plus - minus) / (sum == 0 ? 1 : sum), adxlen)
sig = adx(dilen, adxlen)
plot(sig, color=color.red, title="ADX")
""".trimIndent()

private val vwapSource = """
//@version=6
indicator(title="Volume-weighted average price", shorttitle="VWAP", overlay=true, timeframe="", timeframe_gaps=true)
hideonDWM = input(false, title="Hide VWAP on 1D or Above", group="VWAP Settings", display = display.none)
var anchor = input.string(defval="Session", title="Anchor Period", options=["Session", "Week", "Month", "Quarter", "Year", "Decade", "Century", "Earnings", "Dividends", "Splits"], group="VWAP Settings")
src = input(title="Source", defval=hlc3, group="VWAP Settings", display=display.none)
offset = input.int(0, title="Offset", group="VWAP Settings", display=display.none)
BANDS_GROUP = "Bands Settings"
CALC_MODE_TOOLTIP = "Determines the units used to calculate the distance of the bands. When 'Percentage' is selected, a multiplier of 1 means 1%."
calcModeInput = input.string("Standard Deviation", "Bands Calculation Mode", options=["Standard Deviation", "Percentage"], group=BANDS_GROUP, tooltip=CALC_MODE_TOOLTIP, display=display.none)
showBand_1 = input(true, title="Bands Multiplier #1", group=BANDS_GROUP, inline="band_1", display=display.none)
bandMult_1 = input.float(1.0, title="", group=BANDS_GROUP, inline="band_1", step=0.5, minval=0, display=display.none, active=showBand_1)
showBand_2 = input(false, title="Bands Multiplier #2", group=BANDS_GROUP, inline="band_2", display=display.none)
bandMult_2 = input.float(2.0, title="", group=BANDS_GROUP, inline="band_2", step=0.5, minval=0, display=display.none, active=showBand_2)
showBand_3 = input(false, title="Bands Multiplier #3", group=BANDS_GROUP, inline="band_3", display=display.none)
bandMult_3 = input.float(3.0, title="", group=BANDS_GROUP, inline="band_3", step=0.5, minval=0, display=display.none, active=showBand_3)
cumVolume = ta.cum(volume)
if barstate.islast and cumVolume == 0
    runtime.error("No volume is provided by the data vendor.")
isNewPeriod = switch anchor
    "Earnings" =>
        new_earnings_actual = request.earnings(syminfo.tickerid, earnings.actual, barmerge.gaps_on, barmerge.lookahead_on, ignore_invalid_symbol=true)
        new_earnings_standardized = request.earnings(syminfo.tickerid, earnings.standardized, barmerge.gaps_on, barmerge.lookahead_on, ignore_invalid_symbol=true)
        not na(new_earnings_actual) or not na(new_earnings_standardized)
    "Dividends" =>
        new_dividends = request.dividends(syminfo.tickerid, dividends.gross, barmerge.gaps_on, barmerge.lookahead_on, ignore_invalid_symbol=true)
        not na(new_dividends)
    "Splits" =>
        new_split = request.splits(syminfo.tickerid, splits.denominator, barmerge.gaps_on, barmerge.lookahead_on, ignore_invalid_symbol=true)
        not na(new_split)
    "Session" => timeframe.change("D")
    "Week" => timeframe.change("W")
    "Month" => timeframe.change("M")
    "Quarter" => timeframe.change("3M")
    "Year" => timeframe.change("12M")
    "Decade" => timeframe.change("12M") and year % 10 == 0
    "Century" => timeframe.change("12M") and year % 100 == 0
    => false
isEsdAnchor = anchor == "Earnings" or anchor == "Dividends" or anchor == "Splits"
if na(src[1]) and not isEsdAnchor
    isNewPeriod := true
float vwapValue = na
float upperBandValue1 = na
float lowerBandValue1 = na
float upperBandValue2 = na
float lowerBandValue2 = na
float upperBandValue3 = na
float lowerBandValue3 = na
if not (hideonDWM and timeframe.isdwm)
    [_vwap, _stdevUpper, _] = ta.vwap(src, isNewPeriod, 1)
    vwapValue := _vwap
    stdevAbs = _stdevUpper - _vwap
    bandBasis = calcModeInput == "Standard Deviation" ? stdevAbs : _vwap * 0.01
    upperBandValue1 := _vwap + bandBasis * bandMult_1
    lowerBandValue1 := _vwap - bandBasis * bandMult_1
    upperBandValue2 := _vwap + bandBasis * bandMult_2
    lowerBandValue2 := _vwap - bandBasis * bandMult_2
    upperBandValue3 := _vwap + bandBasis * bandMult_3
    lowerBandValue3 := _vwap - bandBasis * bandMult_3
plot(vwapValue, title="VWAP", color=#2962FF, offset=offset)
displayBand1 = showBand_1 ? display.all : display.none
upperBand_1 = plot(upperBandValue1, title="Upper Band #1", color=color.green, offset=offset, display=displayBand1, editable=showBand_1)
lowerBand_1 = plot(lowerBandValue1, title="Lower Band #1", color=color.green, offset=offset, display=displayBand1, editable=showBand_1)
fill(upperBand_1, lowerBand_1, title="Bands Fill #1", color=color.new(color.green, 95), display=displayBand1, editable=showBand_1)
displayBand2 = showBand_2 ? display.all : display.none
upperBand_2 = plot(upperBandValue2, title="Upper Band #2", color=color.olive, offset=offset, display=displayBand2, editable=showBand_2)
lowerBand_2 = plot(lowerBandValue2, title="Lower Band #2", color=color.olive, offset=offset, display=displayBand2, editable=showBand_2)
fill(upperBand_2, lowerBand_2, title="Bands Fill #2", color=color.new(color.olive, 95), display=displayBand2, editable=showBand_2)
displayBand3 = showBand_3 ? display.all : display.none
upperBand_3 = plot(upperBandValue3, title="Upper Band #3", color=color.teal, offset=offset, display=displayBand3, editable=showBand_3)
lowerBand_3 = plot(lowerBandValue3, title="Lower Band #3", color=color.teal, offset=offset, display=displayBand3, editable=showBand_3)
fill(upperBand_3, lowerBand_3, title="Bands Fill #3", color=color.new(color.teal, 95), display=displayBand3, editable=showBand_3)
""".trimIndent()
