package com.unitrading.rithmic

import com.unitrading.broker.Timeframe
import com.unitrading.broker.usesCmeElectronicSession

/** An hourly native bar already shares the session grid. Larger buckets need an uncut source interval. */
internal fun electronicBarSource(symbol: String, frame: Timeframe): Timeframe {
    // Electronic 12h, D and W all share one hourly history and live subscription.
    if (localTradingDateChart(symbol, frame)) return Timeframe.H1
    if (frame == Timeframe.W1) return Timeframe.D1
    if (frame.seconds <= Timeframe.HOUR || frame.seconds >= Timeframe.DAY || !usesCmeElectronicSession(symbol)) return frame
    var divisor = Timeframe.HOUR
    var remainder = frame.seconds % divisor
    while (remainder != 0) {
        val next = divisor % remainder
        divisor = remainder
        remainder = next
    }
    return Timeframe.ofSeconds(divisor)
}
