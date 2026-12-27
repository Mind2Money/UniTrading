package com.unitrading.app

import com.unitrading.broker.AccountSnapshot
import java.math.BigDecimal
import java.math.RoundingMode

// Exact Micro roots from the Rithmic and TDV product families. Some micros have
// no M prefix (SIL). A new product is charged the full weight until identified.
private val copyMiniByMicro = mapOf(
    "MNQ" to "NQ", "MES" to "ES", "MYM" to "YM", "M2K" to "RTY",
    "MMC" to "EMD", "MSC" to "SMC", "MNK" to "NKD",
    "MCL" to "CL", "MNG" to "NG", "MRB" to "RB", "MHO" to "HO",
    "MGC" to "GC", "SIL" to "SI", "MHG" to "HG", "PLM" to "PL", "PAM" to "PA",
    "M6E" to "6E", "M6A" to "6A", "M6B" to "6B", "MJY" to "6J", "MCD" to "6C", "MSF" to "6S",
    "MBT" to "BTC", "MET" to "ETH", "MSL" to "SOL", "MXP" to "XRP",
    "MCA" to "ADA", "MLN" to "LNK", "MXL" to "XLM", "MVA" to "AVA", "MSU" to "SUI",
    "MZC" to "ZC", "MZW" to "ZW", "MZS" to "ZS", "MZL" to "ZL", "MZM" to "ZM", "MKC" to "KE",
    "MTN" to "TN", "MWN" to "UB",
)
// MIR's peer differs between brokers (6I vs SIR). The yields have no declared peer.
private val copyMicroRoots = copyMiniByMicro.keys + setOf("MIR", "2YY", "5YY", "10Y", "30Y")
private val copyMicroByMini = copyMiniByMicro.entries.associate { it.value to it.key }
private val trialContract = Regex("([A-Z0-9]+)([FGHJKMNQUVXZ](?:[0-9]{1,2}|[0-9]{4}))")

/** Pair for scope and quota display only. Actual orders use CopyMatch and never change roots. */
internal fun copyTrialPeer(symbol: String): String? {
    val (root, expiry) = trialContract.matchEntire(symbol.uppercase())?.destructured ?: return null
    val peer = copyMiniByMicro[root] ?: copyMicroByMini[root] ?: return null
    return peer + expiry
}

internal fun isCopyMicro(symbol: String): Boolean {
    val code = symbol.uppercase().removePrefix("@")
    return (restrictedContractRoot(code) ?: code) in copyMicroRoots
}

/** A budget in hundredths of a Micro contract at this account's conversion rate.
 * A legacy raw cap is a separate count of contracts, independent of their weights. */
internal data class CopyQuota(
    val miniWeight: Int,
    val capacity: Long,
    val rawCapacity: Long? = null,
) {
    fun weight(symbol: String): Long = if (isCopyMicro(symbol)) 1L else miniWeight.toLong()

    /** The order ticket consumes whole native contracts, expressed in hundredths. */
    fun remaining(symbol: String, used: Long, rawUsed: Long = 0L): Long =
        remaining(weight(symbol), used, rawUsed)

    fun remaining(weight: Long, used: Long, rawUsed: Long = 0L): Long {
        if (weight <= 0L || used < 0L || rawUsed < 0L || used >= capacity) return 0L
        val room = (capacity - used) / weight
        val native = rawCapacity?.let { (it - rawUsed).coerceAtLeast(0L) } ?: room
        return minOf(room, native) / 100L * 100L
    }

    fun usage(snapshot: AccountSnapshot): CopyUsage? = snapshot.copyUsage(weight = ::weight)
}

/** Convert the cached quantity once. RMS may have both a Mini account limit and
 * a native product limit. Never scale a Micro trial as if it were a Mini count. */
internal fun CopyCapacity.quota(
    symbol: String,
    miniWeight: Int,
    maxContracts: Int = COPY_QTY_CEILING,
): CopyQuota? {
    if (!valid || max !in 1..COPY_QTY_CEILING || maxContracts !in 1..COPY_QTY_CEILING ||
        miniWeight !in 1..100 || symbol.isBlank()) return null
    val selectedWeight = if (isCopyMicro(symbol)) 1L else miniWeight.toLong()
    val sourceWeight = when (unit) {
        "Mini" -> miniWeight.toLong()
        "Micro" -> 1L
        "张" -> selectedWeight
        else -> return null
    }
    val pool = max * 100L * sourceWeight
    val product = productMax?.let {
        if (it <= 0) return null
        it * 100L * selectedWeight
    }
    val raw = maxContracts.takeIf { it < COPY_QTY_CEILING }?.times(100L)
    return CopyQuota(miniWeight, minOf(pool, product ?: pool), raw)
}

/** Project each member's budget onto the leader. Different ratios mean the
 * member with the fewest Minis need not be the one with the fewest Micros. */
internal fun CopyGroup.quotas(
    cached: Map<CopyAccount, CopyCapacity>,
    setup: CopyTrialSetup,
): Map<CopyAccount, CopyQuota>? {
    if (needsReview || followers.isEmpty()) return null
    val result = mutableMapOf<CopyAccount, CopyQuota>()
    for (member in members()) {
        if (member in result) return null
        val rule = followers.firstOrNull { it.account == member }
        val ratio = setup.ratios[member] ?: return null
        val quota = cached[member]?.quota(setup.symbol, ratio, rule?.maxContracts ?: COPY_QTY_CEILING)
            ?: return null
        val multiple = if (rule?.size == CopySize.RATIO) rule.value else 1.0
        if (!multiple.isFinite() || multiple <= 0.0 || multiple > 1e6) return null
        // Smaller multipliers may never increase the group's unscaled ceiling.
        result[member] = if (multiple <= 1.0) quota else {
            val divisor = BigDecimal.valueOf(multiple)
            fun project(amount: Long) = BigDecimal.valueOf(amount).divide(divisor, 0, RoundingMode.DOWN).longValueExact()
            quota.copy(capacity = project(quota.capacity), rawCapacity = quota.rawCapacity?.let(::project))
        }
    }
    return result
}
