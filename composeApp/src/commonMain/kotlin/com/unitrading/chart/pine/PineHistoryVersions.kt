package com.unitrading.chart.pine

import com.unitrading.broker.Instrument
import com.unitrading.broker.NativeHistoryVersion
import com.unitrading.broker.Timeframe

data class PineHistoryVersions(
    val chart: NativeHistoryVersion? = null,
    val local: Map<Timeframe, NativeHistoryVersion> = emptyMap(),
    val cross: Map<Pair<String, Timeframe>, NativeHistoryVersion> = emptyMap(),
) {
    fun matches(other: PineHistoryVersions, periods: Set<Timeframe>, symbols: Set<Pair<String, Timeframe>>): Boolean =
        this === other || chart == other.chart &&
            (local === other.local || periods.all { local[it] == other.local[it] }) &&
            (cross === other.cross || symbols.all { cross[it] == other.cross[it] })

    fun coherent(version: NativeHistoryVersion): Boolean = sequenceOf(chart).plus(local.values.asSequence())
        .plus(cross.values.asSequence()).filterNotNull().filter { it.seriesId == version.seriesId }.all { peer ->
            peer.rollGeneration == version.rollGeneration && peer.historyRevision == version.historyRevision &&
                peer.routeGeneration == version.routeGeneration && peer.ledgerRevision == version.ledgerRevision &&
                peer.marketSource == version.marketSource
        }
}

/** Quote-route validity and diagnostic text are not inputs to a historical Pine calculation. */
internal fun Instrument.pineHistoryInstrument(): Instrument = nativeContinuous?.let { info ->
    copy(nativeContinuous = info.copy(validUntil = null, next = null, nextRollAt = null, detail = null, demoOrders = false),
        tradeSymbolStatus = null)
} ?: this
