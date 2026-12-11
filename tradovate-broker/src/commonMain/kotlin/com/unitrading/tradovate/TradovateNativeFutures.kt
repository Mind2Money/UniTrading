package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject

internal data class NativeTradovateDirectory(
    val registry: FuturesContractRegistry,
    val calendar: FuturesExchangeCalendar,
    val specifications: Map<Long, Instrument>,
) {
    val timeline = cmeCalendarTimeline(registry, calendar)
}

/** Verify the product → maturity → contract join before using any price or contract name. */
internal fun nativeTradovateDirectory(brokerId: String, root: String, productId: Long, exchange: String, checkedAt: Long,
    product: JsonObject, maturities: List<JsonObject>, contracts: List<JsonObject>, sessions: List<JsonObject>, currency: String,
): NativeTradovateDirectory {
    require(exchange == "CME" && nativeFuturesSymbol(root) != null && product.long("id") == productId && product.str("name") == root &&
        product.str("productType") in setOf(null, "Futures"))
    val identity = FuturesProductId(exchange, root, "America/Chicago")
    val months = maturities.associateBy { it.long("id") }
    require(months.size == maturities.size && maturities.all { (it.long("id") ?: 0L) > 0 && it.long("productId") == productId })
    val mapped = contracts.mapNotNull { contract ->
        val maturity = requireNotNull(months[contract.long("contractMaturityId")]) { "合约月份不属于当前产品" }
        val expiry = maturity.str("expirationDate")?.substringBefore('T')?.let(LocalDate::parse) ?: return@mapNotNull null
        val month = expiry.month.ordinal + 1
        if (month !in setOf(3, 6, 9, 12)) return@mapNotNull null
        val spec = requireNotNull(mapInstrument(contract, maturity, product, currency))
        if (spec.symbol.startsWith("@") || nativeFuturesProduct(spec.symbol) != null) return@mapNotNull null
        val futures = requireNotNull(spec.futures)
        val id = BrokerFuturesId(brokerId, productId, requireNotNull(maturity.long("id")), requireNotNull(contract.long("id")), spec.symbol)
        val end = cmeIndexLastTradeAt(expiry)
        DatedFuturesContract(identity, id, expiry.year, month, expiry, end, spec.priceDecimals, spec.tickSize,
            futures.pointValue, spec.currency, checkedAt < end && contract.bool("isTradable") != false &&
                product.bool("isArchived") != true) to spec.copy(futures = futures.copy(exchange = exchange))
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
    require(calendar.isNotEmpty()) { "券商未返回可核实的 CME 交易时段" }
    return NativeTradovateDirectory(
        FuturesContractRegistry(identity, brokerId, "tradovate-reference-v1", checkedAt, checkedAt + 300_000L, mapped.map { it.first }),
        FuturesExchangeCalendar("tradovate-trading-session-v1", calendar),
        mapped.associate { it.first.broker.contractId to it.second },
    )
}

internal class TradovateNativeHistory(private val store: CandleCacheStore, private val namespace: String, private val now: () -> Long,
    private val marketHost: () -> String, private val legacyHost: String?,
    private val publishedThrough: (NativeRawSeries) -> Long = { -1L },
    private val onHistoryChanged: (NativeRawRevision) -> Unit = {},
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    private val revisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val raw: MutableStateFlow<NativeRawCandleCache> = MutableStateFlow(makeRawCache(store))
    private val mutex = Mutex()
    private val ledgers = mutableMapOf<String, FuturesRollLedger>()

    private fun makeRawCache(writer: CandleCacheStore): NativeRawCandleCache {
        lateinit var cache: NativeRawCandleCache
        cache = NativeRawCandleCache(writer, namespace, now, marketHost, legacyHost, historyChanged = { change ->
            if (raw.value === cache) {
                revise(change.series.contract.product.root)
                onHistoryChanged(change)
            }
        }, publishedThrough = publishedThrough, download = download)
        return cache
    }

    fun revision(root: String) = revisions.value[root] ?: 0L
    fun revise(root: String) { revisions.update { it + (root to ((it[root] ?: 0L) + 1L)) } }

    fun resetRaw(writer: CandleCacheStore) { raw.value = makeRawCache(writer) }
    suspend fun archive(key: NativeRawSeries, calendar: FuturesExchangeCalendar, bars: List<Candle>, repairs: Map<Long, Candle?>) {
        raw.value.archive(key, calendar, bars, repairs)
    }

    private suspend fun ledger(root: String) = mutex.withLock {
        ledgers.getOrPut(root) { FuturesRollLedger(store, "native-roll-v1-$namespace-$root") }
    }
    private fun recordsFromSource(records: List<FuturesRollRecord>, host: String) = records.filter { row ->
        val quote = row.evidence.old
        quote.dataSource == host || host == legacyHost && quote.dataSource == null && quote.sourceRevision == "tradovate-DailyBar"
    }

    suspend fun records(root: String) = recordsFromSource(ledger(root).snapshot(), marketHost())

    suspend fun refreshLedger(directory: NativeTradovateDirectory, through: Long, refreshLatest: Boolean,
        revalidateAt: Long? = null): List<FuturesRollRecord> {
        val book = ledger(directory.registry.product.root)
        val cache = raw.value
        val host = marketHost()
        val existing = recordsFromSource(book.snapshot(), host)
        val candidates = mutableListOf<FuturesRollEvidence>()
        val eligible = directory.timeline.boundaries.filter {
            it.effectiveAt <= through && directory.calendar.session(it.referenceDate)?.closesAt?.let { end -> end <= now() } == true
        }
        val targets = if (revalidateAt == null) eligible else eligible.filter { it.effectiveAt == revalidateAt }
        for (roll in targets) {
            val repair = revalidateAt != null || refreshLatest && roll == eligible.lastOrNull()
            if (!repair && existing.any { it.evidence.boundary.matches(roll) }) continue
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
        return recordsFromSource(book.snapshot(), host)
    }

    suspend fun history(directory: NativeTradovateDirectory, requested: Timeframe, from: Long, end: Long,
        includeRetired: Boolean, committed: List<FuturesRollRecord>? = null): NativeFuturesHistory {
        require(from in 0 until end)
        val frame = nativeSourceFrame(requested)
        val calendar = directory.calendar
        val cache = raw.value
        val host = marketHost()
        val timeline = directory.timeline
        val first = calendar.sessions.first()
        val last = calendar.sessions.last()
        val rangeStart = if (frame.isDaily) nativeDateStamp(first.tradingDate) else first.opensAt
        val rangeEnd = if (frame.isDaily) nativeDateStamp(last.tradingDate) + frame.millis else last.closesAt
        val time = now()
        val confirmedEnd = if (frame.isDaily) {
            calendar.sessions.firstOrNull { it.closesAt > time }?.let { nativeDateStamp(it.tradingDate) }
                ?: nativeDateStamp(nativeUtcDate(time)) + frame.millis
        } else calendar.at(time)?.let { session ->
            session.opensAt + (time - session.opensAt) / frame.millis * frame.millis
        } ?: time
        val terminal = timeline.boundaries.lastOrNull()?.next ?: timeline.first
        val verifiedUntil = if (frame.isDaily) nativeDateStamp(cmeIndexRollDate(terminal.year, terminal.month))
            else cmeExpectedRollOpen(terminal)
        val start = maxOf(from, rangeStart)
        val stop = minOf(end, rangeEnd, verifiedUntil, confirmedEnd)
        val records = committed ?: records(directory.registry.product.root)
        if (start >= stop) return NativeFuturesHistory(timeline, emptyList(), frame, listOf(CandleHistorySpan(from, end)), records,
            "所选区间缺少可核实的交易日历", marketSource = "$namespace/$host")
        val missing = mutableListOf<CandleHistorySpan>()
        if (start > from) missing += CandleHistorySpan(from, start)
        if (stop < end && (stop == rangeEnd || stop == verifiedUntil)) missing += CandleHistorySpan(stop, end)
        val edges = listOf(start) + timeline.boundaries.map {
            if (frame.isDaily) nativeDateStamp(it.tradingDate) else it.effectiveAt
        }.filter { it > start && it < stop } + stop
        val days = calendar.sessions.associateBy { nativeDateStamp(it.tradingDate) }
        var requests = 0
        var largest = 0
        val diagnostics = linkedSetOf<String>()
        suspend fun get(contract: DatedFuturesContract, a: Long, b: Long): NativeRawSlice =
            cache.read(contract, frame, calendar, CandleHistorySpan(a, b)).also { slice ->
                slice.result.warning?.let(diagnostics::add)
                slice.result.requestStatistics?.let {
                requests += it.requests
                largest = maxOf(largest, it.largestReply)
            } }
        val rows = mutableListOf<DatedFuturesBar>()
        for ((a, b) in edges.zipWithNext()) {
            val owner = if (frame.isDaily) timeline.forDate(nativeUtcDate(a)) else timeline.at(a)
            if (owner == null) { missing += CandleHistorySpan(a, b); continue }
            val slice = get(owner, a, b)
            val page = slice.result
            if (!page.cacheable || page.candles.isEmpty()) missing += CandleHistorySpan(a, b)
            for (bar in page.candles) {
                val session = if (frame.isDaily) days[bar.timeMs] else calendar.at(bar.timeMs)
                if (session == null || bar.timeMs >= owner.lastTradeAt) continue
                val available = if (frame.isDaily) session.closesAt else minOf(bar.timeMs + frame.millis, session.closesAt)
                if (available > time) continue
                rows += DatedFuturesBar(owner.broker, bar, session.tradingDate, available, session.opensAt, slice.sourceRevision, session.closesAt)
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
            if (!page.cacheable || overlap.isEmpty()) overlapMissing = true
            else retired[roll.old.broker] = overlap.sortedBy(Candle::timeMs)
        }
        check(cache === raw.value && marketHost() == host) { "原始月份缓存或行情来源已变化" }
        val warning = (diagnostics + listOfNotNull("部分月份的历史区间缺失".takeIf { missing.isNotEmpty() },
            "旧月份重叠行情缺失，受影响仓位不会用新月份价格撮合".takeIf { overlapMissing }))
            .joinToString("；").ifEmpty { null }
        return NativeFuturesHistory(timeline, rows.sortedBy { it.candle.timeMs }, frame, missing, records, warning,
            HistoricalRequestStatistics(requests, largest), retired, CandleHistorySpan(start, stop), "$namespace/$host")
    }
}

internal class NativeJoinedCandles(private val historical: List<Candle>, private val live: List<Candle>) : AbstractList<Candle>() {
    override val size get() = historical.size + live.size
    override fun get(index: Int) = if (index < historical.size) historical[index] else live[index - historical.size]
}
