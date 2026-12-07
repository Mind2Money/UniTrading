package com.unitrading.tradovate

/** Broker daily close in price units and complete traded volume for one exchange trade date. */
internal data class DailyFingerprint(val close: Long, val volume: Long)

/** Only complete same-day fingerprints count; ties and a missing candidate never become a binding. */
internal fun matchingDailyFingerprints(reference: DailyFingerprint, candidates: Map<String, DailyFingerprint>): Set<String> {
    require(reference.close > 0 && reference.volume > 0) { "连续合约上一交易日日线不完整" }
    require(candidates.size in 1..3 && candidates.keys.all { it.isNotBlank() }) { "候选月份不完整" }
    require(candidates.values.all { it.close > 0 && it.volume >= 0 }) { "候选月份上一交易日日线不完整" }
    return candidates.filterValues { it == reference }.keys
}
