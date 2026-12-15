package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.pine.*
import kotlinx.serialization.Serializable

/** Bounded quote identity tracking. Sequence numbers identify exchange stream deliveries, not history revisions. */
internal class AlertQuoteClock {
    private var lastTime = Long.MIN_VALUE
    private var lastPrice = 0L
    private var sequence: Long? = null
    private var ordinal = 0L
    fun accept(time: Long, price: Long, eventSequence: Long?): Long? {
        if (time < lastTime || eventSequence != null && sequence?.let { eventSequence <= it } == true) return null
        if (eventSequence != null) sequence = eventSequence
        if (time == lastTime && price == lastPrice) return null
        ordinal = if (time == lastTime) ordinal + 1 else 0
        lastTime = time
        lastPrice = price
        return ordinal
    }
}

internal data class AlertHealth(
    val quoteTime: Long, val received: Long, val calculated: Long? = null,
    val conditions: List<Boolean?> = emptyList(), val ignored: Long = 0,
) {
    fun silent(now: Long) = now - received >= 120_000L
    fun state(status: String, now: Long): String = when {
        status !in listOf("监控中", "等待指标数据", "部分条件待数据") -> status
        silent(now) -> "行情静默"
        else -> status
    }
}

@Serializable
internal data class AlertPreset(val id: String, val rule: AlertRule) {
    fun apply(feed: String, instrument: Instrument): AlertRule {
        require(instrument.priceDecimals in 0..8 && instrument.tickSize > 0)
        val delta = instrument.priceDecimals - rule.decimals
        var scale = 1L
        repeat(kotlin.math.abs(delta)) { scale *= 10 }
        // Round once, at the destination tick. Do not lose precision by passing through Double.
        val unit = if (delta < 0) checkedMultiply(instrument.tickSize, scale) else instrument.tickSize
        fun convert(value: Long): Long {
            val raw = if (delta > 0) checkedMultiply(value, scale) else value
            val remainder = raw % unit
            val half = unit / 2 + unit % 2
            val adjustment = when {
                remainder >= half -> 1L
                remainder <= -half -> -1L
                else -> 0L
            }
            return checkedMultiply(checkedAdd(raw / unit, adjustment), instrument.tickSize)
        }
        val price = convert(rule.price)
        val name = if (rule.signal == null && rule.name == "${rule.symbol} · ${formatFixed(rule.price, rule.decimals)}")
            "${instrument.symbol} · ${formatFixed(price, instrument.priceDecimals)}"
        else rule.name.replace(rule.symbol, instrument.symbol)
        return rule.fresh().copy(feed = feed, symbol = instrument.symbol, tick = instrument.tickSize,
            name = name.take(80), decimals = instrument.priceDecimals, price = price, upper = rule.upper?.let(::convert),
            additional = rule.additional.map { it.copy(price = convert(it.price), upper = it.upper?.let(::convert)) })
    }
}

internal data class MonitorResult(val hits: List<AlertSample>, val ready: Boolean, val calculated: Boolean,
    val conditions: List<Boolean?> = emptyList())

internal class RuleMonitor {
    private val single = IndicatorMonitor()
    private var combined: AlertCombination? = null
    private var dynamic: DynamicPineMonitor? = null

    fun observe(rule: AlertRule, spec: Instrument, history: Map<Timeframe, List<Candle>>, time: Long, price: Long,
        live: Boolean, ordinal: Long, calculations: AlertCalculations): MonitorResult {
        if (rule.combined) {
            val group = combined ?: AlertCombination(rule).also { combined = it }
            val match = group.observe(spec, history, time, price, live, ordinal, calculations, rule)
            return MonitorResult(listOfNotNull(match), group.ready, group.calculated, group.matches)
        }
        val bars = history[rule.frame].orEmpty()
        if (rule.signal?.dynamic == true) {
            val monitor = dynamic ?: DynamicPineMonitor().also { dynamic = it }
            return monitor.observe(rule, spec, bars, time, price, live, ordinal, calculations)
        }
        val match = single.observe(rule, spec, bars, time, price, live, ordinal, calculations)
        return MonitorResult(listOfNotNull(match), single.ready, single.evaluated)
    }
}

/** Runtime returns data only. This monitor is the only consumer of live script messages.
 * No historical callback is ever replayed. A close belongs to the final tick actually observed. */
private class DynamicPineMonitor {
    private var session: PineRealtimeSession? = null
    private var closed = emptyList<Candle>()
    private var forming: Candle? = null
    private var last: AlertSample? = null
    private var priorCalls = emptyList<PineAlertCall>()
    private var onceBar: Long? = null

    fun observe(rule: AlertRule, spec: Instrument, history: List<Candle>, time: Long, price: Long,
        live: Boolean, ordinal: Long, calculations: AlertCalculations): MonitorResult {
        val config = checkNotNull(rule.signal).config
        val width = rule.frame.millis
        val bar = time.floorDiv(width) * width
        val previous = forming
        val gap = previous != null && bar - previous.timeMs > width
        if (gap) { session = null; forming = null; last = null; closed = emptyList(); priorCalls = emptyList() }
        if (closed.isEmpty()) {
            closed = history.takeLast(4097).filter { it.timeMs < bar }.takeLast(4096)
            if (closed.isEmpty()) return MonitorResult(emptyList(), false, false)
        }
        val interpreter = session ?: run {
            val source = checkNotNull(config.pineSource)
            require(supportsAlertScript(source) && hasDynamicAlerts(source))
            val script = calculations.compile(source)
            require(!script.usesFootprint && !script.usesChartViewport &&
                (script.declaredTimeframe == null || script.declaredTimeframe == PineResolution.fromChart(rule.frame)))
            PineRealtimeSession(script, spec, rule.frame, 0xFF363A45.toInt(), -1, config.pineInputs).also { session = it }
        }
        val hits = mutableListOf<AlertSample>()
        fun record(calls: List<PineAlertCall>, tick: AlertSample, confirmed: Boolean) {
            if (!tick.live || !confirmed && rule.frequency == AlertFrequency.CLOSE) return
            var usedClose = false
            var usedOnce = false
            val messages = mutableListOf<String>()
            for (call in calls) {
                when (call.frequency) {
                    "freq_once_per_bar" -> {
                        if (rule.scriptOnceBar == tick.bar || onceBar == tick.bar) continue
                        onceBar = tick.bar
                        usedOnce = true
                    }
                    "freq_once_per_bar_close" -> {
                        if (!confirmed || usedClose) continue
                        usedClose = true
                    }
                    "freq_all" -> if (confirmed && rule.frequency != AlertFrequency.CLOSE && call in priorCalls) continue
                    else -> continue
                }
                messages += call.message.ifBlank { rule.name }
            }
            if (messages.isNotEmpty()) {
                val event = tick.copy(scriptText = messages.joinToString("\n").take(1000), scriptOnce = usedOnce)
                if (rule.canFire(event)) hits += event
            }
        }
        if (!gap && previous != null && previous.timeMs != bar) {
            val result = interpreter.update(closed + previous, realtime = true, lastConfirmed = true)
            val tick = checkNotNull(last)
            // An all-frequency call on the final update and a close-only call may share a timestamp.
            record(result?.alertCalls.orEmpty(), tick.copy(ordinal = tick.ordinal + 1), true)
            closed = (closed + previous).takeLast(4096)
            forming = null
        }
        val latest = history.lastOrNull()?.takeIf { it.timeMs == bar }
        val candle = (forming ?: latest ?: Candle(bar, price, price, price, price)).let {
            it.copy(high = maxOf(it.high, price), low = minOf(it.low, price), close = price,
                volume = latest?.volume ?: it.volume)
        }
        val tick = AlertSample(time, price, AlertBounds(price.toDouble()), bar, live = live && !gap, ordinal = ordinal)
        val calls = interpreter.update(closed + candle, realtime = true, lastConfirmed = false)?.alertCalls.orEmpty()
        record(calls, tick, false)
        priorCalls = calls
        last = tick
        forming = candle
        return MonitorResult(hits, true, true)
    }
}
