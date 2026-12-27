package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.broker.BrokerEnvironment
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.CmeSnapshot
import com.unitrading.broker.CmeSyncStatus
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Instrument
import com.unitrading.broker.MarketSessionCalendar
import com.unitrading.broker.MarketSnapshot
import com.unitrading.broker.Quote
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.futuresProductCode
import com.unitrading.broker.usesCmeElectronicSession
import com.unitrading.chart.isRithmicChartSource
import com.unitrading.chart.pine.pineCmeSchedule
import com.unitrading.chart.pine.pineCmeSessionAt
import com.unitrading.ui.LocalizedText as Text
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.offsetAt
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/** An inference for display only. It must never authorize an order or resolve a continuous contract. */
internal enum class MarketSessionState(val label: String) {
    OPEN("开盘"), CLOSED("已休市"), DELAYED("行情延迟"), DISCONNECTED("未连接"), WAITING("等待行情")
}

private val chicago = TimeZone.of("America/Chicago")
private val regularCmeRoots = setOf("ES", "MES", "NQ", "MNQ", "CL", "MCL", "GC", "MGC")

/** CME's normal schedule for these products; holiday exceptions and other instruments are not guessed. */
internal fun scheduledCmeClosed(symbol: String, nowMs: Long): Boolean? {
    val name = symbol.removePrefix("@").uppercase()
    val root = regularCmeRoots.firstOrNull { name == it || name.matches(Regex("${it}[FGHJKMNQUVXZ]\\d{1,4}")) } ?: return null
    if (root !in regularCmeRoots || nowMs <= 0) return null
    val local = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(chicago)
    val hour = local.hour
    return when (local.date.dayOfWeek.name) {
        "SATURDAY" -> true
        "SUNDAY" -> hour < 17
        "FRIDAY" -> hour >= 16
        else -> hour == 16
    }
}

private val additionalGlobexRoots = setOf("6A", "6B", "6C", "6E", "6J", "6N", "6S", "SI", "SIL")

/** Use the actual dated quote contract. A missing calendar tail is not an indefinite closure. */
private fun MarketSessionCalendar.brokerClosedAt(symbol: String, nowMs: Long): Boolean? {
    val sessions = byContract[symbol].orEmpty()
    if (sessions.any { it.contains(nowMs) }) return false
    val previous = sessions.lastOrNull { it.closeMs <= nowMs }
    val next = sessions.firstOrNull { it.openMs > nowMs }
    // Explicit breaks, including holidays. Avoid treating long holes in a partial calendar as closures.
    if (previous != null && next != null && next.openMs - previous.closeMs <= 4 * 86_400_000L) return true
    if (!usesCmeElectronicSession(symbol) && futuresProductCode(symbol) !in additionalGlobexRoots) return null
    // The calendar can stop at today's early close. Do not project it past the next regular open.
    if (previous != null) {
        val local = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(chicago)
        val end = Instant.fromEpochMilliseconds(previous.closeMs).toLocalDateTime(chicago)
        if (local.date == end.date && local.hour < 17) return true
    }
    return null
}

private fun localClosedAt(symbol: String, nowMs: Long): Boolean? =
    if (usesCmeElectronicSession(symbol) || futuresProductCode(symbol) in additionalGlobexRoots)
        pineCmeSessionAt(symbol, nowMs) == null else scheduledCmeClosed(symbol, nowMs)

internal fun marketSessionState(instrument: Instrument, quote: Quote?, connected: Boolean, nowMs: Long, connectedAtMs: Long,
    calendar: MarketSessionCalendar? = null): MarketSessionState {
    if (!connected || calendar?.ready == false) return MarketSessionState.DISCONNECTED
    if (nowMs <= 0) return MarketSessionState.WAITING
    val symbol = instrument.priceSymbol ?: instrument.symbol
    // The end of a published interval is exclusive. A closing quote can still
    // carry a current receipt timestamp. It must not reopen a known break.
    val cmeClosed = CmeTradingCalendars.schedule(symbol)?.closed(nowMs)
    if (cmeClosed == true) return MarketSessionState.CLOSED
    val age = quote?.let { nowMs - it.timeMs }
    if (quote != null && quote.bid > 0 && quote.ask >= quote.bid && age != null && age in -5_000L..15_000L)
        return MarketSessionState.OPEN
    if (quote == null && nowMs - connectedAtMs < 15_000L) return MarketSessionState.WAITING
    // Covered and open still requires a live quote. Preserve feed health separately.
    val closed = cmeClosed ?: calendar?.brokerClosedAt(symbol, nowMs) ?: localClosedAt(symbol, nowMs)
    return if (closed == true) MarketSessionState.CLOSED else MarketSessionState.DELAYED
}

/** Display-only session status for order forms; historical quotes never enter order previews. */
@Composable
internal fun rememberOrderMarketSession(instrument: Instrument, market: MarketSnapshot?, environment: BrokerEnvironment): MarketSessionState? {
    if (market == null || environment == BrokerEnvironment.LOCAL_DEMO) return null
    var now by remember(instrument.symbol, market.connected) { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    val connectedAt = remember(instrument.symbol, market.connected) { Clock.System.now().toEpochMilliseconds() }
    LaunchedEffect(instrument.symbol, market.connected) {
        while (market.connected) { now = Clock.System.now().toEpochMilliseconds(); delay(1_000) }
    }
    return marketSessionState(instrument, market.quotes[instrument.priceSymbol], market.connected, now, connectedAt, market.sessionCalendar)
}

internal data class CalendarContext(val timeMs: Long, val environment: BrokerEnvironment,
    val brokerCalendar: MarketSessionCalendar?)

internal data class MarketReopening(val openMs: Long, val day: ReopeningDay?)

internal data class ReopeningDay(
    val opening: LocalDateTime,
    val utcOffsetHours: Int,
    val openPosition: Float,
    val nowPosition: Float?,
    val sessions: List<ClosedFloatingPointRange<Float>>,
)

// The local calendar indexes a night session by its trading date, usually the following day.
private fun localSessions(symbol: String, now: Long): List<CmeElectronicSession> {
    val calendar = pineCmeSchedule(symbol)
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(chicago).date
    return (0..7).flatMap { delta ->
        val date = today.plus(delta, DateTimeUnit.DAY)
        if (date in calendar?.skippedDates.orEmpty()) emptyList()
        else calendar?.date(date)?.sessions ?: listOfNotNull(
            cmeElectronicSessionAt(LocalDateTime(date, LocalTime(12, 0)).toInstant(chicago).toEpochMilliseconds())
        )
    }
}

/** Display only. Use the same source precedence and dated contract as the status badge. */
internal fun marketReopening(instrument: Instrument, context: CalendarContext, snapshot: CmeSnapshot): MarketReopening? {
    val symbol = instrument.priceSymbol ?: instrument.symbol
    val now = context.timeMs
    val schedule = snapshot.schedule(symbol)
    val broker = context.brokerCalendar
    if (now <= 0 || broker?.ready == false) return null
    val sessions = when {
        schedule != null && schedule.covers(now) -> {
            // Include both sides of a daily break and all windows of a split trading date.
            val index = schedule.lastCompletedIndex(now) + 1
            schedule.days.subList(maxOf(index - 1, 0), minOf(index + 2, schedule.days.size)).flatMap { it.intervals }
        }
        broker != null && broker.brokerClosedAt(symbol, now) != null -> broker.byContract[symbol].orEmpty()
        localClosedAt(symbol, now) == true -> localSessions(symbol, now)
        else -> return null
    }
    if (sessions.any { it.contains(now) }) return null
    val next = sessions.firstOrNull { it.openMs > now }?.openMs ?: return null
    if (schedule == null && !usesCmeElectronicSession(symbol) && futuresProductCode(symbol) !in additionalGlobexRoots)
        return MarketReopening(next, null)

    // Show the civil day of the reopening, not the trade date. DST days can be 23 or 25 hours.
    val instant = Instant.fromEpochMilliseconds(next)
    val opening = instant.toLocalDateTime(chicago)
    val start = opening.date.atStartOfDayIn(chicago).toEpochMilliseconds()
    val end = opening.date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(chicago).toEpochMilliseconds()
    fun position(ms: Long) = (ms.coerceIn(start, end) - start).toFloat() / (end - start)
    val windows = sessions.filter { it.openMs < end && it.closeMs > start }.map { position(it.openMs)..position(it.closeMs) }
    return MarketReopening(next, ReopeningDay(opening, chicago.offsetAt(instant).totalSeconds / 3600,
        position(next), if (now in start until end) position(now) else null, windows))
}

internal fun calendarDetails(instrument: Instrument, context: CalendarContext, zoneId: String,
    snapshot: CmeSnapshot, health: CmeSyncStatus, english: Boolean): List<String> = buildList {
    fun label(zh: String, en: String) = if (english) en else zh
    val now = context.timeMs
    val symbol = instrument.priceSymbol ?: instrument.symbol
    val feed = if (context.environment.isRithmicChartSource) "Rithmic" else "TDV"
    val zone = runCatching { TimeZone.of(zoneId) }.getOrDefault(TimeZone.UTC)
    fun stamp(ms: Long): String {
        val local = Instant.fromEpochMilliseconds(ms).toLocalDateTime(zone)
        return "${local.date} ${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
    }
    val schedule = snapshot.schedule(symbol)
    val covered = schedule?.covers(now) == true
    val confirmed = health.confirmedRevision == snapshot.revision && health.checkedAt != null && !health.failed
    add("$feed  ·  ${instrument.symbol}" + if (symbol != instrument.symbol) "  ·  $symbol" else "")
    add(when {
        covered && confirmed -> label("CME 日历 · 服务器已核对", "CME calendar · Server verified")
        covered -> label("CME 日历 · 已验证缓存", "CME calendar · Validated cache")
        context.brokerCalendar?.brokerClosedAt(symbol, now) != null -> label("备用 · 券商合约时段", "Fallback · Broker hours")
        localClosedAt(symbol, now) != null -> label("备用 · 本地时段规则", "Fallback · Local schedule")
        else -> label("暂无适用日历", "No applicable schedule")
    })
    if (health.checking) add(label("正在核对服务器版本", "Checking the server version"))
    else if (health.failed) add(label("最近一次同步失败", "Last sync failed"))
    if (schedule == null) return@buildList
    if (!covered) add(label("当前时间超出日历范围", "Outside calendar coverage"))
    add(label("版本  ", "Revision  ") + snapshot.revision.take(12))
    add("${schedule.days.first().date}  –  ${schedule.days.last().date}")
    if (health.confirmedRevision == snapshot.revision) health.checkedAt?.let {
        add(label("上次核对  ", "Last verified  ") + stamp(it))
    }
    if (!covered) return@buildList
    schedule.lastCompleted(now)?.let { add(label("最近完整交易日  ", "Last completed date  ") + it.date) }
    val current = schedule.at(now)
    if (current != null) {
        add(label("本段收盘  ", "Session close  ") + stamp(current.closeMs))
    } else {
        val next = schedule.days.asSequence().drop(schedule.lastCompletedIndex(now) + 1)
            .flatMap { it.intervals.asSequence() }.firstOrNull { it.openMs > now }
        if (next != null) add(label("下次开盘  ", "Next open  ") + stamp(next.openMs))
    }
    add(zone.id)
}

@Composable
internal fun MarketSessionBadge(state: MarketSessionState, instrument: Instrument,
    context: CalendarContext?, zoneId: String) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val ink = if (state == MarketSessionState.OPEN) colors.Profit else colors.Muted
    val closed = state == MarketSessionState.CLOSED
    var expanded by remember(instrument.symbol, context?.environment, closed) { mutableStateOf(false) }
    Box {
        Row(Modifier.background(ink.copy(alpha = .12f), RoundedCornerShape(50))
            .testTag("chart-market-session").semantics { contentDescription = language.render("市场状态：${state.label}") }
            .then(if (context != null) Modifier.clickable(onClickLabel = language.render("交易日历")) { expanded = true } else Modifier)
            .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (closed) ClosedMarketIcon(14.dp)
            else Box(Modifier.size(if (state == MarketSessionState.OPEN) 6.dp else 10.dp, if (state == MarketSessionState.OPEN) 6.dp else 3.dp)
                .background(ink, RoundedCornerShape(50)))
            Text(state.label, color = ink, style = MaterialTheme.typography.labelSmall)
        }
        if (expanded && context != null) {
            val snapshot by CmeTradingCalendars.snapshots.collectAsState()
            val english = language == UiLanguage.ENGLISH
            var details by remember(instrument.priceSymbol) { mutableStateOf(false) }
            DropdownMenu(expanded = true, onDismissRequest = { expanded = false },
                modifier = Modifier.testTag("cme-calendar-info").then(if (closed) Modifier.width(340.dp) else Modifier),
                offset = DpOffset(0.dp, 4.dp), shape = MaterialTheme.shapes.medium,
                containerColor = colors.Surface, tonalElevation = 0.dp, shadowElevation = 8.dp,
                border = BorderStroke(1.dp, colors.Border)) {
                if (closed) {
                    val reopening = remember(instrument, context, snapshot) { marketReopening(instrument, context, snapshot) }
                    MarketClosedCard(reopening, context.timeMs, english, details) { details = !details }
                }
                if (!closed || details) {
                    val health by CmeTradingCalendars.syncStatus.collectAsState()
                    val lines = calendarDetails(instrument, context, zoneId, snapshot, health, english)
                    if (closed) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.Border)
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        lines.forEachIndexed { index, line ->
                            Text(line, color = if (index == 1) colors.Accent else if (index == 0) colors.Ink else colors.Muted,
                                style = if (index < 2) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
