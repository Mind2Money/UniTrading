package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicBroker
import com.unitrading.rithmic.RithmicRatioInfo
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

/**
 * Local snapshot of the broker's independent constraints. Both sides share the tighter
 * threshold. Account is Mini-equivalent. Product and order values are native contracts.
 * The ratio is never inferred from the user's copy settings.
 */
@Serializable
internal data class CopyRms(
    val ratio: Int,
    val miniProduct: Int?, val microProduct: Int?, val miniOrder: Int?, val microOrder: Int?,
    val account: Int? = null,
) {
    fun tighten(next: CopyRms): CopyRms {
        fun lower(a: Int?, b: Int?) =
            if (a == null) b else if (b == null) a else minOf(a, b)
        return CopyRms(minOf(ratio, next.ratio),
            lower(miniProduct, next.miniProduct), lower(microProduct, next.microProduct),
            lower(miniOrder, next.miniOrder), lower(microOrder, next.microOrder),
            lower(account, next.account))
    }
}

internal fun CopyCapacity.tightenedBy(next: CopyCapacity, symbol: String, ratio: Int): CopyCapacity {
    val limits = next.rms?.let { rms?.tighten(it) ?: it } ?: rms
    if (source.startsWith("RMS")) return copy(
        max = minOf(max, next.max), productMax = listOfNotNull(productMax, next.productMax).minOrNull(), rms = limits)
    // A manually entered number is in the selected contract's native units.
    val native = next.quota(symbol, ratio)?.remaining(symbol, 0)?.div(100)?.toInt() ?: 0
    return copy(max = minOf(max, native), valid = valid && native > 0, rms = limits)
}

/** Read both products and sides from the same local broker book. No REST or subscription. */
internal suspend fun RithmicBroker.copyRms(id: String, spec: Instrument, manual: Boolean = false): CopyCapacity? {
    val peer = copyTrialPeer(spec.symbol)
    val catalog = instruments
    suspend fun sides(symbol: String): List<RithmicRatioInfo> {
        val product = if (symbol == spec.symbol) spec.futures?.productCode else
            catalog.singleOrNull { it.copyEligible() && copyDelivery(it.symbol) == copyDelivery(symbol) }
                ?.futures?.productCode
        return Side.entries.map { ratioInfo(id, symbol, product, it).first() }
    }
    val trial = sides(spec.symbol)
    val other = peer?.let { sides(it) }.orEmpty()
    return copyRmsCapacity(spec.symbol, trial, other, manual)
}

internal fun copyRmsCapacity(
    symbol: String, trial: List<RithmicRatioInfo>, other: List<RithmicRatioInfo>, manual: Boolean = false,
): CopyCapacity? {
    val all = trial + other
    require(trial.size == Side.entries.size && (copyTrialPeer(symbol) == null || other.size == Side.entries.size) &&
        all.none { it.incomplete }) { "RMS 额度不完整，请先刷新账户" }
    fun List<RithmicRatioInfo>.minLimit(limit: (RithmicRatioInfo) -> Long?) =
        mapNotNull(limit).minOrNull()?.coerceIn(0L, COPY_QTY_CEILING.toLong())?.toInt()
    val mini = if (isCopyMicro(symbol)) other else trial
    val micro = if (isCopyMicro(symbol)) trial else other
    val product = trial.minLimit { it.productSide }
    val account = all.minLimit { it.accountSide }
    if (!manual && account != 0 && product != 0 && all.any { it.accountSide == null }) return null
    val max = if (product == 0) 0 else account ?: COPY_QTY_CEILING
    // Rithmic charges each Micro as a full contract unless the account has an applied
    // ratio on that side. Never permit a higher local ratio to relax that constraint.
    val limits = CopyRms(micro.minOfOrNull { it.applied?.takeIf { r -> r in 1..100 } ?: 1 } ?: 1,
        mini.minLimit { it.productSide }, micro.minLimit { it.productSide },
        mini.minLimit { it.maxOrder }, micro.minLimit { it.maxOrder }, account)
    return CopyCapacity(max, "RMS · $symbol", System.currentTimeMillis(), max > 0, "Mini", product, limits)
}

private val exchangeZone = ZoneId.of("America/Chicago")

/** A review hint, never a timer for a new trial. A weekend stays on the last opened session. */
internal fun CopyCapacity.crossedTradingDay(symbol: String, now: Long = System.currentTimeMillis()): Boolean {
    if (checkedAt !in 1L..now) return false
    val schedule = CmeTradingCalendars.schedule(symbol)
    fun date(time: Long): Long {
        schedule?.dayAtOrBefore(time)?.let { return it.date.toEpochDays() }
        val local = Instant.ofEpochMilli(time).atZone(exchangeZone)
        val date = local.toLocalDate().plusDays(if (local.hour >= 17) 1 else 0)
        return date.toEpochDay() - when (date.dayOfWeek) {
            DayOfWeek.SATURDAY -> 1
            DayOfWeek.SUNDAY -> 2
            else -> 0
        }
    }
    return date(now) > date(checkedAt)
}
