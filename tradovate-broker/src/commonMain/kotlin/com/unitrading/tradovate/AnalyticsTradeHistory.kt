package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

// One user-initiated read, including metadata and single-master fee requests. This is an
// additional per-read bound, never a replacement for the shared rolling request budget.
private const val MAX_ANALYTICS_READS = 16

/** Snapshot the immutable JSON rows under the account lock. Network replies are only ever
 * applied to the detached book. In particular a historical order cannot become a live order. */
internal class TdvHistorySource(
    val generation: Long, val revision: Long, val host: String, val endpoint: FeeEndpoint,
    live: EntityBook, instruments: Map<Long, Instrument>, knownFees: Map<Long, Long?>,
) {
    private val book = EntityBook()
    private val specs = instruments.toMutableMap()
    private val fees = knownFees.toMutableMap()
    private var stopped: HistoryGap? = null
    private var gap = HistoryGap.UNKNOWN_COVERAGE
    private var requests = 0

    init {
        for (type in listOf("fill", "order", "contract", "contractMaturity", "product", "currency")) {
            live.list(type).forEach { book.apply(type, it) }
        }
    }

    /** fillPair/list has no verified date range or continuation token. One response never
     * certifies coverage, including when the response is an empty array. */
    suspend fun read(
        account: Long, symbol: String?, fromMs: Long, untilMs: Long, policy: FeeReadPolicy,
        now: () -> Long, get: suspend (String) -> JsonElement,
    ): HistoryBatch {
        suspend fun fetch(path: String): JsonElement? {
            if (stopped != null) return null
            if (++requests > MAX_ANALYTICS_READS) {
                stopped = HistoryGap.PARTIAL
                return null
            }
            return try {
                get(path)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                val remote = error as? TradovateRemoteException
                val status = remote?.status ?: 0
                if (path.startsWith("fillFee/") && status != NOT_SENT)
                    policy.failure(endpoint, status, now(), remote?.scopedWaitMs)
                stopped = when (status) {
                    401, 403 -> HistoryGap.NO_PERMISSION
                    429, 423, PENALTY_STATUS, NOT_SENT -> HistoryGap.RATE_LIMIT
                    404, 405, 501 -> HistoryGap.UNAVAILABLE
                    else -> HistoryGap.FAILED
                }
                null
            }
        }
        val result = fetch("fillPair/list") as? JsonArray
            ?: return HistoryBatch(fromMs, untilMs, gap = stopped ?: HistoryGap.FAILED)
        val pairs = mutableMapOf<Long, JsonObject>()
        for (element in result) {
            val pair = element as? JsonObject
            val id = pair?.long("id")
            if (id == null || id <= 0 || pair.bool("active") == null) {
                gap = HistoryGap.PARTIAL
                continue
            }
            val other = pairs.put(id, pair)
            if (other != null && other != pair) return HistoryBatch(fromMs, untilMs, gap = HistoryGap.CONFLICT, pages = 1)
        }
        val active = pairs.values.filter { it.bool("active") == true }.sortedByDescending { it.long("id") }
        val fillIds = active.flatMap { listOfNotNull(it.long("buyFillId"), it.long("sellFillId")) }.distinct()
        suspend fun hydrate(type: String, ids: List<Long>) {
            val missing = ids.filter { it > 0 && book.item(type, it) == null }
            for (chunk in missing.chunked(50)) {
                val values = fetch("$type/items?ids=${chunk.joinToString(",")}") as? JsonArray
                if (values == null) {
                    if (stopped == null) stopped = HistoryGap.FAILED
                    break
                }
                val received = mutableMapOf<Long, JsonObject>()
                for (value in values) {
                    val item = value as? JsonObject
                    val id = item?.long("id")
                    if (id == null || id !in chunk || received.put(id, item) != null) {
                        stopped = HistoryGap.CONFLICT
                        return
                    }
                }
                received.values.forEach { book.apply(type, it) }
                if (received.size != chunk.size) gap = HistoryGap.MISSING_LEG
            }
        }
        hydrate("fill", fillIds)
        hydrate("order", fillIds.mapNotNull { book.item("fill", it)?.long("orderId") }.distinct())

        // A fill is attributable only via its exact order and account. Never request fees
        // for a different subaccount or let an inconsistent contract participate in a pair.
        val owned = linkedMapOf<Long, JsonObject>()
        for (id in fillIds) {
            val fill = book.item("fill", id) ?: continue
            val order = fill.long("orderId")?.let { book.item("order", it) } ?: continue
            if (order.long("accountId") != account || fill.bool("active") != true) continue
            val contract = fill.long("contractId") ?: continue
            if (("accountId" in fill && fill.long("accountId") != account) ||
                ("contractId" in order && order.long("contractId") != contract)) {
                gap = HistoryGap.CONFLICT
                continue
            }
            owned[id] = fill
        }
        for (row in active) {
            val buy = row.long("buyFillId")
            val sell = row.long("sellFillId")
            if (buy in owned && sell in owned) book.apply("fillPair", row)
            else if (buy in owned || sell in owned) gap = HistoryGap.MISSING_LEG
        }

        suspend fun metadata(type: String, id: Long?): JsonObject? {
            if (id == null || id <= 0) return null
            book.item(type, id)?.let { return it }
            val item = fetch("$type/item?id=$id") as? JsonObject ?: return null
            if (item.long("id") != id) return null
            book.apply(type, item)
            return item
        }
        val inWindow = owned.values.filter { it.str("timestamp")?.let(::timestamp)?.let { ms -> ms in fromMs until untilMs } == true }
        for (id in inWindow.mapNotNull { it.long("contractId") }.distinct()) {
            if (id in specs) continue
            val contract = metadata("contract", id) ?: continue
            if (symbol != null && contract.str("name") != symbol) continue
            val maturity = metadata("contractMaturity", contract.long("contractMaturityId")) ?: continue
            val product = metadata("product", maturity.long("productId")) ?: continue
            val currency = metadata("currency", product.long("currencyId"))?.str("name") ?: continue
            mapInstrument(contract, maturity, product, currency)?.let { specs[id] = it }
        }
        val executions = inWindow.mapNotNull { fill ->
            val spec = specs[fill.long("contractId")] ?: return@mapNotNull null
            if (symbol != null && spec.symbol != symbol) return@mapNotNull null
            val action = fill.str("action")
            val qty = fill.long("qty")?.takeIf { it in 1L..Long.MAX_VALUE / 100 } ?: return@mapNotNull null
            val price = fill.priceValue("price")?.takeIf { it > 0 } ?: return@mapNotNull null
            Execution(fill.long("id").toString(), spec.symbol, if (action == "Buy") Side.BUY else Side.SELL, qty * 100,
                price, fill.str("timestamp")?.let(::timestamp) ?: return@mapNotNull null, fill.long("orderId").toString(),
                sideKnown = action == "Buy" || action == "Sell", tradingDay = fill.fillTradeDate())
        }
        // Preserve the server pair order across dates when allocating partial-close fees.
        fun selected() = pairedTrades(book, account, specs, fees).filter {
            it.closedAtMs in fromMs until untilMs && (symbol == null || symbol == it.symbol)
        }
        val targets = selected().flatMap { listOfNotNull(it.evidence?.first, it.evidence?.second) }
            .mapNotNull { e ->
                val id = e.id.toLongOrNull() ?: return@mapNotNull null
                if (fees[id] != null) return@mapNotNull null
                FeeTarget(id, e.orderId.toLongOrNull() ?: return@mapNotNull null, account)
            }.distinctBy { it.id }
        for (group in targets.chunked(endpoint.size)) {
            if (stopped != null) break
            if (!policy.allowed(endpoint, now())) { stopped = HistoryGap.RATE_LIMIT; break }
            val batch = FeeBatch(generation, host, endpoint, group)
            val reply = fetch(batch.path) ?: break
            val bound = policy.decode(batch, reply, now())
            if (bound == null) {
                stopped = if (feeError(reply) == null) HistoryGap.CONFLICT else HistoryGap.FAILED
                break
            }
            for ((id, fee) in bound) fees[id] = usdFillFees(listOf(fee), book)
        }
        val closed = selected()
        if (gap == HistoryGap.UNKNOWN_COVERAGE && closed.any { it.netPnlMicros == null }) gap = HistoryGap.PARTIAL
        return HistoryBatch(fromMs, untilMs, closed, executions, pagesComplete = false, gap = stopped ?: gap, pages = 1)
    }
}
