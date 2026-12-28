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
import kotlinx.coroutines.yield

private const val TICK_BAR = 1
private const val NUM_TRADES = 119204
private const val BID_VOLUME = 119213
private const val ASK_VOLUME = 119214
private const val PAGE_SIZE = 10_000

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
    int32(Rf.USER_MAX_COUNT, PAGE_SIZE)
    // Select the latest N rows but retain exchange order inside each page (including ties).
    int32(Rf.DIRECTION, RangeBarFields.DIRECTION_LAST)
    int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
}

private fun ProtoMessage.singleStamp(field: Int): Long? {
    val stamp = long(field) ?: return null
    return stamp.takeIf { values(field).all { (it as? ProtoValue.Varint)?.value == stamp } }
}

private fun ProtoMessage.replayTrade(spec: RithmicSpec): MarketTrade? {
    if (str(Rf.SYMBOL)?.trim()?.let { it != spec.instrument.symbol } == true ||
        str(Rf.EXCHANGE)?.trim()?.let { it != spec.exchange } == true ||
        int(Rf.BAR_TYPE)?.let { it != TICK_BAR } == true ||
        int(RangeBarFields.SUBTYPE)?.let { it != RangeBarFields.REGULAR } == true ||
        str(RangeBarFields.SPECIFIER)?.trim()?.let { it != "1" } == true ||
        long(NUM_TRADES)?.let { it != 1L } == true) return null
    val sec = singleStamp(RangeBarFields.BAR_SECONDS)?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
    val usecs = if (has(RangeBarFields.BAR_USECS)) singleStamp(RangeBarFields.BAR_USECS) ?: return null else 0L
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

internal data class TapePage(val trades: List<MarketTrade>, val next: Long?, val incomplete: Boolean)

/** Page boundaries are whole seconds. Re-read a split earliest second in full, preserving identical prints. */
internal fun tapePage(parts: List<ProtoMessage>, spec: RithmicSpec, from: Long, before: Long,
                      limit: Int = PAGE_SIZE): TapePage {
    val missing = TapePage(emptyList(), null, true)
    if (parts.lastOrNull()?.rpCode()?.firstOrNull() !in listOf("0", "7")) return missing
    val rows = mutableListOf<MarketTrade>()
    var count = 0
    var more = false
    var invalid = false
    var earliest = Long.MAX_VALUE
    for (row in parts) {
        if (row.templateId != Rt.RESPONSE_TICK_BAR_REPLAY ||
            row.strings(Rf.RQ_HANDLER_RP_CODE).firstOrNull()?.let { it != "0" && it != "7" } == true) return missing
        if (!row.str(Rf.REQUEST_KEY).isNullOrBlank()) more = true
        if (!row.has(RangeBarFields.BAR_SECONDS) && !row.has(Rf.CLOSE_PRICE) && !row.has(RangeBarFields.VOLUME)) continue
        count++
        val trade = row.replayTrade(spec)
        if (trade == null) { invalid = true; continue }
        earliest = minOf(earliest, trade.timeMs)
        if (trade.timeMs in from until before) rows.add(trade)
    }
    if (count < limit && !more || earliest < from) return TapePage(rows, null, invalid)
    if (earliest == Long.MAX_VALUE) return missing
    val boundary = (earliest / 1_000 + 1) * 1_000
    // A saturated second cannot be paged at a finer granularity. Keep what was
    // received, mark a gap and still walk back to the opening print.
    if (boundary >= before) {
        val prior = minOf(before - 1, earliest).floorDiv(1_000L) * 1_000
        return TapePage(rows, prior.takeIf { it > from }, true)
    }
    return TapePage(rows.filter { it.timeMs >= boundary }, boundary, invalid)
}

/**
 * Only the stream's serial decoder calls live and history. Exchange timestamps can lag the local
 * clock. Split on actual prints, so denied or empty history never masks a delayed live trade.
 * Each millisecond belongs to one source; identical trades within that source remain distinct.
 */
internal class TapeJoin(private val day: CmeElectronicSession) {
    var started = false // Accessed only under the broker lock.
    private var firstLive = day.closeMs
    private var lastHistory = day.openMs - 1

    fun live(packet: TradePacket): TradePacket {
        val trade = packet.trades.firstOrNull() ?: return packet
        if (!day.contains(trade.timeMs) || trade.timeMs <= lastHistory) return TradePacket()
        firstLive = minOf(firstLive, trade.timeMs)
        return packet
    }

    fun history(page: TapePage): TradePacket {
        // The cursor sends disjoint half-open ranges. A successful recent probe can
        // precede an older range, so lastHistory only guards late live duplicates.
        val trades = page.trades.filter { day.contains(it.timeMs) && it.timeMs < firstLive }
        trades.maxOfOrNull { it.timeMs }?.let { lastHistory = maxOf(lastHistory, it) }
        return TradePacket(trades, incomplete = page.incomplete)
    }
}

/** One replay per shared stream. Only a validated, published page advances the cursor.
 * A manual retry resumes the failed range with the original live cutoff, without a new ticker.
 */
internal suspend fun replayTapeDay(
    plant: RithmicPlant,
    stream: TradeStream,
    join: TapeJoin,
    spec: RithmicSpec,
    cutoff: Long,
    current: () -> Boolean,
) {
    stream.historyState(TapeReplayStatus.LOADING)
    for (interval in stream.historyIntervals.asReversed()) {
        if (!current()) return
        val from = maxOf(interval.openMs, stream.historyFromMs)
        val before = minOf(interval.closeMs, cutoff)
        if (from < before) replayInterval(plant, stream, join, spec, from, before, current)
    }
    if (current()) stream.historyState(TapeReplayStatus.FINISHED)
}

private suspend fun replayInterval(
    plant: RithmicPlant, stream: TradeStream, join: TapeJoin, spec: RithmicSpec,
    from: Long, cutoff: Long, current: () -> Boolean,
) {
    var before = cutoff
    var failures = 0
    var probeRecent = false
    val recentWidth = 15 * 60_000L
    while (from < before && current()) {
        // A venue may return an empty success for a long interval. Only try the recent
        // slice after two empty responses, and keep the earlier interval for backfill.
        val start = if (probeRecent) before - recentWidth else from
        var failure: TapeReplayStatus? = null
        val page = try {
            val messages = plant.checkedRequest(Rt.REQUEST_TICK_BAR_REPLAY, 45_000, { current() }) {
                tapeRequest(spec, start, before)
            }
            if (!current()) return
            tapePage(messages, spec, start, before)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: RithmicRemoteException) {
            // Rejections (including history limits and permission errors) require an
            // explicit retry. Do not resubmit the request on each incoming ticker event.
            failure = when (error.code) {
                "stale", "closed" -> return
                "timeout" -> TapeReplayStatus.TIMEOUT
                else -> TapeReplayStatus.REJECTED
            }
            null
        } catch (_: Exception) {
            failure = TapeReplayStatus.FAILED
            null
        }
        if (!current()) return
        // An entire page may belong to the split second. In that case the cursor
        // still advances and the next request will read that second in full.
        // The earlier part of a quiet session, or a small uncached tail, may contain no prints.
        if (page != null && !page.incomplete && page.trades.isEmpty() && page.next == null &&
            (before < cutoff || stream.historyFromMs > stream.contract.tradingDay.openMs)) return
        if (page == null || (page.trades.isEmpty() && page.next == null)) {
            val reason = failure ?: if (page?.incomplete == true) TapeReplayStatus.INVALID else TapeReplayStatus.EMPTY
            val transient = reason == TapeReplayStatus.EMPTY || reason == TapeReplayStatus.TIMEOUT ||
                reason == TapeReplayStatus.FAILED
            val tryRecent = reason == TapeReplayStatus.EMPTY && failures == 1 &&
                before == cutoff && before - from > recentWidth
            if ((transient && failures == 0) || tryRecent) {
                probeRecent = tryRecent
                failures++
                stream.historyState(TapeReplayStatus.RETRYING)
                delay(1_000L * failures)
            } else {
                stream.historyState(reason)
                if (!stream.awaitReplayRetry() || !current()) return
                probeRecent = false
                failures = 0
            }
            continue
        }

        val next = page.next ?: start
        probeRecent = false
        if (failures != 0) stream.historyState(TapeReplayStatus.LOADING)
        failures = 0
        stream.sendHistory { join.history(page) }
        check(next in from until before)
        before = next
        yield()
    }
}
