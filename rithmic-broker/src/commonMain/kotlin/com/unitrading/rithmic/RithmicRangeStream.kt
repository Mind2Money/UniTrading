package com.unitrading.rithmic

import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeCandleBook
import com.unitrading.broker.RangeChartIssue
import com.unitrading.broker.RangeChartSnapshot
import kotlinx.coroutines.Job

internal const val RANGE_HISTORY_BARS = 2_000

internal class RithmicRangeStream(val request: RithmicRangeRequest, requestedAt: Long,
    cached: List<RangeCandle> = emptyList(), capacity: Int = RANGE_HISTORY_BARS) {
    var cached: List<RangeCandle> = cached
        private set
    fun cachedThrough(bars: List<RangeCandle>) { cached = bars }
    private val book = RangeCandleBook(capacity).also { require(it.replace(cached)) }
    private val liveKeys = mutableSetOf<String>()
    private val cachedKeys = cached.mapTo(mutableSetOf()) { it.key }
    private var joined = cached.isEmpty()
    private var sawReplay = false
    private fun visible(): List<RangeCandle> {
        if (joined || !sawReplay) return book.candles
        return book.candles.filter { it.key !in cachedKeys }.ifEmpty { cached }
    }
    fun markJoined() { joined = true; snapshot = snapshot.copy(candles = book.candles) }
    var replayJob: Job? = null
    var snapshot = RangeChartSnapshot(candles = cached, requestedAtMs = requestedAt)
        private set

    fun subscribed() {
        snapshot = snapshot.copy(subscribed = true)
    }

    fun replayRows(parts: List<ProtoMessage>): List<RangeCandle>? {
        val rows = parts.filter { it.has(RangeBarFields.BAR_SECONDS) || it.has(Rf.OPEN_PRICE) }
        val history = rows.mapNotNull { message ->
            message.takeIf { it.templateId == Rt.RESPONSE_TICK_BAR_REPLAY && request.matches(it, historical = true) }
                ?.let { decodeRithmicRangeBar(it, request.spec) }
        }
        return history.takeIf { it.size == rows.size }
    }

    fun completeHistory(parts: List<ProtoMessage>) {
        val history = replayRows(parts) ?: run { reject(RangeChartIssue.FORMAT_UNSUPPORTED); return }
        val liveByOpening = book.candles.filter { it.key in liveKeys }.groupBy { openingStamp(it.key) }
        val ambiguousOverlap = history.any { historical ->
            liveByOpening[openingStamp(historical.key)].orEmpty().any { live ->
                historical.key.startsWith("bar:") || live.key.startsWith("bar:")
            }
        }
        val retainedHistory = if (ambiguousOverlap) {
            // Keep the established live bars and the history strictly preceding them.
            // The overlapping portion needs an identifier to distinguish its bars.
            reject(RangeChartIssue.AMBIGUOUS_UPDATE)
            val firstLive = liveByOpening.keys.filterNotNull().minWithOrNull(compareBy({ it.first }, { it.second }))
            history.filter { bar ->
                val stamp = openingStamp(bar.key)
                firstLive != null && stamp != null &&
                    (stamp.first < firstLive.first || stamp.first == firstLive.first && stamp.second < firstLive.second)
            }
        } else history
        // The live feed is started before replay. When they overlap, the live version wins, in the
        // position of the original bar, so multiple bars within one millisecond retain their order.
        val merged = LinkedHashMap<String, RangeCandle>()
        val unsequencedOccurrences = mutableMapOf<String, Int>()
        for (bar in retainedHistory) {
            // Some servers omit the optional trade sequence. Two distinct completed bars can
            // then have identical timestamps and OHLCV; preserve both replay records.
            val occurrence = if (bar.key.startsWith("bar:")) {
                (unsequencedOccurrences[bar.key] ?: 0).also { unsequencedOccurrences[bar.key] = it + 1 }
            } else 0
            val key = if (occurrence == 0) bar.key else "${bar.key}:duplicate:$occurrence"
            merged[key] = bar.copy(key = key)
        }
        book.candles.forEach { merged[it.key] = it }
        if (!book.replace(merged.values.sortedBy { it.timeMs })) {
            reject(RangeChartIssue.INVALID_UPDATE)
            return
        }
        if (history.isNotEmpty()) sawReplay = true
        snapshot = snapshot.copy(candles = visible(), historyBars = retainedHistory.size)
    }

    fun live(message: ProtoMessage, receivedAt: Long) {
        val bar = decodeRithmicRangeBar(message, request.spec)
        if (bar == null) {
            reject(RangeChartIssue.FORMAT_UNSUPPORTED)
            return
        }
        val previous = book.candles.lastOrNull()
        if (previous != null &&
            (bar.key.startsWith("bar:") || previous.key.startsWith("bar:")) &&
            openingStamp(bar.key) == openingStamp(previous.key)) {
            // Without both opening sequences, two bars beginning in the same microsecond
            // cannot be distinguished from two updates to one bar. Keep the known data.
            reject(RangeChartIssue.AMBIGUOUS_UPDATE)
            return
        }
        if (!book.update(listOf(bar))) {
            reject(RangeChartIssue.INVALID_UPDATE)
            return
        }
        liveKeys.add(bar.key)
        snapshot = snapshot.copy(candles = visible(), liveUpdates = snapshot.liveUpdates + 1, lastLiveAtMs = receivedAt)
    }

    fun reject(issue: RangeChartIssue) {
        snapshot = snapshot.copy(issue = issue, rejectedPackets = snapshot.rejectedPackets + 1)
    }

    fun historyFailed(code: Int?) {
        snapshot = snapshot.copy(issue = RangeChartIssue.HISTORY_UNAVAILABLE, serverCode = code)
    }
}

private fun openingStamp(key: String): Pair<Long, Long>? {
    val fields = key.split(':', limit = 4)
    if (fields.size != 4 || fields[0] !in setOf("bar", "seq")) return null
    return (fields[1].toLongOrNull() ?: return null) to (fields[2].toLongOrNull() ?: return null)
}

internal fun List<ProtoMessage>.requireRangeSuccess(template: Int) {
    val reply = lastOrNull()
    if (reply?.templateId == template && reply.rpCode().firstOrNull() == "0") return
    throw RithmicRemoteException(reply?.rpCode()?.firstOrNull() ?: "no-ack", "Rithmic Range 订阅未确认")
}

internal fun rangeCode(error: Exception) = (error as? RithmicRemoteException)?.code?.toIntOrNull()
