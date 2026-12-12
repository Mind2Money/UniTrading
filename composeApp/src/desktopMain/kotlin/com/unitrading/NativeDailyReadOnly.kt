package com.unitrading

import com.unitrading.app.SnapshotCandleCacheStore
import com.unitrading.broker.NativeFuturesMode
import com.unitrading.broker.Timeframe
import com.unitrading.broker.nativeFuturesProduct
import com.unitrading.tradovate.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.time.LocalDate

/** This entry point has no order transport, even when the selected saved environment is live. */
private class DiagnosticMarketWire(private val demandHosts: TradovateHosts,
    private val upstream: TradovateWire = KtorTradovateWire()) : TradovateWire {
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        val endpoint = path.substringBefore('?')
        val reads = setOf("auth/me", "auth/renewaccesstoken", "account/list", "contract/item", "contract/find", "contract/suggest",
            "contract/finds", "contract/deps", "contract/ldeps", "contractMaturity/item", "contractMaturity/items", "contractMaturity/deps",
            "tradingSession/ldeps", "tradingSession/deps", "product/item", "product/find", "product/list", "product/suggest",
            "exchange/list", "exchange/item", "currency/item", "fillPair/list", "fill/items", "order/items", "fillFee/deps")
        require(hosts == demandHosts && (method == "GET" && endpoint in reads ||
            method == "POST" && endpoint == "cashBalance/getcashbalancesnapshot"))
        return upstream.request(hosts, token, method, path, body)
    }
    override suspend fun socket(url: String): TradovateWireSocket {
        require(url == demandHosts.socketUrl || url == demandHosts.marketUrl)
        val channel = upstream.socket(url)
        return object : TradovateWireSocket by channel {
            override suspend fun send(text: String) {
                require(text.substringBefore('\n') in setOf("[]", "authorize", "user/syncrequest", "md/subscribequote",
                    "md/unsubscribequote", "md/getChart", "md/cancelChart"))
                channel.send(text)
            }
        }
    }
    override fun close() = upstream.close()
}

internal suspend fun nativeDailyReadOnly(disk: DesktopSnapshotStore, symbol: String, first: String, last: String,
    environment: String): JsonObject {
    val env = TradovateEnvironment.valueOf(environment.uppercase())
    require(nativeFuturesProduct(symbol) != null)
    val start = LocalDate.parse(first).toEpochDay() * Timeframe.D1.millis
    val end = LocalDate.parse(last).plusDays(1).toEpochDay() * Timeframe.D1.millis
    require(end > start && end - start <= 366L * Timeframe.D1.millis)
    fun blocked(reason: String) = buildJsonObject {
        put("status", "BLOCKED"); put("reason", reason); put("environment", env.name)
        put("symbol", symbol); put("from", first); put("through", last); put("sentOrderRequests", 0)
    }
    val session = runCatching {
        val json = Json { ignoreUnknownKeys = true }
        val saved = DesktopCredentialStore().read() ?: return@runCatching null
        json.parseToJsonElement(saved).jsonObject["sessions"]?.jsonArray?.mapNotNull {
            runCatching { json.decodeFromJsonElement(TradovateSession.serializer(), it) }.getOrNull()
        }?.firstOrNull { it.environment == env }
    }.getOrNull() ?: return blocked("NO_USABLE_SAVED_SESSION")
    // Read the application's cache but keep diagnostic writes private to this invocation.
    val overlay = java.util.concurrent.ConcurrentHashMap<String, String>()
    val local = SnapshotCandleCacheStore(disk)
    val store = object : CandleCacheStore {
        override suspend fun read(key: String) = overlay[key] ?: local.read(key)
        override suspend fun write(key: String, value: String) { overlay[key] = value }
    }
    val broker = TradovateBroker(session, DiagnosticMarketWire(session.hosts), candleCacheStore = store)
    return try {
        withTimeoutOrNull(240_000) {
            broker.connect()
            broker.configureNativeFutures(NativeFuturesMode.UNADJUSTED, false)
            broker.watch(symbol, Timeframe.D1)
            while (broker.nativeStatus(symbol)?.active == null) delay(200)
            val data = broker.compareNativeDaily(symbol, start, end)
            JsonObject(data + mapOf("environment" to JsonPrimitive(env.name), "sentOrderRequests" to JsonPrimitive(0)))
        } ?: blocked("READ_ONLY_TIMEOUT")
    } catch (error: Exception) {
        blocked("READ_ONLY_" + error.javaClass.simpleName)
    } finally { broker.disconnect() }
}
