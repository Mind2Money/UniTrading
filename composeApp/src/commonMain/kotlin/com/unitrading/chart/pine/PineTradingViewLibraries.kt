// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
// If a copy of the MPL was not distributed with this file, you can obtain one at https://mozilla.org/MPL/2.0/.
// This file contains adapted portions of TradingView Pine Script libraries.
// © TradingView
// Sources: https://www.tradingview.com/script/BICzyhq0-ta/ (versions 7, 8, 9, 11)
//          https://www.tradingview.com/script/cZnSLls2-RelativeValue/ (version 2)
//          https://www.tradingview.com/script/jDWyb5PG-TechnicalRating/ (version 3)
//          https://www.tradingview.com/script/bzIRuGXC-ZigZag/ (versions 7 and 9)
// Only the APIs needed by the bundled indicators and their dependencies are included.
// These Pine source excerpts are compiled by the same loader as local libraries.

package com.unitrading.chart.pine

private val relativeValue2 = """
//@version=6
library("RelativeValue")

type collectedData
    array<float> data
    array<int>   times
    int          startTime

method maintainArray(array<collectedData> id, simple int maxSize, series collectedData value) =>
    id.push(value)
    if id.size() > maxSize
        id.shift()

method calcAverageByTime(array<collectedData> id, series int timeOffset) =>
    float sum = 0.0
    for eachItem in id
        int   startTime = eachItem.startTime
        int   index     = eachItem.times.binary_search_leftmost(startTime + timeOffset)
        float adjData   = eachItem.data.size() - 1 >= index ? eachItem.data.get(index) : eachItem.data.last()
        sum += adjData
    float result = sum / id.size()

export calcCumulativeSeries(series float source, series bool anchor, simple bool adjustRealtime = false) =>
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

export averageAtTime(
     series float source, simple int length, simple string timeframe, simple bool isCumulative = true
 ) =>
    var array<collectedData> historicalData = array.new<collectedData>()
    var collectedData newData = collectedData.new(array.new<float>(), array.new<int>(), time(timeframe))
    bool anchor = timeframe.change(timeframe)
    float src = isCumulative ? calcCumulativeSeries(source, anchor) : source
    if anchor and newData.data.size() > 0
        historicalData.maintainArray(length, newData)
        newData := collectedData.new(array.new<float>(), array.new<int>(), time(timeframe))
    newData.times.push(time)
    newData.data.push(src)
    float result = historicalData.calcAverageByTime(time - newData.startTime)
""".trimIndent()

private val ta7 = """
//@version=6
library("ta")
import TradingView/RelativeValue/2 as rv

export relativeVolume(
     simple int  length,              simple string anchorTimeframe = "D",
     simple bool isCumulative = true, simple bool   adjustRealtime  = true
 ) =>
    bool  anchor   = timeframe.change(anchorTimeframe)
    float currVol  = isCumulative ? rv.calcCumulativeSeries(volume, anchor, adjustRealtime) : volume
    float pastVol  = rv.averageAtTime(volume, length, anchorTimeframe, isCumulative)
    float volRatio = currVol / pastVol
    [currVol, pastVol, volRatio]
""".trimIndent()

private val ta8 = """
//@version=6
library("ta")

upAndDownVolumeCalc() =>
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

export requestUpAndDownVolume(string lowerTimeframe) =>
    [posVolArray, negVolArray, _] = request.security_lower_tf(syminfo.tickerid, lowerTimeframe, upAndDownVolumeCalc())
    float posVol = posVolArray.sum()
    float negVol = negVolArray.sum()
    [posVol, negVol, posVol + negVol]
""".trimIndent()

private val ta9 = """
//@version=6
library("ta")

export ao(series float source = hl2, simple int shortLength = 5, simple int longLength = 34) =>
    float result = ta.sma(source, shortLength) - ta.sma(source, longLength)

midpoint(series int length) =>
    float result = math.avg(ta.highest(length), ta.lowest(length))

export ichimoku(series int conLength = 9, series int baseLength = 26, series int senkouLength = 52) =>
    float tenkan      = midpoint(conLength)
    float kijun       = midpoint(baseLength)
    float senkouSpan1 = math.avg(tenkan, kijun)
    float senkouSpan2 = midpoint(senkouLength)
    float chikou      = close
    [tenkan, kijun, senkouSpan1, senkouSpan2, chikou]

export stochFull(simple int periodK, simple int smoothK, simple int periodD) =>
    float k = ta.sma(ta.stoch(close, high, low, periodK), smoothK)
    float d = ta.sma(k, periodD)
    [k, d]

export stochRsi(
     simple int lengthRsi, simple int periodK, simple int smoothK, simple int periodD, series float source = close
 ) =>
    float rsi = ta.rsi(source, lengthRsi)
    float k   = ta.sma(ta.stoch(rsi, rsi, rsi, periodK), smoothK)
    float d   = ta.sma(k, periodD)
    [k, d]

uoAverage(series float bp, series float trange, simple int length) =>
    float result = math.sum(bp, length) / math.sum(trange, length)

export uo(simple int fastLen, simple int midLen, simple int slowLen) =>
    float tMax   = math.max(high, close[1])
    float tMin   = math.min(low,  close[1])
    float tr     = tMax  - tMin
    float bp     = close - tMin
    float avg1   = uoAverage(bp, tr, fastLen)
    float avg2   = uoAverage(bp, tr, midLen)
    float avg3   = uoAverage(bp, tr, slowLen)
    float result = 100 * (4 * avg1 + 2 * avg2 + avg3) / 7
""".trimIndent()

private val ta11 = """
//@version=6
library("ta")

export aroon(simple int length) =>
    float aroonDown = 100 * (ta.lowestbars(low,   length + 1) + length) / length
    float aroonUp   = 100 * (ta.highestbars(high, length + 1) + length) / length
    [aroonUp, aroonDown]

export chandelier(series int length, simple int atrLength, series float mult) =>
    float atr = ta.atr(atrLength) * mult
    [ta.highest(length) - atr, ta.lowest(length) + atr]

ewma(series float source, series float alpha) =>
    if alpha < 0
        runtime.error("Invalid smoothing factor. The value must not be negative.")
    float result = na
    result := alpha * source + (1.0 - alpha) * nz(result[1], source)

export changePercent(series float newValue, series float oldValue) =>
    float result = 100 * (newValue - oldValue) / oldValue

export ema2(series float source, series float length) =>
    if length < 1
        runtime.error(str.format("Invalid length ({0}). The value must be greater than or equal to 1.", length))
    float alpha  = 2.0 / (math.max(1.0, length) + 1.0)
    float result = ewma(source, alpha)

export er(series float source, series int length) =>
    float absChange  = math.abs(ta.change(source, length))
    float sumChanges = math.sum(math.abs(ta.change(source)), length)
    float result = sumChanges == 0.0 ? 0.0 : absChange / sumChanges

export kama(series float source, series int erLen, series float fastLen, series float slowLen) =>
    float alphaFast = 2.0 / (fastLen + 1.0)
    float alphaSlow = 2.0 / (slowLen + 1.0)
    float alpha     = math.pow(er(source, erLen) * (alphaFast - alphaSlow) + alphaSlow, 2)
    float result    = ewma(source, alpha)

export pmo(series float source, series float length1, series float length2, series float sigLen) =>
    float roc    = ta.roc(source, 1)
    float pmo    = ewma(10.0 * ewma(roc, 2.0 / length1), 2.0 / length2)
    float signal = ema2(pmo, sigLen)
    [pmo, signal]

export rms(series float source, series int length) =>
    float result = math.sqrt(math.sum(math.pow(source, 2), length) / length)

export specialK(series float source, series int sigLen1, series int sigLen2) =>
    float sk = (
                  ta.sma(ta.roc(source, 10), 10) + ta.sma(ta.roc(source,  40),  50) + ta.sma(ta.roc(source, 195), 130)
         + 2.0 * (ta.sma(ta.roc(source, 15), 10) + ta.sma(ta.roc(source,  65),  65) + ta.sma(ta.roc(source, 265), 130))
         + 3.0 * (ta.sma(ta.roc(source, 20), 10) + ta.sma(ta.roc(source,  75),  75) + ta.sma(ta.roc(source, 390), 130))
         + 4.0 * (ta.sma(ta.roc(source, 30), 15) + ta.sma(ta.roc(source, 100), 100) + ta.sma(ta.roc(source, 530), 195))
    )
    float signal = ta.sma(ta.sma(sk, sigLen1), sigLen2)
    [sk, signal]

export ulcerIndex(series float source, series int length) =>
    float highest  = ta.highest(source, length)
    float drawdown = changePercent(source, highest)
    float result   = rms(drawdown, length)
""".trimIndent()

private val technicalRating3 = """
//@version=6
library("TechnicalRating")
import TradingView/ta/9 as tvTa

calcRatingMA(series float ma, series float src) =>
    float result = math.sign(src - ma)

calcRating(src, series bool bullCond, series bool bearCond) =>
    int result = na(src) ? na : bullCond ? 1 : bearCond ? -1 : 0

export calcRatingAll() =>
    [con, base, lead1, lead2, _] = tvTa.ichimoku()
    [kStoch, dStoch]             = tvTa.stochFull(14, 3, 3)
    [kStochRsi, dStochRsi]       = tvTa.stochRsi(14, 14, 3, 3)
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
    float uo                     = tvTa.uo(7, 14, 28)
    float wr                     = ta.wpr(14)
    float ao                     = tvTa.ao()
    var array<float> indRatings = array.new<float>()
    array.clear(indRatings)
    array.push(indRatings, calcRatingMA(ta.sma(close ,  10), close))
    array.push(indRatings, calcRatingMA(ta.sma(close ,  20), close))
    array.push(indRatings, calcRatingMA(ta.sma(close ,  30), close))
    array.push(indRatings, calcRatingMA(ta.sma(close ,  50), close))
    array.push(indRatings, calcRatingMA(ta.sma(close , 100), close))
    array.push(indRatings, calcRatingMA(ta.sma(close , 200), close))
    array.push(indRatings, calcRatingMA(ta.ema(close ,  10), close))
    array.push(indRatings, calcRatingMA(ta.ema(close ,  20), close))
    array.push(indRatings, calcRatingMA(ta.ema(close ,  30), close))
    array.push(indRatings, calcRatingMA(ta.ema(close ,  50), close))
    array.push(indRatings, calcRatingMA(ta.ema(close , 100), close))
    array.push(indRatings, calcRatingMA(ta.ema(close , 200), close))
    array.push(indRatings, calcRatingMA(ta.hma(close ,   9), close))
    array.push(indRatings, calcRatingMA(ta.vwma(close,  20), close))
    array.push(indRatings, calcRating(lead2,
         lead1[26] > lead2[26] and base > lead1[26] and con > base and close > con,
         lead1[26] < lead2[26] and base < lead1[26] and con < base and close < con))
    float ratingMA = array.avg(indRatings)
    array.clear(indRatings)
    array.push(indRatings, calcRating(rsi[1],
         rsi < 30 and rsi[1] < rsi,
         rsi > 70 and rsi[1] > rsi))
    array.push(indRatings, calcRating(dStoch[1],
         kStoch < 20 and dStoch < 20 and kStoch > dStoch,
         kStoch > 80 and dStoch > 80 and kStoch < dStoch))
    array.push(indRatings, calcRating(cci[1],
         cci < -100 and cci > cci[1],
         cci >  100 and cci < cci[1]))
    array.push(indRatings, calcRating(adx,
         adx > 20 and adx > adx[1] and diP > diN,
         adx > 20 and adx > adx[1] and diP < diN))
    array.push(indRatings, calcRating(ao[1],
         ta.crossover(ao, 0) or (ao > 0 and ao[1] > 0 and ao > ao[1] and ao[2] > ao[1]),
         ta.crossunder(ao,0) or (ao < 0 and ao[1] < 0 and ao < ao[1] and ao[2] < ao[1])))
    array.push(indRatings, calcRating(mom[1], mom > mom[1], mom < mom[1]))
    array.push(indRatings, calcRating(signal,
         macd > signal,
         macd < signal))
    array.push(indRatings, calcRating(priceAvg,
         downTrend and kStochRsi < 20 and dStochRsi < 20 and kStochRsi > dStochRsi,
         upTrend   and kStochRsi > 80 and dStochRsi > 80 and kStochRsi < dStochRsi))
    array.push(indRatings, calcRating(wr[1],
         wr < -80 and wr > wr[1],
         wr > -20 and wr < wr[1]))
    array.push(indRatings, calcRating(priceAvg,
         upTrend   and bearPower < 0 and bearPower > bearPower[1],
         downTrend and bullPower > 0 and bullPower < bullPower[1]))
    array.push(indRatings, calcRating(uo, uo > 70, uo < 30))
    float ratingOther = array.avg(indRatings)
    float total = nz(ratingMA, 0) + nz(ratingOther, 0)
    float ratingTotal = switch
        not na(ratingMA) and not na(ratingOther) => total / 2
        not na(ratingMA) or  not na(ratingOther) => total
        => na
    [ratingTotal, ratingOther, ratingMA]

export countRising(series float plot) =>
    float vPlot = math.abs(plot)
    var int result = 0
    result := switch
        vPlot == 0        => 0
        vPlot >= vPlot[1] => math.min(5, result + 1)
        vPlot <  vPlot[1] => math.max(1, result - 1)
    result

export ratingStatus(series float ratingValue, series float strongBound = 0.5, series float weakBound = 0.1) =>
    string result = switch
        na(ratingValue)            => "-"
        ratingValue < -strongBound => "Strong\nSell"
        ratingValue < -weakBound   => "Sell"
        ratingValue >  strongBound => "Strong\nBuy "
        ratingValue >  weakBound   => "Buy"
        =>                            "Neutral"
""".trimIndent()

private val zigZag7 = """
//@version=6
library("ZigZag", overlay = true)

export type Settings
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


export type Pivot
    line        ln
    label       lb
    bool        isHigh
    float       vol
    chart.point start
    chart.point end


export type ZigZag
    Settings     settings
    array<Pivot> pivots
    float        sumVol = 0
    Pivot        extend = na



findPivotPoint(series float src, series int length, simple bool isHigh) =>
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


calcDev(series float basePrice, series float price) =>
    float result = 100 * (price - basePrice) / math.abs(basePrice)


priceRotationDiff(series float start, series float end, Settings settings) =>
    float  diff    = end - start
    string sign    = math.sign(diff) > 0 ? "+" : ""
    string diffStr = switch settings.differencePriceMode
        "Absolute" => str.tostring(diff, format.mintick)
        =>            str.tostring(diff * 100 / start, format.percent)
    string result  = str.format("({0}{1})", sign, diffStr)


priceRotationAggregate(series float start, series float end, series float vol, Settings settings) =>
    string str = ""
    if settings.displayReversalPrice
        str += str.tostring(end, format.mintick) + " "
    if settings.displayReversalPriceChange
        str += priceRotationDiff(start, end, settings) + " "
    if settings.displayCumulativeVolume
        str += "\n" + str.tostring(vol, format.volume)
    str


makePivotLabel(series bool isHigh, chart.point point, Settings settings) =>
    if settings.displayReversalPrice or settings.displayReversalPriceChange or settings.displayCumulativeVolume
        [yloc, txtColor] = switch
            isHigh => [yloc.abovebar, color.green]
            =>        [yloc.belowbar, color.red]
        label.new(point, style = label.style_none, xloc = xloc.bar_time, yloc = yloc, textcolor = txtColor)


method updatePivot(Pivot this, chart.point end, float vol, Settings settings) =>
    this.end := end
    this.vol := vol
    if not na(this.lb)
        this.lb.set_point(this.end)
        this.lb.set_text(priceRotationAggregate(this.start.price, this.end.price, this.vol, settings))
    this.ln.set_second_point(this.end)


newPivot(
     series chart.point start, series chart.point end, series float vol, series bool isHigh, series Settings settings
 ) =>
    Pivot p = Pivot.new(na, na, isHigh, vol, start, end)
    if settings.draw
        p.ln := line.new(start, end, xloc = xloc.bar_time, color = settings.lineColor, width = 2)
        p.lb := makePivotLabel(isHigh, end, settings)
    p.updatePivot(end, vol, settings)
    p


method delete(series Pivot this) =>
    if not na(this.ln)
        this.ln.delete()
    if not na(this.lb)
        this.lb.delete()


method isMorePrice(series Pivot this, series chart.point point) =>
    int m = this.isHigh ? 1 : -1
    bool result = point.price * m > this.end.price * m


export method lastPivot(series ZigZag this) =>
    int numberOfPivots = this.pivots.size()
    Pivot result = numberOfPivots > 0 ? this.pivots.get(numberOfPivots - 1) : na


method updateLastPivot(series ZigZag this, series chart.point point) =>
    Pivot lastPivot = this.lastPivot()
    if this.pivots.size() == 1
        lastPivot.start := point
        if this.settings.draw
            lastPivot.ln.set_first_point(point)
    lastPivot.updatePivot(point, lastPivot.vol + this.sumVol, this.settings)
    this.sumVol := 0


method newPivotFound(series ZigZag this, series Pivot new) =>
    this.pivots.push(new)
    this.sumVol := 0


method newPivotPointFound(series ZigZag this, simple bool isHigh, series chart.point point) =>
    bool result = false
    Pivot lastPivot = this.lastPivot()
    if not na(lastPivot)
        if lastPivot.isHigh == isHigh
            if lastPivot.isMorePrice(point)
                this.updateLastPivot(point)
                result := true
        else
            float dev = calcDev(lastPivot.end.price, point.price)
            if (not lastPivot.isHigh and dev >= this.settings.devThreshold) or
                 (lastPivot.isHigh and dev <= -1 * this.settings.devThreshold)
                this.newPivotFound(newPivot(lastPivot.end, point, this.sumVol, isHigh, this.settings))
                result := true
    else
        this.newPivotFound(newPivot(point, point, this.sumVol, isHigh, this.settings))
        result := true
    result


method tryFindPivot(
     series ZigZag this, series float src, simple bool isHigh, series int depth, series bool registerPivot = true
 ) =>
    chart.point point = findPivotPoint(src, depth, isHigh)
    bool result = not na(point) and registerPivot ? this.newPivotPointFound(isHigh, point) : false


export method update(series ZigZag this) =>
    int depth = math.max(2, math.floor(this.settings.depth / 2))
    this.sumVol += nz(volume[depth])
    bool somethingChanged = this.tryFindPivot(high, true, depth)
    somethingChanged := this.tryFindPivot(
         low, false, depth, this.settings.allowZigZagOnOneBar or not somethingChanged
     ) or somethingChanged
    Pivot lastPivot = this.lastPivot()
    float remVol = math.sum(volume, math.max(depth, 1))
    if this.settings.extendLast and barstate.islast and not na(lastPivot)
        bool isHigh = not lastPivot.isHigh
        float curSeries = isHigh ? high : low
        chart.point end = chart.point.new(time, bar_index, curSeries)
        if na(this.extend) or somethingChanged
            if not na(this.extend)
                this.extend.delete()
            this.extend := newPivot(lastPivot.end, end, this.sumVol, isHigh, this.settings)
        this.extend.updatePivot(end, this.sumVol + remVol, this.settings)
    somethingChanged


export newInstance(series Settings settings = na) =>
    ZigZag result = ZigZag.new(na(settings) ? Settings.new() : settings, array.new<Pivot>())
""".trimIndent()

private val zigZag9 = """
//@version=6
library("ZigZag", overlay = true)

export type Settings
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


export type Pivot
    line        ln
    label       lb
    bool        isHigh
    float       vol
    chart.point start
    chart.point end


export type ZigZag
    Settings     settings
    array<Pivot> pivots
    float        sumVol     = 0
    Pivot        projection = na


findPivotPoint(series float source, series int depth, simple bool isHigh) =>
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


calcDev(series float start, series float end) =>
    float result = 100 * (end - start) / math.abs(start)


priceRotationDiff(series float start, series float end, Settings settings) =>
    float  diff    = end - start
    string sign    = math.sign(diff) > 0 ? "+" : ""
    string diffStr = switch settings.differencePriceMode
        "Absolute" => str.tostring(diff, format.mintick)
        =>            str.tostring(diff * 100 / start, format.percent)
    string result  = str.format("({0}{1})", sign, diffStr)


priceRotationAggregate(series float start, series float end, series float vol, Settings settings) =>
    string result = ""
    if settings.displayReversalPrice
        result += str.tostring(end, format.mintick) + " "
    if settings.displayReversalPriceChange
        result += priceRotationDiff(start, end, settings) + " "
    if settings.displayCumulativeVolume
        result += "\n" + str.tostring(vol, format.volume)
    result


makePivotLabel(series bool isHigh, chart.point point, Settings settings) =>
    if settings.displayReversalPrice or settings.displayReversalPriceChange or settings.displayCumulativeVolume
        [yloc, txtColor] = switch
            isHigh => [yloc.abovebar, color.green]
            =>        [yloc.belowbar, color.red]
        label.new(point, style = label.style_none, xloc = xloc.bar_time, yloc = yloc, textcolor = txtColor)


method updatePivot(Pivot this, chart.point end, series float vol, Settings settings) =>
    this.end := end
    this.vol := vol
    if not na(this.lb)
        this.lb.set_point(this.end)
        this.lb.set_text(priceRotationAggregate(this.start.price, this.end.price, this.vol, settings))
    this.ln.set_second_point(this.end)


newPivot(
    chart.point start, chart.point end, series float vol, series bool isHigh, Settings settings
) =>
    Pivot p = Pivot.new(na, na, isHigh, vol, start, end)
    if settings.draw
        p.ln := line.new(start, end, xloc = xloc.bar_time, color = settings.lineColor, width = 2)
        p.lb := makePivotLabel(isHigh, end, settings)
    p.updatePivot(end, vol, settings)
    p


method delete(Pivot this) =>
    if not na(this.ln)
        this.ln.delete()
    if not na(this.lb)
        this.lb.delete()


method isMorePrice(Pivot this, chart.point point) =>
    int m = this.isHigh ? 1 : -1
    bool result = point.price * m > this.end.price * m


export method lastPivot(ZigZag this) =>
    Pivot result = this.pivots.size() > 0 ? this.pivots.last() : na


method updateLastPivot(ZigZag this, chart.point point) =>
    Pivot lastPivot = this.lastPivot()
    if this.pivots.size() == 1
        lastPivot.start := point
        if this.settings.draw
            lastPivot.ln.set_first_point(point)
    lastPivot.updatePivot(point, lastPivot.vol + this.sumVol, this.settings)
    this.sumVol := 0


method newPivotFound(ZigZag this, Pivot new) =>
    this.pivots.push(new)
    this.sumVol := 0


method newPivotPointFound(ZigZag this, simple bool isHigh, chart.point point) =>
    bool result = false
    Pivot lastPivot = this.lastPivot()
    if not na(lastPivot)
        if lastPivot.isHigh == isHigh
            if lastPivot.isMorePrice(point)
                this.updateLastPivot(point)
                result := true
        else
            float dev = calcDev(lastPivot.end.price, point.price)
            if not lastPivot.isHigh and dev >= this.settings.devThreshold or
                 lastPivot.isHigh and dev <= -1 * this.settings.devThreshold
                this.newPivotFound(newPivot(lastPivot.end, point, this.sumVol, isHigh, this.settings))
                result := true
    else
        this.newPivotFound(newPivot(point, point, this.sumVol, isHigh, this.settings))
        result := true
    result


method tryFindPivot(
    ZigZag this, series float source, simple bool isHigh, series int depth, series bool registerPivot = true
) =>
    chart.point point = findPivotPoint(source, depth, isHigh)
    bool result = not na(point) and registerPivot ? this.newPivotPointFound(isHigh, point) : false


method popLastPivot(ZigZag this) =>
    if this.pivots.size() > 0
        Pivot p = this.pivots.pop()
        p.delete()


findProjectionPivot(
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
        float extremeDev = dir * calcDev(lastPivotEnd.price, extreme)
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
                if dir * calcDev(lastPivotEnd.price, candidate) < devThreshold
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


method updateProjectionPivot(ZigZag this, chart.point projectionPoint, series bool isHigh, series float projVol) =>
    if this.settings.projectionPivots
        Pivot last = this.lastPivot()
        this.projection := newPivot(last.end, projectionPoint, projVol, isHigh, this.settings)
        this.projection.ln.set_style(line.style_dashed)
        this.pivots.push(this.projection)


export method update(ZigZag this) =>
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
    var Pivot removed = na
    var chart.point prevProjection = na
    if this.settings.projectionPivots and barstate.islast
        if not (newHigh or newLow)
            Pivot last = this.lastPivot()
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
                chart.point projectionPoint = findProjectionPivot(
                    nextIsHigh, depth, last.end, threshold, nextIsHigh ? highs : lows, times
                )
                if not na(projectionPoint)
                    int startOff  = bar_index - last.end.index
                    int endOff    = bar_index - projectionPoint.index
                    float projVol = cVols.get(endOff) - cVols.get(startOff)
                    this.updateProjectionPivot(projectionPoint, nextIsHigh, projVol)
                if not na(removed)
                    bool checkHigh = not removed.isHigh
                    chart.point revProjection = findProjectionPivot(
                        checkHigh, depth, removed.end, threshold, checkHigh ? highs : lows, times
                    )
                    if not na(revProjection) and not na(projectionPoint) and projectionPoint.index < revProjection.index
                        revProjection := na
                    if not na(revProjection)
                        if not na(this.projection)
                            this.popLastPivot()
                            this.projection := na
                        Pivot rev = newPivot(removed.start, removed.end, removed.vol, removed.isHigh, this.settings)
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


export newInstance(Settings settings = na) =>
    ZigZag result = ZigZag.new(na(settings) ? Settings.new() : settings, array.new<Pivot>())
""".trimIndent()

internal val pineBundledLibraries = mapOf(
    "TradingView/RelativeValue/2" to relativeValue2,
    "TradingView/ta/7" to ta7,
    "TradingView/ta/8" to ta8,
    "TradingView/ta/9" to ta9,
    "TradingView/ta/11" to ta11,
    "TradingView/TechnicalRating/3" to technicalRating3,
    "TradingView/ZigZag/7" to zigZag7,
    "TradingView/ZigZag/9" to zigZag9,
)
