package com.unitrading.app

import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Timeframe
import kotlinx.datetime.LocalDate

private val replayArchiveProducts = setOf("ES", "NQ", "GC", "CL", "MES", "MNQ", "MGC", "MCL")
internal val brokerMinuteReplayDates = LocalDate(2026, 1, 1)..LocalDate(2026, 12, 3)

/** A dated contract is a different series from the continuous history in an archive. */
internal fun replayArchiveProduct(symbol: String): String? =
    symbol.trim().uppercase().removePrefix("@").removeSuffix("1!").takeIf { it in replayArchiveProducts }

internal fun replayChartPeriodAvailable(symbol: String, frame: Timeframe, minuteReplay: Boolean): Boolean =
    !minuteReplay || !frame.isSeconds &&
        (frame.seconds < Timeframe.DAY || frame == Timeframe.D1 && replayArchiveProduct(symbol) != null)

internal fun interface ReplayHistoryArchive {
    suspend fun read(symbol: String, frame: Timeframe, priceDecimals: Int, range: CandleHistorySpan): ArchivedReplayHistory
}

internal data class ArchivedReplayHistory(
    val history: CachedCandleHistory = CachedCandleHistory(),
    val warning: String? = null,
)
