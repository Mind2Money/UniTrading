package com.unitrading.broker.orderflow

import com.unitrading.broker.FootprintBar
import com.unitrading.broker.Side

enum class ImbalanceMode { DIAGONAL, HORIZONTAL }

/** 300% means the dominant side traded at least three times the opposite volume. */
data class ImbalanceSettings(
    val mode: ImbalanceMode = ImbalanceMode.DIAGONAL,
    val ratioPercent: Int = 300,
    val minVolume: Long = 10,
    val stackSize: Int = 3,
    val includeZero: Boolean = false,
) {
    init {
        require(ratioPercent >= 100 && minVolume > 0 && stackSize >= 2)
    }
}

/** [volume] belongs to the requested side. Strength always uses the sign convention of Delta. */
data class Imbalance(val side: Side, val volume: Long, val opposite: Long) {
    val strength: Double get() {
        val total = volume.toDouble() + opposite
        val delta = if (side == Side.BUY) volume - opposite else opposite - volume
        return if (total == 0.0) 0.0 else delta / total
    }
}

/** Both sides may qualify at the same price against different diagonal neighbors. */
data class ImbalanceCell(
    val buy: Imbalance? = null,
    val sell: Imbalance? = null,
    val buyStack: Boolean = false,
    val sellStack: Boolean = false,
)

data class ImbalanceStack(val side: Side, val low: Long, val high: Long, val count: Int)

data class FootprintSignals(
    val cells: Map<Long, ImbalanceCell> = emptyMap(),
    val stacks: List<ImbalanceStack> = emptyList(),
)

private fun adjacent(low: Long, high: Long, width: Long) =
    low <= Long.MAX_VALUE - width && low + width == high

private fun ImbalanceSettings.qualifies(volume: Long, opposite: Long, oppositeUnknown: Long): Boolean {
    if (volume < minVolume || volume <= opposite) return false
    // Never treat an unclassified print as proof that the other side did not trade.
    if (opposite == 0L) return includeZero && oppositeUnknown == 0L

    // Compare volume * 100 >= opposite * ratioPercent without overflowing either product.
    // Split opposite into hundreds and a remainder, rounding the fractional requirement up.
    val remainder = (opposite % 100 * ratioPercent + 99) / 100
    return volume >= remainder && (volume - remainder) / ratioPercent >= opposite / 100
}

private fun FootprintBar.compareSide(
    index: Int, side: Side, levelWidth: Long, mode: ImbalanceMode, filter: ImbalanceSettings?,
): Imbalance? {
    val row = levels[index]
    val other = when {
        mode == ImbalanceMode.HORIZONTAL -> row
        side == Side.BUY -> levels.getOrNull(index - 1)?.takeIf { adjacent(it.price, row.price, levelWidth) }
        else -> levels.getOrNull(index + 1)?.takeIf { adjacent(row.price, it.price, levelWidth) }
    } ?: return null
    val own = if (side == Side.BUY) row.buyVolume else row.sellVolume
    val opposite = if (side == Side.BUY) other.sellVolume else other.buyVolume
    if (filter != null && !filter.qualifies(own, opposite, other.unknownVolume)) return null
    return Imbalance(side, own, opposite)
}

/** Raw comparison for inspecting a selected cell, including values below the display threshold. */
fun FootprintBar.imbalanceAt(
    price: Long, side: Side, levelWidth: Long, mode: ImbalanceMode,
): Imbalance? {
    require(levelWidth > 0)
    val index = levels.binarySearchBy(price) { it.price }
    return if (index < 0) null else compareSide(index, side, levelWidth, mode, null)
}

/**
 * Use the ascending occupied levels of one bar only. Each diagonal compares the lower Bid to
 * the next higher Ask. A signal is attached to its dominant side's actual price. Missing rows
 * always break comparisons and stacks, even when zero opposing volume is allowed.
 */
fun FootprintBar.footprintSignals(
    levelWidth: Long, settings: ImbalanceSettings = ImbalanceSettings(),
): FootprintSignals {
    require(levelWidth > 0)
    val cells = mutableMapOf<Long, ImbalanceCell>()
    val stacks = mutableListOf<ImbalanceStack>()
    for (side in Side.entries) {
        var start = -1
        fun finish(end: Int) {
            if (start < 0) return
            if (end - start >= settings.stackSize) {
                stacks.add(ImbalanceStack(side, levels[start].price, levels[end - 1].price, end - start))
                for (i in start until end) {
                    val price = levels[i].price
                    val cell = cells.getValue(price)
                    cells[price] = if (side == Side.BUY) cell.copy(buyStack = true) else cell.copy(sellStack = true)
                }
            }
            start = -1
        }
        for (i in levels.indices) {
            val price = levels[i].price
            val hit = compareSide(i, side, levelWidth, settings.mode, settings)
            if (start >= 0 && (hit == null || !adjacent(levels[i - 1].price, price, levelWidth))) finish(i)
            if (hit == null) continue
            if (start < 0) start = i
            val cell = cells[price] ?: ImbalanceCell()
            cells[price] = if (side == Side.BUY) cell.copy(buy = hit) else cell.copy(sell = hit)
        }
        finish(levels.size)
    }
    return FootprintSignals(cells, stacks)
}
