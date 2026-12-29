package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.pine.*
import kotlinx.serialization.Serializable
import kotlin.math.pow
import kotlin.math.roundToLong

internal enum class SignalMode(val label: String) {
    PRICE("价格与指标线"), PAIR("两条均线"), LEVEL("指标与数值"), LINES("两条指标线"),
    VOLUME("成交量与均量倍数"), PINE("Pine 条件")
}

internal fun IndicatorKind.signalModes(): List<SignalMode> = when (this) {
    IndicatorKind.MA, IndicatorKind.EXPMA -> listOf(SignalMode.PRICE, SignalMode.PAIR)
    IndicatorKind.BOLL, IndicatorKind.VWAP -> listOf(SignalMode.PRICE)
    IndicatorKind.RSI, IndicatorKind.ATR -> listOf(SignalMode.LEVEL)
    IndicatorKind.MACD, IndicatorKind.KDJ -> listOf(SignalMode.LINES, SignalMode.LEVEL)
    IndicatorKind.VOLUME -> listOf(SignalMode.VOLUME)
    IndicatorKind.PINE -> listOf(SignalMode.PINE)
}

/** Immutable inputs. A chart id, visibility, legend or open chart is never needed during monitoring. */
@Serializable
internal data class IndicatorSignal(
    val config: IndicatorConfig,
    val mode: SignalMode = config.kind.signalModes().first(),
    val line: Int = 0, val other: Int = 1,
    val level: Double = when (config.kind) {
        IndicatorKind.RSI -> 70.0
        IndicatorKind.VOLUME -> 1.5
        else -> 0.0
    },
    val period: Int = if (config.kind == IndicatorKind.VOLUME) 20 else if (config.params["period"] == 50.0) 20 else 50,
    val pineIndex: Int = 0, val pineTitle: String = "",
) {
    val dynamic get() = mode == SignalMode.PINE && pineIndex == -1
    val fixedCondition get() = mode == SignalMode.PINE
    val defaultCondition get() = when (mode) {
        SignalMode.VOLUME, SignalMode.PINE -> AlertCondition.ABOVE
        else -> AlertCondition.CROSS
    }
    val description: String get() {
        val kind = config.kind
        if (!level.isFinite() || config.params.values.any { !it.isFinite() }) return kind.label
        val name = kind.lines.getOrNull(line)?.name.orEmpty()
        return when (mode) {
            SignalMode.PRICE -> if (kind == IndicatorKind.BOLL) "${config.label} · $name" else config.label
            SignalMode.PAIR -> "${config.label} / ${kind.label}($period)"
            SignalMode.LEVEL -> "${config.label} · $name / ${formatParam(level)}"
            SignalMode.LINES -> "${config.label} · $name / ${kind.lines.getOrNull(other)?.name.orEmpty()}"
            SignalMode.VOLUME -> "VOL / MA($period) × ${formatParam(level)}"
            SignalMode.PINE -> "${config.indicatorTitle()} · " + if (dynamic) "alert()" else pineTitle.ifBlank { "#${pineIndex + 1}" }
        }
    }

    fun valid(condition: AlertCondition): Boolean {
        try { config.validate() } catch (_: IllegalArgumentException) { return false }
        if (fixedCondition && condition != defaultCondition || !fixedCondition && condition.zone) return false
        val kind = config.kind
        if (mode !in kind.signalModes() || !level.isFinite() || period !in 1..MAX_INDICATOR_PERIOD) return false
        if (mode == SignalMode.PINE) return !config.pineSource.isNullOrBlank() && (pineIndex >= 0 || dynamic && hasDynamicAlerts(config.pineSource))
        if (line !in kind.lines.indices) return false
        return when (mode) {
            SignalMode.PAIR -> config.param("period").toInt() != period
            SignalMode.LINES -> other in kind.lines.indices && line != other
            SignalMode.LEVEL -> kind != IndicatorKind.RSI || level in 0.0..100.0
            SignalMode.VOLUME -> level > 0
            else -> true
        }
    }
    fun formatted(value: Double, decimals: Int): String =
        if (config.kind.priceUnits && mode != SignalMode.PINE) formatFixed(value.roundToLong(), decimals)
        else formatParam(value)
}

/** Per-rule, sequential state. Freeze the warm-up prefix. A chart backfill cannot rewrite a live comparison.
 * Advance only from accepted quotes. No pass through historical bars dispatches events. */
internal class IndicatorMonitor {
    private var closed: List<Candle>? = null
    private var forming: Candle? = null
    private var lastTime = Long.MIN_VALUE
    private var previousTick = 0L
    private var previousLive = false
    private var previousOrdinal = 0L
    private var previousFeeds = emptyMap<Timeframe, List<Candle>>()
    var evaluated = false
        private set
    private var pine: PineAlertSession? = null
    private val evaluator = AlertEvaluator()
    var ready = false
        private set

    fun observe(rule: AlertRule, spec: Instrument, history: List<Candle>, time: Long, price: Long, live: Boolean = true,
        ordinal: Long = 0, calculations: AlertCalculations = AlertCalculations(),
        feeds: Map<Timeframe, List<Candle>> = emptyMap()): AlertSample? {
        evaluated = false
        val signal = checkNotNull(rule.signal)
        val width = rule.frame.millis
        if (time < lastTime || time == lastTime && ordinal <= previousOrdinal) return null
        lastTime = time
        val bar = time.floorDiv(width) * width
        val previous = forming
        val newBar = previous != null && previous.timeMs != bar
        val fresh = previous != null && bar - previous.timeMs > width
        if (fresh) {
            closed = null
            pine = null
            evaluator.reset()
            ready = false
        }
        val prior = if (newBar) null else previous
        val latest = history.lastOrNull()?.takeIf { it.timeMs == bar }
        val current = (prior ?: latest ?: Candle(bar, price, price, price, price)).let {
            it.copy(high = maxOf(it.high, price), low = minOf(it.low, price), close = price,
                volume = latest?.volume ?: it.volume)
        }
        val confirm = rule.frequency == AlertFrequency.CLOSE
        var hit: AlertSample? = null
        if (newBar && !fresh && closed != null) {
            val finished = checkNotNull(previous)
            if (confirm) hit = evaluate(rule, spec, finished, previousTick, true, previousLive, previousOrdinal, calculations, previousFeeds)
            closed = (closed.orEmpty() + finished).takeLast(MAX_BARS)
        }
        if (closed == null || !ready && history.size > closed.orEmpty().size) {
            val prefix = history.takeLast(MAX_BARS + 1).filter { it.timeMs < bar }.takeLast(MAX_BARS)
            if (prefix.isEmpty() && closed == null) return null
            if (prefix.size > closed.orEmpty().size) {
                closed = prefix
                pine = null
                evaluator.reset()
            }
        }
        forming = current
        previousTick = time
        previousLive = live && !fresh
        previousOrdinal = ordinal
        previousFeeds = feeds
        if (!confirm) return evaluate(rule, spec, current, time, false, previousLive, ordinal, calculations, feeds)
        if ((previous == null || fresh) && !evaluated) ready = true
        return hit
    }

    private fun evaluate(rule: AlertRule, spec: Instrument, current: Candle, time: Long, confirmed: Boolean,
        live: Boolean, ordinal: Long, calculations: AlertCalculations,
        feeds: Map<Timeframe, List<Candle>>): AlertSample? {
        val prefix = closed.orEmpty()
        evaluated = true
        val price = current.close
        fun test(value: Double, threshold: Double, high: Double = threshold): AlertSample? {
            ready = value.isFinite() && threshold.isFinite()
            if (!ready) { evaluator.reset(); return null }
            val sample = AlertSample(time, price, AlertBounds(threshold, high), current.timeMs, value,
                live = live, ordinal = ordinal)
            return evaluator.observe(rule, sample, confirmed = confirmed)
        }
        val signal = checkNotNull(rule.signal)
        val config = signal.config
        val bars = prefix + current
        when (signal.mode) {
            SignalMode.PINE -> {
                val session = pine ?: PineAlertSession(rule, spec, calculations).also { pine = it }
                val result = session.update(bars, time, confirmed, feeds)
                val alert = result?.alerts?.getOrNull(signal.pineIndex)
                require(alert != null && alert.title == signal.pineTitle)
                return test(if (alert.samples[alert.samples.lastIndex]) 1.0 else 0.0, 0.5)
            }
            SignalMode.VOLUME -> {
                val values = prefix.takeLast(signal.period).mapNotNull { it.volume?.takeIf { v -> v >= 0 } }
                val mean = if (values.size == signal.period) values.average() else Double.NaN
                return test(current.volume?.takeIf { it >= 0 }?.toDouble() ?: Double.NaN, mean * signal.level)
            }
            else -> {
                val lines = calculations.lines(rule, config, bars)
                val selected = lines[signal.line].values.last()
                return when (signal.mode) {
                    SignalMode.PRICE -> test(price.toDouble(), selected)
                    SignalMode.LEVEL -> test(selected, signal.level * if (config.kind.priceUnits) 10.0.pow(rule.decimals) else 1.0)
                    SignalMode.LINES -> test(selected, lines[signal.other].values.last())
                    SignalMode.PAIR -> test(selected, calculations.lines(rule, config.copy(params = mapOf("period" to signal.period.toDouble())),
                        bars).first().values.last())
                }
            }
        }
    }

    private companion object { const val MAX_BARS = 4096 }
}
