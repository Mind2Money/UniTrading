package com.unitrading.chart.pine

internal data class PineTaProbe(val api: String, val setup: String, val values: List<String>) {
    fun source(request: Boolean = false, includeMissing: Boolean = true): String = buildString {
        appendLine("//@version=6")
        appendLine("indicator(\"TA parity\")")
        val calculation = listOf(probeInputs(includeMissing), setup).filter { it.isNotBlank() }.joinToString("\n")
        val output = values.mapIndexed { index, value ->
            if (request) "result$index" else value
        }
        if (request) {
            appendLine("evaluate() =>")
            calculation.lineSequence().forEach { appendLine("    $it") }
            appendLine("    " + if (values.size == 1) values.single() else values.joinToString(", ", "[", "]"))
            val destination = if (values.size == 1) output.single() else output.joinToString(", ", "[", "]")
            appendLine("$destination = request.security(syminfo.tickerid, \"5\", evaluate(), gaps=barmerge.gaps_on)")
        } else appendLine(calculation)
        for ((index, value) in output.withIndex()) appendLine("plot($value, \"$index\")")
    }
}

private fun function(name: String, vararg values: String) = PineTaProbe("ta.$name()", "", values.toList())
private fun tuple(name: String, setup: String, vararg values: String) =
    PineTaProbe("ta.$name()", setup.trimIndent(), values.toList())
private fun variable(name: String) = PineTaProbe("ta.$name", "", listOf("ta.$name"))

private val pineTaProbeInputs = """
    var int firstIndex = bar_index
    n = bar_index - firstIndex
    x = n % 13 == 4 or n % 13 == 5 ? na : close
    y = n % 17 == 7 ? na : open
    lens = n % 2 == 0 ? 5 : 7
    flag = n % 4 == 2
    anchor = n % 9 == 2
    integers = n % 13 == 4 ? int(na) : n % 7 - 3
""".trimIndent()

private fun probeInputs(includeMissing: Boolean): String = if (includeMissing) pineTaProbeInputs else pineTaProbeInputs
    .replace("n % 13 == 4 or n % 13 == 5 ? na : close", "close")
    .replace("n % 17 == 7 ? na : open", "open")
    .replace("n % 13 == 4 ? int(na) : n % 7 - 3", "n % 7 - 3")

internal val pineTaProbes = listOf(
    function("alma", "ta.alma(x, lens, 0.73, 4.0)", "ta.alma(x, 6, 0.73, 4.0, true)"),
    function("atr", "ta.atr(5)"),
    function("barssince", "ta.barssince(flag)"),
    tuple("bb", "[middle, upper, lower] = ta.bb(x, lens, 1.5)", "middle", "upper", "lower"),
    function("bbw", "ta.bbw(x, lens, 1.5)"),
    function("cci", "ta.cci(x, lens)"),
    function("change", "ta.change(x)", "ta.change(n, 2)", "ta.change(flag) ? 1 : 0"),
    function("cmo", "ta.cmo(x, lens)"),
    function("cog", "ta.cog(x, lens)"),
    function("correlation", "ta.correlation(x, y, lens)"),
    function("cross", "ta.cross(x, y) ? 1 : 0"),
    function("crossover", "ta.crossover(x, y) ? 1 : 0"),
    function("crossunder", "ta.crossunder(x, y) ? 1 : 0"),
    function("cum", "ta.cum(x)"),
    function("dev", "ta.dev(x, lens)"),
    tuple("dmi", "[plus, minus, adx] = ta.dmi(5, 4)", "plus", "minus", "adx"),
    function("ema", "ta.ema(x, 5)"),
    function("falling", "ta.falling(x, lens) ? 1 : 0"),
    function("highest", "ta.highest(x, lens)", "ta.highest(length = 5)"),
    function("highestbars", "ta.highestbars(x, lens)", "ta.highestbars(5)"),
    function("hma", "ta.hma(x, 9)"),
    tuple("kc", """
        [middle, upper, lower] = ta.kc(series = x, length = 5, mult = 1.5)
        [_, rawUpper, rawLower] = ta.kc(x, 5, 1.5, false)
        """, "middle", "upper", "lower", "rawUpper", "rawLower"),
    function("kcw", "ta.kcw(x, 5, 1.5, false)", "ta.kcw(x, 5, 1.5)"),
    function("linreg", "ta.linreg(x, lens, 2)"),
    function("lowest", "ta.lowest(x, lens)", "ta.lowest(length = 5)"),
    function("lowestbars", "ta.lowestbars(x, lens)", "ta.lowestbars(5)"),
    tuple("macd", "[macd, signal, hist] = ta.macd(x, 3, 7, 4)", "macd", "signal", "hist"),
    function("max", "ta.max(x)"),
    function("median", "ta.median(x, 4)", "ta.median(integers, 4)"),
    function("mfi", "ta.mfi(series = x, length = lens)"),
    function("min", "ta.min(x)"),
    function("mode", "ta.mode(x, lens)", "ta.mode(integers, 6)"),
    function("mom", "ta.mom(x, lens)"),
    function("percentile_linear_interpolation", "ta.percentile_linear_interpolation(x, lens, 37.0)"),
    function("percentile_nearest_rank", "ta.percentile_nearest_rank(x, lens, 37.0)"),
    function("percentrank", "ta.percentrank(x, lens)"),
    PineTaProbe("ta.pivot_point_levels()", "levels = ta.pivot_point_levels(\"Traditional\", anchor)",
        List(11) { "array.get(levels, $it)" }),
    function("pivothigh", "ta.pivothigh(x, 2.0, 2.0)", "ta.pivothigh(2, 2)"),
    function("pivotlow", "ta.pivotlow(x, 2, 2)", "ta.pivotlow(leftbars = 2, rightbars = 2)"),
    function("range", "ta.range(x, lens)", "ta.range(integers, 4)"),
    function("rci", "ta.rci(x, 5)"),
    function("rising", "ta.rising(x, lens) ? 1 : 0"),
    function("rma", "ta.rma(x, 5)"),
    function("roc", "ta.roc(x, lens)"),
    function("rsi", "ta.rsi(x, 5)"),
    function("sar", "ta.sar(0.02, 0.02, 0.2)"),
    function("sma", "ta.sma(x, lens)"),
    function("stdev", "ta.stdev(x, lens)", "ta.stdev(x, lens, false)"),
    function("stoch", "ta.stoch(source = x, high = high, low = low, length = lens)"),
    tuple("supertrend", "[trend, direction] = ta.supertrend(2.0, 5)", "trend", "direction"),
    function("swma", "ta.swma(x)"),
    function("tr", "ta.tr(false)", "ta.tr(handle_na = true)"),
    function("tsi", "ta.tsi(x, 3, 5)"),
    function("valuewhen", "ta.valuewhen(flag, x, 1)", "ta.valuewhen(flag, n, 0)",
        "ta.valuewhen(flag, n % 8 == 2, 1) ? 1 : 0", "color.r(ta.valuewhen(flag, color.rgb(n % 255, 5, 0), 1))"),
    function("variance", "ta.variance(x, lens)", "ta.variance(x, lens, n % 3 != 0)"),
    tuple("vwap", "[value, upper, lower] = ta.vwap(x, anchor, 1.5)",
        "ta.vwap(x)", "ta.vwap(x, anchor)", "value", "upper", "lower"),
    function("vwma", "ta.vwma(x, lens)"),
    function("wma", "ta.wma(x, lens)"),
    function("wpr", "ta.wpr(lens)"),
    variable("accdist"), variable("iii"), variable("nvi"), variable("obv"), variable("pvi"), variable("pvt"),
    variable("tr"), variable("vwap"), variable("wad"), variable("wvad"),
)

/** Each column is attributed to one declaration. Optional forms stay with their declaration. */
internal fun PineTaProbe.declarationColumns(): Map<String, List<Int>> = when (api) {
    "ta.change()" -> mapOf("result:float" to listOf(0), "result:int" to listOf(1), "result:bool" to listOf(2))
    "ta.median()", "ta.mode()", "ta.range()" -> mapOf("result:float" to listOf(0), "result:int" to listOf(1))
    "ta.highest()", "ta.highestbars()", "ta.lowest()", "ta.lowestbars()" -> mapOf("arity:2" to listOf(0), "arity:1" to listOf(1))
    "ta.pivothigh()", "ta.pivotlow()" -> mapOf("arity:3" to listOf(0), "arity:2" to listOf(1))
    "ta.valuewhen()" -> mapOf("result:float" to listOf(0), "result:int" to listOf(1),
        "result:bool" to listOf(2), "result:color" to listOf(3))
    "ta.vwap()" -> mapOf("arity:2" to listOf(0, 1), "arity:3" to listOf(2, 3, 4))
    else -> mapOf("single" to values.indices.toList())
}

internal const val TV_TA_LOG_PREFIX = "UTTA1"
private const val TV_TA_SAMPLE_COUNT = 160

/** The same call catalogue produces the TradingView log exporters and the app-side tests. */
internal fun pineTaTradingViewProbe(
    weekly: Boolean, includeMissing: Boolean = true, batch: PineTaBatch? = null,
): String = buildString {
    val probes = batch?.probes ?: pineTaProbes
    appendLine("//@version=6")
    val count = if (weekly) TV_TA_SAMPLE_COUNT * 7 else TV_TA_SAMPLE_COUNT
    val suffix = if (batch == null) "" else " ${batch.id}"
    appendLine("indicator(\"UniTrading TA 69 parity$suffix\", calc_bars_count=$count, precision=16)")
    if (!weekly && batch == null) appendLine("liveTicks = input.bool(false, \"Include open-bar updates\")")
    val fields = listOf("n", "time", "time_close", "open", "high", "low", "close", "volume")
    val aliases = mutableListOf<String>()
    for ((caseIndex, probe) in probes.withIndex()) {
        appendLine("probe$caseIndex() =>")
        val names = (probeInputs(includeMissing) + "\n" + probe.setup).lineSequence().filter { it.isNotBlank() }
        names.forEach { appendLine("    $it") }
        appendLine("    " + if (probe.values.size == 1) probe.values.single() else probe.values.joinToString(", ", "[", "]"))
        aliases += probe.values.indices.map { "p${caseIndex}_$it" }
    }
    appendLine(if (weekly) "measure() =>" else "var int firstIndex = bar_index")
    val indent = if (weekly) "    " else ""
    if (weekly) appendLine("    var int firstIndex = bar_index")
    appendLine("${indent}n = bar_index - firstIndex")
    var from = 0
    for ((index, probe) in probes.withIndex()) {
        val names = aliases.subList(from, from + probe.values.size)
        val destination = if (names.size == 1) names.single() else names.joinToString(", ", "[", "]")
        appendLine("$indent$destination = probe$index()")
        from += names.size
    }
    var columns = fields + aliases
    check(columns.size <= 127)
    if (weekly) {
        val tuple = columns.joinToString(", ", "[", "]")
        appendLine("    $tuple")
        columns = fields.indices.map { "sample$it" } + aliases
        val received = columns.joinToString(", ", "[", "]")
        appendLine("$received = request.security(syminfo.tickerid, \"1W\", measure(), gaps=barmerge.gaps_on, calc_bars_count=$TV_TA_SAMPLE_COUNT)")
    }
    val kind = (if (weekly) "weekly" else "daily") + if (includeMissing) "" else "-clean"
    val live = if (weekly || batch != null) "barstate.isconfirmed" else "barstate.isconfirmed or liveTicks"
    appendLine("if not na(${columns[1]}) and ($live)")
    if (batch != null) {
        appendLine("""    string row = "$TV_TA_BATCH_PREFIX|$kind|${batch.id}|" + syminfo.tickerid + "|" + timeframe.period + "|C"""")
    } else appendLine("    string row = \"$TV_TA_LOG_PREFIX|$kind\" + (barstate.isconfirmed ? \"|C\" : \"|U\")")
    for ((index, name) in columns.withIndex()) {
        val format = if (index < 3) "\"0\"" else "\"0.################\""
        appendLine("    row += \"|\" + str.tostring($name, $format)")
    }
    appendLine("    log.info(row)")
    appendLine("plot(close, display=display.none)")
}
