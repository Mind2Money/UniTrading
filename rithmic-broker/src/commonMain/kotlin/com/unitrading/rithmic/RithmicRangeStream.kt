package com.unitrading.rithmic

import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeCandleBook
import com.unitrading.broker.RangeChartIssue
import com.unitrading.broker.RangeChartSnapshot
import kotlinx.coroutines.Job

internal const val RANGE_HISTORY_BARS = 2_000

internal class RithmicRangeStream(val request: RithmicRangeRequest, requestedAt: Long) {
    private val book = RangeCandleBook(RANGE_HISTORY_BARS)
    var replayJob: Job? = null
    var snapshot = RangeChartSnapshot(requestedAtMs = requestedAt)
        private set

    fun subscribed() {
        snapshot = snapshot.copy(subscribed = true)
    }

    fun completeHistory(parts: List<ProtoMessage>) {
        val rows = parts.filter { it.has(RangeBarFields.BAR_SECONDS) || it.has(Rf.OPEN_PRICE) }
        val history = rows.mapNotNull { message ->
            message.takeIf { it.templateId == Rt.RESPONSE_TICK_BAR_REPLAY && request.matches(it, historical = true) }
                ?.let { decodeRithmicRangeBar(it, request.spec) }
        }
        if (history.size != rows.size) {
            reject(RangeChartIssue.FORMAT_UNSUPPORTED)
            return
        }
        // The live feed is started before replay. When they overlap, the live version wins, in the
        // position of the original bar, so multiple bars within one millisecond retain their order.
        val merged = LinkedHashMap<String, RangeCandle>()
        val unsequencedOccurrences = mutableMapOf<String, Int>()
        for (bar in history) {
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
        snapshot = snapshot.copy(candles = book.candles, historyBars = history.size)
    }

    fun live(message: ProtoMessage, receivedAt: Long) {
        val bar = decodeRithmicRangeBar(message, request.spec)
        if (bar == null) {
            reject(RangeChartIssue.FORMAT_UNSUPPORTED)
            return
        }
        if (!book.update(listOf(bar))) {
            reject(RangeChartIssue.INVALID_UPDATE)
            return
        }
        snapshot = snapshot.copy(candles = book.candles, liveUpdates = snapshot.liveUpdates + 1, lastLiveAtMs = receivedAt)
    }

    fun reject(issue: RangeChartIssue) {
        snapshot = snapshot.copy(issue = issue, rejectedPackets = snapshot.rejectedPackets + 1)
    }

    fun historyFailed(code: Int?) {
        snapshot = snapshot.copy(issue = RangeChartIssue.HISTORY_UNAVAILABLE, serverCode = code)
    }
}

internal fun List<ProtoMessage>.requireRangeSuccess(template: Int) {
    val reply = lastOrNull()
    if (reply?.templateId == template && reply.rpCode().firstOrNull() == "0") return
    throw RithmicRemoteException(reply?.rpCode()?.firstOrNull() ?: "no-ack", "Rithmic Range 订阅未确认")
}

internal fun rangeCode(error: Exception) = (error as? RithmicRemoteException)?.code?.toIntOrNull()
