package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.serialization.json.JsonObject

/** Nonnegative, reduced fractions. Reject an overflow rather than rounding up an opening quantity. */
internal class QuotaUnits private constructor(val n: Long, val d: Long) {
    companion object {
        private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
        fun of(n: Long, d: Long = 1): QuotaUnits {
            require(n >= 0 && d > 0)
            val g = gcd(n,d)
            return QuotaUnits(n/g,d/g)
        }
    }
    operator fun times(size: Long): QuotaUnits {
        require(size >= 0)
        val g = gcd(size,d)
        return of(checkedMultiply(n,size/g),d/g)
    }
    private fun combine(b: QuotaUnits, subtract: Boolean): QuotaUnits {
        val g = gcd(d,b.d)
        val right = checkedMultiply(b.n,d/g)
        val sum = checkedAdd(checkedMultiply(n,b.d/g), if (subtract) -right else right)
        return of(sum.coerceAtLeast(0),checkedMultiply(d,b.d/g))
    }
    operator fun plus(b: QuotaUnits) = combine(b,false)
    fun minusFloorZero(b: QuotaUnits) = combine(b,true)
    fun contracts(weight: QuotaUnits): Long {
        require(weight.n > 0)
        val ratio = this * weight.d
        return ratio.n / ratio.d / weight.n
    }
    override fun toString() = if (d == 1L) n.toString() else "$n/$d"
}

/**
 * Exchange specifications, not broker risk rules. Each row is ONE underlying with ONE quote convention.
 * Units are physical size (or USD per index point), converted to USD/price point by quoteDivisor.
 * See docs/tradovate.md for the exchange references. No prefix inference or cross-row division.
 */
internal class QuotaProduct(val exchange: String, val unit: String, val quoteDivisor: Int, val base: String,
    val code: String, val multiplier: Long, val baseMultiplier: Long) {
    val pointMicros = multiplier / quoteDivisor
    private val pointKey = chartSubscriptionKey(jsonNumber(pointMicros,6))
    val weight = QuotaUnits.of(multiplier,baseMultiplier)
    fun matches(product: JsonObject): Boolean =
        product.str("name") == code && product.str("productType") == "Futures" &&
            chartSubscriptionKey(product["valuePerPoint"]) == pointKey &&
            listOf("exchange","exchangeName").all { it !in product || product.str(it) == exchange }
}

internal val quotaProducts = buildMap {
    fun family(exchange: String, unit: String, quote: Int, vararg members: Pair<String,String>) {
        val base = members.first()
        fun micros(value: String) = requireNotNull(decimalUnits(value,6))
        for ((code,size) in members) {
            val m = micros(size)
            require(m > 0 && m <= micros(base.second) && m % quote == 0L && code !in this@buildMap)
            put(code,QuotaProduct(exchange,unit,quote,base.first,code,m,micros(base.second)))
        }
    }
    family("CME","USD/点",1,"ES" to "50","MES" to "5","NES" to "0.5")
    family("CME","USD/点",1,"NQ" to "20","MNQ" to "2","NNQ" to "0.2")
    family("CBOT","USD/点",1,"YM" to "5","MYM" to "0.5","NDOW" to "0.05")
    family("CME","USD/点",1,"RTY" to "50","M2K" to "5","N2K" to "0.5")
    family("CME","USD/点",1,"EMD" to "100","MMC" to "10")
    family("CME","USD/点",1,"SMC" to "100","MSC" to "10")
    family("CME","USD/点",1,"NKD" to "5","MNK" to "0.5")

    family("COMEX","金衡盎司",1,"GC" to "100","QO" to "50","MGC" to "10","1OZ" to "1")
    family("COMEX","金衡盎司",1,"SI" to "5000","QI" to "2500","SIL" to "1000","SIC" to "100")
    family("COMEX","磅",1,"HG" to "25000","QC" to "12500","MHG" to "2500")
    family("NYMEX","金衡盎司",1,"PL" to "50","PLM" to "10")
    family("NYMEX","金衡盎司",1,"PA" to "100","PAM" to "10")

    family("NYMEX","桶",1,"CL" to "1000","QM" to "500","MCL" to "100")
    family("NYMEX","MMBtu",1,"NG" to "10000","QG" to "2500","MNG" to "1000")
    family("NYMEX","美制加仑",1,"RB" to "42000","QU" to "21000","MRB" to "4200")
    family("NYMEX","美制加仑",1,"HO" to "42000","QH" to "21000","MHO" to "4200")

    family("CME","EUR",1,"6E" to "125000","E7" to "62500","M6E" to "12500")
    family("CME","JPY",1,"6J" to "12500000","J7" to "6250000","MJY" to "1250000")
    family("CME","AUD",1,"6A" to "100000","M6A" to "10000")
    family("CME","GBP",1,"6B" to "62500","M6B" to "6250")
    family("CME","CAD",1,"6C" to "100000","MCD" to "10000")
    family("CME","CHF",1,"6S" to "125000","MSF" to "12500")
    family("CME","INR",100,"SIR" to "5000000","MIR" to "1000000")

    // Cents/bushel and cents/pound versus USD/short ton.
    family("CBOT","蒲式耳",100,"ZC" to "5000","XC" to "1000","MZC" to "500")
    family("CBOT","蒲式耳",100,"ZS" to "5000","XK" to "1000","MZS" to "500")
    family("CBOT","蒲式耳",100,"ZW" to "5000","XW" to "1000","MZW" to "500")
    family("CBOT","蒲式耳",100,"KE" to "5000","MKC" to "1000")
    family("CBOT","短吨",1,"ZM" to "100","MZM" to "10")
    family("CBOT","磅",100,"ZL" to "60000","MZL" to "6000")

    family("CME","BTC",1,"BTC" to "5","MBT" to "0.1")
    family("CME","ETH",1,"ETH" to "50","MET" to "0.1")
    family("CME","SOL",1,"SOL" to "500","MSL" to "25")
    family("CME","XRP",1,"XRP" to "50000","MXP" to "2500")
    family("CME","ADA",1,"ADA" to "100000","MCA" to "10000")
    family("CME","LINK",1,"LNK" to "5000","MLN" to "250")
    family("CME","XLM",1,"XLM" to "250000","MXL" to "12500")
    family("CME","AVAX",1,"AVA" to "5000","MVA" to "500")
    family("CME","SUI",1,"SUI" to "50000","MSU" to "5000")
}

private val delivery = Regex("([FGHJKMNQUVXZ])([0-9]{1,4})")

/** Resolve the actual delivery via the existing metadata cache, including after a continuous roll. */
internal fun EntityBook.quotaProduct(id: Long, spec: Instrument?): QuotaProduct? {
    if (spec == null || spec.currency != "USD" || spec.lotStepHundredths != 100L || spec.minLotsHundredths != 100L) return null
    val row = item("contract",id) ?: return null
    val month = item("contractMaturity",row.long("contractMaturityId") ?: return null) ?: return null
    val product = item("product",month.long("productId") ?: return null) ?: return null
    if (item("currency",product.long("currencyId") ?: return null)?.str("name") != "USD") return null
    val family = quotaProducts[product.str("name")] ?: return null
    if (!family.matches(product) || spec.futures?.productCode != family.code ||
        spec.symbol != row.str("name") || !spec.symbol.startsWith(family.code) ||
        product.priceValue("tickSize") != spec.tickSize) return null
    if ("productId" in row && row.long("productId") != product.long("id")) return null
    if ("exchangeId" in product) {
        val eid = product.long("exchangeId")?.takeIf { it > 0 } ?: return null
        val exchange = item("exchange",eid)
        if (exchange != null && exchange.str("name") != family.exchange) return null
        if ("exchangeId" in row && row.long("exchangeId") != eid) return null
    }
    val match = delivery.matchEntire(spec.symbol.substring(family.code.length)) ?: return null
    if ("expirationMonth" in month) {
        val ym = month.long("expirationMonth") ?: return null
        if (ym !in 190001..299912 || ym % 100 != "FGHJKMNQUVXZ".indexOf(match.groupValues[1]).toLong()+1 ||
            !(ym/100).toString().endsWith(match.groupValues[2])) return null
    }
    return family
}
