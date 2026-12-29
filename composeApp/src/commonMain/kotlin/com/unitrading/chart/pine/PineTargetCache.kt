package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument

internal typealias PineTargetSeries = Pair<List<PineSecurityWindow>, List<Any?>>

internal data class PineTargetPlan(val script: PineScript, val nested: Boolean, val intrabar: Boolean,
    val incremental: Boolean = false, val peerIncremental: Boolean = false, val lowerColumns: Int = 0,
    val readsMetadata: Boolean = false, val closedPrices: Boolean = false, val delayedResult: Boolean = false,
    val resumeFunction: Boolean = false, val projection: String? = null, val numericHistory: Boolean = false)

internal data class PineTargetCheckpoint(val runtime: PineRuntime, val nextBar: Int, val seeds: PineIntrabarState,
    val estimatedBytes: Long,
    // An optional calculation cache shares the runtime's immutable full feed. A varip checkpoint
    // carries observable tick state and must take priority over these disposable calculations.
    val calculationFeed: List<Candle>? = null)

internal data class PineTargetEvaluation(val series: PineTargetSeries, val checkpoint: PineTargetCheckpoint? = null)

internal data class PineTargetSite(
    val scope: String, val call: Int, val resolution: PineResolution, val intrabars: Boolean, val symbol: String,
    val barsCount: Int = 0, val heikinAshi: Boolean = false, val priceChart: PinePriceChart? = null,
)

internal data class PineTargetSignature(
    val script: PineScript, val instrument: Instrument, val regular: Boolean, val electronic: Boolean,
    val confirmed: Boolean, val foreground: Int, val background: Int, val inputs: Map<String, String>, val replay: Boolean,
    val mainTickerId: String, val mainPeriod: String, val alertCalculation: Boolean = false,
    val metadataKey: Any? = null, val calendarWindows: List<PineSecurityWindow>? = null,
)

/** A single chart script owns this cache, and accesses it from its sequential background worker. */
internal class PineTargetCache(
    private val checkpointBudgetBytes: Long = DEFAULT_BUDGET,
    private val peerBudgetBytes: Long = checkpointBudgetBytes,
) {
    private data class Entry(val signature: PineTargetSignature, val candles: List<Candle>, val evaluation: PineTargetEvaluation,
        val cost: Long, val clock: Long?, val lostCheckpoint: Boolean, val peer: Boolean, val pageBytes: Long = 0L) {
        val bytes get() = evaluation.checkpoint?.estimatedBytes ?: pageBytes
        val disposable get() = evaluation.checkpoint == null || evaluation.checkpoint.calculationFeed != null
        val retained get() = bytes + cost * 48L + (if (pageBytes == 0L) candles.size * 112L else 0L) + 512L
    }
    private val entries = linkedMapOf<PineTargetSite, Entry>()
    var history: PineHistoryArchive.Chart? = null
    // Memory pressure can evict a target after every tick. Never repeat disk IO for that site.
    private val probed = mutableSetOf<PineTargetSite>()
    fun coldHistory(site: PineTargetSite): PineHistoryArchive.Chart? =
        history?.takeIf { site !in entries && probed.size < 32 && probed.add(site) }
    private var used = 0L
    private var maxSites = 8
    private var ordinaryCells = CELL_LIMIT
    private var totalCells = PEER_CELL_LIMIT
    private var retainedLimit = Long.MAX_VALUE
    // Charge the full history even when a fork shares most scalar pages.
    // Only an expanded worker may retain one large chart prefix.
    var chartPrefixBudget = 12L * 1024 * 1024
        private set
    val estimatedBytes get() = entries.values.sumOf { it.retained }
    val size get() = entries.size
    var delayedHits = 0L
        private set
    var resumed = 0L
        private set
    var lastMiss = ""
        private set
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

    /**
     * A later call can suspend for data or fail after an earlier target advanced varip.
     * Keep the previous committed entries until the entire chart update succeeds. The
     * interpreter forks checkpoints before executing, so this shallow save is sufficient.
     * Pure numeric requests need no save and can keep their disposable calculations.
     */
    fun <T> withTargetRollback(update: () -> T): T {
        val owner = planScript
        val previous = if (entries.values.any { it.evaluation.checkpoint != null && !it.disposable })
            LinkedHashMap(entries) else null
        try {
            return update()
        } catch (failure: Throwable) {
            if (previous != null && owner === planScript) {
                entries.clear()
                entries.putAll(previous)
                used = entries.values.sumOf { it.cost }
                checkpointBytes = entries.values.sumOf { it.bytes }
            } else {
                entries.filterValues { it.evaluation.checkpoint != null && !it.disposable }.keys.forEach { remove(it) }
            }
            throw failure
        }
    }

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
        probed.clear()
        plans.clear()
        planScript = null
        used = 0L
        checkpointBytes = 0L
    }

    private fun remove(site: PineTargetSite): Entry? = entries.remove(site)?.also {
        used -= it.cost
        checkpointBytes -= it.bytes
    }

    private fun store(site: PineTargetSite, entry: Entry, checkpointLost: () -> Unit) {
        entries[site] = entry
        used += entry.cost
        checkpointBytes += entry.bytes
        while (entries.size > maxSites || exceedsBudget()) {
            // Disposable calculations must never displace a varip snapshot.
            val discard = entries.entries.firstOrNull { it.value.disposable }
            val evicted = remove(discard?.key ?: entries.keys.first()) ?: error("Missing cache entry")
            evictions++
            if (!evicted.disposable && evicted.evaluation.checkpoint != null) checkpointLost()
        }
    }

    /**
     * Plain lower-timeframe numbers need no interpreter checkpoint. Charge the immutable pages
     * to the existing byte budget instead of counting boxed tuple cells against CELL_LIMIT.
     * A new page can be built from a suffix only with an unchanged, non-shifting history.
     */
    fun lowerSeries(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>,
        asOf: Long, columns: Int, compute: (Int) -> PineTargetSeries): PineTargetSeries {
        val old = entries[site]
        if (old?.clock != null && asOf < old.clock && old.signature.copy(confirmed = signature.confirmed) == signature) {
            misses++
            return compute(0)
        }
        var retained = 0
        if (old != null && old.pageBytes > 0 && old.signature == signature && candles.size >= old.candles.size) {
            val last = old.candles.lastIndex
            val window = old.evaluation.series.first.last()
            val sameSize = candles.size == old.candles.size
            if (sameSize && candles.last() == old.candles.last() && pineSamePrefix(old.candles, candles, last)) {
                hits++
                entries.remove(site)
                entries[site] = old.copy(clock = asOf)
                return old.evaluation.series
            }
            if (!signature.confirmed && old.clock != null && old.clock >= window.start) {
                if (sameSize && candles.last().timeMs == window.start && asOf < window.end &&
                    pineSamePrefix(old.candles, candles, last)) retained = last
                else if (!sameSize && candles[last + 1].timeMs >= window.end &&
                    pineSamePrefix(old.candles, candles, last + 1)) retained = last + 1
            }
        }
        // Includes the source Candle, window, row wrappers, references and boxed numbers.
        val bytes = 1024L + candles.size * (192L + columns * 32L)
        misses++
        if (bytes > checkpointBudgetBytes) retained = 0
        val suffix = compute(retained)
        remove(site)
        if (bytes > checkpointBudgetBytes) return suffix
        val prior = old?.evaluation?.series
        val windows = PineLowerPages.append(prior?.first, retained, suffix.first)
        val values = PineLowerPages.append(prior?.second, retained, suffix.second)
        val source = if (candles is PineBarSnapshot && candles.cacheable) candles
            else PineLowerPages.append(old?.candles, retained, candles.subList(retained, candles.size))
        val saved = PineTargetEvaluation(windows to values)
        store(site, Entry(signature, source, saved, 0L, asOf, false, false, bytes)) {}
        return saved.series
    }

    fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>, asOf: Long?,
        peer: Boolean = false, closedPrices: Boolean = false, checkpointLost: () -> Unit,
        compute: (PineTargetEvaluation?) -> PineTargetEvaluation): PineTargetSeries {
        val current = entries[site]
        val savedClock = current?.clock
        if (!signature.replay && current != null && savedClock != null && asOf != null && asOf < savedClock &&
            current.signature.copy(confirmed = signature.confirmed) == signature) {
            // Evaluate a late snapshot independently. It must never replace the current realtime state.
            misses++
            return compute(null).series
        }
        val hit = current
        if (hit != null) {
            // An equal timestamp alone never certifies a prefix. A revised closed row,
            // a new last row or a confirmation transition must still be observed.
            val delayed = closedPrices && !signature.replay && !signature.confirmed && asOf != null &&
                candles.isNotEmpty() && hit.candles.last().timeMs == candles.last().timeMs && hit.candles.last() != candles.last()
            if (hit.signature == signature && hit.candles.size == candles.size &&
                pineSamePrefix(hit.candles, candles, if (delayed) candles.lastIndex else candles.size) &&
                (hit.evaluation.checkpoint == null || asOf != null)) {
                hits++
                entries.remove(site)
                entries[site] = if (asOf == hit.clock) hit else hit.copy(clock = asOf)
                if (delayed) delayedHits++
                if (hit.lostCheckpoint) checkpointLost()
                return hit.evaluation.series
            }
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
            start == offset(entry.candles.size) && if (start == 0) pineSamePrefix(entry.candles, candles, checkpoint.nextBar)
                else (start until start + checkpoint.nextBar).all { candles[it] == entry.candles[it] }
        }
        lastMiss = when {
            prior != null -> "续算"
            hit == null -> "首次或淘汰"
            hit.signature != signature -> "环境或收线"
            else -> "行情或窗口变化"
        }
        if (prior != null) resumed++
        val result = compute(prior?.evaluation)
        // Do not drop the last valid checkpoint when evaluating a correction throws.
        remove(site)
        val checkpoint = result.checkpoint
        val snapshot = checkpoint?.calculationFeed
        val optional = snapshot != null
        val peerState = optional && peer
        val budget = if (peerState) peerBudgetBytes else checkpointBudgetBytes
        val oversized = checkpoint != null && checkpoint.estimatedBytes > budget
        // A shared feed is already charged in parkTargetState. Count a separate copy only when needed.
        val shared = snapshot?.takeUnless { oversized }
        val cost = (if (shared == null) candles.size.toLong() else 0L) + result.series.second.sumOf(::pineSecurityValueCost)
        val cellLimit = if (peerState) totalCells else ordinaryCells
        val lost = !optional && checkpoint != null && (cost > cellLimit || oversized)
        if (lost) checkpointLost()
        if (cost <= cellLimit) {
            val saved = if (oversized) result.copy(checkpoint = null) else result
            val stored = shared ?: if (candles is PineBarSnapshot && candles.cacheable) candles else candles.toList()
            store(site, Entry(signature, stored, saved, cost, asOf, lost, peerState), checkpointLost)
        }
        return result.series
    }

    // Keep the original limit on ordinary requests and varip even in a mixed script.
    // The larger allowance is shared by all disposable peer snapshots, never per symbol.
    private fun exceedsBudget(): Boolean {
        if (retainedLimit != Long.MAX_VALUE && estimatedBytes > retainedLimit) return true
        if (used > totalCells || used > ordinaryCells && entries.values.sumOf { if (it.peer) 0L else it.cost } > ordinaryCells)
            return true
        if (checkpointBytes <= checkpointBudgetBytes) return false
        if (checkpointBytes > peerBudgetBytes) return true
        return entries.values.sumOf { if (it.peer) 0L else it.bytes } > checkpointBudgetBytes
    }

    companion object {
        private const val DEFAULT_BUDGET = 8L * 1024 * 1024
        private const val CELL_LIMIT = 24_000L
        // Numeric tuples share a bounded allowance across all peers in a chart script.
        private const val PEER_CELL_LIMIT = 32_768L
        // Only live chart workers opt into the larger, byte-bounded working set.
        fun forChart(phone: Boolean) = PineTargetCache(
            checkpointBudgetBytes = (if (phone) 10L else 24L) * 1024 * 1024,
            peerBudgetBytes = (if (phone) 20L else 48L) * 1024 * 1024,
        ).apply {
            if (!phone && com.unitrading.ui.nativeChartPlatform == com.unitrading.ui.ChartPlatform.DESKTOP)
                chartPrefixBudget = 56L * 1024 * 1024
            maxSites = if (phone) 16 else 32
            retainedLimit = (if (phone) 24L else 56L) * 1024 * 1024
            ordinaryCells = retainedLimit / 128
            totalCells = retainedLimit / 96
        }
    }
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
