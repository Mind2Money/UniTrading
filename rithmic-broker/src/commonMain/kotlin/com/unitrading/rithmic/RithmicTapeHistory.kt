package com.unitrading.rithmic

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.MarketTrade
import com.unitrading.broker.DirectionSource
import com.unitrading.broker.Side
import com.unitrading.broker.marketdata.TapeReplayStatus
import com.unitrading.broker.marketdata.TradePacket
import com.unitrading.broker.marketdata.TradeStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

private const val TICK_BAR = 1
private const val NUM_TRADES = 119204
private const val BID_VOLUME = 119213
private const val ASK_VOLUME = 119214
private const val PAGE_SIZE = 10_000
private const val MIN_REQUEST_GAP_MS = 350L
private const val FIRST_SLICE_MS = 180_000L
private const val BASE_SLICE_MS = 900_000L
private const val MAX_SLICE_MS = 3_600_000L

/** R | Protocol 206, one trade per bar. Bound both ends, even when the venue has no trades today. */
internal fun ProtoWriter.tapeRequest(spec: RithmicSpec, from: Long, before: Long) {
    require(from in 1 until before && before <= Int.MAX_VALUE.toLong() * 1_000L)
    string(Rf.SYMBOL, spec.instrument.symbol)
    string(Rf.EXCHANGE, spec.exchange)
    int32(Rf.BAR_TYPE, TICK_BAR)
    int32(RangeBarFields.SUBTYPE, RangeBarFields.REGULAR)
    string(RangeBarFields.SPECIFIER, "1")
    int32(Rf.START_INDEX, (from / 1_000).toInt())
    int32(Rf.FINISH_INDEX, ((before + 999) / 1_000).toInt())
    // Same one-trade request as the standalone tick exporter. Walk backwards by
    // interval, not by reversing the venue's print order or capping the whole day.
    int32(Rf.DIRECTION, 1)
    int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
    int32(153642, 1)
}

/** The final timestamp is the execution. The opening stamp may be the request boundary.
 * Gateways can encode repeated int32 either as separate varints or packed bytes. */
private fun ProtoMessage.closeStamp(field: Int): Long? {
    var result: Long? = null
    for (value in values(field)) when (value) {
        is ProtoValue.Varint -> result = value.value
        is ProtoValue.Bytes -> {
            var offset = 0
            while (offset < value.value.size) {
                var decoded = 0L
                var shift = 0
                while (true) {
                    if (offset >= value.value.size || shift > 28) return null
                    val b = value.value[offset++].toInt() and 255
                    decoded = decoded or ((b and 127).toLong() shl shift)
                    if (b < 128) break
                    shift += 7
                }
                if (decoded > Int.MAX_VALUE) return null
                result = decoded
            }
        }
        else -> return null
    }
    return result
}

private fun ProtoMessage.replayTrade(spec: RithmicSpec): MarketTrade? {
    if (str(Rf.SYMBOL)?.trim()?.takeIf { it.isNotEmpty() }?.let { it != spec.instrument.symbol } == true ||
        str(Rf.EXCHANGE)?.trim()?.takeIf { it.isNotEmpty() }?.let { it != spec.exchange } == true ||
        int(Rf.BAR_TYPE)?.let { it != TICK_BAR } == true ||
        int(RangeBarFields.SUBTYPE)?.let { it != RangeBarFields.REGULAR } == true ||
        str(RangeBarFields.SPECIFIER)?.trim()?.takeIf { it.isNotEmpty() }?.let { it != "1" } == true ||
        long(NUM_TRADES)?.let { it != 1L } == true) return null
    val sec = closeStamp(RangeBarFields.BAR_SECONDS)?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
    val usecs = if (has(RangeBarFields.BAR_USECS)) closeStamp(RangeBarFields.BAR_USECS) ?: return null else 0L
    if (usecs !in 0..999_999) return null
    val price = double(Rf.CLOSE_PRICE)?.let(spec.scale::units)
        ?.takeIf { it > 0 && it % spec.instrument.tickSize == 0L } ?: return null
    if (has(Rf.OPEN_PRICE) && double(Rf.OPEN_PRICE)?.let(spec.scale::units) != price ||
        has(Rf.HIGH_PRICE) && double(Rf.HIGH_PRICE)?.let(spec.scale::units) != price ||
        has(Rf.LOW_PRICE) && double(Rf.LOW_PRICE)?.let(spec.scale::units) != price) return null
    val size = long(RangeBarFields.VOLUME)?.takeIf { it > 0 } ?: return null
    val bid = long(BID_VOLUME) ?: 0L
    val ask = long(ASK_VOLUME) ?: 0L
    // Empirical convention of the fitted Rithmic one-tick history feed only. Never
    // invert live transaction types, TDV quotes, or an unknown/mixed historical print.
    val side = when {
        bid == size && ask == 0L -> Side.BUY
        ask == size && bid == 0L -> Side.SELL
        else -> null
    }
    return MarketTrade(sec * 1_000 + usecs / 1_000, price, size, side,
        directionSource = if (side == null) DirectionSource.UNKNOWN else DirectionSource.BID_ASK_INFERRED,
        timeUs = if (has(RangeBarFields.BAR_USECS)) sec * 1_000_000 + usecs else null)
}

internal data class TapePage(val trades: List<MarketTrade>, val splitAt: Long?, val incomplete: Boolean)

/** Only accept a whole, disjoint half-open interval. Some servers include the finish
 * second. Others silently truncate at a multiple of 10,000 even with a success code. */
internal fun tapePage(parts: List<ProtoMessage>, spec: RithmicSpec, from: Long, before: Long,
                      limit: Int = PAGE_SIZE): TapePage {
    val missing = TapePage(emptyList(), null, true)
    if (parts.lastOrNull()?.rpCode()?.firstOrNull() !in listOf("0", "7")) return missing
    val rows = mutableListOf<MarketTrade>()
    var count = 0
    var invalid = false
    for (row in parts) {
        if (row.templateId != Rt.RESPONSE_TICK_BAR_REPLAY ||
            row.strings(Rf.RQ_HANDLER_RP_CODE).firstOrNull()?.let { it != "0" && it != "7" } == true) return missing
        if (!row.has(RangeBarFields.BAR_SECONDS) && !row.has(Rf.CLOSE_PRICE) && !row.has(RangeBarFields.VOLUME)) continue
        count++
        val trade = row.replayTrade(spec)
        if (trade == null) { invalid = true; continue }
        if (trade.timeMs in from until before) rows.add(trade)
    }
    if (count > 0 && count % limit == 0) {
        val start = from / 1_000
        val finish = (before + 999) / 1_000
        if (finish - start <= 1) return TapePage(rows, null, true)
        return TapePage(emptyList(), ((start + finish) / 2) * 1_000, false)
    }
    return TapePage(rows, null, invalid)
}

/**
 * Only the stream's serial decoder calls live and history. Exchange timestamps can lag the local
 * clock. Split on actual prints, so denied or empty history never masks a delayed live trade.
 * Each millisecond belongs to one source; identical trades within that source remain distinct.
 */
internal class TapeJoin(private val day: CmeElectronicSession) {
    var started = false // Accessed only under the broker lock.
    private val liveSeen = MutableStateFlow(false)
    val hasLive get() = liveSeen.value
    private var firstLive = day.closeMs
    private var lastHistory = day.openMs - 1

    fun live(packet: TradePacket): TradePacket {
        val trade = packet.trades.firstOrNull() ?: return packet
        if (!day.contains(trade.timeMs) || trade.timeMs <= lastHistory) return TradePacket()
        if (!liveSeen.value) liveSeen.value = true
        firstLive = minOf(firstLive, trade.timeMs)
        return packet
    }

    fun history(page: TapePage): TradePacket {
        // The cursor sends disjoint half-open ranges. Newer windows arrive first,
        // so lastHistory only guards late live duplicates.
        val trades = page.trades.filter { day.contains(it.timeMs) && it.timeMs < firstLive }
        trades.maxOfOrNull { it.timeMs }?.let { lastHistory = maxOf(lastHistory, it) }
        return TradePacket(trades, incomplete = page.incomplete)
    }
}

/** Keep the ticker active. The first small request paints recent candles quickly.
 * Every accepted range belongs to one trading date. Retry only the failing slice,
 * except when an entire fresh session returned no prints and needs another pass. */
internal suspend fun replayTapeDay(
    plant: RithmicPlant,
    stream: TradeStream,
    join: TapeJoin,
    spec: RithmicSpec,
    cutoff: Long,
    current: () -> Boolean,
) {
    val fromMs = stream.historyFromMs
    val ranges = stream.historyIntervals.asReversed().flatMap {
        stream.missingHistory(it.openMs, minOf(it.closeMs, cutoff)).asReversed()
            .map { range -> range.first to range.last + 1 }
    }
    var previousRequest: kotlin.time.TimeMark? = null
    var accepted = 0L
    var earliest = cutoff
    var emptyRetries = 0
    // A newly added contract can return a live tail while the earlier history is still
    // warming up. Count trading time only, so a recess never looks like a missing hour.
    val longSession = ranges.sumOf { (from, end) -> end - from } >= BASE_SLICE_MS

    suspend fun requestSlice(start: Long, end: Long): TapePage? {
        var retried = false
        while (current()) {
            previousRequest?.let { delay(MIN_REQUEST_GAP_MS - it.elapsedNow().inWholeMilliseconds) }
            if (!current()) return null
            previousRequest = TimeSource.Monotonic.markNow()
            val problem = try {
                val messages = plant.checkedRequest(Rt.REQUEST_TICK_BAR_REPLAY, 45_000, { current() }) {
                    tapeRequest(spec, start, end)
                }
                if (!current()) return null
                val page = tapePage(messages, spec, start, end)
                if (!page.incomplete || page.trades.isNotEmpty()) return page
                TapeReplayStatus.INVALID
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: RithmicRemoteException) {
                when (error.code) {
                    "stale", "closed" -> return null
                    "timeout" -> TapeReplayStatus.TIMEOUT
                    "continuation" -> TapeReplayStatus.INVALID
                    else -> TapeReplayStatus.REJECTED
                }
            } catch (_: Exception) {
                TapeReplayStatus.FAILED
            }
            if (!current()) return null
            if (!retried && (problem == TapeReplayStatus.TIMEOUT || problem == TapeReplayStatus.FAILED)) {
                retried = true
                stream.noteAutomaticRetry(problem)
                stream.historyState(TapeReplayStatus.RETRYING)
                delay(1_000)
            } else {
                stream.historyState(problem)
                if (!stream.awaitReplayRetry() || !current()) return null
                retried = false
            }
            stream.expectHistory()
        }
        return null
    }

    stream.expectHistory()
    while (current()) {
        // A retry is strictly older than the first accepted print. Never re-add a
        // millisecond, even when the server includes the requested finish second.
        val resumeBefore = earliest
        var width = if (accepted == 0L) FIRST_SLICE_MS else BASE_SLICE_MS
        for ((from, cutoffMs) in ranges) {
            var before = minOf(cutoffMs, resumeBefore)
            while (from < before && current()) {
                val start = maxOf(from, ((before + 999) / 1_000) * 1_000 - width)
                val pending = ArrayDeque<Pair<Long, Long>>()
                pending.addLast(start to before)
                var count = 0
                while (pending.isNotEmpty()) {
                    val (lo, hi) = pending.removeLast()
                    val page = requestSlice(lo, hi) ?: return
                    val mid = page.splitAt
                    if (mid != null) {
                        pending.addLast(lo to mid)
                        pending.addLast(mid to hi)
                        continue
                    }
                    if (page.trades.isNotEmpty() || page.incomplete) {
                        count += page.trades.size
                        page.trades.minOfOrNull { it.timeMs }?.let { earliest = minOf(earliest, it) }
                        accepted += page.trades.size
                        stream.sendHistoryPage(lo, hi) { join.history(page) }
                    }
                    stream.reportHistory(lo, accepted)
                }
                // Sparse overnight periods need fewer round trips. During bursts keep
                // the next interval small enough to avoid a large replay response.
                width = when {
                    count >= 8_000 -> maxOf(FIRST_SLICE_MS, width / 2)
                    width < BASE_SLICE_MS -> BASE_SLICE_MS
                    count < 2_000 -> minOf(width * 2, MAX_SLICE_MS)
                    count > 5_000 -> maxOf(FIRST_SLICE_MS, width / 2)
                    else -> width
                }
                before = start
            }
        }
        if (!current()) return
        val recentOnly = longSession && join.hasLive && earliest >= cutoff - FIRST_SLICE_MS
        if ((accepted > 0 && !recentOnly) || ranges.isEmpty() || fromMs > stream.contract.tradingDay.openMs) {
            stream.historyState(TapeReplayStatus.FINISHED)
            return
        }
        if (emptyRetries == 0) {
            emptyRetries++
            stream.noteAutomaticRetry(TapeReplayStatus.EMPTY)
            stream.historyState(TapeReplayStatus.RETRYING)
            delay(1_000)
        } else {
            stream.historyState(TapeReplayStatus.EMPTY)
            if (!stream.awaitReplayRetry() || !current()) return
            emptyRetries = 0
        }
        stream.expectHistory()
    }
}
