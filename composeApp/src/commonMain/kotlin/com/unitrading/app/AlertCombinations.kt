package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.pine.PineScript
import com.unitrading.chart.pine.compilePine
import kotlinx.serialization.Serializable

@Serializable
internal enum class AlertLogic(val label: String) { ALL("全部满足 AND"), ANY("任一满足 OR") }

@Serializable
internal data class AlertClause(
    val frame: Timeframe, val condition: AlertCondition, val price: Long, val upper: Long? = null,
    val signal: IndicatorSignal? = null,
) {
    fun asRule(base: AlertRule) = base.copy(frame = frame, condition = condition, price = price, upper = upper,
        signal = signal, additional = emptyList(), drawing = null)
    fun label(decimals: Int): String {
        val target = signal?.description ?: (formatFixed(price, decimals) +
            (upper?.let { " – " + formatFixed(it, decimals) } ?: ""))
        return frame.label + " · " + (if (signal?.fixedCondition == true) "" else condition.label + " ") + target
    }
}
internal fun AlertRule.clause() = AlertClause(frame, condition, price, upper, signal)
internal fun AlertRule.parts() = listOf(clause()) + additional

/** Lives for just one dispatch, scoped to one feed. Different warm-up windows never share a result. */
internal class AlertCalculations {
    private data class Key(val symbol: String, val frame: Timeframe, val kind: IndicatorKind, val params: List<Double>)
    private data class Cached(val bars: List<Candle>, val values: List<IndicatorSeries>)
    private val studies = mutableMapOf<Key, Cached>()
    private val scripts = mutableMapOf<String, PineScript>()
    var computations = 0
        private set
    var reused = 0
        private set

    fun compile(source: String) = scripts.getOrPut(source) { compilePine(source) }

    fun lines(rule: AlertRule, config: IndicatorConfig, bars: List<Candle>): List<IndicatorSeries> {
        val key = Key(rule.symbol, rule.frame, config.kind, config.kind.params.map { config.param(it.key) })
        studies[key]?.let { cached ->
            if (cached.bars == bars) {
                reused++
                return cached.values
            }
        }
        computations++
        return computeIndicator(config, bars).also { studies[key] = Cached(bars, it) }
    }
}

internal data class AlertReading(val sample: AlertSample, val active: Boolean, val pulse: Boolean)

/** The fastest frame drives decisions. A slower leg is exposed only at a confirmed close.
 * A crossing remains available for one period of its source, until used by an AND match. */
internal class AlertCombination(private val rule: AlertRule) {
    private val driver = rule.fastest
    private val legs = rule.parts().map { part ->
        part.asRule(rule).fresh(rule.id).copy(cooldownSeconds = 0, frequency =
            if (part.frame != driver || rule.frequency == AlertFrequency.CLOSE) AlertFrequency.CLOSE else AlertFrequency.EVERY)
    }
    private var monitors = legs.map { IndicatorMonitor() }
    private val consumed = mutableSetOf<Int>()
    private val pending = mutableMapOf<Int, Long>()
    private val gaps = mutableMapOf<Int, Long>()
    private var lastQuote: AlertSample? = null
    var matches: List<Boolean?> = emptyList()
        private set
    var ready = false
        private set
    var calculated = false
        private set

    fun observe(spec: Instrument, histories: Map<Timeframe, List<Candle>>, time: Long, price: Long, live: Boolean,
        ordinal: Long, calculations: AlertCalculations, activeRule: AlertRule = rule): AlertSample? {
        val bar = time.floorDiv(driver.millis) * driver.millis
        val previous = lastQuote
        val gap = previous != null && bar - previous.bar > driver.millis
        if (gap) {
            monitors = legs.map { IndicatorMonitor() }
            consumed.clear()
            pending.clear()
            gaps.clear()
        }
        val quote = AlertSample(time, price, AlertBounds(price.toDouble()), bar, live = live && !gap, ordinal = ordinal)
        lastQuote = quote
        val close = rule.frequency == AlertFrequency.CLOSE
        val all = rule.logic == AlertLogic.ALL
        var activated = false
        calculated = false
        for ((i, leg) in legs.withIndex()) {
            val monitor = monitors[i]
            val old = monitor.reading
            monitor.observe(leg, spec, histories[leg.frame].orEmpty(), time, price, live && !gap, ordinal,
                calculations, seedClose = true)
            val next = monitor.reading
            if (next !== old) {
                consumed.remove(i)
                calculated = true
                if (next == null) pending.remove(i)
                val key = next?.sample?.key
                if (next?.active == true && key != null) {
                    gaps[i] = key
                    if (activeRule.firedGaps[i] == key) consumed.add(i)
                }
                if (i !in consumed && next?.active == true && next.sample.live && (next.pulse || old?.active == false)) {
                    activated = true
                    // A fast crossing may be followed by a second confirmation later in this bar.
                    if (all && next.pulse && !close && leg.frame == driver) pending[i] = bar
                }
            }
        }
        matches = monitors.mapIndexed { i, m -> m.reading?.let { (it.active || pending[i] == bar) && i !in consumed } }
        ready = if (all) matches.all { it != null } else matches.any { it != null }
        val nowActive = if (all) matches.all { it == true } else matches.any { it == true }
        if (!ready || !nowActive || previous == null || gap || !live || !activated) return null
        val current = if (close) previous.takeIf { it.bar != bar && it.live } ?: return null else quote
        val hit = matches.indices.filter { matches[it] == true }
        if (all) hit.filter { monitors[it].reading?.pulse == true }.forEach {
            pending.remove(it)
            consumed += it
        }
        val detail = hit.joinToString(if (all) " AND " else " OR ") { legs[it].clause().label(rule.decimals) }
        val primary = monitors.first().reading?.sample
        return current.copy(bounds = primary?.bounds ?: current.bounds, value = primary?.value ?: current.value,
            matched = detail, gaps = gaps.filterKeys { it in hit }).takeIf(activeRule::canFire)
    }
}
