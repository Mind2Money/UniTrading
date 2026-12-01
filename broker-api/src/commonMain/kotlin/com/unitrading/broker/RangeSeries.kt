package com.unitrading.broker

import kotlinx.serialization.Serializable

/** Identifies a broker's range subscription separately from a time-based chart. */
data class RangeSeries(val symbol: String, val ticks: Int) {
    init {
        require(symbol.isNotBlank())
        require(ticks in 1..MAX_RANGE_TICKS)
    }
}

const val MAX_RANGE_TICKS = 10_000

/** Opt-in interface for native broker range data. The full set includes the background tabs. */
interface RangeChartFeed {
    val rangeCharts: kotlinx.coroutines.flow.StateFlow<Map<RangeSeries, RangeChartSnapshot>>
    fun watchRangeCharts(series: Set<RangeSeries>)
    fun retryRangeChart(series: RangeSeries)
    /** A user-panned chart may request an older page; [boundary] proves how it joins the visible page. */
    suspend fun olderRange(series: RangeSeries, boundary: List<RangeCandle>): List<RangeCandle> = emptyList()
}

data class RangeChartSnapshot(
    val candles: List<RangeCandle> = emptyList(),
    val requestedAtMs: Long? = null,
    val subscribed: Boolean = false,
    val historyBars: Int? = null,
    val liveUpdates: Int = 0,
    val lastLiveAtMs: Long? = null,
    val rejectedPackets: Int = 0,
    val issue: RangeChartIssue? = null,
    /** Only a numeric server status goes into the shared diagnostic, never an entire server response. */
    val serverCode: Int? = null,
)

enum class RangeChartIssue(val label: String) {
    DISCONNECTED("Range 行情已断开，等待重新订阅"),
    REQUEST_FAILED("券商未接受 Range 行情请求，请检查行情权限或重试"),
    HISTORY_UNAVAILABLE("未能读取券商 Range 历史，可重试"),
    FORMAT_UNSUPPORTED("券商返回的 Range 数据格式暂不支持"),
    AMBIGUOUS_UPDATE("券商 Range 更新缺少唯一标识，无法区分同时间的 K 线"),
    INVALID_UPDATE("收到无法匹配的 Range 更新，可重试"),
}

/**
 * [key] identifies the bar within its subscription, not its timestamp. A broker adapter is responsible for
 * ensuring its keys remain stable across updates; bars can have the same timestamp, even at microsecond precision.
 */
@Serializable
data class RangeCandle(val key: String, val timeMs: Long, val open: Long, val high: Long, val low: Long,
    val close: Long, val volume: Long? = null) {
    fun asCandle() = Candle(timeMs, open, high, low, close, volume)
    internal fun valid() = key.isNotBlank() && timeMs >= 0 && low <= minOf(open, close) && high >= maxOf(open, close) &&
        (volume == null || volume >= 0)
}

/** Distinct subscriptions needed after a set of tabs changes. Duplicate tabs share one subscription. */
data class RangeSubscriptionChange(val subscribe: Set<RangeSeries>, val unsubscribe: Set<RangeSeries>)

fun rangeSubscriptionChange(old: Collection<RangeSeries>, next: Collection<RangeSeries>): RangeSubscriptionChange {
    val previous = old.toSet()
    val requested = next.toSet()
    return RangeSubscriptionChange(requested - previous, previous - requested)
}

/**
 * Bounded ordered series. Snapshots are in broker order; an update changes a known key or appends a new bar.
 * A bad batch is rejected as a whole, leaving the last valid data visible. History paging is a separate snapshot.
 */
class RangeCandleBook(private val capacity: Int = 50_000) {
    init { require(capacity > 0) }
    var candles: List<RangeCandle> = emptyList()
        private set

    fun replace(snapshot: List<RangeCandle>): Boolean {
        if (!valid(snapshot)) return false
        candles = snapshot.takeLast(capacity)
        return true
    }

    fun update(batch: List<RangeCandle>): Boolean {
        if (batch.isEmpty()) return true
        if (!valid(batch)) return false
        // Most live events only change the newest bar or append one more.
        val last = candles.lastOrNull()
        if (batch.size == 1 && last?.key == batch[0].key) {
            if (candles.getOrNull(candles.lastIndex - 1)?.timeMs?.let { it > batch[0].timeMs } == true) return false
            if (last != batch[0]) candles = candles.dropLast(1) + batch[0]
            return true
        }
        val next = candles.toMutableList()
        val positions = next.mapIndexed { index, candle -> candle.key to index }.toMap()
        for (candle in batch) {
            val position = positions[candle.key]
            if (position == null) next.add(candle) else next[position] = candle
        }
        if (!valid(next)) return false
        candles = next.takeLast(capacity)
        return true
    }

    private fun valid(bars: List<RangeCandle>): Boolean {
        val keys = HashSet<String>(bars.size)
        var previous = Long.MIN_VALUE
        for (bar in bars) {
            if (!bar.valid() || bar.timeMs < previous || !keys.add(bar.key)) return false
            previous = bar.timeMs
        }
        return true
    }
}
