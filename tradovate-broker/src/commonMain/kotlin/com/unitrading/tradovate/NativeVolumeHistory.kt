package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class NativeVolumeCheck(val complete: Boolean, val checkedDay: LocalDate?,
    val daily: NativeDailyVolumeCheck? = null, val dailyEvaluated: Boolean = false)

@Serializable
internal data class NativeDailyMonthVolume(val delivery: String, val contractId: Long?, val volume: Long?)

@Serializable
internal data class NativeDailyVolumeCheck(val tradingDay: LocalDate, val months: List<NativeDailyMonthVolume>,
    val withinRollWindow: Boolean) {
    val adjacentComplete get() = months.size >= 2 && months.take(2).all { it.volume != null }
    val secondNextLeads get() = months.mapNotNull { it.volume }.let { values ->
        values.size == 3 && values[2] > maxOf(values[0], values[1])
    }
    val adjacentLeadsEarly get() = !withinRollWindow && adjacentComplete &&
        requireNotNull(months[1].volume) > requireNotNull(months[0].volume)
    val notice get() = buildList {
        if (secondNextLeads) add("后第二个交割月成交量最高，仍按相邻月份逐月核实")
        if (adjacentLeadsEarly) add("下一交割月在常规15日窗口外反超，待按既有换月规则复核")
        if (months.any { it.volume == null }) add("每日主力检查缺少部分成交量")
    }.joinToString("；").ifEmpty { null }
}

private const val ROLL_POLICY_VERSION = "daily-close-15/v1"
private val legacyJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class SavedNativeRoute(val source: String, val active: BrokerFuturesId, val months: List<DatedFuturesContract>,
    val first: BrokerFuturesId, val start: FuturesExchangeSession, val boundaries: List<FuturesRollBoundary>,
    val checkedDay: LocalDate? = null, val daily: NativeDailyVolumeCheck? = null)

@Serializable
private data class SavedHistoricalMonth(val source: String, val month: DatedFuturesContract,
    val firstLead: FuturesExchangeSession, val next: BrokerFuturesId)

@Serializable
private data class LegacyNativeRoute(val market: String, val contracts: List<DatedFuturesContract>,
    val first: BrokerFuturesId, val boundaries: List<FuturesRollBoundary>)

internal typealias NativeMonthLookup = suspend (NativeTradovateDirectory, NativeDelivery) -> NativeTradovateDirectory

/** Each pair owns its own short verification window. History can prepend pairs without updating the live route. */
internal class NativeVolumeHistory(private val store: CandleCacheStore, private val now: () -> Long,
    private val host: () -> String,
    private val daily: suspend (DatedFuturesContract, FuturesExchangeCalendar, CandleHistorySpan, Boolean) -> List<Candle>) {

    private data class Comparison(val session: FuturesExchangeSession, val old: Candle?, val next: Candle?) {
        val oldVolume get() = old?.volume
        val nextVolume get() = next?.volume
        val complete get() = oldVolume != null && nextVolume != null
        val crossed get() = complete && requireNotNull(nextVolume) > requireNotNull(oldVolume)
        val oldLeads get() = complete && requireNotNull(oldVolume) > 0 && !crossed
    }
    private data class Review(val firstLead: FuturesExchangeSession?, val evidence: FuturesRollEvidence?,
        val unresolvedCrossover: Boolean = false)

    private fun rollSessions(directory: NativeTradovateDirectory, old: DatedFuturesContract) =
        scopedNativeSessions(old.product, directory.calendar, old.expirationDate.minus(100, DateTimeUnit.DAY), old.expirationDate.plus(10, DateTimeUnit.DAY))

    private suspend fun dailyCheck(directory: NativeTradovateDirectory, day: FuturesExchangeSession, active: DatedFuturesContract,
        next: DatedFuturesContract?, following: DatedFuturesContract?, refresh: Boolean): NativeDailyVolumeCheck {
        val stamp = nativeDateStamp(day.tradingDate)
        val range = CandleHistorySpan(stamp, stamp + Timeframe.D1.millis)
        val rule = requireNotNull(nativeFuturesRule(active.product.root))
        val nextDelivery = active.delivery.step(rule, 1)
        val deliveries = listOf(active.delivery, nextDelivery, nextDelivery.step(rule, 1))
        val months = listOf(active, next, following).zip(deliveries).map { (contract, delivery) ->
            val volume = contract?.let { daily(it, directory.calendar, range, refresh).singleOrNull { bar -> bar.timeMs == stamp }?.volume }
            NativeDailyMonthVolume(contract?.broker?.symbol ?: delivery.names(active.product.root).first(),
                contract?.broker?.contractId, volume)
        }
        val window = rollSessions(directory, active).sessions.filter {
            it.tradingDate < active.expirationDate && it.closesAt < active.lastTradeAt
        }.takeLast(rule.rollLookbackTradingDays)
        return NativeDailyVolumeCheck(day.tradingDate, months, window.any { it.tradingDate == day.tradingDate })
    }

    private fun key(directory: NativeTradovateDirectory, market: String) =
        "${directory.registry.brokerId}-${market.hashCode().toUInt().toString(16)}-${directory.registry.product.root}"

    private suspend fun compare(old: DatedFuturesContract, next: DatedFuturesContract,
        sessions: FuturesExchangeCalendar, days: List<FuturesExchangeSession>,
        refresh: Boolean): List<Comparison> {
        if (days.isEmpty()) return emptyList()
        val span = CandleHistorySpan(nativeDateStamp(days.first().tradingDate), nativeDateStamp(days.last().tradingDate) + Timeframe.D1.millis)
        val observedHost = host()
        val left = daily(old, sessions, span, refresh).associateBy(Candle::timeMs)
        val right = daily(next, sessions, span, refresh).associateBy(Candle::timeMs)
        check(observedHost == host()) { "换月核实时行情服务器已变化" }
        currentCoroutineContext()[NativeHistoryTrace]?.volumeWindow(old, next, days.size, span)
        return days.map { day ->
            val stamp = nativeDateStamp(day.tradingDate)
            Comparison(day, left[stamp], right[stamp])
        }
    }

    private suspend fun review(directory: NativeTradovateDirectory, old: DatedFuturesContract, next: DatedFuturesContract,
        after: Long, refresh: Boolean, checkThrough: Long): Review {
        val at = now()
        val expiry = old.expirationDate
        val sessions = rollSessions(directory, old)
        val eligible = sessions.sessions.filter { it.tradingDate >= expiry.minus(100, DateTimeUnit.DAY) && it.tradingDate <= expiry && it.opensAt >= after &&
            it.opensAt < old.lastTradeAt && it.closesAt < next.lastTradeAt }
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val window = requireNotNull(nativeFuturesRule(old.product.root)).rollLookbackTradingDays
        var count = window
        var firstLead: FuturesExchangeSession? = null
        while (true) {
            val beforeExpiry = eligible.filter { it.tradingDate < expiry }.takeLast(count)
            val days = (beforeExpiry + eligible.filter { it.tradingDate == expiry }).filter { it.closesAt <= minOf(at, checkThrough) }
            val comparisons = compare(old, next, sessions, days, refresh)
            val first = comparisons.firstOrNull(Comparison::complete) ?: return Review(firstLead, null)
            val crossover = comparisons.firstOrNull(Comparison::crossed)
            firstLead = comparisons.firstOrNull(Comparison::oldLeads)?.session
            if (crossover == null) return Review(firstLead, null)
            if (first.crossed && count < 4 * window && eligible.size > count) {
                count += window
                continue
            }
            if (first.crossed || firstLead == null || comparisons.takeWhile { it != crossover }.any { !it.complete }) {
                trace?.timelineDecision = "ROLL_WINDOW_INCOMPLETE:${old.broker.symbol}/${next.broker.symbol}"
                return Review(firstLead?.takeIf { it.opensAt < crossover.session.opensAt }, null, unresolvedCrossover = true)
            }
            val day = crossover.session
            val cut = sessions.sessions.firstOrNull { it.tradingDate > day.tradingDate && it.opensAt >= day.closesAt }
                ?.takeIf { it.opensAt < next.lastTradeAt && (it.opensAt < old.lastTradeAt || day.tradingDate == expiry) &&
                    sessions.unknownTradingDates.none { unknown -> unknown > day.tradingDate && unknown <= it.tradingDate } }
                ?: return Review(firstLead, null, unresolvedCrossover = true)
            val found = now()
            val counts = ConfirmedFuturesVolume(day.tradingDate, requireNotNull(crossover.oldVolume),
                requireNotNull(crossover.nextVolume), day.closesAt, found)
            val boundary = FuturesRollBoundary(old, next, cut.opensAt, cut.tradingDate, day.tradingDate,
                DAILY_CLOSE_VOLUME_ROLL, ROLL_POLICY_VERSION, counts)
            fun quote(month: DatedFuturesContract, bar: Candle) = FuturesReferenceQuote(month.broker, day.tradingDate,
                FuturesReferencePriceType.DAILY_CLOSE, bar.close, "ETH", "tradovate-DailyBar:${bar.hashCode()}", found, host(), day.closesAt)
            return Review(firstLead, FuturesRollEvidence(boundary, quote(old, requireNotNull(crossover.old)),
                quote(next, requireNotNull(crossover.next))))
        }
    }

    suspend fun live(source: NativeTradovateDirectory, refresh: Boolean, lookup: NativeMonthLookup, resumeSaved: Boolean = true): NativeTradovateDirectory {
        val market = host()
        val key = key(source, market)
        val stored = if (!resumeSaved) null else store.read("native-daily-route-v1-$key")?.let { Json.decodeFromString<SavedNativeRoute>(it) }
            ?.takeIf { it.source == market }
        val legacy = if (resumeSaved && stored == null) store.read("native-volume-roll-v2-$key")?.let {
            runCatching { legacyJson.decodeFromString<LegacyNativeRoute>(it) }.getOrNull()
        }?.takeIf { it.market == market } else null
        var directory = source
        val liveId = stored?.active ?: legacy?.boundaries?.lastOrNull { it.effectiveAt <= now() }?.next?.broker ?: legacy?.first
        val savedMonths = stored?.months ?: legacy?.contracts.orEmpty()
        for (month in savedMonths) {
            if (directory.registry.contracts.none { it.delivery == month.delivery })
                directory = directory.withMonth(month.copy(tradable = false))
        }
        val at = now()
        val rule = requireNotNull(nativeFuturesRule(source.registry.product.root))
        val months = directory.registry.contracts.associateBy { it.broker }
        val anchor = liveId?.let { requireNotNull(months[it]) { "保存的主力身份与当前券商目录冲突" } }
            ?: months.values.firstOrNull { it.lastTradeAt > at } ?: error("没有已核实的未到期合约")
        val existing = stored?.boundaries.orEmpty().map { cut ->
            cut.copy(old = requireNotNull(months[cut.old.broker]), next = requireNotNull(months[cut.next.broker]))
        }
        val first = stored?.first?.let { requireNotNull(months[it]) } ?: anchor
        var firstSession = stored?.start ?: source.calendar.sessions.lastOrNull { it.closesAt <= at }
            ?: source.calendar.sessions.first()
        val cuts = existing.toMutableList()
        var active = cuts.lastOrNull()?.next ?: anchor
        var since = cuts.lastOrNull()?.effectiveAt ?: 0L
        val evidence = mutableListOf<FuturesRollEvidence>()
        val completed = source.calendar.sessions.lastOrNull { it.closesAt <= at }
        val crossedWhileAway = !refresh && stored != null &&
            stored.boundaries.any { it.old.broker == stored.active && it.effectiveAt <= at }
        var checked = stored?.checkedDay
        var daily = stored?.daily
        var dailyEvaluated = false
        if (since <= at && (refresh || completed?.tradingDate != checked || completed?.tradingDate != daily?.tradingDay || crossedWhileAway)) {
            while (true) {
                val wanted = active.delivery.step(rule, 1)
                directory = lookup(directory, wanted)
                val next = directory.registry.contracts.firstOrNull { it.delivery == wanted }
                val third = wanted.step(rule, 1)
                directory = lookup(directory, third)
                // Read a normal cold-start comparison window once. Its last completed day also
                // supplies two of the three daily-check volumes from the raw cache.
                val initialReview = if (!refresh && stored == null && next != null)
                    review(directory, active, next, since, refresh = false, checkThrough = at) else null
                val day = completed
                if (day != null && day.closesAt < active.lastTradeAt && (refresh || checked != day.tradingDate ||
                    daily?.months?.firstOrNull()?.contractId != active.broker.contractId)) {
                    val comparison = dailyCheck(directory, day, active, next, directory.registry.contracts.firstOrNull { it.delivery == third }, refresh)
                    daily = comparison
                    dailyEvaluated = true
                    // A scheduled cut can take effect before the new month has completed a trading day.
                    // Keep the completed check that authorized the cut until there is a later session.
                    if (checked != day.tradingDate || day.opensAt >= since)
                        checked = day.tradingDate.takeIf { comparison.adjacentComplete }
                }
                if (next == null) break
                val result = initialReview ?: review(directory, active, next, since, refresh = false, checkThrough = at)
                if (result.unresolvedCrossover) checked = null
                if (stored == null && cuts.isEmpty()) {
                    val lead = result.firstLead ?: run {
                        // Months far from expiry still need a verified recent starting point for the chart.
                        val today = historicalTradingDate(at)
                        val recent = scopedNativeSessions(active.product, source.calendar, today.minus(30, DateTimeUnit.DAY), today)
                        val days = recent.sessions.filter { it.closesAt <= at && it.closesAt < active.lastTradeAt }.takeLast(rule.rollLookbackTradingDays)
                        compare(active, next, recent, days, refresh = false).firstOrNull(Comparison::oldLeads)?.session
                    }
                    if (lead != null && lead.opensAt < firstSession.opensAt) firstSession = lead
                }
                val roll = result.evidence ?: break
                cuts += roll.boundary
                evidence += roll
                since = roll.boundary.effectiveAt
                active = next
                if (since > at) break
            }
        } else if (since > at) checked = existing.lastOrNull()?.referenceDate
        val timeline = FuturesTimeline(first, cuts, firstSession)
        val confirmed = timeline.at(at)
        check(host() == market) { "保存主力时行情服务器已变化" }
        val last = source.calendar.sessions.lastOrNull { it.closesAt <= at }?.tradingDate
        if (confirmed == null && liveId != null && active.lastTradeAt <= at &&
            source.registry.contracts.any { it.lastTradeAt > at }) {
            // A broker can archive the previous month. Recheck nearby real contracts independently.
            // Never create a synthetic roll, price difference or backtest owner across the unverified interval.
            return live(source, refresh = true, lookup = lookup, resumeSaved = false)
        }
        if (confirmed != null && (resumeSaved || checked != null && checked == last && daily?.adjacentComplete == true)) {
            val saved = SavedNativeRoute(market, confirmed.broker, directory.registry.contracts, first.broker, firstSession, cuts, checked, daily)
            if (saved != stored) store.write("native-daily-route-v1-$key", Json.encodeToString(saved))
        }
        return directory.copy(timeline = timeline, volumeCheck = NativeVolumeCheck(checked != null && checked == last, checked, daily, dailyEvaluated),
            closeEvidence = evidence)
    }

    suspend fun history(source: NativeTradovateDirectory, frame: Timeframe, from: Long, known: List<FuturesRollRecord>,
        lookup: NativeMonthLookup, cachedOnly: Boolean = false, maxPairs: Int = Int.MAX_VALUE): NativeTradovateDirectory {
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val rule = requireNotNull(nativeFuturesRule(source.registry.product.root))
        var directory = source
        var first = source.timeline.first
        var start = requireNotNull(source.timeline.firstSession)
        val boundaries = source.timeline.boundaries.toMutableList()
        val references = mutableListOf<FuturesRollEvidence>()
        val market = host()
        val key = key(source, market)
        while (references.size < maxPairs && from < (if (frame.isDaily) nativeDateStamp(start.tradingDate) else start.opensAt)) {
            val wanted = first.delivery.step(rule, -1)
            if (wanted.year < 1970) break
            val storage = "native-daily-month-v1-$key-${wanted.year}-${wanted.month}"
            val saved = store.read(storage)?.let { Json.decodeFromString<SavedHistoricalMonth>(it) }
                ?.takeIf { it.source == market && it.month.delivery == wanted && it.next == first.broker }
            if (cachedOnly && saved == null) break
            if (directory.registry.contracts.none { it.delivery == wanted }) {
                directory = if (saved != null) directory.withMonth(saved.month.copy(tradable = false)) else lookup(directory, wanted)
            }
            val old = directory.registry.contracts.firstOrNull { it.delivery == wanted } ?: break
            val recorded = known.lastOrNull { it.evidence.boundary.old.broker == old.broker && it.evidence.boundary.next.broker == first.broker }
            val reusable = recorded?.evidence?.takeIf { saved?.month?.broker == old.broker }
            if (cachedOnly && reusable == null) break
            val checked = if (reusable != null) Review(saved?.firstLead, reusable) else review(directory, old, first, 0L, false, now())
            val evidence = checked.evidence ?: break
            val boundary = evidence.boundary.copy(old = old, next = first)
            if (boundaries.firstOrNull()?.let { it.effectiveAt <= boundary.effectiveAt } == true) break
            val lead = checked.firstLead ?: break
            check(host() == market) { "保存历史月份时行情服务器已变化" }
            if (reusable == null) store.write(storage, Json.encodeToString(SavedHistoricalMonth(market, old, lead, first.broker)))
            first = old
            start = lead
            boundaries.add(0, boundary)
            references += evidence.copy(boundary = boundary)
        }
        if (first != source.timeline.first) trace?.timelineDecision = "EXTENDED_WITH_ADJACENT_DAILY_CLOSE"
        return directory.copy(timeline = FuturesTimeline(first, boundaries, start), closeEvidence = source.closeEvidence + references)
    }

    suspend fun revalidate(directory: NativeTradovateDirectory, effectiveAt: Long): NativeTradovateDirectory {
        val index = directory.timeline.boundaries.indexOfFirst { it.effectiveAt == effectiveAt }
        if (index < 0 || effectiveAt > now()) return directory
        val boundaries = directory.timeline.boundaries.toMutableList()
        val old = boundaries[index]
        val since = boundaries.getOrNull(index - 1)?.effectiveAt ?: 0L
        val result = review(directory, old.old, old.next, since, true, now()).evidence ?: error("日线证据不足，保留已核实换月")
        boundaries[index] = result.boundary
        val timeline = directory.timeline.copy(boundaries = boundaries)
        require(timeline.at(now())?.broker == directory.timeline.at(now())?.broker) { "复核不能改变当前订单月份" }
        return directory.copy(timeline = timeline, closeEvidence = directory.closeEvidence.filterNot {
            it.boundary.old.broker == old.old.broker && it.boundary.next.broker == old.next.broker
        } + result)
    }
}
