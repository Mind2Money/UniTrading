package com.unitrading.tradovate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil

internal const val BALANCE_PATH = "cashBalance/getcashbalancesnapshot"
internal val financialEntities = setOf("position", "cashBalance", "fill")
private const val BALANCE_HOUR_MS = 3_600_000L

/** null means the scope cannot be proven. Never use a fill/contract ID as an account ID. */
internal fun EntityBook.balanceOwners(type: String, raw: JsonObject?, old: JsonObject?, next: JsonObject?): Set<Long>? {
    if (raw?.long("id")?.takeIf { it > 0 } == null) return null
    fun owner(row: JsonObject): Long? {
        // An additional account reference makes a single-owner inference unsafe.
        if (row.any { (key, value) -> value != JsonNull && key != "accountId" &&
                (key.endsWith("AccountId") || key.endsWith("AccountIds") || key == "accountIds") }) return null
        val direct = row.long("accountId")?.takeIf { it > 0 }
        if ("accountId" in row && direct == null) return null
        if (type != "fill") return direct
        val order = row.long("orderId")?.takeIf { it > 0 } ?: return null
        val linked = item("order", order)?.long("accountId")?.takeIf { it > 0 } ?: return null
        return linked.takeIf { direct == null || direct == linked }
    }
    // Deleted props may have only an ID. A delta that changes owners must retire both ends.
    val owners = mutableSetOf<Long>()
    if (old != null) owners += owner(old) ?: return null
    if (next != null) owners += owner(next) ?: return null
    if (next == null && (old == null || "accountId" in raw || "orderId" in raw)) {
        owners += owner(JsonObject(old.orEmpty() + raw)) ?: return null
    }
    return owners.takeIf { it.isNotEmpty() }
}

/** All mutable fields are protected by the owning broker's account lock. */
internal class BalanceVersion(var independent: Boolean = false) {
    var latest = 0L
    var sending = 0
    var risk: BalanceFlight? = null
    var event: BalanceRead? = null
}

/** Only RISK callers may join, and only before the transport hand-off. */
internal class BalanceFlight(val read: BalanceRead) {
    lateinit var task: Deferred<Unit>
    var waiters = 0
}

/** Token captured under the account lock. The serial is assigned only at the transport hand-off. */
internal class BalanceRead(val id: Long, val source: ApiSource, val generation: Long,
    val version: BalanceVersion, val socket: TradovateSocket, val host: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BalanceRead>
    var covered = false
    var shared = false
    var abandoned = false
    var finished = false
    var yieldTo: Deferred<Unit>? = null
    var retired: CompletableDeferred<Unit>? = null
    var yielded = false
    var serial = 0L
    val sent get() = serial != 0L
}

internal class InvalidBalanceResponse : Exception()

private val balanceValues = listOf("totalCashValue", "initialMargin", "netLiq", "totalPnL")
private val monetaryValues = balanceValues + listOf("realizedPnL", "openPnL")

/** A P&L-only reply is useful to risk, but cannot discharge a full event read. */
internal fun completeEventBalance(row: JsonObject, day: String?) =
    day != null && monetaryValues.all { row.moneyValue(it) != null }

/** Optional fields stay absent. P&L-only responses are supported by the existing daily P&L contract. */
internal fun balanceProblem(row: JsonObject?, account: Long): BalanceMetric? = when {
    row == null -> BalanceMetric.Invalid
    row.bool("p-captcha") == true -> BalanceMetric.Captcha
    row.ticket() != null -> BalanceMetric.Ticket
    row.hasTicket() -> BalanceMetric.Wait
    row.bool("success") == false || listOf("error", "errorText", "errorCode", "failureText").any {
        it in row && row[it] != JsonNull && row.str(it)?.isBlank() != true
    } ||
        row.str("failureReason")?.let { it != "Success" } == true -> BalanceMetric.Invalid
    "accountId" in row && row.long("accountId") != account -> BalanceMetric.Invalid
    monetaryValues.any { it in row && row[it] != JsonNull && row.moneyValue(it) == null } -> BalanceMetric.Invalid
    balanceValues.none { row.moneyValue(it) != null } -> BalanceMetric.Invalid
    else -> null
}

internal fun balanceFailure(error: Exception): BalanceMetric = when {
    error.isRequestTimeout() -> BalanceMetric.Timeout
    error is InvalidBalanceResponse -> BalanceMetric.Invalid
    error is TradovateRemoteException -> when (error.status) {
        429 -> BalanceMetric.Http429
        423 -> BalanceMetric.Http423
        401 -> BalanceMetric.Http401
        403 -> BalanceMetric.Http403
        0 -> BalanceMetric.Transport
        else -> BalanceMetric.HttpError
    }
    else -> BalanceMetric.Transport
}

/** One deadline per broker for this route, including active risk reads. No timer or automatic replay. */
internal class BalancePause {
    private var until = 0L
    private var warning = ""
    fun blocked(now: Long) = now < until
    fun warning(now: Long) = warning.takeIf { blocked(now) }

    fun record(issue: BalanceMetric, row: JsonObject?, now: Long, scopedWaitMs: Long? = null): Boolean {
        val wait = row?.str("p-time")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
            ?.let { ceil(it * 1000).toLong() } ?: BALANCE_HOUR_MS
        val duration = when (issue) {
            BalanceMetric.Http429 -> scopedWaitMs ?: maxOf(BALANCE_HOUR_MS, wait)
            BalanceMetric.Captcha -> maxOf(BALANCE_HOUR_MS, wait)
            BalanceMetric.Ticket, BalanceMetric.Wait -> wait
            else -> return false
        }
        val end = if (now > Long.MAX_VALUE - duration) Long.MAX_VALUE else now + duration
        if (end >= until) {
            until = end
            warning = if (issue == BalanceMetric.Http429)
                "余额请求触发 HTTP 429，已暂停余额读取。当日盈亏待核实，请到券商端核对风险"
            else "券商暂停余额读取，当日盈亏待核实，请到券商端核对风险"
        }
        return true
    }
}
