package com.unitrading.chart

import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.chart.pine.PineRealtimeSession
import com.unitrading.chart.pine.PineScript
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** Each interpreter has exactly one owner. A parked interpreter holds no old coroutine or chart feed. */
internal class PineChartSession(script: PineScript, context: ChartPineState.Context, definition: ChartPineState.Script) {
    private var owner: Job? = null
    private val calendar = CmeTradingCalendars.snapshots.value
    val calendarMatches get() = calendar === CmeTradingCalendars.snapshots.value
    val title = script.title
    val session = PineRealtimeSession(script, context.instrument, context.frame, context.foreground, context.background,
        definition.inputs, checkCancelled = { checkNotNull(owner).ensureActive() },
        chartBarCap = if (context.phone) PHONE_PINE_BARS else Int.MAX_VALUE)

    fun bind(job: Job) { owner = job }
    fun park(): Long? {
        owner = null
        return if (calendarMatches) session.parkForSwitch() else null
    }
}

/**
 * The worker publishes the interpreter only between successful updates. On a switch the chart
 * cancels its job before claiming the idle slot. A racing update either withdraws the session
 * first (no reuse) or observes cancellation before reading any mutable interpreter state.
 */
internal class PineSwitchSlot(initial: PineChartSession?) {
    private val idle = MutableStateFlow(initial)
    fun withdraw(): PineChartSession? = idle.getAndUpdate { null }
    fun release(value: PineChartSession) { idle.value = value }
}

/** Chart-local, UI-owned. Neither cached results nor old jobs are published to the next context. */
internal class PineChartSwitches {
    private data class Key(val context: ChartPineState.Context, val script: ChartPineState.Script)
    private class Entry(val interpreter: PineChartSession, val bytes: Long)
    private val parked = linkedMapOf<Key, Entry>()

    fun clear() = parked.clear()

    fun keep(scripts: List<ChartPineState.Script>) {
        parked.keys.removeAll { it.script !in scripts }
    }

    fun take(context: ChartPineState.Context, script: ChartPineState.Script): PineSwitchSlot =
        PineSwitchSlot(parked.remove(Key(context, script))?.interpreter)

    fun save(context: ChartPineState.Context, next: ChartPineState.Context, script: ChartPineState.Script, slot: PineSwitchSlot) {
        val interpreter = slot.withdraw() ?: return
        val bytes = interpreter.park() ?: return
        val cost = bytes + 8192L + 8L * (script.source.length + script.libraries.values.sumOf { it.length })
        val budget = (if (context.phone) 4 else 16) * 1024L * 1024L
        if (cost > budget) return
        parked[Key(context, script)] = Entry(interpreter, cost)
        val limit = if (context.phone) 2 else 8
        // The destination is claimed later in the same UI turn. Do not evict it on the way in.
        while (parked.size > limit || parked.values.sumOf { it.bytes } > budget)
            parked.remove(parked.keys.firstOrNull { it.context != next } ?: parked.keys.first())
    }
}
