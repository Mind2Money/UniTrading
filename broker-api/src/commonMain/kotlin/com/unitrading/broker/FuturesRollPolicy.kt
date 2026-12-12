package com.unitrading.broker

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlin.time.Instant

const val DAILY_CLOSE_VOLUME_ROLL = "VOLUME_DAILY_CLOSE"

@Serializable
data class FuturesRollBoundary(val old: DatedFuturesContract, val next: DatedFuturesContract,
    val effectiveAt: Long, val tradingDate: LocalDate, val referenceDate: LocalDate, val policy: String, val policyVersion: String,
    val volume: ConfirmedFuturesVolume? = null) {
    init {
        require(old.product == next.product && old.broker.brokerId == next.broker.brokerId && old.broker.productId == next.broker.productId)
        val expiryCrossover = policy == DAILY_CLOSE_VOLUME_ROLL && referenceDate == old.expirationDate &&
            volume != null && volume.tradingDate == referenceDate && volume.availableAt >= old.lastTradeAt
        require(old.quarterIndex < next.quarterIndex && effectiveAt >= 0 && effectiveAt < next.lastTradeAt &&
            (effectiveAt < old.lastTradeAt || expiryCrossover))
        require(referenceDate < tradingDate && policy.isNotBlank() && policyVersion.isNotBlank())
        require(volume?.let { it.tradingDate == referenceDate && it.availableAt <= effectiveAt && it.newVolume > it.oldVolume } != false)
    }
    fun matches(other: FuturesRollBoundary) = old.broker == other.old.broker && next.broker == other.next.broker &&
        effectiveAt == other.effectiveAt && tradingDate == other.tradingDate && referenceDate == other.referenceDate &&
        policy == other.policy && policyVersion == other.policyVersion && volume == other.volume
}

data class FuturesTimeline(val first: DatedFuturesContract, val boundaries: List<FuturesRollBoundary>,
    val firstSession: FuturesExchangeSession? = null) {
    init {
        require(boundaries.firstOrNull()?.old?.let { it == first } != false)
        require(boundaries.zipWithNext().all { (a, b) -> a.next == b.old && a.effectiveAt < b.effectiveAt && a.tradingDate < b.tradingDate })
    }
    fun at(at: Long): DatedFuturesContract? {
        if (firstSession?.let { at < it.opensAt } == true) return null
        val i = boundaries.binarySearchBy(at, selector = FuturesRollBoundary::effectiveAt)
        return (boundaries.getOrNull(if (i >= 0) i else -i - 2)?.next ?: first).takeIf { at < it.lastTradeAt }
    }
    fun forDate(date: LocalDate): DatedFuturesContract? =
        (boundaries.lastOrNull { it.tradingDate <= date }?.next ?: first)
            .takeIf { date <= it.expirationDate && firstSession?.let { start -> date < start.tradingDate } != true }
    fun upcoming(at: Long) = boundaries.firstOrNull { it.effectiveAt > at }
    fun observedRolls(at: Long): List<FuturesRollBoundary> =
        boundaries.takeWhile { it.effectiveAt <= at && it.knowledgeTime() <= at }
    fun observedContract(at: Long): DatedFuturesContract? =
        at(at)?.takeIf { boundaries.none { it.effectiveAt <= at && it.knowledgeTime() > at } }
    fun matches(other: FuturesTimeline): Boolean = first.broker == other.first.broker &&
        firstSession == other.firstSession &&
        boundaries.size == other.boundaries.size && boundaries.zip(other.boundaries).all { (a, b) -> a.matches(b) }
}

internal fun FuturesRollBoundary.knowledgeTime(): Long =
    if (policy == DAILY_CLOSE_VOLUME_ROLL) volume?.availableAt ?: 0L else volume?.usableAt ?: 0L

fun nativeUtcDate(ms: Long): LocalDate = Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.UTC).date
fun nativeDateStamp(date: LocalDate): Long = date.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
private val futuresChicago = TimeZone.of("America/Chicago")
fun cmeIndexLastTradeAt(date: LocalDate): Long =
    LocalDateTime(date, LocalTime(8, 30)).toInstant(futuresChicago).toEpochMilliseconds()

fun cmeIndexRollDate(year: Int, month: Int): LocalDate {
    require(month in listOf(3, 6, 9, 12))
    val first = LocalDate(year, month, 1)
    return first.plus((DayOfWeek.FRIDAY.ordinal - first.dayOfWeek.ordinal + 7) % 7 + 10, DateTimeUnit.DAY)
}

fun cmeExpectedRollOpen(contract: DatedFuturesContract): Long =
    LocalDateTime(cmeIndexRollDate(contract.year, contract.month).minus(1, DateTimeUnit.DAY), LocalTime(17, 0))
        .toInstant(futuresChicago).toEpochMilliseconds()

private fun calendarBoundary(old: DatedFuturesContract, next: DatedFuturesContract, session: FuturesExchangeSession,
    calendar: FuturesExchangeCalendar, policy: String): FuturesRollBoundary? {
    val reference = calendar.previous(session.tradingDate) ?: return null
    if (session.opensAt >= minOf(old.lastTradeAt, next.lastTradeAt)) return null
    return FuturesRollBoundary(old, next, session.opensAt, session.tradingDate, reference.tradingDate, policy, calendar.revision)
}

/** CME Calendar uses the exchange-supplied session, including its DST offset and holidays. */
fun cmeCalendarTimeline(registry: FuturesContractRegistry, calendar: FuturesExchangeCalendar): FuturesTimeline {
    require(registry.product.exchange == "CME" && nativeFuturesSymbol(registry.product.root) != null)
    val months = registry.contracts
    val firstIndex = months.indexOfFirst { cmeIndexRollDate(it.year, it.month) >= calendar.sessions.first().tradingDate }
        .let { if (it >= 0) it else months.lastIndex }
    val rolls = mutableListOf<FuturesRollBoundary>()
    for ((old, next) in months.drop(firstIndex).zipWithNext()) {
        if (next.quarterIndex - old.quarterIndex != 3) break
        val session = calendar.session(cmeIndexRollDate(old.year, old.month)) ?: break
        rolls += calendarBoundary(old, next, session, calendar, "CME_CALENDAR") ?: break
    }
    return FuturesTimeline(months[firstIndex], rolls)
}

fun fixedTradingDaysRoll(old: DatedFuturesContract, next: DatedFuturesContract,
    calendar: FuturesExchangeCalendar, tradingDays: Int): FuturesRollBoundary? {
    require(tradingDays > 0)
    val expiry = calendar.sessions.indexOfFirst { it.tradingDate == old.expirationDate }
    return calendar.sessions.getOrNull(expiry - tradingDays)?.let { calendarBoundary(old, next, it, calendar, "FIXED_TRADING_DAYS") }
}

@Serializable
data class ConfirmedFuturesVolume(val tradingDate: LocalDate, val oldVolume: Long, val newVolume: Long, val availableAt: Long,
    val observedAt: Long = availableAt) {
    /** Historical DailyBar data can reconstruct the roll but cannot prove its original publication time. */
    val usableAt get() = observedAt
    init { require(oldVolume >= 0 && newVolume >= 0 && availableAt in 0..observedAt) }
}

fun volumeRoll(old: DatedFuturesContract, next: DatedFuturesContract, calendar: FuturesExchangeCalendar,
    confirmations: List<ConfirmedFuturesVolume>, consecutiveDays: Int, after: Long = 0L): FuturesRollBoundary? {
    require(consecutiveDays > 0)
    val dates = confirmations.associateBy { it.tradingDate }
    require(dates.size == confirmations.size)
    return calendar.sessions.indices.asSequence().drop(consecutiveDays - 1).mapNotNull { i ->
        val days = calendar.sessions.subList(i - consecutiveDays + 1, i + 1)
        val evidence = days.map { day ->
            dates[day.tradingDate]?.takeIf { day.opensAt >= after && it.newVolume > it.oldVolume &&
                it.availableAt >= day.closesAt && day.closesAt < minOf(old.lastTradeAt, next.lastTradeAt) }
                ?: return@mapNotNull null
        }
        val available = evidence.maxOf { it.availableAt }
        val session = calendar.sessions.firstOrNull { it.tradingDate > days.last().tradingDate && it.opensAt >= available }
            ?: return@mapNotNull null
        if (calendar.unknownTradingDates.any { it > days.first().tradingDate && it <= session.tradingDate }) return@mapNotNull null
        if (session.opensAt >= minOf(old.lastTradeAt, next.lastTradeAt)) return@mapNotNull null
        FuturesRollBoundary(old, next, session.opensAt, session.tradingDate, evidence.last().tradingDate,
            "VOLUME_ROLL", "${calendar.revision}/volume-v2", evidence.last())
    }.minWithOrNull(compareBy(FuturesRollBoundary::effectiveAt, { it.volume?.availableAt }, FuturesRollBoundary::referenceDate))
}
