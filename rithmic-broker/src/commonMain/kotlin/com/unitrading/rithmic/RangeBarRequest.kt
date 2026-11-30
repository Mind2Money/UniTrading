package com.unitrading.rithmic

import com.unitrading.broker.RangeCandle
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.checkedMultiply
import com.unitrading.broker.formatFixed
import com.unitrading.broker.parseFixed

/** The history plant uses the tick-bar family for tick, volume and price-range bars. */
internal object RangeBarFields {
    const val SUBTYPE = 119208
    const val SPECIFIER = 148162
    const val RANGE = 2
    const val REGULAR = 1
    const val BAR_SECONDS = 119202
    const val BAR_USECS = 119203
    const val VOLUME = 119205
    const val SEQUENCE = 119225
    const val DIRECTION_LAST = 2
}

internal fun ProtoWriter.rangeBarIdentity(symbol: String, exchange: String, specifier: String) {
    require(symbol.isNotBlank() && exchange.isNotBlank() && specifier.isNotBlank())
    string(Rf.SYMBOL, symbol)
    string(Rf.EXCHANGE, exchange)
    int32(Rf.BAR_TYPE, RangeBarFields.RANGE)
    int32(RangeBarFields.SUBTYPE, RangeBarFields.REGULAR)
    string(RangeBarFields.SPECIFIER, specifier)
}

internal fun ProtoWriter.rangeBarSubscription(symbol: String, exchange: String, specifier: String, subscribe: Boolean) {
    rangeBarIdentity(symbol, exchange, specifier)
    int32(Rf.REQUEST, if (subscribe) RithmicEnums.REQUEST_SUBSCRIBE else RithmicEnums.REQUEST_UNSUBSCRIBE)
}

internal data class RithmicRangeRequest(val series: RangeSeries, val spec: RithmicSpec) {
    private val rangeUnits = checkedMultiply(spec.instrument.tickSize, series.ticks.toLong())
    // Rithmic's specified range is a price distance. Tradovate's size is a count of increments.
    val specifier = formatFixed(rangeUnits, spec.scale.decimals)

    fun matches(message: ProtoMessage, historical: Boolean): Boolean {
        val symbol = message.str(Rf.SYMBOL)?.trim()
        val exchange = message.str(Rf.EXCHANGE)?.trim()
        val type = message.int(Rf.BAR_TYPE)
        val subtype = message.int(RangeBarFields.SUBTYPE)
        val width = message.str(RangeBarFields.SPECIFIER)?.trim()
        val widthUnits = width?.let { parseFixed(if ('.' in it) it.trimEnd('0').trimEnd('.') else it, spec.scale.decimals) }
        return (if (historical) symbol == null || symbol == series.symbol else symbol == series.symbol) &&
            (if (historical) exchange == null || exchange == spec.exchange else exchange == spec.exchange) &&
            (if (historical) type == null || type == RangeBarFields.RANGE else type == RangeBarFields.RANGE) &&
            (subtype == null || subtype == RangeBarFields.REGULAR) &&
            (if (width == null) historical else widthUnits == rangeUnits)
    }

    fun replay(writer: ProtoWriter, start: Int, end: Int, count: Int) = with(writer) {
        rangeBarIdentity(series.symbol, spec.exchange, specifier)
        int32(Rf.START_INDEX, start)
        int32(Rf.FINISH_INDEX, end)
        int32(Rf.USER_MAX_COUNT, count)
        int32(Rf.DIRECTION, RangeBarFields.DIRECTION_LAST)
        int32(Rf.TIME_ORDER, RithmicEnums.TIME_ORDER_FORWARDS)
    }

    fun subscribe(writer: ProtoWriter, enable: Boolean) =
        writer.rangeBarSubscription(series.symbol, spec.exchange, specifier, enable)
}

internal fun decodeRithmicRangeBar(message: ProtoMessage, spec: RithmicSpec): RangeCandle? {
    val seconds = message.values(RangeBarFields.BAR_SECONDS).mapNotNull { (it as? ProtoValue.Varint)?.value }
    val micros = message.values(RangeBarFields.BAR_USECS).mapNotNull { (it as? ProtoValue.Varint)?.value }
    val start = seconds.firstOrNull()?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
    val fraction = micros.firstOrNull()?.takeIf { it in 0..999_999 } ?: if (micros.isEmpty()) 0L else return null
    val open = message.double(Rf.OPEN_PRICE)?.let(spec.scale::units) ?: return null
    val high = message.double(Rf.HIGH_PRICE)?.let(spec.scale::units) ?: return null
    val low = message.double(Rf.LOW_PRICE)?.let(spec.scale::units) ?: return null
    val close = message.double(Rf.CLOSE_PRICE)?.let(spec.scale::units) ?: return null
    if (high < maxOf(open, close) || low > minOf(open, close)) return null
    val volume = message.long(RangeBarFields.VOLUME)?.takeIf { it >= 0 }
    val firstSequence = message.strings(RangeBarFields.SEQUENCE).firstOrNull()?.takeIf { it.isNotBlank() && it.length <= 128 }
    // A completed bar can be observed in both replay and live. Use the first trade's sequence,
    // with its full opening stamp; older servers may only return the opening/closing stamps and OHLCV.
    val key = if (firstSequence != null) "seq:$start:$fraction:$firstSequence"
        else "bar:$start:$fraction:${seconds.last()}:${micros.lastOrNull()}:$open:$high:$low:$close:$volume"
    return RangeCandle(key, start * 1_000 + fraction / 1_000, open, high, low, close, volume)
}
