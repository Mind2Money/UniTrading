package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument

internal typealias PineTargetSeries = Pair<List<PineSecurityWindow>, List<Any?>>

internal data class PineTargetPlan(val script: PineScript, val nested: Boolean, val intrabar: Boolean)

internal data class PineTargetCheckpoint(val runtime: PineRuntime, val nextBar: Int, val seeds: PineIntrabarState, val asOf: Long)

internal data class PineTargetEvaluation(val series: PineTargetSeries, val checkpoint: PineTargetCheckpoint? = null)

internal data class PineTargetSite(
    val scope: String, val call: Int, val resolution: PineResolution, val intrabars: Boolean, val symbol: String,
    val barsCount: Int = 0,
)

internal data class PineTargetSignature(
    val script: PineScript, val instrument: Instrument, val regular: Boolean, val electronic: Boolean,
    val confirmed: Boolean, val foreground: Int, val background: Int, val inputs: Map<String, String>, val replay: Boolean,
    val mainTickerId: String, val mainPeriod: String,
)

/** A single chart script owns this cache, and accesses it from its sequential background worker. */
internal class PineTargetCache {
    private data class Entry(val signature: PineTargetSignature, val candles: List<Candle>, val evaluation: PineTargetEvaluation, val cost: Long)
    private val entries = linkedMapOf<PineTargetSite, Entry>()
    private var used = 0L
    private var planScript: PineScript? = null
    private val plans = linkedMapOf<Pair<String, Int>, PineTargetPlan>()

    fun plan(script: PineScript, site: Pair<String, Int>, compute: () -> PineTargetPlan): PineTargetPlan {
        if (planScript !== script) {
            plans.clear()
            planScript = script
        }
        val plan = plans.remove(site) ?: compute()
        plans[site] = plan
        if (plans.size > 32) plans.remove(plans.keys.first())
        return plan
    }

    fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>, asOf: Long?,
        compute: (PineTargetEvaluation?) -> PineTargetEvaluation): PineTargetSeries {
        val current = entries[site]
        val savedClock = current?.evaluation?.checkpoint?.asOf
        if (current != null && savedClock != null && asOf != null && asOf < savedClock &&
            current.signature.copy(confirmed = signature.confirmed) == signature) {
            // Evaluate a late snapshot independently. It must never replace the current realtime state.
            return compute(null).series
        }
        val hit = entries.remove(site)
        if (hit != null) {
            val checkpoint = hit.evaluation.checkpoint
            if (hit.signature == signature && hit.candles == candles && (checkpoint == null || asOf != null && asOf >= checkpoint.asOf)) {
                entries[site] = hit
                return hit.evaluation.series
            }
            used -= hit.cost
        }
        // Only this call, symbol and resolution own the checkpoint. A history repair or
        // shifted warmup window must rebuild before the changed confirmed bar is read.
        val prior = hit?.takeIf { entry ->
            val checkpoint = entry.evaluation.checkpoint ?: return@takeIf false
            if (asOf == null || asOf < checkpoint.asOf || entry.signature.copy(confirmed = signature.confirmed) != signature)
                return@takeIf false
            if (candles.size < entry.candles.size || candles[entry.candles.lastIndex].timeMs != entry.candles.last().timeMs)
                return@takeIf false
            fun offset(size: Int) = if (site.barsCount == 0) 0 else maxOf(0, size - site.barsCount)
            val start = offset(candles.size)
            start == offset(entry.candles.size) && (start until start + checkpoint.nextBar).all { candles[it] == entry.candles[it] }
        }
        val result = compute(prior?.evaluation)
        val cost = candles.size.toLong() + result.series.second.sumOf(::pineSecurityValueCost)
        if (cost <= CELL_LIMIT) {
            entries[site] = Entry(signature, candles, result, cost)
            used += cost
            while (used > CELL_LIMIT || entries.size > 8) used -= entries.remove(entries.keys.first())!!.cost
        }
        return result.series
    }

    private companion object { const val CELL_LIMIT = 24_000L }
}
