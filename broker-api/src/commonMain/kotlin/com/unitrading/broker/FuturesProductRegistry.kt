package com.unitrading.broker

import kotlinx.datetime.LocalTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class FuturesProductTemplate(
    val exchange: String, val primaryMonths: String, val lastTradeTime: String,
    val historyLookbackDays: Int, val recentPrefetchDays: Int, val rollLookbackTradingDays: Int = 15,
    val deliveryMonthOffset: Int = 0, val requiresFirstNotice: Boolean = false, val allowsNegativePrice: Boolean = false,
    val exchangeTimeZone: String = "America/Chicago", val instrumentKind: String = "Futures",
    val rollPolicy: String = "ADJACENT_COMPLETED_VOLUME", val historicalDataMode: String = "HYBRID_OFFICIAL_HISTORY",
    val adjustmentMethod: String = "ADDITIVE_DAILY_CLOSE",
)

@Serializable
data class FuturesProductSpec(val root: String, val template: String, val officialHistorySymbol: String, val enabled: Boolean = true)

class RegisteredFuturesProduct(val specVersion: Int, val spec: FuturesProductSpec, val template: FuturesProductTemplate) {
    val root get() = spec.root
    val rule = NativeFuturesProductRule(template.exchange, template.primaryMonths.map { "FGHJKMNQUVXZ".indexOf(it) + 1 },
        LocalTime.parse(template.lastTradeTime), template.allowsNegativePrice, template.requiresFirstNotice,
        template.historyLookbackDays, template.recentPrefetchDays, template.rollLookbackTradingDays)
    init {
        require(rule.primaryMonths.isNotEmpty() && rule.primaryMonths.all { it in 1..12 } &&
            rule.primaryMonths == rule.primaryMonths.distinct().sorted())
        require(spec.officialHistorySymbol.startsWith("@") && template.instrumentKind == "Futures")
        require(template.historicalDataMode == "HYBRID_OFFICIAL_HISTORY" && template.adjustmentMethod == "ADDITIVE_DAILY_CLOSE")
    }
}

/** Compiled with common code so Android, iOS and Desktop use the same versioned product definitions. */
object FuturesProductRegistry {
    @Serializable private data class Catalog(val specVersion: Int, val templates: Map<String, FuturesProductTemplate>,
        val products: List<FuturesProductSpec>)
    private val products = Json.decodeFromString<Catalog>("""
        {"specVersion":1,"templates":{
          "index":{"exchange":"CME","primaryMonths":"HMUZ","lastTradeTime":"08:30","historyLookbackDays":120,"recentPrefetchDays":120},
          "gold":{"exchange":"COMEX","primaryMonths":"GJMQVZ","lastTradeTime":"12:30","requiresFirstNotice":true,"historyLookbackDays":150,"recentPrefetchDays":150},
          "oil":{"exchange":"NYMEX","primaryMonths":"FGHJKMNQUVXZ","lastTradeTime":"13:30","allowsNegativePrice":true,"deliveryMonthOffset":1,"historyLookbackDays":45,"recentPrefetchDays":45}
        },"products":[
          {"root":"ES","template":"index","officialHistorySymbol":"@ES"},{"root":"MES","template":"index","officialHistorySymbol":"@MES"},
          {"root":"NQ","template":"index","officialHistorySymbol":"@NQ"},{"root":"MNQ","template":"index","officialHistorySymbol":"@MNQ"},
          {"root":"GC","template":"gold","officialHistorySymbol":"@GC"},{"root":"CL","template":"oil","officialHistorySymbol":"@CL"}
        ]}
    """).let { catalog -> catalog.products.filter { it.enabled }.associate { spec ->
        spec.root to RegisteredFuturesProduct(catalog.specVersion, spec, catalog.templates.getValue(spec.template))
    } }
    operator fun get(root: String) = products[root]
}


/** Explicit delivery queries match broker-verified delivery metadata, including decade-reused symbols. */
data class FuturesDeliveryQuery(val root: String, val month: Int, val yearText: String) {
    fun names(): List<String> {
        val prefix = root + "FGHJKMNQUVXZ"[month - 1]
        return listOf(yearText, yearText.takeLast(2), yearText.takeLast(1)).distinct().map { prefix + it }
    }
    fun matches(spec: FuturesContractSpec?): Boolean = spec?.deliveryYearMonth?.let { delivery ->
        spec.productCode.equals(root, true) && delivery % 100 == month && (delivery / 100).toString().endsWith(yearText)
    } == true

    companion object {
        private val numeric = Regex("""^([A-Z][A-Z0-9]*?)[ -]?((?:19|20)[0-9]{2})[-/]?(0[1-9]|1[0-2])$""")
        private val coded = Regex("""^([A-Z][A-Z0-9]*)([FGHJKMNQUVXZ])([0-9]{2}|(?:19|20)[0-9]{2})$""")
        fun parse(text: String): FuturesDeliveryQuery? {
            val query = text.trim().uppercase()
            numeric.matchEntire(query)?.destructured?.let { (root, year, month) -> return FuturesDeliveryQuery(root, month.toInt(), year) }
            val (root, code, year) = coded.matchEntire(query)?.destructured ?: return null
            return FuturesDeliveryQuery(root, "FGHJKMNQUVXZ".indexOf(code.single()) + 1, year)
        }
    }
}
