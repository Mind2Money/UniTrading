package com.unitrading.chart.pine

/**
 * A symbol's latest published snapshot at the start of a calculation. All dates are Unix ms.
 * The publication time, not a future event's effective date, determines replay visibility.
 * Keep fields independently nullable: no estimate is different from an estimate of zero.
 */
internal class PineSymbolMetadata(
    val publishedAt: Long? = null,
    val isin: String? = null,
    val industry: String? = null,
    val sector: String? = null,
    val employees: Long? = null,
    val shareholders: Long? = null,
    val sharesOutstandingFloat: Double? = null,
    val sharesOutstandingTotal: Long? = null,
    val recommendationsBuy: Int? = null,
    val recommendationsBuyStrong: Int? = null,
    val recommendationsHold: Int? = null,
    val recommendationsSell: Int? = null,
    val recommendationsSellStrong: Int? = null,
    val recommendationsTotal: Int? = null,
    val recommendationsDate: Long? = null,
    val targetPriceAverage: Double? = null,
    val targetPriceDate: Long? = null,
    val targetPriceEstimates: Double? = null,
    val targetPriceHigh: Double? = null,
    val targetPriceLow: Double? = null,
    val targetPriceMedian: Double? = null,
    val futureDividendAmount: Double? = null,
    val futureDividendExDate: Long? = null,
    val futureDividendPayDate: Long? = null,
    val futureEps: Double? = null,
    val futurePeriodEndTime: Long? = null,
    val futureRevenue: Double? = null,
    val futureEarningsTime: Long? = null,
)

internal fun PineSecurityContext.metadataFor(symbol: String): PineSymbolMetadata? {
    val snapshot = externalData.metadata[symbol] ?: return null
    val published = snapshot.publishedAt
    if (replay && (published == null || asOf == null)) return null
    if (published != null && asOf != null && published > asOf) return null
    return snapshot
}

/** Keep the compiler's qualification and the runtime accessor in one declaration. */
internal class PineMetadataNumber(
    val kind: String, val qualifier: Qualifier, val read: (PineSymbolMetadata) -> Number?,
)

internal val pineMetadataStrings = setOf("syminfo.industry", "syminfo.sector", "syminfo.isin")

internal val pineMetadataNumbers = buildMap<String, PineMetadataNumber> {
    fun simpleInt(name: String, read: (PineSymbolMetadata) -> Long?) =
        put(name, PineMetadataNumber("int", Qualifier.SIMPLE, read))
    fun seriesInt(name: String, read: (PineSymbolMetadata) -> Number?) =
        put(name, PineMetadataNumber("int", Qualifier.SERIES, read))
    fun seriesFloat(name: String, read: (PineSymbolMetadata) -> Double?) =
        put(name, PineMetadataNumber("float", Qualifier.SERIES, read))

    simpleInt("syminfo.employees") { it.employees }
    simpleInt("syminfo.shareholders") { it.shareholders }
    simpleInt("syminfo.shares_outstanding_total") { it.sharesOutstandingTotal }
    put("syminfo.shares_outstanding_float", PineMetadataNumber("float", Qualifier.SIMPLE) { it.sharesOutstandingFloat })
    seriesInt("syminfo.recommendations_buy") { it.recommendationsBuy }
    seriesInt("syminfo.recommendations_buy_strong") { it.recommendationsBuyStrong }
    seriesInt("syminfo.recommendations_hold") { it.recommendationsHold }
    seriesInt("syminfo.recommendations_sell") { it.recommendationsSell }
    seriesInt("syminfo.recommendations_sell_strong") { it.recommendationsSellStrong }
    seriesInt("syminfo.recommendations_total") { it.recommendationsTotal }
    seriesInt("syminfo.recommendations_date") { it.recommendationsDate }
    seriesFloat("syminfo.target_price_average") { it.targetPriceAverage }
    seriesInt("syminfo.target_price_date") { it.targetPriceDate }
    seriesFloat("syminfo.target_price_estimates") { it.targetPriceEstimates }
    seriesFloat("syminfo.target_price_high") { it.targetPriceHigh }
    seriesFloat("syminfo.target_price_low") { it.targetPriceLow }
    seriesFloat("syminfo.target_price_median") { it.targetPriceMedian }
    seriesFloat("dividends.future_amount") { it.futureDividendAmount }
    seriesInt("dividends.future_ex_date") { it.futureDividendExDate }
    seriesInt("dividends.future_pay_date") { it.futureDividendPayDate }
    seriesFloat("earnings.future_eps") { it.futureEps }
    seriesInt("earnings.future_period_end_time") { it.futurePeriodEndTime }
    seriesFloat("earnings.future_revenue") { it.futureRevenue }
    seriesInt("earnings.future_time") { it.futureEarningsTime }
}
