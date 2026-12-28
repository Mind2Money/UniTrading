package com.unitrading.chart.pine

import com.unitrading.broker.Instrument

/**
 * One read-only snapshot per update. Only the host supplies observations. Evaluating
 * a script never opens a URL or initiates a broker request for these datasets.
 */
internal class PineExternalData(
    metadata: Map<String, PineSymbolMetadata> = emptyMap(),
    synthetic: Map<PineSyntheticFeed, List<PineCalendarBar>> = emptyMap(),
    series: Map<PineDataKey, PineDataSeries> = emptyMap(),
    seeds: List<PineSeedFeed> = emptyList(),
) {
    val cacheKey = Any()
    val metadata = metadata.toMap()
    val synthetic = synthetic.mapValues { PinePriceBars(it.value) }
    val series = series.toMap()
    val seeds = seeds.associateBy { it.source to it.symbol }
    init { require(this.seeds.size == seeds.size) { "Duplicate Pine Seeds feed" } }

    private val metadataTimes = this.metadata.values.mapNotNull { it.publishedAt }.sorted()

    /** Test publication boundaries in both directions without copying data-series timestamps. */
    fun visibilityChanged(previous: Long?, current: Long?): Boolean {
        if (previous == current) return false
        if (previous == null || current == null) return true
        val from = minOf(previous, current)
        val to = maxOf(previous, current)
        return metadataTimes.crosses(from, to) { it } ||
            series.values.any { it.publishedBetween(from, to) } ||
            seeds.values.any { feed -> feed.windows.crosses(from, to) { it.end } } ||
            synthetic.values.any { feed -> feed.windows.crosses(from, to) { it.end } }
    }

    companion object { val Empty = PineExternalData() }
}

/** Sorted timestamps in (from, to]. Multiple synthetic bars can close at the same instant. */
private inline fun <T> List<T>.crosses(from: Long, to: Long, timestamp: (T) -> Long): Boolean {
    if (isEmpty() || timestamp(last()) <= from || timestamp(first()) > to) return false
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (timestamp(this[mid]) <= from) lo = mid + 1 else hi = mid
    }
    return timestamp(this[lo]) <= to
}

/** 'subject' is a ticker, a country code or the source currency. Currency rates are
 * daily confirmed rates, stamped when they first become usable, never future closes. */
internal data class PineDataKey(val api: String, val subject: String, val field: String, val period: String = "")

/** Provider timestamps in epoch milliseconds. An event may be confirmed after its effective date. */
internal data class PineObservation(val publishedAt: Long, val value: Double, val effectiveAt: Long = publishedAt)

internal class PineDataSeries(observations: List<PineObservation>, val currency: String? = null) {
    private val rows = observations.toList()

    init {
        require(rows.all { it.effectiveAt <= it.publishedAt && it.value.isFinite() })
        require((1 until rows.size).all { i ->
            rows[i - 1].publishedAt < rows[i].publishedAt && rows[i - 1].effectiveAt <= rows[i].effectiveAt
        }) { "External observations must be ordered" }
    }

    fun publishedBetween(from: Long, to: Long) = rows.crosses(from, to) { it.publishedAt }

    // The upper bound is half-open. An observation timestamped exactly at the
    // next bar's open belongs to that next bar, even when gaps are filled.
    fun read(window: PineSecurityWindow, cutoff: Long, gaps: Boolean, lookahead: Boolean, previousEnd: Long? = null): Double {
        fun timestamp(row: PineObservation) = if (lookahead) row.effectiveAt else row.publishedAt
        var lo = 0
        var hi = rows.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val row = rows[mid]
            if (row.publishedAt <= cutoff && timestamp(row) < window.end) lo = mid + 1 else hi = mid
        }
        val last = rows.getOrNull(lo - 1) ?: return Double.NaN
        return if (gaps && timestamp(last) < (previousEnd ?: window.start)) Double.NaN else last.value
    }
}

/** Independent daily timeline. Do not use the chart's price scale or evaluate
 * expressions against chart candles when the named dataset is absent. */
internal class PineSeedFeed(
    val source: String, val symbol: String, priceDecimals: Int, bars: List<PineCalendarBar>,
) {
    init {
        require(source.isNotBlank() && symbol.isNotBlank() && ':' !in source && ':' !in symbol)
        require(priceDecimals in 0..10)
        require((1 until bars.size).all { bars[it - 1].window.end <= bars[it].window.start })
    }
    val instrument = Instrument("$source:$symbol", symbol, "seed", priceDecimals, tickValueMicrosPerLot = 0, currency = "")
    val rows = PinePriceBars(bars)
    val candles get() = rows.candles
    val windows get() = rows.windows
    val resolution = PineResolution(PineResolutionUnit.DAY, 1)
}
