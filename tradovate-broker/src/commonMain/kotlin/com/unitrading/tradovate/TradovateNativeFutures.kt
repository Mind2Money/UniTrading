package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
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
    private val download: suspend (DatedFuturesContract, Timeframe, Long, Long) -> HistoricalRangeResult) {
    private val cache = CandleCache(store, "native-dated-v1-$namespace", 150_000)
    private val mutex = Mutex()
    private val ledgers = mutableMapOf<String, FuturesRollLedger>()
    private val slices = mutableMapOf<Pair<Long, Timeframe>, Mutex>()

    private suspend fun ledger(root: String) = mutex.withLock {
        ledgers.getOrPut(root) { FuturesRollLedger(store, "native-roll-v1-$namespace-$root") }
    }
    suspend fun records(root: String) = ledger(root).snapshot()

    suspend fun refreshLedger(directory: NativeTradovateDirectory, through: Long, refreshLatest: Boolean): List<FuturesRollRecord> {
        val book = ledger(directory.registry.product.root)
        val existing = book.snapshot()
        val eligible = directory.timeline.boundaries.filter {
            it.effectiveAt <= through && directory.calendar.session(it.referenceDate)?.closesAt?.let { end -> end <= now() } == true
        }
        for (roll in eligible) {
            val repair = refreshLatest && roll == eligible.lastOrNull()
            if (!repair && existing.any { it.evidence.boundary.matches(roll) }) continue
            val stamp = nativeDateStamp(roll.referenceDate)
            suspend fun close(contract: DatedFuturesContract): Long? =
                slice(contract, Timeframe.D1, stamp, stamp + Timeframe.D1.millis, repair)
                    .takeIf { it.cacheable }?.candles?.singleOrNull { it.timeMs == stamp }?.close
            val a = close(roll.old) ?: continue
            val b = close(roll.next) ?: continue
            val observed = now()
            fun quote(id: BrokerFuturesId, value: Long) =
                FuturesReferenceQuote(id, roll.referenceDate, FuturesReferencePriceType.DAILY_CLOSE, value, "ETH", "tradovate-DailyBar", observed)
            book.record(FuturesRollEvidence(roll, quote(roll.old.broker, a), quote(roll.next.broker, b)), observed)
        }
        return book.snapshot()
    }

    private suspend fun slice(contract: DatedFuturesContract, frame: Timeframe, start: Long, end: Long,
        refresh: Boolean = false): HistoricalRangeResult {
        val mutexForSlice = mutex.withLock { slices.getOrPut(contract.broker.contractId to frame) { Mutex() } }
        return mutexForSlice.withLock {
            val key = "${contract.broker.symbol}#${contract.broker.contractId}" to frame
            val saved = cache.history(key, now())
            if (!refresh && saved.coverage.any { it.start <= start && it.end >= end }) return@withLock HistoricalRangeResult(
                saved.candles.filter { it.timeMs in start until end }, cacheable = true)
            val page = try { download(contract, frame, start, end) }
            catch (cancellation: CancellationException) { throw cancellation }
            catch (_: Exception) { HistoricalRangeResult(emptyList(), "券商未提供月份历史") }
            val rows = page.candles.filter { it.timeMs in start until end }
            if (page.cacheable && rows.isNotEmpty() && end <= now()) cache.saveRange(key, rows, CandleHistorySpan(start, end), now())
            page.copy(candles = rows)
        }
    }

    suspend fun history(directory: NativeTradovateDirectory, requested: Timeframe, from: Long, end: Long,
        includeRetired: Boolean): NativeFuturesHistory {
        require(from in 0 until end)
        val frame = when {
            requested.isDaily -> Timeframe.D1
            requested.seconds > Timeframe.HOUR -> Timeframe.M1
            else -> requested
        }
        val calendar = directory.calendar
        val timeline = directory.timeline
        val first = calendar.sessions.first()
        val last = calendar.sessions.last()
        val rangeStart = if (frame.isDaily) nativeDateStamp(first.tradingDate) else first.opensAt
        val rangeEnd = if (frame.isDaily) nativeDateStamp(last.tradingDate) + frame.millis else last.closesAt
        val time = now()
        val terminal = timeline.boundaries.lastOrNull()?.next ?: timeline.first
        val verifiedUntil = if (frame.isDaily) nativeDateStamp(cmeIndexRollDate(terminal.year, terminal.month))
            else cmeExpectedRollOpen(terminal)
        val start = maxOf(from, rangeStart)
        val stop = minOf(end, rangeEnd, verifiedUntil, if (frame.isDaily) nativeDateStamp(nativeUtcDate(time)) + frame.millis else time)
        val records = records(directory.registry.product.root)
        if (start >= stop) return NativeFuturesHistory(timeline, emptyList(), frame, listOf(CandleHistorySpan(from, end)), records,
            "所选区间缺少可核实的交易日历")
        val missing = mutableListOf<CandleHistorySpan>()
        if (start > from) missing += CandleHistorySpan(from, start)
        if (stop < end && (stop == rangeEnd || stop == verifiedUntil)) missing += CandleHistorySpan(stop, end)
        val edges = listOf(start) + timeline.boundaries.map {
            if (frame.isDaily) nativeDateStamp(it.tradingDate) else it.effectiveAt
        }.filter { it > start && it < stop } + stop
        val days = calendar.sessions.associateBy { nativeDateStamp(it.tradingDate) }
        var requests = 0
        var largest = 0
        suspend fun get(contract: DatedFuturesContract, a: Long, b: Long): HistoricalRangeResult =
            slice(contract, frame, a, b).also { page -> page.requestStatistics?.let {
                requests += it.requests
                largest = maxOf(largest, it.largestReply)
            } }
        val rows = mutableListOf<DatedFuturesBar>()
        for ((a, b) in edges.zipWithNext()) {
            val owner = if (frame.isDaily) timeline.forDate(nativeUtcDate(a)) else timeline.at(a)
            if (owner == null) { missing += CandleHistorySpan(a, b); continue }
            val page = get(owner, a, b)
            if (!page.cacheable || page.candles.isEmpty()) missing += CandleHistorySpan(a, b)
            for (bar in page.candles) {
                val session = if (frame.isDaily) days[bar.timeMs] else calendar.at(bar.timeMs)
                if (session == null || bar.timeMs >= owner.lastTradeAt) continue
                val available = if (frame.isDaily) session.closesAt else minOf(bar.timeMs + frame.millis, session.closesAt)
                if (available > time) continue
                rows += DatedFuturesBar(owner.broker, bar, session.tradingDate, available, session.opensAt, directory.registry.revision)
            }
        }
        var overlapMissing = false
        val retired = mutableMapOf<BrokerFuturesId, List<Candle>>()
        if (includeRetired && frame == Timeframe.M1) for (roll in timeline.boundaries) {
            val a = maxOf(start, roll.effectiveAt)
            val b = minOf(stop, roll.old.lastTradeAt)
            if (a >= b) continue
            val page = get(roll.old, a, b)
            val overlap = page.candles.filter { it.timeMs + frame.millis <= b && calendar.at(it.timeMs) != null }
            if (!page.cacheable || overlap.isEmpty()) overlapMissing = true
            else retired[roll.old.broker] = overlap.sortedBy(Candle::timeMs)
        }
        val warning = listOfNotNull("部分月份的历史区间缺失".takeIf { missing.isNotEmpty() },
            "旧月份重叠行情缺失，受影响仓位不会用新月份价格撮合".takeIf { overlapMissing })
            .joinToString("；").ifEmpty { null }
        return NativeFuturesHistory(timeline, rows.sortedBy { it.candle.timeMs }, frame, missing, records, warning,
            HistoricalRequestStatistics(requests, largest), retired)
    }
}

internal class NativeJoinedCandles(private val historical: List<Candle>, private val live: List<Candle>) : AbstractList<Candle>() {
    override val size get() = historical.size + live.size
    override fun get(index: Int) = if (index < historical.size) historical[index] else live[index - historical.size]
}
