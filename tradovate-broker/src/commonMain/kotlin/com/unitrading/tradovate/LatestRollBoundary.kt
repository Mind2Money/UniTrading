package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.datetime.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant

private const val WINDOW = 15

@Serializable
internal data class CalendarSample(val symbol: String, val first: Long?, val last: Long?, val count: Int)

@Serializable
internal data class BoundaryCheck(
    val referenceDate: Long, val calendars: List<CalendarSample>,
    val rawWindowCount: Int, val hasFifteen: Boolean, val coversReference: Boolean,
    val lagMillis: Long?, val lagUnderWeek: Boolean,
    val source: String, val previousD1: Int?, val mainD1: Int?, val officialD1: Int?,
    val failure: String?, val firstCrossover: Long?, val sessionSource: String?,
)

/** One pair of contracts. Calendar labels select the dates, only the winner supplies the cut time. */
internal class LatestRollBoundary(private val read: DirectoryRead, private val daily: DailyRead,
    private val raw: SourceCandles?) {
    // A failed historical read cannot invalidate the three completed-day volumes.
    private suspend fun <T> evidence(block: suspend () -> T): T? = try {
        withTimeoutOrNull(10_000) { block() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) { null }

    suspend fun resolve(c: ContinuousConfig, sessions: List<List<TradingDay>>, now: Long): ContinuousConfig {
        val prior = c.previous?.takeIf { it.id != c.main.id && it.ym == c.product.adjacent(c.main.ym, -1) }
            ?: return c.copy(issue = "历史分界未核实，上月身份不可用")
        val ref = prior.referenceDate
        val stamp = dailyBarTimestamp(ref)
        val current = sessions[c.candidates.indexOf(c.main)]
        val calendars = c.candidates.mapIndexed { i, month -> month.symbol to sessions[i] }.toMap(mutableMapOf())
        if (prior !in c.candidates && current.count { it.day <= ref } < WINDOW) {
            calendars[prior.symbol] = evidence {
                val rows = read("tradingSession/ldeps?masterids=${prior.maturityId}").jsonArray
                tradingDays(rows.map { it.jsonObject }, prior.maturityId)
            }.orEmpty()
        }
        val samples = calendars.map { (name, days) -> CalendarSample(name, days.firstOrNull()?.day, days.lastOrNull()?.day, days.size) }
        val labels = calendars.values.flatten().map { it.day }.distinct().sorted()
        val published = labels.filter { it <= ref }.takeLast(WINDOW)
        val lag = published.lastOrNull()?.let { stamp - dailyBarTimestamp(it) }
        val covers = (labels.lastOrNull() ?: 0) >= ref
        val recent = lag != null && lag < 7 * DAY_MS_FUTURES
        val past = ref <= c.verification.day
        var source = "SESSIONS"
        var officialCount: Int? = null
        val productBars = mutableListOf<Candle>()
        var window = published
        var pair = listOf<List<Candle>?>()
        var rows = emptyList<Comparison>()
        var crossover: Long? = null
        var sessionSource: String? = null
        fun result(failure: String?, cut: TradingDay? = null): ContinuousConfig {
            val check = BoundaryCheck(ref, samples, published.size, published.size == WINDOW, covers, lag,
                recent, source, pair.getOrNull(0)?.size, pair.getOrNull(1)?.size, officialCount, failure, crossover, sessionSource)
            return c.copy(boundary = cut, boundaryCheck = check, comparisons = rows,
                window = if (window.size == WINDOW && (past || covers)) window else emptyList(),
                issue = failure?.let { "历史分界未核实，$it" })
        }

        // A future expiry needs a published end to the window. Never slide it back to today.
        if (!past && (!covers || !recent || published.size < WINDOW)) return result("交割参考日前的15个交易日未核实")
        if (!past && c.publishedSessions == 3 && c.effective == null) return result("候选交易时段冲突")
        val through = minOf(now, stamp + DAY_MS_FUTURES)
        var from = through - 3 * 7 * DAY_MS_FUTURES
        val useDaily = past && (!recent || published.size < WINDOW ||
            calendars.values.none { days -> (days.lastOrNull()?.day ?: 0L) >= ref &&
                days.filter { it.day <= ref }.takeLast(WINDOW).map { it.day } == published })
        if (useDaily) {
            // Independent product dates, never the intersection of the two volume series.
            // Only a calendar lookup may need the preceding week to cover closures.
            source = "OFFICIAL_D1"
            suspend fun labelsBetween(a: Long, b: Long): List<Long> {
                val bars = raw?.read(c.officialKey(), Timeframe.D1, a, b, refresh = c.boundaryCheck?.failure != null)?.candles
                    ?: daily(c.product.official, a, b)
                productBars.addAll(bars)
                return bars.map { bar ->
                    require(bar.timeMs in a until b && bar.timeMs % DAY_MS_FUTURES == 0L)
                    bar.timeMs.dateCode()
                }
            }
            window = evidence {
                var dates = labelsBetween(from, through)
                officialCount = dates.size
                if (dates.isNotEmpty() && dates.size < WINDOW) {
                    dates = labelsBetween(from - 7 * DAY_MS_FUTURES, from) + dates
                }
                officialCount = dates.size
                require(dates.distinct().size == dates.size)
                dates.sorted().takeLast(WINDOW)
            }.orEmpty()
        }
        val done = window.filter { it <= c.verification.day }
        if (done.isEmpty() && !past) return result("核实窗口尚未开始")
        if (window.size == WINDOW) from = dailyBarTimestamp(window.first())
        val until = if (past) through else minOf(now, dailyBarTimestamp(done.last()) + DAY_MS_FUTURES)
        pair = coroutineScope {
            listOf(prior, c.main).map { month -> async {
                evidence { daily(month.symbol, from, until) }
            } }.awaitAll()
        }
        fun count(index: Int, day: Long) = pair[index]?.singleOrNull { it.timeMs == dailyBarTimestamp(day) }
            ?.volume?.takeIf { it >= 0 }
        rows = done.map { Comparison(it, count(0, it), count(1, it)) }
        if (window.size != WINDOW) return result(if (officialCount == null) "产品历史日历不可用" else "产品历史日历不足15个交易日")
        if (stamp - dailyBarTimestamp(window.last()) >= 7 * DAY_MS_FUTURES) return result("日历末日距交割参考日过远")
        if (pair.any { it == null }) return result("实际月份日线请求失败")
        if (published.any { it >= window.first() && it !in window } ||
            pair.filterNotNull().flatten().any { it.timeMs % DAY_MS_FUTURES != 0L || it.timeMs.dateCode() !in done })
            return result("日线与交易日历标签冲突")
        val missing = rows.firstOrNull { it.previous == null || it.current == null }
        if (missing != null) return result("核实窗口日成交量缺失 ${missing.day}")
        crossover = rows.firstOrNull { it.current!! > it.previous!! }?.day ?: return result("15个交易日内未核实严格反超")
        val day = requireNotNull(crossover)
        val cut = current.singleOrNull { it.day == day }?.also { sessionSource = "MAIN_SESSION" }
            ?: historicalSession(c, day, count(1, day)!!)?.also { sessionSource = "MAIN_H1" }
            ?: return result("主力反超日交易时段未核实")
        val resolved = result(null, cut)
        // A confirmed historical window can already contain the nearest common close.
        if (productBars.none { it.timeMs in from until cut.stamp }) return resolved
        return try { resolved.withCloses(productBars, pair[1].orEmpty()) }
        catch (_: Exception) { resolved.copy(issue = "共同交易日收盘价差未核实") }
    }

    /** Check the actual month's historical session against its own completed D1 volume.
     * The local clock handles DST. An expiring contract's shortened hours never enter this check. */
    private suspend fun historicalSession(c: ContinuousConfig, day: Long, volume: Long): TradingDay? {
        val stamp = dailyBarTimestamp(day)
        val template = if (usesCmeElectronicSession(c.main.symbol)) cmeElectronicSessionAt(stamp + DAY_MS_FUTURES / 2) else null
        val hours = if (template != null) TradingDay(day, template.openMs, template.closeMs) else {
            val zone = TimeZone.of("America/Chicago")
            fun shift(ms: Long): Long {
                val local = Instant.fromEpochMilliseconds(ms).toLocalDateTime(zone)
                val days = ((stamp - c.verification.stamp) / DAY_MS_FUTURES).toInt()
                return LocalDateTime(local.date.plus(days, DateTimeUnit.DAY), local.time).toInstant(zone).toEpochMilliseconds()
            }
            TradingDay(day, shift(c.verification.open), shift(c.verification.close))
        }
        val bars = evidence {
            raw?.read(c.datedKey(), Timeframe.H1, hours.open, hours.close,
                refresh = c.boundaryCheck?.firstCrossover != null)?.candles
        } ?: return null
        if (bars.firstOrNull()?.timeMs != hours.open || bars.any { (it.volume ?: -1) < 0 }) return null
        var total = 0L
        for (bar in bars) {
            val n = bar.volume ?: return null
            if (n > volume - total) return null
            total += n
        }
        return hours.takeIf { total == volume }
    }
}
