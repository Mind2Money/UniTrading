package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.datetime.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.Instant

internal const val MONTH_CODES = "FGHJKMNQUVXZ"
internal const val DAY_MS_FUTURES = 86_400_000L
internal fun String.isUnified() = endsWith("1!") && length > 2
internal fun Long.dateCode() = Instant.fromEpochMilliseconds(this).toString().take(10).replace("-", "").toLong()

/** Product metadata describes the cycle. A listed serial month need not be a lead month. */
@Serializable
internal data class ProductSpec(val root: String, val id: Long, val exchangeId: Long, val exchange: String,
    val months: String, val tick: Long, val decimals: Int, val multiplier: Long, val delivery: String) {
    val symbol get() = "${root}1!"
    val official get() = "@$root"
    fun adjacent(ym: Int, step: Int): Int {
        var i = (ym / 100) * 12 + ym % 100 - 1
        repeat(12) {
            i += step
            if (MONTH_CODES[i % 12] in months) return i / 12 * 100 + i % 12 + 1
        }
        error("缺少正常交割月份")
    }
}

internal object FuturesProductSpecRegistry {
    private val cycles = buildMap {
        fun group(codes: String, roots: String) = roots.split(" ").forEach { put(it, codes) }
        group("HMUZ", "ES MES NQ MNQ YM MYM RTY M2K ZB ZN ZF ZT UB TN 6E 6J 6B 6A 6C 6S 6M 6N")
        group("GJMQVZ", "GC MGC QO")
        group("HKNUZ", "SI SIL QI HG MHG QC ZC ZW ZO MZC MZW")
        group("FHKNQUX", "ZS MZS")
        group("FHKNQUVZ", "ZM ZL MZM MZL")
        group(MONTH_CODES, "CL MCL NG MNG HO RB")
    }
    private val cash = "ES MES NQ MNQ YM MYM RTY M2K MCL MNG QG QM".split(" ")
    private val physical = "CL NG HO RB GC MGC SI SIL HG ZB ZN ZF ZT UB TN 6E 6J 6B 6A 6C 6S 6M 6N ZC ZW ZO ZS ZM ZL".split(" ")

    fun resolve(product: JsonObject, exchange: String): ProductSpec {
        val root = product.str("name").orEmpty()
        require(root.matches(Regex("[A-Z0-9]{1,16}")) && product.str("productType") == "Futures" &&
            exchange.isNotBlank() && product.str("status") !in listOf("Inactive", "Locked")) { "期货产品或交易所未核实" }
        val raw = product.str("months").orEmpty().trim().uppercase()
        val months = cycles[root] ?: raw.let {
            require(it.length in 1..12 && it.all { code -> code in MONTH_CODES } && it.toSet().size == it.length) {
                "产品目录缺少可核实的正常月份"
            }
            MONTH_CODES.filter { code -> code in it }
        }
        val tick = requireNotNull(product.priceValue("tickSize")?.takeIf { it > 0 })
        val multiplier = requireNotNull(product.priceValue("valuePerPoint")?.takeIf { it > 0 })
        val delivery = when (root) {
            in cash -> "cash"
            in physical -> "physical"
            else -> "broker"
        }
        return ProductSpec(root, product.positive("id"), product.positive("exchangeId"), exchange, months, tick,
            formatFixed(tick, 6).trimEnd('0').substringAfter('.', "").length, multiplier, delivery)
    }
}

private fun JsonObject.positive(key: String) = requireNotNull(long(key)?.takeIf { it > 0 }) { "缺少有效 $key" }

@Serializable
internal data class DatedFuture(val symbol: String, val id: Long, val maturityId: Long, val ym: Int,
    val expiry: Long, val intent: Long? = null) {
    val safeUntil get() = minOf(expiry, intent ?: expiry)
    val referenceDate get() = safeUntil.dateCode()
}

@Serializable
internal data class TradingDay(val day: Long, val open: Long, val close: Long) {
    val stamp get() = dailyBarTimestamp(day)
}
@Serializable
internal data class Comparison(val day: Long, val previous: Long?, val current: Long?)

@Serializable
internal data class ContinuousConfig(
    val product: ProductSpec, val environment: String, val candidates: List<DatedFuture>, val volumes: List<Long>,
    val main: DatedFuture, val previous: DatedFuture?, val verification: TradingDay, val effective: TradingDay?,
    val validUntil: Long, val checkedAt: Long, val comparisons: List<Comparison> = emptyList(),
    val boundary: TradingDay? = null, val reference: Long? = null, val officialClose: Long? = null,
    val mainClose: Long? = null, val offset: Long? = null, val officialVersion: Long = 1, val version: Long = 1,
    val issue: String? = null, val window: List<Long> = emptyList(),
    val boundaryCheck: BoundaryCheck? = null,
    val calendarLastDay: Long = effective?.day ?: verification.day,
    val publishedSessions: Int = if (effective == null) 0 else 3,
) {
    val ready get() = boundary != null && offset != null && reference != null
    val calendarTail get() = effective == null
    val refreshAt get() = effective?.open?.takeIf { it > checkedAt } ?: validUntil
    fun current(time: Long) = time in checkedAt until refreshAt
    fun live(time: Long) = current(time) && effective != null && time in effective.open until effective.close
    fun validCalendar(): Boolean {
        if (verification.open >= verification.close || verification.close > checkedAt || checkedAt >= validUntil ||
            validUntil > candidates.minOf { it.expiry } || calendarLastDay < verification.day) return false
        val next = effective ?: return publishedSessions in 0..3 &&
            validUntil <= checkedAdd(verification.close, MAX_CALENDAR_TAIL_AGE_MS)
        return publishedSessions == 3 && next.day > verification.day && next.day <= calendarLastDay &&
            verification.close <= next.open && next.open < next.close && validUntil <= next.close
    }
    // Without a crossover, only show the confirmed month's own bars from the evidence session.
    // This is a display floor, never an inferred roll date or live session.
    fun cut(frame: Timeframe): Long = (boundary ?: verification).let { if (frame.isDaily) it.stamp else it.open }
    fun executionId(symbol: String, time: Long): Long {
        require(live(time) && symbol == main.symbol && time < main.safeUntil && main.id > 0 &&
            main.symbol != product.official && main in candidates && candidates.count { it.id == main.id } == 1) {
            "主力身份已过期、合约已切换或进入交割限制期"
        }
        return main.id
    }
}

internal typealias DirectoryRead = suspend (String) -> JsonElement
internal typealias DailyRead = suspend (String, Long, Long) -> List<Candle>

internal class MainContractResolver(
    private val read: DirectoryRead,
    private val tailVolume: suspend (String, CompletedSession) -> Long,
    private val raw: SourceCandles? = null,
    private val daily: DailyRead,
) {
    suspend fun resolve(spec: ProductSpec, env: String, now: Long, old: ContinuousConfig?): ContinuousConfig {
        val listed = read("contractMaturity/deps?masterid=${spec.id}").jsonArray.map { it.jsonObject }
        val normal = listed.filter {
            require(it.long("productId") == spec.id) { "月份与产品标识不一致" }
            val ym = it.long("expirationMonth") ?: error("缺少交割年月")
            require(ym in 190001..299912 && ym % 100 in 1..12) { "无效交割年月" }
            MONTH_CODES[ym.toInt() % 100 - 1] in spec.months
        }
        fun expiry(row: JsonObject) = requireNotNull(row.str("expirationDate")?.let(::timestamp)) { "缺少最后交易时间" }
        val active = normal.filter { expiry(it) > now }.sortedBy { it.long("expirationMonth") }.take(3)
        require(active.size == 3) { "不足三个正常未到期月份" }
        val firstYM = active.first().positive("expirationMonth").toInt()
        val priorYM = spec.adjacent(firstYM, -1)
        val prior = normal.singleOrNull { it.long("expirationMonth") == priorYM.toLong() }
        val selected = listOfNotNull(prior) + active
        val ids = selected.map { it.positive("id") }
        require(ids.distinct().size == ids.size) { "月份标识重复" }
        val contracts = read("contract/ldeps?masterids=${ids.joinToString(",")}").jsonArray.map { it.jsonObject }
        fun dated(row: JsonObject, choices: List<JsonObject>): DatedFuture {
            val ym = row.positive("expirationMonth").toInt()
            val id = row.positive("id")
            val code = spec.root + MONTH_CODES[ym % 100 - 1]
            val item = requireNotNull(choices.singleOrNull { it.long("contractMaturityId") == id && it.str("name")?.startsWith(code) == true }) {
                "无法唯一识别实际月份"
            }
            val name = requireNotNull(item.str("name"))
            val suffix = name.removePrefix(code)
            require(suffix.length in listOf(1, 2, 4) && (ym / 100).toString().endsWith(suffix)) { "实际合约与交割年月不一致" }
            val intent = row.str("firstIntentDate")?.let { requireNotNull(timestamp(it)) { "交割风险日期无效" } }
            return DatedFuture(name, item.positive("id"), id, ym, expiry(row), intent)
        }
        val three = active.map { dated(it, contracts) }
        require(three.map { it.id }.distinct().size == 3 && three.zipWithNext().all { (a, b) ->
            spec.adjacent(a.ym, 1) == b.ym && a.expiry < b.expiry }) { "候选月份缺失、重复或顺序异常" }
        val activeIds = three.joinToString(",") { it.maturityId.toString() }
        val path = "tradingSession/ldeps?masterids="
        val calendar = try {
            val rows = read(path + ids.joinToString(",")).jsonArray.map { it.jsonObject }
            require(three.all { contract -> rows.any { it.long("contractMaturityId") == contract.maturityId } }) {
                "候选交易时段不完整"
            }
            rows
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (prior == null) throw e
            read(path + activeIds).jsonArray.map { it.jsonObject }
        }
        val sessions = three.map { contract -> tradingDays(calendar, contract.maturityId) }
        val completed = three.map { completedSession(calendar, it.maturityId, now) }
        val verified = requireNotNull(completed.map { TradingDay(it.day, it.start, it.end) }.distinct().singleOrNull()) {
            "候选交易日不一致"
        }
        val upcoming = sessions.map { days -> days.firstOrNull { it.close > now } }
        val live = upcoming.distinct().singleOrNull()
        val deadline = if (live == null) minOf(completed.minOf { it.validUntil },
            checkedAdd(verified.close, MAX_CALENDAR_TAIL_AGE_MS)) else live.close
        require(now < deadline && now - verified.close <= 7 * DAY_MS_FUTURES) { "交易日历已失效" }
        // Missing or conflicting next sessions require the same fresh evidence for all three.
        val counts = coroutineScope { three.mapIndexed { index, c -> async {
            if (live == null) tailVolume(c.symbol, completed[index].copy(refreshCompletedVolume = true))
            else volume(daily(c.symbol, verified.stamp, minOf(now, verified.stamp + DAY_MS_FUTURES)), verified)
        } }.awaitAll() }
        require(counts.all { it >= 0 }) { "日成交量无效" }
        val maximum = counts.max()
        val winner = requireNotNull(three.singleOrNull { maximum > 0 && counts[three.indexOf(it)] == maximum }) { "成交量并列或无有效交易" }
        require(winner.safeUntil > now && (live == null || winner.safeUntil > live.open)) { "主力进入交割风险期" }
        val previous = if (winner != three.first()) three[three.indexOf(winner) - 1] else prior?.let { row ->
            try { dated(row, contracts) } catch (_: IllegalArgumentException) { null }
        }
        val same = old != null && old.main == winner && old.product == spec && old.environment == env
        if (old != null && old.main.id != winner.id && old.main.expiry > now) {
            require(winner.ym == spec.adjacent(old.main.ym, 1)) { "反向或跨月切换未核实" }
        }
        if (old != null && old.main.id != winner.id && winner.ym <= old.main.ym) error("主力反向切换或身份冲突")
        val publishedOpen = upcoming.filterNotNull().map { it.open }.filter { it > now }.minOrNull()
        val until = minOf(deadline, three.minOf { it.expiry }, winner.safeUntil,
            if (live == null) publishedOpen ?: deadline else deadline)
        val lastDay = sessions.minOf { it.last().day }
        val published = upcoming.count { it != null }
        if (same && old != null && old.boundary != null) return old.copy(candidates = three, volumes = counts,
            verification = verified, effective = live, checkedAt = now, validUntil = until,
            calendarLastDay = lastDay, publishedSessions = published)
        val base = ContinuousConfig(spec, env, three, counts, winner, previous, verified, live, until, now,
            calendarLastDay = lastDay, publishedSessions = published,
            version = (old?.version ?: 0) + 1, officialVersion = if (old == null) 1 else old.officialVersion + if (same) 0 else 1)
        val predecessor = previous ?: try { recoverPrevious(spec, priorYM, ::dated) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        val calendarRead: DirectoryRead = { request ->
            if (predecessor != null && request == path + predecessor.maturityId && calendar.any {
                    it.long("contractMaturityId") == predecessor.maturityId }) JsonArray(calendar)
            else read(request)
        }
        val resolved = LatestRollBoundary(calendarRead, daily, raw).resolve(base.copy(previous = predecessor), sessions, now)
        return if (same && old != null && resolved.boundary == null && old.verification == verified)
            resolved.copy(version = old.version) else resolved
    }

    private suspend fun recoverPrevious(spec: ProductSpec, ym: Int, dated: (JsonObject, List<JsonObject>) -> DatedFuture): DatedFuture {
        // Only the expected predecessor. The name is a lookup hint, never evidence of a decade.
        val name = spec.root + MONTH_CODES[ym % 100 - 1] + (ym / 100 % 10)
        val c = read("contract/find?name=$name").jsonObject
        val m = read("contractMaturity/item?id=${c.positive("contractMaturityId")}").jsonObject
        require(m.long("productId") == spec.id && m.long("expirationMonth") == ym.toLong())
        return dated(m, listOf(c))
    }
}

internal fun tradingDays(rows: List<JsonObject>, id: Long): List<TradingDay> {
    val days = rows.filter { it.long("contractMaturityId") == id }.map {
        val d = it.getValue("tradeDate").jsonObject
        val day = d.positive("year") * 10000 + d.positive("month") * 100 + d.positive("day")
        dailyBarTimestamp(day)
        TradingDay(day, requireNotNull(it.str("startTime")?.let(::timestamp)), requireNotNull(it.str("endTime")?.let(::timestamp)))
    }.sortedBy { it.open }
    require(days.all { it.open < it.close } && days.zipWithNext().all { (a, b) -> a.close <= b.open && a.day < b.day }) {
        "交易时段缺失或重叠"
    }
    return days
}

private fun volume(bars: List<Candle>, session: TradingDay): Long =
    requireNotNull(bars.singleOrNull { it.timeMs == session.stamp }?.volume?.takeIf { it >= 0 }) { "完整交易日日成交量缺失" }
