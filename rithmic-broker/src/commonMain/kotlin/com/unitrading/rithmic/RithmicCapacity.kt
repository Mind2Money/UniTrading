package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlin.math.roundToLong

/** Local account preference. Only a position budget can be denominated in mini equivalents. */
interface RithmicRatioStore {
    suspend fun read(brokerId: String, accountId: String): Int?
    suspend fun write(brokerId: String, accountId: String, ratio: Int?)
}

data class RithmicRatioInfo(
    val manual: Int?, val detected: Int?, val micro: Boolean,
    val accountSide: Long?, val productSide: Long?, val maxOrder: Long?, val incomplete: Boolean,
) {
    val applied: Int? get() = if (micro) manual ?: detected else null
}

// Exact futures roots. M-prefixed contracts need not be micro, and some micros have no M.
// These pairs identify products only. Never derive a risk weight from tick value or the notional price.
private val microPeers = mapOf(
    "MNQ" to "NQ", "MES" to "ES", "MYM" to "YM", "M2K" to "RTY",
    "MCL" to "CL", "MNG" to "NG", "MGC" to "GC", "SIL" to "SI", "MHG" to "HG", "PLM" to "PL", "PAM" to "PA",
    "M6E" to "6E", "M6A" to "6A", "M6B" to "6B", "MJY" to "6J", "MCD" to "6C", "MSF" to "6S", "MIR" to "6I",
    "MBT" to "BTC", "MET" to "ETH", "MSL" to "SOL", "MXP" to "XRP",
    "MZC" to "ZC", "MZW" to "ZW", "MZS" to "ZS", "MZL" to "ZL", "MZM" to "ZM",
    "MTN" to "TN", "MWN" to "UB", "2YY" to "", "5YY" to "", "10Y" to "", "30Y" to "",
)
private val datedFuture = Regex("^([A-Z0-9]{1,10})[FGHJKMNQUVXZ][0-9]{1,4}$")
internal fun rmsRoot(product: String?, symbol: String): String {
    val code = product?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    if (code != null) return code
    val name = symbol.trim().uppercase()
    if (name.startsWith("@")) return name.drop(1)
    return datedFuture.matchEntire(name)?.groupValues?.get(1) ?: name
}

private fun lower(a: Long?, b: Long?): Long? = if (a == null) b else if (b == null) a else minOf(a, b)

internal data class RmsLimits(val single: Long? = null, val buy: Long? = null, val sell: Long? = null) {
    fun side(side: Side) = if (side == Side.BUY) buy else sell
    fun missingFrom(next: RmsLimits?) = (single != null && next?.single == null) ||
        (buy != null && next?.buy == null) || (sell != null && next?.sell == null)
    fun tighten(other: RmsLimits) = RmsLimits(lower(single, other.single), lower(buy, other.buy), lower(sell, other.sell))
}

internal data class ProductRms(val limits: RmsLimits, val commissionMicros: Long? = null)

private fun ProtoMessage.limits() = RmsLimits(
    long(Rf.MAX_ORDER_QUANTITY)?.takeIf { it > 0 }, // An unset single-order ceiling can arrive as 0.
    long(Rf.BUY_LIMIT)?.takeIf { it >= 0 },
    long(Rf.SELL_LIMIT)?.takeIf { it >= 0 },
)

private fun ProtoMessage.belongsTo(account: String) = !has(Rf.ACCOUNT_ID) || str(Rf.ACCOUNT_ID)?.trim() == account

internal fun accountLimits(rows: List<ProtoMessage>, account: String) = rows.filter { it.belongsTo(account) }
    .fold(RmsLimits()) { result, row -> result.tighten(row.limits()) }

internal fun productLimits(rows: List<ProtoMessage>, account: String): Map<String, ProductRms> = buildMap {
    for (row in rows) {
        if (!row.belongsTo(account)) continue
        val root = row.str(Rf.PRODUCT_CODE)?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: continue
        val previous = get(root)
        val commission = row.double(Rf.COMMISSION_FILL_RATE)?.takeIf { it >= 0 && it.isFinite() }?.let { (it * MICROS_PER_USD).roundToLong() }
        put(root, ProductRms(previous?.limits?.tighten(row.limits()) ?: row.limits(), commission ?: previous?.commissionMicros))
    }
}

internal data class RmsBook(
    val account: RmsLimits = RmsLimits(), val products: Map<String, ProductRms> = emptyMap(),
    val manual: Int? = null, val incomplete: Boolean = false, val revision: Long = 0,
) {
    // Require a matching directional allowance on this product. A larger max *order* alone
    // does not establish an exchange rate. Never use a different account, side or firm's ratio.
    private fun detected(side: Side): Map<String, Int> {
        if (incomplete) return emptyMap()
        val base = account.side(side)?.takeIf { it > 0 } ?: return emptyMap()
        return buildMap {
            for ((micro, peer) in microPeers) {
                val limit = products[micro]?.limits?.side(side) ?: continue
                val standard = products[peer]?.limits?.side(side)
                if (standard != null && standard != base) continue
                if (limit % base != 0L) continue
                val factor = limit / base
                if (factor == 10L || factor == 5L) put(micro, factor.toInt())
            }
        }
    }

    private val buys = detected(Side.BUY)
    private val sells = detected(Side.SELL)
    private fun detectedFor(side: Side) = if (side == Side.BUY) buys else sells

    fun info(root: String, side: Side): RithmicRatioInfo {
        val product = products[root]?.limits
        return RithmicRatioInfo(manual, detectedFor(side)[root], root in microPeers, account.side(side),
            product?.side(side), lower(account.single, product?.single), incomplete)
    }

    /** Whole contracts. Maximum order quantity always stays in native contracts, even for a reversal. */
    fun capacity(snapshot: AccountSnapshot, request: OrderRequest, rootOf: (String) -> String, modifying: Boolean = false): OrderCapacity {
        val root = rootOf(request.symbol)
        val rule = info(root, request.side)
        // Price/protection edits do not add a second entry for the resting quantity.
        val single = rule.maxOrder
        if (modifying || (rule.accountSide == null && rule.productSide == null)) {
            val message = when {
                single == null -> "服务器未提供数量上限，以下单校验为准"
                else -> "服务器单笔上限 $single 张"
            }
            return result(single, message)
        }
        if (!snapshot.holdingsComplete) return result(0, "持仓或挂单数据不完整，请先同步账户")
        return try {
            val side = request.side
            val exposures = mutableMapOf<String, Exposure>()
            fun exposure(symbol: String) = exposures.getOrPut(symbol) { Exposure() }
            for (position in snapshot.positions) {
                val item = exposure(position.symbol)
                val lots = whole(position.lotsHundredths)
                item.net = checkedAdd(item.net, if (position.side == side) lots else -lots)
            }
            for (order in snapshot.orders) {
                if (order.reduceOnly || order.isProtection) continue
                val item = exposure(order.request.symbol)
                val lots = whole(order.request.lotsHundredths) - whole(order.filledLotsHundredths)
                require(lots >= 0)
                if (order.request.side == side) item.same = checkedAdd(item.same, lots)
                else item.opposite = checkedAdd(item.opposite, lots)
            }
            val target = exposures.remove(request.symbol) ?: Exposure()
            val same = target.directed
            // A shared mini/micro allowance covers both long and short exposure. Opposing
            // working orders may fill separately. Do not net them across symbols or expiries.
            val ratios = detectedFor(side)
            val shared = manual != null || ratios.isNotEmpty()
            val scale = manual?.toLong() ?: 10L // exact common denominator for 1:5 and 1:10
            fun weight(code: String): Long {
                val ratio = if (code in microPeers) manual ?: ratios[code] else null
                return if (ratio == null) scale else scale / ratio
            }
            var accountUsed = 0L
            var productUsed = 0L
            for ((symbol, item) in exposures) {
                val code = rootOf(symbol)
                val directional = item.directed.coerceAtLeast(0)
                if (code == root) productUsed = checkedAdd(productUsed, directional)
                val lots = if (shared) maxOf(directional, checkedAdd(-item.net, item.opposite)) else directional
                accountUsed = checkedAdd(accountUsed, checkedMultiply(lots, weight(code)))
            }
            val accountRoom = rule.accountSide?.let { (checkedMultiply(it, scale) - accountUsed).coerceAtLeast(0) / weight(root) }
            val productRoom = rule.productSide?.let { (it - productUsed).coerceAtLeast(0) }
            val room = requireNotNull(lower(accountRoom, productRoom))
            // Opposite net lots can be flattened first. Working exits never release room in advance.
            val available = checkedAdd(room, -same).coerceIn(0L, Int.MAX_VALUE.toLong())
            val max = minOf(available, single ?: Long.MAX_VALUE)
            val note = when {
                single != null && single < available -> "服务器单笔上限 $single 张 · 持仓额度可用 $available 张"
                rule.micro && rule.accountSide != null && rule.applied == null -> "未确认 Micro 比例，按原始限额估算"
                else -> "已计入持仓和开仓挂单"
            }
            result(max, note)
        } catch (_: ArithmeticException) {
            result(0, "持仓或挂单数量异常，请先同步账户")
        } catch (_: IllegalArgumentException) {
            result(0, "持仓或挂单数量异常，请先同步账户")
        }
    }

    private fun result(lots: Long?, note: String) = OrderCapacity(lots?.let { checkedMultiply(it, 100) },
        if (incomplete) "风控数据不完整，请刷新 · $note" else note)
}

private class Exposure(var net: Long = 0, var same: Long = 0, var opposite: Long = 0) {
    val directed get() = checkedAdd(net, same)
}
private fun whole(value: Long): Long {
    require(value >= 0 && value % 100 == 0L)
    return value / 100
}
