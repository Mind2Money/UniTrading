package com.unitrading.app

import com.unitrading.broker.*

/**
 * Hyperprop reports max_contracts in mini equivalents and micro_conversion_ratio in micros per mini. Work in
 * 1/1000 of a micro to retain exact fractional limits without floating point rounding.
 *
 * This is a client-side bound from the *base* rule, not a broker-provided live order capacity. Hyperprop/TL can
 * enforce further rules or receive an order from another client after our snapshot was read.
 */
private const val HYPERPROP_MICRO_UNITS = 1_000L
private const val HYPERPROP_MAX_CONTRACTS = 1_000_000L
private val microRoots = setOf("MES", "MNQ", "MYM", "M2K", "MGC", "MCL", "SIL")
private val standardRoots = setOf("ES", "NQ", "YM", "RTY", "GC", "CL", "SI")
private val datedContract = Regex("^([A-Z][A-Z0-9]{0,7})[FGHJKMNQUVXZ][0-9]{1,2}$")

private fun contractUnits(symbol: String, ratio: Long): Long {
    val root = datedContract.matchEntire(symbol.uppercase())?.groupValues?.get(1)
        ?: throw IllegalArgumentException("到期合约无法识别")
    return when (root) {
        in microRoots -> HYPERPROP_MICRO_UNITS
        in standardRoots -> checkedMultiply(HYPERPROP_MICRO_UNITS, ratio)
        else -> throw IllegalArgumentException("合约类型无法确认")
    }
}

private fun wholeContracts(lotsHundredths: Long): Long {
    require(lotsHundredths >= 0 && lotsHundredths % 100 == 0L) { "合约数量无法确认" }
    return lotsHundredths / 100
}

private data class ContractExposure(var net: Long = 0, var buys: Long = 0, var sells: Long = 0) {
    /** Largest possible net position if one side's remaining entry orders fill. */
    val worst: Long get() = maxOf(checkedAdd(net, buys), checkedAdd(-net, sells))
}

private fun reductionOnlyCapacity(snapshot: AccountSnapshot, request: OrderRequest, allowReduceOnly: Boolean, reason: String): OrderCapacity {
    val reducible = runCatching {
        val net = snapshot.positions.filter { it.symbol == request.symbol }.fold(0L) { sum, position ->
            val lots = wholeContracts(position.lotsHundredths)
            checkedAdd(sum, if (position.side == Side.BUY) lots else -lots)
        }
        val close = if (request.side == Side.BUY) (-net).coerceAtLeast(0) else net.coerceAtLeast(0)
        checkedMultiply(if (allowReduceOnly) close.coerceAtMost(HYPERPROP_MAX_CONTRACTS) else 0L, 100)
    }.getOrDefault(0)
    return OrderCapacity(reducible, "$reason；暂只允许仅减仓")
}

/**
 * Estimate the most lots for [request] given the base account limit and the last confirmed snapshot. Working entry
 * quantities reserve their unfilled portion; broker-identified brackets and reduce-only orders do not. Unknown roles
 * count conservatively as entries. Pending orders on opposite sides are evaluated for their worst possible outcome.
 */
internal fun hyperpropOrderCapacity(details: HyperpropAccountDetails?, snapshot: AccountSnapshot, request: OrderRequest,
    allowReduceOnly: Boolean = true): OrderCapacity {
    val text = details?.maxContracts
        ?: return reductionOnlyCapacity(snapshot, request, allowReduceOnly, "Hyperprop 未返回基础上限")
    val limit = parseFixed(text, 3)?.takeIf { it in 0..HYPERPROP_MAX_CONTRACTS * 1_000 }
        ?: return reductionOnlyCapacity(snapshot, request, allowReduceOnly, "Hyperprop 基础上限无法识别")
    if (limit == 0L) return reductionOnlyCapacity(snapshot, request, allowReduceOnly, "Hyperprop 未返回可用的正数基础上限")
    val ratio = details.microRatio?.toLongOrNull()?.takeIf { it in 1..1_000 }
        ?: return reductionOnlyCapacity(snapshot, request, allowReduceOnly, "Hyperprop 未返回可识别的 Micro 换算比例")

    return runCatching {
        val cap = checkedMultiply(limit, ratio)
        val contracts = mutableMapOf<String, ContractExposure>()
        fun exposure(symbol: String) = contracts.getOrPut(symbol) { ContractExposure() }
        for (position in snapshot.positions) {
            val lots = wholeContracts(position.lotsHundredths)
            val signed = if (position.side == Side.BUY) lots else -lots
            val state = exposure(position.symbol)
            state.net = checkedAdd(state.net, signed)
        }
        for (order in snapshot.orders) {
            if (order.isProtection || order.reduceOnly) continue
            val lots = wholeContracts(order.remainingLots)
            val state = exposure(order.request.symbol)
            if (order.request.side == Side.BUY) state.buys = checkedAdd(state.buys, lots)
            else state.sells = checkedAdd(state.sells, lots)
        }

        val requestedUnit = contractUnits(request.symbol, ratio)
        val target = contracts.remove(request.symbol) ?: ContractExposure()
        val others = contracts.entries.fold(0L) { sum, (symbol, state) ->
            checkedAdd(sum, checkedMultiply(state.worst, contractUnits(symbol, ratio)))
        }
        val budget = if (others > cap) -1L else (cap - others) / requestedUnit
        val same = if (request.side == Side.BUY) checkedAdd(target.net, target.buys)
            else checkedAdd(-target.net, target.sells)
        val opposite = if (request.side == Side.BUY) checkedAdd(-target.net, target.sells)
            else checkedAdd(target.net, target.buys)
        val additional = if (budget < 0 || opposite > budget) 0L else (budget - same).coerceAtLeast(0)
        // Where existing working orders occupy the cap, reductions may go only as broker-enforced reduce-only orders.
        val reducible = if (request.side == Side.BUY) (-target.net).coerceAtLeast(0) else target.net.coerceAtLeast(0)
        val maximum = maxOf(additional, if (allowReduceOnly) reducible else 0).coerceAtMost(HYPERPROP_MAX_CONTRACTS)
        val reductionNotice = if (allowReduceOnly && reducible > additional) "；部分减仓将按仅减仓提交" else ""
        OrderCapacity(checkedMultiply(maximum, 100),
            "按 Hyperprop 基础值估算本单最多 $maximum 张，已计入持仓及开仓挂单$reductionNotice；TL 规则可能更严格")
    }.getOrElse { reductionOnlyCapacity(snapshot, request, allowReduceOnly, "基础上限已返回，但合约或挂单数量无法计算") }
}

/** A reduction allowed only by the position exception must be incapable of turning into a new position. */
internal fun hyperpropRequiresReduceOnly(details: HyperpropAccountDetails?, snapshot: AccountSnapshot, request: OrderRequest): Boolean {
    val regularMaximum = hyperpropOrderCapacity(details, snapshot, request, allowReduceOnly = false).maximumLotsHundredths
        ?: return false
    return request.lotsHundredths > regularMaximum
}
