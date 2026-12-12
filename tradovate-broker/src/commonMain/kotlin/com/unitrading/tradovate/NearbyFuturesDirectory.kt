package com.unitrading.tradovate

import com.unitrading.broker.FuturesProductRegistry
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.*

internal suspend fun <T> discoveryOrNull(action: suspend () -> T): T? = try { action() }
catch (cancel: CancellationException) { throw cancel }
catch (_: Exception) { null }

internal data class NearbyContracts(val maturities: List<JsonObject>, val contracts: List<JsonObject>)

/** Broker identity, not the year suffix, selects the delivery. Only the selected months need hours. */
internal suspend fun nearbyContracts(root: String, productId: Long, today: LocalDate, tryBatch: Boolean = true,
    request: suspend (String) -> JsonElement): NearbyContracts {
    val spec = requireNotNull(FuturesProductRegistry[root])
    val candidates = candidateDeliveries(root, today)
    val names = candidates.flatMap { it.lookupNames(root) }
    val maturities = linkedMapOf<Long, JsonObject>()
    val contracts = linkedMapOf<Long, JsonObject>()
    val deliveries = mutableSetOf<NativeDelivery>()
    fun accept(contract: JsonObject, maturity: JsonObject) {
        val id = contract.long("id")?.takeIf { it > 0 } ?: return
        val mid = maturity.long("id")?.takeIf { it > 0 } ?: return
        if (contract.long("contractMaturityId") != mid || maturity.long("productId") != productId) return
        val expiry = maturity.str("expirationDate")?.substringBefore('T')?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return
        val delivery = listedDelivery(root, contract.str("name").orEmpty(), expiry, maturity.long("expirationMonth")) ?: return
        if (delivery !in candidates) return
        maturities[mid] = maturity
        contracts[id] = contract
        deliveries += delivery
    }
    val byName = if (tryBatch) discoveryOrNull { request("contract/finds?names=" + names.joinToString(",").encodeURLParameter()).jsonArray } else null
    val exact = byName.orEmpty().filterIsInstance<JsonObject>().filter { it.str("name") in names }
    if (exact.isNotEmpty()) {
        val ids = exact.mapNotNull { it.long("contractMaturityId") }.distinct()
        val items = discoveryOrNull { request("contractMaturity/items?ids=" + ids.joinToString(",")).jsonArray }
            .orEmpty().filterIsInstance<JsonObject>().associateBy { it.long("id") }
        for (contract in exact) {
            val mid = contract.long("contractMaturityId") ?: continue
            val maturity = items[mid] ?: discoveryOrNull { request("contractMaturity/item?id=$mid").jsonObject } ?: continue
            accept(contract, maturity)
        }
    }
    val nearest = candidates.drop(1).take(3)
    if (!deliveries.containsAll(nearest)) {
        val rows = discoveryOrNull { request("contractMaturity/deps?masterid=$productId").jsonArray }
        val nearby = rows.orEmpty().filterIsInstance<JsonObject>().filter { row ->
            val expiry = row.str("expirationDate")?.substringBefore('T')?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val date = expiry?.plus(spec.template.deliveryMonthOffset, DateTimeUnit.MONTH)
            row.long("productId") == productId && (row.long("id") ?: 0) > 0 && date != null &&
                NativeDelivery(date.year, date.month.ordinal + 1) in candidates
        }.distinctBy { it.long("id") }.take(candidates.size * 2)
        if (nearby.isNotEmpty()) {
            val byId = nearby.associateBy { it.long("id") }
            val batch = discoveryOrNull { request("contract/ldeps?masterids=" + byId.keys.joinToString(",")).jsonArray }
            for (contract in batch.orEmpty().filterIsInstance<JsonObject>())
                byId[contract.long("contractMaturityId")]?.let { accept(contract, it) }
        }
    }
    // Two adjacent verified listings are sufficient to start the volume review. That review
    // resolves the next two actual candidates and the price bridge can check the predecessor on demand.
    val adjacent = candidates.zipWithNext().any { (a, b) -> a in deliveries && b in deliveries }
    val needsExact = when {
        contracts.isEmpty() -> candidates
        adjacent -> emptyList()
        else -> nearest.take(2).filter { it !in deliveries }
    }
    if (needsExact.isNotEmpty()) {
        for (delivery in needsExact) for (name in delivery.lookupNames(root)) {
            val contract = discoveryOrNull { request("contract/find?name=$name").jsonObject } ?: continue
            val mid = contract.long("contractMaturityId") ?: continue
            val item = discoveryOrNull { request("contractMaturity/item?id=$mid").jsonObject } ?: continue
            accept(contract, item)
            if (delivery in deliveries) break
        }
    }
    require(contracts.isNotEmpty()) { "当前产品的近期实际月份无法核实，请检查目录及行情权限" }
    return NearbyContracts(maturities.values.toList(), contracts.values.toList())
}
