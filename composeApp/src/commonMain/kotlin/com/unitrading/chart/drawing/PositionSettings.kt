package com.unitrading.chart.drawing

import com.unitrading.broker.Instrument
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

@Serializable
enum class PositionStat(val label: String) {
    TP_PRICE("TP 价格偏移"), TP_PERCENT("TP 百分比偏移"), TP_TICKS("TP tick 偏移"), TP_AMOUNT("TP 金额"), TP_PL("TP 盈亏"),
    PL("开仓 / 平仓损益"), QUANTITY("数量"), RATIO("风险 / 回报比"),
    SL_PRICE("SL 价格偏移"), SL_PERCENT("SL 百分比偏移"), SL_TICKS("SL tick 偏移"), SL_AMOUNT("SL 金额"), SL_PL("SL 盈亏")
}

/** Only reusable settings live here. Entry and both protection prices remain drawing anchors. */
@Serializable
data class PositionOptions(
    val currency: String? = null,
    val exchangeRate: Double = 1.0,
    val lots: Double? = null,
    val leverage: Double? = null,
    val riskAmount: Double? = null,
    val precision: Int? = null,
    val targetColor: String = "#089981",
    val stopColor: String = "#F23645",
    val targetOpacity: Float = .2f,
    val stopOpacity: Float = .2f,
    val statistics: Set<PositionStat> = setOf(PositionStat.TP_TICKS, PositionStat.RATIO, PositionStat.SL_TICKS),
    val compact: Boolean = false,
    val alwaysShow: Boolean = true,
)

internal fun Drawing.accountTickValue(spec: Instrument) =
    spec.tickValueMicrosPerLot / 1_000_000.0 * if (position.currency == null || position.currency == spec.currency) 1.0 else position.exchangeRate

/** Risk is always an upper bound. Optional manual size and leverage can only reduce the quantity. */
internal fun Drawing.positionHundredths(spec: Instrument): Double {
    val size = param("accountSize", 1000.0)
    val risk = position.riskAmount ?: (size * param("riskPercent", 25.0) / 100.0)
    val entry = points[0].price
    val value = accountTickValue(spec)
    val loss = abs(entry - points[3].price) / spec.tickSize * value
    if (!risk.isFinite() || risk <= 0 || !loss.isFinite() || loss <= 0 || spec.lotStepHundredths <= 0) return 0.0
    var hundredths = risk / loss * 100.0
    position.lots?.let { hundredths = minOf(hundredths, (it * 100.0).roundToLong().toDouble()) }
    position.leverage?.let { hundredths = minOf(hundredths, size * it / (entry / spec.tickSize * value) * 100.0) }
    return floor(hundredths / spec.lotStepHundredths) * spec.lotStepHundredths
}

private fun String.positive(max: Double) = trim().toDoubleOrNull()?.takeIf { it > 0 && it <= max }
private fun Double.input() = toString().removeSuffix(".0")
internal fun Instrument.validPositionPrice(text: String) = parsePrice(text)?.takeIf { it in 1..9_007_199_254_740_991L && tickSize > 0 && it % tickSize == 0L }

/** Retain incomplete edits while switching tabs. A change to the entry keeps offsets in ticks. */
internal data class PositionInputs(
    val account: String, val currency: String, val rate: String, val lots: String, val leverage: String,
    val risk: String, val fixed: Boolean, val precision: Int?, val entry: String,
    val target: Level, val stop: Level, val long: Boolean,
) {
    data class Level(val ticks: String, val price: String)

    fun level(spec: Instrument, profit: Boolean, ticks: String? = null, price: String? = null): Level {
        val sign = if (profit == long) 1 else -1
        val start = spec.validPositionPrice(entry) ?: return Level(ticks.orEmpty(), price.orEmpty())
        if (ticks != null) {
            val distance = if (sign > 0) 9_007_199_254_740_991L - start else start - 1
            val n = ticks.toLongOrNull()?.takeIf { it in 1..(distance / spec.tickSize) }
            val value = n?.let { start + sign * it * spec.tickSize }?.takeIf { it > 0 }
            return Level(ticks, value?.let(spec::formatPrice).orEmpty())
        }
        val offset = spec.validPositionPrice(price.orEmpty())?.let { (it - start) * sign }?.takeIf { it > 0 }
        return Level(offset?.let { (it / spec.tickSize).toString() }.orEmpty(), price.orEmpty())
    }

    fun moved(text: String, spec: Instrument) = copy(entry = text).let { next ->
        // A user may enter an absolute price while the entry is still incomplete.
        fun reprice(level: Level, profit: Boolean) = if (level.ticks.isBlank() && level.price.isNotBlank())
            next.level(spec, profit, price = level.price) else next.level(spec, profit, ticks = level.ticks)
        next.copy(target = reprice(target, true), stop = reprice(stop, false))
    }

    fun switchRisk(): PositionInputs {
        val amount = account.positive(1e9)
        val value = risk.positive(if (fixed) amount ?: 0.0 else 100.0)
        val next = if (value == null || amount == null) "" else formatRatio(if (fixed) value / amount * 100 else value * amount / 100, 8)
        return copy(fixed = !fixed, risk = next)
    }

    fun resolve(d: Drawing, spec: Instrument): Drawing? {
        if (d.points.size < 4) return null
        val size = account.positive(1e9) ?: return null
        val limit = risk.positive(if (fixed) size else 100.0) ?: return null
        val fx = if (currency == spec.currency) 1.0 else rate.positive(1e6) ?: return null
        val qty = if (lots.isBlank()) null else spec.parseQuantity(lots)?.takeIf {
            it in spec.minLotsHundredths..spec.maxLotsHundredths && spec.lotStepHundredths > 0 && it % spec.lotStepHundredths == 0L
        }?.div(100.0) ?: return null
        val multiplier = if (leverage.isBlank()) null else leverage.positive(1e6) ?: return null
        val open = spec.validPositionPrice(entry) ?: return null
        val tp = spec.validPositionPrice(target.price) ?: return null
        val sl = spec.validPositionPrice(stop.price) ?: return null
        if (if (long) tp <= open || sl >= open else tp >= open || sl <= open) return null
        return d.copy(
            params = d.params + mapOf("accountSize" to size, "riskPercent" to if (fixed) limit / size * 100.0 else limit),
            position = d.position.copy(currency = currency.takeUnless { it == spec.currency }, exchangeRate = fx,
                lots = qty, leverage = multiplier, riskAmount = limit.takeIf { fixed }, precision = precision),
            points = d.points.mapIndexed { i, point ->
                when (i) {
                    0, 1 -> point.copy(price = open.toDouble())
                    2 -> point.copy(price = tp.toDouble())
                    3 -> point.copy(price = sl.toDouble())
                    else -> point
                }
            })
    }

    companion object {
        fun from(d: Drawing, spec: Instrument): PositionInputs {
            val p = d.position
            fun price(index: Int) = d.points.getOrNull(index)?.price?.takeIf { it.isFinite() }?.let { spec.formatPrice(it.roundToLong()) }.orEmpty()
            val draft = PositionInputs(d.param("accountSize", 1000.0).input(), p.currency ?: spec.currency, p.exchangeRate.input(),
                p.lots?.input().orEmpty(), p.leverage?.input().orEmpty(), (p.riskAmount ?: d.param("riskPercent", 25.0)).input(),
                p.riskAmount != null, p.precision, price(0), Level("", ""), Level("", ""), d.tool == DrawingTool.LONG_POSITION)
            return draft.copy(target = draft.level(spec, true, price = price(2)), stop = draft.level(spec, false, price = price(3)))
        }
    }
}
