package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.MICROS_PER_USD
import com.unitrading.broker.cmeFuturesProduct
import com.unitrading.broker.futuresProductCode
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn

internal enum class PineChartType(val pineName: String) {
    STANDARD("chart.is_standard"), HEIKIN_ASHI("chart.is_heikinashi"), RANGE("chart.is_range"),
    RENKO("chart.is_renko"), KAGI("chart.is_kagi"), LINE_BREAK("chart.is_linebreak"), POINT_AND_FIGURE("chart.is_pnf")
}

internal val pineChartTypeNames = PineChartType.entries.map { it.pineName }.toSet()
internal val pineChartViewportNames = setOf("chart.left_visible_bar_time", "chart.right_visible_bar_time")
internal data class PineChartContext(
    val type: PineChartType = PineChartType.STANDARD, val leftTime: Long? = null, val rightTime: Long? = null,
) {
    companion object {
        fun wholeFeed(candles: List<Candle>) = PineChartContext(leftTime = candles.firstOrNull()?.timeMs,
            rightTime = candles.lastOrNull()?.timeMs)
    }
}

/** Contract-level values are constant throughout one execution context. */
internal class PineMarketContext(
    instrument: Instrument, priceScale: Double, val metadata: PineSymbolMetadata? = null,
) {
    private val futures = instrument.futures
    private val cmeProduct = cmeFuturesProduct(instrument)
    private val legacyContract = instrument.isFutures && instrument.quantityDecimals == 0 &&
        instrument.minLotsHundredths >= 100 && instrument.currency.equals("USD", ignoreCase = true)

    val root = if (instrument.isFutures)
        futures?.productCode ?: futuresProductCode(instrument.symbol)
    else instrument.symbol.substringAfter(':')
    val prefix = instrument.symbol.substringBefore(':', "").ifEmpty {
        cmeProduct?.feedPrefix ?: futures?.exchange.orEmpty()
    }
    val type = if (instrument.isFutures) "futures" else when (instrument.category.trim().lowercase()) {
        "股票", "stock", "stocks", "equity", "equities" -> "stock"
        "外汇", "forex", "fx" -> "forex"
        "数字资产", "crypto" -> "crypto"
        else -> ""
    }
    val country = "US".takeIf { cmeProduct != null || futures?.exchange?.uppercase() in setOf("CME", "CBOT", "COMEX", "NYMEX") }
    val description = instrument.name
    val currentContract = if (instrument.isContinuous) instrument.tradeSymbol?.takeIf { it.isNotBlank() }?.let {
        if (':' in it || prefix.isEmpty()) it else "$prefix:$it"
    } else null
    val baseCurrency = when {
        cmeProduct != null || type == "stock" -> ""
        else -> null
    }
    private val exchangeZone = if (country == "US") TimeZone.of("America/Chicago") else null
    val expirationDate = if (instrument.isFutures && !instrument.isContinuous) {
        exchangeZone?.let { zone -> futures?.expirationDate?.atStartOfDayIn(zone)?.toEpochMilliseconds() }
    } else null
    val pointValue = futures?.pointValue?.takeIf { it.isFinite() && it > 0 } ?: when {
        legacyContract && instrument.tickSize > 0 && instrument.tickValueMicrosPerLot > 0 ->
            instrument.tickValueMicrosPerLot.toDouble() / MICROS_PER_USD / (instrument.tickSize / priceScale)
        else -> Double.NaN
    }
    val minContract = if ((futures != null || legacyContract) && instrument.minLotsHundredths > 0)
        instrument.minLotsHundredths / 100.0 else Double.NaN
}

/** Resolve presentation aliases to the real broker symbol without changing existing Pine ticker values. */
internal fun pineResolveSymbol(symbol: String, current: Instrument, available: List<Instrument>): Instrument? {
    val id = symbol.trim()
    if (id.isEmpty() || id.equals(current.symbol, ignoreCase = true)) return current
    available.firstOrNull { it.symbol.equals(id, ignoreCase = true) }?.let { return it }
    if (':' in id) {
        val exchange = id.substringBefore(':')
        val ticker = id.substringAfter(':')
        val requestedProduct = cmeFuturesProduct(id)
        fun matches(candidate: Instrument): Boolean {
            if (!candidate.symbol.substringAfter(':').equals(ticker, ignoreCase = true)) return false
            val product = cmeFuturesProduct(candidate)
            return exchange.equals(candidate.symbol.substringBefore(':', ""), true) ||
                exchange.equals(product?.feedPrefix, true) || exchange.equals(candidate.futures?.exchange, true) ||
                requestedProduct != null && requestedProduct == product
        }
        current.takeIf(::matches)?.let { return it }
        available.firstOrNull(::matches)?.let { return it }
    }
    val product = cmeFuturesProduct(id)?.takeIf { id.isFrontAlias(it.code) } ?: return null
    fun matches(candidate: Instrument): Boolean = candidate.isContinuous &&
        candidate.symbol.isFrontAlias(product.code) && cmeFuturesProduct(candidate) == product
    return current.takeIf(::matches) ?: available.firstOrNull(::matches)
}

private fun String.isFrontAlias(root: String): Boolean {
    val ticker = substringAfter(':').removePrefix("@")
    return ticker.equals(root, ignoreCase = true) || ticker.equals("${root}1!", ignoreCase = true)
}
