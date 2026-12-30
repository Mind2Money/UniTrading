package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.MarketTrade
import com.unitrading.broker.ProfileLevel
import com.unitrading.broker.Side
import com.unitrading.broker.Timeframe
import com.unitrading.broker.analyzeOrderFlow

internal val pineFootprintSignatures = buildMap {
    put("request.footprint", pineSignature(1, "ticks_per_row", "va_percent", "imbalance_percent"))
    for (field in listOf("buy_volume", "sell_volume", "total_volume", "delta")) {
        put("footprint.$field", pineSignature(1, "id"))
        put("volume_row.$field", pineSignature(1, "id"))
    }
    for (field in listOf("rows", "poc", "vah", "val")) put("footprint.$field", pineSignature(1, "id"))
    put("footprint.get_row_by_price", pineSignature(2, "id", "price"))
    for (field in listOf("up_price", "down_price", "has_buy_imbalance", "has_sell_imbalance"))
        put("volume_row.$field", pineSignature(1, "id"))
}

internal fun pineFootprintFrame(frame: Timeframe): Timeframe =
    if (frame.seconds > Timeframe.MINUTE) Timeframe.M1 else Timeframe.ofSeconds(1)

internal class PineVolumeRow(
    private val level: ProfileLevel, val low: Double, val high: Double, val buyImbalance: Boolean, val sellImbalance: Boolean,
) {
    fun value(field: String): Any = when (field) {
        "buy_volume" -> level.buyVolume.toDouble()
        "sell_volume" -> level.sellVolume.toDouble()
        "total_volume" -> level.totalVolume.toDouble()
        "delta" -> level.delta.toDouble()
        "down_price" -> low
        "up_price" -> high
        "has_buy_imbalance" -> buyImbalance
        "has_sell_imbalance" -> sellImbalance
        else -> error("Unknown footprint row field: $field")
    }
}

internal class PineFootprint(
    val rows: List<PineVolumeRow>, val poc: Int, val valIndex: Int, val vahIndex: Int,
    val buy: Double, val sell: Double, val total: Double, val source: PineFootprintSource,
)

internal enum class PineFootprintSource(val label: String) {
    CLASSIFIED_TAPE("逐笔成交与券商方向"),
    PARTIALLY_CLASSIFIED_TAPE("逐笔成交含未知方向"),
    OHLCV_ESTIMATE("低周期 OHLCV 估算"),
    UNAVAILABLE("部分柱无可用数据"),
}

internal fun pineFootprintValue(name: String, args: PineArgs, arrays: PineArrays, charge: (Int) -> Unit): Any? {
    val ref = args["id"]
    val field = name.substringAfter('.')
    if (pineNa(ref)) return if (field.startsWith("has_")) false else null
    if (name.startsWith("volume_row.")) return (ref as? PineVolumeRow ?: args.error("需要 volume_row 对象")).value(field)
    val footprint = ref as? PineFootprint ?: args.error("需要 footprint 对象")
    return when (field) {
        "rows" -> arrays.readOnly("volume_row", footprint.rows, charge)
        "poc" -> footprint.rows[footprint.poc]
        "vah" -> footprint.rows[footprint.vahIndex]
        "val" -> footprint.rows[footprint.valIndex]
        "buy_volume" -> footprint.buy
        "sell_volume" -> footprint.sell
        "total_volume" -> footprint.total
        "delta" -> footprint.buy - footprint.sell
        "get_row_by_price" -> {
            val price = args.number("price")
            if (!price.isFinite()) null else {
                val i = footprint.rows.binarySearchBy(price) { it.low }
                footprint.rows.getOrNull(if (i >= 0) i else -i - 2)?.takeIf { price < it.high }
            }
        }
        else -> args.error("不支持的 footprint 读取方式")
    }
}

/**
 * Immutable snapshot of the order-flow session. Publish whole chunks by reference on a
 * live append, copying just the partial tail. Backfills may arrive behind the live tail.
 * Only a script that requests footprints needs this index.
 */
internal class PineSessionPrints private constructor(
    private val chunks: List<List<MarketTrade>>, override val size: Int,
) : AbstractList<MarketTrade>() {
    override fun get(index: Int): MarketTrade {
        if (index !in indices) throw IndexOutOfBoundsException()
        return chunks[index / CHUNK][index % CHUNK]
    }

    fun append(trades: List<MarketTrade>): PineSessionPrints {
        if (trades.isEmpty()) return this
        val added = trades.filter { it.size > 0 }.sortedBy { it.timeMs }
        if (added.isEmpty()) return this
        if (isNotEmpty() && added.first().timeMs < last().timeMs) return from(this + added)
        val full = size / CHUNK
        val tail = if (full == chunks.size) added else chunks.last() + added
        return PineSessionPrints(chunks.take(full) + tail.chunked(CHUNK), size + added.size)
    }

    companion object {
        private const val CHUNK = 1024
        fun from(trades: List<MarketTrade>): PineSessionPrints {
            val sorted = trades.filter { it.size > 0 }.sortedBy { it.timeMs }
            return PineSessionPrints(sorted.chunked(CHUNK), sorted.size)
        }
    }
}

/** Live classified prints when the tape covers the bar, otherwise volume from closed lower-period bars. */
internal class PineFootprints(
    private val context: PineSecurityContext?,
    private val instrument: Instrument,
    private val frame: Timeframe,
    private val includeIntrabars: (Timeframe, Int) -> Unit = { _, _ -> },
) {
    private data class Settings(val ticks: Int, val va: Double, val imbalance: Double)
    private var received: Settings? = null
    private var lastIndex = -1
    private var lastResult: PineFootprint? = null
    private val factor = pinePriceFactor(instrument)

    private val lowerFeeds by lazy {
        context?.feeds.orEmpty().entries
            .filter { (tf, bars) -> tf.seconds < frame.seconds && bars.isNotEmpty() }
            .sortedBy { it.key.seconds }
            .map { (tf, bars) -> tf to if ((1 until bars.size).any { bars[it].timeMs <= bars[it - 1].timeMs })
                bars.sortedBy(Candle::timeMs).distinctBy(Candle::timeMs) else bars }
    }
    private val tape by lazy {
        context?.footprintTape?.takeIf { tape ->
            !context.replay && tape.connected && tape.startedAtMs != null &&
                (tape.symbol == instrument.symbol || tape.symbol == instrument.executionSymbol)
        }
    }
    private val prints by lazy {
        val trades = tape?.trades.orEmpty()
        if (trades is PineSessionPrints) trades else trades.filter { it.size > 0 }.sortedBy { it.timeMs }
    }

    fun request(index: Int, candle: Candle, state: PineBarState, args: PineArgs, charge: (Int) -> Unit): PineFootprint? {
        val ticks = args.integer("ticks_per_row", 1, 1, 1_000_000)
        val va = args.number("va_percent", 70.0)
        val imbalance = args.number("imbalance_percent", 300.0)
        if (!va.isFinite() || va !in 1.0..100.0 || !imbalance.isFinite() || imbalance <= 0.0)
            args.error("footprint 的价值区须为 1–100%，不平衡比例须为正数")
        val settings = Settings(ticks, va, imbalance)
        if (received != null && received != settings) args.error("一个脚本只能读取一组 footprint 参数")
        received = settings
        if (index != lastIndex) {
            lastIndex = index
            lastResult = read(candle, state, settings, args, charge)
        }
        return lastResult
    }

    private fun read(candle: Candle, state: PineBarState, settings: Settings, args: PineArgs, charge: (Int) -> Unit): PineFootprint? {
        val source = context ?: return null
        val window = pineSecurityWindow(candle, frame, instrument, source.regular, source.electronic)
        val end = minOf(window.end, source.asOf ?: if (state.confirmed) window.end else window.start)
        if (end <= window.start || window.end == Long.MAX_VALUE) return null
        val total = candle.volume.takeIf { state.confirmed && end == window.end }
        val preferred = pineFootprintFrame(frame)
        if (preferred.seconds < frame.seconds) source.trackFeed(preferred, null, frame, args.line)

        val reported = liveTrades(window.start, end, total)
        val trades = reported
            ?: lowerFeeds.firstNotNullOfOrNull { (tf, bars) -> intrabarTrades(bars, tf, window.start, end, total, charge) }
            ?: return null
        if (trades.size > 20_000 || instrument.tickSize <= 0 || instrument.tickSize > Long.MAX_VALUE / settings.ticks) return null
        charge(trades.size * 2)
        val profile = try { analyzeOrderFlow(trades, frame, settings.ticks.toLong(), instrument.tickSize) }
            catch (_: ArithmeticException) { args.error("footprint 数据超出数值范围") }
        if (profile.levels.isEmpty()) return null
        val width = instrument.tickSize * settings.ticks
        val levels = profile.levels
        val priceRange = levels.last().price.toDouble() - levels.first().price.toDouble()
        val lastRow = (priceRange / width).toInt()
        if (lastRow !in 0 until 5_000) return null
        val rowCount = lastRow + 1
        charge(rowCount)
        val byPrice = levels.associateBy { it.price }
        val occupied = List(rowCount) { position ->
            val price = levels.first().price + position * width
            byPrice[price] ?: ProfileLevel(price, 0, 0, 0)
        }
        val poc = occupied.indices.maxBy { occupied[it].totalVolume }
        var lower = poc
        var upper = poc
        var included = occupied[poc].totalVolume.toDouble()
        val target = profile.totalVolume * (settings.va / 100.0)
        while (included < target && (lower > 0 || upper < occupied.lastIndex)) {
            val down = occupied.getOrNull(lower - 1)?.totalVolume ?: -1
            val up = occupied.getOrNull(upper + 1)?.totalVolume ?: -1
            val useUpper = up > down || up == down && upper - poc <= poc - lower
            val volume = if (useUpper) up else down
            if (included + volume > target) break
            included += volume
            if (useUpper) upper++ else lower--
        }
        val ratio = settings.imbalance / 100
        fun imbalance(a: Long, b: Long?) = a > 0 && b != null && a.toDouble() >= b * ratio
        val rows = occupied.mapIndexed { row, level ->
            PineVolumeRow(level, level.price / factor, (level.price.toDouble() + width) / factor,
                imbalance(level.buyVolume, occupied.getOrNull(row - 1)?.sellVolume),
                imbalance(level.sellVolume, occupied.getOrNull(row + 1)?.buyVolume))
        }
        val provenance = when {
            reported == null -> PineFootprintSource.OHLCV_ESTIMATE
            profile.totalUnknown > 0 -> PineFootprintSource.PARTIALLY_CLASSIFIED_TAPE
            else -> PineFootprintSource.CLASSIFIED_TAPE
        }
        return PineFootprint(rows, poc, lower, upper, profile.totalBuy.toDouble(), profile.totalSell.toDouble(),
            profile.totalVolume.toDouble(), provenance)
    }

    private fun liveTrades(start: Long, end: Long, total: Long?): List<MarketTrade>? {
        val source = tape ?: return null
        if (prints.isEmpty() || start < requireNotNull(source.startedAtMs) || source.truncated && start < prints.first().timeMs) return null
        val first = lowerBound(prints, start, MarketTrade::timeMs)
        val last = lowerBound(prints, end, MarketTrade::timeMs)
        return prints.subList(first, last).takeIf { it.isNotEmpty() && volumeMatches(it, total) }
    }

    private fun intrabarTrades(bars: List<Candle>, timeframe: Timeframe, start: Long, end: Long,
        total: Long?, charge: (Int) -> Unit): List<MarketTrade>? {
        val first = lowerBound(bars, start, Candle::timeMs)
        val until = lowerBound(bars, end, Candle::timeMs)
        if (first >= until || total == null && bars.first().timeMs > start) return null
        if (until - first > 20_000) return null
        charge(until - first)
        var side: Side? = null
        fun direction(index: Int): Side? {
            val bar = bars[index]
            val direct = bar.close.compareTo(bar.open)
            val moved = if (direct != 0) direct else bars.getOrNull(index - 1)?.let { bar.close.compareTo(it.close) } ?: 0
            return when {
                moved > 0 -> Side.BUY
                moved < 0 -> Side.SELL
                else -> null
            }
        }
        for (i in first - 1 downTo 0) {
            charge(1)
            val previous = direction(i)
            if (previous != null) {
                side = previous
                break
            }
        }
        var completed = 0
        val trades = ArrayList<MarketTrade>(until - first)
        for (i in first until until) {
            val bar = bars[i]
            if (bar.timeMs + timeframe.millis > end) break
            val size = bar.volume ?: return null
            completed++
            side = direction(i) ?: side
            if (size > 0) trades.add(MarketTrade(bar.timeMs, bar.close, size, side))
        }
        if (trades.isEmpty() || !volumeMatches(trades, total)) return null
        includeIntrabars(timeframe, completed)
        return trades
    }

    private fun volumeMatches(trades: List<MarketTrade>, total: Long?): Boolean {
        if (total == null) return true
        var remainder = total
        for (trade in trades) {
            if (trade.size > remainder) return false
            remainder -= trade.size
        }
        return remainder == 0L
    }

    private inline fun <T> lowerBound(list: List<T>, target: Long, time: (T) -> Long): Int {
        var low = 0
        var high = list.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (time(list[middle]) < target) low = middle + 1 else high = middle
        }
        return low
    }
}
