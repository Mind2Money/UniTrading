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
)

private val deliveryCodes = "FGHJKMNQUVXZ"

internal fun nativeDeliveryName(root: String, year: Int, month: Int): String =
    "$root${deliveryCodes[month - 1]}${year % 10}"

internal fun deliveryMonth(root: String, symbol: String, expiry: LocalDate): Pair<Int, Int>? {
    if (!symbol.startsWith(root)) return null
    val suffix = symbol.removePrefix(root)
    val month = deliveryCodes.indexOf(suffix.firstOrNull() ?: return null) + 1
    val yearPart = suffix.drop(1)
    if (month == 0 || yearPart.length !in 1..4 || yearPart.any { !it.isDigit() }) return null
    val year = expiry.year + if (root == "CL" && expiry.month.ordinal == 11 && month == 1) 1 else 0
    return (year to month).takeIf { year.toString().endsWith(yearPart) }
}

/** Verify the product → maturity → contract join before using any price or contract name. */
internal fun nativeTradovateDirectory(brokerId: String, root: String, productId: Long, exchange: String, checkedAt: Long,
    product: JsonObject, maturities: List<JsonObject>, contracts: List<JsonObject>, sessions: List<JsonObject>, currency: String,
): NativeTradovateDirectory {
    val rule = requireNotNull(nativeFuturesRule(root))
    require(exchange == rule.exchange && product.long("id") == productId && product.str("name") == root &&
        product.str("productType") in setOf(null, "Futures"))
    val identity = FuturesProductId(exchange, root, "America/Chicago")
    val zone = TimeZone.of(identity.timeZone)
    val months = maturities.associateBy { it.long("id") }
    require(months.size == maturities.size && maturities.all { (it.long("id") ?: 0L) > 0 && it.long("productId") == productId })
    val mapped = contracts.mapNotNull { contract ->
        val maturity = requireNotNull(months[contract.long("contractMaturityId")]) { "合约月份不属于当前产品" }
        val expiry = maturity.str("expirationDate")?.substringBefore('T')?.let(LocalDate::parse) ?: return@mapNotNull null
        val (year, month) = deliveryMonth(root, contract.str("name").orEmpty(), expiry) ?: return@mapNotNull null
        if (exchange == "CME" && (month !in rule.primaryMonths || month != expiry.month.ordinal + 1)) return@mapNotNull null
        val spec = requireNotNull(mapInstrument(contract, maturity, product, currency))
        if (spec.symbol.startsWith("@") || nativeFuturesProduct(spec.symbol) != null) return@mapNotNull null
        val futures = requireNotNull(spec.futures)
        val id = BrokerFuturesId(brokerId, productId, requireNotNull(maturity.long("id")), requireNotNull(contract.long("id")), spec.symbol)
        val end = LocalDateTime(expiry, rule.lastTradeTime).toInstant(zone).toEpochMilliseconds()
        val notice = maturity.str("firstNoticeDate")?.substringBefore('T')?.let(LocalDate::parse)
        val orderEnd = when {
            rule.requiresFirstNotice && (notice == null || notice > expiry) -> 0
            notice != null && notice <= expiry -> LocalDateTime(notice, kotlinx.datetime.LocalTime(0, 0)).toInstant(zone).toEpochMilliseconds()
            exchange == "NYMEX" -> LocalDateTime(expiry, kotlinx.datetime.LocalTime(0, 0)).toInstant(zone).toEpochMilliseconds()
            else -> end
        }
        DatedFuturesContract(identity, id, year, month, expiry, end, spec.priceDecimals, spec.tickSize,
            futures.pointValue, spec.currency, checkedAt < orderEnd && contract.bool("isTradable") != false &&
                product.bool("isArchived") != true, orderEnd) to spec.copy(futures = futures.copy(exchange = exchange))
    }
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
    val registry = FuturesContractRegistry(identity, brokerId, "tradovate-reference-v2", checkedAt, checkedAt + 300_000L, mapped.map { it.first })
    return NativeTradovateDirectory(
        registry, FuturesExchangeCalendar("tradovate-trading-session-v1", calendar),
        mapped.associate { it.first.broker.contractId to it.second },
        timeline = FuturesTimeline(registry.contracts.first(), emptyList()),
    )
}

internal class TradovateNativeHistory(private val store: CandleCacheStore, private val namespace: String, private val now: () -> Long,
    private val marketHost: () -> String, private val legacyHost: String?,
    private val publishedThrough: (NativeRawSeries) -> Long = { -1L },
    private val publishedFrom: (NativeRawSeries) -> Long = { 0L },
    private val onHistoryChanged: (NativeRawRevision) -> Unit = {},
    settlements: FuturesSettlementSource? = null,
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    private val revisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val raw: MutableStateFlow<NativeRawCandleCache> = MutableStateFlow(makeRawCache(store))
    private val volumes = NativeVolumeHistory(store, now, marketHost, download)
    private val archive = ArchivedNativeReferences(store)
    private val settlements = settlements ?: archive
    private val historicalCalendar = NativeHistoricalCalendar(store, marketHost, now, archive)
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
    suspend fun checkVolumes(directory: NativeTradovateDirectory, from: Long, refresh: Boolean,
        preserve: FuturesTimeline? = null) = volumes.review(directory, from, refresh, preserve)
    suspend fun rememberCalendar(directory: NativeTradovateDirectory) = historicalCalendar.remember(directory)
    suspend fun extendCalendar(discovered: NativeTradovateDirectory, live: NativeTradovateDirectory, from: Long) =
        historicalCalendar.expand(discovered, live, from)
    suspend fun revalidateVolume(directory: NativeTradovateDirectory, at: Long) = volumes.revalidate(directory, at)

    fun resetRaw(writer: CandleCacheStore) { raw.value = makeRawCache(writer) }
    suspend fun archive(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bars: List<Candle>, repairs: Map<Long, Candle?>) {
        raw.value.archive(key, calendar, bars, repairs)
    }

    private suspend fun ledger(root: String) = mutex.withLock {
        ledgers.getOrPut(root) { FuturesRollLedger(store, "native-roll-v1-$namespace-$root") }
    }
    private fun recordsFromSource(records: List<FuturesRollRecord>, host: String) = records.filter { row ->
        val quote = row.evidence.old
        quote.dataSource == host || quote.type == FuturesReferencePriceType.SETTLEMENT && quote.dataSource?.startsWith("$host/settlement/") == true ||
            host == legacyHost && quote.dataSource == null && quote.sourceRevision == "tradovate-DailyBar"
    }

    private fun FuturesRollRecord.isVolumeSettlement() = evidence.boundary.volume != null &&
        evidence.old.type == FuturesReferencePriceType.SETTLEMENT && evidence.old.tradingDate == evidence.boundary.referenceDate

    suspend fun records(root: String, volumeOnly: Boolean = false) = recordsFromSource(ledger(root).snapshot(), marketHost())
        .filter { !volumeOnly || it.isVolumeSettlement() }

    fun diagnoseSettlements(directory: NativeTradovateDirectory, records: List<FuturesRollRecord>, trace: NativeHistoryTrace) {
        trace.settlementSource = if (settlements === archive) "CME-DataMine-Final" else "CONFIGURED_PROVIDER"
        for (roll in directory.timeline.observedRolls(now())) {
            if (roll.volume != null && records.none { it.isVolumeSettlement() && it.evidence.boundary.matches(roll) }) {
                val a = "${roll.old.broker.symbol}:${roll.referenceDate}"
                val b = "${roll.next.broker.symbol}:${roll.referenceDate}"
                if (a !in trace.settlementMissing && b !in trace.settlementMissing) trace.settlementMissing += "$a/$b"
            }
        }
    }

    suspend fun refreshLedger(directory: NativeTradovateDirectory, through: Long, refreshLatest: Boolean,
        revalidateAt: Long? = null): List<FuturesRollRecord> {
        val book = ledger(directory.registry.product.root)
        val cache = raw.value
        val host = marketHost()
        fun applicable(records: List<FuturesRollRecord>) = recordsFromSource(records, host).filter { record ->
            if (directory.volumeCheck != null) record.isVolumeSettlement()
            else record.evidence.boundary.volume == null
        }
        val existing = applicable(book.snapshot())
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        trace?.settlementSource = if (settlements === archive) "CME-DataMine-Final" else "CONFIGURED_PROVIDER"
        val candidates = mutableListOf<FuturesRollEvidence>()
        val eligible = directory.timeline.boundaries.filter {
            it.effectiveAt <= through && directory.calendar.session(it.referenceDate)?.closesAt?.let { end -> end <= now() } == true
        }
        val targets = if (revalidateAt == null) eligible else eligible.filter { it.effectiveAt == revalidateAt }
        for (roll in targets) {
            val repair = revalidateAt != null || refreshLatest && roll == eligible.lastOrNull()
            if (!repair && settlements !== archive && existing.any { it.evidence.boundary.matches(roll) }) continue
            if (roll.volume != null) {
                val date = roll.referenceDate
                val session = directory.calendar.session(date) ?: continue
                suspend fun reference(month: DatedFuturesContract): FuturesReferenceQuote? {
                    val quote = try { settlements.quote(month, date) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                    val sourceName = quote?.dataSource?.takeIf(String::isNotBlank) ?: return null
                    return quote.takeIf { it.contract == month.broker && it.tradingDate == date &&
                        it.type == FuturesReferencePriceType.SETTLEMENT && it.observedAt in session.opensAt..now() &&
                        (it.marketAvailableAt ?: it.observedAt) >= session.opensAt }
                        ?.copy(dataSource = "$host/settlement/$sourceName")
                }
                val a = reference(roll.old)
                val b = reference(roll.next)
                if (a != null && b != null && a.dataSource == b.dataSource && a.session == b.session) {
                    if (cache === raw.value && marketHost() == host) candidates += FuturesRollEvidence(roll, a, b)
                } else {
                    if (a == null || b != null) trace?.settlementMissing?.add("${roll.old.broker.symbol}:$date")
                    if (b == null || a != null) trace?.settlementMissing?.add("${roll.next.broker.symbol}:$date")
                }
                continue
            }
            val stamp = nativeDateStamp(roll.referenceDate)
            suspend fun close(contract: DatedFuturesContract): FuturesReferenceQuote? {
                val slice = cache.read(contract, Timeframe.D1, directory.calendar,
                    CandleHistorySpan(stamp, stamp + Timeframe.D1.millis), repair)
                val bar = slice.result.takeIf { it.cacheable }?.candles?.singleOrNull { it.timeMs == stamp } ?: return null
                return FuturesReferenceQuote(contract.broker, roll.referenceDate, FuturesReferencePriceType.DAILY_CLOSE,
                    bar.close, "ETH", "tradovate-DailyBar:${bar.hashCode()}", now(), host)
            }
            val a = close(roll.old) ?: continue
            val b = close(roll.next) ?: continue
            if (cache !== raw.value || marketHost() != host) continue
            candidates += FuturesRollEvidence(roll, a, b)
        }
        if (revalidateAt != null) require(candidates.size == 1 && cache === raw.value && marketHost() == host) {
            "未能核实指定换月的两条参考价"
        }
        if (cache === raw.value && marketHost() == host) book.commit(candidates, now())
        return applicable(book.snapshot())
    }

    suspend fun history(directory: NativeTradovateDirectory, requested: Timeframe, from: Long, end: Long,
        includeRetired: Boolean, committed: List<FuturesRollRecord>? = null): NativeFuturesHistory {
        require(from in 0 until end)
        val frame = nativeSourceFrame(requested)
        val trace = currentCoroutineContext()[NativeHistoryTrace]
        val calendar = directory.calendar
        val cache = raw.value
        val host = marketHost()
        val timeline = directory.timeline
        val first = calendar.sessions.first()
        val last = calendar.sessions.last()
        val coveredFirst = timeline.firstSession ?: first
        val rangeStart = if (frame.isDaily) nativeDateStamp(maxOf(coveredFirst.tradingDate, first.tradingDate)) else maxOf(first.opensAt, coveredFirst.opensAt)
        val rangeEnd = if (frame.isDaily) nativeDateStamp(last.tradingDate) + frame.millis else last.closesAt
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
        val stop = minOf(end, rangeEnd, verifiedUntil, confirmedEnd)
        val records = committed ?: records(directory.registry.product.root)
        trace?.let {
            diagnoseSettlements(directory, records, it)
            it.directory(directory, records, time)
        }
        trace?.bounds(rangeStart, rangeEnd, verifiedUntil, confirmedEnd, start, stop)
        if (start >= stop) {
            // Use verified month IDs to stage evidence even without a continuous timeline for the requested dates.
            if (end <= rangeStart && end <= time) {
                val candidates = directory.registry.contracts.filter { it.lastTradeAt > from }.take(3)
                for (month in candidates) try {
                    val expiry = if (frame.isDaily) nativeDateStamp(month.expirationDate) + frame.millis else month.lastTradeAt
                    val page = cache.stage(month, frame, CandleHistorySpan(from, minOf(end, expiry)))
                    trace?.let { it.pendingBars += page.candles.size; it.unattributed += page.candles.size }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* Retry remains possible if the provider will not serve the month. */ }
            }
            return NativeFuturesHistory(timeline, emptyList(), frame, listOf(CandleHistorySpan(from, end)), records,
                "所选区间缺少可核实的交易日历", marketSource = "$namespace/$host")
        }
        val missing = mutableListOf<CandleHistorySpan>()
        if (start > from) missing += CandleHistorySpan(from, start)
        if (stop < end && (stop == rangeEnd || stop == verifiedUntil)) missing += CandleHistorySpan(stop, end)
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
        suspend fun get(contract: DatedFuturesContract, a: Long, b: Long): NativeRawSlice =
            cache.read(contract, frame, calendar, CandleHistorySpan(a, b)).also { slice ->
                slice.result.warning?.let(diagnostics::add)
                slice.result.requestStatistics?.let {
                requests += it.requests
                largest = maxOf(largest, it.largestReply)
                cachedBars += it.cachedBars
                downloadedBars += it.downloadedBars
            } }
        val rows = mutableListOf<DatedFuturesBar>()
        for ((a, b) in edges.zipWithNext()) {
            val includesTrade = if (frame.isDaily) calendar.sessions.any { nativeDateStamp(it.tradingDate) in a until b }
                else calendar.sessions.any { it.opensAt < b && it.closesAt > a }
            if (!includesTrade) continue
            val owner = if (frame.isDaily) timeline.forDate(nativeUtcDate(a)) else timeline.at(a)
            if (owner == null) { missing += CandleHistorySpan(a, b); continue }
            val slice = get(owner, a, b)
            val page = slice.result
            if (page.status != HistoricalRangeStatus.COMPLETE || page.candles.isEmpty()) missing += CandleHistorySpan(a, b)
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
            val page = get(roll.old, a, b).result
            val overlap = page.candles.filter { it.timeMs + frame.millis <= b && calendar.at(it.timeMs) != null }
            if (page.status != HistoricalRangeStatus.COMPLETE || overlap.isEmpty()) overlapMissing = true
            else retired[roll.old.broker] = overlap.sortedBy(Candle::timeMs)
        }
        check(cache === raw.value && marketHost() == host) { "原始月份缓存或行情来源已变化" }
        trace?.cachedBars = cachedBars
        val warning = (diagnostics + listOfNotNull("部分月份的历史区间缺失".takeIf { missing.isNotEmpty() },
            "旧月份重叠行情缺失，受影响仓位不会用新月份价格撮合".takeIf { overlapMissing }))
            .joinToString("；").ifEmpty { null }
        return NativeFuturesHistory(timeline, rows.sortedBy { it.candle.timeMs }, frame, missing, records, warning,
            HistoricalRequestStatistics(requests, largest, cachedBars, downloadedBars), retired, CandleHistorySpan(start, stop), "$namespace/$host")
    }
}

internal class NativeJoinedCandles(private val historical: List<Candle>, private val live: List<Candle>) : AbstractList<Candle>() {
    override val size get() = historical.size + live.size
    override fun get(index: Int) = if (index < historical.size) historical[index] else live[index - historical.size]
}
