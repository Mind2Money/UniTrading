package com.unitrading.broker

/** Contract volume at an occupied price level. Unknown aggressors contribute to volume, never delta. */
data class ProfileLevel(
    val price: Long,
    val buyVolume: Long,
    val sellVolume: Long,
    val unknownVolume: Long,
) {
    val totalVolume: Long get() = checkedAdd(checkedAdd(buyVolume, sellVolume), unknownVolume)
    val delta: Long get() = buyVolume - sellVolume
}

data class FootprintBar(
    val timeMs: Long,
    val levels: List<ProfileLevel>,
    val buyVolume: Long,
    val sellVolume: Long,
    val unknownVolume: Long,
    val cumulativeDelta: Long,
) {
    val totalVolume: Long get() = checkedAdd(checkedAdd(buyVolume, sellVolume), unknownVolume)
    val delta: Long get() = buyVolume - sellVolume
}

data class OrderFlowAnalysis(
    val levels: List<ProfileLevel> = emptyList(),
    val bars: List<FootprintBar> = emptyList(),
    val totalBuy: Long = 0,
    val totalSell: Long = 0,
    val totalUnknown: Long = 0,
    val poc: Long? = null,
    val valueAreaLow: Long? = null,
    val valueAreaHigh: Long? = null,
) {
    val totalVolume: Long get() = checkedAdd(checkedAdd(totalBuy, totalSell), totalUnknown)
    val delta: Long get() = totalBuy - totalSell
}

private class FlowVolume {
    var buy: Long = 0
    var sell: Long = 0
    var unknown: Long = 0

    fun change(trade: MarketTrade, remove: Boolean) {
        val amount = if (remove) -trade.size else trade.size
        when (trade.aggressor) {
            Side.BUY -> buy = checkedAdd(buy, amount)
            Side.SELL -> sell = checkedAdd(sell, amount)
            null -> unknown = checkedAdd(unknown, amount)
        }
    }

    val empty get() = buy == 0L && sell == 0L && unknown == 0L
    fun level(price: Long) = ProfileLevel(price, buy, sell, unknown)
}

private fun floorBucket(value: Long, width: Long): Long {
    val quotient = value / width - if (value % width < 0) 1 else 0
    return checkedMultiply(quotient, width)
}

private class PriceProfile {
    val totals = FlowVolume()
    private val prices = mutableMapOf<Long, FlowVolume>()
    private var cached: List<ProfileLevel>? = null

    fun change(price: Long, trade: MarketTrade, remove: Boolean) {
        val volume = prices.getOrPut(price, ::FlowVolume)
        volume.change(trade, remove)
        if (volume.empty) prices.remove(price)
        totals.change(trade, remove)
        cached = null
    }

    fun levels(): List<ProfileLevel> = cached ?: prices.entries.sortedBy { it.key }
        .map { (price, volume) -> volume.level(price) }.also { cached = it }
}

/** A single consumer owns these counters. Only touched price buckets and footprints are invalidated. */
internal class RollingProfile(timeframe: Timeframe, ticksPerLevel: Long, tickSize: Long) {
    init { require(ticksPerLevel > 0 && tickSize > 0) { "价格分组与最小跳动必须为正数" } }
    private val levelWidth = checkedMultiply(ticksPerLevel, tickSize)
    private val barWidth = timeframe.millis
    private val profile = PriceProfile()
    private val footprints = mutableMapOf<Long, PriceProfile>()
    private val times = ArrayDeque<Long>()

    fun change(trade: MarketTrade, remove: Boolean = false) {
        if (trade.size <= 0) return
        val price = floorBucket(trade.price, levelWidth)
        val time = floorBucket(trade.timeMs, barWidth)
        profile.change(price, trade, remove)
        val bar = footprints.getOrPut(time) {
            if (times.isEmpty() || time > times.last()) times.addLast(time)
            else times.add(-times.binarySearch(time) - 1, time)
            PriceProfile()
        }
        bar.change(price, trade, remove)
        if (bar.totals.empty) {
            footprints.remove(time)
            times.removeAt(times.binarySearch(time))
        }
    }

    fun snapshot(barLimit: Int = 120): OrderFlowAnalysis {
        if (times.isEmpty()) return OrderFlowAnalysis()
        val totals = profile.totals
        val levels = profile.levels()
        val totalVolume = checkedAdd(checkedAdd(totals.buy, totals.sell), totals.unknown)
        val poc = levels.indices.maxBy { levels[it].totalVolume }
        val area = valueArea(levels, poc, totalVolume)
        // Walk backwards from the full window delta. Never materialize older bars just to seed CVD.
        var cvd = totals.buy - totals.sell
        val bars = times.takeLast(barLimit).asReversed().map { time ->
            val bar = footprints.getValue(time)
            val v = bar.totals
            FootprintBar(time, bar.levels(), v.buy, v.sell, v.unknown, cvd).also { cvd -= it.delta }
        }.asReversed()
        return OrderFlowAnalysis(levels, bars, totals.buy, totals.sell, totals.unknown,
            levels[poc].price, area.first, area.second)
    }
}

/**
 * Exact aggregation of at most the most recently received 20,000 prints; no candle-volume allocation or
 * further direction inference. Zero/negative sizes are ignored. Levels contain only occupied prices,
 * sorted ascending, so large gaps do not allocate empty rows. Bars are sorted by time and limited to the
 * latest 120; their CVD still starts at the beginning of the full retained window.
 *
 * POC ties select the lowest price. The 70% value area expands from POC toward the larger adjacent
 * occupied level, including both sides on a tie. Unknown-side volume is included in POC and value area.
 */
fun analyzeOrderFlow(
    trades: List<MarketTrade>,
    timeframe: Timeframe,
    ticksPerLevel: Long,
    tickSize: Long,
): OrderFlowAnalysis {
    val profile = RollingProfile(timeframe, ticksPerLevel, tickSize)
    for (index in (trades.size - com.unitrading.broker.marketdata.TAPE_CAPACITY).coerceAtLeast(0) until trades.size)
        profile.change(trades[index])
    return profile.snapshot()
}

private fun valueArea(levels: List<ProfileLevel>, pocIndex: Int, totalVolume: Long): Pair<Long, Long> {
    // ceil(total * .7) without multiplying the full total, which could overflow.
    val target = totalVolume / 10 * 7 + (totalVolume % 10 * 7 + 9) / 10
    var low = pocIndex
    var high = pocIndex
    var included = levels[pocIndex].totalVolume
    while (included < target) {
        val left = levels.getOrNull(low - 1)?.totalVolume
        val right = levels.getOrNull(high + 1)?.totalVolume
        when {
            left == null && right == null -> break
            left != null && right != null && left == right -> {
                included = checkedAdd(checkedAdd(included, left), right)
                low--; high++
            }
            right == null || left != null && left > right -> {
                included = checkedAdd(included, requireNotNull(left))
                low--
            }
            else -> {
                included = checkedAdd(included, requireNotNull(right))
                high++
            }
        }
    }
    return levels[low].price to levels[high].price
}
