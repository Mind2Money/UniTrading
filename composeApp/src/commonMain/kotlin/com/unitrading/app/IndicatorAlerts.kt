package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.*
import com.unitrading.chart.pine.*
import kotlinx.serialization.Serializable
import kotlin.math.pow
import kotlin.math.roundToLong

internal enum class SignalMode(val label: String) {
    PRICE("价格与指标线"), PAIR("两条均线"), LEVEL("指标与数值"), LINES("两条指标线"),
    VOLUME("成交量与均量倍数"), GAP_ENTER("进入 FVG"), GAP_FILL("完全回补 FVG"), PINE("Pine 条件")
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
    val gap get() = mode == SignalMode.GAP_ENTER || mode == SignalMode.GAP_FILL
    val fixedCondition get() = gap || mode == SignalMode.PINE
    val defaultCondition get() = when (mode) {
        SignalMode.VOLUME, SignalMode.PINE, SignalMode.GAP_FILL -> AlertCondition.ABOVE
        SignalMode.GAP_ENTER -> AlertCondition.ENTER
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
            SignalMode.PINE -> if (dynamic) "Pine · alert()" else "Pine · ${pineTitle.ifBlank { "#${pineIndex + 1}" }}"
            else -> mode.label
        }
    }

    fun valid(condition: AlertCondition): Boolean {
        try { config.validate() } catch (_: IllegalArgumentException) { return false }
        if (fixedCondition && condition != defaultCondition || !fixedCondition && condition.zone) return false
        if (gap) return true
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
        if (gap || config.kind.priceUnits && mode != SignalMode.PINE) formatFixed(value.roundToLong(), decimals)
        else formatParam(value)
}

internal fun hasDynamicAlerts(source: String): Boolean {
    val code = source.replace(Regex("""//[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'"""), " ")
    return Regex("""\balert\s*\(""").containsMatchIn(code)
}

internal fun supportsAlertScript(source: String) =
    !Regex("""\brequest\s*\.|\bimport\s+""").containsMatchIn(source.lineSequence().joinToString("\n") { it.substringBefore("//") })

private data class Gap(val time: Long, val bullish: Boolean, val near: Long, val far: Long)

/** Newest unfilled three-bar gap. Only completed bars form zones. */
private fun latestGap(bars: List<Candle>): Gap? {
    var low = Long.MAX_VALUE
    var high = Long.MIN_VALUE
    for (i in bars.lastIndex downTo 2) {
        val left = bars[i - 2]
        val right = bars[i]
        if (right.low > left.high && low > left.high) return Gap(right.timeMs, true, right.low, left.high)
        if (right.high < left.low && high < left.low) return Gap(right.timeMs, false, right.high, left.low)
        low = minOf(low, right.low)
        high = maxOf(high, right.high)
    }
    return null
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
    var reading: AlertReading? = null
        private set
    var evaluated = false
        private set
    private var pine: PineRealtimeSession? = null
    private val evaluator = AlertEvaluator()
    private var gap: Gap? = null
    private var lastPrice: Long? = null
    var ready = false
        private set

    fun observe(rule: AlertRule, spec: Instrument, history: List<Candle>, time: Long, price: Long, live: Boolean = true,
        ordinal: Long = 0, calculations: AlertCalculations = AlertCalculations(), seedClose: Boolean = false): AlertSample? {
        evaluated = false
        val signal = rule.signal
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
            reading = null
            evaluator.reset()
            ready = false
            lastPrice = null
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
            if (confirm) hit = evaluate(rule, spec, finished, previousTick, true, previousLive, previousOrdinal, calculations)
            closed = (closed.orEmpty() + finished).takeLast(MAX_BARS)
        }
        if (signal == null && closed == null) closed = emptyList()
        if (closed == null || !ready && history.size > closed.orEmpty().size) {
            val prefix = history.takeLast(MAX_BARS + 1).filter { it.timeMs < bar }.takeLast(MAX_BARS)
            if (prefix.isEmpty() && closed == null) return null
            if (prefix.size > closed.orEmpty().size) {
                closed = prefix
                pine = null
                evaluator.reset()
            }
        }
        if (seedClose && confirm && (previous == null || fresh) && closed.orEmpty().isNotEmpty()) {
            val prefix = closed.orEmpty()
            val last = prefix.last()
            if (bar - last.timeMs == width && signal?.gap != true) {
                evaluate(rule, spec, last, last.timeMs, true, false, 0, calculations, prefix.dropLast(1))
            }
        }
        if (signal?.gap == true && (prior == null || !ready)) gap = latestGap(closed.orEmpty())
        forming = current
        previousTick = time
        previousLive = live && !fresh
        previousOrdinal = ordinal
        if (!confirm) return evaluate(rule, spec, current, time, false, previousLive, ordinal, calculations)
        if ((previous == null || fresh) && !evaluated) ready = true
        return hit
    }

    private fun evaluate(rule: AlertRule, spec: Instrument, current: Candle, time: Long, confirmed: Boolean,
        live: Boolean, ordinal: Long, calculations: AlertCalculations, prefix: List<Candle> = closed.orEmpty()): AlertSample? {
        evaluated = true
        val price = current.close
        val previousPrice = lastPrice
        lastPrice = price
        fun test(value: Double, threshold: Double, high: Double = threshold): AlertSample? {
            ready = value.isFinite() && threshold.isFinite()
            if (!ready) { evaluator.reset(); reading = null; return null }
            val sample = AlertSample(time, price, AlertBounds(threshold, high), current.timeMs, value,
                live = live, ordinal = ordinal)
            val hit = evaluator.observe(rule, sample, confirmed = confirmed)
            val state = when (rule.condition) {
                AlertCondition.ABOVE -> value > threshold
                AlertCondition.BELOW -> value < threshold
                else -> null
            }
            reading = AlertReading(sample, state ?: (hit != null), state == null)
            return hit
        }
        val signal = rule.signal ?: return test(price.toDouble(), rule.price.toDouble(), (rule.upper ?: rule.price).toDouble())
        val config = signal.config
        val bars = prefix + current
        when (signal.mode) {
            SignalMode.PINE -> {
                val session = pine ?: run {
                    val source = checkNotNull(config.pineSource)
                    require(supportsAlertScript(source))
                    val script = calculations.compile(source)
                    require(!script.usesFootprint && !script.usesChartViewport &&
                        (script.declaredTimeframe == null || script.declaredTimeframe == PineResolution.fromChart(rule.frame)))
                    PineRealtimeSession(script, spec, rule.frame, 0xFF363A45.toInt(), -1, config.pineInputs)
                        .also { pine = it }
                }
                val result = session.update(bars, realtime = true, lastConfirmed = confirmed)
                val alert = result?.alerts?.getOrNull(signal.pineIndex)
                require(alert != null && alert.title == signal.pineTitle)
                return test(if (alert.values.lastOrNull() == true) 1.0 else 0.0, 0.5)
            }
            SignalMode.GAP_ENTER, SignalMode.GAP_FILL -> {
                ready = prefix.size >= 3
                val observation = AlertSample(time, price, AlertBounds(price.toDouble()), current.timeMs,
                    live = live, ordinal = ordinal)
                reading = if (ready) AlertReading(observation, false, true) else null
                val zone = gap ?: return null
                val low = minOf(zone.near, zone.far)
                val high = maxOf(zone.near, zone.far)
                val filled = if (zone.bullish) price <= zone.far else price >= zone.far
                if (filled) gap = null
                val matches = if (signal.mode == SignalMode.GAP_FILL) filled else
                    price in low..high && previousPrice != null && previousPrice !in low..high
                if (!matches || previousPrice == null) return null
                val sample = observation.copy(bounds = AlertBounds(low.toDouble(), high.toDouble()), key = zone.time)
                reading = AlertReading(sample, live, true)
                return sample.takeIf { rule.canFire(it) }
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
                    else -> error("Unknown indicator comparison")
                }
            }
        }
    }

    private companion object { const val MAX_BARS = 4096 }
}
