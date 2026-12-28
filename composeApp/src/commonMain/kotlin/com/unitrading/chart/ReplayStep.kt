package com.unitrading.chart

import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.Timeframe

/** Visible choices depend on the active chart, even when finer data is not available. */
internal fun replayStepCandidates(chart: Timeframe): List<Timeframe> {
    val oneSecond = Timeframe.ofSeconds(1)
    val bases = if (chart.seconds < 10 * Timeframe.MINUTE) listOf(oneSecond, Timeframe.M1)
        else listOf(oneSecond) + listOf(1, 3, 5, 10, 15, 30).map(Timeframe::ofMinutes)
    return (bases.filter { it.seconds <= chart.seconds && (chart.seconds < 10 * Timeframe.MINUTE || chart.seconds % it.seconds == 0) } + chart)
        .distinct().sortedBy { it.seconds }
}

/** A common replay clock must advance no faster than the shortest visible chart interval allows. */
internal fun replayShortestVisibleFrame(visibleFrames: List<Timeframe>): Timeframe =
    visibleFrames.minBy(Timeframe::seconds)

/** Only enable choices supported by the loaded source bars. */
internal fun replayStepOptions(chart: Timeframe, source: Timeframe): List<Timeframe> {
    return replayStepCandidates(chart).filter { it.seconds >= source.seconds && it.seconds % source.seconds == 0 }
}

internal fun replayStepLabel(frame: Timeframe): String = when {
    frame.seconds % Timeframe.DAY == 0 -> "${frame.seconds / Timeframe.DAY}d/步"
    frame.seconds % Timeframe.HOUR == 0 -> "${frame.seconds / Timeframe.HOUR}h/步"
    frame.seconds % Timeframe.MINUTE == 0 -> "${frame.seconds / Timeframe.MINUTE}m/步"
    else -> "${frame.seconds}s/步"
}

/**
 * Last source open allowed in this click. Anchor on the first unrevealed trade, so a frame
 * change finishes the developing bucket, and a gap never reveals two buckets in one click.
 */
internal fun replayStepThrough(next: Long, step: Timeframe, source: Timeframe, symbol: String,
    regular: Boolean, electronic: Boolean, custom: ReplaySession? = null): Long {
    if (source == step) return next
    val published = if (!regular && step.seconds < Timeframe.DAY)
        com.unitrading.broker.CmeTradingCalendars.schedule(symbol)?.at(next) else null
    val session = if (electronic) cmeElectronicSessionAt(symbol, next) else null
    val end = when {
        regular -> regularChartSession(symbol, next, custom)?.let {
            if (custom != null && step == Timeframe.D1) it.closeMs else it.bucketEnd(it.bucketStart(next, step), step)
        } ?: return next
        session != null -> session.bucketEnd(session.bucketStart(next, step), step)
        published != null -> minOf(next - next.mod(step.millis) + step.millis, published.closeMs)
        else -> next - next.mod(step.millis) + step.millis
    }
    return maxOf(next, end - source.millis)
}
