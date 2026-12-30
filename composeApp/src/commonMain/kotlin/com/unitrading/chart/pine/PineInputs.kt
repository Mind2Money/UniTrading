package com.unitrading.chart.pine

import kotlin.time.Instant

internal const val MAX_PINE_INPUTS = 160
internal const val PINE_CALCULATED_BARS_INPUT = "indicator.calc_bars_count"
internal const val pineCalculationTitle = "Bars to calculate"
internal const val pineCalculationHelp = "Historical bars used for the first calculation. Set to 0 for the default. Regular indicators can use up to 20,000 bars when available."
internal enum class PineInputKind { INT, FLOAT, BOOL, COLOR, ENUM, TIMEFRAME, SESSION, STRING, TEXT_AREA, SOURCE, TIME, PRICE }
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
    val confirm: Boolean = false,
    val active: Boolean = true,
    val activeKey: String? = null,
    val activeDefault: Boolean = true,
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
        PineInputKind.SESSION -> text.trim().takeIf {
            parsePineSession(it) != null && (stringOptions.isEmpty() || it in stringOptions)
        }
        PineInputKind.STRING -> text.takeIf { it.length <= 64 && (stringOptions.isEmpty() || it in stringOptions) }
        PineInputKind.TEXT_AREA -> text.takeIf { it.length <= MAX_PINE_STRING }
        PineInputKind.SOURCE -> text.takeIf { it in pineSourceOptions }
        PineInputKind.TIME -> (text.trim().toLongOrNull() ?: pineTimestampText(text))
            ?.takeIf { it in PINE_INPUT_TIME_RANGE }?.toDouble()
        PineInputKind.PRICE -> text.trim().toDoubleOrNull()?.takeIf(Double::isFinite)
    }

    fun numericOptionText(value: Double): String =
        if (kind == PineInputKind.INT) value.toLong().toString() else value.toString()

    fun enabled(values: Map<String, String>): Boolean = active &&
        (activeKey == null || (values[activeKey]?.toBooleanStrictOrNull() ?: activeDefault))
}

private val PINE_INPUT_TIME_RANGE = -62_135_596_800_000L..253_402_300_799_999L

internal fun pineInputTimeMillis(value: Double): Long? =
    value.takeIf { it.isFinite() && it % 1.0 == 0.0 && it.toLong() in PINE_INPUT_TIME_RANGE }
        ?.toLong()

internal fun pineInputTimeText(value: Double): String? =
    pineInputTimeMillis(value)?.let { Instant.fromEpochMilliseconds(it).toString() }

internal data class PineInputAnchor(val time: PineInputSpec?, val price: PineInputSpec?) {
    val key: String get() = (time ?: requireNotNull(price)).key
    val title: String get() = listOfNotNull(time?.title, price?.title).joinToString(" / ")
    val confirm: Boolean get() = time?.confirm == true || price?.confirm == true
    fun enabled(inputs: Map<String, String>) = listOfNotNull(time, price).all { it.enabled(inputs) }

    fun values(timeMs: Long, priceValue: Double): Map<String, String> = buildMap {
        time?.let { put(it.key, Instant.fromEpochMilliseconds(timeMs).toString()) }
        price?.let { put(it.key, priceValue.toString()) }
    }
}

internal fun pineInputAnchors(specs: List<PineInputSpec>): List<PineInputAnchor> {
    val inputs = specs.filter { it.kind == PineInputKind.TIME || it.kind == PineInputKind.PRICE }
    val groups = inputs.filter { it.inline.isNotBlank() }.groupBy { it.group to it.inline }
    val used = mutableSetOf<String>()
    return buildList {
        for (spec in inputs) {
            if (!used.add(spec.key)) continue
            val other = groups[spec.group to spec.inline]?.takeIf { it.size == 2 }
                ?.firstOrNull { it.kind != spec.kind }
            if (other != null) used.add(other.key)
            val candidates = listOfNotNull(spec, other)
            add(PineInputAnchor(candidates.firstOrNull { it.kind == PineInputKind.TIME },
                candidates.firstOrNull { it.kind == PineInputKind.PRICE }))
        }
    }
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
        val specs = if (inputs.any { it.key == PINE_CALCULATED_BARS_INPUT }) inputs else
            inputs + PineInputSpec(PINE_CALCULATED_BARS_INPUT, -1, pineCalculationTitle, PineInputKind.INT, calculatedBars.toString(),
                min = 0.0, max = MAX_PINE_EXTENDED_BARS.toDouble(), step = 1.0, line = 1,
                tooltip = pineCalculationHelp, group = "Calculation")
        if (!dynamicRequests || securityTypes.isEmpty()) return specs
        return specs + PineInputSpec(PINE_STRICT_REQUESTS_INPUT, -2, "Strict dynamic requests", PineInputKind.BOOL, "false",
            line = 1, tooltip = "Only allow requests already evaluated on historical bars during realtime updates.",
            group = "Calculation")
    }
