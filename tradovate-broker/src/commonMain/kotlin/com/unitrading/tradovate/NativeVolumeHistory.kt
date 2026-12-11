package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class NativeDailyVolume(val count: Long, val observedAt: Long) {
    init { require(count >= 0 && observedAt >= 0) }
}

internal data class NativeVolumeCheck(val complete: Boolean, val checkedDay: LocalDate?)

@Serializable
private data class ObservedVolumes(val provenance: String, val days: Map<Long, NativeDailyVolume> = emptyMap())

@Serializable
private data class StoredVolumeRolls(val market: String, val coverage: FuturesExchangeSession, val first: BrokerFuturesId,
    val boundaries: List<FuturesRollBoundary>, val contracts: List<DatedFuturesContract>, val sessions: List<FuturesExchangeSession>,
    val revisions: List<VolumeRollRevision> = emptyList())

@Serializable
private data class VolumeRollRevision(val previous: FuturesRollBoundary, val reviewed: FuturesRollBoundary, val observedAt: Long)

/** Choose the first evidenced leader and advance only through successive eligible delivery months. */
internal suspend fun buildVolumeTimeline(registry: FuturesContractRegistry, calendar: FuturesExchangeCalendar, from: Long, at: Long,
    previous: FuturesTimeline? = null, observedThrough: () -> Long = { at },
    volume: suspend (DatedFuturesContract) -> Map<Long, NativeDailyVolume>): Pair<FuturesTimeline, NativeVolumeCheck> {
    val rule = requireNotNull(nativeFuturesRule(registry.product.root))
    val months = registry.contracts.filter { it.month in rule.primaryMonths && it.lastTradeAt > from }
    val days = calendar.sessions
    val completed = days.filter { it.closesAt in (from + 1)..at }
    val volumes = mutableMapOf<BrokerFuturesId, Map<Long, NativeDailyVolume>>()
    suspend fun series(contract: DatedFuturesContract) = volumes.getOrPut(contract.broker) { volume(contract) }
    fun availability(day: FuturesExchangeSession, observed: Long): Long {
        val next = days.firstOrNull { it.tradingDate > day.tradingDate }
        // A completed historical day can reconstruct the series. Preserve the separate observation
        // cutoff so Replay cannot see an inferred roll before the evidence was actually acquired.
        return if (next != null && next.closesAt <= observed) day.closesAt else observed
    }

    var start = previous?.firstSession
    var first = previous?.first
    // An earlier request may establish an older seed. The known forward chain must still join it.
    if (start == null || from < start.opensAt) for ((old, next) in months.zipWithNext()) {
        if (!rule.isNextMonth(old, next)) continue
        val initial = first
        if (initial != null && old.quarterIndex >= initial.quarterIndex && old.broker != initial.broker) continue
        val a = series(old)
        val b = series(next)
        val seed = completed.firstNotNullOfOrNull { day ->
            if (day.closesAt >= minOf(old.lastTradeAt, next.lastTradeAt)) return@firstNotNullOfOrNull null
            val stamp = nativeDateStamp(day.tradingDate)
            val left = a[stamp] ?: return@firstNotNullOfOrNull null
            val right = b[stamp] ?: return@firstNotNullOfOrNull null
            val observed = maxOf(left.observedAt, right.observedAt)
            if (left.count <= right.count || observed !in day.closesAt..observedThrough()) return@firstNotNullOfOrNull null
            days.firstOrNull { it.tradingDate > day.tradingDate && it.opensAt in availability(day, observed) until old.lastTradeAt }
                ?.takeIf { following -> calendar.unknownTradingDates.none { it > day.tradingDate && it <= following.tradingDate } }
        } ?: continue
        if (seed.opensAt >= (start?.opensAt ?: Long.MAX_VALUE)) continue
        first = old
        start = seed
        break
    }
    val seed = requireNotNull(first) { "缺少同一完整交易日的有效主力成交量" }
    val coveredFrom = requireNotNull(start)
    val committed = previous?.boundaries.orEmpty().associateBy { it.old.broker }
    val rolls = mutableListOf<FuturesRollBoundary>()
    var active = seed
    var activeSince = coveredFrom.opensAt
    var checkedDay: LocalDate? = null
    for (next in months.filter { it.quarterIndex > seed.quarterIndex }) {
        if (!rule.isNextMonth(active, next)) break
        val preserved = committed[active.broker]
        if (preserved != null) {
            if (preserved.next.broker != next.broker || preserved.effectiveAt <= activeSince ||
                preserved.effectiveAt >= minOf(active.lastTradeAt, next.lastTradeAt)) break
            rolls += preserved.copy(old = active, next = next)
            checkedDay = preserved.volume?.tradingDate ?: checkedDay
            if (preserved.effectiveAt > at) {
                break
            }
            active = next
            activeSince = preserved.effectiveAt
            continue
        }
        val a = series(active)
        val b = series(next)
        val observed = completed.mapNotNull { session ->
            if (session.opensAt < activeSince || session.closesAt >= minOf(active.lastTradeAt, next.lastTradeAt)) return@mapNotNull null
            val stamp = nativeDateStamp(session.tradingDate)
            val left = a[stamp] ?: return@mapNotNull null
            val right = b[stamp] ?: return@mapNotNull null
            val seen = maxOf(left.observedAt, right.observedAt)
            if (seen !in session.closesAt..observedThrough()) return@mapNotNull null
            ConfirmedFuturesVolume(session.tradingDate, left.count, right.count, availability(session, seen), seen)
        }
        checkedDay = observed.lastOrNull()?.tradingDate ?: checkedDay
        val roll = volumeRoll(active, next, calendar, observed, 1, after = activeSince) ?: break
        rolls += roll
        if (roll.effectiveAt > at) break
        active = next
        activeSince = roll.effectiveAt
    }
    val timeline = FuturesTimeline(seed, rolls, coveredFrom)
    val previousActive = previous?.at(at)
    val currentActive = timeline.at(at)
    if (previous != null && previousActive != null && (currentActive == null || currentActive.quarterIndex < previousActive.quarterIndex))
        return previous to NativeVolumeCheck(false, null)
    if (previous != null && previous.boundaries.any { saved -> timeline.boundaries.none(saved::matches) })
        return previous to NativeVolumeCheck(false, null)
    return timeline to NativeVolumeCheck(checkedDay != null && checkedDay == completed.lastOrNull()?.tradingDate, checkedDay)
}

/** Volume evidence and mapping decisions survive restarts independently of the price reference journal. */
internal class NativeVolumeHistory(private val store: CandleCacheStore, private val now: () -> Long,
    private val host: () -> String,
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    private val guard = Array(8) { Mutex() }

    private fun mutex(root: String) = guard[(root.hashCode() and Int.MAX_VALUE) % guard.size]
    private fun key(registry: FuturesContractRegistry, market: String) =
        "native-volume-roll-v2-${registry.brokerId}-${market.hashCode().toUInt().toString(16)}-${registry.product.root}"

    suspend fun review(source: NativeTradovateDirectory, from: Long, refresh: Boolean,
        preserve: FuturesTimeline? = null): NativeTradovateDirectory {
        val registry = source.registry
        val checked = now()
        val market = host()
        val root = registry.product.root
        val key = key(registry, market)
        return mutex(root).withLock {
            val saved = store.read(key)?.let { Json.decodeFromString<StoredVolumeRolls>(it) }?.takeIf { it.market == market }
            val contracts = registry.contracts.associateBy { it.broker }.toMutableMap()
            saved?.contracts?.forEach { old ->
                if (old.product == registry.product && old.broker.productId == registry.contracts.first().broker.productId &&
                    contracts.values.none { it.quarterIndex == old.quarterIndex || it.broker.contractId == old.broker.contractId })
                    contracts[old.broker] = old.copy(tradable = false)
            }
            val full = FuturesContractRegistry(registry.product, registry.brokerId, registry.revision, registry.checkedAt, registry.validUntil,
                contracts.values.toList())
            val calendar = if (preserve != null) source.calendar else {
                val sessions = (saved?.sessions.orEmpty() + source.calendar.sessions).associateBy { it.tradingDate }.values.sortedBy { it.tradingDate }
                FuturesExchangeCalendar(source.calendar.revision, sessions)
            }
            val previous = preserve ?: saved?.let { book ->
                val first = contracts[book.first] ?: error("已保存的成交量主力身份与券商目录不一致")
                val boundaries = book.boundaries.map { boundary ->
                    boundary.copy(old = contracts[boundary.old.broker] ?: error("已保存的换月旧合约身份已变化"),
                        next = contracts[boundary.next.broker] ?: error("已保存的换月新合约身份已变化"))
                }
                FuturesTimeline(first, boundaries, book.coverage)
            }
            val availabilityFrom = minOf(from, previous?.firstSession?.opensAt ?: from)
            val observed = mutableMapOf<BrokerFuturesId, Map<Long, NativeDailyVolume>>()
            suspend fun load(contract: DatedFuturesContract) = observed.getOrPut(contract.broker) {
                val candidates = calendar.sessions.filter { it.closesAt in (availabilityFrom + 1)..checked && it.closesAt < contract.lastTradeAt }
                dailyVolumes(contract, market, candidates, refresh)
            }
            var result = buildVolumeTimeline(full, calendar, availabilityFrom, checked, previous, now, ::load)
            if (preserve != null) {
                val trace = currentCoroutineContext()[NativeHistoryTrace]
                val anchor = requireNotNull(preserve.firstSession)
                var cursor = availabilityFrom
                while (requireNotNull(result.first.firstSession).opensAt < anchor.opensAt) {
                    val gap = missingPrefixEvidence(full, calendar, result.first, anchor, preserve.first, ::load)
                        ?: break
                    trace?.timelineDecision = gap.second
                    cursor = maxOf(cursor + 1, gap.first)
                    result = if (cursor >= anchor.opensAt) preserve to NativeVolumeCheck(false, null)
                    else buildVolumeTimeline(full, calendar, cursor, checked, preserve, now, ::load)
                }
                if (trace?.timelineDecision == null) trace?.timelineDecision =
                    if (result.first.firstSession == anchor) "RETAINED_VERIFIED_ANCHOR" else "EXTENDED_WITH_DAILY_VOLUME"
            }
            val (timeline, proof) = result
            check(host() == market) { "行情来源已改变，无法保存成交量换月结果" }
            if (preserve != null) {
                val time = now()
                check(timeline.at(time)?.broker == preserve.at(time)?.broker &&
                    preserve.boundaries.all { old -> timeline.boundaries.any(old::matches) } &&
                    timeline.upcoming(time)?.let { preserve.upcoming(time)?.matches(it) == true } != false) {
                    "更早时间线暂时无法连接到当前已确认的主力月份"
                }
            }
            if (preserve == null) {
                val accepted = StoredVolumeRolls(market, checkNotNull(timeline.firstSession), timeline.first.broker,
                    timeline.boundaries, full.contracts, calendar.sessions, saved?.revisions.orEmpty())
                if (saved != accepted) store.write(key, Json.encodeToString(accepted))
            }
            source.copy(registry = full, calendar = calendar, timeline = timeline, volumeCheck = proof)
        }
    }

    /** Every newly attributed day before a crossover needs a real comparison. A missing row never counts as zero. */
    private suspend fun missingPrefixEvidence(registry: FuturesContractRegistry, calendar: FuturesExchangeCalendar,
        timeline: FuturesTimeline, anchor: FuturesExchangeSession, anchorContract: DatedFuturesContract,
        load: suspend (DatedFuturesContract) -> Map<Long, NativeDailyVolume>): Pair<Long, String>? {
        val first = requireNotNull(timeline.firstSession)
        if (timeline.at(anchor.opensAt)?.broker != anchorContract.broker) return anchor.opensAt to "ANCHOR_MISMATCH"
        val unknown = calendar.unknownTradingDates.filter { it >= first.tradingDate && it < anchor.tradingDate }.maxOrNull()
        var gap = unknown?.let { historicalDayStart(it, false) to "UNKNOWN_SESSION:$it" }
        val rule = requireNotNull(nativeFuturesRule(registry.product.root))
        val days = calendar.sessions.filter { it.opensAt in first.opensAt until anchor.opensAt }
        for (day in days) {
            val active = timeline.forDate(day.tradingDate) ?: return anchor.opensAt to "UNATTRIBUTED_SESSION:${day.tradingDate}"
            val next = registry.contracts.firstOrNull { rule.isNextMonth(active, it) }
            val stamp = nativeDateStamp(day.tradingDate)
            val left = load(active)[stamp]?.takeIf { it.observedAt >= day.closesAt }
            val right = next?.let { load(it)[stamp]?.takeIf { row -> row.observedAt >= day.closesAt } }
            if ((left == null || right == null) && day.opensAt >= (gap?.first ?: 0L))
                gap = day.opensAt to "MISSING_VOLUME:${active.broker.symbol}/${next?.broker?.symbol}:${day.tradingDate}"
        }
        return gap?.let { (at, reason) -> at + 1 to reason }
    }

    /** A targeted reread can revise only a historical boundary within its already confirmed chain. */
    suspend fun revalidate(directory: NativeTradovateDirectory, effectiveAt: Long): NativeTradovateDirectory {
        val market = host()
        val key = key(directory.registry, market)
        return mutex(directory.registry.product.root).withLock {
            val time = now()
            val timeline = directory.timeline
            val index = timeline.boundaries.indexOfFirst { it.effectiveAt == effectiveAt }
            val old = timeline.boundaries.getOrNull(index) ?: return@withLock directory
            val savedCounts = old.volume ?: return@withLock directory
            if (effectiveAt > time) return@withLock directory
            val start = timeline.boundaries.getOrNull(index - 1)?.effectiveAt ?: checkNotNull(timeline.firstSession).opensAt
            val days = directory.calendar.sessions.filter { it.opensAt >= start && it.closesAt <= time &&
                it.closesAt < minOf(old.old.lastTradeAt, old.next.lastTradeAt) }
            if (days.isEmpty()) return@withLock directory
            val from = nativeDateStamp(days.first().tradingDate)
            val until = nativeDateStamp(days.last().tradingDate) + Timeframe.D1.millis
            suspend fun volumes(month: DatedFuturesContract): Map<Long, Long> {
                val result = download(month, Timeframe.D1, from, until)
                require(result.cacheable) { "券商未确认被复核月份的完整日线响应" }
                return result.candles.mapNotNull { bar -> bar.volume?.takeIf { it >= 0 }?.let { bar.timeMs to it } }.toMap()
            }
            val before = volumes(old.old)
            val after = volumes(old.next)
            val reviewedAt = now()
            val originalStamp = nativeDateStamp(old.referenceDate)
            require(originalStamp in before && originalStamp in after) { "原成交量交叉日缺少有效复核数据" }
            val values = days.mapNotNull { day ->
                val stamp = nativeDateStamp(day.tradingDate)
                val a = before[stamp] ?: return@mapNotNull null
                val b = after[stamp] ?: return@mapNotNull null
                ConfirmedFuturesVolume(day.tradingDate, a, b, day.closesAt, reviewedAt)
            }
            val replacement = volumeRoll(old.old, old.next, directory.calendar, values, 1, start)
                ?: error("未发现可复核的成交量交叉，保留原换月证据")
            val counts = checkNotNull(replacement.volume)
            if (old.effectiveAt == replacement.effectiveAt && old.referenceDate == replacement.referenceDate &&
                savedCounts.oldVolume == counts.oldVolume && savedCounts.newVolume == counts.newVolume) return@withLock directory
            val following = timeline.boundaries.getOrNull(index + 1)
            require(replacement.effectiveAt in (start + 1)..time &&
                (following == null || replacement.effectiveAt < following.effectiveAt)) { "历史修订超出已确认的主力区段" }
            val revised = timeline.copy(boundaries = timeline.boundaries.toMutableList().also { it[index] = replacement })
            require(revised.at(time)?.broker == timeline.at(time)?.broker) { "历史修订会改变当前实际月份" }
            store.update(key) { prior ->
                val saved = checkNotNull(prior?.let { Json.decodeFromString<StoredVolumeRolls>(it) })
                require(saved.market == market && host() == market &&
                    saved.boundaries.getOrNull(index)?.matches(old) == true) { "券商来源或已保存的换月证据已变化" }
                Json.encodeToString(saved.copy(boundaries = revised.boundaries,
                    revisions = saved.revisions + VolumeRollRevision(old, replacement, reviewedAt)))
            }
            directory.copy(timeline = revised)
        }
    }

    private suspend fun dailyVolumes(contract: DatedFuturesContract, market: String, sessions: List<FuturesExchangeSession>,
        refresh: Boolean): Map<Long, NativeDailyVolume> {
        if (sessions.isEmpty()) return emptyMap()
        val series = NativeRawSeries(contract, market, Timeframe.D1)
        val key = "volume-${series.namespace}"
        val saved = store.read(key)?.let { Json.decodeFromString<ObservedVolumes>(it) }
            ?.takeIf { it.provenance == series.provenance }
        val rows = saved?.days.orEmpty()
        val dates = sessions.associateBy { nativeDateStamp(it.tradingDate) }
        val needed = dates.keys.filter { it !in rows || refresh && it == dates.keys.last() }
        if (needed.isEmpty()) return rows
        val reply = try { download(contract, Timeframe.D1, needed.first(), needed.last() + Timeframe.D1.millis) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return rows }
        if (!reply.cacheable || market != host()) return rows
        val seen = now()
        val updated = reply.candles.mapNotNull { bar ->
            val session = dates[bar.timeMs] ?: return@mapNotNull null
            val count = bar.volume?.takeIf { it >= 0 && session.closesAt <= seen } ?: return@mapNotNull null
            bar.timeMs to (rows[bar.timeMs]?.takeIf { it.count == count } ?: NativeDailyVolume(count, seen))
        }.toMap()
        val next = rows + updated
        if (rows != next) store.write(key, Json.encodeToString(ObservedVolumes(series.provenance, next)))
        return next
    }
}
