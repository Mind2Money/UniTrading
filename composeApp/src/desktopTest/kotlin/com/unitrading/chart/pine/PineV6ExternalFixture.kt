package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe

/**
 * Deterministic inputs only for the offline API audit. All numbers are synthetic.
 * These are neither vendor observations nor expected outputs. The fixture is
 * supplied to every script in the run, including the negative controls.
 */
internal class PineV6ExternalFixture(start: Long) {
    private val events = linkedMapOf(
        PineDataKey("request.dividends", "NASDAQ:AAPL", "dividends.gross") to 0.25,
        PineDataKey("request.earnings", "NASDAQ:AAPL", "earnings.actual") to 1.2,
        PineDataKey("request.splits", "NASDAQ:AAPL", "splits.numerator") to 2.0,
        PineDataKey("request.financial", "NASDAQ:AAPL", "TOTAL_REVENUE", "FY") to 12345.0,
        PineDataKey("request.currency_rate", "USD", "EUR") to 0.8,
        PineDataKey("request.economic", "US", "GDPQQ") to -0.5,
        PineDataKey("request.quandl", "CFTC/SB_FO_ALL", "0") to 101.0,
    )
    private val series = events.map { (key, value) ->
        val currency = if (key.subject == "NASDAQ:AAPL" && key.api != "request.splits") "USD" else null
        Triple(key, PineObservation(start, value), currency)
    }
    private val seed = PineSeedFeed("seed_crypto_santiment", "BTC_SENTIMENT_POSITIVE_TOTAL", 2, List(2) { index ->
        val end = start + Timeframe.M5.millis - (1 - index) * Timeframe.D1.millis
        val begin = end - Timeframe.D1.millis
        PineCalendarBar(Candle(begin, 50, 90, 30, 60L + index, 5), PineSecurityWindow(begin, end))
    })
    val data = PineExternalData(series = series.associate { (key, sample, currency) ->
        key to PineDataSeries(listOf(sample), currency)
    }, seeds = listOf(seed))
    val identity = buildString {
        appendLine("\nsynthetic-v1")
        for ((key, row, currency) in series) appendLine("$key $row $currency")
        appendLine("${seed.source} ${seed.symbol} ${seed.instrument.priceDecimals}")
        for (i in seed.candles.indices) appendLine("${seed.candles[i]} ${seed.windows[i]}")
    }
}
