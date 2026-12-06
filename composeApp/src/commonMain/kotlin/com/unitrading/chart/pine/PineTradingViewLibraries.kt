// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
// If a copy of the MPL was not distributed with this file, you can obtain one at https://mozilla.org/MPL/2.0/.
// This file contains adapted portions of TradingView Pine Script libraries.
// © TradingView
// Sources: https://www.tradingview.com/script/BICzyhq0-ta/ (versions 7, 8, 9, 11)
//          https://www.tradingview.com/script/cZnSLls2-RelativeValue/ (version 2)
//          https://www.tradingview.com/script/jDWyb5PG-TechnicalRating/ (version 3)
//          https://www.tradingview.com/script/bzIRuGXC-ZigZag/ (versions 7 and 9)
// Only the APIs needed by the bundled indicators and their dependencies are included.
// Names are qualified internally. Examples and unrelated exports are omitted.

package com.unitrading.chart.pine

internal data class PineBundledLibrary(
    val source: String, val symbols: Map<String, String> = emptyMap(), val dependencies: List<String> = emptyList(),
    val additionalTaSites: Int = 0,
)

private val relativeValue2 = """
type __tvRelative2_collectedData
    array<float> data
    array<int>   times
    int          startTime

method maintainArray(array<__tvRelative2_collectedData> id, simple int maxSize, series __tvRelative2_collectedData value) =>
    id.push(value)
    if id.size() > maxSize
        id.shift()

method calcAverageByTime(array<__tvRelative2_collectedData> id, series int timeOffset) =>
    float sum = 0.0
    for eachItem in id
        int   startTime = eachItem.startTime
        int   index     = eachItem.times.binary_search_leftmost(startTime + timeOffset)
        float adjData   = eachItem.data.size() - 1 >= index ? eachItem.data.get(index) : eachItem.data.last()
        sum += adjData
    float result = sum / id.size()

__tvRelative2_calcCumulativeSeries(series float source, series bool anchor, simple bool adjustRealtime = false) =>
    var float sum = 0.0
    var int lastAnchor = na
    if anchor
        sum := 0.0
        lastAnchor := time
    sum += source
    if adjustRealtime and not barstate.isconfirmed
        int    timePassed   = math.min(timenow, time_close) - lastAnchor
        int    timeTotal    = time_close - lastAnchor
        float  currentRatio = sum / timePassed
        sum := currentRatio * timeTotal
    float result = sum

__tvRelative2_averageAtTime(
     series float source, simple int length, simple string timeframe, simple bool isCumulative = true
 ) =>
    var array<__tvRelative2_collectedData> historicalData = array.new<__tvRelative2_collectedData>()
    var __tvRelative2_collectedData newData = __tvRelative2_collectedData.new(array.new<float>(), array.new<int>(), time(timeframe))
    bool anchor = timeframe.change(timeframe)
    float src = isCumulative ? __tvRelative2_calcCumulativeSeries(source, anchor) : source
    if anchor and newData.data.size() > 0
        historicalData.maintainArray(length, newData)
        newData := __tvRelative2_collectedData.new(array.new<float>(), array.new<int>(), time(timeframe))
    newData.times.push(time)
    newData.data.push(src)
    float result = historicalData.calcAverageByTime(time - newData.startTime)
""".trimIndent()

private val ta7 = """
__tvTa7_relativeVolume(
     simple int  length,              simple string anchorTimeframe = "D",
     simple bool isCumulative = true, simple bool   adjustRealtime  = true
 ) =>
    bool  anchor   = timeframe.change(anchorTimeframe)
    float currVol  = isCumulative ? __tvRelative2_calcCumulativeSeries(volume, anchor, adjustRealtime) : volume
    float pastVol  = __tvRelative2_averageAtTime(volume, length, anchorTimeframe, isCumulative)
    float volRatio = currVol / pastVol
    [currVol, pastVol, volRatio]
""".trimIndent()

private val ta8 = """
__tvTa8_upAndDownVolumeCalc() =>
    float posVol = 0.0
    float negVol = 0.0
    var bool isBuyVolume = true
    switch
        close > open     => isBuyVolume := true
        close < open     => isBuyVolume := false
        close > close[1] => isBuyVolume := true
        close < close[1] => isBuyVolume := false
    if isBuyVolume
        posVol += volume
    else
        negVol -= volume
    [posVol, negVol, posVol + negVol]

__tvTa8_requestUpAndDownVolume(string lowerTimeframe) =>
    [posVolArray, negVolArray, _] = request.security_lower_tf(syminfo.tickerid, lowerTimeframe, __tvTa8_upAndDownVolumeCalc())
    float posVol = posVolArray.sum()
    float negVol = negVolArray.sum()
    [posVol, negVol, posVol + negVol]
""".trimIndent()

private val ta9 = """
__tvTa9_ao(series float source = hl2, simple int shortLength = 5, simple int longLength = 34) =>
    float result = ta.sma(source, shortLength) - ta.sma(source, longLength)

__tvTa9_midpoint(series int length) =>
    float result = math.avg(ta.highest(length), ta.lowest(length))

__tvTa9_ichimoku(series int conLength = 9, series int baseLength = 26, series int senkouLength = 52) =>
    float tenkan      = __tvTa9_midpoint(conLength)
    float kijun       = __tvTa9_midpoint(baseLength)
    float senkouSpan1 = math.avg(tenkan, kijun)
    float senkouSpan2 = __tvTa9_midpoint(senkouLength)
    float chikou      = close
    [tenkan, kijun, senkouSpan1, senkouSpan2, chikou]

__tvTa9_stochFull(simple int periodK, simple int smoothK, simple int periodD) =>
    float k = ta.sma(ta.stoch(close, high, low, periodK), smoothK)
    float d = ta.sma(k, periodD)
    [k, d]

__tvTa9_stochRsi(
     simple int lengthRsi, simple int periodK, simple int smoothK, simple int periodD, series float source = close
 ) =>
    float rsi = ta.rsi(source, lengthRsi)
    float k   = ta.sma(ta.stoch(rsi, rsi, rsi, periodK), smoothK)
    float d   = ta.sma(k, periodD)
    [k, d]

__tvTa9_uoAverage(series float bp, series float trange, simple int length) =>
    float result = math.sum(bp, length) / math.sum(trange, length)

__tvTa9_uo(simple int fastLen, simple int midLen, simple int slowLen) =>
    float tMax   = math.max(high, close[1])
    float tMin   = math.min(low,  close[1])
    float tr     = tMax  - tMin
    float bp     = close - tMin
    float avg1   = __tvTa9_uoAverage(bp, tr, fastLen)
    float avg2   = __tvTa9_uoAverage(bp, tr, midLen)
    float avg3   = __tvTa9_uoAverage(bp, tr, slowLen)
    float result = 100 * (4 * avg1 + 2 * avg2 + avg3) / 7
""".trimIndent()

private val ta11 = """
__tvTa11_aroon(simple int length) =>
    float aroonDown = 100 * (ta.lowestbars(low,   length + 1) + length) / length
    float aroonUp   = 100 * (ta.highestbars(high, length + 1) + length) / length
    [aroonUp, aroonDown]

__tvTa11_chandelier(series int length, simple int atrLength, series float mult) =>
    float atr = ta.atr(atrLength) * mult
    [ta.highest(length) - atr, ta.lowest(length) + atr]

__tvTa11_ewma(series float source, series float alpha) =>
    if alpha < 0
        runtime.error("Invalid smoothing factor. The value must not be negative.")
    float result = na
    result := alpha * source + (1.0 - alpha) * nz(result[1], source)

__tvTa11_changePercent(series float newValue, series float oldValue) =>
    float result = 100 * (newValue - oldValue) / oldValue

__tvTa11_ema2(series float source, series float length) =>
    if length < 1
        runtime.error(str.format("Invalid length ({0}). The value must be greater than or equal to 1.", length))
    float alpha  = 2.0 / (math.max(1.0, length) + 1.0)
    float result = __tvTa11_ewma(source, alpha)

__tvTa11_er(series float source, series int length) =>
    float absChange  = math.abs(ta.change(source, length))
    float sumChanges = math.sum(math.abs(ta.change(source)), length)
    float result = sumChanges == 0.0 ? 0.0 : absChange / sumChanges

__tvTa11_kama(series float source, series int erLen, series float fastLen, series float slowLen) =>
    float alphaFast = 2.0 / (fastLen + 1.0)
    float alphaSlow = 2.0 / (slowLen + 1.0)
    float alpha     = math.pow(__tvTa11_er(source, erLen) * (alphaFast - alphaSlow) + alphaSlow, 2)
    float result    = __tvTa11_ewma(source, alpha)

__tvTa11_pmo(series float source, series float length1, series float length2, series float sigLen) =>
    float roc    = ta.roc(source, 1)
    float __tvTa11_pmo    = __tvTa11_ewma(10.0 * __tvTa11_ewma(roc, 2.0 / length1), 2.0 / length2)
    float signal = __tvTa11_ema2(__tvTa11_pmo, sigLen)
    [__tvTa11_pmo, signal]

__tvTa11_rms(series float source, series int length) =>
    float result = math.sqrt(math.sum(math.pow(source, 2), length) / length)

__tvTa11_specialK(series float source, series int sigLen1, series int sigLen2) =>
    float sk = (
                  ta.sma(ta.roc(source, 10), 10) + ta.sma(ta.roc(source,  40),  50) + ta.sma(ta.roc(source, 195), 130)
         + 2.0 * (ta.sma(ta.roc(source, 15), 10) + ta.sma(ta.roc(source,  65),  65) + ta.sma(ta.roc(source, 265), 130))
         + 3.0 * (ta.sma(ta.roc(source, 20), 10) + ta.sma(ta.roc(source,  75),  75) + ta.sma(ta.roc(source, 390), 130))
         + 4.0 * (ta.sma(ta.roc(source, 30), 15) + ta.sma(ta.roc(source, 100), 100) + ta.sma(ta.roc(source, 530), 195))
    )
    float signal = ta.sma(ta.sma(sk, sigLen1), sigLen2)
    [sk, signal]

__tvTa11_ulcerIndex(series float source, series int length) =>
    float highest  = ta.highest(source, length)
    float drawdown = __tvTa11_changePercent(source, highest)
    float result   = __tvTa11_rms(drawdown, length)
""".trimIndent()

private val technicalRating3 = """
__tvRating3_calcRatingMA(series float ma, series float src) =>
    float result = math.sign(src - ma)

__tvRating3_calcRating(src, series bool bullCond, series bool bearCond) =>
    int result = na(src) ? na : bullCond ? 1 : bearCond ? -1 : 0

__tvRating3_calcRatingAll() =>
    [con, base, lead1, lead2, _] = __tvTa9_ichimoku()
    [kStoch, dStoch]             = __tvTa9_stochFull(14, 3, 3)
    [kStochRsi, dStochRsi]       = __tvTa9_stochRsi(14, 14, 3, 3)
    [diP, diN, adx]              = ta.dmi(14, 14)
    [macd, signal, _]            = ta.macd(close, 12, 26, 9)
    float bullPower              = high - ta.ema(close, 13)
    float bearPower              = low  - ta.ema(close, 13)
    float rsi                    = ta.rsi(close, 14)
    float cci                    = ta.cci(close, 20)
    float mom                    = ta.mom(close, 10)
    float priceAvg               = ta.ema(close, 50)
    bool  downTrend              = close < priceAvg
    bool  upTrend                = close > priceAvg
    float uo                     = __tvTa9_uo(7, 14, 28)
    float wr                     = ta.wpr(14)
    float ao                     = __tvTa9_ao()
    var array<float> indRatings = array.new<float>()
    array.clear(indRatings)
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close ,  10), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close ,  20), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close ,  30), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close ,  50), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close , 100), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.sma(close , 200), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close ,  10), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close ,  20), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close ,  30), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close ,  50), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close , 100), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.ema(close , 200), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.hma(close ,   9), close))
    array.push(indRatings, __tvRating3_calcRatingMA(ta.vwma(close,  20), close))
    array.push(indRatings, __tvRating3_calcRating(lead2,
         lead1[26] > lead2[26] and base > lead1[26] and con > base and close > con,
         lead1[26] < lead2[26] and base < lead1[26] and con < base and close < con))
    float ratingMA = array.avg(indRatings)
    array.clear(indRatings)
    array.push(indRatings, __tvRating3_calcRating(rsi[1],
         rsi < 30 and rsi[1] < rsi,
         rsi > 70 and rsi[1] > rsi))
    array.push(indRatings, __tvRating3_calcRating(dStoch[1],
         kStoch < 20 and dStoch < 20 and kStoch > dStoch,
         kStoch > 80 and dStoch > 80 and kStoch < dStoch))
    array.push(indRatings, __tvRating3_calcRating(cci[1],
         cci < -100 and cci > cci[1],
         cci >  100 and cci < cci[1]))
    array.push(indRatings, __tvRating3_calcRating(adx,
         adx > 20 and adx > adx[1] and diP > diN,
         adx > 20 and adx > adx[1] and diP < diN))
    array.push(indRatings, __tvRating3_calcRating(ao[1],
         ta.crossover(ao, 0) or (ao > 0 and ao[1] > 0 and ao > ao[1] and ao[2] > ao[1]),
         ta.crossunder(ao,0) or (ao < 0 and ao[1] < 0 and ao < ao[1] and ao[2] < ao[1])))
    array.push(indRatings, __tvRating3_calcRating(mom[1], mom > mom[1], mom < mom[1]))
    array.push(indRatings, __tvRating3_calcRating(signal,
         macd > signal,
         macd < signal))
    array.push(indRatings, __tvRating3_calcRating(priceAvg,
         downTrend and kStochRsi < 20 and dStochRsi < 20 and kStochRsi > dStochRsi,
         upTrend   and kStochRsi > 80 and dStochRsi > 80 and kStochRsi < dStochRsi))
    array.push(indRatings, __tvRating3_calcRating(wr[1],
         wr < -80 and wr > wr[1],
         wr > -20 and wr < wr[1]))
    array.push(indRatings, __tvRating3_calcRating(priceAvg,
         upTrend   and bearPower < 0 and bearPower > bearPower[1],
         downTrend and bullPower > 0 and bullPower < bullPower[1]))
    array.push(indRatings, __tvRating3_calcRating(uo, uo > 70, uo < 30))
    float ratingOther = array.avg(indRatings)
    float total = nz(ratingMA, 0) + nz(ratingOther, 0)
    float ratingTotal = switch
        not na(ratingMA) and not na(ratingOther) => total / 2
        not na(ratingMA) or  not na(ratingOther) => total
        => na
    [ratingTotal, ratingOther, ratingMA]

__tvRating3_countRising(series float plot) =>
    float vPlot = math.abs(plot)
    var int result = 0
    result := switch
        vPlot == 0        => 0
        vPlot >= vPlot[1] => math.min(5, result + 1)
        vPlot <  vPlot[1] => math.max(1, result - 1)
    result

__tvRating3_ratingStatus(series float ratingValue, series float strongBound = 0.5, series float weakBound = 0.1) =>
    string result = switch
        na(ratingValue)            => "-"
        ratingValue < -strongBound => "Strong\nSell"
        ratingValue < -weakBound   => "Sell"
        ratingValue >  strongBound => "Strong\nBuy "
        ratingValue >  weakBound   => "Buy"
        =>                            "Neutral"
""".trimIndent()

private val zigZag7 = """
type __tvZigZag7_Settings
    float  devThreshold = 5.0
    int    depth = 10
    color  lineColor = #2962FF
    bool   extendLast = true
    bool   displayReversalPrice = true
    bool   displayCumulativeVolume = true
    bool   displayReversalPriceChange = true
    string differencePriceMode = "Absolute"
    bool   draw = true
    bool   allowZigZagOnOneBar = true


type __tvZigZag7_Pivot
    line        ln
    label       lb
    bool        isHigh
    float       vol
    chart.point start
    chart.point end


type __tvZigZag7_ZigZag
    __tvZigZag7_Settings     settings
    array<__tvZigZag7_Pivot> pivots
    float        sumVol = 0
    __tvZigZag7_Pivot        extend = na



__tvZigZag7_findPivotPoint(series float src, series int length, simple bool isHigh) =>
    float pivotPrice = nz(src[length])
    if length == 0
        chart.point.new(time, bar_index, pivotPrice)
    else if length * 2 <= bar_index
        bool isFound = true
        for i = 0 to length - 1
            if (isHigh and src[i] > pivotPrice) or (not isHigh and src[i] < pivotPrice)
                isFound := false
                break
        for i = length + 1 to 2 * length
            if (isHigh and src[i] >= pivotPrice) or (not isHigh and src[i] <= pivotPrice)
                isFound := false
                break
        if isFound
            chart.point.new(time[length], bar_index[length], pivotPrice)


__tvZigZag7_calcDev(series float basePrice, series float price) =>
    float result = 100 * (price - basePrice) / math.abs(basePrice)


__tvZigZag7_priceRotationDiff(series float start, series float end, __tvZigZag7_Settings settings) =>
    float  diff    = end - start
    string sign    = math.sign(diff) > 0 ? "+" : ""
    string diffStr = switch settings.differencePriceMode
        "Absolute" => str.tostring(diff, format.mintick)
        =>            str.tostring(diff * 100 / start, format.percent)
    string result  = str.format("({0}{1})", sign, diffStr)


__tvZigZag7_priceRotationAggregate(series float start, series float end, series float vol, __tvZigZag7_Settings settings) =>
    string str = ""
    if settings.displayReversalPrice
        str += str.tostring(end, format.mintick) + " "
    if settings.displayReversalPriceChange
        str += __tvZigZag7_priceRotationDiff(start, end, settings) + " "
    if settings.displayCumulativeVolume
        str += "\n" + str.tostring(vol, format.volume)
    str


__tvZigZag7_makePivotLabel(series bool isHigh, chart.point point, __tvZigZag7_Settings settings) =>
    if settings.displayReversalPrice or settings.displayReversalPriceChange or settings.displayCumulativeVolume
        [yloc, txtColor] = switch
            isHigh => [yloc.abovebar, color.green]
            =>        [yloc.belowbar, color.red]
        label.new(point, style = label.style_none, xloc = xloc.bar_time, yloc = yloc, textcolor = txtColor)


method updatePivot(__tvZigZag7_Pivot this, chart.point end, float vol, __tvZigZag7_Settings settings) =>
    this.end := end
    this.vol := vol
    if not na(this.lb)
        this.lb.set_point(this.end)
        this.lb.set_text(__tvZigZag7_priceRotationAggregate(this.start.price, this.end.price, this.vol, settings))
    this.ln.set_second_point(this.end)


__tvZigZag7_newPivot(
     series chart.point start, series chart.point end, series float vol, series bool isHigh, series __tvZigZag7_Settings settings
 ) =>
    __tvZigZag7_Pivot p = __tvZigZag7_Pivot.new(na, na, isHigh, vol, start, end)
    if settings.draw
        p.ln := line.new(start, end, xloc = xloc.bar_time, color = settings.lineColor, width = 2)
        p.lb := __tvZigZag7_makePivotLabel(isHigh, end, settings)
    p.updatePivot(end, vol, settings)
    p


method delete(series __tvZigZag7_Pivot this) =>
    if not na(this.ln)
        this.ln.delete()
    if not na(this.lb)
        this.lb.delete()


method isMorePrice(series __tvZigZag7_Pivot this, series chart.point point) =>
    int m = this.isHigh ? 1 : -1
    bool result = point.price * m > this.end.price * m


method lastPivot(series __tvZigZag7_ZigZag this) =>
    int numberOfPivots = this.pivots.size()
    __tvZigZag7_Pivot result = numberOfPivots > 0 ? this.pivots.get(numberOfPivots - 1) : na


method updateLastPivot(series __tvZigZag7_ZigZag this, series chart.point point) =>
    __tvZigZag7_Pivot lastPivot = this.lastPivot()
    if this.pivots.size() == 1
        lastPivot.start := point
        if this.settings.draw
            lastPivot.ln.set_first_point(point)
    lastPivot.updatePivot(point, lastPivot.vol + this.sumVol, this.settings)
    this.sumVol := 0


method newPivotFound(series __tvZigZag7_ZigZag this, series __tvZigZag7_Pivot new) =>
    this.pivots.push(new)
    this.sumVol := 0


method newPivotPointFound(series __tvZigZag7_ZigZag this, simple bool isHigh, series chart.point point) =>
    bool result = false
    __tvZigZag7_Pivot lastPivot = this.lastPivot()
    if not na(lastPivot)
        if lastPivot.isHigh == isHigh
            if lastPivot.isMorePrice(point)
                this.updateLastPivot(point)
                result := true
        else
            float dev = __tvZigZag7_calcDev(lastPivot.end.price, point.price)
            if (not lastPivot.isHigh and dev >= this.settings.devThreshold) or
                 (lastPivot.isHigh and dev <= -1 * this.settings.devThreshold)
                this.newPivotFound(__tvZigZag7_newPivot(lastPivot.end, point, this.sumVol, isHigh, this.settings))
                result := true
    else
        this.newPivotFound(__tvZigZag7_newPivot(point, point, this.sumVol, isHigh, this.settings))
        result := true
    result


method tryFindPivot(
     series __tvZigZag7_ZigZag this, series float src, simple bool isHigh, series int depth, series bool registerPivot = true
 ) =>
    chart.point point = __tvZigZag7_findPivotPoint(src, depth, isHigh)
    bool result = not na(point) and registerPivot ? this.newPivotPointFound(isHigh, point) : false


method update(series __tvZigZag7_ZigZag this) =>
    int depth = math.max(2, math.floor(this.settings.depth / 2))
    this.sumVol += nz(volume[depth])
    bool somethingChanged = this.tryFindPivot(high, true, depth)
    somethingChanged := this.tryFindPivot(
         low, false, depth, this.settings.allowZigZagOnOneBar or not somethingChanged
     ) or somethingChanged
    __tvZigZag7_Pivot lastPivot = this.lastPivot()
    float remVol = math.sum(volume, math.max(depth, 1))
    if this.settings.extendLast and barstate.islast and not na(lastPivot)
        bool isHigh = not lastPivot.isHigh
        float curSeries = isHigh ? high : low
        chart.point end = chart.point.new(time, bar_index, curSeries)
        if na(this.extend) or somethingChanged
            if not na(this.extend)
                this.extend.delete()
            this.extend := __tvZigZag7_newPivot(lastPivot.end, end, this.sumVol, isHigh, this.settings)
        this.extend.updatePivot(end, this.sumVol + remVol, this.settings)
    somethingChanged


__tvZigZag7_newInstance(series __tvZigZag7_Settings settings = na) =>
    __tvZigZag7_ZigZag result = __tvZigZag7_ZigZag.new(na(settings) ? __tvZigZag7_Settings.new() : settings, array.new<__tvZigZag7_Pivot>())
""".trimIndent()

private val zigZag9 = """
type __tvZigZag9_Settings
    float  devThreshold               = 5.0
    int    depth                      = 10
    color  lineColor                  = #2962FF
    bool   projectionPivots           = true
    bool   displayReversalPrice       = true
    bool   displayCumulativeVolume    = true
    bool   displayReversalPriceChange = true
    string differencePriceMode        = "Absolute"
    bool   draw                       = true
    bool   allowZigZagOnOneBar        = true


type __tvZigZag9_Pivot
    line        ln
    label       lb
    bool        isHigh
    float       vol
    chart.point start
    chart.point end


type __tvZigZag9_ZigZag
    __tvZigZag9_Settings     settings
    array<__tvZigZag9_Pivot> pivots
    float        sumVol     = 0
    __tvZigZag9_Pivot        projection = na


__tvZigZag9_findPivotPoint(series float source, series int depth, simple bool isHigh) =>
    float pivotPrice = nz(source[depth])
    if depth == 0
        chart.point.new(time, bar_index, pivotPrice)
    else if depth * 2 <= bar_index
        bool isFound = true
        for i = 0 to depth - 1
            if (isHigh and source[i] > pivotPrice) or (not isHigh and source[i] < pivotPrice)
                isFound := false
                break
        if isFound
            for i = depth + 1 to 2 * depth
                if (isHigh and source[i] >= pivotPrice) or (not isHigh and source[i] <= pivotPrice)
                    isFound := false
                    break
        if isFound
            chart.point.new(time[depth], bar_index[depth], pivotPrice)


__tvZigZag9_calcDev(series float start, series float end) =>
    float result = 100 * (end - start) / math.abs(start)


__tvZigZag9_priceRotationDiff(series float start, series float end, __tvZigZag9_Settings settings) =>
    float  diff    = end - start
    string sign    = math.sign(diff) > 0 ? "+" : ""
    string diffStr = switch settings.differencePriceMode
        "Absolute" => str.tostring(diff, format.mintick)
        =>            str.tostring(diff * 100 / start, format.percent)
    string result  = str.format("({0}{1})", sign, diffStr)


__tvZigZag9_priceRotationAggregate(series float start, series float end, series float vol, __tvZigZag9_Settings settings) =>
    string result = ""
    if settings.displayReversalPrice
        result += str.tostring(end, format.mintick) + " "
    if settings.displayReversalPriceChange
        result += __tvZigZag9_priceRotationDiff(start, end, settings) + " "
    if settings.displayCumulativeVolume
        result += "\n" + str.tostring(vol, format.volume)
    result


__tvZigZag9_makePivotLabel(series bool isHigh, chart.point point, __tvZigZag9_Settings settings) =>
    if settings.displayReversalPrice or settings.displayReversalPriceChange or settings.displayCumulativeVolume
        [yloc, txtColor] = switch
            isHigh => [yloc.abovebar, color.green]
            =>        [yloc.belowbar, color.red]
        label.new(point, style = label.style_none, xloc = xloc.bar_time, yloc = yloc, textcolor = txtColor)


method updatePivot(__tvZigZag9_Pivot this, chart.point end, series float vol, __tvZigZag9_Settings settings) =>
    this.end := end
    this.vol := vol
    if not na(this.lb)
        this.lb.set_point(this.end)
        this.lb.set_text(__tvZigZag9_priceRotationAggregate(this.start.price, this.end.price, this.vol, settings))
    this.ln.set_second_point(this.end)


__tvZigZag9_newPivot(
    chart.point start, chart.point end, series float vol, series bool isHigh, __tvZigZag9_Settings settings
) =>
    __tvZigZag9_Pivot p = __tvZigZag9_Pivot.new(na, na, isHigh, vol, start, end)
    if settings.draw
        p.ln := line.new(start, end, xloc = xloc.bar_time, color = settings.lineColor, width = 2)
        p.lb := __tvZigZag9_makePivotLabel(isHigh, end, settings)
    p.updatePivot(end, vol, settings)
    p


method delete(__tvZigZag9_Pivot this) =>
    if not na(this.ln)
        this.ln.delete()
    if not na(this.lb)
        this.lb.delete()


method isMorePrice(__tvZigZag9_Pivot this, chart.point point) =>
    int m = this.isHigh ? 1 : -1
    bool result = point.price * m > this.end.price * m


method lastPivot(__tvZigZag9_ZigZag this) =>
    __tvZigZag9_Pivot result = this.pivots.size() > 0 ? this.pivots.last() : na


method updateLastPivot(__tvZigZag9_ZigZag this, chart.point point) =>
    __tvZigZag9_Pivot lastPivot = this.lastPivot()
    if this.pivots.size() == 1
        lastPivot.start := point
        if this.settings.draw
            lastPivot.ln.set_first_point(point)
    lastPivot.updatePivot(point, lastPivot.vol + this.sumVol, this.settings)
    this.sumVol := 0


method newPivotFound(__tvZigZag9_ZigZag this, __tvZigZag9_Pivot new) =>
    this.pivots.push(new)
    this.sumVol := 0


method newPivotPointFound(__tvZigZag9_ZigZag this, simple bool isHigh, chart.point point) =>
    bool result = false
    __tvZigZag9_Pivot lastPivot = this.lastPivot()
    if not na(lastPivot)
        if lastPivot.isHigh == isHigh
            if lastPivot.isMorePrice(point)
                this.updateLastPivot(point)
                result := true
        else
            float dev = __tvZigZag9_calcDev(lastPivot.end.price, point.price)
            if not lastPivot.isHigh and dev >= this.settings.devThreshold or
                 lastPivot.isHigh and dev <= -1 * this.settings.devThreshold
                this.newPivotFound(__tvZigZag9_newPivot(lastPivot.end, point, this.sumVol, isHigh, this.settings))
                result := true
    else
        this.newPivotFound(__tvZigZag9_newPivot(point, point, this.sumVol, isHigh, this.settings))
        result := true
    result


method tryFindPivot(
    __tvZigZag9_ZigZag this, series float source, simple bool isHigh, series int depth, series bool registerPivot = true
) =>
    chart.point point = __tvZigZag9_findPivotPoint(source, depth, isHigh)
    bool result = not na(point) and registerPivot ? this.newPivotPointFound(isHigh, point) : false


method popLastPivot(__tvZigZag9_ZigZag this) =>
    if this.pivots.size() > 0
        __tvZigZag9_Pivot p = this.pivots.pop()
        p.delete()


__tvZigZag9_findProjectionPivot(
    series bool isHigh, series int depth, chart.point lastPivotEnd, series float devThreshold, array<float> prices,
    array<int> times
) =>
    chart.point result = na
    int n = prices.size()
    if n > 0
        array<float> slice = prices.slice(0, bar_index - lastPivotEnd.index)
        float extreme = isHigh ? slice.max() : slice.min()
        int ind = slice.indexof(extreme)
        int dir = isHigh ? 1 : -1
        float extremeDev = dir * __tvZigZag9_calcDev(lastPivotEnd.price, extreme)
        bool valid = ind + depth < n and extremeDev >= devThreshold
        if valid
            for i = 1 to depth
                int lIndex = ind + i
                float v = prices.get(lIndex)
                if (isHigh and v >= extreme) or (not isHigh and v <= extreme)
                    valid := false
                    break
        if valid
            result := chart.point.new(times.get(ind), bar_index - ind, extreme)
        // No weaker candidate can satisfy a threshold the extreme did not reach.
        else if na(extremeDev) or na(devThreshold) or extremeDev >= devThreshold
            for i = bar_index to lastPivotEnd.index + 1
                if i == ind
                    continue
                int pIndex = bar_index - i
                if pIndex < 0 or pIndex >= n or pIndex + depth >= n
                    continue
                float candidate = prices.get(pIndex)
                if dir * __tvZigZag9_calcDev(lastPivotEnd.price, candidate) < devThreshold
                    continue
                bool okRight = true
                if pIndex > 0
                    for j = 1 to math.min(depth, pIndex)
                        int rIndex = pIndex - j
                        float v = prices.get(rIndex)
                        if (isHigh and v > candidate) or (not isHigh and v < candidate)
                            okRight := false
                            break
                if not okRight
                    continue
                bool okLeft = true
                for j = 1 to depth
                    int lIndex = pIndex + j
                    float v = prices.get(lIndex)
                    if (isHigh and v >= candidate) or (not isHigh and v <= candidate)
                        okLeft := false
                        break
                if not okLeft
                    continue
                if na(result) or (isHigh and result.price < candidate) or (not isHigh and result.price > candidate)
                    result := chart.point.new(times.get(pIndex), i, candidate)
                    if candidate == extreme
                        break
    result


method updateProjectionPivot(__tvZigZag9_ZigZag this, chart.point projectionPoint, series bool isHigh, series float projVol) =>
    if this.settings.projectionPivots
        __tvZigZag9_Pivot last = this.lastPivot()
        this.projection := __tvZigZag9_newPivot(last.end, projectionPoint, projVol, isHigh, this.settings)
        this.projection.ln.set_style(line.style_dashed)
        this.pivots.push(this.projection)


method update(__tvZigZag9_ZigZag this) =>
    var array<float> highs = array.new<float>(), highs.unshift(high)
    var array<float> lows  = array.new<float>(), lows.unshift(low)
    var array<int>   times = array.new<int>(),   times.unshift(time)
    var array<float> cVols = array.new<float>(), cVols.unshift(ta.cum(volume))
    var int maxSize = 0
    int depth = math.max(2, math.floor(this.settings.depth / 2))
    if not na(this.projection)
        this.popLastPivot()
        this.projection := na
    this.sumVol += nz(volume[depth])
    int size = this.pivots.size()
    maxSize := math.max(maxSize, size)
    bool newHigh = this.tryFindPivot(high, true, depth)
    bool newLow  = this.tryFindPivot(low, false, depth, this.settings.allowZigZagOnOneBar or not newHigh)
    bool invalidated = false
    float threshold = this.settings.devThreshold
    var __tvZigZag9_Pivot removed = na
    var chart.point prevProjection = na
    if this.settings.projectionPivots and barstate.islast
        if not (newHigh or newLow)
            __tvZigZag9_Pivot last = this.lastPivot()
            if not na(last) and na(prevProjection)
                float extreme = switch
                    last.isHigh => barstate.ishistory[1] ? highs.slice(0, bar_index - last.end.index).max() : high
                    => barstate.ishistory[1] ? lows.slice(0, bar_index - last.end.index).min() : low
                if size == maxSize and last.isMorePrice(chart.point.now(extreme))
                    this.sumVol += last.vol
                    removed := last
                    this.popLastPivot()
                    invalidated := true
                    last := this.lastPivot()
            if not na(last)
                bool nextIsHigh = not last.isHigh
                chart.point projectionPoint = __tvZigZag9_findProjectionPivot(
                    nextIsHigh, depth, last.end, threshold, nextIsHigh ? highs : lows, times
                )
                if not na(projectionPoint)
                    int startOff  = bar_index - last.end.index
                    int endOff    = bar_index - projectionPoint.index
                    float projVol = cVols.get(endOff) - cVols.get(startOff)
                    this.updateProjectionPivot(projectionPoint, nextIsHigh, projVol)
                if not na(removed)
                    bool checkHigh = not removed.isHigh
                    chart.point revProjection = __tvZigZag9_findProjectionPivot(
                        checkHigh, depth, removed.end, threshold, checkHigh ? highs : lows, times
                    )
                    if not na(revProjection) and not na(projectionPoint) and projectionPoint.index < revProjection.index
                        revProjection := na
                    if not na(revProjection)
                        if not na(this.projection)
                            this.popLastPivot()
                            this.projection := na
                        __tvZigZag9_Pivot rev = __tvZigZag9_newPivot(removed.start, removed.end, removed.vol, removed.isHigh, this.settings)
                        this.sumVol -= rev.vol
                        switch
                            rev.isHigh => newHigh := true
                            => newLow := true
                        this.pivots.push(rev)
                        removed := na
                        int startOff  = bar_index - rev.end.index
                        int endOff    = bar_index - revProjection.index
                        float projVol = cVols.get(endOff) - cVols.get(startOff)
                        this.updateProjectionPivot(revProjection, checkHigh, projVol)
                prevProjection := projectionPoint
        else
            prevProjection := na
            removed := na
    bool result = invalidated or newHigh or newLow


__tvZigZag9_newInstance(__tvZigZag9_Settings settings = na) =>
    __tvZigZag9_ZigZag result = __tvZigZag9_ZigZag.new(na(settings) ? __tvZigZag9_Settings.new() : settings, array.new<__tvZigZag9_Pivot>())
""".trimIndent()

internal val pineBundledLibraries = mapOf(
    "TradingView/RelativeValue/2" to PineBundledLibrary(relativeValue2, mapOf(
        "calcCumulativeSeries" to "__tvRelative2_calcCumulativeSeries", "averageAtTime" to "__tvRelative2_averageAtTime",
    )),
    "TradingView/ta/7" to PineBundledLibrary(ta7, mapOf("relativeVolume" to "__tvTa7_relativeVolume"),
        dependencies = listOf("TradingView/RelativeValue/2")),
    "TradingView/ta/8" to PineBundledLibrary(ta8, mapOf("requestUpAndDownVolume" to "__tvTa8_requestUpAndDownVolume")),
    "TradingView/ta/9" to PineBundledLibrary(ta9, mapOf(
        "ao" to "__tvTa9_ao", "ichimoku" to "__tvTa9_ichimoku", "stochFull" to "__tvTa9_stochFull",
        "stochRsi" to "__tvTa9_stochRsi", "uo" to "__tvTa9_uo",
    )),
    "TradingView/ta/11" to PineBundledLibrary(ta11, mapOf(
        "aroon" to "__tvTa11_aroon", "chandelier" to "__tvTa11_chandelier",
        "changePercent" to "__tvTa11_changePercent", "ema2" to "__tvTa11_ema2", "er" to "__tvTa11_er", "rms" to "__tvTa11_rms",
        "kama" to "__tvTa11_kama", "pmo" to "__tvTa11_pmo", "specialK" to "__tvTa11_specialK", "ulcerIndex" to "__tvTa11_ulcerIndex",
    )),
    "TradingView/TechnicalRating/3" to PineBundledLibrary(technicalRating3, mapOf(
        "calcRatingAll" to "__tvRating3_calcRatingAll", "countRising" to "__tvRating3_countRising", "ratingStatus" to "__tvRating3_ratingStatus",
    ), dependencies = listOf("TradingView/ta/9"), additionalTaSites = 32),
    "TradingView/ZigZag/7" to PineBundledLibrary(zigZag7, mapOf(
        "Settings" to "__tvZigZag7_Settings", "Pivot" to "__tvZigZag7_Pivot", "ZigZag" to "__tvZigZag7_ZigZag",
        "newInstance" to "__tvZigZag7_newInstance",
    )),
    "TradingView/ZigZag/9" to PineBundledLibrary(zigZag9, mapOf(
        "Settings" to "__tvZigZag9_Settings", "Pivot" to "__tvZigZag9_Pivot", "ZigZag" to "__tvZigZag9_ZigZag",
        "newInstance" to "__tvZigZag9_newInstance",
    )),
)
