package com.unitrading.rithmic

import com.unitrading.broker.Candle
import com.unitrading.broker.MarketTrade

private const val TICK_BAR = 1
private const val TICK_TRADES = 119204
private const val MAX_PRINTS = 10_000

/** A single bounded TICK_BAR replay. Request one overlapping second to prove the history plant
 * has published through the cut. The overlap is evidence only, never part of chart volume. */
internal fun ProtoWriter.tickPrefix(spec: RithmicSpec, start: Long, cutoff: Long, witness: Long) {
    require(cutoff > start && cutoff - start <= 60_000L && witness in cutoff..cutoff + 60_000L)
    string(Rf.SYMBOL, spec.instrument.symbol)
    string(Rf.EXCHANGE, spec.exchange)
    int32(Rf.BAR_TYPE, TICK_BAR)
    int32(RangeBarFields.SUBTYPE, RangeBarFields.REGULAR)
    string(RangeBarFields.SPECIFIER, "1")
    int32(Rf.START_INDEX, (start / 1_000L).toInt())
    int32(Rf.FINISH_INDEX, (witness / 1_000L + 1).toInt())
    int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
    int32(Rf.USER_MAX_COUNT, MAX_PRINTS)
}

private fun ProtoMessage.tickStamp(field: Int): Long? {
    val values = values(field)
    val first = (values.firstOrNull() as? ProtoValue.Varint)?.value ?: return null
    return first.takeIf { values.all { (it as? ProtoValue.Varint)?.value == first } }
}

/** Require a successful, untruncated reply plus a matching trade on the live side. An empty
 * or lagging response is not proof that no trades occurred. Keep equal-stamped trades separate. */
internal fun tickSeconds(parts: List<ProtoMessage>, spec: RithmicSpec, start: Long, cutoff: Long,
                        live: List<MarketTrade>): List<Candle>? {
    if (parts.lastOrNull()?.rpCode()?.firstOrNull() != "0") return null
    val seconds = mutableMapOf<Long, Candle>()
    var previousMicros = Long.MIN_VALUE
    var records = 0
    var matched = false
    for (row in parts) {
        if (row.templateId != Rt.RESPONSE_TICK_BAR_REPLAY || !row.str(Rf.REQUEST_KEY).isNullOrBlank() ||
            row.strings(Rf.RQ_HANDLER_RP_CODE).firstOrNull()?.let { it != "0" } == true) return null
        if (!row.has(RangeBarFields.BAR_SECONDS) && !row.has(Rf.CLOSE_PRICE) && !row.has(Rf.OPEN_PRICE) &&
            !row.has(RangeBarFields.VOLUME) && !row.has(TICK_TRADES) && !row.has(Rf.HIGH_PRICE) && !row.has(Rf.LOW_PRICE)) continue
        if (++records >= MAX_PRINTS ||
            row.str(Rf.SYMBOL)?.trim()?.let { it != spec.instrument.symbol } == true ||
            row.str(Rf.EXCHANGE)?.trim()?.let { it != spec.exchange } == true ||
            row.int(Rf.BAR_TYPE)?.let { it != TICK_BAR } == true ||
            row.int(RangeBarFields.SUBTYPE)?.let { it != RangeBarFields.REGULAR } == true ||
            row.str(RangeBarFields.SPECIFIER)?.trim()?.let { it != "1" } == true ||
            row.long(TICK_TRADES)?.let { it != 1L } == true) return null
        val sec = row.tickStamp(RangeBarFields.BAR_SECONDS)?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
        val sub = if (row.has(RangeBarFields.BAR_USECS)) row.tickStamp(RangeBarFields.BAR_USECS) ?: return null else 0L
        val micros = sec * 1_000_000L + sub
        if (sub !in 0..999_999L || micros < previousMicros) return null
        previousMicros = micros
        val price = row.double(Rf.CLOSE_PRICE)?.let(spec.scale::units)
            ?.takeIf { it > 0 && it % spec.instrument.tickSize == 0L } ?: return null
        for (field in intArrayOf(Rf.OPEN_PRICE, Rf.HIGH_PRICE, Rf.LOW_PRICE))
            if (row.has(field) && row.double(field)?.let(spec.scale::units) != price) return null
        val size = row.long(RangeBarFields.VOLUME)?.takeIf { it > 0 } ?: return null
        val time = sec * 1_000L
        if (time < start) continue
        if (time >= cutoff) {
            if (!matched && live.any { it.timeMs == micros / 1_000L && it.price == price && it.size == size }) matched = true
            continue
        }
        val tick = Candle(time, price, price, price, price, size)
        val next = seconds[time]?.addLater(tick) ?: tick
        if (next.volume == null) return null
        seconds[time] = next
    }
    return if (matched) seconds.values.toList() else null
}
