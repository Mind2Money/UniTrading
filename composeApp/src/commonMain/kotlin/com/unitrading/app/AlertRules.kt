package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.chart.drawing.timeBarIndex
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlin.math.roundToLong
import kotlin.time.Instant

internal enum class AlertCondition(val label: String) {
    CROSS("穿越"), UP("上穿"), DOWN("下穿"), ABOVE("大于"), BELOW("小于"), ENTER("进入区间"), EXIT("离开区间");
    val zone get() = this == ENTER || this == EXIT
}
internal enum class AlertPrice(val label: String) {
    AUTO("最新成交价，无成交价时用买价"), LAST("最新成交价"), BID("买价 Bid"), ASK("卖价 Ask");
    fun of(quote: Quote): Long? = when (this) {
        AUTO -> quote.lastTrade ?: quote.bid
        LAST -> quote.lastTrade
        BID -> quote.bid
        ASK -> quote.ask
    }
}
internal enum class AlertFrequency(val label: String) {
    ONCE("仅一次"), EVERY("每次触发"), BAR("每根 K 线一次"), CLOSE("每根 K 线收盘时"), INTERVAL("自定义间隔")
}
internal enum class AlertChannel(val label: String) {
    POPUP("软件内弹窗"), SOUND("提示音"), SYSTEM("系统通知"), EMAIL("Email"), TELEGRAM("Telegram"), NTFY("ntfy"), WEBHOOK("Webhook");
    val remote get() = this == EMAIL || this == TELEGRAM || this == NTFY || this == WEBHOOK
}
internal enum class AlertTone(val label: String, val path: String) {
    CHIME("清脆", "files/sounds/alert-chime.wav"),
    BELL("铃声", "files/sounds/alert-bell.wav"),
    PULSE("强调", "files/sounds/alert-pulse.wav")
}

@Serializable
internal data class DrawingTarget(val chart: String, val symbol: String, val id: String, val tool: DrawingTool)

@Serializable
internal data class AlertRule(
    val id: String, val feed: String, val symbol: String, val decimals: Int, val tick: Long, val frame: Timeframe,
    val name: String, val condition: AlertCondition, val price: Long, val upper: Long? = null,
    val drawing: DrawingTarget? = null, val extend: Boolean = false, val source: AlertPrice = AlertPrice.AUTO,
    val frequency: AlertFrequency = AlertFrequency.ONCE, val cooldownSeconds: Int = 0, val expires: Long? = null,
    val channels: Set<AlertChannel> = setOf(AlertChannel.POPUP, AlertChannel.SOUND),
    val tone: AlertTone = AlertTone.CHIME, val template: String = "",
    val enabled: Boolean = true, val firedAt: Long? = null, val firedBar: Long? = null,
) {
    fun active(now: Long) = enabled && (expires == null || now < expires)
    fun validation(): String? = when {
        name.isBlank() || name.length > 80 || name.any { it < ' ' } -> "请输入有效的警报名称"
        symbol.isBlank() || feed.isBlank() || decimals !in 0..8 || tick <= 0 -> "品种信息无效"
        drawing == null && (price % tick != 0L || (condition.zone && (upper == null || upper <= price || upper % tick != 0L))) ->
            "请检查最小跳动单位和区间上下限"
        drawing != null && (drawing.tool == DrawingTool.RECTANGLE) != condition.zone -> "绘图条件不匹配"
        channels.isEmpty() -> "请至少选择一种通知方式"
        cooldownSeconds !in 0..86400 || frequency == AlertFrequency.INTERVAL && cooldownSeconds == 0 -> "请检查冷却时间"
        template.length > 1000 -> "消息最多 1000 个字符"
        else -> null
    }
}

internal data class AlertBounds(val low: Double, val high: Double = low)
internal fun Drawing.canAlert(): Boolean = when (tool) {
    DrawingTool.HORIZONTAL_LINE, DrawingTool.HORIZONTAL_RAY -> points.isNotEmpty()
    DrawingTool.TREND_LINE, DrawingTool.RAY, DrawingTool.EXTENDED_LINE, DrawingTool.INFO_LINE, DrawingTool.RECTANGLE ->
        points.size >= 2 && points.take(2).none { it.rangeAnchor != null } && points[0].timeMs != points[1].timeMs
    else -> false
}

/** The extensions are relative to the first and second handle, including rays drawn right-to-left. */
internal fun Drawing.alertBounds(time: Long, frame: Timeframe, bars: List<Candle>, projectRight: Boolean): AlertBounds? {
    if (!canAlert()) return null
    val a = points.first()
    if (tool == DrawingTool.HORIZONTAL_LINE) return AlertBounds(a.price)
    if (tool == DrawingTool.HORIZONTAL_RAY) return if (time >= a.timeMs) AlertBounds(a.price) else null
    val b = points[1]
    if (tool == DrawingTool.RECTANGLE) {
        if (time < minOf(a.timeMs, b.timeMs) && !style.extendLeft ||
            time > maxOf(a.timeMs, b.timeMs) && !style.extendRight && !projectRight) return null
        return AlertBounds(minOf(a.price, b.price), maxOf(a.price, b.price))
    }
    fun index(t: Long) = if (bars.isEmpty()) (t - a.timeMs).toDouble() / frame.millis else timeBarIndex(bars, frame.millis, t)
    val start = index(a.timeMs)
    val delta = index(b.timeMs) - start
    if (delta == 0.0) return null
    val fraction = (index(time) - start) / delta
    if (!(projectRight && time > maxOf(a.timeMs, b.timeMs)) &&
        (fraction < 0 && !style.extendLeft || fraction > 1 && !style.extendRight)) return null
    return AlertBounds(a.price + fraction * (b.price - a.price))
}

internal data class AlertSample(val time: Long, val price: Long, val bounds: AlertBounds, val bar: Long)
internal fun alertTime(ms: Long) = Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())
    .toString().replace('T', ' ').take(19)

internal fun AlertRule.message(sample: AlertSample): String {
    fun price(value: Double) = formatFixed(value.roundToLong(), decimals)
    val threshold = if (condition.zone) "${price(sample.bounds.low)} – ${price(sample.bounds.high)}" else price(sample.bounds.low)
    return template.ifBlank { "{{ticker}} · {{interval}} · {{condition}} {{alert_price}}\n{{close}} · {{time}}" }
        .replace("{{ticker}}", symbol).replace("{{interval}}", frame.label)
        .replace("{{condition}}", condition.label).replace("{{alert_price}}", threshold)
        .replace("{{close}}", formatFixed(sample.price, decimals)).replace("{{time}}", alertTime(sample.time))
}

/** One state machine per rule. Seed from the first live observation; never play back cached candles. */
internal class AlertEvaluator {
    private var latest: AlertSample? = null
    private var previousClose: AlertSample? = null

    fun observe(rule: AlertRule, sample: AlertSample): AlertSample? {
        val last = latest
        if (last != null && (sample.time < last.time || sample == last)) return null
        latest = sample
        val closed = rule.frequency == AlertFrequency.CLOSE
        if (closed && (last == null || last.bar == sample.bar)) return null
        // A time bucket is confirmed by the first quote of the next bucket. Empty buckets are never synthesized.
        val current = if (closed) checkNotNull(last) else sample
        val prior = if (closed) previousClose.also { previousClose = current } else last
        val value = current.price.toDouble()
        val level = current.bounds.low
        fun AlertSample.inside() = price.toDouble() in bounds.low..bounds.high
        val was = prior?.let { it.price - it.bounds.low }
        val up = was != null && was < 0 && value >= level
        val down = was != null && was > 0 && value <= level
        val matches = when (rule.condition) {
            AlertCondition.CROSS -> up || down
            AlertCondition.UP -> up
            AlertCondition.DOWN -> down
            AlertCondition.ABOVE -> value > level
            AlertCondition.BELOW -> value < level
            AlertCondition.ENTER -> prior?.inside() == false && current.inside()
            AlertCondition.EXIT -> prior?.inside() == true && !current.inside()
        }
        if (!matches || !rule.enabled || (!closed && prior == null)) return null
        if (rule.frequency == AlertFrequency.ONCE && rule.firedAt != null) return null
        if ((closed || rule.frequency == AlertFrequency.BAR) && rule.firedBar == current.bar) return null
        if (rule.firedAt != null && current.time - rule.firedAt < rule.cooldownSeconds * 1000L) return null
        return current
    }
}
