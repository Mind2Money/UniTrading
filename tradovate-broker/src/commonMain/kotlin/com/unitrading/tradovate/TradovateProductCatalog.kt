package com.unitrading.tradovate

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import com.unitrading.broker.CandleCacheStore

@Serializable
internal data class CatalogProduct(val id: Long, val root: String, val description: String, val exchange: String,
    val category: String, val currencyId: Long?) {
    fun matches(text: String) = root.equals(text, true) || description.contains(text, true) ||
        exchange.equals(text, true) || category.contains(text, true)
}
@Serializable private data class SavedProducts(val source: String, val checked: Long, val entries: List<CatalogProduct>)

/** Search metadata is advisory. Order specifications always come from the verified product/maturity/contract join. */
internal class TradovateProductCatalog {
    private val items = MutableStateFlow<List<CatalogProduct>>(emptyList())
    fun matching(text: String) = items.value.filter { it.matches(text) }.sortedBy { !it.root.equals(text, true) }
    fun byId(id: Long?) = items.value.firstOrNull { it.id == id }

    suspend fun refresh(store: CandleCacheStore?, namespace: String, source: String, now: Long,
        current: () -> Boolean, beforeRefresh: suspend () -> Unit = {}, request: suspend (String) -> JsonElement) {
        val key = "tradovate-products-v1-$namespace-${nativeCacheDigest(source)}"
        val saved = discoveryOrNull { store?.read(key)?.let { Json.decodeFromString<SavedProducts>(it) } }?.takeIf { it.source == source }
        if (!current()) return
        if (saved != null) {
            items.value = saved.entries
            if (now - saved.checked in 0 until 6 * 3_600_000L) return
        }
        beforeRefresh()
        if (!current()) return
        val rows = discoveryOrNull { request("product/list").jsonArray.filterIsInstance<JsonObject>() } ?: return
        val exchanges = if (rows.any { it.str("exchange") == null && it.long("exchangeId") != null })
            discoveryOrNull { request("exchange/list").jsonArray.filterIsInstance<JsonObject>() }
                .orEmpty().associate { it.long("id") to it.str("name").orEmpty() } else emptyMap()
        val entries = rows.mapNotNull { row ->
            val id = row.long("id")?.takeIf { it > 0 } ?: return@mapNotNull null
            val root = row.str("name")?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,16}")) } ?: return@mapNotNull null
            val kind = row.str("productType") ?: return@mapNotNull null
            if (kind != "Futures") return@mapNotNull null
            CatalogProduct(id, root, row.str("description").orEmpty(), row.str("exchange") ?: exchanges[row.long("exchangeId")].orEmpty(),
                row.str("productCategory") ?: kind, row.long("currencyId"))
        }.distinctBy { it.id }
        if (entries.isEmpty() || !current()) return
        items.value = entries
        discoveryOrNull { store?.update(key) { if (current()) Json.encodeToString(SavedProducts(source, now, entries)) else null } }
    }
}
