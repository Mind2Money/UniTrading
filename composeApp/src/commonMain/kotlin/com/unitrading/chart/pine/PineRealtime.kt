package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderFlowSnapshot
import com.unitrading.broker.Timeframe

private const val LIVE_HISTORY_HEADROOM = 256

/**
 * One sequential interpreter per indicator. A realtime execution forks the state committed at
 * the preceding close; only varip values are brought forward from the previous open-bar update.
 * The surrounding chart can execute independent sessions concurrently on background workers.
 */
internal class PineRealtimeSession(
    private val script: PineScript,
    private val instrument: Instrument,
    private val timeframe: Timeframe,
    private val foreground: Int,
    private val background: Int,
    private val inputs: Map<String, String>,
    private val checkCancelled: () -> Unit = {},
) {
    val historyLimit = script.historyLimit(timeframe)
    val usesFootprint = script.usesFootprint
    private var bars: List<Candle> = emptyList()
    val evaluatedBars: List<Candle> get() = bars
    private var live = false
    private var open = false
    private var committed: PineRuntime? = null
    private var seeds: Map<String, PineIntrabarValue> = emptyMap()
    private var lastResult: PineResult? = null
    private var lastSecurity: PineSecurityContext? = null
    private var lastRequested: Set<Timeframe> = emptySet()
    private var lastCrossRequested: Set<Pair<String, Timeframe>> = emptySet()
    private var priorFootprintFeeds: Map<Timeframe, List<Candle>> = emptyMap()
    private var priorFootprintTape: OrderFlowSnapshot? = null
    private var priorFootprintClock: Long? = null

    fun update(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext? = null): PineResult? {
        val sample = liveSample(candles, realtime)
        if (sample.isEmpty()) {
            bars = emptyList(); committed = null; seeds = emptyMap(); lastResult = null
            recordRequests(null, rebuilt = true)
            return null
        }
        checkCancelled()
        val footprintFeeds = if (usesFootprint) security?.feeds.orEmpty().filterKeys { it.seconds < timeframe.seconds } else emptyMap()
        val tape = security?.footprintTape.takeIf { usesFootprint }
        val clock = security?.asOf?.let { if (security.replay) it else it / 1_000 }.takeIf { usesFootprint }
        if (usesFootprint && security != null) {
            val lower = pineFootprintFrame(timeframe)
            if (lower in lastRequested) security.requested.add(lower)
        }
        val footprintChanged = usesFootprint && (footprintFeeds != priorFootprintFeeds || tape != priorFootprintTape || clock != priorFootprintClock)
        val previousStart = bars.lastOrNull()?.timeMs ?: Long.MIN_VALUE
        val changedFootprintHistory = footprintChanged && (footprintFeeds.keys + priorFootprintFeeds.keys).any { frame ->
            val before = priorFootprintFeeds[frame].orEmpty()
            val after = footprintFeeds[frame].orEmpty()
            before !== after && before.takeWhile { it.timeMs < previousStart } != after.takeWhile { it.timeMs < previousStart }
        }
        priorFootprintFeeds = footprintFeeds
        priorFootprintTape = tape
        priorFootprintClock = clock
        if (changedFootprintHistory || script.securityTypes.isNotEmpty() && securityChanged(security))
            return rebuild(sample, realtime, lastConfirmed, security)
        val previous = bars
        if (previous.isEmpty() || realtime != live || sample.size < previous.size || sample.size > previous.size + 1 ||
            (sample !== previous && (0 until previous.lastIndex).any { sample[it] != previous[it] })) {
            return rebuild(sample, realtime, lastConfirmed, security)
        }

        if (sample.size == previous.size) {
            if (sample.last().timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed, security)
            if (!open) {
                if (sample != previous || realtime && !lastConfirmed || footprintChanged) return rebuild(sample, realtime, lastConfirmed, security)
                security?.requested?.addAll(lastRequested)
                security?.crossRequested?.addAll(lastCrossRequested)
                return lastResult
            }
            if (sample.last() == previous.last() && !lastConfirmed && !footprintChanged) {
                security?.requested?.addAll(lastRequested)
                security?.crossRequested?.addAll(lastCrossRequested)
                return lastResult
            }
            val runtime = requireNotNull(committed).checkpoint(sample, security)
            runtime.step(sample.lastIndex, PineBarState(realtime = true, new = false, confirmed = lastConfirmed, last = true), seeds)
            val nextSeeds = runtime.intrabarValues(seeds)
            val result = runtime.result()
            bars = sample
            seeds = nextSeeds
            open = !lastConfirmed
            if (lastConfirmed) committed = runtime
            lastResult = result
            recordRequests(security)
            return result
        }

        // Replay snapshots consist of history, so islast and islastconfirmedhistory must be
        // reevaluated when their right edge advances. Live sessions preserve their real-time state.
        if (!realtime) return rebuild(sample, realtime, lastConfirmed, security)
        // A new candle is evidence the previous one closed, even if no separate closing update arrived.
        if (sample[previous.lastIndex].timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed, security)
        var base = requireNotNull(committed)
        var carriedSeeds = seeds
        if (open) {
            val finalBars = sample.subList(0, sample.lastIndex)
            val closing = base.checkpoint(finalBars, security)
            closing.step(finalBars.lastIndex, PineBarState(realtime = true, new = false, confirmed = true, last = true), seeds)
            carriedSeeds = closing.intrabarValues(seeds)
            base = closing
        } else if (sample[previous.lastIndex] != previous.last()) {
            // A broker revised an already closed historical bar; reconstruct rather than keep stale state.
            return rebuild(sample, realtime, lastConfirmed, security)
        }
        val runtime = base.checkpoint(sample, security)
        val isOpen = realtime && !lastConfirmed
        runtime.step(sample.lastIndex, PineBarState(realtime = realtime, new = true, confirmed = !isOpen, last = true,
            lastConfirmedHistory = !isOpen && !realtime), carriedSeeds)
        val nextSeeds = runtime.intrabarValues(carriedSeeds)
        val result = runtime.result()
        bars = sample
        live = realtime
        open = isOpen
        committed = if (isOpen) base else runtime
        seeds = nextSeeds
        lastResult = result
        recordRequests(security)
        return result
    }

    /** Keep the live origin for a bounded batch of new bars. Moving it every bar would replay the whole window. */
    private fun liveSample(candles: List<Candle>, realtime: Boolean): List<Candle> {
        val recent = pineReplaySample(candles, historyLimit)
        if (!live || !realtime || bars.isEmpty() || recent.isEmpty() || recent.first().timeMs < bars.first().timeMs) return recent
        val origin = candles.binarySearchBy(bars.first().timeMs) { it.timeMs }
        if (origin == 0 && candles.size <= historyLimit + LIVE_HISTORY_HEADROOM) return candles
        if (origin >= 0) return if (candles.size - origin <= historyLimit + LIVE_HISTORY_HEADROOM) candles.subList(origin, candles.size) else recent

        // Some feeds trim their own oldest bar on every append. Retain only the still-overlapping prefix.
        val carried = bars.binarySearchBy(candles.first().timeMs) { it.timeMs }
        if (carried in 1..LIVE_HISTORY_HEADROOM && candles.size + carried in bars.size..minOf(bars.size + 1, historyLimit + LIVE_HISTORY_HEADROOM))
            return bars.subList(0, carried) + candles
        return recent
    }

    private fun securityChanged(next: PineSecurityContext?): Boolean {
        val previous = lastSecurity
        if (previous == null || next == null) return previous !== next
        val usesLower = lastRequested.any { it.seconds < timeframe.seconds } || lastCrossRequested.any { it.second.seconds < timeframe.seconds }
        return previous.regular != next.regular || previous.electronic != next.electronic || previous.replay != next.replay ||
            previous.replayPartialFrames != next.replayPartialFrames || previous.instruments != next.instruments ||
            (next.replay && previous.asOf != next.asOf) || (usesLower && previous.asOf?.div(1_000L) != next.asOf?.div(1_000L)) ||
            lastRequested.any { previous.feeds[it] != next.feeds[it] || previous.unavailable[it] != next.unavailable[it] } ||
            lastCrossRequested.any { previous.crossFeeds[it] != next.crossFeeds[it] || previous.crossUnavailable[it] != next.crossUnavailable[it] }
    }

    private fun recordRequests(security: PineSecurityContext?, rebuilt: Boolean = false) {
        lastSecurity = security
        if (rebuilt) {
            lastRequested = emptySet()
            lastCrossRequested = emptySet()
        }
        if (security != null) {
            security.requested.addAll(lastRequested)
            security.crossRequested.addAll(lastCrossRequested)
            lastRequested = security.requested.toSet()
            lastCrossRequested = security.crossRequested.toSet()
        }
    }

    private fun rebuild(sample: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext?): PineResult {
        val runtime = PineRuntime(script, sample, instrument, timeframe, foreground, background, lastConfirmed, inputs, checkCancelled, security)
        val isOpen = realtime && !lastConfirmed
        val continuing = realtime && live && open && bars.lastOrNull()?.timeMs == sample.lastOrNull()?.timeMs
        val realtimeStep = isOpen || continuing
        val historicalEnd = sample.lastIndex - if (realtimeStep) 1 else 0
        for (index in 0..historicalEnd) {
            checkCancelled()
            runtime.step(index, PineBarState(last = index == sample.lastIndex,
                lastConfirmedHistory = index == historicalEnd))
        }
        val base = runtime
        val priorSeeds = if (continuing) seeds else emptyMap()
        val resultRuntime = if (realtimeStep) base.checkpoint(sample, security).also {
            it.step(sample.lastIndex, PineBarState(realtime = true, new = !continuing, confirmed = lastConfirmed, last = true), priorSeeds)
        } else base
        val nextSeeds = if (isOpen) resultRuntime.intrabarValues(priorSeeds) else emptyMap()
        val result = resultRuntime.result()
        bars = sample
        live = realtime
        open = isOpen
        committed = if (isOpen) base else resultRuntime
        seeds = nextSeeds
        lastResult = result
        recordRequests(security, rebuilt = true)
        return result
    }
}
