package com.unitrading.tradovate

import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil

internal const val FILL_FEE_BATCH_SIZE = 50
private const val FEE_HOUR_MS = 3_600_000L
private const val FEE_FAILURE_PAUSE_MS = 30_000L

/** The path, never its ID query string, is the throttle key. */
internal enum class FeeEndpoint(val path: String, val size: Int) {
    ITEMS("fillFee/items", FILL_FEE_BATCH_SIZE),
    DEPS("fillFee/deps", 1);

    fun query(ids: List<Long>): String = when (this) {
        ITEMS -> "$path?ids=${ids.joinToString(",")}"
        DEPS -> "$path?masterid=${ids.single()}"
    }
}

/** Exact API host and environment. A login redirect does not inherit the original host's mapping. */
internal data class FeeHost(val environment: TradovateEnvironment, val api: String)
internal class FeeCapabilities(private val verified: Set<FeeHost>) {
    fun endpoint(env: TradovateEnvironment, hosts: TradovateHosts, legacyOptIn: String?): FeeEndpoint {
        if (!env.accepts(hosts)) return FeeEndpoint.DEPS
        val registered = FeeHost(env, hosts.api) in verified
        val explicitDefault = legacyOptIn == env.host && hosts.api == env.host
        return if (registered || explicitDefault) FeeEndpoint.ITEMS else FeeEndpoint.DEPS
    }
}

// The public Demo and Live APIs specify fillFee.id == fill.id, including for sparse updates.
// https://partner.ninjatrader.com/connect/api/rest-api-endpoints/orders/fill-fee-items
// Individual permissions are still enforced by the server. Never probe or retry via deps on denial.
internal val releaseFeeCapabilities = FeeCapabilities(setOf(
    FeeHost(TradovateEnvironment.DEMO, "demo.tradovateapi.com"),
    FeeHost(TradovateEnvironment.LIVE, "live.tradovateapi.com"),
))

/** Keep offline analytics and the live ledger consistent. Sparse zeroes are allowed, incomplete sums are not. */
internal fun FeeEndpoint.amount(row: JsonObject, book: EntityBook): Long? {
    if (this == FeeEndpoint.ITEMS) {
        for ((name, unit) in feeFields) {
            if (row[name] == JsonNull || (unit in row && name !in row)) return null
        }
    }
    return usdFillFees(listOf(row), book)
}

internal data class FeeTarget(val id: Long, val order: Long, val account: Long)

/** Restores the exact authorization and revision check at the final paced queue hand-off. */
internal class FeeBatch(val revision: Long, val host: String, val endpoint: FeeEndpoint, val targets: List<FeeTarget>) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FeeBatch>

    val path = endpoint.query(targets.map { it.id })

    // A missing record is not zero. Reject an ambiguous response atomically, even if some keys match.
    fun bind(rows: JsonArray): Map<Long, JsonObject>? {
        if (rows.size > targets.size) return null
        val requested = targets.associateBy { it.id }
        val bound = mutableMapOf<Long, JsonObject>()
        for (element in rows) {
            val row = element as? JsonObject ?: return null
            val id = when (endpoint) {
                FeeEndpoint.ITEMS -> row.long("id") ?: return null
                // This endpoint binds by masterid. Older adapters can return a distinct fee record ID.
                FeeEndpoint.DEPS -> targets.single().id
            }
            val target = requested[id] ?: return null
            if (("fillId" in row && row.long("fillId") != id) ||
                ("accountId" in row && row.long("accountId") != target.account) ||
                ("orderId" in row && row.long("orderId") != target.order)) return null
            if (bound.put(id, row) != null) return null
        }
        return bound
    }
}

internal enum class FeeIssue {
    HTTP_429, HTTP_423, HTTP_401, HTTP_403, UNSUPPORTED, TICKET, WAIT, CAPTCHA,
    BUSINESS, TIMEOUT, TRANSPORT, HTTP_ERROR, INVALID_MAPPING, MISSING, INVALID_AMOUNT
}

/** One instance per broker. Only the single history worker changes these bounded deadlines.
 * No timer, ticket storage, automatic replay, or cross-endpoint fallback. */
internal class FeeReadPolicy {
    private var allUntil = 0L
    private val reason = mutableMapOf<FeeEndpoint, FeeIssue>()
    private val until = mutableMapOf<FeeEndpoint, Long>()

    fun gauge(endpoint: FeeEndpoint, now: Long, pending: Int, flying: Int, conflict: Boolean): FeeGauge {
        val wait = (maxOf(allUntil, until[endpoint] ?: 0L) - now).coerceAtLeast(0L)
        val state = when {
            allUntil > now -> "RATE_LIMITED"
            wait > 0 -> when (reason[endpoint]) {
                FeeIssue.HTTP_401, FeeIssue.HTTP_403 -> "PERMISSION_DENIED"
                FeeIssue.HTTP_423 -> "LOCKED"
                FeeIssue.INVALID_MAPPING -> "INVALID_MAPPING"
                FeeIssue.UNSUPPORTED -> "UNSUPPORTED"
                FeeIssue.WAIT, FeeIssue.TICKET, FeeIssue.CAPTCHA -> "RATE_LIMITED"
                else -> "PAUSED"
            }
            conflict -> "INVALID_MAPPING"
            else -> "ACTIVE"
        }
        return FeeGauge(endpoint, state, pending, flying, if (conflict && wait == 0L) Long.MAX_VALUE else wait)
    }

    fun allowed(endpoint: FeeEndpoint, now: Long) = now >= allUntil && now >= (until[endpoint] ?: 0L)

    fun stop(endpoint: FeeEndpoint, issue: FeeIssue, now: Long, seconds: Double? = null, scopedWaitMs: Long? = null) {
        ApiDiagnostics.meter?.feeIssue(issue)
        if (issue == FeeIssue.INVALID_MAPPING) feeCount(FeeMetric.InvalidMapping)
        reason[endpoint] = issue
        val wait = seconds?.takeIf { it.isFinite() && it > 0 }?.let { ceil(it * 1000).toLong() }
        val duration = when (issue) {
            FeeIssue.HTTP_429 -> scopedWaitMs ?: maxOf(FEE_HOUR_MS, wait ?: 0L)
            FeeIssue.CAPTCHA -> maxOf(FEE_HOUR_MS, wait ?: 0L)
            FeeIssue.TICKET, FeeIssue.WAIT -> wait ?: FEE_HOUR_MS
            FeeIssue.HTTP_401, FeeIssue.HTTP_403, FeeIssue.HTTP_423, FeeIssue.UNSUPPORTED,
            FeeIssue.INVALID_MAPPING -> Long.MAX_VALUE
            else -> FEE_FAILURE_PAUSE_MS
        }
        val deadline = if (now > Long.MAX_VALUE - duration) Long.MAX_VALUE else now + duration
        if (issue == FeeIssue.HTTP_429) allUntil = maxOf(allUntil, deadline)
        else until[endpoint] = maxOf(until[endpoint] ?: 0L, deadline)
    }

    fun failure(endpoint: FeeEndpoint, status: Int, now: Long, scopedWaitMs: Long? = null) {
        val issue = when (status) {
            429 -> FeeIssue.HTTP_429
            423 -> FeeIssue.HTTP_423
            401 -> FeeIssue.HTTP_401
            403 -> FeeIssue.HTTP_403
            404, 405, 501 -> FeeIssue.UNSUPPORTED
            0 -> FeeIssue.TRANSPORT
            else -> FeeIssue.HTTP_ERROR
        }
        stop(endpoint, issue, now, scopedWaitMs = scopedWaitMs)
    }

    fun decode(batch: FeeBatch, response: JsonElement, now: Long): Map<Long, JsonObject>? {
        val error = feeError(response)
        if (error != null) {
            val issue = when {
                error.bool("p-captcha") == true -> FeeIssue.CAPTCHA
                error.ticket() != null -> FeeIssue.TICKET
                error.hasTicket() -> FeeIssue.WAIT
                penalty(200, error) != null -> FeeIssue.WAIT
                else -> FeeIssue.BUSINESS
            }
            stop(batch.endpoint, issue, now, error.str("p-time")?.toDoubleOrNull())
            return null
        }
        val rows = (response as? JsonArray)?.let(batch::bind)
        if (rows == null) stop(batch.endpoint, FeeIssue.INVALID_MAPPING, now)
        return rows
    }
}

internal fun feeError(response: JsonElement): JsonObject? = when (response) {
    is JsonObject -> response
    is JsonArray -> response.firstNotNullOfOrNull { element ->
        (element as? JsonObject)?.takeIf { row ->
            row.hasTicket() ||
                "errorText" in row || "errorCode" in row || "failureReason" in row || "error" in row
        }
    }
    else -> null
}
