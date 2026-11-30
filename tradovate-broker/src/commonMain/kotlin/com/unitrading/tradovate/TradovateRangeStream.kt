package com.unitrading.tradovate

import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeCandleBook
import com.unitrading.broker.RangeChartIssue
import com.unitrading.broker.RangeChartSnapshot
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.checkedAdd
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

internal const val RANGE_HISTORY_BARS = 2_000

internal class TradovateRangeStream(val series: RangeSeries, requestedAt: Long) {
    private data class Row(val stamp: Instant, val candle: RangeCandle, val hasId: Boolean)
    private val book = RangeCandleBook(RANGE_HISTORY_BARS)
    private val history = mutableListOf<Row>()
    private val earlyLive = mutableListOf<Pair<List<Row>, Long>>()
    private var bufferedLiveBars = 0
    var historicalId: String? = null
        private set
    var realtimeId: String? = null
        private set
    var cancelId: JsonPrimitive? = null
        private set
    var historyTimeout: Job? = null
    var snapshot = RangeChartSnapshot(requestedAtMs = requestedAt)
        private set

    fun bind(response: JsonObject) {
        historicalId = chartSubscriptionKey(response["historicalId"])
        realtimeId = chartSubscriptionKey(response["realtimeId"])
        cancelId = (response[if (realtimeId == null) "historicalId" else "realtimeId"] as? JsonPrimitive)
            ?.takeIf { chartSubscriptionKey(it) != null }
        snapshot = snapshot.copy(subscribed = realtimeId != null)
        if (historicalId == null) historyFailed()
        else if (realtimeId == null) reject(RangeChartIssue.REQUEST_FAILED)
    }

    fun accept(channel: String, packet: JsonObject, receivedAt: Long) {
        val eoh = packet.bool("eoh") == true
        val historical = when {
            historicalId != realtimeId -> channel == historicalId
            else -> eoh || packet.str("s") == "db" || snapshot.historyBars == null && packet.str("s") != "s"
        }
        val array = packet["bars"] as? JsonArray
        val rows = array.orEmpty().mapNotNull { value -> (value as? JsonObject)?.let(::decode) }
        if ("tks" in packet || "bars" in packet && (array == null || rows.size != array.size)) {
            reject(RangeChartIssue.FORMAT_UNSUPPORTED)
        } else if (rows.isNotEmpty()) {
            if (historical && snapshot.historyBars == null) {
                history.addAll(rows)
                if (history.size > RANGE_HISTORY_BARS * 2) {
                    // A response can arrive in pages out of order. Retain the most recent window.
                    val latest = history.sortedBy { it.stamp }.takeLast(RANGE_HISTORY_BARS)
                    history.clear()
                    history.addAll(latest)
                }
            } else if (!historical) {
                if (snapshot.historyBars == null && historicalId != null && snapshot.issue != RangeChartIssue.HISTORY_UNAVAILABLE) {
                    earlyLive.add(rows to receivedAt)
                    bufferedLiveBars += rows.size
                    if (bufferedLiveBars > RANGE_HISTORY_BARS * 2) historyFailed()
                } else applyLive(rows, receivedAt)
            }
        }
        if (eoh && historical && snapshot.historyBars == null) finishHistory()
    }

    fun historyFailed() {
        if (snapshot.historyBars != null) return
        if (snapshot.issue == null) snapshot = snapshot.copy(issue = RangeChartIssue.HISTORY_UNAVAILABLE)
        finishHistory()
    }

    private fun finishHistory() {
        historyTimeout?.cancel()
        val ordered = LinkedHashMap<String, RangeCandle>()
        val occurrences = mutableMapOf<String, Int>()
        for (row in history.sortedBy { it.stamp }) {
            val candle = if (row.hasId) row.candle else {
                val next = (occurrences[row.candle.key] ?: 0) + 1
                occurrences[row.candle.key] = next
                row.candle.copy(key = row.candle.key + next)
            }
            ordered[candle.key] = candle
        }
        if (book.replace(ordered.values.sortedBy { it.timeMs })) {
            // If history timed out, retain usable rows and distinguish a partial history from a complete response.
            snapshot = snapshot.copy(candles = book.candles, historyBars = ordered.size)
        } else reject(RangeChartIssue.INVALID_UPDATE)
        history.clear()
        earlyLive.forEach { (rows, receivedAt) -> applyLive(rows, receivedAt) }
        earlyLive.clear()
        bufferedLiveBars = 0
    }

    private fun applyLive(rows: List<Row>, receivedAt: Long) {
        val before = book.candles
        val updated = LinkedHashMap<String, RangeCandle>()
        val latestMs = before.lastOrNull()?.timeMs
        for (row in rows.sortedBy { it.stamp }) {
            val incoming = row.candle
            val candle = if (row.hasId) incoming else {
                val sameTime = before.asReversed().asSequence().takeWhile { it.timeMs >= incoming.timeMs }
                val possible = sameTime
                    .filter { it.key.startsWith(incoming.key) && it.key !in updated }
                val exact = possible.firstOrNull { incoming.copy(key = it.key) == it }
                // In the timestamp-only form, an expanding candle with the same open is a
                // snapshot of the last bar. Distinct rows in one packet always retain their slots.
                val volume = incoming.volume
                val current = before.lastOrNull()?.takeIf {
                    val previousVolume = it.volume
                    it.key.startsWith(incoming.key) && it.key !in updated && it.open == incoming.open &&
                        incoming.high >= it.high && incoming.low <= it.low &&
                        (previousVolume == null || volume == null || volume >= previousVolume)
                }
                val match = exact ?: current
                if (match != null) incoming.copy(key = match.key) else {
                    val lastOccurrence = (sameTime + updated.values.asSequence())
                        .mapNotNull { it.key.takeIf { key -> key.startsWith(incoming.key) }?.removePrefix(incoming.key)?.toIntOrNull() }
                        .maxOrNull() ?: 0
                    incoming.copy(key = incoming.key + (lastOccurrence + 1))
                }
            }
            if (latestMs != null && candle.timeMs < latestMs && before.none { it.key == candle.key }) {
                reject(RangeChartIssue.INVALID_UPDATE)
                continue
            }
            updated[candle.key] = candle
        }
        if (updated.isEmpty()) return
        if (!book.update(updated.values.toList())) {
            reject(RangeChartIssue.INVALID_UPDATE)
            return
        }
        snapshot = snapshot.copy(candles = book.candles, liveUpdates = snapshot.liveUpdates + 1, lastLiveAtMs = receivedAt)
    }

    private fun reject(issue: RangeChartIssue) {
        snapshot = snapshot.copy(issue = issue, rejectedPackets = snapshot.rejectedPackets + 1)
    }

    private fun decode(bar: JsonObject): Row? {
        val rawTime = bar.str("timestamp") ?: return null
        val stamp = runCatching { Instant.parse(rawTime) }.getOrNull()
            ?: timestamp(rawTime)?.let { Instant.fromEpochMilliseconds(it) } ?: return null
        val open = bar.priceValue("open") ?: return null
        val high = bar.priceValue("high") ?: return null
        val low = bar.priceValue("low") ?: return null
        val close = bar.priceValue("close") ?: return null
        if (high < maxOf(open, close) || low > minOf(open, close)) return null
        val up = bar.long("upVolume")
        val down = bar.long("downVolume")
        val volume = if (up != null || down != null) runCatching { checkedAdd(up ?: 0, down ?: 0) }.getOrNull()?.takeIf { it >= 0 } else null
        val wireId = listOf("startTickId", "barId", "id").firstNotNullOfOrNull { chartSubscriptionKey(bar[it]) }
        val key = if (wireId != null) "id:$wireId" else "time:${stamp.epochSeconds}:${stamp.nanosecondsOfSecond}:"
        return Row(stamp, RangeCandle(key, stamp.toEpochMilliseconds(), open, high, low, close, volume), wireId != null)
    }
}
