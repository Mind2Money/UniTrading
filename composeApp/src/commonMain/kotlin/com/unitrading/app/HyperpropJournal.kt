package com.unitrading.app

import com.unitrading.broker.*
import io.ktor.http.encodeURLQueryComponent
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Explicit user-facing date boundaries; none is asserted to be the firm's official reset. */
internal enum class HyperpropJournalDay(val label: String) {
    NEW_YORK_SESSION("美东 18:00 换日"), NEW_YORK_DATE("美东自然日"), LOCAL_DATE("本机自然日"),
}

internal fun hyperpropJournalDayStart(nowMs: Long, day: HyperpropJournalDay): Long {
    val zone = if (day == HyperpropJournalDay.LOCAL_DATE) TimeZone.currentSystemDefault() else TimeZone.of("America/New_York")
    val local = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(zone)
    val hour = if (day == HyperpropJournalDay.NEW_YORK_SESSION) 18 else 0
    val date = if (local.hour < hour) local.date.minus(1, DateTimeUnit.DAY) else local.date
    return LocalDateTime(date.year, date.monthNumber, date.dayOfMonth, hour, 0).toInstant(zone).toEpochMilliseconds()
}

internal data class HyperpropJournalOrder(
    val id: String, val contract: String, val side: String, val kind: String,
    val status: String, val quantity: String, val filled: String?, val price: String?,
    val timeMs: Long?, val reason: String?,
)

internal data class HyperpropJournalState(
    val loading: Boolean = false, val loaded: Boolean = false, val orders: List<HyperpropJournalOrder> = emptyList(),
    val trades: List<ClosedTrade> = emptyList(), val tradesLoaded: Boolean = false, val complete: Boolean = false,
    val message: String? = null, val fromMs: Long? = null,
)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun instant(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
private fun responseData(root: JsonObject): JsonObject {
    require((root["success"] as? JsonPrimitive)?.booleanOrNull == true) { "日志读取失败" }
    return root["data"] as? JsonObject ?: error("日志数据不可用")
}

internal data class HyperpropOrdersPage(val rows: List<HyperpropJournalOrder>, val next: String?)

internal fun hyperpropOrdersPage(response: JsonObject, accountId: String): HyperpropOrdersPage {
    val data = responseData(response)
    val rows = data["orders"] as? JsonArray ?: error("订单列表不可用")
    val hasMore = (data["hasMore"] as? JsonPrimitive)?.booleanOrNull ?: error("订单分页状态不可用")
    val next = data.text("nextCursor")?.takeUnless { it == "null" || it.isBlank() }
    require(hasMore == (next != null)) { "订单分页游标不完整" }
    val records = rows.map { item ->
        val row = item as? JsonObject ?: error("订单记录格式错误")
        require(row.text("account_id") == accountId) { "订单账户不匹配" }
        val id = row.text("id")?.takeIf { it.isNotBlank() } ?: error("订单编号缺失")
        HyperpropJournalOrder(id, row.text("contract") ?: "—", row.text("side") ?: "—", row.text("order_type") ?: "—",
            row.text("status") ?: "—", row.text("quantity") ?: "—", row.text("filled_quantity"),
            row.text("filled_price") ?: row.text("limit_price") ?: row.text("stop_price"),
            listOfNotNull(instant(row.text("processed_at")), instant(row.text("filled_at")), instant(row.text("updated_at"))).maxOrNull(),
            row.text("reject_reason") ?: row.text("reason"))
    }
    return HyperpropOrdersPage(records, next)
}

internal fun hyperpropClosedTrades(response: JsonObject, accountId: String, specs: List<Instrument>): List<ClosedTrade> {
    val data = responseData(response)
    val rows = data["trades"] as? JsonArray ?: error("平仓记录不可用")
    val total = data.text("total")?.toLongOrNull()
    require(total == null || total <= rows.size) { "平仓记录未完整返回" }
    return rows.map { item ->
        val row = item as? JsonObject ?: error("平仓记录格式错误")
        require(row.text("account_id") == accountId) { "平仓账户不匹配" }
        val contract = row.text("contract") ?: error("平仓合约缺失")
        val root = Regex("([A-Z]{1,8})[FGHJKMNQUVXZ][0-9]{1,2}").matchEntire(contract)?.groupValues?.get(1)
        val spec = specs.firstOrNull { it.symbol == contract || it.executionSymbol == contract }
            ?: specs.firstOrNull { root != null && it.symbol.removePrefix("@") == root } ?: error("平仓合约规格不可用")
        val quantity = row.text("quantity")?.toLongOrNull()?.takeIf { it in 1..1_000_000 } ?: error("平仓数量不可用")
        val entry = row.text("entry_price")?.let { parseFixed(it, spec.priceDecimals) } ?: error("入场价不可用")
        val exit = row.text("exit_price")?.let { parseFixed(it, spec.priceDecimals) } ?: error("平仓价不可用")
        val gross = (row.text("gross_pnl") ?: row.text("pnl"))?.let { parseFixed(it, 6) }
        val fees = listOf("fee", "commission", "liquidation_fee").map { row.text(it)?.let { text -> parseFixed(text, 6) } }
        val totalFees = if (fees.all { it != null && it >= 0 }) runCatching { fees.filterNotNull().fold(0L, ::checkedAdd) }.getOrNull() else null
        val net = if (gross != null && totalFees != null) runCatching { checkedAdd(gross, -totalFees) }.getOrNull() else null
        val id = row.text("id") ?: error("平仓记录缺少编号")
        ClosedTrade(id, row.text("position_group") ?: id, contract,
            when (row.text("side")) { "long" -> Side.BUY; "short" -> Side.SELL; else -> error("平仓方向不可用") },
            quantity * 100, entry, exit, instant(row.text("entry_time")) ?: error("入场时间不可用"),
            instant(row.text("exit_time")) ?: error("平仓时间不可用"), net, "Hyperprop", gross, totalFees)
    }.sortedBy { it.closedAtMs }
}

/** Fully paginate the documented keyset API; cap runaway responses and never claim an incomplete list is complete. */
internal suspend fun HyperpropPersonalSession.readJournal(accountId: String, fromMs: Long, specs: List<Instrument>): HyperpropJournalState {
    require(check.accounts.any { it.id == accountId }) { "账户未授权" }
    val id = accountId.encodeURLQueryComponent()
    val records = linkedMapOf<String, HyperpropJournalOrder>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    var complete = false
    for (pageNumber in 0 until 30) {
        val suffix = cursor?.let { "&cursor=${it.encodeURLQueryComponent()}" }.orEmpty()
        val page = hyperpropOrdersPage(read("/platform/v1/user/trading/orders?accountId=$id&limit=1000$suffix"), accountId)
        page.rows.forEach { records[it.id] = it }
        val next = page.next
        if (next == null) { complete = true; break }
        require(seen.add(next)) { "订单分页重复" }
        cursor = next
    }
    var tradeError = false
    val trades = try {
        hyperpropClosedTrades(read("/platform/v1/user/trading/trades?accountId=$id&since=${Instant.fromEpochMilliseconds(fromMs).toString().encodeURLQueryComponent()}"), accountId, specs)
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { tradeError = true; emptyList() }
    val orders = records.values.filter { it.timeMs == null || it.timeMs >= fromMs }.sortedByDescending { it.timeMs ?: 0L }
    return HyperpropJournalState(loaded = true, orders = orders, trades = trades, tradesLoaded = !tradeError, complete = complete,
        message = listOfNotNull(if (!complete) "订单历史页数过多，当前列表可能不完整，请在 Hyperprop 核对。" else null,
            if (tradeError) "平仓记录读取失败或合约规格不完整，请在 Hyperprop 核对。" else null).joinToString(" ").ifEmpty { null }, fromMs = fromMs)
}
