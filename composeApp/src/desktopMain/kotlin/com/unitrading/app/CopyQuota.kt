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

/** Preserve both native quantities so every account can apply its own ratio. */
internal data class CopyLots(val mini: Long = 0L, val micro: Long = 0L) {
    val total get() = mini + micro
    fun weighted(ratio: Int) = mini * ratio + micro
    fun plus(symbol: String, lots: Long) =
        if (isCopyMicro(symbol)) copy(micro = micro + lots) else copy(mini = mini + lots)
    operator fun plus(other: CopyLots) = CopyLots(mini + other.mini, micro + other.micro)
}

/** A budget in hundredths of a Micro contract at this account's conversion rate.
 * A legacy raw cap is a separate count of contracts, independent of their weights. */
internal data class CopyQuota(
    val miniWeight: Int,
    val capacity: Long,
    val rawCapacity: Long? = null,
    val rms: CopyRms? = null,
    val brokerCapacity: Long? = rms?.account?.let { it * 100L * rms.ratio },
) {
    fun weight(symbol: String): Long = if (isCopyMicro(symbol)) 1L else miniWeight.toLong()

    fun single(micro: Boolean) = (if (micro) rms?.microOrder else rms?.miniOrder)?.times(100L) ?: Long.MAX_VALUE

    fun exceeds(used: CopyLots): Boolean {
        if (used.mini < 0 || used.micro < 0 || used.weighted(miniWeight) > capacity ||
            (rawCapacity != null && used.total > rawCapacity)) return true
        val limits = rms ?: return false
        return (brokerCapacity != null && used.weighted(limits.ratio) > brokerCapacity) ||
            (limits.miniProduct != null && used.mini > limits.miniProduct * 100L) ||
            (limits.microProduct != null && used.micro > limits.microProduct * 100L)
    }

    /** A single ticket has to fit in the remaining total and the native per-order limit. */
    fun available(micro: Boolean, used: CopyLots, perOrder: Boolean = true): Long {
        if (exceeds(used)) return 0L
        var room = localRoom(if (micro) 1L else miniWeight.toLong(), used.weighted(miniWeight), used.total)
        val limits = rms ?: return room
        if (brokerCapacity != null) {
            val remaining = brokerCapacity - used.weighted(limits.ratio)
            room = minOf(room, if (micro) remaining else remaining / limits.ratio)
        }
        val product = if (micro) limits.microProduct else limits.miniProduct
        if (product != null) room = minOf(room, product * 100L - if (micro) used.micro else used.mini)
        if (perOrder) room = minOf(room, single(micro))
        return room.coerceAtLeast(0) / 100L * 100L
    }

    fun remaining(symbol: String, used: Long, rawUsed: Long = 0L): Long =
        if (rms == null) localRoom(weight(symbol), used, rawUsed)
        else available(isCopyMicro(symbol), breakdown(used, rawUsed), perOrder = false)

    fun remaining(weight: Long, used: Long, rawUsed: Long = 0L): Long =
        if (rms == null) localRoom(weight, used, rawUsed)
        else if (weight <= 0) 0L else available(weight == 1L, breakdown(used, rawUsed), perOrder = false)

    // Old callers may supply a single weighted total. If the split is ambiguous,
    // do not grant product-specific room. Live exposure uses the exact native split.
    private fun breakdown(used: Long, rawUsed: Long): CopyLots {
        if (used == 0L && rawUsed == 0L) return CopyLots()
        if (miniWeight <= 1 || rawUsed <= 0 || (used - rawUsed) % (miniWeight - 1) != 0L)
            return CopyLots(-1)
        val mini = (used - rawUsed) / (miniWeight - 1)
        return CopyLots(mini, rawUsed - mini)
    }

    private fun localRoom(weight: Long, used: Long, rawUsed: Long): Long {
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
    val ceiling = if (byContract.isEmpty()) COPY_QTY_CEILING else COPY_QTY_CEILING * 100
    if (!valid || max !in 1..ceiling || maxContracts !in 1..COPY_QTY_CEILING ||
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
    if (rms != null && (rms.ratio !in 1..100 ||
        listOfNotNull(rms.account, rms.miniProduct, rms.microProduct, rms.miniOrder, rms.microOrder)
            .any { it !in 0..COPY_QTY_CEILING })) return null
    return CopyQuota(miniWeight, minOf(pool, product ?: pool), raw, rms)
}

/** All selected products share the same exposure and reservations. Convert each native
 * trial into this member's Micro units before taking the minimum, never the sum. */
internal fun CopyTrialSetup.sharedCapacity(key: CopyAccount, cached: Map<String, CopyCapacity>): CopyCapacity? {
    if (additional.isEmpty()) return cached[contract]
    val ratio = ratios[key] ?: return null
    val quotas = selections.mapNotNull { cached[it.contract]?.quota(it.symbol, ratio) }
    val complete = quotas.size == selections.size
    val pool = if (complete) quotas.minOf { it.capacity } / 100 else 0L
    val rms = quotas.mapNotNull { it.rms }.reduceOrNull { a, b -> a.tighten(b) }
    return CopyCapacity(pool.toInt(), "多合约", cached.values.minOfOrNull { it.checkedAt } ?: 0,
        valid = complete && pool > 0, unit = "Micro", rms = rms,
        liveBalanceMicros = cached.values.map { it.liveBalanceMicros }.distinct().singleOrNull(),
        byContract = cached)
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
            fun Int?.scaled() = this?.let { project(it.toLong()).toInt() }
            quota.copy(capacity = project(quota.capacity), rawCapacity = quota.rawCapacity?.let(::project),
                brokerCapacity = quota.brokerCapacity?.let(::project),
                rms = quota.rms?.let { it.copy(
                    miniProduct = it.miniProduct.scaled(), microProduct = it.microProduct.scaled(),
                    miniOrder = it.miniOrder.scaled(), microOrder = it.microOrder.scaled(),
                ) })
        }
    }
    return result
}

/** Keep the original weighted pool (hundredths of a Micro) separate from the
 * floored, per-product and per-order room shown to the user. Display only. */
internal data class CopyLimitDetail(val pool: Long, val mini: CopyBinding, val micro: CopyBinding)
internal data class CopyBinding(val contracts: Int, val causes: Map<CopyAccount, CopyConstraint>)
internal enum class CopyConstraint { TICKET, PRODUCT, ACCOUNT, TOTAL, SHARED }

internal fun Map<CopyAccount, CopyQuota>.binding(micro: Boolean, used: CopyLots?): CopyBinding {
    if (used == null || isEmpty()) return CopyBinding(0, emptyMap())
    val rooms = mapValues { (_, quota) -> quota.available(micro, used) }
    val room = rooms.values.min()
    val causes = rooms.filterValues { it == room }.mapValues { (key, _) ->
        val q = getValue(key)
        val product = if (micro) q.rms?.microProduct else q.rms?.miniProduct
        val broker = q.rms?.let { rms ->
            q.brokerCapacity?.let { (it - used.weighted(rms.ratio)) / (if (micro) 1 else rms.ratio) }
        }
        when {
            q.single(micro) == room -> CopyConstraint.TICKET
            product != null && product * 100L - (if (micro) used.micro else used.mini) <= room -> CopyConstraint.PRODUCT
            q.rawCapacity != null && q.rawCapacity - used.total < room + 100L -> CopyConstraint.TOTAL
            broker != null && broker < room + 100L -> CopyConstraint.ACCOUNT
            else -> CopyConstraint.SHARED
        }
    }
    return CopyBinding((room / 100L).toInt(), causes)
}
