package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException

// The window this adapter requests at login, not a promise about the account's retention.
internal const val FILL_HISTORY_SECONDS = 7 * 86_400L
internal const val FILL_HISTORY_LIMIT = 5_000
private const val MAX_HISTORY_REQUESTS = 7

internal data class RithmicReplay(
    val fills: List<RithmicFill>,
    val exchanges: Map<String, String>,
    val pages: Int,
    val gap: HistoryGap?,
)

/**
 * 3512 has a count limit and second indexes, not a cursor. Split a full page with a
 * shared boundary second, deduplicate on fill ID and require every parent row to be
 * found again in an uncapped child. Never assume server ordering or a complete prefix.
 */
internal suspend fun readFillReplay(
    account: String, symbol: String?, from: Int, until: Int,
    request: suspend (Int, Int) -> List<ProtoMessage>,
): RithmicReplay {
    val rows = linkedMapOf<String, RithmicFill>()
    val covered = mutableSetOf<String>()
    val exchanges = mutableMapOf<String, String>()
    var pages = 0
    var gap: HistoryGap? = null
    val windows = ArrayDeque<Pair<Int, Int>>()
    windows.add(from to until)
    while (windows.isNotEmpty() && gap == null) {
        if (pages >= MAX_HISTORY_REQUESTS) { gap = HistoryGap.PARTIAL; break }
        val (start, end) = windows.removeFirst()
        pages++
        val parts = try {
            request(start, end)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            val reason = e.message.orEmpty().lowercase()
            gap = when {
                "rate limit" in reason || "too many" in reason -> HistoryGap.RATE_LIMIT
                "permission" in reason || "denied" in reason || "entitlement" in reason -> HistoryGap.NO_PERMISSION
                else -> HistoryGap.FAILED
            }
            break
        }
        val terminal = parts.lastOrNull()
        if (terminal == null || !terminal.isTerminal()) gap = HistoryGap.PARTIAL
        else if (terminal.rpCode().first() != "0") gap = HistoryGap.UNKNOWN_COVERAGE
        val pageIds = mutableSetOf<String>()
        var count = 0
        for (part in parts) {
            if (part.templateId != Rt.RESPONSE_SHOW_FILL_HISTORY ||
                part.str(Rf.RQ_HANDLER_RP_CODE)?.let { it != "0" } == true) {
                gap = HistoryGap.PARTIAL
                continue
            }
            if (part.isTerminal() && !part.has(Rf.FILL_ID) && !part.has(Rf.BASKET_ID) &&
                !part.has(Rf.FILL_SIZE) && !part.has(Rf.FILL_SIZE_64) && !part.has(Rf.FILL_PRICE)) continue
            count++
            // The live parser has a clock fallback. A historical row must carry its own timestamp.
            val time = part.timeMs()
            val fill = if (time == null) null else parseFill(part, time)
            if (fill == null || fill.accountId != account || fill.timeMs / 1_000 !in start.toLong()..end.toLong()) {
                gap = HistoryGap.PARTIAL
                continue
            }
            if (symbol != null && fill.symbol != symbol) continue
            // Inclusive finish replies can contain executions in the still-open second.
            if (fill.timeMs >= until * 1_000L) { gap = HistoryGap.POSITION; continue }
            val exchange = part.str(Rf.EXCHANGE)?.trim().orEmpty()
            if (exchange.isNotEmpty() && exchanges.getOrPut(fill.symbol) { exchange } != exchange) gap = HistoryGap.CONFLICT
            if (rows.getOrPut(fill.id) { fill } != fill) gap = HistoryGap.CONFLICT
            pageIds += fill.id
        }
        if (count < FILL_HISTORY_LIMIT) covered.addAll(pageIds)
        else if (end - start <= 1) gap = HistoryGap.PARTIAL
        else {
            val middle = start + (end - start) / 2
            windows.add(start to middle)
            windows.add(middle to end)
        }
    }
    if (gap == null && !covered.containsAll(rows.keys)) gap = HistoryGap.PARTIAL
    return RithmicReplay(rows.values.toList(), exchanges, pages, gap)
}

/** Reconcile against a single, stable, account-specific PnL snapshot. Never mutate the live fill map. */
internal fun RithmicReplay.reconcileHistory(
    account: String, fromMs: Long, untilMs: Long,
    specs: Map<String, RithmicSpec>, orders: Map<String, RithmicOrder>, fees: Map<String, ProductRms>,
    net: Map<String, Long>, known: List<RithmicFill>, stable: Boolean,
): HistoryBatch {
    val raw = mutableListOf<Execution>()
    val closes = mutableListOf<ClosedTrade>()
    val actual = fills.associateBy { it.id }
    val unconfirmed = known.filter { actual[it.id] != it }.mapTo(mutableSetOf()) { it.symbol }
    val groups = fills.groupBy { it.symbol }
    val transport = gap == null
    var reason = gap ?: when {
        !stable -> HistoryGap.POSITION
        unconfirmed.isNotEmpty() -> HistoryGap.MISSING_LEG
        net.any { (key, n) -> n != 0L && key !in groups } -> HistoryGap.POSITION
        else -> null
    }
    for ((contract, group) in groups) {
        val spec = specs[contract]
        if (spec == null || exchanges[contract]?.let { it != spec.exchange } == true) {
            reason = reason ?: HistoryGap.PARTIAL
            continue
        }
        val converted = group.mapNotNull { f ->
            val price = spec.scale.units(f.price)?.takeIf { it > 0 } ?: return@mapNotNull null
            if (f.quantity !in 1L..Long.MAX_VALUE / 100) return@mapNotNull null
            Execution(f.id, contract, f.side, f.quantity * 100, price, f.timeMs, f.basketId)
        }
        raw.addAll(converted.filter { it.timeMs in fromMs until untilMs })
        if (group.size != converted.size) { reason = reason ?: HistoryGap.PARTIAL; continue }
        if (!transport || !stable || contract in unconfirmed) continue
        // Server net minus every signed fill in the replay is the position at its start.
        // A non-flat start would need an older entry. No FIFO pairing is safe in that case.
        val end = net[contract] ?: 0L
        val signed = runCatching { group.fold(0L) { n, f -> checkedAdd(n, if (f.side == Side.BUY) f.quantity else -f.quantity) } }.getOrNull()
        if (signed != end) { reason = reason ?: HistoryGap.POSITION; continue }
        if (group.groupBy { it.timeMs }.values.any { same -> same.any { it.side != same.first().side } }) {
            reason = reason ?: HistoryGap.CONFLICT
            continue
        }
        val commission = fees[rmsRoot(spec.productCode, contract)]?.commissionMicros
        val matched = runCatching {
            pairFills(group, orders.filterValues { it.accountId == account && it.symbol == contract },
                spec, commission, "$account:$contract", end)
        }.getOrNull()
        if (matched == null) { reason = reason ?: HistoryGap.PARTIAL; continue }
        closes.addAll(matched.filter { it.closedAtMs in fromMs until untilMs })
    }
    return HistoryBatch(fromMs, untilMs, closes.sortedBy { it.closedAtMs }, raw.sortedBy { it.timeMs },
        pagesComplete = transport, gap = reason, pages = pages)
}

internal data class ReplayTarget(
    val generation: Long, val order: RithmicPlant, val ticker: RithmicPlant?,
    val fcm: String, val ib: String, val net: Map<String, Long>,
)

internal data class ReplayState(
    val orders: Map<String, RithmicOrder>, val fees: Map<String, ProductRms>,
    val known: List<RithmicFill>, val stable: Boolean,
)
