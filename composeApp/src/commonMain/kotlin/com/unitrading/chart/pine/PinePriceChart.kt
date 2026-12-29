package com.unitrading.chart.pine

/** Identifies an externally supplied non-time-based feed. Windows, including repeated
 * windows for multiple bricks in one source interval, come from the provider. */
internal data class PineSyntheticFeed(
    val symbol: String, val resolution: PineResolution, val regular: Boolean, val chart: PinePriceChart,
) {
    init {
        require(symbol.isNotBlank() && resolution.count > 0) { "Invalid synthetic feed key" }
        chart.error()?.let { throw IllegalArgumentException(it) }
    }
}

/** Snapshot the two ordered columns once for every expression using these bars.
 * Duplicate starts and ends are valid, e.g. multiple bricks from one observed bar. */
internal class PinePriceBars(rows: List<PineCalendarBar>) {
    val candles = rows.map { it.candle }
    val windows = rows.map { it.window }

    init {
        rows.forEachIndexed { i, (candle, window) ->
            require(window.start == candle.timeMs && window.start < window.end) { "Invalid synthetic interval at row $i" }
            require(i == 0 || windows[i - 1].start <= window.start && windows[i - 1].end <= window.end) {
                "Unordered synthetic intervals at row $i"
            }
            require(candle.open in candle.low..candle.high && candle.close in candle.low..candle.high &&
                (candle.volume ?: 0L) >= 0L) { "Invalid synthetic OHLCV at row $i" }
        }
    }

    fun completedCount(cutoff: Long?): Int {
        if (cutoff == null) return windows.size
        var lo = 0
        var hi = windows.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (windows[mid].end <= cutoff) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

internal data class PinePriceChart(
    val type: PineChartType, val param: Double, val style: String = "Traditional",
    val source: String = "", val reversal: Int = 0, val wicks: Boolean = false,
) {
    // Every token is a validated enum, a number or a boolean. Never embed arbitrary script text.
    fun encode() = "${type.name}:$param:$style:$source:$reversal:$wicks"

    companion object {
        fun decode(token: String): PinePriceChart? {
            val fields = token.split(':')
            if (fields.size != 6) return null
            val type = PineChartType.entries.firstOrNull { it.name == fields[0] } ?: return null
            val param = fields[1].toDoubleOrNull() ?: return null
            val reversal = fields[4].toIntOrNull() ?: return null
            val wicks = fields[5].toBooleanStrictOrNull() ?: return null
            val chart = PinePriceChart(type, param, fields[2], fields[3], reversal, wicks)
            return chart.takeIf { it.error() == null }
        }
    }

    fun error(): String? {
        if (!param.isFinite() || param <= 0) return "图表参数必须是正数"
        if (style != "ATR" && style != "Traditional" && style != "PercentageLTP")
            return "style 必须是 ATR、Traditional 或 PercentageLTP"
        if (style == "ATR" && (param % 1.0 != 0.0 || param > Int.MAX_VALUE)) return "ATR 周期必须是正整数"
        return when (type) {
            PineChartType.LINE_BREAK -> if (param % 1.0 != 0.0 || param > Int.MAX_VALUE || style != "Traditional" ||
                source.isNotEmpty() || reversal != 0 || wicks) "无效的 number_of_lines" else null
            PineChartType.KAGI -> if (source.isNotEmpty() || reversal != 0 || wicks) "无效的 Kagi 参数" else null
            PineChartType.POINT_AND_FIGURE -> when {
                source != "hl" && source != "close" -> "source 必须是 hl 或 close"
                reversal < 1 || wicks -> "无效的点数图反转参数"
                else -> null
            }
            PineChartType.RENKO -> if ((source != "Close" && source != "OHLC") || reversal != 0)
                "source 必须是 Close 或 OHLC" else null
            else -> "不支持的非标准图表类型"
        }
    }
}

internal fun pinePriceChart(name: String, args: PineArgs): PinePriceChart {
    val chart = when (name) {
        "ticker.linebreak" -> PinePriceChart(PineChartType.LINE_BREAK, args.number("number_of_lines"))
        "ticker.kagi" -> if (args.has("reversal")) PinePriceChart(PineChartType.KAGI, args.number("reversal"))
            else PinePriceChart(PineChartType.KAGI, args.number("param"), args.text("style"))
        "ticker.pointfigure" -> PinePriceChart(PineChartType.POINT_AND_FIGURE, args.number("param"),
            args.text("style"), args.text("source"), args.integer("reversal", 0, 1, Int.MAX_VALUE))
        "ticker.renko" -> PinePriceChart(PineChartType.RENKO, args.number("param"),
            args.text("style"), args.text("source", "Close"), wicks = args.bool("request_wicks"))
        else -> args.error("不支持的图表函数 $name")
    }
    chart.error()?.let { args.error("$name 的 $it") }
    return chart
}
