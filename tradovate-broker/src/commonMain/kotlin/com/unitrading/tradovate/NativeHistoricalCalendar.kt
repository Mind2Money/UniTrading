package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
internal const val HISTORICAL_GLOBEX_REVISION = "cme-globex-2026-12-12.2"
private val reviewedFrom = LocalDate(2025, 12, 29)
private val reviewedThrough = LocalDate(2026, 12, 31)
private val combinedTradeDates = mapOf(LocalDate(2026, 9, 7) to LocalDate(2026, 9, 8),
    LocalDate(2026, 11, 26) to LocalDate(2026, 11, 27))
private val closedTradeDates = combinedTradeDates.keys + setOf(LocalDate(2026, 1, 1), LocalDate(2026, 12, 25))
private val christmasEve = LocalDate(2026, 12, 24)

// The exchange lists these holiday windows. Unverified hours stay unknown even when a dated bar exists.
private val unreviewedHolidayHours = setOf(
    "2026-01-19", "2026-01-20", "2026-02-16", "2026-02-17",
    "2026-04-02", "2026-04-03", "2026-05-25", "2026-05-26", "2026-06-18", "2026-06-19",
    "2026-07-03", "2026-07-06",
).map(LocalDate::parse).toSet()

private fun weekend(date: LocalDate) = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
private fun localTime(date: LocalDate, hour: Int, minute: Int = 0) =
    LocalDateTime(date, LocalTime(hour, minute)).toInstant(chicago).toEpochMilliseconds()

internal fun historicalTradingDate(time: Long, daily: Boolean = false): LocalDate {
    if (daily) return nativeUtcDate(time)
    val local = Instant.fromEpochMilliseconds(time).toLocalDateTime(chicago)
    return if (local.time.hour >= 17) local.date.plus(1, DateTimeUnit.DAY) else local.date
}

internal fun historicalDayStart(date: LocalDate, daily: Boolean): Long =
    if (daily) nativeDateStamp(date) else localTime(date.minus(1, DateTimeUnit.DAY), 17)

internal fun NativeTradovateDirectory.requiresHistoricalCalendar(frame: Timeframe, from: Long, until: Long): Boolean {
    val first = calendar.sessions.first()
    val seed = timeline.firstSession ?: first
    val verifiedFrom = if (frame.isDaily) nativeDateStamp(maxOf(first.tradingDate, seed.tradingDate)) else maxOf(first.opensAt, seed.opensAt)
    if (from < verifiedFrom) return true
    var date = historicalTradingDate(from, frame.isDaily)
    val end = minOf(historicalTradingDate(until - 1, frame.isDaily), calendar.sessions.last().tradingDate)
    while (date <= end) {
        if (calendar.session(date) == null && (date in calendar.unknownTradingDates || reviewedGlobexSession(registry.product, date) != null))
            return true
        date = date.plus(1, DateTimeUnit.DAY)
    }
    return false
}

internal fun reviewedGlobexSession(product: FuturesProductId, date: LocalDate): FuturesExchangeSession? {
    if (nativeFuturesRule(product.root)?.exchange != product.exchange || product.timeZone != chicago.id ||
        date !in reviewedFrom..reviewedThrough || weekend(date) || date in unreviewedHolidayHours || date in closedTradeDates) return null
    val previous = date.minus(1, DateTimeUnit.DAY)
    if (date in combinedTradeDates.values) {
        // Published holiday schedules merge the shortened session into the following trade date.
        val equity = product.exchange == "CME"
        val thanksgiving = date.month.ordinal + 1 == 11
        val close = if (thanksgiving) localTime(date, if (equity) 12 else 13, if (equity) 15 else 45) else localTime(date, 16)
        return FuturesExchangeSession(date, localTime(previous.minus(1, DateTimeUnit.DAY), 17),
            close,
            listOf(CandleHistorySpan(localTime(previous, if (equity) 12 else 13, if (equity) 0 else 30), localTime(previous, 17))))
    }
    if (date == christmasEve) return if (product.exchange == "CME")
        FuturesExchangeSession(date, localTime(previous, 17), localTime(date, 12, 15)) else null
    return FuturesExchangeSession(date, localTime(previous, 17), localTime(date, 16))
}

@Serializable
private data class HistoricalSessionEvidence(val session: FuturesExchangeSession, val source: String, val revision: String)

@Serializable
private data class HistoricalCalendarFile(val host: String, val sessions: List<HistoricalSessionEvidence>,
    val contracts: List<DatedFuturesContract>)

/** Historical evidence is separate from the directory and hours used for live streams and orders. */
internal class NativeHistoricalCalendar(private val store: CandleCacheStore, private val host: () -> String,
    private val now: () -> Long, private val archive: ArchivedNativeReferences = ArchivedNativeReferences(store)) {
    private val locks = Array(8) { Mutex() }

    private fun key(registry: FuturesContractRegistry, market: String) =
        "native-historical-calendar-v1-${registry.brokerId}-${market.hashCode().toUInt().toString(16)}-${registry.product.root}"

    private suspend fun stored(registry: FuturesContractRegistry, market: String): HistoricalCalendarFile? =
        store.read(key(registry, market))?.let { runCatching { Json.decodeFromString<HistoricalCalendarFile>(it) }.getOrNull() }
            ?.takeIf { it.host == market }

    suspend fun remember(directory: NativeTradovateDirectory) {
        val registry = directory.registry
        val market = host()
        locks[(registry.product.root.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            val old = stored(registry, market)
            val bank = merge(registry, market, old, directory.calendar.sessions)
            if (bank != old && host() == market) store.write(key(registry, market), Json.encodeToString(bank))
        }
    }

    suspend fun expand(directory: NativeTradovateDirectory, core: NativeTradovateDirectory, from: Long): NativeTradovateDirectory {
        val registry = directory.registry
        val market = host()
        return locks[(registry.product.root.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            val previous = stored(registry, market)
            val bank = merge(registry, market, previous, core.calendar.sessions + directory.calendar.sessions)
            val product = registry.product
            val at = now()
            val imported = try { archive.hours(product).associateBy { it.date } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                currentCoroutineContext()[NativeHistoryTrace]?.directoryFailure = "HISTORICAL_ARCHIVE_INVALID"
                emptyMap()
            }
            val closed = closedTradeDates + imported.values.filter { it.session == null }.map { it.date } -
                imported.values.filter { it.session != null }.map { it.date }.toSet()
            val observed = bank.sessions.associateBy { it.session.tradingDate }
            val coreDates = core.calendar.sessions.associateBy(FuturesExchangeSession::tradingDate)
            val publicRule = mutableListOf<HistoricalSessionEvidence>()
            val unknown = linkedSetOf<LocalDate>()
            val first = historicalTradingDate(from).minus(1, DateTimeUnit.DAY)
            val last = maxOf(core.calendar.sessions.last().tradingDate, historicalTradingDate(at))
            var date = first
            while (date <= last) {
                val exchange = reviewedGlobexSession(product, date)?.takeIf { it.closesAt <= at }
                val official = exchange?.let { HistoricalSessionEvidence(it, "CME-Globex", HISTORICAL_GLOBEX_REVISION) }
                val live = coreDates[date]?.let { HistoricalSessionEvidence(it, "Tradovate-tradingSession", "v1") }
                val archived = imported[date]?.let { row ->
                    row.session?.let { HistoricalSessionEvidence(it, "CME-Globex-Official", row.revision) }
                }
                val evidence = when {
                    date in closed -> null
                    archived != null -> archived
                    date in combinedTradeDates.values || date == christmasEve -> official ?: live ?: observed[date]
                    else -> live ?: observed[date] ?: official
                }
                if (evidence != null) publicRule += evidence
                else if (!weekend(date) && date !in closed && date < historicalTradingDate(at)) unknown += date
                date = date.plus(1, DateTimeUnit.DAY)
            }
            // Keep evidence on both sides of a gap. Volume attribution decides what can join the timeline.
            val sessions = (core.calendar.sessions.filter { it.tradingDate !in closed } + publicRule.map { it.session })
                .associateBy(FuturesExchangeSession::tradingDate).values
                .sortedBy(FuturesExchangeSession::tradingDate)
            val conflicts = sessions.zipWithNext().filter { (left, right) -> left.closesAt > right.opensAt }
                .map { (left, right) -> if (left.tradingDate in coreDates) right.tradingDate else left.tradingDate }.toSet()
            val proven = sessions.filter { it.tradingDate !in conflicts }
            val archive = bank.copy(sessions = (bank.sessions + publicRule).associateBy { it.session.tradingDate }.values
                .sortedBy { it.session.tradingDate })
            check(host() == market) { "历史日历读取期间行情来源已变化" }
            if (archive != previous) store.write(key(registry, market), Json.encodeToString(archive))
            val full = FuturesContractRegistry(product, registry.brokerId, registry.revision, registry.checkedAt, registry.validUntil, bank.contracts)
            NativeTradovateDirectory(full, FuturesExchangeCalendar(HISTORICAL_GLOBEX_REVISION, proven,
                (unknown + conflicts) - proven.map(FuturesExchangeSession::tradingDate).toSet()), directory.specifications + core.specifications,
                core.timeline, core.volumeCheck, publicRule.map { "${it.source}/${it.revision}" }.distinct())
        }
    }

    private fun merge(registry: FuturesContractRegistry, market: String, stored: HistoricalCalendarFile?,
        sessions: List<FuturesExchangeSession>): HistoricalCalendarFile {
        val contracts = registry.contracts.associateBy(DatedFuturesContract::quarterIndex).toMutableMap()
        val first = registry.contracts.first()
        for (known in stored?.contracts.orEmpty()) {
            if (known.product == registry.product && known.broker.brokerId == registry.brokerId && known.broker.productId == first.broker.productId &&
                known.priceDecimals == first.priceDecimals && known.tickSize == first.tickSize && known.pointValue == first.pointValue &&
                known.currency == first.currency && contracts.values.none { it.broker.contractId == known.broker.contractId || it.broker.maturityId == known.broker.maturityId }) {
                contracts.putIfAbsent(known.quarterIndex, known.copy(tradable = false))
            }
        }
        val checked = stored?.sessions.orEmpty().filter { it.source == "Tradovate-tradingSession" || it.revision == HISTORICAL_GLOBEX_REVISION }
        val incoming = sessions.filter { it.closesAt <= now() }.map { HistoricalSessionEvidence(it, "Tradovate-tradingSession", "v1") }
        val merged = (checked + incoming).associateBy { it.session.tradingDate }.values.sortedBy { it.session.tradingDate }
        return HistoricalCalendarFile(market, merged, contracts.values.sortedBy(DatedFuturesContract::quarterIndex))
    }
}
