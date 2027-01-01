package com.unitrading.tradovate

import com.unitrading.broker.*

/**
 * Display-only FundedNext policy. The caller verifies the organization, account,
 * current delivery route and settlement before supplying that account's observations.
 * No IO, broker proof or order submission depends on these estimates.
 */
internal object FundedNextRules {
    private const val MINI = "MINI"
    private const val MICRO = "MICRO"
    private val one = QuotaUnits.of(1)
    private val tenth = QuotaUnits.of(1,10)

    // FundedNext Futures help articles 17225740 (eligible symbols) and 17230194
    // (e-mini / micro mixing). Exchange point values do not establish PF ratios.
    // QM and QG are listed as e-minis. Unsupported roots, including nanos, stay out.
    fun group(code: String): String? = when (code) {
        "ES","NQ","YM","RTY","QM","QG" -> MINI
        "MES","MNQ","MYM","M2K" -> MICRO
        "MGC","MHG","SIL","MCL","M6A",
        "GC","HG","SI","CL","NG","RB","6A","6B","6C","6E","6J","6S",
        "ZC","ZS","ZM","ZL","ZW" -> code
        else -> null
    }

    fun groupFor(contract: Long, book: EntityBook, specs: Map<Long, Instrument>): String? =
        book.quotaProduct(contract,specs[contract])?.let { group(it.code) }

    // A refusal of the optional batch read does not describe any particular subaccount.
    // This only admits an observation separately proven for this ID by dryrun. It cannot
    // grant permissions or trigger the special first-denial search.
    fun usable(config: RiskConfiguration) = !config.historical && (config.valid ||
        config.rules.isEmpty() && config.state in setOf(RuleState.EMPTY, RuleState.DENIED, RuleState.FORBIDDEN, RuleState.MISSING))

    fun flat(id: Long, snapshot: AccountSnapshot, book: EntityBook): Boolean =
        snapshot.positions.isEmpty() && snapshot.orders.isEmpty() &&
            accountUsage(id,snapshot,book) { one } != null

    private fun RuleScope.matches(contract: Long, product: Long) =
        (this.contract == null || this.contract == contract) &&
            (this.product == null || this.product == product) &&
            (productType == null || productType == "Futures")

    private fun RuleScope.known() = exchange == null && group == null && discountGroup == null &&
        fungibleProduct == null && verification == null

    /**
     * Learned values and reservations are whole native contracts. [learned] contains
     * flat observations by group and any narrower product exceptions, [reserved]
     * contains only pending openings not yet represented in the account book.
     * null denotes unknown, whereas zero means the observed room is exhausted.
     */
    fun room(config: RiskConfiguration, contract: Long, product: Long, order: OrderRequest,
        snapshot: AccountSnapshot, book: EntityBook, specs: Map<Long, Instrument>,
        learned: Map<String, Long>, reserved: Map<Long, Long> = emptyMap()): Long? {
        if (!usable(config))
            return null
        val id = config.owner.account
        val spec = specs[contract] ?: return null
        if (order.symbol != spec.symbol || spec.isContinuous ||
            snapshot.positions.any { (it.id == "$id:$contract" || it.symbol == order.symbol) && it.side != order.side })
            return null
        val root = book.quotaProduct(contract,spec)?.code ?: return null
        val month = book.item("contract",contract)?.long("contractMaturityId") ?: return null
        if (book.item("contractMaturity",month)?.long("productId") != product) return null
        val key = group(root) ?: return null
        val maximum = learned[key] ?: learned[root] ?: return null
        val exception = learned[root]?.takeIf { key != root && key in learned }
        val otherGroup = when (key) {
            MINI -> learned[MICRO]
            MICRO -> learned[MINI]
            else -> null
        }
        if (listOfNotNull(maximum,exception,otherGroup).any { it !in 1..Int.MAX_VALUE.toLong() }) return null
        val grouped = key == MINI || key == MICRO
        val weight = if (key == MICRO) tenth else one
        val relevant = config.rules.filter { it.active && it.scope.matches(contract,product) }
        if (!config.valid && relevant.isNotEmpty()) return null
        for (r in relevant) {
            if (r.unsupported || !r.scope.known() || r.timePeriod != null ||
                r.totalBy !in setOf("Contract","Product","Overall") ||
                r.totalBy == "Overall" && (r.scope.contract != null || r.scope.product != null) ||
                r.totalBy == "Product" && r.scope.contract != null ||
                !grouped && r.fungibleExposedLimit != null) return null
            val read = config.parameters[r.id] ?: return null
            if (read.values.any { it.parent != r.id || !it.scope.known() }) return null
        }

        val byContract = mutableMapOf(contract to root)
        fun code(cid: Long): String? = byContract[cid] ?: book.quotaProduct(cid,specs[cid])?.code
            ?.also { byContract[cid] = it }

        // Only a verified common unit permits combining different roots. A
        // product-specific observation alone is not evidence of a shared pool.
        fun units(cid: Long): QuotaUnits? {
            val other = code(cid) ?: return null
            if (other == root) return weight
            if (!grouped || key !in learned) return null
            return when (group(other)) {
                MINI -> one
                MICRO -> tenth
                else -> null
            }
        }

        fun used(unit: (Long) -> QuotaUnits?): QuotaUnits? {
            val usage = accountUsage(id,snapshot,book,unit) ?: return null
            var total = usage.held + usage.working
            for ((cid,qty) in reserved) {
                if (qty !in 1..Int.MAX_VALUE.toLong()) return null
                total += (unit(cid) ?: return null) * qty
            }
            return total
        }

        val native = mutableMapOf<String,Long>()
        fun nativeUsed(scope: String): Long? = native[scope] ?: used { cid ->
            val applies = when (scope) {
                "Contract" -> cid == contract
                "Product" -> code(cid) == root
                else -> true
            }
            if (applies) one else QuotaUnits.of(0)
        }?.contracts(one)?.also { native[scope] = it }

        return try {
            val spent = used(::units) ?: return null
            fun remaining(limit: QuotaUnits) = limit.minusFloorZero(spent).contracts(weight)
            var left = remaining(weight * maximum)
            // Two observations can disagree after a plan change. A second
            // observation can only narrow the result, never seed a missing one.
            if (otherGroup != null) {
                val otherWeight = if (key == MINI) tenth else one
                left = minOf(left,remaining(otherWeight * otherGroup))
            }
            if (exception != null) {
                val own = nativeUsed("Product") ?: return null
                left = minOf(left,(exception - own).coerceAtLeast(0))
            }
            // A single-order maximum caps each new order. It is not a pool
            // from which held or working quantities should be subtracted.
            val single = config.openingCap(relevant,contract,product,weight) ?: return null
            left = minOf(left,single,spec.maxLotsHundredths / 100)
            for (r in relevant) {
                r.fungibleExposedLimit?.let { left = minOf(left,remaining(QuotaUnits.of(it))) }
                val direction = if (order.side == Side.BUY) r.longLimit else r.shortLimit
                val limit = listOfNotNull(direction,r.exposedLimit).minOrNull() ?: continue
                // Count gross native quantities conservatively for directional
                // caps. Never grant credit for an opposite or unfilled order.
                val amount = nativeUsed(r.totalBy) ?: return null
                left = minOf(left,(limit - amount).coerceAtLeast(0))
            }
            left.takeIf { it >= 0 }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }
}
