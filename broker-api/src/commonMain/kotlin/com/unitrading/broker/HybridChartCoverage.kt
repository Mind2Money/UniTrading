package com.unitrading.broker

/** Half-open verified intervals. Calendar closures may join intervals only when the source has proved them. */
fun connectedHistorySuffix(verified: List<CandleHistorySpan>, until: Long): CandleHistorySpan? =
    joinedHistorySpans(verified).lastOrNull { it.start < until && it.end >= until }?.let { CandleHistorySpan(it.start, until) }

fun withoutHistoryGaps(span: CandleHistorySpan, gaps: List<CandleHistorySpan>): List<CandleHistorySpan> = buildList {
    var start = span.start
    for (gap in joinedHistorySpans(gaps)) {
        if (gap.end <= start) continue
        if (gap.start >= span.end) break
        if (gap.start > start) add(CandleHistorySpan(start, gap.start))
        start = maxOf(start, gap.end)
        if (start >= span.end) break
    }
    if (start < span.end) add(CandleHistorySpan(start, span.end))
}

enum class NativeDefaultHistoryState {
    TARGET_REACHED, CONFIRMED_SOURCE_LIMIT, PARTIAL, RETRY, BUDGET_EXHAUSTED, CANCELLED, ROUTE_CHANGED;

    val finished get() = this == TARGET_REACHED || this == CONFIRMED_SOURCE_LIMIT
}

/** Determine the sample available to both a normal chart and its indicators. Raw history is not discarded. */
fun NativeFuturesHistory.chartGaps(mode: NativeFuturesMode, asOf: Long): List<CandleHistorySpan> {
    val invalid = missing.toMutableList()
    val basis = timeline.priceBasis(records, mode, asOf)
    for (row in sourceBars) {
        if (row.availableAt > asOf) continue
        if (origin(row.candle)?.broker != row.contract || !basis.covers(row.contract)) {
            invalid += CandleHistorySpan(row.candle.timeMs, row.candle.timeMs + sourceFrame.millis)
        }
    }
    official?.let { source ->
        if (source.observedAt > asOf || !basis.covers(source.anchor)) {
            invalid += source.bars.map { CandleHistorySpan(it.candle.timeMs, it.candle.timeMs + sourceFrame.millis) }
        }
    }
    return joinedHistorySpans(invalid)
}

fun NativeFuturesHistory.chartProjection(frame: Timeframe, mode: NativeFuturesMode, asOf: Long,
    lastAvailableForDisplay: Boolean = false): NativeFuturesProjection {
    val invalid = chartGaps(mode, asOf)
    val available = coverage?.let { withoutHistoryGaps(it, invalid) }.orEmpty()
    val projection = (if (invalid == missing) this else copy(missing = invalid)).project(frame, mode, asOf)
    val suffix = if (lastAvailableForDisplay) available.lastOrNull { span ->
        lowerBound(projection.candles, span.start) < lowerBound(projection.candles, span.end)
    } else coverage?.let { connectedHistorySuffix(available, it.end) }
    val bars = if (suffix == null) emptyList() else projection.candles.subList(
        lowerBound(projection.candles, suffix.start), lowerBound(projection.candles, suffix.end))
    return projection.copy(candles = bars, verifiedCoverage = available, connected = suffix, gaps = invalid)
}
