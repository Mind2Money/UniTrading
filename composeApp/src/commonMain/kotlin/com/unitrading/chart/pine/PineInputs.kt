package com.unitrading.chart.pine

internal const val MAX_PINE_INPUTS = 160
internal const val PINE_CALCULATED_BARS_INPUT = "indicator.calc_bars_count"
internal const val pineCalculationTitle = "Bars to calculate"
internal const val pineCalculationHelp = "Historical bars used for the first calculation. Set to 0 for the default. Regular indicators can use up to 20,000 bars when available."
internal enum class PineInputKind { INT, FLOAT, BOOL, COLOR, ENUM, TIMEFRAME, SESSION, STRING, TEXT_AREA, SOURCE }
internal val pineSourceOptions = listOf("open", "high", "low", "close", "hl2", "hlc3", "ohlc4", "hlcc4")

/** Only statically identifiable scalar inputs are exposed; the source remains authoritative. */
internal data class PineInputSpec(
    val key: String, val callId: Int, val title: String, val kind: PineInputKind, val defaultValue: String,
    val min: Double? = null, val max: Double? = null, val step: Double? = null, val line: Int,
    val enumOptions: List<PineEnumValue> = emptyList(),
    val stringOptions: List<String> = emptyList(),
    val tooltip: String = "",
    val group: String = "",
    val inline: String = "",
    val showTitle: Boolean = true,
    val numericOptions: List<Double> = emptyList(),
) {
    fun parse(text: String): Any? = when (kind) {
        PineInputKind.BOOL -> when (text.trim()) { "true" -> true; "false" -> false; else -> null }
        PineInputKind.INT, PineInputKind.FLOAT -> text.trim().toDoubleOrNull()?.takeIf {
            it.isFinite() && (kind != PineInputKind.INT || it % 1.0 == 0.0) &&
                (min == null || it >= min) && (max == null || it <= max) &&
                (numericOptions.isEmpty() || it in numericOptions)
        }
        PineInputKind.COLOR -> parsePineInputColor(text)
        PineInputKind.ENUM -> enumOptions.firstOrNull { "${it.typeName}.${it.member}" == text }
        PineInputKind.TIMEFRAME -> text.trim().takeIf {
            (it.isEmpty() || pineParseResolution(it) != null) && (stringOptions.isEmpty() || it in stringOptions)
        }
        PineInputKind.SESSION -> text.trim().takeIf { parsePineSession(it) != null }
        PineInputKind.STRING -> text.takeIf { it.length <= 64 && (stringOptions.isEmpty() || it in stringOptions) }
        PineInputKind.TEXT_AREA -> text.takeIf { it.length <= MAX_PINE_STRING }
        PineInputKind.SOURCE -> text.takeIf { it in pineSourceOptions }
    }

    fun numericOptionText(value: Double): String =
        if (kind == PineInputKind.INT) value.toLong().toString() else value.toString()
}

internal fun parsePineInputColor(text: String): PineColor? {
    val value = text.trim()
    if (!value.matches(Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))) return null
    val raw = value.drop(1).toLong(16).toInt()
    val argb = if (value.length == 7) raw or 0xFF000000.toInt() else (raw ushr 8) or (raw shl 24)
    return PineColor(argb)
}

internal fun pineInputColorText(value: PineColor): String {
    val rgb = (value.argb and 0xFFFFFF).toString(16).padStart(6, '0').uppercase()
    val alpha = (value.argb ushr 24) and 255
    return "#$rgb" + if (alpha == 255) "" else alpha.toString(16).padStart(2, '0').uppercase()
}

internal fun pineInputError(script: PineScript, overrides: Map<String, String>): String? {
    for (spec in script.settingsInputs) {
        val value = overrides[spec.key] ?: continue
        if (spec.parse(value) == null) return "第 ${spec.line} 行：参数 ${spec.title} 的值无效"
    }
    return null
}

internal val PineScript.settingsInputs: List<PineInputSpec>
    get() {
        if (inputs.any { it.key == PINE_CALCULATED_BARS_INPUT }) return inputs
        return inputs + PineInputSpec(PINE_CALCULATED_BARS_INPUT, -1, pineCalculationTitle, PineInputKind.INT, calculatedBars.toString(),
            min = 0.0, max = MAX_PINE_EXTENDED_BARS.toDouble(), step = 1.0, line = 1,
            tooltip = pineCalculationHelp, group = "Calculation")
    }
