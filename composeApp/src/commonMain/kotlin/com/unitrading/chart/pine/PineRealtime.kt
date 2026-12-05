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

    fun update(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean): PineResult? {
        val sample = pineReplaySample(candles).toList()
        if (sample.isEmpty()) {
            bars = emptyList(); committed = null; seeds = emptyMap(); lastResult = null
            return null
        }
        checkCancelled()
        val previous = bars
        if (previous.isEmpty() || realtime != live || sample.size < previous.size || sample.size > previous.size + 1 ||
            sample.take(previous.lastIndex) != previous.dropLast(1)) {
            return rebuild(sample, realtime, lastConfirmed)
        }

        if (sample.size == previous.size) {
            if (sample.last().timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed)
            if (!open) {
                if (sample != previous || realtime && !lastConfirmed) return rebuild(sample, realtime, lastConfirmed)
                return lastResult
            }
            if (sample.last() == previous.last() && !lastConfirmed) return lastResult
            val runtime = requireNotNull(committed).checkpoint(sample)
            runtime.step(sample.lastIndex, PineBarState(realtime = true, new = false, confirmed = lastConfirmed, last = true), seeds)
            val nextSeeds = runtime.intrabarValues(seeds)
            val result = runtime.result()
            bars = sample
            seeds = nextSeeds
            open = !lastConfirmed
            if (lastConfirmed) committed = runtime
            lastResult = result
            return result
        }

        // Replay snapshots consist of history, so islast and islastconfirmedhistory must be
        // reevaluated when their right edge advances. Live sessions preserve their real-time state.
        if (!realtime) return rebuild(sample, realtime, lastConfirmed)
        // A new candle is evidence the previous one closed, even if no separate closing update arrived.
        if (sample[previous.lastIndex].timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed)
        var base = requireNotNull(committed)
        var carriedSeeds = seeds
        if (open) {
            val finalBars = sample.dropLast(1)
            val closing = base.checkpoint(finalBars)
            closing.step(finalBars.lastIndex, PineBarState(realtime = true, new = false, confirmed = true, last = true), seeds)
            carriedSeeds = closing.intrabarValues(seeds)
            base = closing
        } else if (sample[previous.lastIndex] != previous.last()) {
            // A broker revised an already closed historical bar; reconstruct rather than keep stale state.
            return rebuild(sample, realtime, lastConfirmed)
        }
        val runtime = base.checkpoint(sample)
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
        return result
    }

    private fun rebuild(sample: List<Candle>, realtime: Boolean, lastConfirmed: Boolean): PineResult {
        val runtime = PineRuntime(script, sample, instrument, timeframe, foreground, background, lastConfirmed, inputs, checkCancelled)
        val isOpen = realtime && !lastConfirmed
        val historicalEnd = sample.lastIndex - if (isOpen) 1 else 0
        for (index in 0..historicalEnd) {
            checkCancelled()
            runtime.step(index, PineBarState(last = index == sample.lastIndex,
                lastConfirmedHistory = index == historicalEnd))
        }
        val base = runtime
        val resultRuntime = if (isOpen) base.checkpoint(sample).also {
            it.step(sample.lastIndex, PineBarState(realtime = true, new = true, confirmed = false, last = true))
        } else base
        val nextSeeds = if (isOpen) resultRuntime.intrabarValues(emptyMap()) else emptyMap()
        val result = resultRuntime.result()
        bars = sample
        live = realtime
        open = isOpen
        committed = base
        seeds = nextSeeds
        lastResult = result
        return result
    }
}
