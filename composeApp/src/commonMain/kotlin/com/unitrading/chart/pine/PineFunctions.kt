package com.unitrading.chart.pine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

private const val MAX_PERIOD = 1_000
private const val MAX_TA_SITES = 48
internal val pineTimeFunctions = setOf("time", "time_close")
internal val pineTimeOffsetSignature = pineSignature(1, "timeframe", "bars_back", "timeframe_bars_back")
internal val pineTimeSessionOffsetSignature = pineSignature(1, "timeframe", "session", "bars_back", "timeframe_bars_back")
private val aggregateParameters = List(16) { "number$it" }
private val unaryMath: Map<String, (Double) -> Double> = mapOf(
    "math.abs" to ::abs, "math.ceil" to ::ceil, "math.floor" to ::floor,
    "math.exp" to ::exp, "math.log" to ::ln, "math.log10" to ::log10,
    "math.sign" to ::sign, "math.sqrt" to ::sqrt,
    "math.sin" to ::sin, "math.cos" to ::cos, "math.tan" to ::tan,
    "math.asin" to ::asin, "math.acos" to ::acos, "math.atan" to ::atan,
    "math.todegrees" to { it * (180.0 / PI) }, "math.toradians" to { it * (PI / 180.0) },
)
private fun mathParameter(name: String) = when (name) {
    "math.sin", "math.cos", "math.tan" -> "angle"
    "math.todegrees" -> "radians"
    "math.toradians" -> "degrees"
    else -> "number"
}

internal val pineExtremeFunctions = setOf("ta.highest", "ta.lowest", "ta.highestbars", "ta.lowestbars")

internal val pineFunctionSignatures: Map<String, PineSignature> = buildMap {
    for (name in listOf("ta.sma", "ta.wma", "ta.ema", "ta.rma", "ta.rsi", "ta.roc", "ta.cci", "ta.mom", "ta.hma", "ta.mfi",
            "ta.dev", "ta.percentrank", "ta.rci", "math.sum")) {
        put(name, pineSignature(2, "source", "length"))
    }
    put("ta.alma", pineSignature(4, "series", "length", "offset", "sigma", "floor"))
    put("ta.correlation", pineSignature(3, "source1", "source2", "length"))
    put("ta.percentile_nearest_rank", pineSignature(3, "source", "length", "percentage"))
    put("ta.swma", pineSignature(1, "source"))
    put("ta.tsi", pineSignature(3, "source", "short_length", "long_length"))
    put("ta.stdev", pineSignature(2, "source", "length", "biased"))
    put("ta.linreg", pineSignature(3, "source", "length", "offset"))
    for (name in pineExtremeFunctions) put(name, pineSignature(1, "source", "length"))
    put("ta.change", pineSignature(1, "source", "length"))
    for (name in listOf("ta.crossover", "ta.crossunder", "ta.cross")) {
        put(name, pineSignature(2, "source1", "source2"))
    }
    put("ta.atr", pineSignature(1, "length"))
    put("ta.wpr", pineSignature(1, "length"))
    put("ta.sar", pineSignature(3, "start", "inc", "max"))
    put("ta.pivot_point_levels", pineSignature(2, "type", "anchor", "developing"))
    put("ticker.modify", PineSignature(1, listOf("tickerid", "session", "adjustment", "backadjustment", "settlement_as_close"),
        setOf("session", "adjustment", "backadjustment")))
    put("ta.tr", pineSignature(1, "handle_na"))
    put("ta.barssince", pineSignature(1, "condition"))
    put("ta.cum", pineSignature(1, "source"))
    put("ta.bb", pineSignature(3, "series", "length", "mult"))
    put("ta.bbw", pineSignature(3, "series", "length", "mult"))
    put("ta.macd", pineSignature(4, "source", "fastlen", "slowlen", "siglen"))
    put("ta.vwma", pineSignature(2, "source", "length"))
    put("ta.stoch", pineSignature(4, "source", "peak", "valley", "period"))
    put("ta.dmi", pineSignature(2, "diLength", "adxSmoothing"))
    put("ta.vwap", pineSignature(1, "source", "anchor", "stdev_mult"))
    for (name in pineTimeFunctions)
        put(name, pineSignature(1, "timeframe", "session", "timezone", "bars_back", "timeframe_bars_back"))
    for (name in pineDateFields) put(name, pineSignature(1, "time", "timezone"))
    put("timestamp", PineSignature(0, List(7) { "component$it" } + pineTimestampFields + listOf("timezone", "dateString")))
    put("timeframe.in_seconds", pineSignature(0, "timeframe"))
    put("timeframe.from_seconds", pineSignature(1, "seconds"))
    put("timeframe.change", pineSignature(1, "timeframe"))
    put("runtime.error", pineSignature(1, "message"))
    put("alert", pineSignature(1, "message", "freq"))
    for (name in listOf("request.earnings", "request.dividends"))
        put(name, pineSignature(2, "ticker", "field", "gaps", "lookahead", "ignore_invalid_symbol", "currency"))
    put("request.splits", pineSignature(2, "ticker", "field", "gaps", "lookahead", "ignore_invalid_symbol"))
    put("ta.supertrend", pineSignature(2, "factor", "atrPeriod"))
    for (name in listOf("ta.pivothigh", "ta.pivotlow")) put(name, pineSignature(0, "source", "leftbars", "rightbars"))
    put("ta.valuewhen", pineSignature(3, "condition", "source", "occurrence"))
    for (name in unaryMath.keys) put(name, pineSignature(1, mathParameter(name)))
    put("math.pow", pineSignature(2, "base", "exponent"))
    put("math.round", pineSignature(1, "number", "precision"))
    for (name in listOf("math.min", "math.max", "math.avg")) put(name, PineSignature(2, aggregateParameters))
    for (name in listOf("na", "float", "int", "bool", "color")) put(name, pineSignature(1, "x"))
    put("nz", pineSignature(1, "source", "replacement"))
    put("fixnan", pineSignature(1, "source"))
    put("color.new", pineSignature(2, "color", "transp"))
    put("color.rgb", pineSignature(3, "red", "green", "blue", "transp"))
    put("color.from_gradient", pineSignature(5, "value", "bottom_value", "top_value", "bottom_color", "top_color"))
    for (name in listOf("color.r", "color.g", "color.b", "color.t")) put(name, pineSignature(1, "color"))
    put("str.repeat", pineSignature(2, "source", "repeat", "separator"))
    put("str.tostring", pineSignature(1, "value", "format"))
    put("str.format", PineSignature(1, listOf("formatString") + List(MAX_PINE_FORMAT_ARGUMENTS) { "arg$it" }))
    put("str.format_time", pineSignature(1, "time", "format", "timezone"))
    put("str.trim", pineSignature(1, "source"))
    put("max_bars_back", pineSignature(2, "var", "num"))
    put("str.tonumber", pineSignature(1, "string"))
    put("str.length", pineSignature(1, "string"))
    for (name in listOf("str.contains", "str.startswith", "str.endswith", "str.pos")) put(name, pineSignature(2, "source", "str"))
    for (name in listOf("str.upper", "str.lower")) put(name, pineSignature(1, "source"))
    put("str.substring", pineSignature(2, "source", "begin_pos", "end_pos"))
    put("str.replace", pineSignature(3, "source", "target", "replacement", "occurrence"))
    put("str.replace_all", pineSignature(3, "source", "target", "replacement"))
}

/**
 * One instance per run. Bars advance monotonically at each call site. Repeated executions on the
 * same bar each see the previously committed bars, and the last execution supplies the value for
 * future bars. Iterations are not independent series. Skipped calls cannot reconstruct their input.
 *
 * Windows for SMA, WMA, STDEV and SUM count finite samples; RSI compares successive finite samples.
 * In contrast, extrema, lag and cross functions use the actual bar offsets, treating unexecuted
 * bars as missing. Extrema ignore missing values even in a partial initial window. EMA starts at the
 * first valid input; RMA/ATR/RSI use Wilder seeds. Changing a normally simple Wilder length reseeds
 * from recent inputs. An explicit `na` length masks the result without discarding the source history.
 */
internal class PineFunctions(private val minimumTick: Double = Double.NaN, private val tickDecimals: Int = 0,
    private val additionalSites: Int = 0) {
    private val sites = mutableMapOf<Int, Site>()
    private val siteLimit = MAX_TA_SITES + additionalSites

    /** A realtime execution must start from the last closed bar's function state. */
    fun checkpoint(): PineFunctions = PineFunctions(minimumTick, tickDecimals, additionalSites).also { copy ->
        sites.forEach { (id, site) -> copy.sites[id] = site.checkpoint() }
    }

    fun call(name: String, id: Int, args: PineArgs, bar: Int, trueRange: Double, high: Double, low: Double,
        volume: Double = Double.NaN, close: Double = Double.NaN, sessionChanged: Boolean = false,
        open: Double = Double.NaN, charge: (Int) -> Unit): Any? = when (name) {
        "ta.sma", "ta.wma", "ta.stdev", "ta.cci", "ta.dev", "math.sum" -> site(id, args, ::RollingSite).run {
            advance(bar, charge)
            evaluate(name, args.number("source"), args.period(), name != "ta.stdev" || args.bool("biased", true), charge)
        }
        "ta.alma" -> site(id, args, ::AlmaSite).evaluate(bar, args.number("series"), args.period(), args.number("offset"),
            args.number("sigma"), args.bool("floor"), charge)
        "ta.correlation" -> site(id, args, ::CorrelationSite).run {
            advance(bar, charge)
            evaluate(args.number("source1"), args.number("source2"), args.period(), charge)
        }
        "ta.percentile_nearest_rank" -> site(id, args, ::PercentileSite).run {
            advance(bar, charge)
            val percentage = args.number("percentage")
            if (percentage.isFinite() && percentage !in 0.0..100.0) args.error("percentage 必须在 0–100 之间")
            evaluate(args.number("source"), args.period(), percentage, charge)
        }
        "ta.percentrank" -> site(id, args) { BarSampleSite(MAX_PERIOD + 1) }
            .percentRank(bar, args.number("source"), args.period(), charge)
        "ta.rci" -> site(id, args, ::RankCorrelationSite).evaluate(bar, args.number("source"), args.period(), charge)
        "ta.swma" -> site(id, args) { BarSampleSite(4) }.swma(bar, args.number("source"))
        "ta.tsi" -> site(id, args, ::TsiSite).run {
            advance(bar, charge)
            evaluate(args.number("source"), args.period("short_length"), args.period("long_length"), charge)
        }
        "ta.linreg" -> site(id, args, ::RegressionSite).evaluate(
            bar, args.number("source"), args.period(maximum = MAX_PINE_HISTORY), args.number("offset"), charge,
        )
        "ta.ema" -> site(id, args, ::EmaSite).run {
            advance(bar, charge)
            evaluate(args.number("source"), args.period())
        }
        "ta.rma", "ta.atr", "ta.rsi" -> site(id, args) { WilderSite(name == "ta.rsi") }.run {
            advance(bar, charge)
            val source = if (name == "ta.atr") fallbackRange(trueRange, high, low) else args.number("source")
            evaluate(source, args.period(), charge)
        }
        in pineExtremeFunctions -> {
            val explicit = args.has("source") && args.has("length")
            val highest = name == "ta.highest" || name == "ta.highestbars"
            val offset = name == "ta.highestbars" || name == "ta.lowestbars"
            val source = if (explicit) args.number("source") else if (highest) high else low
            val length = args.period(if (args.has("length")) "length" else "source")
            site(id, args) { ExtremeSite(highest, offset) }.run {
                advance(bar, charge)
                evaluate(source, length, charge)
            }
        }
        "ta.change", "ta.roc", "ta.mom" -> {
            val source = args["source"]
            val roc = name == "ta.roc"
            if (!isMissing(source) && source !is Double && (roc || source !is Boolean)) args.error("参数 source 类型不支持")
            val length = args.period(default = if (name == "ta.change") 1.0 else Double.NaN)
            val previous = site(id, args, ::LagSite).run {
                put(bar, source)
                length?.let { get(bar - it) }
            }
            if (length == null) Double.NaN else if (!roc && (source is Boolean || previous is Boolean)) {
                source is Boolean && previous is Boolean && source != previous
            } else {
                val current = source as? Double ?: Double.NaN
                val past = previous as? Double ?: Double.NaN
                if (roc) if (past == 0.0) Double.NaN else 100.0 * ((current - past) / past) else current - past
            }
        }
        "ta.crossover", "ta.crossunder", "ta.cross" -> site(id, args, ::CrossSite).run {
            advance(bar, charge)
            evaluate(name, args.number("source1"), args.number("source2"))
        }
        "ta.tr" -> if (args.bool("handle_na")) fallbackRange(trueRange, high, low) else trueRange
        "ta.barssince" -> site(id, args, ::BarsSinceSite).run {
            advance(bar, charge)
            evaluate(args.bool("condition"))
        }
        "ta.cum" -> site(id, args, ::CumSite).run {
            advance(bar, charge)
            evaluate(args.number("source"))
        }
        "ta.bb", "ta.bbw" -> site(id, args, ::BandsSite).run {
            advance(bar, charge)
            val result = evaluate(bar, args.number("series"), args.period(), args.number("mult"), charge)
            if (name == "ta.bb") PineTuple(result) else {
                val (middle, upper, lower) = result.map { it as Double }
                if (middle == 0.0) Double.NaN else (upper - lower) / middle
            }
        }
        "ta.macd" -> site(id, args, ::MacdSite).run {
            advance(bar, charge)
            PineTuple(evaluate(bar, args.number("source"), args.period("fastlen"), args.period("slowlen"), args.period("siglen"), charge))
        }
        "ta.vwma" -> site(id, args, ::VwmaSite).run {
            advance(bar, charge)
            evaluate(bar, args.number("source"), volume, args.period(), charge)
        }
        "ta.hma" -> site(id, args, ::HmaSite).evaluate(bar, args.number("source"), args.period(), charge)
        "ta.mfi" -> site(id, args, ::MoneyFlowSite).run {
            advance(bar, charge)
            evaluate(bar, args.number("source"), volume, args.period(), charge)
        }
        "ta.sar" -> site(id, args, ::SarSite).run {
            advance(bar, charge)
            evaluate(high, low, close, args.number("start"), args.number("inc"), args.number("max"))
        }
        "ta.pivot_point_levels" -> site(id, args, ::PivotLevelsSite).run {
            advance(bar, charge)
            evaluate(args, open, high, low, close)
        }
        "ta.stoch" -> site(id, args, ::StochSite).run {
            advance(bar, charge)
            evaluate(bar, args.number("source"), args.number("peak"), args.number("valley"), args.period("period"), charge)
        }
        "ta.wpr" -> site(id, args, ::StochSite).run {
            advance(bar, charge)
            evaluate(bar, close, high, low, args.period(), charge) - 100.0
        }
        "ta.dmi" -> site(id, args, ::DmiSite).run {
            advance(bar, charge)
            PineTuple(evaluate(high, low, trueRange, args.period("diLength"), args.period("adxSmoothing"), charge))
        }
        "ta.vwap" -> site(id, args, ::VwapSite).run {
            advance(bar, charge)
            val values = evaluate(args.number("source"), volume, if (args.has("anchor")) args.bool("anchor") else sessionChanged,
                args.has("anchor"), args.number("stdev_mult", 1.0))
            if (args.has("stdev_mult")) PineTuple(values) else values.first()
        }
        "ta.supertrend" -> site(id, args, ::SupertrendSite).run {
            advance(bar, charge)
            PineTuple(evaluate(args.number("factor"), args.period("atrPeriod"), fallbackRange(trueRange, high, low), high, low, close, charge))
        }
        "ta.pivothigh", "ta.pivotlow" -> site(id, args) { PivotSite(name == "ta.pivothigh") }.run {
            advance(bar, charge)
            val left = args.distance("leftbars"); val right = args.distance("rightbars")
            val source = if (args.has("source")) args.number("source") else if (name == "ta.pivothigh") high else low
            evaluate(bar, source, left, right, charge)
        }
        "ta.valuewhen" -> site(id, args, ::ValueWhenSite).run {
            advance(bar, charge)
            val occurrence = args.integer("occurrence", 0, 0, MAX_PERIOD)
            evaluate(args.bool("condition"), args["source"], occurrence, charge)
        }
        "math.pow" -> args.number("base").pow(args.number("exponent"))
        "math.round" -> {
            val number = args.number("number")
            val precision = args.number("precision", 0.0)
            if (precision.isNaN()) Double.NaN else {
                if (precision !in -15.0..15.0 || precision != floor(precision)) args.error("参数 precision 必须是 -15–15 的整数")
                val scale = 10.0.pow(precision)
                val scaled = number * scale
                if (scaled.isInfinite() && number.isFinite()) number else roundUp(scaled) / scale
            }
        }
        "math.min", "math.max", "math.avg" -> aggregate(name, args, charge)
        "na" -> isMissing(args["x"])
        "nz" -> replaceNa(args)
        "fixnan" -> site(id, args, ::FixNanSite).run { advance(bar, charge); evaluate(args["source"], args.line) }
        "float" -> args.number("x")
        "int" -> args.number("x").let { if (it < 0) ceil(it) else floor(it) }
        "bool" -> args.bool("x")
        "color" -> args.color("x")?.let(::PineColor)
        "color.new" -> {
            val rgb = args.color("color")
            val alpha = alpha(args, 0.0)
            if (rgb == null || alpha == null) null else PineColor((rgb and 0xFFFFFF) or (alpha shl 24))
        }
        "color.rgb" -> {
            val red = component(args, "red")
            val green = component(args, "green")
            val blue = component(args, "blue")
            val alpha = alpha(args, 0.0)
            if (red == null || green == null || blue == null || alpha == null) null
            else PineColor((alpha shl 24) or (red shl 16) or (green shl 8) or blue)
        }
        "color.from_gradient" -> gradient(args)
        "color.r", "color.g", "color.b", "color.t" -> args.color("color")?.let { argb ->
            when (name) {
                "color.r" -> ((argb ushr 16) and 255).toDouble()
                "color.g" -> ((argb ushr 8) and 255).toDouble()
                "color.b" -> (argb and 255).toDouble()
                else -> (255 - (argb ushr 24)) * (100.0 / 255.0)
            }
        } ?: Double.NaN
        "str.repeat" -> {
            val source = args.text("source")
            val separator = args.text("separator")
            val count = args.integer("repeat", 0, 0, Int.MAX_VALUE)
            if (count == 0 || source.isEmpty() && separator.isEmpty()) "" else {
                val stride = source.length + separator.length
                val boundedCount = minOf(count, 2 + MAX_PINE_STRING / stride)
                charge(minOf(MAX_PINE_STRING, stride * boundedCount))
                buildString {
                    repeat(boundedCount) { i ->
                        if (i != 0) append(separator)
                        append(source)
                    }
                }.take(MAX_PINE_STRING)
            }
        }
        "str.tostring" -> stringify(args, charge, minimumTick, tickDecimals)
        "str.tonumber" -> args.text("string").let { text ->
            charge(text.length)
            if (text.length <= 64 && numberText.matches(text)) text.toDoubleOrNull() ?: Double.NaN else Double.NaN
        }
        "str.length" -> args.text("string").length.toDouble()
        "str.trim" -> args.text("source").let { charge(it.length); it.trim() }
        "str.contains", "str.startswith", "str.endswith", "str.pos" -> {
            val source = args.text("source"); val search = args.text("str")
            charge(source.length + search.length)
            when (name) {
                "str.contains" -> source.contains(search)
                "str.startswith" -> source.startsWith(search)
                "str.endswith" -> source.endsWith(search)
                else -> source.indexOf(search).let { if (it < 0) Double.NaN else it.toDouble() }
            }
        }
        "str.upper", "str.lower" -> {
            val source = args.text("source"); charge(source.length)
            source.map { char ->
                if (name == "str.upper" && char in 'a'..'z') char - 32
                else if (name == "str.lower" && char in 'A'..'Z') char + 32 else char
            }.joinToString("")
        }
        "str.substring" -> {
            val source = args.text("source")
            val begin = args.integer("begin_pos", 0, 0, source.length)
            val end = args.integer("end_pos", source.length, begin, Int.MAX_VALUE).coerceAtMost(source.length)
            charge(end - begin); source.substring(begin, end)
        }
        "str.replace", "str.replace_all" -> {
            val source = args.text("source"); val target = args.text("target"); val replacement = args.text("replacement")
            charge(source.length * maxOf(1, target.length))
            if (name == "str.replace_all") replaceAll(source, target, replacement) else {
                val occurrence = args.integer("occurrence", 0, 0, MAX_PINE_TEXT)
                var offset = 0; var index = -1
                repeat(occurrence + 1) {
                    index = if (offset <= source.length) source.indexOf(target, offset) else -1
                    offset = if (index < 0) source.length + 1 else index + maxOf(1, target.length)
                }
                if (index < 0) source else source.replaceRange(index, index + target.length, replacement)
            }
        }
        else -> unaryMath[name]?.invoke(args.number(mathParameter(name))) ?: args.error("不支持函数 $name")
    }

    private inline fun <reified S : Site> site(id: Int, args: PineArgs, create: () -> S): S {
        val existing = sites[id]
        if (existing != null) return existing as? S ?: args.error("Pine 函数位置重复")
        if (sites.size >= siteLimit) args.error("有状态 Pine 函数位置不能超过 $siteLimit 个")
        return create().also { sites[id] = it }
    }
}

private fun replaceAll(source: String, target: String, replacement: String): String = buildString {
    var start = 0
    while (start <= source.length && length < MAX_PINE_STRING) {
        val index = source.indexOf(target, start)
        val end = if (index < 0) source.length else index
        append(source, start, minOf(end, start + MAX_PINE_STRING - length))
        if (index < 0) break
        append(replacement.take(MAX_PINE_STRING - length))
        if (target.isEmpty() && index < source.length && length < MAX_PINE_STRING) append(source[index])
        start = index + maxOf(1, target.length)
    }
}

private fun gradient(args: PineArgs): PineColor? = with(args) {
    val value = number("value")
    val low = number("bottom_value")
    val high = number("top_value")
    if (!value.isFinite() || !low.isFinite() || !high.isFinite()) return null
    val bottom = color("bottom_color")
    val top = color("top_color")
    if (bottom == null && top == null) return null
    if (high < low) error("渐变的 top_value 不能小于 bottom_value")
    if (value <= low && high != low) return bottom?.let(::PineColor)
    if (value >= high) return top?.let(::PineColor)
    val fraction = (value - low) / (high - low)
    val a = bottom ?: (top!! and 0x00FFFFFF)
    val b = top ?: (bottom!! and 0x00FFFFFF)
    var result = 0
    for (shift in listOf(0, 8, 16, 24)) {
        val lo = (a ushr shift) and 255
        val hi = (b ushr shift) and 255
        val channel = kotlin.math.floor(lo + (hi - lo) * fraction + 0.5).toInt().coerceIn(0, 255)
        result = result or (channel shl shift)
    }
    PineColor(result)
}

private fun isMissing(value: Any?) = value == null || (value is Double && value.isNaN())

private fun PineArgs.period(name: String = "length", default: Double = Double.NaN, maximum: Int = MAX_PERIOD): Int? {
    val value = number(name, default)
    if (value.isNaN()) return null
    if (value < 1.0 || value > maximum || value != floor(value)) error("周期必须是 1–$maximum 的整数")
    return value.toInt()
}

private fun PineArgs.distance(name: String): Int? {
    val value = number(name)
    if (value.isNaN()) return null
    if (value < 0.0 || value > MAX_PERIOD || value != floor(value)) error("参数 $name 必须是 0–$MAX_PERIOD 的整数")
    return value.toInt()
}

private fun fallbackRange(strict: Double, high: Double, low: Double): Double = if (strict.isNaN()) high - low else strict

private abstract class Site {
    var bar = -1
        private set

    fun advance(current: Int, charge: (Int) -> Unit) {
        if (bar == current) return
        if (bar >= 0) commit(charge)
        bar = current
    }

    protected open fun commit(charge: (Int) -> Unit) = Unit

    protected fun <T : Site> copied(value: T): T = value.also { it.bar = bar }
    abstract fun checkpoint(): Site
}

private class ValidRing {
    private val values = DoubleArray(MAX_PERIOD)
    private var next = 0
    var size = 0
        private set
    var sum = 0.0
        private set

    fun copyFrom(other: ValidRing) {
        other.values.copyInto(values)
        next = other.next
        size = other.size
        sum = other.sum
    }

    /** Offset 0 is the newest committed sample. */
    operator fun get(offset: Int): Double = values[(next - 1 - offset + MAX_PERIOD) % MAX_PERIOD]

    fun append(value: Double) {
        if (!value.isFinite()) return
        if (size == MAX_PERIOD) sum -= values[next] else size++
        sum += value
        values[next] = value
        next = (next + 1) % MAX_PERIOD
    }

    fun tailSum(count: Int, charge: (Int) -> Unit): Double {
        if (count == 0) return 0.0
        if (count == size && sum.isFinite()) return sum
        charge(count)
        var total = 0.0
        for (offset in count - 1 downTo 0) total += this[offset]
        return total
    }
}

private open class BarSampleSite(capacity: Int) : Site() {
    private val samples = DoubleArray(capacity)
    private val stamps = IntArray(capacity) { -1 }

    protected fun <T : BarSampleSite> copyTo(copy: T): T = copied(copy).also {
        samples.copyInto(it.samples)
        stamps.copyInto(it.stamps)
    }

    override fun checkpoint(): Site = copyTo(BarSampleSite(samples.size))

    protected fun put(bar: Int, source: Double) {
        val slot = bar % samples.size
        samples[slot] = source
        stamps[slot] = bar
    }

    protected fun sample(bar: Int): Double {
        if (bar < 0) return Double.NaN
        val slot = bar % samples.size
        return if (stamps[slot] == bar) samples[slot] else Double.NaN
    }

    fun percentRank(bar: Int, source: Double, length: Int?, charge: (Int) -> Unit): Double {
        put(bar, source)
        if (length == null || bar < length || !source.isFinite()) return Double.NaN
        charge(length)
        var rank = 0
        for (i in bar - length until bar) {
            val value = sample(i)
            if (!value.isFinite()) return Double.NaN
            if (value <= source) rank++
        }
        return 100.0 * rank / length
    }

    fun swma(bar: Int, source: Double): Double {
        put(bar, source)
        return sample(bar - 3) / 6 + sample(bar - 2) / 3 + sample(bar - 1) / 3 + source / 6
    }
}

private class AlmaSite : BarSampleSite(MAX_PERIOD) {
    private class Kernel(val center: Double, val spread: Double, val weights: DoubleArray, val total: Double)
    private var previousKernel: Kernel? = null

    override fun checkpoint(): Site = copyTo(AlmaSite()).also { it.previousKernel = previousKernel }

    fun evaluate(bar: Int, source: Double, length: Int?, offset: Double, sigma: Double, floorCenter: Boolean,
        charge: (Int) -> Unit): Double {
        put(bar, source)
        if (length == null || bar + 1 < length || !offset.isFinite() || !sigma.isFinite()) return Double.NaN
        val midpoint = offset * (length - 1)
        val center = if (floorCenter) floor(midpoint) else midpoint
        val spread = length / sigma
        val kernel = previousKernel?.takeIf { it.center == center && it.spread == spread && it.weights.size == length } ?: run {
            charge(length)
            val scale = 2 * spread * spread
            val weights = DoubleArray(length) { index ->
                val distance = index - center
                exp(-(distance * distance) / scale)
            }
            Kernel(center, spread, weights, weights.sum()).also { previousKernel = it }
        }
        charge(length)
        var weighted = 0.0
        for (i in 0 until length) weighted += kernel.weights[i] * sample(bar - length + 1 + i)
        return weighted / kernel.total
    }
}

private class PercentileSite : Site() {
    private val history = ValidRing()
    private val ordered = DoubleArray(MAX_PERIOD)
    private var pending = Double.NaN

    override fun checkpoint(): Site = copied(PercentileSite()).also {
        it.history.copyFrom(history)
        it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) = history.append(pending)

    fun evaluate(source: Double, length: Int?, percentage: Double, charge: (Int) -> Unit): Double {
        pending = source
        if (length == null || !percentage.isFinite()) return Double.NaN
        val current = source.isFinite()
        val previous = length - if (current) 1 else 0
        if (history.size < previous) return Double.NaN
        charge(length * (1 + 32 - length.countLeadingZeroBits()))
        for (i in 0 until previous) ordered[i] = history[i]
        if (current) ordered[previous] = source
        ordered.sort(0, length)
        val rank = ceil(percentage * length / 100.0).toInt().coerceAtLeast(1)
        return ordered[rank - 1]
    }
}

private class RankCorrelationSite : BarSampleSite(MAX_PERIOD) {
    private val ordered = DoubleArray(MAX_PERIOD)
    private val ranks = DoubleArray(MAX_PERIOD)

    override fun checkpoint(): Site = copyTo(RankCorrelationSite())

    fun evaluate(bar: Int, source: Double, length: Int?, charge: (Int) -> Unit): Double {
        put(bar, source)
        if (length == null || length < 2 || bar + 1 < length) return Double.NaN
        charge(length * (2 + 32 - length.countLeadingZeroBits()))
        val start = bar - length + 1
        for (i in 0 until length) {
            val value = sample(start + i)
            if (!value.isFinite()) return Double.NaN
            ordered[i] = value
        }
        ordered.sort(0, length)
        var first = 0
        while (first < length) {
            var end = first + 1
            while (end < length && ordered[end] == ordered[first]) end++
            ranks.fill((first + end - 1) / 2.0, first, end)
            first = end
        }
        val mean = (length - 1) / 2.0
        val indexSquares = length * (length.toDouble() * length - 1) / 12
        var rankSquares = 0.0
        var product = 0.0
        for (i in 0 until length) {
            val rank = ranks[ordered.binarySearch(sample(start + i), 0, length)] - mean
            rankSquares += rank * rank
            product += (i - mean) * rank
        }
        return if (rankSquares == 0.0) Double.NaN else 100 * (product / sqrt(indexSquares * rankSquares)).coerceIn(-1.0, 1.0)
    }
}

private class CorrelationSite : Site() {
    private val first = ValidRing()
    private val second = ValidRing()
    private var x = Double.NaN
    private var y = Double.NaN

    override fun checkpoint(): Site = copied(CorrelationSite()).also {
        it.first.copyFrom(first); it.second.copyFrom(second)
        it.x = x; it.y = y
    }

    override fun commit(charge: (Int) -> Unit) {
        if (x.isFinite() && y.isFinite()) {
            first.append(x)
            second.append(y)
        }
    }

    fun evaluate(source1: Double, source2: Double, length: Int?, charge: (Int) -> Unit): Double {
        x = source1
        y = source2
        if (length == null || length < 2) return Double.NaN
        val present = x.isFinite() && y.isFinite()
        val past = length - if (present) 1 else 0
        if (first.size < past) return Double.NaN
        charge(length)
        var meanX = 0.0
        var meanY = 0.0
        var squareX = 0.0
        var squareY = 0.0
        var product = 0.0
        for (i in 0 until length) {
            val a = if (i == past) x else first[past - 1 - i]
            val b = if (i == past) y else second[past - 1 - i]
            val dx = a - meanX
            val dy = b - meanY
            meanX += dx / (i + 1)
            meanY += dy / (i + 1)
            squareX += dx * (a - meanX)
            squareY += dy * (b - meanY)
            product += dx * (b - meanY)
        }
        return if (squareX > 0 && squareY > 0) (product / sqrt(squareX) / sqrt(squareY)).coerceIn(-1.0, 1.0) else Double.NaN
    }
}

private class RollingSite : Site() {
    private val history = ValidRing()
    private var length = 0
    private var pending = Double.NaN
    private var committed = Moments()
    private var sinceRebuild = 0

    override fun checkpoint(): Site = copied(RollingSite()).also {
        it.history.copyFrom(history); it.length = length; it.pending = pending
        it.committed = committed; it.sinceRebuild = sinceRebuild
    }

    override fun commit(charge: (Int) -> Unit) {
        if (!pending.isFinite()) return
        if (length != 0) committed = withSample(committed, pending)
        history.append(pending)
        sinceRebuild++
    }

    fun evaluate(name: String, source: Double, period: Int?, biased: Boolean, charge: (Int) -> Unit): Double {
        pending = source
        if (period == null) return Double.NaN
        if (period != length || sinceRebuild >= MAX_PERIOD) {
            length = period
            val count = minOf(history.size, length)
            charge(count)
            committed = Moments()
            for (offset in count - 1 downTo 0) committed = committed.add(history[offset])
            sinceRebuild = 0
        }
        val current = if (source.isFinite()) withSample(committed, source) else committed
        if (current.count < length) return Double.NaN
        return when (name) {
            "math.sum" -> current.sum
            "ta.sma" -> current.sum / length
            "ta.wma" -> current.weighted / (length * (length + 1.0) / 2.0)
            "ta.cci", "ta.dev" -> {
                val mean = current.sum / length
                val count = length - if (source.isFinite()) 1 else 0
                charge(count)
                var deviation = if (source.isFinite()) abs(source - mean) else 0.0
                for (offset in 0 until count) deviation += abs(history[offset] - mean)
                if (name == "ta.dev") deviation / length else ((source - mean) / (0.015 * deviation / length)).finiteOrNa()
            }
            else -> {
                val divisor = if (biased) length else length - 1
                if (divisor == 0) Double.NaN else sqrt(maxOf(0.0, current.m2) / divisor)
            }
        }
    }

    private fun withSample(base: Moments, value: Double): Moments =
        if (base.count < length) base.add(value) else base.slide(history[length - 1], value)
}

/** Welford's centered moments avoid subtracting two large sums of squares for STDEV. */
private data class Moments(val count: Int = 0, val sum: Double = 0.0, val weighted: Double = 0.0, val mean: Double = 0.0, val m2: Double = 0.0) {
    fun add(value: Double): Moments {
        if (count == 0) return Moments(1, value, value, value, 0.0)
        val diff = value - mean
        val nextMean = mean + diff / (count + 1)
        return Moments(count + 1, sum + value, weighted + (count + 1) * value, nextMean, m2 + diff * (value - nextMean))
    }

    fun slide(old: Double, value: Double): Moments {
        if (count == 1) return Moments(1, value, value, value, 0.0)
        val difference = value - old
        val nextMean = mean + difference / count
        val nextM2 = m2 + difference * ((value - nextMean) + (old - mean))
        return Moments(count, (sum - old) + value, (weighted - sum) + count * value, nextMean, nextM2)
    }
}

private class EmaSite : Site() {
    private var previous = Double.NaN
    private var pending = Double.NaN
    private var previousLength: Int? = null
    private var pendingLength: Int? = null

    override fun checkpoint(): Site = copied(EmaSite()).also {
        it.previous = previous; it.pending = pending
        it.previousLength = previousLength; it.pendingLength = pendingLength
    }

    override fun commit(charge: (Int) -> Unit) {
        previous = pending
        previousLength = pendingLength
    }

    fun evaluate(source: Double, length: Int?): Double {
        // Leading unknown lengths have no defined alpha; keep the most recent finite seed.
        val activeLength = length ?: previousLength
        pendingLength = activeLength
        pending = when {
            !source.isFinite() -> previous
            !previous.isFinite() || activeLength == null -> source
            else -> blend(previous, source, 2.0 / (activeLength + 1.0))
        }
        return if (length == null) Double.NaN else pending
    }
}

private class TsiSite(private val smoothing: List<EmaSite> = List(4) { EmaSite() }) : Site() {
    private var previous = Double.NaN
    private var pending = Double.NaN

    override fun checkpoint(): Site = copied(TsiSite(smoothing.map { it.checkpoint() as EmaSite })).also {
        it.previous = previous
        it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) {
        if (pending.isFinite()) previous = pending
    }

    fun evaluate(source: Double, short: Int?, long: Int?, charge: (Int) -> Unit): Double {
        pending = source
        val change = source - previous
        smoothing.forEach { it.advance(bar, charge) }
        val numerator = smoothing[1].evaluate(smoothing[0].evaluate(change, long), short)
        val denominator = smoothing[3].evaluate(smoothing[2].evaluate(abs(change), long), short)
        return numerator / denominator
    }
}

private class WilderSite(rsi: Boolean) : Site() {
    private val average = WilderAverage()
    private val loss = if (rsi) WilderAverage() else null
    private var previous = Double.NaN
    private var pending = Double.NaN

    override fun checkpoint(): Site = copied(WilderSite(loss != null)).also {
        it.average.copyFrom(average); if (loss != null) it.loss!!.copyFrom(loss)
        it.previous = previous; it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) {
        previous = pending
        average.commit()
        loss?.commit()
    }

    fun evaluate(source: Double, length: Int?, charge: (Int) -> Unit): Double {
        if (loss == null) return average.evaluate(source, length, charge)
        pending = if (source.isFinite()) source else previous
        val change = if (source.isFinite()) source - previous else Double.NaN
        val up = average.evaluate(maxOf(change, 0.0), length, charge)
        val down = loss.evaluate(maxOf(-change, 0.0), length, charge)
        return when {
            up.isNaN() || down.isNaN() -> Double.NaN
            down == 0.0 -> 100.0
            else -> 100.0 - 100.0 / (1.0 + up / down)
        }
    }
}

private class WilderAverage {
    private val history = ValidRing()
    private var previousLength: Int? = null
    private var nextLength: Int? = null
    private var previous = Double.NaN
    private var next = Double.NaN
    private var input = Double.NaN

    fun copyFrom(other: WilderAverage) {
        history.copyFrom(other.history)
        previousLength = other.previousLength; nextLength = other.nextLength
        previous = other.previous; next = other.next; input = other.input
    }

    fun commit() {
        history.append(input)
        previous = next
        previousLength = nextLength
    }

    fun evaluate(value: Double, length: Int?, charge: (Int) -> Unit): Double {
        input = value
        val period = length ?: previousLength
        nextLength = period
        val hasValue = value.isFinite()
        next = when {
            period == null -> Double.NaN
            period == previousLength && previous.isFinite() -> if (hasValue) blend(previous, value, 1.0 / period) else previous
            else -> {
                val count = period - if (hasValue) 1 else 0
                if (history.size < count) Double.NaN
                else (history.tailSum(count, charge) + if (hasValue) value else 0.0) / period
            }
        }
        return if (length == null) Double.NaN else next
    }
}

private class BandsSite : Site() {
    private var mean = RollingSite()
    private var deviation = RollingSite()
    override fun checkpoint(): Site = copied(BandsSite()).also {
        it.mean = mean.checkpoint() as RollingSite
        it.deviation = deviation.checkpoint() as RollingSite
    }
    fun evaluate(bar: Int, source: Double, length: Int?, multiplier: Double, charge: (Int) -> Unit): List<Any?> {
        mean.advance(bar, charge); deviation.advance(bar, charge)
        val middle = mean.evaluate("ta.sma", source, length, true, charge)
        val width = multiplier * deviation.evaluate("ta.stdev", source, length, true, charge)
        return listOf(middle, middle + width, middle - width)
    }
}

private class MacdSite : Site() {
    private var fast = EmaSite()
    private var slow = EmaSite()
    private var signal = EmaSite()
    override fun checkpoint(): Site = copied(MacdSite()).also {
        it.fast = fast.checkpoint() as EmaSite; it.slow = slow.checkpoint() as EmaSite
        it.signal = signal.checkpoint() as EmaSite
    }
    fun evaluate(bar: Int, source: Double, fastLength: Int?, slowLength: Int?, signalLength: Int?, charge: (Int) -> Unit): List<Any?> {
        fast.advance(bar, charge); slow.advance(bar, charge); signal.advance(bar, charge)
        val macd = fast.evaluate(source, fastLength) - slow.evaluate(source, slowLength)
        val average = signal.evaluate(macd, signalLength)
        return listOf(macd, average, macd - average)
    }
}

private class VwmaSite : Site() {
    private var weighted = RollingSite()
    private var volumes = RollingSite()
    override fun checkpoint(): Site = copied(VwmaSite()).also {
        it.weighted = weighted.checkpoint() as RollingSite; it.volumes = volumes.checkpoint() as RollingSite
    }
    fun evaluate(bar: Int, source: Double, volume: Double, length: Int?, charge: (Int) -> Unit): Double {
        weighted.advance(bar, charge); volumes.advance(bar, charge)
        val numerator = weighted.evaluate("ta.sma", source * volume, length, true, charge)
        val denominator = volumes.evaluate("ta.sma", volume, length, true, charge)
        return if (denominator == 0.0) Double.NaN else numerator / denominator
    }
}

private class HmaSite : Site() {
    private var short = RollingSite()
    private var full = RollingSite()
    private var smooth = RollingSite()

    override fun checkpoint(): Site = copied(HmaSite()).also {
        it.short = short.checkpoint() as RollingSite
        it.full = full.checkpoint() as RollingSite
        it.smooth = smooth.checkpoint() as RollingSite
    }

    fun evaluate(bar: Int, source: Double, length: Int?, charge: (Int) -> Unit): Double {
        short.advance(bar, charge); full.advance(bar, charge); smooth.advance(bar, charge)
        val fast = short.evaluate("ta.wma", source, length?.let { maxOf(1, it / 2) }, true, charge)
        val slow = full.evaluate("ta.wma", source, length, true, charge)
        return smooth.evaluate("ta.wma", 2.0 * fast - slow, length?.let { roundUp(sqrt(it.toDouble())).toInt() }, true, charge)
    }
}

private class MoneyFlowSite : Site() {
    private var positive = RollingSite()
    private var negative = RollingSite()
    private var previous = Double.NaN
    private var pending = Double.NaN

    override fun checkpoint(): Site = copied(MoneyFlowSite()).also {
        it.positive = positive.checkpoint() as RollingSite
        it.negative = negative.checkpoint() as RollingSite
        it.previous = previous; it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) { previous = pending }

    fun evaluate(bar: Int, source: Double, volume: Double, length: Int?, charge: (Int) -> Unit): Double {
        positive.advance(bar, charge); negative.advance(bar, charge)
        pending = source
        val change = source - previous
        val flow = source * volume
        val up = positive.evaluate("math.sum", if (change <= 0.0) 0.0 else flow, length, true, charge)
        val down = negative.evaluate("math.sum", if (change >= 0.0) 0.0 else flow, length, true, charge)
        return 100.0 - 100.0 / (1.0 + up / down)
    }
}

private class SarSite : Site() {
    private data class Prices(val high: Double, val low: Double, val close: Double)
    private data class Trend(val rising: Boolean, val stop: Double, val extreme: Double, val acceleration: Double)
    private var previous: Prices? = null
    private var earlier: Prices? = null
    private var current: Prices? = null
    private var committed: Trend? = null
    private var pending: Trend? = null

    override fun checkpoint(): Site = copied(SarSite()).also {
        it.previous = previous; it.earlier = earlier; it.current = current
        it.committed = committed; it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) { earlier = previous; previous = current; committed = pending }

    fun evaluate(high: Double, low: Double, close: Double, start: Double, inc: Double, max: Double): Double {
        current = Prices(high, low, close)
        val prior = previous ?: return Double.NaN
        val base = committed ?: if (close > prior.close) Trend(true, prior.low, high, start)
            else Trend(false, prior.high, low, start)
        var rising = base.rising
        var extreme = base.extreme
        var acceleration = base.acceleration
        var stop = base.stop + acceleration * (extreme - base.stop)
        val reversal = if (rising) stop > low else stop < high
        if (reversal) {
            rising = !rising
            stop = if (rising) minOf(low, extreme) else maxOf(high, extreme)
            extreme = if (rising) high else low
            acceleration = start
        } else if (committed != null && (if (rising) high > extreme else low < extreme)) {
            extreme = if (rising) high else low
            acceleration = minOf(acceleration + inc, max)
        }
        stop = if (rising) minOf(stop, prior.low, earlier?.low ?: prior.low)
            else maxOf(stop, prior.high, earlier?.high ?: prior.high)
        pending = Trend(rising, stop, extreme, acceleration)
        return stop
    }
}

internal data class PinePivotValues(val levels: List<Any?>)

private class PivotLevelsSite : Site() {
    private data class Period(val open: Double, val high: Double, val low: Double, val close: Double)
    private var period: Period? = null
    private var pending: Period? = null
    private var static: PinePivotValues? = null
    private var pendingStatic: PinePivotValues? = null

    override fun checkpoint(): Site = copied(PivotLevelsSite()).also {
        it.period = period; it.pending = pending; it.static = static; it.pendingStatic = pendingStatic
    }

    override fun commit(charge: (Int) -> Unit) { period = pending; static = pendingStatic }

    fun evaluate(args: PineArgs, open: Double, high: Double, low: Double, close: Double): PinePivotValues {
        val type = args.text("type")
        if (type !in pivotTypes) args.error("不支持的枢轴点类型 $type")
        val developing = args.bool("developing")
        if (type == "Woodie" && developing) args.error("Woodie 不支持 developing=true")
        val previous = period
        val anchor = args.bool("anchor")
        val next = if (anchor || previous == null) Period(open, high, low, close)
            else Period(previous.open, maxOf(previous.high, high), minOf(previous.low, low), close)
        pending = next
        pendingStatic = if (anchor && previous != null) levels(type, previous, open) else static
        return if (developing) levels(type, next, open) else pendingStatic ?: missing
    }

    private fun levels(type: String, p: Period, open: Double): PinePivotValues {
        val h = p.high; val l = p.low; val c = p.close
        val range = h - l
        val central = (h + l + c) / 3.0
        val values = when (type) {
            "Traditional" -> listOf(central, 2 * central - l, 2 * central - h,
                central + range, central - range, 2 * central + h - 2 * l, 2 * central - 2 * h + l,
                3 * central + h - 3 * l, 3 * central - 3 * h + l, 4 * central + h - 4 * l, 4 * central - 4 * h + l)
            "Fibonacci" -> listOf(central, central + .382 * range, central - .382 * range,
                central + .618 * range, central - .618 * range, central + range, central - range)
            "Classic" -> listOf(central, 2 * central - l, 2 * central - h, central + range, central - range,
                central + 2 * range, central - 2 * range, central + 3 * range, central - 3 * range)
            "Woodie" -> {
                val center = (h + l + 2 * open) / 4.0
                val r3 = h + 2 * (center - l); val s3 = l - 2 * (h - center)
                listOf(center, 2 * center - l, 2 * center - h, center + range, center - range, r3, s3, r3 + range, s3 - range)
            }
            "DM" -> {
                val base = h + l + c + when { c > p.open -> h; c < p.open -> l; else -> c }
                listOf(base / 4.0, base / 2.0 - l, base / 2.0 - h)
            }
            else -> {
                val width = 1.1 * range
                val r5 = (h * c / l).finiteOrNa()
                listOf(central, c + width / 12, c - width / 12, c + width / 6, c - width / 6,
                    c + width / 4, c - width / 4, c + width / 2, c - width / 2, r5, 2 * c - r5)
            }
        }
        return PinePivotValues(values + missing.levels.take(11 - values.size))
    }

    private companion object {
        val pivotTypes = setOf("Traditional", "Fibonacci", "Classic", "Woodie", "DM", "Camarilla")
        val missing = PinePivotValues(List(11) { null })
    }
}

private class StochSite : Site() {
    private var highest = ExtremeSite(true)
    private var lowest = ExtremeSite(false)
    private var completed = 0
    private var pendingValid = false
    override fun checkpoint(): Site = copied(StochSite()).also {
        it.highest = highest.checkpoint() as ExtremeSite; it.lowest = lowest.checkpoint() as ExtremeSite
        it.completed = completed; it.pendingValid = pendingValid
    }
    override fun commit(charge: (Int) -> Unit) { if (pendingValid) completed++ }
    fun evaluate(bar: Int, source: Double, peak: Double, valley: Double, period: Int?, charge: (Int) -> Unit): Double {
        highest.advance(bar, charge); lowest.advance(bar, charge)
        val top = highest.evaluate(peak, period, charge); val bottom = lowest.evaluate(valley, period, charge)
        pendingValid = peak.isFinite() && valley.isFinite()
        if (period == null || completed + (if (pendingValid) 1 else 0) < period || !source.isFinite() || !top.isFinite() || !bottom.isFinite() || top == bottom)
            return Double.NaN
        return 100.0 * (source - bottom) / (top - bottom)
    }
}

private class FixNanSite : Site() {
    private var previous: Any? = null
    private var pending: Any? = null
    override fun checkpoint(): Site = copied(FixNanSite()).also { it.previous = previous; it.pending = pending }
    override fun commit(charge: (Int) -> Unit) { previous = pending }
    fun evaluate(value: Any?, line: Int): Any? {
        if (!isMissing(value) && value !is Double && value !is PineColor) throw PineException("fixnan 只支持数值或颜色", line)
        pending = if (isMissing(value)) previous else value
        return pending
    }
}

private class DmiSite : Site() {
    private val range = WilderAverage()
    private val positive = WilderAverage()
    private val negative = WilderAverage()
    private val adx = WilderAverage()
    private var previousHigh = Double.NaN
    private var previousLow = Double.NaN
    private var pendingHigh = Double.NaN
    private var pendingLow = Double.NaN
    private var previousPlus = Double.NaN
    private var previousMinus = Double.NaN
    private var pendingPlus = Double.NaN
    private var pendingMinus = Double.NaN
    override fun checkpoint(): Site = copied(DmiSite()).also {
        it.range.copyFrom(range); it.positive.copyFrom(positive); it.negative.copyFrom(negative); it.adx.copyFrom(adx)
        it.previousHigh = previousHigh; it.previousLow = previousLow; it.pendingHigh = pendingHigh; it.pendingLow = pendingLow
        it.previousPlus = previousPlus; it.previousMinus = previousMinus; it.pendingPlus = pendingPlus; it.pendingMinus = pendingMinus
    }
    override fun commit(charge: (Int) -> Unit) {
        range.commit(); positive.commit(); negative.commit(); adx.commit()
        previousHigh = pendingHigh; previousLow = pendingLow; previousPlus = pendingPlus; previousMinus = pendingMinus
    }
    fun evaluate(high: Double, low: Double, trueRange: Double, length: Int?, smooth: Int?, charge: (Int) -> Unit): List<Any?> {
        val up = high - previousHigh
        val down = previousLow - low
        pendingHigh = high; pendingLow = low
        val plusDm = if (!up.isFinite()) Double.NaN else if (up > down && up > 0) up else 0.0
        val minusDm = if (!down.isFinite()) Double.NaN else if (down > up && down > 0) down else 0.0
        val tr = range.evaluate(trueRange, length, charge)
        val plusRaw = 100.0 * positive.evaluate(plusDm, length, charge) / tr
        val minusRaw = 100.0 * negative.evaluate(minusDm, length, charge) / tr
        pendingPlus = if (plusRaw.isFinite()) plusRaw else previousPlus
        pendingMinus = if (minusRaw.isFinite()) minusRaw else previousMinus
        val sum = pendingPlus + pendingMinus
        val ratio = abs(pendingPlus - pendingMinus) / if (sum == 0.0) 1.0 else sum
        return listOf(pendingPlus, pendingMinus, 100.0 * adx.evaluate(ratio, smooth, charge))
    }
}

private data class VwapState(val active: Boolean = false, val weight: Double = 0.0, val mean: Double = 0.0, val m2: Double = 0.0)
private class VwapSite : Site() {
    private var previous = VwapState()
    private var pending = VwapState()
    override fun checkpoint(): Site = copied(VwapSite()).also { it.previous = previous; it.pending = pending }
    override fun commit(charge: (Int) -> Unit) { previous = pending }
    fun evaluate(source: Double, volume: Double, anchor: Boolean, anchorRequired: Boolean, multiplier: Double): List<Any?> {
        val base = if (anchor) VwapState(active = true) else if (!anchorRequired && !previous.active) VwapState(active = true) else previous
        pending = base
        if (!base.active) return listOf(Double.NaN, Double.NaN, Double.NaN)
        if (source.isFinite() && volume.isFinite() && volume > 0.0) {
            val weight = base.weight + volume
            val delta = source - base.mean
            val mean = base.mean + delta * volume / weight
            pending = VwapState(true, weight, mean, base.m2 + volume * delta * (source - mean))
        }
        if (pending.weight <= 0.0) return listOf(Double.NaN, Double.NaN, Double.NaN)
        val width = sqrt(maxOf(0.0, pending.m2 / pending.weight)) * multiplier
        return listOf(pending.mean, pending.mean + width, pending.mean - width)
    }
}

private class SupertrendSite : Site() {
    private val atr = WilderAverage()
    private var previousClose = Double.NaN
    private var previousUpper = Double.NaN
    private var previousLower = Double.NaN
    private var previousTrend = Double.NaN
    private var previousAtr = Double.NaN
    private var nextClose = Double.NaN
    private var nextUpper = Double.NaN
    private var nextLower = Double.NaN
    private var nextTrend = Double.NaN
    private var nextAtr = Double.NaN
    override fun checkpoint(): Site = copied(SupertrendSite()).also {
        it.atr.copyFrom(atr)
        it.previousClose = previousClose; it.previousUpper = previousUpper; it.previousLower = previousLower
        it.previousTrend = previousTrend; it.previousAtr = previousAtr
        it.nextClose = nextClose; it.nextUpper = nextUpper; it.nextLower = nextLower
        it.nextTrend = nextTrend; it.nextAtr = nextAtr
    }
    override fun commit(charge: (Int) -> Unit) {
        atr.commit(); previousClose = nextClose; previousUpper = nextUpper; previousLower = nextLower
        previousTrend = nextTrend; previousAtr = nextAtr
    }
    fun evaluate(factor: Double, period: Int?, range: Double, high: Double, low: Double, close: Double, charge: (Int) -> Unit): List<Any?> {
        val currentAtr = atr.evaluate(range, period, charge)
        val middle = (high + low) / 2.0
        val basicUpper = middle + factor * currentAtr
        val basicLower = middle - factor * currentAtr
        val prevUpper = if (previousUpper.isFinite()) previousUpper else 0.0
        val prevLower = if (previousLower.isFinite()) previousLower else 0.0
        val upper = if (basicUpper < prevUpper || previousClose > prevUpper) basicUpper else prevUpper
        val lower = if (basicLower > prevLower || previousClose < prevLower) basicLower else prevLower
        val direction = when {
            previousAtr.isNaN() -> 1.0
            previousTrend == prevUpper -> if (close > upper) -1.0 else 1.0
            else -> if (close < lower) 1.0 else -1.0
        }
        val trend = if (currentAtr.isNaN()) Double.NaN else if (direction < 0) lower else upper
        nextClose = close; nextUpper = if (currentAtr.isNaN()) Double.NaN else upper
        nextLower = if (currentAtr.isNaN()) Double.NaN else lower; nextTrend = trend; nextAtr = currentAtr
        return listOf(trend, direction)
    }
}

private class PivotSite(private val highest: Boolean) : Site() {
    private val values = DoubleArray(MAX_PERIOD * 2 + 1) { Double.NaN }
    private val stamps = IntArray(values.size) { -1 }
    override fun checkpoint(): Site = copied(PivotSite(highest)).also {
        values.copyInto(it.values); stamps.copyInto(it.stamps)
    }
    fun evaluate(bar: Int, source: Double, left: Int?, right: Int?, charge: (Int) -> Unit): Double {
        val slot = bar % values.size
        stamps[slot] = bar; values[slot] = source
        if (left == null || right == null || bar < left + right) return Double.NaN
        val pivotBar = bar - right
        val candidate = values[pivotBar % values.size]
        if (stamps[pivotBar % values.size] != pivotBar || !candidate.isFinite()) return Double.NaN
        charge(left + right + 1)
        for (i in pivotBar - left..bar) {
            if (i == pivotBar) continue
            val index = i % values.size
            if (stamps[index] != i || !values[index].isFinite()) return Double.NaN
            val other = values[index]
            // Ties to the right are newer and therefore supersede this pivot.
            if (if (highest) other > candidate || i > pivotBar && other == candidate
                else other < candidate || i > pivotBar && other == candidate) return Double.NaN
        }
        return candidate
    }
}

private class ValueWhenSite : Site() {
    private val events = mutableListOf<Any?>()
    private var pending = false
    private var value: Any? = null
    override fun checkpoint(): Site = copied(ValueWhenSite()).also {
        it.events.addAll(events); it.pending = pending; it.value = value
    }
    override fun commit(charge: (Int) -> Unit) {
        if (!pending) return
        charge(minOf(events.size + 1, MAX_PERIOD + 1))
        events.add(0, value)
        if (events.size > MAX_PERIOD + 1) events.removeAt(events.lastIndex)
    }
    fun evaluate(condition: Boolean, source: Any?, occurrence: Int, charge: (Int) -> Unit): Any? {
        pending = condition; value = source; charge(1)
        if (condition && occurrence == 0) return source
        val index = occurrence - if (condition) 1 else 0
        return events.getOrNull(index) ?: if (source is Boolean) false else null
    }
}

private fun blend(previous: Double, current: Double, alpha: Double) = alpha * current + (1 - alpha) * previous

/** A monotone deque of committed candidates for every supported lookback length. */
private class ExtremeSite(private val highest: Boolean, private val offset: Boolean = false) : Site() {
    private val values = DoubleArray(MAX_PERIOD)
    private val bars = IntArray(MAX_PERIOD)
    private var start = 0
    private var size = 0
    private var pending = Double.NaN

    override fun checkpoint(): Site = copied(ExtremeSite(highest, offset)).also {
        values.copyInto(it.values); bars.copyInto(it.bars)
        it.start = start; it.size = size; it.pending = pending
    }

    override fun commit(charge: (Int) -> Unit) {
        if (!pending.isFinite()) return
        val cutoff = bar - MAX_PERIOD + 1
        while (size > 0 && bars[start] < cutoff) {
            charge(1)
            start = slot(1)
            size--
        }
        while (size > 0) {
            charge(1)
            if (better(values[slot(size - 1)], pending)) break
            size--
        }
        val next = slot(size)
        bars[next] = bar
        values[next] = pending
        size++
    }

    fun evaluate(source: Double, period: Int?, charge: (Int) -> Unit): Double {
        pending = source
        if (period == null) return Double.NaN
        val cutoff = bar - period + 1
        var low = 0
        var high = size
        if (size > 0 && bars[start] < cutoff) {
            while (low < high) {
                charge(1)
                val middle = (low + high) / 2
                if (bars[slot(middle)] < cutoff) low = middle + 1 else high = middle
            }
        }
        val candidate = slot(low)
        if (low == size || source.isFinite() && !better(values[candidate], source)) {
            return if (offset && source.isFinite()) 0.0 else source.finiteOrNa()
        }
        return if (offset) (bars[candidate] - bar).toDouble() else values[candidate]
    }

    private fun slot(index: Int) = (start + index) % MAX_PERIOD

    private fun better(first: Double, second: Double): Boolean {
        // Offset functions break equal-price ties in favor of the newest bar.
        if (offset) return if (highest) first > second else first < second
        val comparison = first.compareTo(second)
        return if (highest) comparison > 0 else comparison < 0
    }
}

private fun Double.finiteOrNa(): Double = if (isFinite()) this else Double.NaN

private class LagSite(private val maximum: Int) : Site() {
    constructor() : this(MAX_PERIOD)

    private val history = arrayOfNulls<Any>(maximum + 1)
    private val stamps = IntArray(history.size)

    override fun checkpoint(): LagSite = copied(LagSite(maximum)).also {
        history.copyInto(it.history); stamps.copyInto(it.stamps)
    }

    fun put(bar: Int, value: Any?) {
        val index = bar % history.size
        stamps[index] = bar
        history[index] = value
    }

    operator fun get(bar: Int): Any? {
        if (bar < 0) return null
        val index = bar % history.size
        return if (stamps[index] == bar) history[index] else null
    }
}

private class RegressionSite(private val history: LagSite) : Site() {
    constructor() : this(LagSite(MAX_PINE_HISTORY))

    private var windowBar = -2
    private var windowLength = 0
    private var rebaseBar = 0
    private var anchor = 0.0
    private var sum = 0.0
    private var weighted = 0.0
    private var missing = 0

    override fun checkpoint(): Site = copied(RegressionSite(history.checkpoint())).also {
        it.windowBar = windowBar
        it.windowLength = windowLength
        it.rebaseBar = rebaseBar
        it.anchor = anchor
        it.sum = sum
        it.weighted = weighted
        it.missing = missing
    }

    fun evaluate(bar: Int, source: Double, length: Int?, offset: Double, charge: (Int) -> Unit): Double {
        val previous = history[if (bar == windowBar) bar else bar - (length ?: 1)] as? Double ?: Double.NaN
        history.put(bar, source)
        if (length == null || length < 2 || bar < length - 1) {
            windowLength = 0
            return Double.NaN
        }
        if (length != windowLength || bar !in windowBar..windowBar + 1 || bar - rebaseBar >= MAX_PERIOD ||
            !sum.isFinite() || !weighted.isFinite()) {
            // A fresh origin also bounds floating-point drift for long-running feeds.
            anchor = if (source.isFinite()) source else 0.0
            sum = 0.0
            weighted = 0.0
            missing = 0
            charge(length)
            for (index in 0 until length) {
                val value = history[bar - length + 1 + index] as? Double ?: Double.NaN
                if (!value.isFinite()) missing++ else {
                    val delta = value - anchor
                    sum += delta
                    weighted += index * delta
                }
            }
            rebaseBar = bar
        } else {
            val outgoing = if (previous.isFinite()) previous - anchor else 0.0
            val incoming = if (source.isFinite()) source - anchor else 0.0
            if (!previous.isFinite()) missing--
            if (!source.isFinite()) missing++
            if (bar == windowBar) weighted -= (length - 1) * outgoing else weighted -= sum - outgoing
            weighted += (length - 1) * incoming
            sum += incoming - outgoing
        }
        windowBar = bar
        windowLength = length
        if (missing != 0 || !offset.isFinite()) return Double.NaN
        val meanX = (length - 1) / 2.0
        val varianceX = length * (length.toDouble() * length - 1.0) / 12.0
        val slope = (weighted - meanX * sum) / varianceX
        return (anchor + sum / length + slope * (meanX - offset)).finiteOrNa()
    }
}

private class CrossSite : Site() {
    private var previousBar = -2
    private var previousA = Double.NaN
    private var previousB = Double.NaN
    private var pendingA = Double.NaN
    private var pendingB = Double.NaN

    override fun checkpoint(): Site = copied(CrossSite()).also {
        it.previousBar = previousBar; it.previousA = previousA; it.previousB = previousB
        it.pendingA = pendingA; it.pendingB = pendingB
    }

    override fun commit(charge: (Int) -> Unit) {
        previousBar = bar
        previousA = pendingA
        previousB = pendingB
    }

    fun evaluate(name: String, a: Double, b: Double): Boolean {
        pendingA = a.finiteOrNa()
        pendingB = b.finiteOrNa()
        if (bar - previousBar != 1) return false
        val over = pendingA > pendingB && previousA <= previousB
        val under = pendingA < pendingB && previousA >= previousB
        return when (name) {
            "ta.crossover" -> over
            "ta.crossunder" -> under
            else -> over || under
        }
    }
}

private class BarsSinceSite : Site() {
    private var previous = -1
    private var pending = -1

    override fun checkpoint(): Site = copied(BarsSinceSite()).also { it.previous = previous; it.pending = pending }

    override fun commit(charge: (Int) -> Unit) { previous = pending }

    fun evaluate(condition: Boolean): Double {
        pending = if (condition) bar else previous
        return if (pending >= 0) (bar - pending).toDouble() else Double.NaN
    }
}

private class CumSite : Site() {
    private var previous = 0.0
    private var pending = 0.0

    override fun checkpoint(): Site = copied(CumSite()).also { it.previous = previous; it.pending = pending }

    override fun commit(charge: (Int) -> Unit) { previous = pending }

    fun evaluate(source: Double): Double {
        pending = if (source.isFinite()) previous + source else previous
        return if (source.isFinite()) pending else Double.NaN
    }
}

private fun roundUp(number: Double): Double {
    val lower = floor(number)
    return if (number - lower >= 0.5) lower + 1.0 else lower
}

private fun aggregate(name: String, args: PineArgs, charge: (Int) -> Unit): Double {
    var result = args.number("number0")
    var count = 1
    charge(aggregateParameters.size - 1)
    for (i in 1 until aggregateParameters.size) {
        val parameter = aggregateParameters[i]
        if (!args.has(parameter)) continue
        val value = args.number(parameter)
        result = when (name) {
            "math.min" -> minOf(result, value)
            "math.max" -> maxOf(result, value)
            else -> result + value
        }
        count++
    }
    return if (name == "math.avg") result / count else result
}

private fun replaceNa(args: PineArgs): Any? {
    val source = args["source"]
    val replacement = args["replacement"]
    fun type(value: Any?): Int = when {
        isMissing(value) -> 0
        value is Double -> 1
        value is Boolean -> 2
        value is PineColor -> 3
        else -> -1
    }
    val sourceType = type(source)
    val replacementType = type(replacement)
    if (sourceType < 0 || replacementType < 0 || (sourceType != 0 && replacementType != 0 && sourceType != replacementType)) {
        args.error("nz() 仅支持类型相同的数值、布尔值或颜色")
    }
    // A missing value has no type in this runtime, so the omitted replacement is numeric zero.
    return if (sourceType != 0) source else if (args.has("replacement")) replacement else 0.0
}

private fun component(args: PineArgs, name: String): Int? {
    val value = args.number(name)
    if (value.isNaN()) return null
    if (value !in 0.0..255.0) args.error("参数 $name 必须在 0–255 之间")
    return roundUp(value).toInt()
}

private fun alpha(args: PineArgs, default: Double): Int? {
    val transparency = args.number("transp", default)
    if (transparency.isNaN()) return null
    if (transparency !in 0.0..100.0) args.error("参数 transp 必须在 0–100 之间")
    return roundUp((100.0 - transparency) * 255.0 / 100.0).toInt()
}

private val decimalFormat = Regex("[#0]{1,12}(?:\\.[#0]{1,16})?%?")
private val numberText = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

/** Locale-independent masks with `#`, `0`, a decimal point and optional trailing `%`. */
private fun stringify(args: PineArgs, charge: (Int) -> Unit, minimumTick: Double, tickDecimals: Int): String {
    val format = args.text("format")
    charge(format.length)
    if (format.isNotEmpty() && format != "percent" && format != "volume" && format != "mintick" && (format.length > 30 || !decimalFormat.matches(format))) {
        args.error("str.tostring() 不支持该格式；可使用 0.00、#.##%、format.percent 或 format.volume")
    }
    val value = args["value"]
    return when {
        isMissing(value) -> "NaN"
        value is String -> value
        value is Boolean -> value.toString()
        value is PineEnumValue -> value.title
        value !is Double -> args.error("str.tostring() 仅支持数值、布尔值或字符串")
        format.isEmpty() -> formatDecimal(value, 0, 8, 1)
        format == "mintick" -> {
            if (!minimumTick.isFinite() || minimumTick <= 0) args.error("品种最小变动价位无效")
            formatDecimal(roundUp(value / minimumTick) * minimumTick, tickDecimals, tickDecimals, 1)
        }
        format == "percent" -> formatDecimal(value, 2, 2, 1) + "%"
        format == "volume" -> {
            val magnitude = abs(value)
            when {
                magnitude >= 1e12 -> formatDecimal(value / 1e12, 0, 2, 1) + "T"
                magnitude >= 1e9 -> formatDecimal(value / 1e9, 0, 2, 1) + "B"
                magnitude >= 1e6 -> formatDecimal(value / 1e6, 0, 2, 1) + "M"
                magnitude >= 1e3 -> formatDecimal(value / 1e3, 0, 2, 1) + "K"
                else -> formatDecimal(value, 0, 2, 1)
            }
        }
        else -> {
            val percent = format.endsWith('%')
            val mask = format.removeSuffix("%")
            val whole = mask.substringBefore('.')
            val fraction = mask.substringAfter('.', "")
            val digits = fraction.lastIndexOf('0') + 1
            formatDecimal(if (percent) value * 100.0 else value, digits, fraction.length, whole.count { it == '0' }) +
                if (percent) "%" else ""
        }
    }
}

internal fun formatDecimal(value: Double, minimum: Int, maximum: Int, wholeDigits: Int): String {
    val scale = 10.0.pow(maximum).toLong()
    val scaled = roundUp(abs(value) * scale)
    // Preserve large values rather than overflowing the integer used for the decimal mask.
    if (!scaled.isFinite() || scaled >= Long.MAX_VALUE.toDouble()) return value.toString()
    val digits = scaled.toLong()
    val prefix = if (value < 0 && digits != 0L) "-" else ""
    val whole = (digits / scale).toString().padStart(wholeDigits, '0')
    if (maximum == 0) return prefix + whole
    val fraction = (digits % scale).toString().padStart(maximum, '0').trimEnd('0').padEnd(minimum, '0')
    return if (fraction.isEmpty()) prefix + whole else "$prefix$whole.$fraction"
}
