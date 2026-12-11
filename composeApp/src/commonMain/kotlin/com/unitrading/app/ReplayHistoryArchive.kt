package com.unitrading.app

import com.unitrading.broker.CachedCandleHistory
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.nativeFuturesProduct

private val replayArchiveProducts = setOf("ES", "NQ", "GC", "CL", "MES", "MNQ", "MGC", "MCL")

/** A dated contract is a different series from the continuous history in an archive. */
internal fun replayArchiveProduct(symbol: String): String? =
    symbol.trim().uppercase().removePrefix("@").removeSuffix("1!").takeIf { it in replayArchiveProducts }

internal fun Instrument.hasReplayProduct(): Boolean = isContinuous && replayArchiveProduct(symbol) != null

internal fun replayChartPeriodAvailable(symbol: String, frame: Timeframe, minuteReplay: Boolean): Boolean =
    !minuteReplay || !frame.isSeconds &&
        (frame.seconds < Timeframe.DAY || frame == Timeframe.D1 && replayArchiveProduct(symbol) != null ||
            nativeFuturesProduct(symbol) != null && frame.seconds in listOf(7 * Timeframe.DAY, 30 * Timeframe.DAY))

internal fun interface ReplayHistoryArchive {
    suspend fun read(symbol: String, frame: Timeframe, priceDecimals: Int, range: CandleHistorySpan): ArchivedReplayHistory
    suspend fun firstMinute(symbol: String): Long? = null
    suspend fun firstDaily(symbol: String): Long? = null
}

internal data class ArchivedReplayHistory(
    val history: CachedCandleHistory = CachedCandleHistory(),
    val warning: String? = null,
)
