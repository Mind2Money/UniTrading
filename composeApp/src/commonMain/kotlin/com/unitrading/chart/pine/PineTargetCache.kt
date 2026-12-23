package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument

internal typealias PineTargetSeries = Pair<List<PineSecurityWindow>, List<Any?>>

internal data class PineTargetPlan(val script: PineScript, val nested: Boolean, val intrabar: Boolean,
    val incremental: Boolean = false)

internal data class PineTargetCheckpoint(val runtime: PineRuntime, val nextBar: Int, val seeds: PineIntrabarState,
    val estimatedBytes: Long,
    // An optional calculation cache shares the runtime's immutable full feed. A varip checkpoint
    // carries observable tick state and must take priority over these disposable calculations.
    val calculationFeed: List<Candle>? = null)

internal data class PineTargetEvaluation(val series: PineTargetSeries, val checkpoint: PineTargetCheckpoint? = null)

internal data class PineTargetSite(
    val scope: String, val call: Int, val resolution: PineResolution, val intrabars: Boolean, val symbol: String,
    val barsCount: Int = 0, val heikinAshi: Boolean = false,
)

internal data class PineTargetSignature(
    val script: PineScript, val instrument: Instrument, val regular: Boolean, val electronic: Boolean,
    val confirmed: Boolean, val foreground: Int, val background: Int, val inputs: Map<String, String>, val replay: Boolean,
    val mainTickerId: String, val mainPeriod: String, val alertCalculation: Boolean = false,
)

/** A single chart script owns this cache, and accesses it from its sequential background worker. */
internal class PineTargetCache(private val checkpointBudgetBytes: Long = 8L * 1024 * 1024) {
    private data class Entry(val signature: PineTargetSignature, val candles: List<Candle>, val evaluation: PineTargetEvaluation,
        val cost: Long, val clock: Long?, val lostCheckpoint: Boolean)
    private val entries = linkedMapOf<PineTargetSite, Entry>()
    private var used = 0L
    var checkpointBytes = 0L
        private set
    var hits = 0L
        private set
    var misses = 0L
        private set
    var evictions = 0L
        private set
    private var planScript: PineScript? = null
    private val plans = linkedMapOf<Pair<String, Int>, PineTargetPlan>()

    fun plan(script: PineScript, site: Pair<String, Int>, compute: () -> PineTargetPlan): PineTargetPlan {
        if (planScript !== script) {
            clear()
            planScript = script
        }
        val plan = plans.remove(site) ?: compute()
        plans[site] = plan
        if (plans.size > 32) plans.remove(plans.keys.first())
        return plan
    }

    fun clear() {
        entries.clear()
        plans.clear()
        planScript = null
        used = 0L
        checkpointBytes = 0L
    }

    fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>, asOf: Long?,
        checkpointLost: () -> Unit,
        compute: (PineTargetEvaluation?) -> PineTargetEvaluation): PineTargetSeries {
        val current = entries[site]
        val savedClock = current?.clock
        if (!signature.replay && current != null && savedClock != null && asOf != null && asOf < savedClock &&
            current.signature.copy(confirmed = signature.confirmed) == signature) {
            // Evaluate a late snapshot independently. It must never replace the current realtime state.
            misses++
            return compute(null).series
        }
        val hit = entries.remove(site)
        if (hit != null) {
            if (hit.signature == signature && hit.candles == candles && (hit.evaluation.checkpoint == null || asOf != null)) {
                hits++
                entries[site] = if (asOf == hit.clock) hit else hit.copy(clock = asOf)
                if (hit.lostCheckpoint) checkpointLost()
                return hit.evaluation.series
            }
            used -= hit.cost
            checkpointBytes -= hit.evaluation.checkpoint?.estimatedBytes ?: 0L
        }
        misses++
        // Only this call, symbol and resolution own the checkpoint. A history repair or
        // shifted warmup window must rebuild before the changed confirmed bar is read.
        val prior = hit?.takeIf { entry ->
            val checkpoint = entry.evaluation.checkpoint ?: return@takeIf false
            if (asOf == null || asOf < (entry.clock ?: Long.MIN_VALUE) || entry.signature.copy(confirmed = signature.confirmed) != signature)
                return@takeIf false
            if (candles.size < entry.candles.size || candles[entry.candles.lastIndex].timeMs != entry.candles.last().timeMs)
                return@takeIf false
            fun offset(size: Int) = if (site.barsCount == 0) 0 else maxOf(0, size - site.barsCount)
            val start = offset(candles.size)
            start == offset(entry.candles.size) && (start until start + checkpoint.nextBar).all { candles[it] == entry.candles[it] }
        }
        val result = compute(prior?.evaluation)
        val checkpoint = result.checkpoint
        val snapshot = checkpoint?.calculationFeed
        val optional = snapshot != null
        val oversized = checkpoint != null && checkpoint.estimatedBytes > checkpointBudgetBytes
        // A shared feed is already charged in parkTargetState. Count a separate copy only when needed.
        val shared = snapshot?.takeUnless { oversized }
        val cost = (if (shared == null) candles.size.toLong() else 0L) + result.series.second.sumOf(::pineSecurityValueCost)
        val lost = !optional && checkpoint != null && (cost > CELL_LIMIT || oversized)
        if (lost) checkpointLost()
        if (cost <= CELL_LIMIT) {
            val saved = if (oversized) result.copy(checkpoint = null) else result
            entries[site] = Entry(signature, shared ?: candles.toList(), saved, cost, asOf, lost)
            used += cost
            checkpointBytes += saved.checkpoint?.estimatedBytes ?: 0L
            while (used > CELL_LIMIT || entries.size > 8 || checkpointBytes > checkpointBudgetBytes) {
                val discard = entries.entries.firstOrNull { it.value.evaluation.checkpoint?.calculationFeed != null }
                val evicted = entries.remove(discard?.key ?: entries.keys.first()) ?: error("Missing cache entry")
                used -= evicted.cost
                evictions++
                evicted.evaluation.checkpoint?.let {
                    checkpointBytes -= it.estimatedBytes
                    if (it.calculationFeed == null) checkpointLost()
                }
            }
        }
        return result.series
    }

    private companion object { const val CELL_LIMIT = 24_000L }
}

internal fun PineIntrabarState.checkpointBytes(): Long {
    fun weight(value: PineIntrabarValue): Long = when (value) {
        is PineIntrabarValue.ArrayValue -> 128L + value.values.size * 32L
        is PineIntrabarValue.MapValue -> 128L + value.values.size * 96L
        is PineIntrabarValue.MatrixValue -> 128L + value.values.size * 32L
        is PineIntrabarValue.RecordValue -> 192L + value.initialFields.size * 64L
        is PineIntrabarValue.PointValue, is PineIntrabarValue.Scalar -> 128L
    }
    return variables.values.sumOf(::weight) + initialObjects.values.sumOf(::weight) + randomStates.size * 128L +
        fields.values.sumOf { record -> record.values.sumOf(::weight) }
}
