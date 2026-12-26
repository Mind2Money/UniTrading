package com.unitrading.broker.marketdata

import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
private val cmeVenues = setOf("CME", "CBOT", "NYMEX", "COMEX")

/** A half-open interval in exchange time. Prefer the current contract's hours, never its last open day. */
internal fun tapeTradingDay(
    instrument: Instrument,
    now: Long,
    hours: List<CmeElectronicSession> = emptyList(),
): CmeElectronicSession? {
    val local = Instant.fromEpochMilliseconds(now).toLocalDateTime(chicago)
    val cme = usesCmeElectronicSession(instrument.symbol) || instrument.futures?.exchange?.uppercase() in cmeVenues
    val template = if (cme) {
        // During the daily maintenance break keep the just-closed session until the next opening.
        cmeElectronicSessionAt(now) ?: if (local.hour == 16) cmeElectronicSessionAt(now - 3_600_000L) else null
    } else {
        val date = local.date
        CmeElectronicSession(date.atStartOfDayIn(chicago).toEpochMilliseconds(),
            date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(chicago).toEpochMilliseconds())
    }
    if (hours.isEmpty()) return template
    hours.firstOrNull { it.contains(now) }?.let { return it }
    if (template == null) return null
    // Keep even the first and last dated overrides: a late open must not start a template feed,
    // and an early close must not expand back to a regular session once the last row ends.
    val today = hours.filter { it.openMs in template.openMs until template.closeMs }
    if (today.isNotEmpty()) return today.filter { it.closeMs <= now }.maxByOrNull { it.closeMs }
    // A holiday inside a supplied calendar is not permission to backfill the previous session.
    if (now >= hours.minOf { it.openMs } && now < hours.maxOf { it.closeMs }) return null
    return template
}
