package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.minus
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonObject

internal data class NativeTradovateDirectory(
    val registry: FuturesContractRegistry,
    val calendar: FuturesExchangeCalendar,
    val specifications: Map<Long, Instrument>,
    val timeline: FuturesTimeline = cmeCalendarTimeline(registry, calendar),
    val volumeCheck: NativeVolumeCheck? = null,
    val calendarSources: List<String> = listOf("Tradovate-tradingSession/v1"),
    val reference: NativeTradovateReference? = null,
    val closeEvidence: List<FuturesRollEvidence> = emptyList(),
)

internal data class NativeTradovateReference(val product: JsonObject, val currency: String)

private const val deliveryCodes = "FGHJKMNQUVXZ"

internal data class NativeDelivery(val year: Int, val month: Int) {
    fun names(root: String): List<String> {
        val prefix = "$root${deliveryCodes[month - 1]}"
        val digits = year.toString()
        return listOf(prefix + digits.takeLast(2), prefix + digits.takeLast(1))
    }

    fun lookupNames(root: String) = names(root) + "$root${deliveryCodes[month - 1]}$year"

    fun step(rule: NativeFuturesProductRule, direction: Int): NativeDelivery {
        require(direction == -1 || direction == 1)
        val months = rule.primaryMonths
        val index = months.indexOf(month)
        require(index >= 0)
        val next = months[(index + direction + months.size) % months.size]
        val yearOffset = if (direction > 0 && next <= month) 1 else if (direction < 0 && next >= month) -1 else 0
        return NativeDelivery(year + yearOffset, next)
    }
}

internal val DatedFuturesContract.delivery get() = NativeDelivery(year, month)

internal fun deliveryMonth(root: String, symbol: String, expiry: LocalDate): NativeDelivery? {
    return listedDelivery(root, symbol, expiry)?.takeIf { it.month in nativeFuturesRule(root)?.primaryMonths.orEmpty() }
}

internal fun listedDelivery(root: String, symbol: String, expiry: LocalDate, brokerDelivery: Long? = null): NativeDelivery? {
    val spec = FuturesProductRegistry[root] ?: return null
    if (!symbol.startsWith(root)) return null
    val suffix = symbol.removePrefix(root)
    val month = deliveryCodes.indexOf(suffix.firstOrNull() ?: return null) + 1
    val digits = suffix.drop(1)
    if (month == 0 || digits.length !in setOf(1, 2, 4) || digits.any { !it.isDigit() }) return null
    val expected = expiry.plus(spec.template.deliveryMonthOffset, DateTimeUnit.MONTH)
    val date = NativeDelivery(expected.year, expected.month.ordinal + 1)
    if (brokerDelivery != null && brokerDelivery != date.year * 100L + date.month) return null
    return date.takeIf { month == it.month && it.year.toString().endsWith(digits) }
}

internal fun candidateDeliveries(root: String, today: LocalDate): List<NativeDelivery> {
    val spec = requireNotNull(FuturesProductRegistry[root])
    val nominal = today.plus(spec.template.deliveryMonthOffset, DateTimeUnit.MONTH)
    var delivery = NativeDelivery(nominal.year, nominal.month.ordinal + 1)
    if (delivery.month !in spec.rule.primaryMonths) {
        val next = spec.rule.primaryMonths.firstOrNull { it > delivery.month }
        delivery = NativeDelivery(delivery.year + if (next == null) 1 else 0, next ?: spec.rule.primaryMonths.first())
    }
    return generateSequence(delivery.step(spec.rule, -1)) { it.step(spec.rule, 1) }.take(5).toList()
}

internal fun nativeTradovateMonth(registryProduct: FuturesProductId, brokerId: String, productId: Long, checkedAt: Long,
    reference: NativeTradovateReference, maturity: JsonObject, contract: JsonObject): Pair<DatedFuturesContract, Instrument>? {
    val root = registryProduct.root
    val maturityId = maturity.long("id")?.takeIf { it > 0 } ?: return null
    val contractId = contract.long("id")?.takeIf { it > 0 } ?: return null
    if (maturity.long("productId") != productId || contract.long("contractMaturityId") != maturityId) return null
    val expiry = maturity.str("expirationDate")?.substringBefore('T')?.let(LocalDate::parse) ?: return null
    val delivery = listedDelivery(root, contract.str("name").orEmpty(), expiry, maturity.long("expirationMonth")) ?: return null
    val spec = mapInstrument(contract, maturity, reference.product, reference.currency) ?: return null
    val futures = spec.futures ?: return null
    val rule = requireNotNull(nativeFuturesRule(root))
    val zone = TimeZone.of(registryProduct.timeZone)
    val id = BrokerFuturesId(brokerId, productId, maturityId, contractId, spec.symbol)
    val end = LocalDateTime(expiry, rule.lastTradeTime).toInstant(zone).toEpochMilliseconds()
    val notice = maturity.str("firstNoticeDate")?.substringBefore('T')?.let(LocalDate::parse)
    val orderEnd = when {
        rule.requiresFirstNotice && (notice == null || notice > expiry) -> 0
        notice != null && notice <= expiry -> LocalDateTime(notice, kotlinx.datetime.LocalTime(0, 0)).toInstant(zone).toEpochMilliseconds()
        rule.exchange == "NYMEX" -> LocalDateTime(expiry, kotlinx.datetime.LocalTime(0, 0)).toInstant(zone).toEpochMilliseconds()
        else -> end
    }
    return DatedFuturesContract(registryProduct, id, delivery.year, delivery.month, expiry, end, spec.priceDecimals, spec.tickSize,
        futures.pointValue, spec.currency, checkedAt < orderEnd && contract.bool("isTradable") != false &&
            reference.product.bool("isArchived") != true, orderEnd) to spec.copy(futures = futures.copy(exchange = rule.exchange))
}

internal fun NativeTradovateDirectory.withMonth(month: DatedFuturesContract, spec: Instrument? = null): NativeTradovateDirectory {
    val older = registry.contracts.firstOrNull { it.delivery == month.delivery }
    require(older == null || older.broker == month.broker) { "实际月份身份与已核实目录冲突" }
    val months = registry.contracts.filter { it.delivery != month.delivery } + month
    return copy(registry = FuturesContractRegistry(registry.product, registry.brokerId, registry.revision,
        registry.checkedAt, registry.validUntil, months), specifications = if (spec == null) specifications else specifications + (month.broker.contractId to spec))
}

/** Verify the product → maturity → contract join before using any price or contract name. */
internal fun nativeTradovateDirectory(brokerId: String, root: String, productId: Long, exchange: String, checkedAt: Long,
    product: JsonObject, maturities: List<JsonObject>, contracts: List<JsonObject>, sessions: List<JsonObject>, currency: String,
): NativeTradovateDirectory {
    val rule = requireNotNull(nativeFuturesRule(root))
    require(exchange == rule.exchange && product.long("id") == productId && product.str("name") == root &&
        product.str("productType") in setOf(null, "Futures"))
    val identity = FuturesProductId(exchange, root, requireNotNull(FuturesProductRegistry[root]).template.exchangeTimeZone)
    val reference = NativeTradovateReference(product, currency)
    val months = maturities.associateBy { it.long("id") }
    require(months.size == maturities.size && maturities.all { (it.long("id") ?: 0L) > 0 && it.long("productId") == productId })
    val mapped = contracts.mapNotNull { contract ->
        val maturity = requireNotNull(months[contract.long("contractMaturityId")]) { "合约月份不属于当前产品" }
        nativeTradovateMonth(identity, brokerId, productId, checkedAt, reference, maturity, contract)
    }.distinctBy { it.first.broker.contractId }
    val calendar = sessions.mapNotNull { row ->
        val maturity = requireNotNull(months[row.long("contractMaturityId")]) { "交易时段不属于已核实的月份" }
        val day = row["tradeDate"] as? JsonObject ?: return@mapNotNull null
        val date = LocalDate(requireNotNull(day.long("year")).toInt(), requireNotNull(day.long("month")).toInt(),
            requireNotNull(day.long("day")).toInt())
        // The expiring month has shortened hours. Require another listed month to confirm the regular day's bounds.
        if (maturity.str("expirationDate")?.substringBefore('T') == date.toString()) return@mapNotNull null
        FuturesExchangeSession(date, requireNotNull(row.str("startTime")?.let(::timestamp)), requireNotNull(row.str("endTime")?.let(::timestamp)))
    }.distinct().sortedBy { it.tradingDate }
    require(calendar.isNotEmpty()) { "券商未返回可核实的交易时段" }
    val candidates = mapped.map { it.first }.filter { it.month in rule.primaryMonths }
    require(candidates.isNotEmpty()) { "近期主力候选月份身份待核实" }
    val registry = FuturesContractRegistry(identity, brokerId, "tradovate-reference-v2", checkedAt, checkedAt + 300_000L, candidates)
    return NativeTradovateDirectory(
        registry, FuturesExchangeCalendar("tradovate-trading-session-v1", calendar),
        mapped.associate { it.first.broker.contractId to it.second },
        timeline = FuturesTimeline(registry.contracts.first(), emptyList()), reference = reference,
    )
}

internal class TradovateNativeHistory(private val store: CandleCacheStore, private val namespace: String, private val now: () -> Long,
    private val marketHost: () -> String, private val legacyHost: String?,
    private val publishedThrough: (NativeRawSeries) -> Long = { -1L },
    private val publishedFrom: (NativeRawSeries) -> Long = { 0L },
    private val onHistoryChanged: (NativeRawRevision) -> Unit = {},
    private val continuousCapacity: Int = NATIVE_RAW_BAR_LIMIT,
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    private val revisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val raw: MutableStateFlow<NativeRawCandleCache> = MutableStateFlow(makeRawCache(store))
    private val continuous = MutableStateFlow(NativeContinuousCache(store, continuousCapacity))
    private val volumes = NativeVolumeHistory(store, now, marketHost) { contract, calendar, span, refresh ->
        currentCoroutineContext()[NativeHistoryTrace].timed("dailyVolumeRead") {
            raw.value.read(contract, Timeframe.D1, calendar, span, refresh).result.candles
        }
    }
    private val mutex = Mutex()
    private val ledgers = mutableMapOf<String, FuturesRollLedger>()

    private fun makeRawCache(writer: CandleCacheStore): NativeRawCandleCache {
        lateinit var cache: NativeRawCandleCache
        cache = NativeRawCandleCache(writer, namespace, now, marketHost, legacyHost, historyChanged = { change ->
            if (raw.value === cache) {
                revise(change.series.contract.product.root)
                onHistoryChanged(change)
            }
        }, publishedThrough = publishedThrough, publishedFrom = publishedFrom, download = download)
        return cache
    }

    fun revision(root: String) = revisions.value[root] ?: 0L
    fun revise(root: String) { revisions.update { it + (root to ((it[root] ?: 0L) + 1L)) } }
    suspend fun liveVolumes(directory: NativeTradovateDirectory, refresh: Boolean, lookup: NativeMonthLookup) =
        volumes.live(directory, refresh, lookup)
    suspend fun historicalVolumes(directory: NativeTradovateDirectory, frame: Timeframe, from: Long, lookup: NativeMonthLookup,
        cachedOnly: Boolean = false, maxPairs: Int = Int.MAX_VALUE) =
        volumes.history(directory, frame, from, records(directory.registry.product.root), lookup, cachedOnly, maxPairs)
    suspend fun bridgeDaily(owner: DatedFuturesContract, span: CandleHistorySpan, calendar: FuturesExchangeCalendar) =
        raw.value.read(owner, Timeframe.D1, calendar, span).result.candles
    suspend fun revalidateVolume(directory: NativeTradovateDirectory, at: Long) = volumes.revalidate(directory, at)

    fun resetRaw(writer: CandleCacheStore) { raw.value = makeRawCache(writer); resetContinuous(writer) }
    fun resetContinuous(writer: CandleCacheStore) { continuous.value = NativeContinuousCache(writer, continuousCapacity) }

    suspend fun cacheCycle(series: NativeCacheSeries): NativeCacheCycle {
        val cache = continuous.value
        return NativeCacheCycle(cache, series, cache.index(series))
    }

    suspend fun commitContinuous(cycle: NativeCacheCycle, history: NativeFuturesHistory, mode: NativeFuturesMode, at: Long,
        preview: List<Candle>? = null, alternate: List<Candle>? = null, reference: NativeCachedReference? = null,
        current: () -> Boolean) {
        try {
            val root = nativeFuturesProduct(cycle.series.symbol) ?: return
            cycle.cache.commit(cycle, history, mode, at, preview, records(root), alternate, reference) { continuous.value === cycle.cache && current() }
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            currentCoroutineContext()[NativeHistoryTrace]?.outcome = "CONTINUOUS_SAVE_FAILED"
        }
    }

    fun isCurrent(cycle: NativeCacheCycle) = continuous.value === cycle.cache
    suspend fun archive(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bars: List<Candle>, repairs: Map<Long, Candle?>) {
        raw.value.archive(key, calendar, bars, repairs)
    }

    private suspend fun ledger(root: String, host: String) = mutex.withLock {
        ledgers.getOrPut("$root/$host") {
            FuturesRollLedger(store, "native-roll-daily-close-v1-$namespace-$root-${host.hashCode().toUInt().toString(16)}")
        }
    }

    suspend fun records(root: String): List<FuturesRollRecord> {
        val host = marketHost()
        return ledger(root, host).snapshot().filter {
            it.evidence.old.type == FuturesReferencePriceType.DAILY_CLOSE && it.evidence.old.dataSource == host
        }
    }

    suspend fun refreshLedger(directory: NativeTradovateDirectory, through: Long, refreshLatest: Boolean,
        revalidateAt: Long? = null): List<FuturesRollRecord> {
        val root = directory.registry.product.root
        val host = marketHost()
        val prior = records(root)
        val cache = raw.value
        val evidence = directory.closeEvidence.associateBy { it.boundary.effectiveAt }
        val pending = mutableListOf<FuturesRollEvidence>()
        val targets = directory.timeline.boundaries.filter { revalidateAt == null || it.effectiveAt == revalidateAt }
        for (roll in targets) {
            val repair = revalidateAt != null || refreshLatest && roll == targets.lastOrNull()
            val recorded = prior.any { it.evidence.boundary.matches(roll) }
            if (recorded && !repair) continue
            val compared = evidence[roll.effectiveAt]
            if (compared != null) {
                pending += compared
                continue
            }
            if (!repair && recorded || roll.effectiveAt > through) continue
            val date = roll.referenceDate
            val calendar = scopedNativeSessions(directory.registry.product, directory.calendar, date, date)
            val completed = calendar.session(date)?.closesAt?.takeIf { it <= now() } ?: continue
            val stamp = nativeDateStamp(date)
            suspend fun close(month: DatedFuturesContract): FuturesReferenceQuote? {
                val slice = cache.read(month, Timeframe.D1, calendar, CandleHistorySpan(stamp, stamp + Timeframe.D1.millis), repair)
                val bar = slice.result.candles.singleOrNull { it.timeMs == stamp } ?: return null
                return FuturesReferenceQuote(month.broker, date, FuturesReferencePriceType.DAILY_CLOSE,
                    bar.close, "ETH", "tradovate-DailyBar:${bar.hashCode()}", now(), host, completed)
            }
            val old = close(roll.old) ?: continue
            val new = close(roll.next) ?: continue
            pending += FuturesRollEvidence(roll, old, new)
        }
        require(revalidateAt == null || pending.size == 1) { "未能核实指定换月的同日收盘价" }
        check(cache === raw.value && marketHost() == host) { "换月账本写入时原始行情来源已变化" }
        ledger(root, host).commit(pending, now())
        return records(root).filter { row -> directory.timeline.boundaries.any(row.evidence.boundary::matches) }
    }

    suspend fun history(directory: NativeTradovateDirectory, requested: Timeframe, from: Long, end: Long,
        includeRetired: Boolean, committed: List<FuturesRollRecord>? = null, cycle: NativeCacheCycle? = null,
        cachedPredecessors: Boolean = false): NativeFuturesHistory {
        require(from in 0 until end)
        val frame = nativeSourceFrame(requested)
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val firstDate = historicalTradingDate(from, frame.isDaily)
        val lastDate = historicalTradingDate(minOf(end - 1, now()), frame.isDaily)
        val calendar = scopedNativeSessions(directory.registry.product, directory.calendar, firstDate.minus(1, DateTimeUnit.DAY), lastDate)
        val cache = raw.value
        val host = marketHost()
        val timeline = directory.timeline
        val first = calendar.sessions.first()
        val last = calendar.sessions.last()
        val coveredFirst = timeline.firstSession ?: first
        val rangeStart = if (frame.isDaily) nativeDateStamp(coveredFirst.tradingDate) else coveredFirst.opensAt
        val calendarThrough = if (frame.isDaily) nativeDateStamp(last.tradingDate) + frame.millis else last.closesAt
        val time = now()
        val confirmedEnd = if (frame.isDaily) {
            calendar.sessions.firstOrNull { it.closesAt > time }?.let { nativeDateStamp(it.tradingDate) }
                ?: nativeDateStamp(nativeUtcDate(time)) + frame.millis
        } else calendar.at(time)?.let { session ->
            session.opensAt + (time - session.opensAt) / frame.millis * frame.millis
        } ?: time
        val terminal = timeline.boundaries.lastOrNull()?.next ?: timeline.first
        val verifiedUntil = if (directory.volumeCheck == null) {
            if (frame.isDaily) nativeDateStamp(cmeIndexRollDate(terminal.year, terminal.month)) else cmeExpectedRollOpen(terminal)
        } else if (frame.isDaily) nativeDateStamp(terminal.expirationDate) + frame.millis else terminal.lastTradeAt
        val start = maxOf(from, rangeStart)
        val stop = minOf(end, verifiedUntil, confirmedEnd)
        val records = committed ?: records(directory.registry.product.root)
        trace?.let {
            it.directory(directory.copy(calendar = calendar,
                calendarSources = directory.calendarSources + "Globex-scoped-hours"), records, time)
        }
        trace?.bounds(rangeStart, calendarThrough, verifiedUntil, confirmedEnd, start, stop)
        if (start >= stop) {
            return NativeFuturesHistory(timeline, emptyList(), frame, listOf(CandleHistorySpan(from, end)), records,
                "所选区间缺少已核实的主力月份或对应交易时段", marketSource = "$namespace/$host")
        }
        val missing = mutableListOf<CandleHistorySpan>()
        if (start > from) missing += CandleHistorySpan(from, start)
        if (stop < end && stop == verifiedUntil) missing += CandleHistorySpan(stop, end)
        for (date in calendar.unknownTradingDates) {
            val gapStart = maxOf(start, historicalDayStart(date, frame.isDaily))
            val gapEnd = minOf(stop, historicalDayStart(date.plus(1, DateTimeUnit.DAY), frame.isDaily))
            if (gapStart < gapEnd) missing += CandleHistorySpan(gapStart, gapEnd)
        }
        val edges = listOf(start) + timeline.boundaries.map {
            if (frame.isDaily) nativeDateStamp(it.tradingDate) else it.effectiveAt
        }.filter { it > start && it < stop } + stop
        val days = calendar.sessions.associateBy { nativeDateStamp(it.tradingDate) }
        var requests = 0
        var largest = 0
        var cachedBars = 0
        var downloadedBars = 0
        val diagnostics = linkedSetOf<String>()
        fun includesTrade(span: CandleHistorySpan) = if (frame.isDaily)
            calendar.sessions.any { nativeDateStamp(it.tradingDate) in span.start until span.end }
        else calendar.sessions.any { it.opensAt < span.end && it.closesAt > span.start }

        suspend fun get(contract: DatedFuturesContract, a: Long, b: Long, useContinuous: Boolean = true): NativeRawSlice {
            val series = cycle?.takeIf { useContinuous }
            val range = CandleHistorySpan(a, b)
            val hasBlocks = series?.index?.blocks?.any {
                it.source.broker == contract.broker && it.span.start < b && a < it.span.end
            } == true
            val stamp = if (hasBlocks) cache.stamp(contract, frame) else null
            val reused = series?.cache?.read(series, contract, range, stamp, directory.calendar)
            val retiredOwner = cachedPredecessors && contract.broker != timeline.observedContract(time)?.broker
            val reusedRows = reused?.rows.orEmpty()
            val localProof = coverageWithout(reused?.coverage.orEmpty(), unobservedSessions(calendar, frame, range, reusedRows, time))
            val gaps = rawMissingSpans(range, localProof).filter(::includesTrade)
            val rawRevision = revision(contract.product.root)
            // Overlapping requests for the same dated series are already serialized by the L1 cache.
            val slices = gaps.map { gap -> cache.read(contract, frame, calendar, gap, trackDiskIdentity = series != null, cachedOnly = retiredOwner) }
            val lastStamp = slices.lastOrNull()?.diskStamp
            if (series != null && lastStamp != null && slices.all { it.diskStamp != null } &&
                rawRevision == revision(contract.product.root)) {
                if (stamp != null && stamp != lastStamp)
                    series.changedStamps[contract.broker to stamp] = lastStamp
                for (slice in slices) for (coverage in slice.diskCoverage) {
                    val candles = slice.result.candles
                    val verified = candles.subList(lowerBound(candles, coverage.start), lowerBound(candles, coverage.end))
                    series.writes += NativeCacheWrite(contract, coverage, verified, lastStamp, directory.calendar)
                }
            }
            var bars = reused?.rows.orEmpty()
            cachedBars += bars.size
            for (slice in slices) {
                bars = mergeCandleHistory(bars, slice.result.candles)
                slice.result.warning?.let(diagnostics::add)
                slice.result.requestStatistics?.let {
                    requests += it.requests
                    largest = maxOf(largest, it.largestReply)
                    cachedBars += it.cachedBars
                    downloadedBars += it.downloadedBars
                }
            }
            val status = when {
                slices.all { it.result.status == HistoricalRangeStatus.COMPLETE } && bars.isNotEmpty() -> HistoricalRangeStatus.COMPLETE
                bars.isNotEmpty() -> HistoricalRangeStatus.PARTIAL
                else -> HistoricalRangeStatus.RETRY
            }
            val id = lastStamp ?: stamp ?: slices.lastOrNull()?.sourceRevision.orEmpty()
            var verified = joinedHistorySpans(localProof + slices.flatMap { it.result.verifiedCoverage })
            // No intraday candles can be legitimate on an explicitly zero-volume trading date.
            if (!frame.isDaily && cachedPredecessors) {
                val absent = unobservedSessions(calendar, frame, range, bars, time)
                if (absent.isNotEmpty()) {
                    val dates = absent.mapNotNull { calendar.at(it.start)?.tradingDate }
                    if (dates.isNotEmpty()) {
                        val dailySpan = CandleHistorySpan(nativeDateStamp(dates.first()), nativeDateStamp(dates.last()) + Timeframe.D1.millis)
                        val proof = cache.read(contract, Timeframe.D1, calendar, dailySpan, cachedOnly = retiredOwner)
                        val zero = proof.result.candles.filter { it.volume == 0L }.mapTo(mutableSetOf()) { nativeUtcDate(it.timeMs) }
                        verified = joinedHistorySpans(verified + absent.filter { calendar.at(it.start)?.tradingDate in zero })
                    }
                }
            }
            return NativeRawSlice(HistoricalRangeResult(bars, status = status, verifiedCoverage = verified), "${contract.broker.contractId}:$id:${bars.hashCode()}")
        }
        val rows = mutableListOf<DatedFuturesBar>()
        for ((a, b) in edges.zipWithNext()) {
            if (!includesTrade(CandleHistorySpan(a, b))) continue
            val owner = if (frame.isDaily) timeline.forDate(nativeUtcDate(a)) else timeline.at(a)
            if (owner == null) { missing += CandleHistorySpan(a, b); continue }
            val window = requireNotNull(nativeFuturesRule(owner.product.root)).historyLookbackDays
            if (historicalTradingDate(a, frame.isDaily) < owner.expirationDate.minus(window, DateTimeUnit.DAY))
                trace?.extendedMonth(owner, window)
            val slice = get(owner, a, b)
            val page = slice.result
            missing += rawMissingSpans(CandleHistorySpan(a, b), page.verifiedCoverage).filter(::includesTrade)
            for (bar in page.candles) {
                val session = if (frame.isDaily) days[bar.timeMs] else calendar.at(bar.timeMs)
                if (session == null) { trace?.let { it.calendarFiltered++ }; continue }
                if (bar.timeMs >= owner.lastTradeAt) { trace?.let { it.unattributed++ }; continue }
                val available = minOf(owner.lastTradeAt, if (frame.isDaily) session.closesAt else session.candleEnd(bar.timeMs, frame.millis))
                if (available > time) continue
                rows += DatedFuturesBar(owner.broker, bar, session.tradingDate, available, session.opensAt, slice.sourceRevision,
                    minOf(owner.lastTradeAt, session.closesAt))
            }
        }
        var overlapMissing = false
        val retired = mutableMapOf<BrokerFuturesId, List<Candle>>()
        if (includeRetired && frame == Timeframe.M1) for (roll in timeline.boundaries) {
            val a = maxOf(start, roll.effectiveAt)
            val b = minOf(stop, roll.old.lastTradeAt)
            if (a >= b) continue
            val page = get(roll.old, a, b, useContinuous = false).result
            val overlap = page.candles.filter { it.timeMs + frame.millis <= b && calendar.at(it.timeMs) != null }
            if (page.status != HistoricalRangeStatus.COMPLETE || overlap.isEmpty()) overlapMissing = true
            else retired[roll.old.broker] = overlap.sortedBy(Candle::timeMs)
        }
        check(cache === raw.value && marketHost() == host) { "原始月份缓存或行情来源已变化" }
        trace?.cachedBars = cachedBars
        val warning = (diagnostics + listOfNotNull("部分月份的历史区间缺失".takeIf { missing.isNotEmpty() },
            "旧月份重叠行情缺失，受影响仓位不会用新月份价格撮合".takeIf { overlapMissing }))
            .joinToString("；").ifEmpty { null }
        return NativeFuturesHistory(timeline, trace.timed("sourceAssembly") { rows.sortedBy { it.candle.timeMs } }, frame, missing, records, warning,
            HistoricalRequestStatistics(requests, largest, cachedBars, downloadedBars), retired, CandleHistorySpan(start, stop), "$namespace/$host")
    }
}

internal class NativeJoinedCandles(private val historical: List<Candle>, private val live: List<Candle>) : AbstractList<Candle>() {
    override val size get() = historical.size + live.size
    override fun get(index: Int) = if (index < historical.size) historical[index] else live[index - historical.size]
}

/** A normal roll changes the additive basis. Materialize only the rows a chart or disk preview actually reads. */
private class ShiftedCandleSource(val rows: List<Candle>, val delta: Long)
internal class ShiftedNativeCandles(rows: List<Candle>, delta: Long) : AbstractList<Candle>() {
    private val source: ShiftedCandleSource = if (rows is ShiftedNativeCandles) ShiftedCandleSource(rows.source.rows, checkedAdd(rows.source.delta, delta))
        else ShiftedCandleSource(rows, delta)
    override val size get() = source.rows.size
    override fun get(index: Int) = source.rows[index].shiftPrices(source.delta)
}
