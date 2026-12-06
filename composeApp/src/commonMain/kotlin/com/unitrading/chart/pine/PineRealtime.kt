package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe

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
    private var bars: List<Candle> = emptyList()
    private var live = false
    private var open = false
    private var committed: PineRuntime? = null
    private var seeds: Map<String, PineIntrabarValue> = emptyMap()
    private var lastResult: PineResult? = null
    private var lastFeeds: Map<Timeframe, List<Candle>>? = null
    private var lastRequested: Set<Timeframe> = emptySet()
    private var lastCrossRequested: Set<Pair<String, Timeframe>> = emptySet()
    private var lastSecurityOptions: List<Any>? = null

    fun update(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext? = null): PineResult? {
        val sample = pineReplaySample(candles).toList()
        if (sample.isEmpty()) {
            bars = emptyList(); committed = null; seeds = emptyMap(); lastResult = null
            return null
        }
        checkCancelled()
        val options = security?.let {
            val clock = if (it.replay) it.asOf else if ((lastRequested.any { it.seconds < timeframe.seconds } || lastCrossRequested.any { it.second.seconds < timeframe.seconds })) it.asOf?.div(1000L) else null
            listOf(it.regular, it.electronic, it.replay, it.replayPartialFrames, it.unavailable, it.crossFeeds, it.crossUnavailable, it.instruments, clock ?: -1L)
        }
        if (script.securityTypes.isNotEmpty() && (lastFeeds != security?.feeds || lastSecurityOptions != options)) {
            val result = rebuild(sample, realtime, lastConfirmed, security)
            lastFeeds = security?.feeds; lastSecurityOptions = options; lastRequested = security?.requested?.toSet().orEmpty()
            lastCrossRequested = security?.crossRequested?.toSet().orEmpty()
            return result
        }
        val previous = bars
        if (previous.isEmpty() || realtime != live || sample.size < previous.size || sample.size > previous.size + 1 ||
            sample.take(previous.lastIndex) != previous.dropLast(1)) {
            return rebuild(sample, realtime, lastConfirmed, security)
        }

        if (sample.size == previous.size) {
            if (sample.last().timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed, security)
            if (!open) {
                if (sample != previous || realtime && !lastConfirmed) return rebuild(sample, realtime, lastConfirmed, security)
                security?.requested?.addAll(lastRequested)
                security?.crossRequested?.addAll(lastCrossRequested)
                return lastResult
            }
            if (sample.last() == previous.last() && !lastConfirmed) {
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
            lastRequested = security?.requested?.toSet().orEmpty()
            lastCrossRequested = security?.crossRequested?.toSet().orEmpty()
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
            val finalBars = sample.dropLast(1)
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
        lastRequested = security?.requested?.toSet().orEmpty()
        lastCrossRequested = security?.crossRequested?.toSet().orEmpty()
        return result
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
        lastRequested = security?.requested?.toSet().orEmpty()
        lastCrossRequested = security?.crossRequested?.toSet().orEmpty()
        return result
    }
}
