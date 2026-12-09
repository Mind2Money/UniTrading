package com.unitrading.chart.pine

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.cmeFuturesProduct
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Published exception for the equity products covered by the released IQFeed archive. */
internal class PineCmeHoliday(
    val skippedDate: LocalDate,
    val tradeDate: LocalDate,
    private val sessions: List<CmeElectronicSession>,
    private val normalClose: Long,
) {
    val daily = PineSecurityWindow(sessions.first().openMs, sessions.last().closeMs)

    fun sessionAt(time: Long): CmeElectronicSession? = if (time in daily.start until normalClose)
        sessions.firstOrNull { it.contains(time) } else cmeElectronicSessionAt(time)

    fun tradeDateAt(time: Long): LocalDate? = tradeDate.takeIf { sessions.any { it.contains(time) } }

    fun adjacentSession(window: PineSecurityWindow, direction: Int): PineSecurityWindow? {
        val index = sessions.indexOfFirst { it.openMs == window.start }
        return if (index < 0) null else sessions.getOrNull(index + direction)?.let { PineSecurityWindow(it.openMs, it.closeMs) }
    }

    fun firstOrLastSession(direction: Int): PineSecurityWindow {
        val session = if (direction > 0) sessions.first() else sessions.last()
        return PineSecurityWindow(session.openMs, session.closeMs)
    }
}

private val chicagoCalendarZone = TimeZone.of("America/Chicago")
private fun thanksgivingTime(date: Int, hour: Int, minute: Int = 0) =
    LocalDateTime(LocalDate(2026, 11, date), LocalTime(hour, minute)).toInstant(chicagoCalendarZone).toEpochMilliseconds()

// CME Globex Thanksgiving 2026. Both windows belong to Friday's trading date.
private val thanksgivingEquity = PineCmeHoliday(LocalDate(2026, 11, 26), LocalDate(2026, 11, 27), listOf(
    CmeElectronicSession(thanksgivingTime(25, 17), thanksgivingTime(26, 12)),
    CmeElectronicSession(thanksgivingTime(26, 17), thanksgivingTime(27, 12, 15)),
), thanksgivingTime(27, 16))

internal fun pineCmeHoliday(symbol: String): PineCmeHoliday? = when (cmeFuturesProduct(symbol)?.code) {
    "ES", "MES", "NQ", "MNQ" -> thanksgivingEquity
    else -> null
}

internal fun pineCmeSessionAt(symbol: String, time: Long): CmeElectronicSession? {
    val holiday = pineCmeHoliday(symbol)
    return if (holiday == null) cmeElectronicSessionAt(time) else holiday.sessionAt(time)
}

internal fun utcPineTradingDate(time: Long): LocalDate = Instant.fromEpochMilliseconds(time).toLocalDateTime(TimeZone.UTC).date
