package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
private val cmeVenues = setOf("CME", "CBOT", "NYMEX", "COMEX")

private fun localDate(time: Long) = Instant.fromEpochMilliseconds(time).toLocalDateTime(chicago).date

internal fun tapeTradingDay(
    instrument: Instrument,
    now: Long,
    hours: List<CmeElectronicSession> = emptyList(),
): CmeElectronicSession? = tapeTradingIntervals(instrument, now, hours).dayBounds()

internal fun List<CmeElectronicSession>.dayBounds(): CmeElectronicSession? =
    if (size <= 1) firstOrNull() else CmeElectronicSession(first().openMs, last().closeMs)

/** All intervals of ONE trading date. A recess separates intervals, not trading dates. */
internal fun tapeTradingIntervals(
    instrument: Instrument,
    now: Long,
    hours: List<CmeElectronicSession>,
    calendar: CmeSchedule? = CmeTradingCalendars.schedule(instrument.symbol),
): List<CmeElectronicSession> {
    val local = Instant.fromEpochMilliseconds(now).toLocalDateTime(chicago)
    val cme = calendar != null || usesCmeElectronicSession(instrument.symbol) ||
        instrument.futures?.exchange?.uppercase() in cmeVenues
    val template = if (cme) {
        // During the daily maintenance break retain today's just-closed session.
        cmeElectronicSessionAt(now) ?: if (local.hour == 16) cmeElectronicSessionAt(now - 3_600_000L) else null
    } else {
        val date = local.date
        CmeElectronicSession(date.atStartOfDayIn(chicago).toEpochMilliseconds(),
            date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(chicago).toEpochMilliseconds())
    }

    if (calendar != null) {
        val date = calendar.dayAtOrBefore(now)
        if (date != null) {
            // An early close can remain visible until the next trading date, but never use
            // yesterday's session to fill a holiday or the time before a delayed open.
            return if (now < date.end || template != null && date.date == localDate(template.closeMs - 1))
                date.intervals else emptyList()
        }
        // covers() excludes the hours before the first open and after the last close.
        // A late opening or early close at either edge is still a known exception.
        if (template != null) {
            val expected = localDate(template.closeMs - 1)
            if (expected == calendar.days.first().date && now < calendar.days.first().start) return emptyList()
            if (expected == calendar.days.last().date && now >= calendar.days.last().end)
                return calendar.days.last().intervals
        }
    }

    if (hours.isEmpty()) return listOfNotNull(template)
    val active = hours.firstOrNull { it.contains(now) }
    if (template == null) return listOfNotNull(active)
    val today = hours.filter { it.openMs in template.openMs until template.closeMs }.sortedBy { it.openMs }
    if (active != null && active !in today) return listOf(active)
    if (today.isNotEmpty()) return if (now < today.first().openMs) emptyList() else today
    if (now >= hours.minOf { it.openMs } && now < hours.maxOf { it.closeMs }) return emptyList()
    return listOf(template)
}
