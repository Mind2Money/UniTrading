package com.unitrading.chart.pine

import com.unitrading.broker.Instrument

private val corporateFields = mapOf(
    "request.earnings" to listOf("earnings.actual", "earnings.estimate", "earnings.standardized"),
    "request.dividends" to listOf("dividends.gross", "dividends.net"),
    "request.splits" to listOf("splits.numerator", "splits.denominator"),
)

internal fun pineFinancialKey(name: String, args: PineArgs): PineDataKey {
    fun text(parameter: String) = args.text(parameter).trim().uppercase()
    return when (name) {
        "request.currency_rate" -> PineDataKey(name, text("from"), text("to"))
        "request.economic" -> PineDataKey(name, text("country_code"), text("field"))
        "request.quandl" -> PineDataKey(name, text("ticker"), args.integer("index", 0, 0, Int.MAX_VALUE).toString())
        "request.financial" -> PineDataKey(name, text("symbol"), text("financial_id"), text("period"))
        else -> {
            val fields = corporateFields.getValue(name)
            val field = args.text("field", fields.first())
            if (field !in fields) args.error("$name 的 field 无效，应为 ${fields.joinToString("、")}")
            return PineDataKey(name, text("ticker"), field)
        }
    }
}

private fun PineExternalData.rate(key: PineDataKey, window: PineSecurityWindow, cutoff: Long): Double? {
    val from = key.subject
    val to = key.field
    if (from.isEmpty() || to.isEmpty() || from == "NONE" || to == "NONE") return null
    if (from == to && "currency.$from" in pineConstants) return 1.0
    val direct = series[key]
    val rates = direct ?: series[PineDataKey("request.currency_rate", to, from)] ?: return null
    // Use only rates already published when this bar opened.
    val rate = rates.read(window, minOf(cutoff, window.start), gaps = false, lookahead = false)
    if (rate.isNaN()) return Double.NaN
    if (rate <= 0) return null
    return (if (direct != null) rate else 1.0 / rate).takeIf { it.isFinite() }
}

internal fun PineSecurityContext.financialValue(
    key: PineDataKey, args: PineArgs, instrument: Instrument, window: PineSecurityWindow,
    previousEnd: Long?, state: PineBarState,
): Double {
    if (replay && asOf == null) args.error("回放时间尚不可用，无法读取外部数据")
    val cutoff = asOf ?: if (state.realtime && !state.confirmed) window.start else Long.MAX_VALUE
    val isRate = key.api == "request.currency_rate"
    val ignore = args.bool(if (isRate) "ignore_invalid_currency" else "ignore_invalid_symbol")
    fun missing(reason: String): Double {
        if (!ignore) args.error("${key.api} $reason")
        // Bound warning cardinality even for a different symbol on each bar.
        targetWarnings.add("${key.api} 缺少可用数据，已按忽略无效请求设置返回 na。")
        return Double.NaN
    }
    if (isRate) return externalData.rate(key, window, cutoff)
        ?: missing("没有可用的汇率 ${key.subject} → ${key.field}")
    val gaps = args.enum("gaps", PineBarMerge.GAPS_OFF)
    val lookahead = args.enum("lookahead", PineBarMerge.LOOKAHEAD_OFF)
    if ((gaps != PineBarMerge.GAPS_ON && gaps != PineBarMerge.GAPS_OFF) ||
        (lookahead != PineBarMerge.LOOKAHEAD_ON && lookahead != PineBarMerge.LOOKAHEAD_OFF))
        args.error("${key.api} 的 gaps 或 lookahead 参数无效")
    val values = externalData.series[key]
    if (values == null) {
        // A resolved futures contract has no issuer events. Keep it distinct from
        // an unknown ticker or an equity with no provider for the requested field.
        if (key.api in corporateFields && key.subject.isNotEmpty() &&
            pineResolveSymbol(key.subject, instrument, instruments)?.isFutures == true) {
            targetWarnings.add("期货合约没有公司财报、分红或拆股事件，${key.api} 返回 na。")
            return Double.NaN
        }
        return missing("当前数据源不提供 ${key.subject} ${key.field} ${key.period}".trimEnd())
    }
    // A publication during a market closure appears on the next available bar.
    // A second brick with the same end must not emit the same event twice.
    val value = values.read(window, cutoff, gaps == PineBarMerge.GAPS_ON,
        lookahead == PineBarMerge.LOOKAHEAD_ON && !state.realtime && !replay, previousEnd)
    val currency = args.text("currency", "NONE").uppercase()
    if (currency == "NONE" || currency == values.currency) return value
    val from = values.currency ?: return missing("缺少原始币种，无法转换到 $currency")
    val rate = externalData.rate(PineDataKey("request.currency_rate", from, currency), window, cutoff)
        ?: return missing("没有可用的汇率 $from → $currency")
    return value * rate
}
