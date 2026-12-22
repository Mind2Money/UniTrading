package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.serialization.json.JsonObject

/**
 * Movement since the last complete snapshot. A fill can reduce the working quantity
 * before the position arrives, or the position can arrive first. Neither half alone
 * proves that space has been released. No clock or request clears an unexplained gap.
 * All accesses are under the broker's account mutex.
 */
internal class ExposureChanges {
    private val unmatched = mutableMapOf<Pair<Long, Long>, Long>()
    private val completed = mutableMapOf<Long, Pair<Long, Long>>()
    // A smaller streamed version can precede its replace acknowledgement.
    // Keep the reference unknown until a matching acknowledgement or terminal status.
    private val shrinking = mutableMapOf<Long,Long>()
    private var uncertain = false

    fun reset() { unmatched.clear(); completed.clear(); shrinking.clear(); uncertain = false }
    fun unverified() { uncertain = true }

    fun record(book: EntityBook, type: String?, old: JsonObject?, next: JsonObject?, priorVersion: JsonObject? = null) {
        if (old == next || uncertain) return
        if (type == "order") {
            if (next == null && old != null && activeOrder(old)) return unverified()
            next?.long("id")?.let { id ->
                if (next.str("ordStatus") in terminalStatuses ||
                    (next.str("ordStatus") == "Working" && next.long("orderVersionId") == shrinking[id]))
                    shrinking.remove(id)
            }
            if (next != null && next.str("ordStatus") in setOf("Filled", "Completed")) {
                val id = next.long("id") ?: return unverified()
                val account = next.long("accountId") ?: return unverified()
                val contract = next.long("contractId") ?: return unverified()
                if (completed.size >= 512) return unverified()
                completed[id] = account to contract
                reconcile(book, id)
            }
            return
        }
        if (type == "orderVersion") {
            val id = (next ?: old)?.long("orderId") ?: return unverified()
            val latest = book.orderVersion(id)
            if (priorVersion != null && priorVersion != latest &&
                book.item("order", id)?.let(::activeOrder) == true &&
                (latest?.long("orderQty") ?: 0) < (priorVersion.long("orderQty") ?: 0)) {
                if (shrinking.size >= 512) return unverified()
                shrinking[id] = latest?.long("id") ?: -1
            }
            reconcile(book,id)
            return
        }
        if (type != "fill" && type != "position") return
        fun accountDelta(row: JsonObject, factor: Long) {
            val order = if (type == "fill") book.item("order", row.long("orderId") ?: return unverified()) else null
            if (type == "fill" && order == null) return unverified()
            val account = order?.long("accountId") ?: row.long("accountId") ?: return unverified()
            val contract = row.long("contractId") ?: return unverified()
            if (order != null && (order.long("contractId") != contract ||
                    row.long("accountId")?.let { it != account } == true)) return unverified()
            val units = if (type == "position") {
                row.long("netPos")?.takeIf { it in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE } ?: return unverified()
            } else {
                if (row.bool("active") == false) return
                val q = row.long("qty")?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return unverified()
                if (row.str("action")?.let { it != order?.str("action") } == true) return unverified()
                when (order?.str("action")) {
                    "Buy" -> -q
                    "Sell" -> q
                    else -> return unverified()
                }
            }
            val key = account to contract
            val delta = (unmatched[key] ?: 0) + factor * units
            if (delta == 0L) unmatched.remove(key) else unmatched[key] = delta
            if (unmatched.size > 1024) unverified()
        }
        if (old != null) accountDelta(old, -1)
        if (next != null) accountDelta(next, 1)
        if (type == "fill") next?.long("orderId")?.let { reconcile(book, it) }
    }

    private fun reconcile(book: EntityBook, id: Long) {
        if (id !in completed) return
        val qty = book.orderVersion(id)?.long("orderQty") ?: return
        val fills = book.list("fill").filter { it.long("orderId") == id && it.bool("active") != false }
        if (qty > 0 && fills.sumOf { it.long("qty") ?: 0 } == qty) completed.remove(id)
    }

    fun awaitingChange(orders: List<PendingOrder>) =
        shrinking.isNotEmpty() && orders.any { it.id.toLongOrNull() in shrinking }

    fun accountSettled(account: Long, orders: List<PendingOrder>) = !uncertain &&
        unmatched.keys.none { it.first == account } && completed.values.none { it.first == account } &&
        !awaitingChange(orders)

    fun settled(account: Long, contract: Long): Boolean {
        val key = account to contract
        return !uncertain && key !in unmatched && key !in completed.values
    }
}

internal val terminalStatuses = setOf("Canceled", "Cancelled", "Expired", "Rejected", "Filled", "Completed")

private fun unavailable(state: RuleState): CapacityReference = CapacityReference(state.name, when (state) {
    RuleState.LOADING -> "正在读取规则或风险参数"
    RuleState.EMPTY -> "没有持仓限制记录"
    RuleState.MISSING -> "缺少账户或方向限制"
    RuleState.INACTIVE -> "持仓限制未启用"
    RuleState.INVALID -> "规则冲突或归属无效"
    RuleState.UNSUPPORTED -> "规则的单位、权重或时段待核实"
    RuleState.DENIED -> "当前无权读取该配置"
    RuleState.UNAUTHORIZED -> "配置访问未获确认（401）"
    RuleState.FORBIDDEN -> "配置访问被拒，原因未确认（403）"
    RuleState.PENALTY -> "配置读取受时间惩罚"
    RuleState.CAPTCHA -> "配置读取需要验证"
    RuleState.THROTTLED -> "配置读取受限（429）"
    RuleState.LOCKED -> "配置读取已锁定（423）"
    RuleState.TIMEOUT -> "配置读取超时"
    RuleState.SERVER -> "配置服务暂不可用"
    RuleState.COOLDOWN -> "配置读取等待中"
    else -> "暂时无法确认规则"
}, explicitDenial = state == RuleState.DENIED)

/**
 * Scenario only: integer exchange contracts on the same execution month, with
 * all plain same-side entries hypothetically filled. Never convert a product or
 * portfolio aggregate, a spread, or a fungible weighting to tradeable lots.
 */
internal fun ruleSpace(config: RiskConfiguration, rules: List<PositionRule>, contract: Long,
    input: OrderRequest, snapshot: AccountSnapshot?, settled: Boolean, book: EntityBook): CapacityReference {
    fun unknown(reason: String) = CapacityReference("UNVERIFIED", reason)
    if (config.historical) return unknown("历史配置待核实")
    if (!config.valid) return unavailable(config.state)
    if (rules.isEmpty()) return unavailable(RuleState.MISSING)
    val parameters = rules.map { config.parameters[it.id] }
    val reads = parameters.filterNotNull()
    val unresolved = reads.map { it.state }.filter { it != RuleState.EMPTY && it != RuleState.AVAILABLE }
    unresolved.firstOrNull { it != RuleState.DENIED }?.let { return unavailable(it) }
    if (parameters.any { it == null }) return unavailable(RuleState.LOADING)
    if (RuleState.DENIED in unresolved) return unavailable(RuleState.DENIED)
    if (!settled || snapshot?.holdingsComplete != true) return unknown("持仓、成交或指令尚待核实")
    val buy = input.side == Side.BUY
    val limits = mutableListOf<Long>()
    for (r in rules) {
        if (!r.active || r.unsupported || r.timePeriod != null || r.scope.exchange != null ||
            r.scope.contract?.let { it != contract } == true) return unknown("规则范围、时段或单位待核实")
        val limit = if (buy) r.longLimit else r.shortLimit
        if (r.totalBy != "Contract") {
            val level = if (r.totalBy == "Product") "品种" else if (r.totalBy == "Overall") "账户" else "汇总"
            return unknown("$level 规则原值 ${limit ?: "未知"}，跨合约单位待核实")
        }
        if (r.exposedLimit != null || r.fungibleExposedLimit != null) return unknown("组合敞口单位待核实")
        if (limit != null) limits += limit
    }
    val limit = limits.minOrNull() ?: return unavailable(RuleState.MISSING)
    if (reads.any { p -> p.values.any { it.unsupported || it.scope.exchange != null || it.fungibleOpening != null || it.fungibleClosing != null } })
        return unavailable(RuleState.UNSUPPORTED)
    if (snapshot.accountId != config.owner.account.toString()) return unknown("账户归属待核实")
    val positions = snapshot.positions.filter { it.symbol == input.symbol }
    if (positions.size > 1) return unknown("存在多条净仓，待核实")
    val position = positions.singleOrNull()
    if (position != null && position.side != input.side) {
        return unknown(when {
            input.lotsHundredths > position.lotsHundredths -> "反手包含减仓和开仓，需另行确认"
            input.lotsHundredths > 0 -> "当前为减仓方向，不使用开仓余量"
            else -> "对向持仓涉及减仓或反手，需另行确认"
        })
    }
    val held = position?.lotsHundredths ?: 0L
    if (held < 0 || held % 100 != 0L) return unknown("持仓单位待核实")
    var left = (limit - held / 100).coerceAtLeast(0)
    val orders = snapshot.orders.filter { it.request.symbol == input.symbol }
    // The UI projection omits orders with incomplete or unrecognized fields.
    // Their absence cannot establish that a previous reservation has gone away.
    val raw = book.list("order").filter { it.long("accountId") == config.owner.account &&
        it.long("contractId") == contract && it.str("ordStatus") !in terminalStatuses }
    if (raw.size != orders.size || raw.any { it.str("ordStatus") != "Working" })
        return unknown("订单状态或剩余数量待核实")
    for (order in orders) {
        val row = order.id.toLongOrNull()?.let { book.item("order", it) }
        if (row?.str("ordStatus") != "Working" || row.long("contractId") != contract ||
            row.str("action") != (if (buy) "Buy" else "Sell") || order.request.side != input.side ||
            order.role != OrderRole.ENTRY || order.reduceOnly || order.ocoGroup != null ||
            order.stopLossOrderId != null || order.takeProfitOrderId != null ||
            row.long("orderVersionId")?.let { it != order.version } == true ||
            row.long("cumQty")?.let { it != order.filledLotsHundredths / 100 } == true ||
            row.long("leavesQty")?.let { it != (order.request.lotsHundredths - order.filledLotsHundredths) / 100 } == true ||
            row.keys.any { it in setOf("ocoId", "parentId", "linkedId", "orderStrategyId", "oso1Id", "oso2Id", "parentOrderId") } ||
            book.list("orderStrategyLink").any { it.long("orderId")?.toString() == order.id })
            return unknown("保护单、关联委托或在途变更占用待核实")
        val version = book.orderVersion(order.id.toLong()) ?: return unknown("订单版本待核实")
        val native = version.long("orderQty")?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
        if (native == null || native * 100 != order.request.lotsHundredths ||
            version.bool("reduceOnly") == true || row.bool("reduceOnly") == true ||
            version.long("id") != order.version)
            return unknown("订单版本或减仓标记待核实")
        val qty = order.request.lotsHundredths
        val done = order.filledLotsHundredths
        if (qty <= 0L || done !in 0 until qty || qty % 100 != 0L || done % 100 != 0L)
            return unknown("挂单剩余量待核实")
        left = (left - (qty - done) / 100).coerceAtLeast(0)
    }
    val scenario = if (orders.isEmpty()) "" else " · 假设同向挂单全成"
    return CapacityReference("CONTRACT", "单合约方向规则参考余量 $left（原生数量）$scenario · 非可下单上限", left)
}
