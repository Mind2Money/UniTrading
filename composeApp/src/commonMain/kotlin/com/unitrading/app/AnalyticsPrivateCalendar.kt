package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.*
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Personal analytics only. Never carries a broker session, credential, alias, order request or chart. */
internal data class CalendarAccount(val login: String, val child: String, val key: String, val channel: String, val currency: String)

private fun calendarDigest(s: String) = Sha256.digest(s.encodeToByteArray()).toHexString()

internal fun calendarAccount(broker: BrokerDescriptor, child: String, currency: String): CalendarAccount? {
    val channel = when (broker.environment) {
        BrokerEnvironment.LIVE, BrokerEnvironment.REMOTE_DEMO -> "TDV"
        BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER -> "RITHMIC"
        else -> return null
    }
    if (child.isBlank() || !currency.matches(Regex("[A-Z]{3}"))) return null
    // Use the stable login, not user-editable aliases. No raw login/account identifier on the wire.
    val identity = buildJsonArray { add("private-cme-1"); add(broker.environment.name); add(broker.id); add(child) }
    return CalendarAccount(broker.id, child, calendarDigest(identity.toString()), channel, currency)
}

internal fun calendarWindow(ms: Long): ClosedRange<LocalDate> {
    val date = Instant.fromEpochMilliseconds(ms).toLocalDateTime(chicagoZone).date
    val month = LocalDate(date.year, date.month, 1)
    return month.minus(1, DateTimeUnit.MONTH)..month.plus(1, DateTimeUnit.MONTH).minus(1, DateTimeUnit.DAY)
}

internal enum class CalendarLink { ENABLED, PAUSED, OTHER_OWNER }

/** A second community login on a shared device must never inherit the first user's uploads. */
internal class CalendarBindings(private val store: SnapshotStore) {
    private val lock = Mutex()
    suspend fun link(account: CalendarAccount, owner: String, enabled: Boolean? = null): CalendarLink = lock.withLock {
        require(owner.isNotBlank())
        val id = "private-calendar-v1-" + account.key
        val user = calendarDigest("calendar-owner/" + owner.trim().lowercase())
        val before = store.read(id)
        if (before != null && before != user && before != "off-$user") return@withLock CalendarLink.OTHER_OWNER
        val active = enabled ?: (before != "off-$user")
        val next = if (active) user else "off-$user"
        if (before != next) {
            store.write(id, next)
            check(store.read(id) == next)
        }
        if (active) CalendarLink.ENABLED else CalendarLink.PAUSED
    }
}

private fun Side.code() = if (this == Side.BUY) 1 else -1
private fun sideOf(v: Int) = when (v) { 1 -> Side.BUY; -1 -> Side.SELL; else -> error("Invalid side") }
private fun validId(v: String) = v.isNotBlank() && v == v.trim() && v.encodeToByteArray().size <= 160 &&
    v.none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 }

private fun plausibleDay(day: LocalDate, stamp: Long): Boolean {
    val local = Instant.fromEpochMilliseconds(stamp).toLocalDateTime(chicagoZone).date
    return day in local..local.plus(6, DateTimeUnit.DAY)
}

internal data class CalendarPair(val symbol: String, val first: String, val second: String)
internal data class CalendarClose(val day: LocalDate, val trade: ClosedTrade) {
    private val legs = requireNotNull(trade.evidence)
    val pair = CalendarPair(trade.symbol, minOf(legs.first.id, legs.second.id), maxOf(legs.first.id, legs.second.id))
    init {
        val a = legs.first
        val b = legs.second
        require(listOf(trade.id, trade.symbol, a.orderId, b.orderId, a.id, b.id).all(::validId))
        require(trade.positionId.isEmpty() || validId(trade.positionId))
        require(trade.directionKnown || trade.openedAtMs == trade.closedAtMs)
        require(a.lotsHundredths <= 1_000_000_000L && b.lotsHundredths <= 1_000_000_000L)
        require(a.price in -10_000_000_000_000_000L..10_000_000_000_000_000L &&
            b.price in -10_000_000_000_000_000L..10_000_000_000_000_000L)
        require(a.id != b.id && a.sideKnown && b.sideKnown && a.side == trade.side && a.side != b.side)
        require(a.symbol == trade.symbol && b.symbol == trade.symbol && trade.lotsHundredths > 0)
        require(a.lotsHundredths >= trade.lotsHundredths && b.lotsHundredths >= trade.lotsHundredths)
        require(a.timeMs == trade.openedAtMs && b.timeMs == trade.closedAtMs && a.timeMs in 1..b.timeMs)
        require(a.price == trade.entryPrice && b.price == trade.exitPrice)
        require(plausibleDay(day, b.timeMs))
        for (leg in listOf(a,b)) leg.tradingDay?.let { require(plausibleDay(LocalDate.parse(it), leg.timeMs)) }
        val explicit = if (trade.directionKnown) b.tradingDay
            else listOfNotNull(a.tradingDay,b.tradingDay).distinct().singleOrNull()
        require(explicit == null || explicit == day.toString())
        val gross = trade.grossPnlMicros
        val fees = trade.feesMicros
        val net = trade.netPnlMicros
        require(listOfNotNull(gross, fees, net).all { it in -100_000_000_000_000L..100_000_000_000_000L })
        if (gross != null && fees != null && net != null) require(checkedAdd(net, fees) == gross)
    }

    // Prices, amounts, quantities and timestamps are integers. Null fees stay unknown.
    fun wire(): JsonArray = buildJsonArray {
        add(day.toString()); add(trade.id); add(trade.positionId); add(trade.symbol); add(trade.side.code())
        add(trade.lotsHundredths); add(trade.entryPrice); add(trade.exitPrice); add(trade.openedAtMs); add(trade.closedAtMs)
        add(JsonPrimitive(trade.grossPnlMicros)); add(JsonPrimitive(trade.feesMicros)); add(JsonPrimitive(trade.netPnlMicros))
        add(trade.directionKnown); add(legs.source.name)
        for (leg in listOf(legs.first, legs.second)) {
            add(leg.id); add(leg.orderId); add(leg.lotsHundredths); add(JsonPrimitive(leg.tradingDay))
        }
        add(legs.first.side.code()); add(legs.second.side.code())
    }

    companion object {
        fun decode(row: JsonArray): CalendarClose {
            require(row.size == 25)
            fun str(i: Int) = row[i].jsonPrimitive.also { require(it.isString) }.content
            fun num(i: Int) = row[i].jsonPrimitive.also { require(!it.isString) }.long
            fun amount(i: Int) = if (row[i] == JsonNull) null else num(i)
            fun leg(i: Int, side: Int, price: Int, stamp: Int) = Execution(str(i), str(3),
                sideOf(row[side].jsonPrimitive.int), num(i+2), num(price), num(stamp), str(i+1),
                tradingDay = if (row[i+3] == JsonNull) null else str(i+3))
            val evidence = TradeEvidence(leg(15,23,6,8), leg(19,24,7,9), TradeMatch.valueOf(str(14)))
            return CalendarClose(LocalDate.parse(str(0)), ClosedTrade(str(1), str(2), str(3),
                sideOf(row[4].jsonPrimitive.int), num(5), num(6), num(7), num(8), num(9), amount(12),
                "个人云端同步", amount(10), amount(11), row[13].jsonPrimitive.boolean, evidence))
        }
    }
}

internal typealias CalendarExchange = suspend (JsonObject) -> JsonObject
internal data class CloudSummary(val day: LocalDate, val count: Int, val net: Long?, val pending: Int)
internal data class CalendarResult(val trades: List<ClosedTrade>, val days: List<CloudSummary>, val conflicts: Int)

/** Owned by a single serialized worker and one authenticated session. Nothing here is a trading snapshot. */
internal class CalendarReplica(private val account: CalendarAccount) {
    private val remote = mutableMapOf<CalendarPair, CalendarClose>()
    private var cursor = 0L
    var generation: Long? = null
        private set
    private var blockedMs = 0L
    private var window: ClosedRange<LocalDate>? = null
    private var days = emptyList<CloudSummary>()
    private val rejected = mutableMapOf<CalendarPair, CalendarClose>()
    private fun request(action: String, append: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("op", "privateCalendar"); put("v", 1); put("action", action); put("key", account.key)
        put("channel", account.channel); put("ccy", account.currency)
        generation?.let { put("generation", it) }
        append()
    }
    private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.long
    private suspend fun call(body: JsonObject, exchange: CalendarExchange): JsonObject {
        currentCoroutineContext().ensureActive()
        val result = exchange(body)
        currentCoroutineContext().ensureActive()
        require(result.getValue("ok").jsonPrimitive.boolean)
        return result
    }

    private suspend fun pull(exchange: CalendarExchange) {
        do {
            val reply = call(request("pull") { put("after", cursor) }, exchange)
            val next = reply.number("after")
            val g = reply.number("generation")
            val first = LocalDate.parse(reply.getValue("first").jsonPrimitive.content)
            val last = LocalDate.parse(reply.getValue("last").jsonPrimitive.content)
            require(first.day == 1 && last == first.plus(2, DateTimeUnit.MONTH).minus(1, DateTimeUnit.DAY))
            val nextWindow = first..last
            val more = reply.getValue("more").jsonPrimitive.boolean
            val restart = g != generation || next < cursor
            require(!more || next > if (restart) 0L else cursor)
            val incoming = reply.getValue("rows").jsonArray.map { CalendarClose.decode(it.jsonArray) }
            require(incoming.size <= 128 && incoming.all { it.day in nextWindow })
            val summaries = reply["days"]?.jsonArray?.map { item ->
                val d = item.jsonArray
                val date = LocalDate.parse(d[0].jsonPrimitive.content)
                require(date in nextWindow)
                CloudSummary(date, d[1].jsonPrimitive.int, if (d[2] == JsonNull) null else d[2].jsonPrimitive.long,
                    d[3].jsonPrimitive.int)
            }
            if (restart) { remote.clear(); rejected.clear(); days = emptyList() }
            if (window != nextWindow) {
                remote.entries.removeAll { it.value.day !in nextWindow }
                rejected.entries.removeAll { it.value.day !in nextWindow }
            }
            blockedMs = reply.number("blockedMs")
            incoming.forEach { remote[it.pair] = it; rejected.remove(it.pair) }
            if (summaries != null) days = summaries
            cursor = next
            generation = g
            window = nextWindow
        } while (more)
    }

    suspend fun erase(expectedGeneration: Long, exchange: CalendarExchange) {
        require(generation == expectedGeneration)
        val result = call(request("erase") {}, exchange)
        check(result.number("generation") > expectedGeneration)
        generation = null; cursor = 0L; remote.clear(); rejected.clear(); days = emptyList()
    }

    suspend fun sync(local: List<ClosedTrade>, dates: AnalysisDates, exchange: CalendarExchange): CalendarResult {
        pull(exchange)
        val range = checkNotNull(window)
        var invalid = 0
        val candidates = mutableMapOf<CalendarPair, CalendarClose>()
        val ambiguous = mutableSetOf<CalendarPair>()
        for (trade in local) {
            if (trade.closedAtMs <= blockedMs) continue
            val day = dates.close(trade).date
            if (day !in range) continue
            val entry = runCatching { CalendarClose(day, trade) }.getOrNull()
            val source = trade.evidence?.source
            if (entry == null || (source != TradeMatch.STATEMENT &&
                    (source == TradeMatch.TDV_PAIR) != (account.channel == "TDV"))) {
                invalid++
                continue
            }
            val previous = candidates.put(entry.pair, entry)
            if (previous != null && previous != entry) ambiguous += entry.pair
        }
        var batch = mutableListOf<CalendarClose>()
        var bytes = 0
        var written = false
        suspend fun sendBatch() {
            if (batch.isEmpty()) return
            val request = request("push") { put("rows", JsonArray(batch.map { it.wire() })) }
            check(request.toString().encodeToByteArray().size <= 16_384)
            val response = call(request, exchange)
            require(response.number("generation") == generation)
            // The server may have committed before the connection dropped. A retry starts with pull.
            if (response.number("conflicts") > 0 || response.number("expired") > 0)
                batch.forEach { rejected[it.pair] = it }
            written = true
            batch = mutableListOf()
            bytes = 0
        }
        for ((key, item) in candidates) {
            if (key in ambiguous || rejected[key] == item) continue
            val old = remote[key]
            if (old != null) {
                val a = old.trade
                val b = item.trade
                val ae = checkNotNull(a.evidence)
                val be = checkNotNull(b.evidence)
                if (old.day != item.day || !ae.first.sameFill(be.first) || !ae.second.sameFill(be.second) ||
                    a.side != b.side || a.lotsHundredths != b.lotsHundredths ||
                    a.openedAtMs != b.openedAtMs || a.closedAtMs != b.closedAtMs ||
                    a.entryPrice != b.entryPrice || a.exitPrice != b.exitPrice) {
                    ambiguous += key
                    continue
                }
                val promote = ae.source == TradeMatch.STATEMENT && be.source != TradeMatch.STATEMENT ||
                    !a.directionKnown && b.directionKnown ||
                    ae.first.tradingDay == null && be.first.tradingDay != null
                if (!promote && (a.netPnlMicros != null || b.netPnlMicros == null) &&
                    (a.feesMicros != null || b.feesMicros == null) && (a.grossPnlMicros != null || b.grossPnlMicros == null) &&
                    (ae.second.tradingDay != null || be.second.tradingDay == null)) {
                    if (listOf(a.netPnlMicros to b.netPnlMicros, a.grossPnlMicros to b.grossPnlMicros,
                        a.feesMicros to b.feesMicros).any { (x,y) -> x != null && y != null && x != y }) ambiguous += key
                    continue
                }
            }
            val len = item.wire().toString().encodeToByteArray().size + 1
            if (len > 15_500) { invalid++; continue }
            if (batch.size >= 48 || bytes + len > 15_500) sendBatch()
            batch += item
            bytes += len
        }
        sendBatch()
        if (written) pull(exchange)
        // A missing holiday calendar on one device must not move a close to a different date.
        // Retain the server row for the next calendar revision, without inventing a broker date.
        val rows = remote.values.mapNotNull {
            if (dates.close(it.trade).date == it.day) it.trade else { ambiguous += it.pair; null }
        }.sortedBy { it.closedAtMs }
        val rejectedCount = rejected.count { (k, v) -> candidates[k] == v }
        return CalendarResult(rows, days, invalid + ambiguous.size + rejectedCount)
    }
}
