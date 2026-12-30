package com.unitrading.rithmic

import com.unitrading.broker.*

/**
 * Daily markers on the Rithmic wire are date labels. A calendar gives us a request
 * boundary and a closing instant, never a reason to combine, invent or relabel bars.
 */
private val CmeTradeDate.marker: Long get() = date.toEpochDays() * Timeframe.D1.millis

/** Inclusive last date to ask for, expressed as an exclusive timestamp in marker space. */
internal fun CmeSchedule?.dailyReplayEnd(at: Long): Long =
    this?.dayAtOrBefore(at)?.let { it.marker + Timeframe.D1.millis } ?: at

/** A holiday trade date can cover two civil days. Rithmic may supply a separate
 * label for the first day. UTC midnight must not promote that snapshot or make
 * its incomplete prices a failed close while the exchange session is ongoing. */
internal fun closedThrough(symbol: String, frame: Timeframe, at: Long): Long {
    val fallback = at - frame.millis
    // A short last hour completes at the scheduled halt, even without a later print.
    if (frame == Timeframe.H1) {
        val start = barStart(at, frame)
        val close = CmeTradingCalendars.schedule(symbol)?.at(start)?.closeMs
        return if (close != null && close <= at) start else fallback
    }
    if (frame != Timeframe.D1) return fallback
    val calendar = CmeTradingCalendars.schedule(symbol) ?: return fallback
    if (!calendar.covers(at)) return fallback
    return calendar.lastCompleted(at)?.marker ?: minOf(fallback, calendar.days.first().start - 1L)
}

/** Some daily pages contain an empty record for a holiday. Only allow a date
 * positively known to have no trading session. Real prices always win. */
internal fun CmeSchedule?.noTradeDate(marker: Long): Boolean {
    val days = this?.days ?: return false
    return marker in days.first().marker..days.last().marker &&
        days.binarySearch { it.marker.compareTo(marker) } < 0
}
