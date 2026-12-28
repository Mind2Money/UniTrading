package com.unitrading.broker

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

@Serializable
private data class CalendarPacket(val schema: Int, val groups: List<CalendarGroup>)

@Serializable
private data class CalendarGroup(val products: List<String>, val days: List<List<Long>>)

private val venues = buildMap {
    fun add(venue: String, codes: String) = codes.split(' ').forEach { put(it, venue) }
    add("CME", "ES MES NQ MNQ RTY M2K 6A 6B 6C 6E 6J 6N 6S")
    add("NYMEX", "CL QM MCL")
    add("CBOT", "YM MYM ZN ZC")
    add("COMEX", "GC MGC SI SIL")
}

class CmeTradeDate internal constructor(val date: LocalDate, val intervals: List<CmeElectronicSession>) {
    val start = intervals.first().openMs
    val end = intervals.last().closeMs
    fun segment(time: Long) = intervals.firstOrNull { it.contains(time) }
}

/** A known break and an unknown timestamp outside the publication are different answers. */
class CmeSchedule internal constructor(val days: List<CmeTradeDate>) {
    fun covers(time: Long) = time >= days.first().start && time < days.last().end
    fun dayAtOrBefore(time: Long): CmeTradeDate? {
        if (!covers(time)) return null
        val index = days.binarySearchBy(time) { it.start }
        return days[if (index < 0) -index - 2 else index]
    }
    // A trading date may span multiple civil dates and several matching windows.
    // A break between them does not complete that trading date.
    fun lastCompletedIndex(time: Long): Int {
        if (!covers(time)) return -1
        val index = days.binarySearchBy(time) { it.end }
        return if (index >= 0) index else -index - 2
    }
    fun lastCompleted(time: Long): CmeTradeDate? = days.getOrNull(lastCompletedIndex(time))
    fun at(time: Long) = dayAtOrBefore(time)?.segment(time)
    fun closed(time: Long): Boolean? = if (covers(time)) at(time) == null else null

    /** Decline local resampling across a known interruption. Native candles stay authoritative. */
    fun permits(start: Long, end: Long): Boolean {
        if (end <= days.first().start || start >= days.last().end) return true
        return at(start)?.let { end <= it.closeMs } == true
    }
}

class CmeSnapshot internal constructor(val revision: String, private val schedules: Map<String, CmeSchedule>) {
    fun session(symbol: String, timeMs: Long) = cmeSessionOrTemplate(schedule(symbol), timeMs)

    /** Coverage of all contracts must include every published interval of that date. */
    fun tradingDates(date: LocalDate): List<CmeTradeDate> = schedules.values.distinct().mapNotNull { schedule ->
        schedule.days.getOrNull(schedule.days.binarySearchBy(date) { it.date })
    }

    fun schedule(symbol: String): CmeSchedule? {
        if (schedules.isEmpty()) return null
        val code = futuresProductCode(symbol)
        val venue = symbol.substringBefore(':', "").trim().uppercase().removeSuffix("_DL").removeSuffix("_MINI")
        if (venue.isNotEmpty() && venue != venues[code]) return null
        return schedules[code]
    }
}

/** Health of the shared download, separate from the immutable coverage and its revision. */
data class CmeSyncStatus(val checking: Boolean = false, val failed: Boolean = false,
    val confirmedRevision: String = "", val checkedAt: Long? = null)

/** Parse off the UI thread, then publish a whole immutable revision in a single operation. */
object CmeTradingCalendars {
    private val chicago = TimeZone.of("America/Chicago")
    private val active = MutableStateFlow(CmeSnapshot("", emptyMap()))
    val snapshots = active.asStateFlow()
    private val sync = MutableStateFlow(CmeSyncStatus())
    val syncStatus = sync.asStateFlow()
    fun checking() { sync.value = sync.value.copy(checking = true) }
    fun checked(success: Boolean) {
        sync.value = if (success) CmeSyncStatus(confirmedRevision = active.value.revision,
            checkedAt = kotlin.time.Clock.System.now().toEpochMilliseconds())
        else sync.value.copy(checking = false, failed = true)
    }

    /** Share the worker's in-flight cold start. No separate download per broker or product. */
    suspend fun awaitInitialCalendar(symbol: String, now: Long) {
        if (futuresProductCode(symbol) !in venues || !sync.value.checking || schedule(symbol)?.covers(now) == true) return
        withTimeoutOrNull(45_000L) { sync.first { !it.checking } }
    }
    fun schedule(symbol: String) = active.value.schedule(symbol)
    fun install(snapshot: CmeSnapshot) { active.value = snapshot }

    fun parse(revision: String, json: String): CmeSnapshot {
        require(revision.matches(Regex("[0-9a-f]{64}")) && json.length <= 6 * 1024 * 1024)
        val packet = Json.decodeFromString<CalendarPacket>(json)
        require(packet.schema == 1 && packet.groups.size in 1..venues.size)
        val result = mutableMapOf<String, CmeSchedule>()
        fun local(ms: Long) = Instant.fromEpochMilliseconds(ms).toLocalDateTime(chicago).date
        for (group in packet.groups) {
            require(group.products.isNotEmpty() && group.days.size in 90..4100)
            var previous: LocalDate? = null
            var last = 0L
            val schedule = CmeSchedule(group.days.map { row ->
                require(row.size in 3..33 && row.size % 2 == 1 && row[0] in 20000101L..20991231L)
                val ymd = row[0].toInt()
                val day = LocalDate(ymd / 10000, ymd / 100 % 100, ymd % 100)
                require(day.dayOfWeek.ordinal < 5 && (previous?.daysUntil(day) ?: 1) in 1..7)
                previous = day
                val segments = (1 until row.size step 2).map { i ->
                    val start = row[i]
                    val end = row[i + 1]
                    require(start >= last && end > start && end - start <= 172_800_000L)
                    require(local(start).daysUntil(day) in 0..6 && local(end - 1) <= day)
                    last = end
                    CmeElectronicSession(start, end)
                }
                require(local(last - 1) == day)
                CmeTradeDate(day, segments)
            })
            for (key in group.products) {
                val code = key.substringAfter(':')
                require(venues[code] != null && key == venues[code] + ":" + code && code !in result)
                result[code] = schedule
            }
        }
        require(result.keys == venues.keys)
        return CmeSnapshot(revision, result.toMap())
    }
}

fun cmeElectronicSessionAt(symbol: String, timeMs: Long): CmeElectronicSession? =
    cmeSessionOrTemplate(CmeTradingCalendars.schedule(symbol), timeMs)

internal fun cmeSessionOrTemplate(schedule: CmeSchedule?, time: Long): CmeElectronicSession? =
    if (schedule != null && schedule.covers(time)) schedule.at(time) else cmeElectronicSessionAt(time)
