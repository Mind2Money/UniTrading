package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.Execution
import com.unitrading.broker.OrderRole
import com.unitrading.broker.Side
import java.math.RoundingMode

/** Group only on evidence in the local journal. A fill can serve several followers,
 * and one submission can aggregate several leader executions. Never duplicate it. */
internal data class HistorySource(
    val group: String?, val leader: CopyAccount?, val delivery: String?, val fills: List<String>,
    val disambiguate: Boolean = false, val sourceTime: Long? = null,
    val localAccount: CopyAccount? = null, val localId: String? = null, val unlinked: CopyEvent? = null,
)

private fun String.deliveryKey() = copyDelivery(this) ?: this

private fun CopyEvent.source(): HistorySource {
    val ids = (sources + listOfNotNull(masterFill)).filter(String::isNotBlank).distinct().sorted()
    val result = HistorySource(group, leader, symbol?.deliveryKey(), ids)
    if (ids.isNotEmpty() && action != CopyOperation.REPAIR) return result
    val id = receipt?.orderId?.takeIf(String::isNotBlank)
    return result.copy(localAccount = account, localId = id, unlinked = if (id == null) this else null)
}

internal data class HistoryLeg(val account: CopyAccount?, val order: String?, val events: List<CopyEvent>) {
    // Cumulative is per order, so count the last known total only once, even after reconnect.
    private val receipts = events.mapNotNull { it.receipt }.distinctBy { it.childFill }
    val receipt = receipts.maxByOrNull { it.cumulative }
    val filled = receipt != null && receipt.requested > 0 && receipt.cumulative == receipt.requested
    val price = receipts.averagePrice()
    val drift = receipt?.driftTicks?.takeIf(Double::isFinite)
}

private fun List<CopyReceipt>.averagePrice(): String? {
    if (size < 2) return firstOrNull()?.let { r ->
        // A retained final update without its earlier fills is not an average.
        r.fillPrice?.takeIf { r.quantity == r.cumulative }
    }
    var quantity = 0L
    var amount = java.math.BigDecimal.ZERO
    for (r in this) {
        val count = r.quantity?.takeIf { it > 0 } ?: return null
        val price = r.fillPrice?.replace(",", "")?.toBigDecimalOrNull() ?: return null
        quantity += count
        amount += price * count.toBigDecimal()
    }
    if (quantity != maxOf { it.cumulative }) return null
    return amount.divide(quantity.toBigDecimal(), 8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}

internal data class HistoryOrder(
    val key: HistorySource, val events: List<CopyEvent>, val source: Execution?, val price: String?,
) {
    val id = source?.orderId?.takeIf(String::isNotBlank)
    val display = id ?: key.fills.joinToString(" / ").ifBlank { key.localId ?: "—" }
    val symbol = source?.symbol ?: events.first().symbol ?: "—"
    val time = source?.timeMs?.takeIf { it > 0L } ?: events.first().at
    val side = source?.takeIf { it.sideKnown }?.side
    val operation = events.mapNotNull { it.action }.distinct().singleOrNull()
    val legs = events.groupBy { it.account to it.receipt?.orderId }.map { (pair, rows) ->
        HistoryLeg(pair.first, pair.second, rows)
    }
    val successes = legs.count { it.filled }
    val issue = successes != legs.size
    val latency = legs.filter { it.filled }.mapNotNull { it.receipt?.latencyMs }
        .takeIf { it.isNotEmpty() }?.average()?.toLong()
    fun status(t: CopyWords) = when {
        !issue -> t("全部成交", "Filled")
        legs.all { it.receipt == null } -> t("已跳过", "Skipped")
        else -> t("部分成交", "Partial")
    }
}

internal fun historyOrders(view: CopyView, events: List<CopyEvent>): List<HistoryOrder> {
    val grouped = events.filter { it.receipt != null || it.kind == CopyEventKind.SKIP }.groupBy { it.source() }
    val leaders = grouped.keys.mapNotNull { it.leader }.toSet()
    val executions = view.executions.filterKeys { it in leaders }.mapValues { (_, fills) -> fills.groupBy { it.id } }
    val orders = ArrayList<HistoryOrder>(grouped.size)
    fun addOrder(key: HistorySource, rows: List<CopyEvent>) {
        // The ID in a receipt is an execution ID, not an order ID. Only show order
        // data when the same login, account, dated symbol and execution time agree.
        val id = key.fills.singleOrNull()
        val at = rows.mapNotNull { it.receipt?.masterTime }.distinct().singleOrNull()
        val match = if (id == null || at == null || key.leader == null || key.localAccount != null) null
            else executions[key.leader]?.get(id)?.singleOrNull {
                it.timeMs == at && it.symbol.deliveryKey() == key.delivery
            }
        val price = match?.let { fill ->
            key.leader?.let { view.specs[CopyRouteKey(it, fill.symbol)] }?.formatPrice(fill.price)
        }
        orders.add(HistoryOrder(key, rows, match, price))
    }
    for ((key, rows) in grouped) {
        // Some venues re-use fill IDs. Do not merge two dated executions, or
        // assign an undated skip to either one when the source is ambiguous.
        val times = rows.mapNotNull { it.receipt?.masterTime }.distinct()
        if (times.size <= 1) addOrder(key, rows)
        else for ((at, separate) in rows.groupBy { it.receipt?.masterTime }) {
            addOrder(key.copy(disambiguate = true, sourceTime = at), separate)
        }
    }
    return orders
}

internal data class HistoryPosition(val key: CopyAccount, val symbol: String, val pos: ComparedPosition,
                                    val target: Long?, val issue: Boolean)
internal data class HistoryProtection(val key: CopyAccount, val order: CopyWorkingOrder)
internal data class HistoryBook(val positions: List<HistoryPosition>, val orders: List<HistoryProtection>,
                                val incomplete: Boolean)

internal fun CopyView.historyBook(group: CopyGroup, contracts: List<String>): HistoryBook {
    val positions = mutableListOf<HistoryPosition>()
    val orders = mutableListOf<HistoryProtection>()
    var incomplete = false
    val deliveries = contracts.distinctBy { it.deliveryKey() }
    for (key in group.members()) {
        val book = books[key]
        if (book?.complete != true || accounts.singleOrNull { it.account == key }?.ready != true) {
            incomplete = true
            continue
        }
        if (book.rows.any { it.unresolved }) incomplete = true
        val follower = group.followers.singleOrNull { it.account == key }
        for (symbol in deliveries) {
            val pos = comparedPosition(key, symbol)
            if (pos == null) { incomplete = true; continue }
            if (pos.net == 0L) continue
            val delta = follower?.let { difference(group, it, symbol) }
            val issue = pos.row?.covered != true || !pos.row.inScope || delta?.difference?.let { it != 0L } == true
            positions.add(HistoryPosition(key, pos.row?.symbol ?: symbol, pos,
                if (key == group.master) pos.net else delta?.expected, issue))
        }
        val pending = workingOrders[key].orEmpty().filter {
            it.remaining > 0L && (it.role == OrderRole.STOP_LOSS || it.role == OrderRole.TAKE_PROFIT)
        }
        if (pending.size != book.rows.sumOf { it.protections }) incomplete = true
        pending.forEach { orders.add(HistoryProtection(key, it)) }
    }
    return HistoryBook(positions, orders, incomplete)
}

internal fun Side?.historySide(t: CopyWords) = when (this) {
    Side.BUY -> t("买入", "Buy")
    Side.SELL -> t("卖出", "Sell")
    null -> "—"
}

internal fun CopyEvent.historyStatus(t: CopyWords) = when (kind) {
    CopyEventKind.REVIEW -> t("待核对", "Review")
    CopyEventKind.DISCONNECT -> t("连接中断", "Disconnected")
    CopyEventKind.SKIP -> t("已跳过", "Skipped")
    CopyEventKind.INTENT -> t("已请求", "Requested")
    CopyEventKind.INFO -> t("已记录", "Logged")
    CopyEventKind.FILL -> if (receipt == null || receipt.cumulative == receipt.requested) t("已成交", "Filled")
        else t("部分成交", "Partial")
}

internal fun CopyEvent.historyAction(t: CopyWords) = action?.label(t) ?: when (kind) {
    CopyEventKind.REVIEW -> t("核对账户", "Review")
    CopyEventKind.DISCONNECT -> t("通道断开", "Disconnect")
    CopyEventKind.SKIP -> t("跳过复制", "Skip copy")
    CopyEventKind.INTENT -> t("操作请求", "Request")
    CopyEventKind.INFO -> t("系统记录", "Log")
    CopyEventKind.FILL -> t("成交回报", "Fill")
}

internal data class HistoryRows(
    val orders: List<HistoryOrder> = emptyList(), val positions: List<HistoryPosition> = emptyList(),
    val pending: List<HistoryProtection> = emptyList(), val events: List<CopyEvent> = emptyList(),
    val incomplete: Boolean = false,
) {
    val count get() = orders.size + positions.size + pending.size + events.size
}

internal fun historySelection(tab: Int, orders: List<HistoryOrder>, book: HistoryBook, events: List<CopyEvent>, view: CopyView,
                              query: String, mode: Int, owner: CopyAccount?, linked: HistorySource?, t: CopyWords): HistoryRows {
    val q = query.trim()
    if (owner == null && q.isEmpty() && mode == 0 && linked == null) {
        if (tab == 0) return HistoryRows(orders = orders)
        if (tab == 3) return HistoryRows(events = events)
    }
    fun match(key: CopyAccount?) = owner == null || owner == key
    fun matches(key: CopyAccount, symbol: String) = q.isEmpty() ||
        "${key.broker} ${key.account} ${view.label(key)} $symbol".contains(q, true)
    fun contains(event: CopyEvent) = q.isEmpty() || event.account?.let { view.label(it).contains(q, true) } == true ||
        event.historyAction(t).contains(q, true) || event.historyStatus(t).contains(q, true) || event.matches(q, false)
    return when (tab) {
        0 -> HistoryRows(orders = orders.filter { o ->
            (match(o.key.leader) || o.legs.any { match(it.account) }) &&
                when (mode) { 1 -> o.issue; 2 -> !o.issue; 3 -> o.side == Side.BUY; 4 -> o.side == Side.SELL; else -> true } &&
                (q.isEmpty() || o.display.contains(q, true) || o.symbol.contains(q, true) ||
                    o.key.leader?.let { matches(it, o.symbol) } == true || o.events.any(::contains))
        })
        1 -> HistoryRows(positions = book.positions.filter {
            match(it.key) && (mode != 1 || it.issue) && matches(it.key, it.symbol)
        }, incomplete = book.incomplete)
        2 -> HistoryRows(pending = book.orders.filter {
            match(it.key) && (mode == 0 || it.order.role == if (mode == 1) OrderRole.STOP_LOSS else OrderRole.TAKE_PROFIT) &&
                (matches(it.key, it.order.symbol) || it.order.id.contains(q, true))
        }, incomplete = book.incomplete)
        3 -> HistoryRows(events = events.filter {
            val issue = it.issue || it.receipt?.let { r -> r.requested != r.cumulative } == true
            val matchesOrder = linked == null || linked == (if (linked.disambiguate)
                it.source().copy(disambiguate = true, sourceTime = it.receipt?.masterTime) else it.source())
            match(it.account) && matchesOrder && when (mode) {
                1 -> issue
                2 -> !issue
                3 -> it.kind == CopyEventKind.FILL
                4 -> !it.issue && it.kind != CopyEventKind.FILL
                else -> true
            } && contains(it)
        })
        else -> HistoryRows()
    }
}
