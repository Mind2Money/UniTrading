package com.unitrading.tradovate

import com.unitrading.broker.*
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow

// Route names are constants, never URL fragments supplied by a peer.
internal val marketMetadataRoutes = setOf(
    "contract/suggest", "contract/ldeps", "tradingSession/ldeps", "contractMaturity/deps",
    "contractMaturity/items", "contract/item", "contractMaturity/item", "product/item", "currency/item",
)
private val routes = buildSet {
    addAll("authorize auth/renewaccesstoken auth/me user/syncrequest account/list fillPair/list fill/items order/items fillFee/deps fillFee/items cashBalance/getcashbalancesnapshot".split(' '))
    addAll(listOf("$LIMITS/deps", "$LIMITS/ldeps", "$PARAMETERS/deps"))
    addAll(marketMetadataRoutes)
    addAll("md/getChart md/cancelChart md/subscribequote md/unsubscribequote md/subscribeDOM md/unsubscribeDOM".split(' '))
    addAll("order/dryrun order/placeorder order/placeoco order/placeoso order/modifyorder order/cancelorder order/liquidateposition".split(' '))
}

internal fun safeRoute(path: String) = path.substringBefore('?').takeIf { it in routes } ?: "other"

internal fun apiTag(ws: Boolean, path: String, source: ApiSource? = null, retry: Boolean = false,
    chart: JsonObject? = null, purpose: ChartPurpose = ChartPurpose.HISTORY): Tag {
    val name = safeRoute(path)
    val origin = source ?: when {
        name == "other" -> ApiSource.OTHER
        name == "authorize" || name.startsWith("auth/") -> ApiSource.AUTH
        name.startsWith("md/") -> ApiSource.MARKET
        riskEndpoint(name) -> ApiSource.RISK_CONFIG
        name == "order/dryrun" -> ApiSource.CAPACITY
        name == "fillFee/items" || name == "fillFee/deps" -> ApiSource.TRADE_HISTORY
        name == "contract/suggest" || (name.startsWith("order/") && name != "order/items") -> ApiSource.USER
        name.endsWith("/ldeps") || name == "contractMaturity/deps" -> ApiSource.MATCH
        else -> ApiSource.ACCOUNT
    }
    val route = Route(if (ws) "WS" else "REST", name)
    if (name != "md/getChart") return Tag(route, origin, retry = retry)
    val description = chart?.get("chartDescription") as? JsonObject
    val frame = when {
        description == null -> "UNKNOWN"
        description.str("elementSizeUnit") == "Range" -> "RANGE"
        description.str("elementSizeUnit") == "Seconds" -> "SECONDS"
        description.str("underlyingType") == "DailyBar" -> "DAILY"
        description.str("underlyingType") != "MinuteBar" -> "UNKNOWN"
        description.long("elementSize") == 1L -> "M1"
        else -> "OTHER_MINUTES"
    }
    return Tag(route, origin, "$frame/$purpose", retry)
}

internal enum class ChartPurpose { LIVE, LIVE_HISTORY, HISTORY, GAP, PRELOAD }

// Equal wire parameters within one client. Only a non-exported numeric fingerprint survives.
internal fun fingerprint(owner: Any, path: String, body: JsonObject?): Long {
    var hash = owner.hashCode().toLong()
    fun mix(text: String) { for (ch in text) hash = hash * 1000003L + ch.code }
    mix(path)
    fun visit(value: JsonElement) {
        when (value) {
            is JsonObject -> {
                mix("{")
                for (key in value.keys.sorted()) {
                    if (key == "p-ticket") continue
                    mix("|${key.length}:$key=")
                    visit(value.getValue(key))
                }
                mix("}")
            }
            is JsonArray -> { mix("["); value.forEach { visit(it); mix(",") }; mix("]") }
            is JsonPrimitive -> mix(value.toString())
        }
    }
    if (body != null) visit(body)
    return hash
}

private val ratePhrases = listOf("too many requests", "toomanyrequests", "ratelimit", "rate limit", "rate_limit",
    "throttl", "request limit", "requestlimit", "too many simultaneous", "request frequency", "time penalty",
    "too many chart", "exceeded the number of requests", "请求过于频繁", "限流")
private val messageKeys = listOf("p-time", "errorText", "errorCode", "failureText", "failureReason", "rejectReason", "message", "error")
internal fun penalty(status: Int, data: JsonObject?, text: String? = null): Signal? {
    val ticket = data?.ticket() != null
    val seconds = data?.str("p-time")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    val captcha = data?.bool("p-captcha")
    if (status in 200..299 && !ticket && captcha != true && text == null &&
        (data == null || messageKeys.none { it in data })) return null
    val message = listOfNotNull(text, data?.str("errorText"), data?.str("errorCode"), data?.str("failureText"),
        data?.str("failureReason"), data?.str("rejectReason"), data?.str("message"), data?.str("error")).joinToString(" ") { it.take(512) }.lowercase()
    val reason = when {
        "simultaneous chart" in message -> "simultaneous-chart"
        status == 429 || status == 423 -> "status"
        ticket || (seconds ?: 0.0) > 0 || captcha == true -> "penalty"
        ratePhrases.any { it in message } -> "rate-message"
        else -> return null
    }
    return Signal(status, ticket, seconds, captcha, reason)
}

private fun Signal.category(ws: Boolean): String = when {
    !ws && status == 429 -> "HTTP_429"
    !ws && status == 423 -> "HTTP_423"
    // Preserve the broker's chart-specific reason alongside the raw transport status.
    ws && status == 429 && reason == "simultaneous-chart" -> "WS_429+SIMULTANEOUS_CHART"
    ws && status == 429 -> "WS_429"
    ws && status == 423 -> "WS_423"
    reason == "simultaneous-chart" -> "SIMULTANEOUS_CHART"
    ws && (ticket || seconds != null || captcha == true || reason == "penalty") -> "WS_PENALTY"
    reason == "penalty" -> "REST_PENALTY"
    else -> "RATE_MESSAGE"
}

internal fun Throwable.isRequestTimeout() = this is TimeoutCancellationException || this is HttpRequestTimeoutException ||
    this is ConnectTimeoutException || this is SocketTimeoutException

internal class Attempt(private val meter: ApiMeter?, private val tag: Tag, owner: Any,
    path: String, body: JsonObject?, budget: ApiBudget? = null) {
    private val complete = ApiRequestLog.journal?.start(tag, budget)
    private val done = MutableStateFlow(false)
    private val subscriptionKey = if (meter == null) null else (body?.str("symbol") ?: chartSubscriptionKey(body?.get("subscriptionId")))?.hashCode()?.toLong()
    init { meter?.start(tag, false, if (tag.route.name == "authorize") null else fingerprint(owner, path, body)) }

    fun response(status: Int, data: JsonObject?, socket: Any? = null, message: String? = null, envelope: JsonObject? = null) {
        if (!done.compareAndSet(false, true)) return
        val business = tag.route.name == "order/dryrun" && status in 200..299 && quantityRefusal(data?.str("rejectReason"))
        val signal = if (envelope != null && ("p-ticket" in envelope || "p-captcha" in envelope || "p-time" in envelope ||
            "errorText" in envelope || "errorCode" in envelope)) {
            penalty(status, JsonObject(envelope + data.orEmpty()), message)
        } else if (business && data != null && !data.hasTicket())
            null else penalty(status, data, message)
        val failed = status !in 200..299 || signal != null || !data?.str("errorText").isNullOrBlank() ||
            data?.str("errorCode") != null || data?.str("failureReason")?.let { it != "Success" } == true ||
            data?.str("rejectReason")?.let { it != "Success" } == true
        val changes = if (meter == null || socket == null || failed) emptyList() else buildList {
            fun record(kind: String, key: Long?, add: Boolean) {
                if (key != null) add(Change(add, Subscription(socket, kind, key)))
            }
            when (val name = tag.route.name) {
                "md/subscribequote", "md/unsubscribequote" -> record("quote", subscriptionKey, name == "md/subscribequote")
                "md/subscribeDOM", "md/unsubscribeDOM" -> record("DOM", subscriptionKey, name == "md/subscribeDOM")
                "user/syncrequest" -> record("user", 0L, true)
                "md/getChart" -> {
                    val live = chartSubscriptionKey(data?.get("realtimeId"))
                    val history = chartSubscriptionKey(data?.get("historicalId"))
                    record("chart", live?.hashCode()?.toLong(), true)
                    if (history != live) record("history", history?.hashCode()?.toLong(), true)
                }
                "md/cancelChart" -> {
                    record("chart", subscriptionKey, false)
                    record("history", subscriptionKey, false)
                }
                else -> Unit
            }
        }
        val reason = signal?.category(tag.route.transport == "WS") ?: when {
            business -> "BUSINESS_REJECT"
            failed -> "REMOTE_REJECT"
            else -> null
        }
        complete?.invoke(status, reason ?: "RESPONSE")
        meter?.finish(tag, if (failed) Outcome.FAILED else Outcome.OK, signal, changes, reason)
    }

    fun failure(error: Throwable, invalidResponse: Boolean = false) {
        if (!done.compareAndSet(false, true)) return
        val result = when {
            error.isRequestTimeout() -> Outcome.TIMEOUT
            error is CancellationException -> Outcome.CANCELLED
            else -> Outcome.FAILED
        }
        val status = (error as? TradovateRemoteException)?.status ?: 0
        val signal = if (result == Outcome.FAILED && error is TradovateRemoteException) penalty(status, null, error.message) else null
        val reason = signal?.category(tag.route.transport == "WS") ?: when {
            result == Outcome.TIMEOUT -> "TIMEOUT"
            result == Outcome.CANCELLED -> "CANCELLED"
            invalidResponse -> "INVALID_RESPONSE"
            error is RiskReadFailure -> error.state.name
            status != 0 -> "REMOTE_REJECT"
            else -> "NETWORK"
        }
        complete?.invoke(status, reason)
        meter?.finish(tag, result, signal, emptyList(), reason)
    }
}

/** Keep non-Tradovate plugins and their coroutine contexts untouched. */
suspend fun BrokerPlugin.observedHistory(symbol: String, frame: Timeframe, from: Long, until: Long, source: ApiSource) =
    if (this is TradovateBroker) historyFrom(symbol, frame, from, until, source)
    else historicalRange(symbol, frame, from, until)
