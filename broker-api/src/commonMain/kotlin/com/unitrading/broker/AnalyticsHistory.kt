package com.unitrading.broker

import kotlinx.serialization.Serializable

/** Read-only analytics capability. Bounds are epoch milliseconds, start inclusive and end exclusive.
 * A null symbol selects every dated contract of this subaccount. No trading session resync. */
interface AnalyticsHistoryProvider {
    suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch
}

@Serializable
enum class HistoryGap {
    UNAVAILABLE, FAILED, RATE_LIMIT, WINDOW, PARTIAL, MISSING_LEG, POSITION, NO_PERMISSION, UNKNOWN_COVERAGE, CONFLICT
}

/** pagesComplete only describes transport. A null gap additionally requires full account coverage
 * for the reported scope. A short result can return narrower bounds than the original request. */
@Serializable
data class HistoryBatch(
    val fromMs: Long, val untilMs: Long,
    val trades: List<ClosedTrade> = emptyList(),
    val executions: List<Execution> = emptyList(),
    val pagesComplete: Boolean = false,
    val gap: HistoryGap? = HistoryGap.UNKNOWN_COVERAGE,
    val pages: Int = 0,
)
