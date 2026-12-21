package com.unitrading.tradovate

import io.ktor.client.*
import com.unitrading.broker.createBrokerHttpClient
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import io.ktor.utils.io.readRemaining
import kotlinx.io.readString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.*

interface TradovateWire {
    suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject? = null): JsonElement
    suspend fun socket(url: String): TradovateWireSocket
    fun close()
}
interface TradovateWireSocket {
    suspend fun send(text: String)
    suspend fun receive(): String?
    suspend fun close()
}
class TradovateRemoteException(val status: Int, message: String) : Exception(message) {
    // Only durations cross the transport boundary, never raw headers, bodies or ticket values.
    internal var retryAfterMs: Long? = null
    internal var penaltyMs: Long? = null
    internal var scopedWaitMs: Long? = null
    // Only for reads stopped locally before hand-off. Never set on a server rejection.
    internal var unsentRoute: String? = null
    internal var limitedRoute: String? = null
}

internal fun retryAfterMillis(value: String?, serverDate: String?): Long? {
    val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (text.all { it in '0'..'9' }) return (text.toLongOrNull() ?: Long.MAX_VALUE)
        .coerceAtMost(Long.MAX_VALUE / 1000) * 1000
    val target = runCatching { text.fromHttpToGmtDate().timestamp }.getOrNull() ?: return null
    val origin = runCatching { serverDate?.fromHttpToGmtDate()?.timestamp }.getOrNull()
        ?: kotlin.time.Clock.System.now().toEpochMilliseconds()
    return (target - origin).takeIf { it > 0L }
}

private val writeRoutes = setOf("order/placeorder", "order/placeoso", "order/placeoco",
    "order/modifyorder", "order/cancelorder", "order/liquidateposition")

/** Authentication and renewal stay on this host for every environment; a login's hosts never change it. */
private const val AUTH_URL = "https://live.tradovateapi.com/v1"

internal fun tradovateRequestUrl(hosts: TradovateHosts, path: String): String {
    require(path.matches(Regex("[a-zA-Z]+/[a-zA-Z]+(?:\\?[^#\\r\\n]*)?")))
    val endpoint = path.substringBefore('?')
    val base = if (endpoint in setOf("auth/me", "auth/renewaccesstoken")) AUTH_URL else {
        require(!endpoint.startsWith("auth/")) { "不支持的认证端点" }
        require(allowedTradovateHost(hosts.api)) { "不支持的交易主机" }
        hosts.restUrl
    }
    return "$base/$path"
}

internal suspend fun TradovateWire.dispatchRest(hosts: TradovateHosts, token: String, method: String, path: String,
    body: JsonObject?, meter: ApiMeter?, tag: Tag?, owner: Any, budget: ApiBudget? = null,
    sequence: Long? = null): JsonElement {
    val label = tag ?: if (ApiRequestLog.enabled) apiTag(false, path) else null
    val attempt = if (label != null && (meter != null || ApiRequestLog.enabled))
        Attempt(meter, label, owner, "$method $path", body, budget) else null
    var routePenalty = false
    try {
        val result = if (this is KtorTradovateWire) measuredRequest(hosts, token, method, path, body, attempt) { status, data ->
            if (data.hasTicket()) {
                routePenalty = true
                budget?.observe(sequence, safeRoute(path), status, data)
            }
        }
        else request(hosts, token, method, path, body).also {
            attempt?.response(200, if (path.startsWith("fillFee/")) feeError(it) else it as? JsonObject)
        }
        val penalty = when {
            result is JsonObject -> result.takeIf { it.hasTicket() }
            result is JsonArray && (riskEndpoint(path) || path.startsWith("fillFee/")) ->
                result.firstOrNull { it is JsonObject && it.hasTicket() } as? JsonObject
            else -> null
        }
        if (penalty != null) {
            budget?.observe(sequence, safeRoute(path), 200, penalty)
            // Typed readers keep the structured payload. A ticket never acknowledges an order.
            if (!riskEndpoint(path) && path != BALANCE_PATH && !path.startsWith("fillFee/"))
                throw TradovateRemoteException(PENALTY_STATUS, "券商对该接口施加了时间惩罚").also { it.limitedRoute = safeRoute(path) }
        }
        // Malformed penalty fields are not grounds for a login pause. They also
        // must never turn an ambiguous write acknowledgement into a success.
        if (path in writeRoutes && result is JsonObject && ("p-ticket" in result || "p-time" in result))
            throw TradovateRemoteException(0, "交易回执包含无效限流字段，请核对指令状态")
        return result
    } catch (error: Throwable) {
        if (routePenalty && error is TradovateRemoteException && error.status !in listOf(401, 403)) {
            error.limitedRoute = safeRoute(path)
        }
        // Raw HTTP status only. Do not promote error text or a business refusal to a user lock.
        if (error is TradovateRemoteException && error.status == 429) {
            val standard = path.startsWith("auth/") || standardLimitHost(hosts.api)
            val rule = restriction429(standard, error.retryAfterMs, error.penaltyMs, true)
            if (!rule.login) error.limitedRoute = safeRoute(path)
            if (!rule.hourFromLastCall) error.scopedWaitMs = rule.routeMs ?: rule.serverWaitMs
            budget?.observe(sequence, safeRoute(path), 429, standardHost = standard,
                retryAfterMs = error.retryAfterMs, penaltyMs = error.penaltyMs)
        }
        attempt?.failure(error)
        throw error
    }
}

class KtorTradovateWire : TradovateWire {
    private val client = createBrokerHttpClient {
        followRedirects = false
        install(WebSockets)
        install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 15_000 }
    }
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        val meter = ApiDiagnostics.meter
        val tag = meter?.let { apiTag(false, path).also { label -> meter.start(label, true) } }
        return dispatchRest(hosts, token, method, path, body, meter, tag, this)
    }

    internal suspend fun measuredRequest(hosts: TradovateHosts, token: String, method: String, path: String,
        body: JsonObject?, attempt: Attempt?, onPenalty: suspend (Int, JsonObject) -> Unit = { _, _ -> }): JsonElement {
        require(path.matches(Regex("[a-zA-Z]+/[a-zA-Z]+(?:\\?[^#\\r\\n]*)?")))
        var bodyReceived = false
        val balanceRead = path == BALANCE_PATH && kotlinx.coroutines.currentCoroutineContext()[BalanceRead] != null
        try {
            val response = client.request(tradovateRequestUrl(hosts, path)) {
                this.method = HttpMethod.parse(method)
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                if (body != null) setBody(body.toString())
            }
            val configuration = riskEndpoint(path)
            if (response.status.value !in 200..299) {
                // Ktor's non-streaming request has already buffered the reply.
                val text = runCatching { response.bodyAsChannel().readRemaining(16384L).readString() }.getOrNull()
                val details = text?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                attempt?.response(response.status.value, details, message = if (details == null) text else null)
                // A raw 429 is handled once by dispatchRest. Other errors may also include a route penalty.
                if (response.status.value == 429) throw TradovateRemoteException(429, "HTTP 429 · $BROKER_LIMIT_MESSAGE").also {
                    it.retryAfterMs = retryAfterMillis(response.headers[HttpHeaders.RetryAfter], response.headers[HttpHeaders.Date])
                    it.penaltyMs = details?.penaltyMs()
                }
                if (details != null) onPenalty(response.status.value, details)
                if (configuration) riskFailure(response.status.value, details, path)?.let { throw it }
            }
            if (response.status.value in 300..399) throw TradovateRemoteException(response.status.value, "Tradovate HTTP ${response.status.value}：服务器要求改用其他地址，请重新登录")
            if (response.status.value !in 200..299) throw TradovateRemoteException(response.status.value, "Tradovate HTTP ${response.status.value}，请检查授权、连接或请求频率")
            val text = response.bodyAsText()
            bodyReceived = true
            require(text.length <= 8_000_000) { "服务端响应过大" }
            val emergency = kotlinx.coroutines.currentCoroutineContext()[FlattenExecution] != null
            val data = if (emergency && text.isBlank() && path == "order/liquidateposition") JsonObject(emptyMap())
                else Json.parseToJsonElement(text)
            val fee = path.startsWith("fillFee/")
            attempt?.response(response.status.value, if (fee) feeError(data) else data as? JsonObject)
            val error = (data as? JsonObject)?.str("errorText")
            // Preserve the structured response for the endpoint-specific handling in the broker.
            if (!error.isNullOrBlank() && (data as? JsonObject)?.hasTicket() != true && !configuration && !fee && !balanceRead && path != "order/dryrun" &&
                path !in writeRoutes) throw TradovateRemoteException(400, safeMessage(error))
            return data
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: RiskReadFailure) { throw failure }
        catch (remote: TradovateRemoteException) { throw remote }
        catch (error: Exception) {
            attempt?.failure(error, invalidResponse = bodyReceived)
            // The internal worker classifies timeouts without retaining the exception or its URL.
            if ((balanceRead || riskEndpoint(path) || kotlinx.coroutines.currentCoroutineContext()[FeeBatch] != null) && error.isRequestTimeout()) throw error
            if (balanceRead && bodyReceived) throw InvalidBalanceResponse()
            throw TradovateRemoteException(0, "Tradovate 请求未取得确定结果；请核对服务端状态，勿重复提交")
        }
    }
    override suspend fun socket(url: String): TradovateWireSocket {
        require(allowedTradovateSocket(url))
        val session = client.webSocketSession { url(url) }
        return object : TradovateWireSocket {
            override suspend fun send(text: String) { session.send(Frame.Text(text)) }
            override suspend fun receive(): String? {
                while (true) {
                    val frame = session.incoming.receiveCatching().getOrNull() ?: return null
                    if (frame is Frame.Text) return frame.readText()
                    if (frame is Frame.Close) return null
                }
            }
            override suspend fun close() { session.close() }
        }
    }
    override fun close() { client.close() }
}
