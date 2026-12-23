package com.unitrading.app

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.*

// Ignore examples in comments and input tooltips, including quoted strings containing URLs.
private val nonCode = Regex("""//[^\n]*|"(?:\\.|[^"\\]++)*"|'(?:\\.|[^'\\]++)*'""")
private val dynamicCall = Regex("""\balert\s*\(""")
private val namedCall = Regex("""\balertcondition\s*\(""")
// Accept the same-symbol HA modifier without opening the alert monitor to arbitrary
// cross-symbol subscriptions. The monitor still supplies only the rule's raw instrument.
private const val ruleTicker = """(?:syminfo\s*\.\s*(?:tickerid|ticker)|""|'')"""
private const val ruleHeikin = """ticker\s*\.\s*heikinashi\s*\(\s*(?:symbol\s*=\s*)?$ruleTicker\s*\)"""
private val unsupportedRequest = Regex("""\bimport\s+|\brequest\s*\.\s*(?!security(?:_lower_tf)?\s*\(\s*(?:symbol\s*=\s*)?(?:(?:$ruleTicker|$ruleHeikin)\s*,|timeframe\s*=))""")
private fun alertCode(source: String) = nonCode.replace(source) {
    when (it.value) {
        "\"\"", "''" -> it.value
        else -> " "
    }
}
internal fun hasDynamicAlerts(source: String) = dynamicCall.containsMatchIn(alertCode(source))
internal fun supportsAlertScript(source: String) = !unsupportedRequest.containsMatchIn(alertCode(source))

internal data class PineAlertChoice(val config: IndicatorConfig, val title: String,
    val conditions: List<Pair<String, String>>, val dynamic: Boolean) {
    fun firstSignal() = IndicatorSignal(config, pineIndex = if (conditions.isEmpty()) -1 else 0,
        pineTitle = conditions.firstOrNull()?.first.orEmpty())
}

/** Prefer the actual chart instance (including input overrides) to its unconfigured library copy. */
internal suspend fun pineAlertChoices(chart: List<IndicatorConfig>, library: List<SavedPineIndicator>): List<PineAlertChoice> {
    val active = chart.filter { it.kind == IndicatorKind.PINE && !it.pineSource.isNullOrBlank() }
    val sources = active.mapTo(mutableSetOf()) { it.pineSource }
    val choices = active + library.filter { it.source !in sources }.map {
        IndicatorConfig(it.id, IndicatorKind.PINE, pineSource = it.source)
    }
    return choices.mapNotNull { config ->
        val source = config.pineSource ?: return@mapNotNull null
        val code = alertCode(source)
        val dynamic = dynamicCall.containsMatchIn(code)
        if (!dynamic && !namedCall.containsMatchIn(code) || unsupportedRequest.containsMatchIn(code)) return@mapNotNull null
        val script = try { pineCompileCache.compile(source) } catch (_: PineException) { return@mapNotNull null }
        if (script.usesChartViewport || script.usesFootprint || !dynamic && script.alertConditions.isEmpty()) return@mapNotNull null
        PineAlertChoice(config, script.title, script.alertConditions, dynamic)
    }
}

/** Each rule owns its interpreter and target cache. Only the input candles are shared across rules. */
internal class PineAlertSession(rule: AlertRule, spec: Instrument, calculations: AlertCalculations) {
    private val targets = PineTargetCache()
    private val session: PineRealtimeSession
    init {
        val signal = checkNotNull(rule.signal)
        val source = checkNotNull(signal.config.pineSource)
        require(supportsAlertScript(source) && (!signal.dynamic || hasDynamicAlerts(source)))
        val script = calculations.compile(source)
        require(!script.usesFootprint && !script.usesChartViewport &&
            (script.declaredTimeframe == null || script.declaredTimeframe == PineResolution.fromChart(rule.frame)))
        session = PineRealtimeSession(script, spec, rule.frame, 0xFF363A45.toInt(), -1, signal.config.pineInputs)
    }

    fun update(bars: List<Candle>, time: Long, confirmed: Boolean, feeds: Map<Timeframe, List<Candle>>): PineResult? {
        // A closing calculation belongs to the prior tick, not the first tick of the next bar.
        val available = if (feeds.isEmpty()) feeds else feeds.mapValues { (_, input) ->
            if (input.isEmpty() || input.last().timeMs <= time) input
            else input.subList(0, input.indexOfLast { it.timeMs <= time } + 1)
        }
        val context = PineSecurityContext(available, asOf = time, targetCache = targets, alertCalculation = true)
        return session.update(bars, realtime = true, lastConfirmed = confirmed, security = context)
    }
}
