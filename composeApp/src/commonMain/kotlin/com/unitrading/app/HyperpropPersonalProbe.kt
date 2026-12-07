package com.unitrading.app

import com.unitrading.broker.createBrokerHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.random.Random
import kotlin.time.Clock

internal data class HyperpropAccountCheck(val id: String, val number: String, val firm: String?, val balance: String?, val accountType: String? = null, val markets: Set<String>? = null) {
    /** Two server-provided indicators identify a Hyperprop practice account. */
    val isPractice: Boolean get() = number.startsWith("PRACTICE-", ignoreCase = true) &&
        (accountType?.lowercase() in setOf("practice", "demo", "sandbox") ||
            (accountType?.equals("evaluation", ignoreCase = true) == true && firm?.equals("Hyperprop Practice", ignoreCase = true) == true))
    /** HDL perpetuals must not be mistaken for CME dated contracts. Null means the server omitted market data. */
    val onlyPerpetualMarkets: Boolean get() = markets?.let { it.none { market -> market.uppercase() in setOf("FUTURES", "CME", "CBOT", "NYMEX", "COMEX") } } == true
}
internal data class HyperpropCheck(val scope: String, val accounts: List<HyperpropAccountCheck>)
internal data class HyperpropPendingOrder(val id: String, val accountId: String, val contract: String, val side: String, val type: String, val quantity: String, val price: String?, val filledQuantity: String? = null)
internal data class HyperpropCommand(val id: String, val status: String, val succeeded: Boolean? = null)
internal class HyperpropConnectionException(message: String) : Exception(message)
internal class HyperpropRejectedException(message: String) : Exception(message)
private fun JsonObject.stringValue(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.dataObject(): JsonObject = (this["data"] as? JsonObject) ?: this

/** An account must be positively identified as Traders Launch, not merely be a practice/evaluation account. */
internal fun isTradersLaunchOrganization(name: String?, slug: String?): Boolean {
    fun normalized(value: String?) = value?.lowercase()?.filter { it in 'a'..'z' || it in '0'..'9' }
    val known = setOf("traderslaunch", "traderslaunchllc")
    return normalized(name) in known || normalized(slug) in known
}

internal fun parseHyperpropSession(text: String): JsonObject {
    val root = Json.parseToJsonElement(text).jsonObject
    if ("success" in root) require((root["success"] as? JsonPrimitive)?.booleanOrNull == true) { "会话请求未成功" }
    return if ("data" in root) root["data"] as? JsonObject ?: error("会话数据缺失") else root
}

internal fun parseHyperpropCheck(sessionText: String, accountsText: String): HyperpropCheck {
    val session = parseHyperpropSession(sessionText)
    require(session.stringValue("session_type") == "personal_api_key") { "会话类型不匹配" }
    val scope = session.stringValue("scope")?.takeIf { it == "read" || it == "trade" } ?: error("会话权限不可识别")
    val allowed = session["account_ids"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: error("未返回授权账户")
    // A session may carry the organization mapping even when individual account rows omit it.
    val sessionOrganizations = (session["organizations"] as? JsonArray).orEmpty().mapNotNull { entry ->
        val org = entry as? JsonObject ?: return@mapNotNull null
        val ids = (org["account_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return@mapNotNull null
        if (isTradersLaunchOrganization(org.stringValue("name"), org.stringValue("slug"))) ids else null
    }.flatten().toSet()
    val result = Json.parseToJsonElement(accountsText).jsonObject
    require((result["success"] as? JsonPrimitive)?.booleanOrNull == true) { "账户读取失败" }
    val accounts = result["data"]?.jsonArray?.map { entry ->
        val item = entry.jsonObject
        val id = item.stringValue("id") ?: error("账户 ID 缺失")
        require(id in allowed) { "服务器返回未授权账户" }
        val markets = item["markets"]?.let { marketData ->
            require(marketData is JsonArray) { "账户市场格式错误" }
            marketData.map { (it as? JsonPrimitive)?.contentOrNull ?: error("账户市场格式错误") }.toSet()
        }
        val organization = item["organization"] as? JsonObject
        val name = organization?.stringValue("name")
        val slug = organization?.stringValue("slug")
        val identified = if (name != null || slug != null) isTradersLaunchOrganization(name, slug) else id in sessionOrganizations
        HyperpropAccountCheck(id, item.stringValue("account_number") ?: id,
            name ?: if (identified) "Traders Launch" else null, item.stringValue("current_balance"), item.stringValue("account_type"), markets) to identified
    } ?: error("账户列表缺失")
    require(accounts.map { it.first.id }.distinct().size == accounts.size) { "账户列表包含重复项" }
    return HyperpropCheck(scope, accounts.filter { it.second }.map { it.first })
}

internal fun parseHyperpropPending(text: String, accountId: String): List<HyperpropPendingOrder> {
    val result = Json.parseToJsonElement(text).jsonObject
    require((result["success"] as? JsonPrimitive)?.booleanOrNull == true) { "挂单读取失败" }
    return result["data"]?.jsonArray?.mapNotNull { value ->
        val row = value.jsonObject
        if (row.stringValue("account_id") != accountId || row.stringValue("status") !in setOf("pending", "working", "partially_filled")) return@mapNotNull null
        HyperpropPendingOrder(row.stringValue("id") ?: error("订单缺少 ID"), accountId,
            row.stringValue("contract") ?: error("订单缺少合约"), row.stringValue("side") ?: "?",
            row.stringValue("order_type") ?: "?", row.stringValue("quantity") ?: "?",
            row.stringValue("limit_price") ?: row.stringValue("stop_price"), row.stringValue("filled_quantity"))
    } ?: error("挂单列表缺失")
}

internal fun hyperpropOrderBody(accountId: String, contract: String, side: String, kind: String, quantity: Int, price: String): JsonObject {
    require(accountId.isNotBlank()) { "请选择账户" }
    require(contract.matches(Regex("[A-Z]{1,8}[FGHJKMNQUVXZ][0-9]{1,2}"))) { "请输入到期合约，例如 MESZ6（不能使用连续合约）" }
    require(side in setOf("buy", "sell") && kind in setOf("market", "limit", "stop")) { "订单类型错误" }
    require(quantity in 1..1000000) { "数量必须为 1 至 1000000 张" }
    val priceValue = if (kind == "market") null else {
        require(price.matches(Regex("[0-9]{1,10}(\\.[0-9]{1,8})?")) && price.toDoubleOrNull()?.let { it > 0 } == true) { "请输入有效价格" }
        Json.parseToJsonElement(price)
    }
    return buildJsonObject {
        put("account_id", accountId); put("contract", contract); put("side", side); put("order_type", kind); put("quantity", quantity)
        if (priceValue != null) put("price", priceValue)
    }
}

/** Ephemeral personal session: no credential persistence and no automatic command retries. */
internal class HyperpropPersonalSession private constructor(private val client: HttpClient, private val key: String,
    private var token: String, private var refreshAtMs: Long, val check: HyperpropCheck) {
    private val tokenLock = Mutex()
    private suspend fun bearer(): String = tokenLock.withLock {
        if (Clock.System.now().toEpochMilliseconds() < refreshAtMs) return@withLock token
        val response = client.post("https://api.hyperprop.com/trade/api-keys/session") {
            contentType(ContentType.Application.Json); setBody(buildJsonObject { put("api_key", key) }.toString())
        }
        require(response.status.value in 200..299) { "Hyperprop 会话续期失败" }
        val text = response.bodyAsText(); require(text.length <= 1_000_000)
        val session = parseHyperpropSession(text)
        require(session.stringValue("session_type") == "personal_api_key" && session.stringValue("scope") == check.scope) { "会话权限已变化" }
        val allowed = session["account_ids"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: error("会话账户不可用")
        require(check.accounts.all { it.id in allowed }) { "账户授权已变化" }
        val refreshed = session.stringValue("access_token")?.takeIf { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.code < 32 || c.code == 127 } } ?: error("会话令牌不可用")
        token = refreshed
        refreshAtMs = sessionRefreshAt(session)
        token
    }
    internal suspend fun read(path: String): JsonObject {
        val freshToken = bearer()
        val response = client.get("https://api.hyperprop.com$path") { bearerAuth(freshToken) }
        require(response.status.value in 200..299) { "读取失败 HTTP ${response.status.value}" }
        val text = response.bodyAsText(); require(text.length <= 4_000_000) { "响应过大" }
        return Json.parseToJsonElement(text).jsonObject
    }
    suspend fun pending(accountId: String): List<HyperpropPendingOrder> {
        require(check.accounts.any { it.id == accountId })
        return parseHyperpropPending(read("/trade/orders/pending").toString(), accountId)
    }
    internal suspend fun command(path: String, body: JsonObject, idempotencyKey: String? = null): HyperpropCommand {
        require(check.scope == "trade") { "密钥只有只读权限" }
        require(path in setOf("/trade/order", "/trade/order/cancel", "/trade/order/modify", "/trade/position/set-bracket", "/trade/order/detach-bracket")) { "不支持的交易操作" }
        // Every click has a unique key; the HTTP client makes one attempt only. A timeout remains unknown.
        val requestId = idempotencyKey?.takeIf { it.isNotBlank() && it.length <= 255 && it.none { c -> c.code < 32 || c.code == 127 } }
            ?: Random.Default.nextBytes(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val freshToken = bearer()
        val response = client.post("https://api.hyperprop.com$path") {
            bearerAuth(freshToken); contentType(ContentType.Application.Json); header("x-idempotency-key", requestId); setBody(body.toString())
        }
        if (response.status.value in setOf(400, 401, 403, 404, 422, 429))
            throw HyperpropRejectedException("Hyperprop 拒绝了请求（HTTP ${response.status.value}），请检查账户权限、合约和限频。")
        require(response.status.value in 200..299) { "请求结果未确认" }
        val text = response.bodyAsText(); require(text.length <= 1_000_000) { "响应过大" }
        val root = Json.parseToJsonElement(text).jsonObject
        if ((root["success"] as? JsonPrimitive)?.booleanOrNull == false)
            throw HyperpropRejectedException("Hyperprop 未接受请求，请检查账户权限和订单参数。")
        val data = root.dataObject()
        if (path == "/trade/position/set-bracket" || path == "/trade/order/detach-bracket") {
            require((root["success"] as? JsonPrimitive)?.booleanOrNull == true) { "保护操作结果未确认" }
            if (path == "/trade/position/set-bracket") {
                require(data["stop_loss_orders"] is JsonArray && data["take_profit_orders"] is JsonArray) { "保护操作结果不完整" }
            } else require(data["order"] is JsonObject) { "保护操作结果不完整" }
            return HyperpropCommand("", "Hyperprop 已返回结果，正在核对保护单", true)
        }
        require((data["accepted"] as? JsonPrimitive)?.booleanOrNull == true) { "命令未被受理" }
        val id = data.stringValue("command_id")?.takeIf { it.matches(Regex("[a-fA-F0-9-]{32,36}")) } ?: error("命令 ID 缺失")
        repeat(8) {
            delay(500)
            val status = read("/trade/commands/$id").dataObject()
            when (status.stringValue("status")) {
                "succeeded" -> return HyperpropCommand(id, "服务器已处理；请刷新订单和持仓核对", true)
                "failed" -> {
                    val error = status.stringValue("error")
                    val reason = if (error?.contains("Account does not have access to the CME market", ignoreCase = true) == true)
                        "账户没有 CME 市场权限，请选择有 CME 权限的账户" else "服务器处理失败；请到 Hyperprop 核对"
                    return HyperpropCommand(id, reason, false)
                }
            }
        }
        return HyperpropCommand(id, "仍在处理，请到 Hyperprop 核对后再操作")
    }
    suspend fun submit(accountId: String, contract: String, side: String, kind: String, quantity: Int, price: String): HyperpropCommand {
        val account = check.accounts.firstOrNull { it.id == accountId } ?: error("账户未授权")
        require(!account.onlyPerpetualMarkets) { "当前账户仅支持永续合约，请选择 CME 期货账户" }
        return command("/trade/order", hyperpropOrderBody(accountId, contract, side, kind, quantity, price))
    }
    suspend fun cancel(order: HyperpropPendingOrder): HyperpropCommand {
        require(check.accounts.any { it.id == order.accountId }) { "账户未授权" }
        return command("/trade/order/cancel", buildJsonObject { put("account_id", order.accountId); put("order_id", order.id) })
    }
    fun close() = client.close()
    companion object {
        suspend fun connect(input: String, clientFactory: () -> HttpClient = {
            createBrokerHttpClient { followRedirects = false; install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 15_000 } }
        }): HyperpropPersonalSession {
            val key = input.trim()
            if (!(key.startsWith("hpp_") && key.length in 8..512 && key.none { it.isWhitespace() || it.code < 32 || it.code == 127 }))
                throw HyperpropConnectionException("请输入完整的 Hyperprop 个人密钥（以 hpp_ 开头）。")
            val client = clientFactory()
            var stage = "身份验证"
            try {
                val response = client.post("https://api.hyperprop.com/trade/api-keys/session") {
                    contentType(ContentType.Application.Json); setBody(buildJsonObject { put("api_key", key) }.toString())
                }
                if (response.status.value !in 200..299) throw HyperpropConnectionException(when (response.status.value) {
                    401 -> "身份验证失败（HTTP 401）：请检查密钥是否完整、有效。"
                    403 -> "身份验证被拒绝（HTTP 403）：请检查账户及密钥权限。"
                    429 -> "请求过于频繁（HTTP 429）：请稍后重试。"
                    else -> "身份验证失败（HTTP ${response.status.value}）：请检查网络或稍后重试。"
                })
                val sessionText = response.bodyAsText(); require(sessionText.length <= 1_000_000)
                val data = parseHyperpropSession(sessionText)
                val token = data.stringValue("access_token")?.takeIf { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.code < 32 || c.code == 127 } } ?: error("缺少会话令牌")
                stage = "读取账户"
                val accounts = client.get("https://api.hyperprop.com/trade/accounts") { bearerAuth(token) }
                if (accounts.status.value !in 200..299) throw HyperpropConnectionException("读取账户失败（HTTP ${accounts.status.value}）：请检查账户权限或稍后重试。")
                val accountsText = accounts.bodyAsText(); require(accountsText.length <= 4_000_000)
                val check = parseHyperpropCheck(sessionText, accountsText)
                if (check.accounts.isEmpty()) throw HyperpropConnectionException("没有找到可确认属于 Traders Launch 的账户。Hyperprop 自带模拟账户不会显示；请检查该密钥的账户归属。")
                return HyperpropPersonalSession(client, key, token, sessionRefreshAt(data), check)
            } catch (cancel: CancellationException) { client.close(); throw cancel }
            catch (e: HyperpropConnectionException) { client.close(); throw e }
            catch (_: Exception) { client.close(); throw HyperpropConnectionException("$stage 未完成：请检查网络或稍后重试；未发送订单。") }
        }
    }
}

private fun sessionRefreshAt(session: JsonObject): Long {
    val seconds = session.stringValue("expires_in")?.toLongOrNull()?.takeIf { it in 1..86_400 } ?: 60L
    val refreshIn = (seconds * 1_000L - 30_000L).coerceAtLeast(1_000L)
    return Clock.System.now().toEpochMilliseconds() + refreshIn
}
