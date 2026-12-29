package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderFlowSnapshot
import com.unitrading.broker.Timeframe

internal const val LIVE_HISTORY_HEADROOM = 256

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
    private val executionFrame: PineResolution? = null,
    private val budget: PineWorkBudget = PineWorkBudget(),
    private val chartBarCap: Int = Int.MAX_VALUE,
) {
    private enum class SecurityUpdate { UNCHANGED, OPEN_BAR, HISTORY }

    private val initialHistoryLimit = minOf(chartBarCap, script.initialHistoryLimit(timeframe, inputs))
    private val availableHistoryLimit = minOf(chartBarCap, maxOf(script.historyLimit(timeframe), initialHistoryLimit))
    val usesFootprint = script.usesFootprint
    val hasManyDeclarations = script.hasManyDeclarations
    fun chartContext(chart: PineChartContext) = script.chartContext(chart)
    private var bars: List<Candle> = emptyList()
    val evaluatedBars: List<Candle> get() = bars
    private var priorWindows: List<PineSecurityWindow>? = null
    private var confirmed = true
    private val indicatorTimeframe = script.declaredTimeframe?.takeUnless { it == PineResolution.fromChart(timeframe) }?.let {
        PineIndicatorTimeframe(script, instrument, timeframe, it, foreground, background, inputs, checkCancelled, budget, chartBarCap)
    }
    val historyLimit: Int = if (indicatorTimeframe == null) initialHistoryLimit else availableHistoryLimit

    // The chart has revoked the old worker's ownership. A parked session keeps no request
    // subscription, target cache or secondary repair checkpoint.
    internal fun parkForSwitch(): Long? {
        val runtime = committed ?: return null
        val output = lastResult ?: return null
        if (indicatorTimeframe != null || replayPrefix != null || usesTargets || !canCheckpoint ||
            script.usesIntrabarContext || seeds != PineIntrabarState.Empty || script.alertConditions.isNotEmpty() ||
            output.logs.isNotEmpty() || output.priceTables.isNotEmpty() || output.paneTables.isNotEmpty() ||
            output.drawings.isNotEmpty() || historyLimit > MAX_PINE_BARS) return null
        repair = null
        lastSecurity = null
        // A sub-list can retain an entire market publication and its previous revision.
        val rows = (bars as? PineBarSnapshot)?.retainedRows ?: bars.size
        return runtime.detachSecurity() + rows * 160L + output.marks.size * 384L +
            bars.size * (40L + output.plots.size * 24L + output.candlePlots.size * 80L + output.fills.size * 48L)
    }

    /** A switch must validate the exact displayed history, without rolling in a now-absent prefix. */
    internal fun matchesSwitch(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean,
        chart: PineChartContext): Boolean {
        if (bars.isEmpty() || live != realtime || chartContext(chart) != lastChart) return false
        val includeOpen = realtime && !lastConfirmed && initialHistoryLimit < availableHistoryLimit
        val sample = pineReplaySample(candles, historyLimit + if (includeOpen) 1 else 0)
        if (!open) return confirmed == lastConfirmed && sample == bars
        return sample.size >= bars.size && sample[bars.lastIndex].timeMs == bars.last().timeMs &&
            pineSamePrefix(bars, sample, bars.lastIndex)
    }

    private var live = false
    private var open = false
    private var committed: PineRuntime? = null
    private var replayPrefix: PineRuntime? = null
    // One bounded checkpoint. Mapped repairs additionally prove that every target
    // candle visible to its chart prefix is unchanged, including target warm-up rows.
    private class Repair(val runtime: PineRuntime, val next: Int, val capacity: Int, val source: List<Candle>,
        val chart: PineChartContext, val regular: Boolean, val electronic: Boolean, val replay: Boolean, val alert: Boolean,
        val targets: Map<Timeframe, List<Candle>>, val requested: Set<Timeframe>,
        val fixed: PineSecurityContext.FixedFeeds? = null)
    private var repair: Repair? = null
    private val canCheckpoint by lazy(LazyThreadSafetyMode.NONE) {
        executionFrame == null && !usesFootprint && !script.usesWallClock && !script.program.usesRightEdge &&
            !script.usesChartViewport && !script.hasManyDeclarations &&
            script.callBindings.values.none { it.name.startsWith("log.") || it.name.startsWith("request.") ||
                it.name == "math.random" || it.name == "alert" }
    }

    val usesTargets get() = script.securityTypes.isNotEmpty()
    fun sameLiveWindow(candles: List<Candle>): Boolean =
        live && open && bars.isNotEmpty() && candles.size == bars.size &&
            candles.last().timeMs == bars.last().timeMs && pineSamePrefix(bars, candles, bars.lastIndex)
    private var seeds = PineIntrabarState.Empty
    private var lastResult: PineResult? = null
    private var lastChart = PineChartContext()
    private var lastSecurity: PineSecurityContext? = null
    private var lastRequested: Set<Timeframe> = emptySet()
    private var lastCrossRequested: Set<Pair<String, Timeframe>> = emptySet()
    private var priorFootprintFeeds: Map<Timeframe, List<Candle>> = emptyMap()
    private var priorFootprintTape: OrderFlowSnapshot? = null
    private var priorFootprintClock: Long? = null
    // Advancing a live bar can preserve realtime-only state on the preceding bar.
    // Reuse a same-frame prefix only when it was built from historical bars.
    private var historicalPrefix = false
    private val canSkipLowerClock by lazy(LazyThreadSafetyMode.NONE) { script.canSkipLowerClock() }
    private val strictRequests = script.dynamicRequests && inputs[PINE_STRICT_REQUESTS_INPUT] == "true"

    private val mappedFrames by lazy(LazyThreadSafetyMode.NONE) {
        if (canCheckpoint && !strictRequests) script.fixedMappedFrames(timeframe) else emptySet()
    }
    private val canResumeLimited by lazy(LazyThreadSafetyMode.NONE) {
        script.usesRequestBarLimit && script.dynamicRequests && !strictRequests && executionFrame == null &&
            !usesFootprint && !script.usesWallClock && !script.program.usesRightEdge && !script.usesChartViewport &&
            script.callBindings.values.none { it.name.startsWith("log.") || it.name == "math.random" || it.name == "alert" }
    }

    private val canRepair get() = canCheckpoint && (!usesTargets || mappedFrames.isNotEmpty())

    fun update(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext? = null,
        executionWindows: List<PineSecurityWindow>? = null, chart: PineChartContext = PineChartContext.wholeFeed(candles)): PineResult? {
        val context = chartContext(chart)
        if (indicatorTimeframe != null) {
            val sample = pineReplaySample(candles, historyLimit)
            val result = indicatorTimeframe.update(sample, realtime, lastConfirmed, security, context)
            bars = sample
            return result
        }
        val data = security ?: if (strictRequests) PineSecurityContext(emptyMap()) else null
        if (strictRequests) data?.beginRequestHistory(lastSecurity)
        val cache = data?.targetCache
        return if (cache == null || script.securityTypes.isEmpty()) {
            updateBars(candles, realtime, lastConfirmed, data, executionWindows, context)
        } else cache.withTargetRollback {
            updateBars(candles, realtime, lastConfirmed, data, executionWindows, context)
        }
    }

    private fun updateBars(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext?,
        executionWindows: List<PineSecurityWindow>?, context: PineChartContext): PineResult? {
        budget.restart()
        val sample = if (executionWindows == null || initialHistoryLimit < availableHistoryLimit)
            liveSample(candles, realtime, lastConfirmed, canCarryPrefix = executionWindows == null)
        else pineReplaySample(candles, historyLimit)
        val windows = executionWindows?.let { it.subList(it.size - sample.size, it.size) }
        if (sample.isEmpty()) {
            bars = emptyList(); committed = null; seeds = PineIntrabarState.Empty; lastResult = null
            replayPrefix = null
            repair = null
            priorWindows = null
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
        val wallClockChanged = script.usesWallClock && security?.asOf != lastSecurity?.asOf
        val previousStart = bars.lastOrNull()?.timeMs ?: Long.MIN_VALUE
        val changedFootprintHistory = footprintChanged && (footprintFeeds.keys + priorFootprintFeeds.keys).any { frame ->
            val before = priorFootprintFeeds[frame].orEmpty()
            val after = footprintFeeds[frame].orEmpty()
            before !== after && before.takeWhile { it.timeMs < previousStart } != after.takeWhile { it.timeMs < previousStart }
        }
        priorFootprintFeeds = footprintFeeds
        priorFootprintTape = tape
        priorFootprintClock = clock
        // External publications can change a series without any change to the source candles.
        val external = security?.externalData ?: PineExternalData.Empty
        if (context != lastChart || (security?.alertCalculation == true) != (lastSecurity?.alertCalculation == true) ||
            external !== (lastSecurity?.externalData ?: PineExternalData.Empty) ||
            external !== PineExternalData.Empty && (security?.replay != lastSecurity?.replay ||
                external.visibilityChanged(lastSecurity?.asOf, security?.asOf)))
            return rebuild(sample, realtime, lastConfirmed, security, windows, context)
        val priorContext = lastSecurity
        if (priorContext?.usesMappedRequests == true && priorContext.replay && mappedFrames.isNotEmpty()) {
            // Chart replay delivers realtime=true and an open last candle between chart closes.
            val prefix = replayPrefix ?: committed.takeIf { open && historicalPrefix }
            if (prefix != null && realtime == live && windows == null && security?.replay == true &&
                canAdvanceMappedReplay(sample, priorContext, security)) {
                if (confirmed == lastConfirmed && priorContext.asOf == security.asOf && sample == bars &&
                    mappedFrames.all { priorContext.feeds[it] == security.feeds[it] }) {
                    security.requested.addAll(lastRequested)
                    return lastResult
                }
                return advanceReplay(sample, lastConfirmed, security, windows, prefix)
            }
            return rebuild(sample, realtime, lastConfirmed, security, windows)
        }
        val requestUpdate = if (script.securityTypes.isEmpty()) SecurityUpdate.UNCHANGED
            else securityUpdate(security, sample, realtime, lastConfirmed)
        if (changedFootprintHistory || requestUpdate == SecurityUpdate.HISTORY) {
            security?.executionMetrics?.reason = if (changedFootprintHistory) "足迹历史变化" else "跨周期历史变化"
            return rebuild(sample, realtime, lastConfirmed, security, windows)
        }
        val previous = bars
        val windowChanges = windows != null && (priorWindows == null ||
            (0 until minOf(previous.lastIndex, sample.size)).any { priorWindows?.get(it) != windows[it] })
        if (previous.isEmpty() || realtime != live || sample.size < previous.size ||
            script.usesRequestBarLimit && sample.size != previous.size ||
            windowChanges || !pineSamePrefix(previous, sample, previous.lastIndex)) {
            return rebuild(sample, realtime, lastConfirmed, security, windows)
        }

        if (sample.size == previous.size) {
            if (sample.last().timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed, security, windows)
            if (!open) {
                if (sample != previous || realtime && !lastConfirmed || footprintChanged || wallClockChanged ||
                    windows != null && (windows.lastOrNull() != priorWindows?.lastOrNull() || confirmed != lastConfirmed)) {
                    return if (lastConfirmed && replayPrefix != null && reusableReplay(security))
                        advanceReplay(sample, lastConfirmed, security, windows)
                    else rebuild(sample, realtime, lastConfirmed, security, windows)
                }
                security?.requested?.addAll(lastRequested)
                security?.crossRequested?.addAll(lastCrossRequested)
                return lastResult
            }
            if (sample.last() == previous.last() && !lastConfirmed && !footprintChanged && !wallClockChanged &&
                requestUpdate == SecurityUpdate.UNCHANGED &&
                windows?.lastOrNull() == priorWindows?.lastOrNull()) {
                // Advance the observed clock even when no prices changed, so late snapshots
                // are compared to the last observation rather than the last evaluation.
                if (security != null && (lastSecurity?.lowerHistoryLimit ?: 0) in 1..MAX_PINE_EXTENDED_BARS)
                    recordRequests(security)
                else {
                    security?.requested?.addAll(lastRequested)
                    security?.crossRequested?.addAll(lastCrossRequested)
                }
                return lastResult
            }
            security?.executionMetrics?.reason = if (lastConfirmed) "收线" else "更新当前柱"
            val runtime = requireNotNull(committed).checkpoint(sample, security, windows)
            runtime.step(sample.lastIndex, PineBarState(realtime = true, new = false, confirmed = lastConfirmed, last = true), seeds)
            val nextSeeds = runtime.intrabarValues(seeds)
            val result = runtime.result()
            bars = sample
            priorWindows = windows
            confirmed = lastConfirmed
            seeds = nextSeeds
            open = !lastConfirmed
            if (lastConfirmed) committed = runtime
            lastResult = result
            recordRequests(security)
            return result
        }

        if (sample[previous.lastIndex].timeMs != previous.last().timeMs) return rebuild(sample, realtime, lastConfirmed, security, windows)
        if (replayPrefix != null && lastConfirmed && reusableReplay(security))
            return advanceReplay(sample, lastConfirmed, security, windows)
        if (!realtime || replayPrefix != null) return rebuild(sample, realtime, lastConfirmed, security, windows)
        security?.executionMetrics?.reason = "追加新柱"
        historicalPrefix = false
        // A new candle is evidence the previous one closed, even if no separate closing update arrived.
        var base = requireNotNull(committed)
        var carriedSeeds = seeds
        if (open) {
            val finalBars = sample.subList(0, previous.size)
            val closing = base.checkpoint(finalBars, security, windows?.subList(0, finalBars.size))
            closing.step(finalBars.lastIndex, PineBarState(realtime = true, new = false, confirmed = true, last = true), seeds)
            carriedSeeds = closing.intrabarValues(seeds)
            base = closing
        } else if (sample[previous.lastIndex] != previous.last()) {
            // A broker revised an already closed historical bar; reconstruct rather than keep stale state.
            return rebuild(sample, realtime, lastConfirmed, security, windows)
        }
        var runtime = base.checkpoint(sample, security, windows)
        for (index in previous.size until sample.lastIndex) {
            checkCancelled()
            runtime.step(index, historicalPineBar, carriedSeeds)
            carriedSeeds = runtime.intrabarValues(carriedSeeds)
        }
        val isOpen = realtime && !lastConfirmed
        if (isOpen && previous.size < sample.lastIndex) {
            // The completed bars belong to the rollback baseline for the new open bar.
            base = runtime
            runtime = base.checkpoint(sample, security, windows)
        }
        runtime.step(sample.lastIndex, PineBarState(realtime = realtime, new = true, confirmed = !isOpen, last = true,
            lastConfirmedHistory = !isOpen && !realtime), carriedSeeds)
        val nextSeeds = runtime.intrabarValues(carriedSeeds)
        val result = runtime.result()
        bars = sample
        priorWindows = windows
        confirmed = lastConfirmed
        live = realtime
        open = isOpen
        committed = if (isOpen) base else runtime
        seeds = nextSeeds
        lastResult = result
        recordRequests(security)
        return result
    }

    /** Keep the live origin for a bounded batch of new bars. Moving it every bar would replay the whole window. */
    private fun liveSample(candles: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, canCarryPrefix: Boolean): List<Candle> {
        val openBar = realtime && !lastConfirmed && initialHistoryLimit < availableHistoryLimit
        val recent = pineReplaySample(candles, initialHistoryLimit + if (openBar) 1 else 0)
        val continuing = live && realtime || replayPrefix != null && lastSecurity?.usesMappedRequests != true
        if (!continuing || bars.isEmpty() || recent.isEmpty() || recent.first().timeMs < bars.first().timeMs) return recent
        val retainedLimit = minOf(chartBarCap, availableHistoryLimit + LIVE_HISTORY_HEADROOM)
        val origin = candles.binarySearchBy(bars.first().timeMs) { it.timeMs }
        if (origin == 0 && candles.size <= retainedLimit) return candles
        if (origin >= 0) return if (candles.size - origin <= retainedLimit) candles.subList(origin, candles.size)
            else pineReplaySample(candles, availableHistoryLimit)

        // Some feeds trim their own oldest bar on every append. Retain only the still-overlapping prefix.
        if (!canCarryPrefix) return pineReplaySample(candles, minOf(bars.size, availableHistoryLimit))
        val carried = bars.binarySearchBy(candles.first().timeMs) { it.timeMs }
        val maxCarry = if (initialHistoryLimit == availableHistoryLimit) LIVE_HISTORY_HEADROOM else retainedLimit - candles.size
        if (carried in 1..maxCarry && candles.size + carried in bars.size..retainedLimit)
            return bars.subList(0, carried) + candles
        return if (carried > 0) pineReplaySample(candles, availableHistoryLimit) else recent
    }

    /**
     * The last input row must be visible and inside the open parent bar in both snapshots.
     * No historical parent may overlap it. Appending is safe only when it does not shift
     * any request's calc_bars_count window. A missing bar, repair or rewind takes the
     * ordinary rebuild path. Clock movement alone cannot change an already visible row
     * of a stateless expression.
     */
    private fun lowerUpdate(previous: PineSecurityContext, next: PineSecurityContext,
        sample: List<Candle>, frame: Timeframe): SecurityUpdate {
        if (sample.size != bars.size || sample.last().timeMs != bars.last().timeMs ||
            previous.unavailable[frame] != next.unavailable[frame]) return SecurityUpdate.HISTORY
        val before = previous.feeds[frame]
        val after = next.feeds[frame]
        val oldTime = previous.asOf ?: return SecurityUpdate.HISTORY
        val now = next.asOf ?: return SecurityUpdate.HISTORY
        if (before.isNullOrEmpty() || after.isNullOrEmpty() || now < oldTime ||
            after.size < before.size || after.size > before.size + 1) return SecurityUpdate.HISTORY
        val parent = next.chartWindow(sample, sample.lastIndex, timeframe, instrument)
        val oldWindow = pineSecurityWindow(before.last(), frame, instrument, next.regular, next.electronic)
        val current = pineSecurityWindow(after.last(), frame, instrument, next.regular, next.electronic)
        if (oldTime < oldWindow.start || now < current.start || now >= parent.end ||
            oldWindow.start < parent.start || current.end > parent.end ||
            sample.size > 1 && next.chartWindow(sample, sample.lastIndex - 1, timeframe, instrument).end > parent.start)
            return SecurityUpdate.HISTORY
        if (after.size == before.size) {
            if (oldWindow != current || !pineSamePrefix(before, after, before.lastIndex)) return SecurityUpdate.HISTORY
            if (before.last() == after.last()) {
                val tick = oldTime / 1000L != now / 1000L
                return if (tick && (!canSkipLowerClock || seeds != PineIntrabarState.Empty ||
                    !lastResult?.alertCalls.isNullOrEmpty() || !lastResult?.logs.isNullOrEmpty()))
                    SecurityUpdate.OPEN_BAR else SecurityUpdate.UNCHANGED
            }
            if (now >= current.end) return SecurityUpdate.HISTORY
        } else if (after.size > previous.lowerHistoryLimit || current.start < oldWindow.end ||
            !pineSamePrefix(before, after, before.size)) return SecurityUpdate.HISTORY
        return SecurityUpdate.OPEN_BAR
    }

    private fun securityUpdate(next: PineSecurityContext?, sample: List<Candle>, realtime: Boolean, lastConfirmed: Boolean): SecurityUpdate {
        val previous = lastSecurity
        if (previous == null || next == null)
            return if (previous === next) SecurityUpdate.UNCHANGED else SecurityUpdate.HISTORY
        val usesLower = lastRequested.any { it.seconds < timeframe.seconds } || lastCrossRequested.any { it.second.seconds < timeframe.seconds }
        val clockChanged = previous.asOf?.div(1_000L) != next.asOf?.div(1_000L)
        if (previous.regular != next.regular || previous.electronic != next.electronic || previous.replay != next.replay ||
            previous.replayPartialFrames != next.replayPartialFrames || previous.instruments != next.instruments ||
            previous.replayCrossPartialFrames != next.replayCrossPartialFrames ||
            (next.replay && previous.usesMappedRequests && previous.asOf != next.asOf) ||
            previous.usesNestedRequests && clockChanged ||
            previous.nestedRequestsUseChartSource && sample != bars) {
            return SecurityUpdate.HISTORY
        }
        if (usesLower && live && open && realtime && !lastConfirmed && !next.replay &&
            !usesFootprint && !script.usesWallClock && executionFrame == null &&
            !previous.usesNestedRequests && previous.lowerHistoryLimit in 1..MAX_PINE_EXTENDED_BARS &&
            lastCrossRequested.isEmpty() && lastRequested.size == 1) {
            return lowerUpdate(previous, next, sample, lastRequested.single())
        }
        if (usesLower && clockChanged) return SecurityUpdate.HISTORY
        // Even unchanged OHLCV can publish a newly confirmed target. This matters for
        // gaps_on when the target ends before an unaligned chart interval closes.
        val boundary = previous.targetClose
        var update = if (boundary != null && live && open && realtime && !next.replay &&
            next.asOf != null && next.asOf >= boundary) SecurityUpdate.OPEN_BAR else SecurityUpdate.UNCHANGED
        for (key in lastCrossRequested) {
            if (previous.crossUnavailable[key] != next.crossUnavailable[key]) return SecurityUpdate.HISTORY
            val before = previous.crossFeeds[key]
            val after = next.crossFeeds[key]
            if (before == after) continue
            val targetInstrument = next.instruments.firstOrNull { it.symbol == key.first } ?: return SecurityUpdate.HISTORY
            val frame = key.second
            if (!live || !open || !realtime || next.replay || usesLower || previous.usesNestedRequests ||
                usesFootprint || script.usesWallClock || executionFrame != null || sample.size != bars.size ||
                sample.last().timeMs != bars.last().timeMs || frame.seconds < timeframe.seconds || frame.isDaily ||
                previous.previousBarsCanSeeDeveloping(frame) || before.isNullOrEmpty() || after.isNullOrEmpty() ||
                before.size != after.size || before.last().timeMs != after.last().timeMs ||
                !pineSamePrefix(before, after, before.lastIndex)) return SecurityUpdate.HISTORY
            val beforeClock = previous.asOf ?: return SecurityUpdate.HISTORY
            val now = next.asOf ?: return SecurityUpdate.HISTORY
            val changed = pineSecurityWindow(after.last(), frame, targetInstrument, next.regular, next.electronic)
            // A same-frame tick, including the closing tick, can only affect the current
            // chart bar when both feeds cover exactly the same non-overlapping interval.
            if (beforeClock < changed.start || now < beforeClock) return SecurityUpdate.HISTORY
            if (frame == timeframe) {
                val current = next.chartWindow(sample, sample.lastIndex, timeframe, instrument)
                if (!historicalPrefix || current != changed || beforeClock >= changed.end || now > changed.end ||
                    sample.size > 1 && next.chartWindow(sample, sample.lastIndex - 1, timeframe, instrument).end > changed.start)
                    return SecurityUpdate.HISTORY
            } else if (now >= changed.end || sample.size > 1 &&
                changed.end <= next.chartWindow(sample, sample.lastIndex - 1, timeframe, instrument).end) return SecurityUpdate.HISTORY
            update = SecurityUpdate.OPEN_BAR
        }
        for (frame in lastRequested) {
            if (previous.unavailable[frame] != next.unavailable[frame]) return SecurityUpdate.HISTORY
            val before = previous.feeds[frame]
            val after = next.feeds[frame]
            if (before == after) continue
            // A single publication can replace the unconfirmed target with its final
            // price and append the next bar. Close the old chart bar from its saved
            // rollback state so that the previous varip ticks are not lost to a replay.
            if (live && open && realtime && !next.replay && executionFrame == null &&
                !usesFootprint && !script.usesWallClock && !previous.usesNestedRequests &&
                frame.seconds > timeframe.seconds && !frame.isDaily && !previous.previousBarsCanSeeDeveloping(frame) &&
                sample.size == bars.size + 1 && sample[bars.lastIndex].timeMs == bars.last().timeMs &&
                !before.isNullOrEmpty() && after != null && after.size in before.size..before.size + 1 &&
                before.last().timeMs == after[before.lastIndex].timeMs && pineSamePrefix(before, after, before.lastIndex)) {
                val target = pineSecurityWindow(before.last(), frame, instrument, next.regular, next.electronic)
                val closing = next.chartWindow(sample, bars.lastIndex, timeframe, instrument)
                if (target.end == closing.end && previous.asOf != null && previous.asOf in target.start until target.end &&
                    next.asOf != null && next.asOf >= target.end && sample.last().timeMs >= target.end &&
                    (after.size == before.size || after.last().timeMs >= target.end) &&
                    (bars.size == 1 || next.chartWindow(sample, bars.lastIndex - 1, timeframe, instrument).end <= closing.start)) {
                    update = SecurityUpdate.OPEN_BAR
                    continue
                }
            }
            if (live && realtime && !next.replay && executionFrame == null &&
                frame.seconds > timeframe.seconds && !previous.previousBarsCanSeeDeveloping(frame) &&
                before != null && after != null && after.size > before.size && pineSamePrefix(before, after, before.size)) {
                val committedIndex = minOf(if (open) bars.lastIndex - 1 else bars.lastIndex, sample.lastIndex)
                val committedEnd = if (committedIndex < 0) Long.MIN_VALUE
                    else next.chartWindow(sample, committedIndex, timeframe, instrument).end
                val firstNew = pineSecurityWindow(after[before.size], frame, instrument, next.regular, next.electronic)
                if (firstNew.start >= committedEnd) {
                    update = SecurityUpdate.OPEN_BAR
                    continue
                }
            }
            if (!live || !open || !realtime || next.replay || usesFootprint || script.usesWallClock ||
                executionFrame != null || sample.size != bars.size || sample.last().timeMs != bars.last().timeMs ||
                frame.seconds <= timeframe.seconds || previous.previousBarsCanSeeDeveloping(frame, sameGrid = true) ||
                before.isNullOrEmpty() || after.isNullOrEmpty() || before.size != after.size ||
                before.last().timeMs != after.last().timeMs || !pineSamePrefix(before, after, before.lastIndex)) {
                return SecurityUpdate.HISTORY
            }
            // With lookahead off, closed chart bars can only have read completed target candles.
            val changedEnd = pineSecurityWindow(after.last(), frame, instrument, next.regular, next.electronic).end
            if (sample.size > 1 && changedEnd <= next.chartWindow(sample, sample.lastIndex - 1, timeframe, instrument).end)
                return SecurityUpdate.HISTORY
            update = SecurityUpdate.OPEN_BAR
        }
        return update
    }

    private fun reusableReplay(security: PineSecurityContext?): Boolean =
        security?.replay == true && (!security.usesMappedRequests || mappedFrames.isNotEmpty()) && executionFrame == null &&
            !usesFootprint && !script.usesWallClock && !script.program.usesRightEdge

    private fun targetPrefix(sample: List<Candle>, count: Int, security: PineSecurityContext?): Map<Timeframe, List<Candle>>? {
        if (!usesTargets) return emptyMap()
        if (security == null || count == 0) return null
        val cutoff = security.chartWindow(sample, count - 1, timeframe, instrument).end
        return security.confirmedTargetPrefix(mappedFrames, instrument, cutoff)
    }

    // Never reuse the old replay edge itself. Its target may have been a developing
    // candle, whereas interior historical rows can see only confirmed target closes.
    private fun canAdvanceMappedReplay(sample: List<Candle>, previous: PineSecurityContext, next: PineSecurityContext): Boolean {
        if (next.asOf == null || previous.asOf == null || next.asOf < previous.asOf ||
            previous.regular != next.regular || previous.electronic != next.electronic ||
            previous.instruments != next.instruments || previous.replayPartialFrames != next.replayPartialFrames ||
            sample.size < bars.size || sample[bars.lastIndex].timeMs != bars.last().timeMs ||
            !pineSamePrefix(bars, sample, bars.lastIndex)) return false
        val prefix = targetPrefix(bars, bars.lastIndex, previous) ?: return false
        return prefix == targetPrefix(sample, bars.lastIndex, next)
    }

    private fun replayLast(base: PineRuntime, sample: List<Candle>, security: PineSecurityContext?,
        windows: List<PineSecurityWindow>?): PineRuntime =
        base.checkpoint(sample, security, windows).also {
            it.step(sample.lastIndex, PineBarState(last = true, lastConfirmedHistory = true))
        }

    private fun advanceReplay(sample: List<Candle>, lastConfirmed: Boolean, security: PineSecurityContext?,
        windows: List<PineSecurityWindow>?, mapped: PineRuntime? = null): PineResult {
        security?.executionMetrics?.reason = if (mapped != null) "跨周期回放续算" else "回放续算"
        val prefix = mapped ?: requireNotNull(replayPrefix)
        val start = bars.lastIndex
        // The old right edge becomes an interior historical bar during forward replay.
        val base = if (start == sample.lastIndex) prefix else prefix.checkpoint(sample, security, windows).also { runtime ->
            for (index in start until sample.lastIndex) {
                checkCancelled()
                runtime.step(index, historicalPineBar)
            }
        }
        val isOpen = mapped != null && live && !lastConfirmed
        val continuing = mapped != null && live && open && start == sample.lastIndex
        val priorSeeds = if (continuing) seeds else PineIntrabarState.Empty
        val runtime = if (isOpen || continuing) base.checkpoint(sample, security, windows).also {
            it.step(sample.lastIndex, PineBarState(realtime = true, new = !continuing, confirmed = lastConfirmed, last = true), priorSeeds)
        } else replayLast(base, sample, security, windows)
        val nextSeeds = if (isOpen) runtime.intrabarValues(priorSeeds) else PineIntrabarState.Empty
        val result = runtime.result()
        bars = sample
        priorWindows = windows
        confirmed = lastConfirmed
        open = isOpen
        historicalPrefix = isOpen
        seeds = nextSeeds
        committed = base.takeIf { isOpen }
        replayPrefix = base.takeIf { !isOpen && reusableReplay(security) }
        lastResult = result
        recordRequests(security)
        return result
    }

    private fun recordRequests(security: PineSecurityContext?, rebuilt: Boolean = false) {
        if (!rebuilt && security != null) lastSecurity?.let(security::retainHistoricalRequests)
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

    private fun rebuild(sample: List<Candle>, realtime: Boolean, lastConfirmed: Boolean, security: PineSecurityContext?,
        windows: List<PineSecurityWindow>?, chart: PineChartContext = lastChart): PineResult {
        if (strictRequests) security?.beginRequestHistory(null)
        val bounded = sample.size in 512..(MAX_PINE_BARS + LIVE_HISTORY_HEADROOM) && windows == null &&
            (security?.externalData ?: PineExternalData.Empty) === PineExternalData.Empty
        val eligible = bounded && canRepair
        val limited = bounded && realtime && canResumeLimited && security != null && !security.replay &&
            !security.alertCalculation && security.asOf != null
        val prior = repair?.takeIf {
            (if (it.fixed != null) limited else eligible) && it.capacity <= sample.size && sample.size - it.next <= 256 &&
                it.chart == chart && it.regular == (security?.regular == true) &&
                it.electronic == (security?.electronic == true) && it.replay == (security?.replay == true) &&
                it.alert == (security?.alertCalculation == true) && pineSamePrefix(it.source, sample, it.next) &&
                (if (it.fixed != null) security?.matches(it.fixed) == true
                 else it.targets == targetPrefix(sample, it.next, security))
        }
        if (prior != null && prior.requested.isNotEmpty()) security?.restoreMappedRequests(prior.requested)
        prior?.fixed?.let { security?.restore(it) }
        val start = prior?.next ?: 0
        var saved = prior
        var runtime = prior?.runtime?.checkpoint(sample, security, windows) ?:
            PineRuntime(script, sample, instrument, timeframe, foreground, background, lastConfirmed, inputs, checkCancelled,
                security, frameResolution = executionFrame, frameWindows = windows, chartContext = chart, budget = budget)
        security?.executionMetrics?.let {
            if (prior?.fixed != null) it.reason = "复用跨周期历史"
            else if (prior != null) it.reason = "局部历史修正"
            else if (bars.isEmpty()) it.reason = "首次加载"
            else if (it.reason == "更新当前柱") it.reason = "历史或环境变化"
        }
        val isOpen = realtime && !lastConfirmed
        val continuing = chart == lastChart && realtime && live && open && bars.lastOrNull()?.timeMs == sample.lastOrNull()?.timeMs
        val realtimeStep = isOpen || continuing
        val retainReplay = !realtimeStep && reusableReplay(security)
        val historicalEnd = sample.lastIndex - if (realtimeStep || retainReplay) 1 else 0
        val lastConfirmedHistory = when {
            retainReplay -> sample.lastIndex
            executionFrame != null && !lastConfirmed -> minOf(historicalEnd, sample.lastIndex - 1)
            else -> historicalEnd
        }
        for (index in start..historicalEnd) {
            checkCancelled()
            // The old last-confirmed-history candle and the old right edge both
            // change meaning on append. Re-evaluate them from the preceding snapshot.
            if (limited && saved == null && index == sample.size - 2) {
                val fixed = security?.fixedFeeds()
                if (fixed != null) {
                    val prefix = runtime
                    runtime = prefix.checkpoint(sample, security, windows)
                    val bytes = prefix.detachSecurity() + fixed.bytes + index * 112L
                    val allowance = security.targetCache?.chartPrefixBudget ?: (12L * 1024 * 1024)
                    if (bytes <= allowance) {
                        saved = Repair(prefix, index, sample.size, sample.take(index), chart, security.regular,
                            security.electronic, false, false, emptyMap(), emptySet(), fixed)
                    }
                }
            } else if (eligible && saved == null && index == sample.size - 128) {
                val targets = targetPrefix(sample, index, security)
                if (targets != null) {
                    val prefix = runtime
                    runtime = prefix.checkpoint(sample, security, windows)
                    // Drop the old publication, expression cache and any unrelated feeds.
                    val bytes = prefix.detachSecurity() + targets.values.sumOf { it.size * 80L }
                    if (!usesTargets || bytes <= 12L * 1024 * 1024) {
                        saved = Repair(prefix, index, sample.size, sample.take(index), chart, security?.regular == true,
                            security?.electronic == true, security?.replay == true, security?.alertCalculation == true,
                            targets.mapValues { it.value.toList() }, if (usesTargets) security?.requested.orEmpty().toSet() else emptySet())
                    }
                }
            }
            val last = index == sample.lastIndex
            val lastHistory = index == lastConfirmedHistory
            runtime.step(index, if (!last && !lastHistory) historicalPineBar else PineBarState(
                last = last, confirmed = executionFrame == null || !last || lastConfirmed, lastConfirmedHistory = lastHistory))
        }
        val base = runtime
        val priorSeeds = if (continuing) seeds else PineIntrabarState.Empty
        val resultRuntime = if (realtimeStep) base.checkpoint(sample, security, windows).also {
            it.step(sample.lastIndex, PineBarState(realtime = true, new = !continuing, confirmed = lastConfirmed, last = true), priorSeeds)
        } else if (retainReplay) replayLast(base, sample, security, windows) else base
        val nextSeeds = if (isOpen) resultRuntime.intrabarValues(priorSeeds) else PineIntrabarState.Empty
        val result = resultRuntime.result()
        bars = sample
        priorWindows = windows
        confirmed = lastConfirmed
        live = realtime
        open = isOpen
        replayPrefix = base.takeIf { retainReplay && reusableReplay(security) }
        historicalPrefix = isOpen
        committed = if (replayPrefix != null) null else if (isOpen) base else resultRuntime
        seeds = nextSeeds
        lastResult = result
        lastChart = chart
        repair = saved
        recordRequests(security, rebuilt = true)
        return result
    }
}
