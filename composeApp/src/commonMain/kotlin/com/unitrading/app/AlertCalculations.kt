package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.pine.PineScript
import com.unitrading.chart.pine.compilePine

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
