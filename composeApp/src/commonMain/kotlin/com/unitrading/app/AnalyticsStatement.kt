package com.unitrading.app

import com.unitrading.broker.*
import kotlin.time.Clock
import kotlin.time.Instant

internal const val STATEMENT_HEADER = "broker,login,account,currency,symbol,closeId,side,qty," +
    "entryOrder,entryFill,entryQty,entryTime,entryPrice,exitOrder,exitFill,exitQty,exitTime,exitPrice,fees,net"
internal const val STATEMENT_SAMPLE = STATEMENT_HEADER + "\n" +
    "TDV,tradovate-demo-42,SIM-A,USD,MNQH7,pair-81,BUY,1,100,201,1,2026-12-15T15:00:00Z,21000.00," +
    "101,202,1,2026-12-15T15:05:00Z,21001.00,1.24,0.76"

internal enum class StatementStatus { ADD, CORRECTION, DUPLICATE, CONFLICT }
internal data class StatementRow(val line: Int, val status: StatementStatus, val reason: String, val trade: ClosedTrade? = null)
internal data class StatementPreview(val rows: List<StatementRow>) {
    val additions = rows.filter { it.status == StatementStatus.ADD }.mapNotNull { it.trade }
    fun count(status: StatementStatus) = rows.count { it.status == status }
}

// Scoped to a single login and account. A broker can assign a different close ID to a statement pair.
private data class StatementPair(val symbol: String, val a: String, val b: String)
private fun ClosedTrade.statementPair(): StatementPair? {
    val e = evidence ?: return null
    val a = e.first.id
    val b = e.second.id
    if (a.isBlank() || b.isBlank() || a == b || e.first.symbol != symbol || e.second.symbol != symbol) return null
    return StatementPair(symbol, minOf(a, b), maxOf(a, b))
}

internal fun sameStatementPair(a: ClosedTrade, b: ClosedTrade): Boolean =
    a.statementPair()?.let { it == b.statementPair() } == true

/** One physical line per record. A broken quote rejects the document so a continuation cannot become a trade. */
private fun csvColumns(line: String): List<String> {
    var i = 0
    val fields = mutableListOf<String>()
    while (true) {
        require(fields.size < 20)
        if (line.getOrNull(i) == '"') {
            i++
            val value = StringBuilder()
            while (true) {
                require(i < line.length)
                val c = line[i++]
                if (c != '"') value.append(c)
                else if (line.getOrNull(i) == '"') { value.append('"'); i++ }
                else break
            }
            require(i == line.length || line[i] == ',')
            fields += value.toString()
        } else {
            val end = line.indexOf(',', i).takeIf { it >= 0 } ?: line.length
            val value = line.substring(i, end)
            require('"' !in value)
            fields += value
            i = end
        }
        if (i == line.length) return fields
        i++
    }
}

private fun statementTrade(fields: List<String>, account: LedgerAccount, currency: String,
    instruments: Map<String, Instrument>, nowMs: Long, cutoff: Long): ClosedTrade {
    require(fields.size == 20 && fields.all { value ->
        value.isNotBlank() && value.length <= 180 && value == value.trim() && value.none { it.isISOControl() }
    }) { "必须提供 20 个完整字段，不能含首尾空格或控制字符" }
    val channel = when (account.broker.environment) {
        BrokerEnvironment.LIVE, BrokerEnvironment.REMOTE_DEMO -> "TDV"
        BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_LIVE -> "RITHMIC"
        else -> throw IllegalArgumentException("此通道不支持导入")
    }
    require(fields[0] == channel && fields[1] == account.broker.id && fields[2] == account.accountId) { "交易商、登录标识或子账户与当前选择不符" }
    val symbol = fields[4]
    val spec = instruments[symbol]
    require(spec != null && spec.symbol == symbol && !spec.isContinuous && spec.tickSize > 0 && spec.tickValueMicrosPerLot > 0) {
        "缺少完整交易合约或有效合约规格"
    }
    require(fields[3] == currency && spec.currency == currency) { "账户、合约与对账单币种必须一致" }
    require(listOf(5, 8, 9, 13, 14).none { fields[it].lowercase() in listOf("—", "-", "?", "0", "null", "na", "n/a") }) {
        "订单号、成交号或平仓记录号缺失"
    }
    val side = when (fields[6]) {
        "BUY" -> Side.BUY
        "SELL" -> Side.SELL
        else -> throw IllegalArgumentException("开仓方向须为 BUY 或 SELL")
    }
    fun quantity(index: Int): Long {
        val lots = parseFixed(fields[index], 2)
        require(lots != null && lots > 0 && spec.lotStepHundredths > 0 && lots % spec.lotStepHundredths == 0L &&
            (!spec.isFutures && spec.quantityDecimals != 0 || lots % 100L == 0L)) { "成交量或配对量不符合合约单位" }
        return lots
    }
    val qty = quantity(7)
    fun leg(index: Int, action: Side): Execution {
        val order = fields[index]
        val fill = fields[index + 1]
        if (channel == "TDV") {
            require(listOf(order, fill).all { id -> id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true }) {
                "TDV 订单号和成交号须为原始正整数"
            }
        }
        val fullSize = quantity(index + 2)
        require(fullSize >= qty) { "配对量超过原始成交量" }
        val instant = try { Instant.parse(fields[index + 3]) } catch (_: IllegalArgumentException) { null }
        require(instant != null && instant.nanosecondsOfSecond % 1_000_000 == 0 && instant.toEpochMilliseconds() in 1..nowMs) {
            "时间须含时区，最多保留 3 位小数，且不能晚于当前时间"
        }
        val price = spec.parsePrice(fields[index + 4])
        require(price != null && price > 0 && price % spec.tickSize == 0L) { "价格不符合合约最小跳动" }
        return Execution(fill, symbol, action, fullSize, price, instant.toEpochMilliseconds(), order)
    }
    val first = leg(8, side)
    val second = leg(13, if (side == Side.BUY) Side.SELL else Side.BUY)
    require(first.id != second.id && first.orderId != second.orderId) { "开平两端须有不同的订单号和成交号" }
    require(first.timeMs <= second.timeMs) { "平仓早于开仓" }
    require(second.timeMs >= cutoff) { "平仓时间已超出本机缓存的 6 个月保留期，无法导入" }
    val fee = parseFixed(fields[18], 6)
    val net = parseFixed(fields[19], 6)
    require(fee != null && fee >= 0 && net != null) { "须提供非负手续费和净盈亏，最多 6 位小数" }
    val gross = grossPnl(spec, side, qty, first.price, second.price)
    require(checkedAdd(gross, -fee) == net) { "按合约、配对量和费用计算的净盈亏与对账单不符" }
    return ClosedTrade(fields[5], "", symbol, side, qty, first.price, second.price, first.timeMs, second.timeMs, net,
        "对账单导入", gross, fee, evidence = TradeEvidence(first, second, TradeMatch.STATEMENT))
}

private typealias StatementFill = Pair<String, String>
private fun Execution.identity(): StatementFill = symbol to id
private fun ClosedTrade.legs(): List<Execution> = evidence?.let { listOf(it.first, it.second) }.orEmpty()

/**
 * This preview cannot modify positions, submit orders, certify date coverage or replace a cached trade.
 * Both lists must be the complete set for the selected login and account, before date and symbol filters.
 */
internal fun previewStatement(
    text: String, account: LedgerAccount, currency: String, instruments: Map<String, Instrument>,
    existing: List<ClosedTrade>, executions: List<Execution> = emptyList(), nowMs: Long = Clock.System.now().toEpochMilliseconds(),
): StatementPreview {
    fun reject(line: Int, reason: String) = StatementPreview(listOf(StatementRow(line, StatementStatus.CONFLICT, reason)))
    if (text.length > 2_000_000) return reject(1, "文件过大，请分批预览")
    val cutoff = analyticsCutoffMs(nowMs)
    val rows = mutableListOf<StatementRow>()
    for ((index, line) in text.removePrefix("\uFEFF").lineSequence().withIndex()) {
        if (index > 5000) return reject(index + 1, "每批最多 5000 行数据")
        if (index > 0 && line.isBlank()) continue
        val cells = try { csvColumns(line) } catch (_: IllegalArgumentException) {
            return reject(index + 1, "CSV 引号或列数有误，不支持跨行字段")
        }
        if (index == 0) {
            if (cells != STATEMENT_HEADER.split(',')) return reject(1, "请使用标准 CSV 表头及列顺序")
            continue
        }
        rows += try {
            StatementRow(index + 1, StatementStatus.ADD, "新增", statementTrade(cells, account, currency, instruments, nowMs, cutoff))
        } catch (e: IllegalArgumentException) {
            StatementRow(index + 1, StatementStatus.CONFLICT, e.message ?: "格式或数值无效")
        }
    }
    if (rows.isEmpty()) return reject(1, "没有可预览的数据行")

    val byId = mutableMapOf<String, StatementPair?>()
    val conflictingIds = mutableSetOf<String>()
    val byFill = mutableMapOf<StatementFill, Execution>()
    val conflicts = mutableSetOf<StatementFill>()
    val orderSides = mutableMapOf<OrderKey, Side>()
    val conflictingOrders = mutableSetOf<OrderKey>()
    val allocated = mutableMapOf<StatementFill, Long>()
    val existingPairs = existing.groupBy { it.statementPair() }.filterKeys { it != null }
    val oldCloses = existing.filter { it.evidence == null }.map { it.symbol to it.closedAtMs }.toSet()
    fun register(fill: Execution) {
        val key = fill.identity()
        val order = OrderKey(fill.symbol, fill.orderId)
        if (fill.sideKnown && orderSides.getOrPut(order) { fill.side } != fill.side) conflictingOrders += order
        // A normalized statement omits broker session metadata. Never erase it from a broker execution.
        val value = fill.copy(tradingDay = null)
        if (byFill.getOrPut(key) { value } != value) conflicts += key
    }
    fun allocate(trade: ClosedTrade) {
        for (leg in trade.legs()) {
            val key = leg.identity()
            val left = leg.lotsHundredths - (allocated[key] ?: 0L)
            if (trade.lotsHundredths !in 1L..left) conflicts += key
            else allocated[key] = (allocated[key] ?: 0L) + trade.lotsHundredths
        }
    }
    executions.forEach(::register)
    val incoming = rows.mapNotNull { it.trade }
    for (trade in existing + incoming) {
        val identity = trade.statementPair()
        if (trade.id in byId && byId[trade.id] != identity) conflictingIds += trade.id
        byId[trade.id] = identity
        trade.legs().forEach(::register)
    }

    // Reserve capacity for the whole batch before accepting any row. Reordering the CSV cannot
    // turn an over-allocated split into a successful first row and a failed second row.
    existing.forEach(::allocate)
    val inconsistent = mutableSetOf<StatementPair>()
    for ((pair, copies) in incoming.groupBy { checkNotNull(it.statementPair()) }) {
        val first = copies.first()
        if (copies.any { it.copy(id = first.id) != first }) inconsistent += pair
        else if (pair !in existingPairs && copies.any { it.id !in conflictingIds }) allocate(first)
    }
    val seen = mutableSetOf<StatementPair>()
    return StatementPreview(rows.map { row ->
        val trade = row.trade ?: return@map row
        val key = checkNotNull(trade.statementPair())
        val prior = existingPairs[key].orEmpty()
        val old = prior.singleOrNull()
        fun conflict(reason: String) = row.copy(status = StatementStatus.CONFLICT, reason = reason)
        when {
            trade.id in conflictingIds -> conflict("相同平仓记录号对应不同成交")
            key in inconsistent -> conflict("文件内同一成交对存在不同数据")
            trade.legs().any { OrderKey(it.symbol, it.orderId) in conflictingOrders } -> conflict("同一订单的买卖方向不一致")
            trade.legs().any { it.identity() in conflicts } -> conflict("成交资料冲突或累计配对量超过原始成交量")
            prior.size > 1 -> conflict("同一成交对已关联多笔平仓")
            old == null && (trade.symbol to trade.closedAtMs) in oldCloses -> conflict("同合约同一时刻有缺少成交号的旧记录，无法排除重复")
            old != null && (old.lotsHundredths != trade.lotsHundredths || !old.directionKnown || old.side != trade.side) ->
                conflict("已有关联的数量或方向不同")
            old != null && (old.feesMicros != trade.feesMicros || old.netPnlMicros != trade.netPnlMicros) ->
                row.copy(status = StatementStatus.CORRECTION, reason = "费用或净盈亏有变化，保留原记录待核对")
            old != null || !seen.add(key) -> row.copy(status = StatementStatus.DUPLICATE, reason = "已有相同成交对")
            else -> row
        }
    })
}
