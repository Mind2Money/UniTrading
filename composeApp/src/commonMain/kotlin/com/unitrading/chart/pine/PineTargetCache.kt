package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument

internal typealias PineTargetSeries = Pair<List<PineSecurityWindow>, List<Any?>>

internal data class PineTargetPlan(val script: PineScript, val nested: Boolean)

internal data class PineTargetSite(
    val scope: String, val call: Int, val resolution: PineResolution, val intrabars: Boolean, val symbol: String,
    val barsCount: Int = 0,
)

internal data class PineTargetSignature(
    val script: PineScript, val instrument: Instrument, val regular: Boolean, val electronic: Boolean,
    val confirmed: Boolean, val foreground: Int, val background: Int, val inputs: Map<String, String>, val replay: Boolean,
)

/** A single chart script owns this cache, and accesses it from its sequential background worker. */
internal class PineTargetCache {
    private data class Entry(val signature: PineTargetSignature, val candles: List<Candle>, val series: PineTargetSeries, val cost: Long)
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

    fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>, compute: () -> PineTargetSeries): PineTargetSeries {
        val hit = entries.remove(site)
        if (hit != null) {
            if (hit.signature == signature && hit.candles == candles) {
                entries[site] = hit
                return hit.series
            }
            used -= hit.cost
        }
        val result = compute()
        val cost = candles.size.toLong() + result.second.sumOf(::valueCost)
        if (cost <= CELL_LIMIT) {
            entries[site] = Entry(signature, candles, result, cost)
            used += cost
            while (used > CELL_LIMIT || entries.size > 8) used -= entries.remove(entries.keys.first())!!.cost
        }
        return result
    }

    private fun valueCost(value: Any?): Long = when (value) {
        null, is Double, is Boolean, is PineColor -> 1L
        is String -> 1L + value.length / 8
        is PineTuple -> 1L + value.values.sumOf(::valueCost)
        is PineSecurityArray -> 1L + value.values.sumOf(::valueCost)
        else -> CELL_LIMIT + 1L
    }

    private companion object { const val CELL_LIMIT = 24_000L }
}
