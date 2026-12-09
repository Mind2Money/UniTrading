package com.unitrading.chart.pine

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.cmeFuturesProduct
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal class PineCmeHoliday(
    val tradeDate: LocalDate, val skippedDates: Set<LocalDate>, val affected: PineSecurityWindow,
    private val sessions: List<CmeElectronicSession>,
) {
    val daily = PineSecurityWindow(sessions.first().openMs, sessions.last().closeMs)

    fun sessionAt(time: Long) = sessions.firstOrNull { it.contains(time) }

    fun adjacentSession(window: PineSecurityWindow, direction: Int): PineSecurityWindow? {
        val index = sessions.indexOfFirst { it.openMs == window.start }
        return if (index < 0) null else sessions.getOrNull(index + direction)?.let { PineSecurityWindow(it.openMs, it.closeMs) }
    }

    fun firstOrLastSession(direction: Int): PineSecurityWindow {
        val session = if (direction > 0) sessions.first() else sessions.last()
        return PineSecurityWindow(session.openMs, session.closeMs)
    }
}

internal class PineCmeSchedule(overrides: List<PineCmeHoliday>, val zone: TimeZone) {
    private val chronological = overrides.sortedBy { it.affected.start }
    private val byTradingDate = overrides.associateBy(PineCmeHoliday::tradeDate)
    val skippedDates = overrides.flatMap { it.skippedDates }.toSet()

    init {
        require(byTradingDate.size == overrides.size && skippedDates.none(byTradingDate::containsKey))
        require(chronological.zipWithNext().none { (left, right) -> left.affected.end > right.affected.start })
    }

    fun affectedAt(time: Long): PineCmeHoliday? {
        val index = chronological.binarySearchBy(time) { it.affected.start }.let { if (it >= 0) it else -it - 2 }
        return chronological.getOrNull(index)?.takeIf { time < it.affected.end }
    }

    fun tradeDateAt(time: Long): LocalDate? = affectedAt(time)?.takeIf { it.sessionAt(time) != null }?.tradeDate
    fun date(date: LocalDate): PineCmeHoliday? = byTradingDate[date]

    fun electronicSessionAt(time: Long): CmeElectronicSession? {
        val override = affectedAt(time)
        return if (override == null) cmeElectronicSessionAt(time) else override.sessionAt(time)
    }
}

internal class PineCmeCalendar private constructor(val revision: String, val updated: LocalDate, val sources: List<String>,
    private val schedules: Map<Pair<String, Boolean>, PineCmeSchedule>) {
    fun schedule(product: String, regular: Boolean) = schedules[product to regular]

    companion object {
        fun parse(tsv: String): PineCmeCalendar {
            val rows = tsv.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.map { it.split('\t') }.toList()
            require(rows.firstOrNull() == listOf("schema", "1"))
            fun meta(name: String) = rows.single { it.first() == name }.also { require(it.size == 2) }.last()
            val revision = meta("revision").also { require(it.isNotBlank()) }
            val updated = LocalDate.parse(meta("updated"))
            val sources = rows.filter { it.first() == "source" }.map { it.singleOrNull { url -> url.startsWith("https://") } ?: error("Invalid calendar source") }
            require(sources.isNotEmpty())
            val zones = mutableMapOf<Pair<String, Boolean>, TimeZone>()
            val rules = mutableMapOf<Pair<String, Boolean>, MutableList<PineCmeHoliday>>()
            for (row in rows.drop(1)) {
                if (row.first() in listOf("revision", "updated", "source")) continue
                require(row.size == 8) { "Invalid CME calendar data row" }
                val products = row[0].split(',').also { require(it.isNotEmpty() && it.all { code -> cmeFuturesProduct(code)?.code == code }) }
                require(row[1] == "ETH" || row[1] == "RTH")
                val regular = row[1] == "RTH"
                val zone = TimeZone.of(row[2])
                val date = LocalDate.parse(row[3]).also { require(it.dayOfWeek.ordinal < 5) }
                val skipped = row[4].takeUnless { it == "-" }?.split(',').orEmpty().map(LocalDate::parse).toSet()
                require(skipped.all { it < date && it.dayOfWeek.ordinal < 5 })
                fun moment(value: String) = LocalDateTime.parse(value).toInstant(zone).toEpochMilliseconds()
                val affected = PineSecurityWindow(moment(row[5]), moment(row[6]))
                val sessions = row[7].split(';').map { item ->
                    val bounds = item.split('/')
                    require(bounds.size == 2)
                    CmeElectronicSession(moment(bounds[0]), moment(bounds[1])).also {
                        require(it.openMs >= affected.start && it.closeMs <= affected.end && it.openMs < it.closeMs)
                    }
                }
                require(sessions.zipWithNext().none { (a, b) -> a.closeMs > b.openMs })
                require(Instant.fromEpochMilliseconds(sessions.last().closeMs - 1).toLocalDateTime(zone).date == date)
                val rule = PineCmeHoliday(date, skipped, affected, sessions)
                for (product in products) {
                    val key = product to regular
                    require(zones.getOrPut(key) { zone } == zone)
                    rules.getOrPut(key) { mutableListOf() }.add(rule)
                }
            }
            require(rules.isNotEmpty())
            return PineCmeCalendar(revision, updated, sources, rules.mapValues { (key, entries) -> PineCmeSchedule(entries, zones.getValue(key)) })
        }
    }
}

internal val pineCmeCalendar by lazy { PineCmeCalendar.parse(bundledPineCmeCalendar) }

internal fun pineCmeSchedule(symbol: String, regular: Boolean = false): PineCmeSchedule? =
    cmeFuturesProduct(symbol)?.let { pineCmeCalendar.schedule(it.code, regular) }

internal fun pineCmeSessionAt(symbol: String, time: Long): CmeElectronicSession? {
    val schedule = pineCmeSchedule(symbol)
    return if (schedule == null) cmeElectronicSessionAt(time) else schedule.electronicSessionAt(time)
}

internal fun utcPineTradingDate(time: Long): LocalDate = Instant.fromEpochMilliseconds(time).toLocalDateTime(TimeZone.UTC).date
