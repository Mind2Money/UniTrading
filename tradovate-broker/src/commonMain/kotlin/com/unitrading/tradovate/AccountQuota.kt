package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs

/** A display policy, never an authorization, risk-sizing input or dry-run hint. */
internal class QuotaProfile(val maximum: Long? = null, val weights: Map<String,QuotaUnits> = emptyMap()) {
    fun weight(product: QuotaProduct) = weights[product.code] ?: product.weight
}

internal class AccountUsage(val held: QuotaUnits, val working: QuotaUnits) {
    fun available(maximum: QuotaUnits) = maximum.minusFloorZero(held + working)
}

private class Leg(val id: Long, val contract: Long, val buy: Boolean, val remaining: Long,
    val oco: Long?, val filled: Long)

/** Rebuild from one coherent published account and its raw rows. Never increment on duplicate pushes. */
internal fun accountUsage(id: Long, snapshot: AccountSnapshot, book: EntityBook,
    weight: (Long) -> QuotaUnits?): AccountUsage? {
    if (snapshot.accountId != id.toString() || !snapshot.holdingsComplete) return null
    val zero = QuotaUnits.of(0)
    var held = zero
    var working = zero
    val signed = mutableMapOf<Long,Long>()
    for (row in book.list("position")) {
        val owner = row.long("accountId") ?: return null
        if (owner != id) continue
        val net = row.long("netPos")?.takeIf { it in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE } ?: return null
        if (net == 0L) continue
        val contract = row.long("contractId") ?: return null
        if (signed.put(contract,net) != null) return null
        held += (weight(contract) ?: return null) * abs(net)
    }
    if (signed.size != snapshot.positions.size) return null
    for (p in snapshot.positions) {
        val net = signed[p.id.removePrefix("$id:").toLongOrNull()] ?: return null
        if ((net > 0) != (p.side == Side.BUY) || abs(net)*100 != p.lotsHundredths) return null
    }

    val raw = book.list("order").filter {
        if (it.str("ordStatus") in terminalStatuses) false
        else (it.long("accountId") ?: return null) == id
    }
    if (raw.size != snapshot.orders.size) return null
    val pending = snapshot.orders.associateBy { it.id }
    val strategy = book.list("orderStrategyLink").mapNotNull { it.long("orderId") }.toSet()
    val legs = mutableListOf<Leg>()
    val protected = mutableSetOf<Long>()
    val fills = if (raw.isEmpty()) emptyMap() else {
        val active = raw.mapNotNullTo(mutableSetOf()) { it.long("id") }
        book.list("fill").filter { it.long("orderId") in active && it.bool("active") != false }
            .groupBy { it.long("orderId") }
    }
    for (row in raw) {
        val key = row.long("id") ?: return null
        val contract = row.long("contractId") ?: return null
        val order = pending[key.toString()] ?: return null
        val version = book.orderVersion(key) ?: return null
        val size = version.long("orderQty")?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
        val qty = order.filledLotsHundredths
        val filled = qty / 100
        val left = size - filled
        val buy = order.request.side == Side.BUY
        if (version.long("id") != order.version || version.long("orderId") != key ||
            row.str("action") != (if (buy) "Buy" else "Sell") || size*100 != order.request.lotsHundredths ||
            qty < 0 || qty%100 != 0L || left <= 0 ||
            row.conflicts("orderVersionId",order.version) || row.conflicts("cumQty",filled) ||
            row.conflicts("leavesQty",left)) return null
        var done = 0L
        for (fill in fills[key].orEmpty()) {
            if (fill.long("contractId") != contract || fill.conflicts("accountId",id) ||
                fill.long("qty")?.let { it in 1..size } != true ||
                "action" in fill && fill.str("action") != row.str("action")) return null
            done = checkedAdd(done,fill.long("qty") ?: return null)
        }
        if (done != filled) return null
        val net = signed[contract] ?: 0
        val opposite = net != 0L && buy != (net > 0)
        val exit = order.role == OrderRole.STOP_LOSS || order.role == OrderRole.TAKE_PROFIT
        if (row.str("ordStatus") == "Suspended" && exit) {
            // A dormant OSO child must have an identifiable unfilled entry in this snapshot.
            val parent = row.long("parentId") ?: return null
            val entry = pending[parent.toString()] ?: return null
            if (entry.role != OrderRole.ENTRY || entry.request.side == order.request.side ||
                entry.filledLotsHundredths != 0L || entry.request.lotsHundredths < left*100 ||
                book.item("order",parent)?.long("contractId") != contract) return null
            continue
        }
        if (row.str("ordStatus") != "Working") return null
        if (exit || order.reduceOnly || row.bool("reduceOnly") == true || version.bool("reduceOnly") == true) {
            if (!opposite || left > abs(net) || exit && order.positionId != "$id:$contract") return null
            protected += contract
            continue
        }
        if (key in strategy || listOf("linkedId","parentId","parentOrderId","orderStrategyId").any { it in row } ||
            "ocoId" in row && (row.long("ocoId") ?: 0) <= 0) return null
        val oco = row.long("ocoId")
        if (order.role != OrderRole.ENTRY && !opposite && oco == null) return null
        legs += Leg(key,contract,buy,left,oco,filled)
    }
    val reverse = mutableMapOf<Long,Long>()
    val processed = mutableSetOf<Long>()
    for (leg in legs) {
        if (!processed.add(leg.id)) continue
        val net = signed[leg.contract] ?: 0L
        var size = leg.remaining
        if (leg.oco != null) {
            // Only a unique reciprocal pair or a common group on the same delivery.
            if (leg.oco == leg.id) return null
            val peer = legs.singleOrNull { it.id != leg.id && it.oco != null &&
                (leg.oco == it.id && it.oco == leg.id || leg.oco == it.oco) } ?: return null
            if (leg.oco != peer.id && book.item("order",leg.oco) != null) return null
            if (leg.contract != peer.contract || leg.filled != 0L || peer.filled != 0L ||
                net != 0L && leg.buy != peer.buy || !processed.add(peer.id)) return null
            size = maxOf(size,peer.remaining)
        }
        if (net != 0L && (net > 0) != leg.buy) {
            if (leg.contract in protected) return null
            reverse[leg.contract] = checkedAdd(reverse[leg.contract] ?: 0,size)
        } else working += (weight(leg.contract) ?: return null) * size
    }
    // Several opposing orders may close the same position only once.
    for ((contract,qty) in reverse) {
        val opening = (qty - abs(signed.getValue(contract))).coerceAtLeast(0)
        working += (weight(contract) ?: return null) * opening
    }
    return AccountUsage(held,working)
}

private fun JsonObject.conflicts(field: String, expected: Long) = field in this && long(field) != expected

private fun RuleScope.unscoped() = contract == null && product == null && exchange == null &&
    productType in setOf(null,"Futures") && group == null && discountGroup == null &&
    fungibleProduct == null && verification == null

/** Overall is an API quantity. Its unit relationship to CME multipliers is not guaranteed. */
internal fun RiskConfiguration.overall(): Long? {
    if (!valid) return null
    val active = rules.filter { it.active }
    if (active.any { it.unsupported || it.totalBy !in setOf("Overall","Contract") }) return null
    val pools = active.filter { it.totalBy == "Overall" }
    return pools.map { r ->
        if (!r.scope.unscoped() || r.timePeriod != null) return null
        if (r.fungibleExposedLimit != null) {
            // Never mix an additional, native exposure limit into weighted units.
            if (r.exposedLimit != null || r.longLimit != null || r.shortLimit != null) return null
            return@map r.fungibleExposedLimit
        }
        val amount = r.exposedLimit ?: r.longLimit ?: return null
        if (r.longLimit != r.shortLimit || r.longLimit != null && r.longLimit != amount) return null
        amount
    }.minOrNull()
}

/** Even a display projection must yield to a tighter native rule or order-size constraint. */
internal fun RiskConfiguration.openingCap(relevant: List<PositionRule>, contract: Long, product: Long,
    weight: QuotaUnits): Long? {
    var cap = Long.MAX_VALUE
    for (r in relevant) {
        val p = parameters[r.id] ?: return null
        if (p.state != RuleState.EMPTY && p.state != RuleState.AVAILABLE) return null
        if (r.fungibleExposedLimit != null && p.values.none {
                it.hard == true && it.scope.unscoped() && it.fungibleOpening != null
            }) return null
        for (param in p.values) {
            val s = param.scope
            if (param.unsupported || s.exchange != null) return null
            if (s.product != null && s.product != product || s.contract != null && s.contract != contract ||
                s.productType != null && s.productType != "Futures") continue
            if (param.fungibleOpening != null || param.fungibleClosing != null) {
                if (r.fungibleExposedLimit == null || param.hard != true) return null
                param.fungibleOpening?.let { cap = minOf(cap,QuotaUnits.of(it).contracts(weight)) }
            }
            param.maxOpeningOrderQty?.let { cap = minOf(cap,it) }
        }
    }
    return cap
}
