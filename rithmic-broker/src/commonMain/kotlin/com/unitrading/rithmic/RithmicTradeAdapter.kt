package com.unitrading.rithmic

import com.unitrading.broker.MarketTrade
import com.unitrading.broker.Side
import com.unitrading.broker.marketdata.TradePacket

internal fun rithmicTrade(price: Long, size: Long, time: Long, side: Int?) =
    rithmicTrade(price, size, time, side, null)

private fun rithmicTrade(price: Long, size: Long, time: Long, side: Int?, timeUs: Long?) =
    MarketTrade(time, price, size, when (side) {
        RithmicEnums.BUY -> Side.BUY
        RithmicEnums.SELL -> Side.SELL
        else -> null
    }, timeUs = timeUs)

/** Only actual ticker prints. A quote snapshot, clearing message or account fill cannot create volume. */
internal fun rithmicTradePacket(message: ProtoMessage, spec: RithmicSpec): TradePacket {
    if (message.templateId != Rt.LAST_TRADE || message.bool(Rf.IS_SNAPSHOT) == true ||
        (message.long(Rf.CLEAR_BITS) ?: 0L) and RithmicEnums.PRESENCE_LAST_TRADE.toLong() != 0L) return TradePacket()
    val size = message.size(Rf.TRADE_SIZE_64, Rf.TRADE_SIZE)?.takeIf { it > 0 } ?: return TradePacket()
    val price = message.double(Rf.TRADE_PRICE)?.let(spec.scale::units) ?: return TradePacket(incomplete = true)
    val time = message.timeMs() ?: return TradePacket(incomplete = true)
    val timeUs = message.long(Rf.USECS)?.takeIf { it in 0..999_999 }
        ?.let { time / 1_000 * 1_000_000 + it }
    return TradePacket(listOf(rithmicTrade(price, size, time, message.int(Rf.TRANSACTION_TYPE), timeUs)))
}
