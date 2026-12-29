package com.unitrading.chart.pine

// Independently implemented Pine v6 compatibility subsets. The versioned keys below describe
// the import API, not the Pine compiler version. Keep the public argument names for named calls.

// https://www.tradingview.com/script/cZnSLls2-RelativeValue/
private val relativeValue = """
//@version=6
library("RelativeValue")

type Period
    int origin
    array<int> offsets
    array<float> samples

export calcCumulativeSeries(series float source, series bool anchor, simple bool adjustRealtime = false) =>
    var float total = 0.0
    var int start = time
    if anchor
        start := time
        total := 0.0
    total += source
    int elapsed = math.min(time_close, timenow) - start
    bool project = adjustRealtime and not barstate.isconfirmed and elapsed > 0
    project ? total * (time_close - start) / elapsed : total

periodAverage(float sample, simple int depth, bool reset, int origin) =>
    var array<Period> past = array.new<Period>()
    var Period active = Period.new(origin, array.new<int>(), array.new<float>())
    if reset and active.samples.size() > 0
        past.push(active)
        if past.size() > depth
            past.shift()
        active := Period.new(origin, array.new<int>(), array.new<float>())
    int offset = time - active.origin
    active.offsets.push(offset)
    active.samples.push(sample)
    float total = 0.0
    for period in past
        int i = period.offsets.binary_search_leftmost(offset)
        total += period.samples.get(i)
    past.size() == 0 ? na : total / past.size()

export averageAtTime(series float source, simple int length, series bool anchor, simple bool isCumulative = true) =>
    float sample = isCumulative ? calcCumulativeSeries(source, anchor) : source
    periodAverage(sample, length, anchor, time)

export averageAtTime(series float source, simple int length, simple string timeframe, simple bool isCumulative = true) =>
    bool reset = timeframe.change(timeframe)
    float sample = isCumulative ? calcCumulativeSeries(source, reset) : source
    periodAverage(sample, length, reset, time(timeframe))
""".trimIndent()

// https://www.tradingview.com/script/oOgZRqiM-RiskMetrics/
private val riskMetrics = """
//@version=6
library("RiskMetrics")

appendReturn(array<float> samples, float value, simple int limit) =>
    samples.push(value)
    if samples.size() > limit
        samples.shift()

export getPeriodicReturns(series float percentChange, series float benchmark, simple int maxPeriods) =>
    var array<float> samples = array.new<float>()
    var float portfolio = 1.0
    var float reference = 1.0
    var bool hasSource = false
    var bool hasBenchmark = false
    hasSource := hasSource or not na(percentChange)
    hasBenchmark := hasBenchmark or not na(benchmark)
    portfolio *= 1.0 + nz(percentChange) * 0.01
    reference *= 1.0 + nz(benchmark) * 0.01
    int monthNumber = year(time, "UTC") * 12 + month(time, "UTC")
    if timeframe.change("1M")
        if hasSource and hasBenchmark
            if timeframe.in_seconds() > timeframe.in_seconds("1M")
                int gaps = math.min(maxPeriods, monthNumber - monthNumber[1] - 1)
                if gaps > 0
                    for i = 1 to gaps
                        appendReturn(samples, 0.0, maxPeriods)
            appendReturn(samples, (portfolio - reference) * 100.0, maxPeriods)
        portfolio := 1.0
        reference := 1.0
    samples

export getPeriodicReturns(series float percentChange, simple int maxPeriods) =>
    getPeriodicReturns(percentChange, 0.0, maxPeriods)

export method sharpeRatio(array<float> returnsArray, series float annualBenchmark, series bool forceCalc = false, simple int periodsPerYear = na) =>
    float ratio = na
    if (forceCalc or barstate.islast) and returnsArray.size() > 0
        float target = annualBenchmark / nz(periodsPerYear, 12)
        float volatility = returnsArray.stdev()
        if volatility > 0
            ratio := (returnsArray.avg() - target) / volatility
    ratio

export method sortinoRatio(array<float> returnsArray, series float annualBenchmark, series bool forceCalc = false, simple int periodsPerYear = na) =>
    float ratio = na
    if (forceCalc or barstate.islast) and returnsArray.size() > 0
        float target = annualBenchmark / nz(periodsPerYear, 12)
        float squares = 0.0
        for sample in returnsArray
            float loss = math.min(sample - target, 0.0)
            squares += loss * loss
        if squares > 0
            ratio := (returnsArray.avg() - target) / math.sqrt(squares / returnsArray.size())
    ratio
""".trimIndent()

// https://www.tradingview.com/script/FjIfbP3i-ValueAtTime/
// Version 2 adds a reference time before the history limits in offset-based calls.
private fun valueAtTime(version: Int): String {
    val extra = if (version == 2) ", series int referenceTime = time" else ""
    val reference = if (version == 2) "referenceTime" else "time"
    return """
//@version=6
library("ValueAtTime")

export type Data
    array<int> times
    array<float> values

export getArrayFromString(series string str) =>
    array<string> items = array.new<string>()
    for token in str.split(str, ",")
        string item = str.trim(token)
        if item != ""
            items.push(item)
    items

export collectData(series float source, simple int timeOffsetLimit = na, simple string timeframeLimit = na) =>
    var Data history = Data.new(array.new<int>(), array.new<float>())
    bool useFrame = not na(timeframeLimit) and timeframeLimit != ""
    int frameMs = useFrame ? timeframe.in_seconds(timeframeLimit) * 1000 : 0
    if useFrame or not na(timeOffsetLimit)
        float rangeMs = math.max(nz(timeOffsetLimit), frameMs)
        int count = math.max(1, math.ceil(rangeMs / (1000.0 * timeframe.in_seconds())))
        if history.times.size() >= count
            history.times.shift()
            history.values.shift()
    history.times.push(time)
    history.values.push(source)
    history

lookup(Data history, int target) =>
    int index = history.times.binary_search_leftmost(target)
    bool found = history.times.size() > 0 and index >= 0
    float sample = found ? history.values.get(index) : na
    int stamp = found ? history.times.get(index) : na
    [sample, stamp]

export method valueAtTime(series Data data, series int timestamp) =>
    lookup(data, timestamp)

export valueAtTime(series float source, series int timestamp, simple int timeOffsetLimit = na, simple string timeframeLimit = na) =>
    Data history = collectData(source, timeOffsetLimit, timeframeLimit)
    [sample, stamp] = lookup(history, timestamp)
    [sample, stamp, source]

export method valueAtTimeOffset(series Data data, series int timeOffset$extra) =>
    lookup(data, $reference - timeOffset)

export valueAtTimeOffset(series float source, series int timeOffset$extra, simple int timeOffsetLimit = na, simple string timeframeLimit = na) =>
    Data history = collectData(source, timeOffsetLimit, timeframeLimit)
    [sample, stamp] = lookup(history, $reference - timeOffset)
    [sample, stamp, source]

readMany(Data history, array<int> keys, float current, int origin, bool offsets) =>
    array<float> samples = array.new<float>()
    array<int> stamps = array.new<int>()
    for key in keys
        [sample, stamp] = lookup(history, offsets ? origin - key : key)
        samples.push(sample)
        stamps.push(stamp)
    [samples, stamps, current, syminfo.description]

export getDataAtTimes(array<int> timestamps, series float source, simple int timeOffsetLimit = na, simple string timeframeLimit = na) =>
    Data history = collectData(source, timeOffsetLimit, timeframeLimit)
    readMany(history, timestamps, source, time, false)

export getDataAtTimeOffsets(array<int> timeOffsets, series float source$extra, simple int timeOffsetLimit = na, simple string timeframeLimit = na) =>
    Data history = collectData(source, timeOffsetLimit, timeframeLimit)
    readMany(history, timeOffsets, source, $reference, true)
""".trimIndent()
}

// https://www.tradingview.com/script/Fa4lStNd-Color/
// sRGB transfer functions and WCAG relative luminance.
private val colorConversions = """
//@version=6
library("Color")

linear(float component) =>
    float x = math.max(0.0, math.min(255.0, component)) / 255.0
    x <= 0.04045 ? x / 12.92 : math.pow((x + 0.055) / 1.055, 2.4)

encoded(float component) =>
    float x = math.max(0.0, math.min(1.0, component))
    float channel = x <= 0.0031308 ? 12.92 * x : 1.055 * math.pow(x, 1.0 / 2.4) - 0.055
    float(math.round(255.0 * channel))

alpha(float t) =>
    color.t(color.rgb(0, 0, 0, math.min(100.0, math.max(0.0, t))))

luma(color source) =>
    linear(color.r(source)) * 0.2126 + linear(color.g(source)) * 0.7152 + linear(color.b(source)) * 0.0722

export getRGB(series color source) =>
    [color.r(source), color.g(source), color.b(source), color.t(source)]

export getLRGB(series float r, series float g, series float b, series float t = 0.0) =>
    [linear(r), linear(g), linear(b), alpha(t)]

export getLRGB(series color source) =>
    getLRGB(color.r(source), color.g(source), color.b(source), color.t(source))

export lrgbToRGB(float lr, float lg, float lb, float t = 0.0) =>
    [encoded(lr), encoded(lg), encoded(lb), alpha(t)]

export lrgbToColor(series float lr, series float lg, series float lb, series float t = 0.0) =>
    color.rgb(encoded(lr), encoded(lg), encoded(lb), alpha(t))

export contrastRatio(series color value1, series color value2) =>
    float y1 = luma(value1) + 0.05
    float y2 = luma(value2) + 0.05
    math.max(y1, y2) / math.min(y1, y2)

export isLightTheme(series color source = chart.bg_color) =>
    luma(source) > math.sqrt(1.05 * 0.05) - 0.05

export grayscale(series color source) =>
    float level = encoded(luma(source))
    color.rgb(level, level, level, color.t(source))
""".trimIndent()

internal val pineOfficialAdditions: Map<String, String> = mapOf(
    "TradingView/RelativeValue/3" to relativeValue,
    "TradingView/RelativeValue/4" to relativeValue,
    "TradingView/RiskMetrics/2" to riskMetrics,
    "TradingView/RiskMetrics/3" to riskMetrics,
    "TradingView/ValueAtTime/1" to valueAtTime(1),
    "TradingView/ValueAtTime/2" to valueAtTime(2),
    "TradingView/Color/2" to colorConversions,
)
