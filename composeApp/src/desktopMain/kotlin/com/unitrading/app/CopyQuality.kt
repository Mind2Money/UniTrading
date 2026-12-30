package com.unitrading.app

import com.unitrading.broker.ClosedTrade
import com.unitrading.broker.Execution
import kotlinx.serialization.Serializable

@Serializable internal enum class CopyOperation { OPEN, ADD, REDUCE, CLOSE, REPAIR }
@Serializable internal enum class CopySkip { PRICE, DELAY, QUOTA, PROTECTION, OUTSIDE, REJECTED, OTHER }

internal fun copySkip(reason: String): CopySkip = when {
    "延迟" in reason || "超时" in reason -> CopySkip.DELAY
    "报价" in reason || "偏离" in reason -> CopySkip.PRICE
    "额度" in reason || "上限" in reason || "试算" in reason -> CopySkip.QUOTA
    "止损" in reason || "保护" in reason -> CopySkip.PROTECTION
    "外部" in reason || "独立" in reason -> CopySkip.OUTSIDE
    "未通过" in reason || "终止" in reason -> CopySkip.REJECTED
    else -> CopySkip.OTHER
}

internal data class CopyQuality(
    val filled: Int, val missed: Int, val meanAdverse: Double?, val maxAdverse: Double?,
    val reasonCounts: Map<CopySkip, Int>,
) {
    val resolved get() = filled + missed
    val success get() = if (resolved == 0) null else 100.0 * filled / resolved
}

/** One full receipt per ticket. Partial fills contribute volume to slippage,
 * never extra successes. A repair, an unknown receipt or an unlinked exit is
 * not a completed leader instruction. Positive ticks are adverse on both sides. */
internal fun List<CopyEvent>.quality(): CopyQuality {
    val decisions = filter { it.action != CopyOperation.REPAIR && !it.masterFill.isNullOrBlank() }
    val fills = decisions.filter { it.receipt != null }.distinctBy {
        val r = requireNotNull(it.receipt)
        listOf(it.group, it.account, it.symbol, it.masterFill, r.orderId, r.childFill)
    }.mapNotNull { it.receipt }
    val complete = fills.count { it.cumulative == it.requested && it.requested > 0L }
    val misses = decisions.filter { it.kind == CopyEventKind.SKIP }
        .distinctBy { listOf(it.group, it.account, it.symbol, it.masterFill, it.action) }
    var weighted = 0.0
    var volume = 0L
    var worst = 0.0
    for (r in fills) {
        val ticks = r.driftTicks?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: continue
        val size = r.quantity?.takeIf { it > 0 } ?: continue
        weighted += ticks * size
        volume += size
        worst = maxOf(worst, ticks)
    }
    return CopyQuality(complete, misses.size, if (volume > 0) weighted / volume else null,
        worst.takeIf { volume > 0 }, misses.groupingBy { it.reason ?: CopySkip.OTHER }.eachCount())
}

internal data class CopyNetDifference(val matched: Int, val leader: Long, val follower: Long) {
    val difference get() = follower - leader
}

private data class Leg(val delivery: String, val id: String, val at: Long)
private fun Execution.leg() = copyDelivery(symbol)?.let { Leg(it, id, timeMs) }
private data class CopyLegPairKey(val entry: Leg, val exit: Leg)
private fun ClosedTrade.pair(): CopyLegPairKey? {
    val proof = evidence ?: return null
    if (!directionKnown || netPnlMicros == null || !proof.first.sideKnown || !proof.second.sideKnown ||
        proof.first.side == proof.second.side || proof.first.symbol != symbol || proof.second.symbol != symbol) return null
    val (entry, exit) = if (proof.first.side == side) proof.first to proof.second else proof.second to proof.first
    return CopyLegPairKey(entry.leg() ?: return null, exit.leg() ?: return null)
}

/** Join by actual opening AND closing execution IDs, times, account and delivery.
 * An aggregate child fill for several leader fills is not an allocation proof.
 * Only matched, fee-inclusive trades contribute. Never compare account balances. */
internal fun List<CopyEvent>.matchedNet(
    leader: CopyAccount, follower: CopyAccount, books: Map<CopyAccount, List<ClosedTrade>>,
): CopyNetDifference? {
    val links = mutableMapOf<Leg, Leg>()
    for (e in this) {
        if (e.leader != leader || e.account != follower || e.action == CopyOperation.REPAIR || e.sources.size != 1) continue
        val r = e.receipt ?: continue
        val delivery = e.symbol?.let { copyDelivery(it) } ?: continue
        val child = Leg(delivery, r.childFill, r.childTime ?: continue)
        val parent = Leg(delivery, r.masterFill, r.masterTime ?: continue)
        if (links.put(child, parent)?.let { it != parent } == true) return null
    }
    if (links.isEmpty()) return null
    fun amounts(key: CopyAccount, child: Boolean): Map<CopyLegPairKey, Long> {
        val out = mutableMapOf<CopyLegPairKey, Long>()
        for (trade in books[key].orEmpty().distinctBy { it.id }) {
            val raw = trade.pair() ?: continue
            val pair = if (child) CopyLegPairKey(links[raw.entry] ?: continue, links[raw.exit] ?: continue) else raw
            out[pair] = (out[pair] ?: 0L) + requireNotNull(trade.netPnlMicros)
        }
        return out
    }
    val destination = amounts(follower, true)
    if (destination.isEmpty()) return null
    val source = amounts(leader, false)
    val matched = destination.keys.intersect(source.keys)
    return if (matched.isEmpty()) null else CopyNetDifference(matched.size,
        matched.sumOf { source.getValue(it) }, matched.sumOf { destination.getValue(it) })
}
