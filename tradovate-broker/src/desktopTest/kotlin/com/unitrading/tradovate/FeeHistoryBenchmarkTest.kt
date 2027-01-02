package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

/** Real synchronisation, history worker, paced REST and account mapping. No live endpoints. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeeHistoryBenchmarkTest {
    @Test fun measuredHistory() = runTest(timeout = 5.minutes) {
        for (n in listOf(1, 10, 49, 50, 51, 100, 200, 500, 1000)) measure(n, "load")
        for (mode in listOf("multi", "reconnect", "resync", "update")) measure(100, mode)
        measure(3, "partial")
        measure(120, "first429")
        measure(120, "middle429")
    }

    private suspend fun TestScope.measure(n: Int, mode: String) {
        val f = FeeFixture(this, n, multi = mode == "multi")
        try {
            if (mode in setOf("reconnect", "resync", "update")) {
                f.connect()
                f.settle()
                assertEquals(n, f.fees().size)
                f.sent.clear()
                f.priceRevision = 1
            }
            val failAt = when (mode) { "first429" -> 1L; "middle429" -> 51L; else -> null }
            var rejectedAt = 0
            f.respond = { ids ->
                if (failAt in ids) {
                    rejectedAt = f.sent.size
                    throw TradovateRemoteException(429, "mock")
                }
                f.complete(ids)
            }
            val start = currentTime
            when (mode) {
                "reconnect" -> {
                    f.replaceSockets()
                    advanceTimeBy(3000)
                }
                "resync" -> f.broker.resynchronize()
                "update" -> {
                    // priceRevision changes *all* fills but only one delta was announced.
                    // Keep that event and explicitly request the authoritative global replacement.
                    f.invalidate()
                    f.broker.resynchronize()
                }
                else -> f.connect()
            }
            f.settle()
            val elapsed = currentTime - start
            val fees = f.fees()
            val trades = f.trades()
            val attempted = f.sent.flatMap { it.ids }
            assertEquals(attempted.distinct(), attempted)
            assertTrue(f.sent.zipWithNext().all { (a, b) -> b.at - a.at >= 100 })
            if (failAt == null) {
                assertEquals((1L..n.toLong()).toSet(), attempted.toSet())
                assertEquals((1L..n.toLong()).associateWith { f.expectedFee(it) }, fees)
                assertEquals(if (n == 1) 0 else (n + 1) / 2, trades.size)
                if (n > 1) {
                    assertEquals(fees.values.sumOf { it!! }, trades.sumOf { it.feesMicros!! })
                    assertTrue(trades.all { it.netPnlMicros == it.grossPnlMicros!! - it.feesMicros!! })
                }
            } else {
                assertTrue(rejectedAt > 0)
                assertNull(fees[failAt])
                assertTrue(trades.any { it.feesMicros == null && it.netPnlMicros == null })
            }
            val remaining = if (rejectedAt == 0) 0 else f.sent.size - rejectedAt
            assertTrue(f.sent.all { it.path == "fillFee/items?ids=" + it.ids.joinToString(",") && it.ids.size <= FILL_FEE_BATCH_SIZE })
            assertEquals(0, remaining)
            assertEquals(if (failAt == null) (n + FILL_FEE_BATCH_SIZE - 1) / FILL_FEE_BATCH_SIZE
                else if (mode == "first429") 1 else 2, f.sent.size)
            val net = trades.mapNotNull { it.netPnlMicros }
            println("FEE $mode $n ${f.sent.size} $elapsed $remaining ${fees.values.filterNotNull().size} ${fees.values.filterNotNull().sum()} ${net.size} ${net.sum()} ${trades.sumOf { it.grossPnlMicros!! }} ${f.sent.first().path.substringBefore('?')}")
            println("VALUES $mode/$n " + trades.sortedBy { it.id }.joinToString(",") { "${it.id}=${it.feesMicros}/${it.netPnlMicros}" })
        } finally { f.stop() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class FeeFixture(val test: TestScope, n: Int, multi: Boolean = false,
    organization: Boolean = false, verifiedHost: String? = null) {
    data class Sent(val at: Long, val path: String, val ids: List<Long>)
    val sent = mutableListOf<Sent>()
    var fake = MockTradovateWire()
    var priceRevision = 0
    var respond: suspend (List<Long>) -> JsonElement = { complete(it) }
    var writes: suspend (String, JsonObject?) -> JsonElement = { _, _ -> error("unexpected trade command") }
    private val worker = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job))
    private val wire = object : TradovateWire {
        override suspend fun socket(url: String) = fake.socket(url)
        override fun close() = fake.close()
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
            if (path.startsWith("fillFee/")) {
                assertEquals("GET", method)
                val ids = path.substringAfter('=').split(',').map { it.toLong() }
                sent += Sent(test.currentTime, path, ids)
                delay(20)
                return respond(ids)
            }
            if (method == "POST" && path.startsWith("order/")) return writes(path, body)
            return fake.request(hosts, token, method, path, body)
        }
    }
    val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-fee-history-token", null,
        42, "test", 4102444800000, hosts = TradovateEnvironment.DEMO.defaultHosts.let {
            if (organization) it.copy(api = "org.ninjatrader.com") else it
        }), wire, worker, now = { 1798589000000L + test.currentTime }, verifiedFillFeeItemsHost = verifiedHost,
            budgets = TradovateRequestBudgets(test.testScheduler.timeSource))
    private fun field(name: String) = broker.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(broker)
    init {
        val queue = field("restQueue")
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, test.testScheduler.timeSource)
        val fills = mutableListOf<JsonObject>()
        val pairs = mutableListOf<JsonObject>()
        val orders = mutableListOf<JsonObject>()
        fun fill(id: Int, buy: Boolean, qty: Int, account: Int) {
            val price = if (buy) 5500 else 5501
            orders += buildJsonObject {
                put("id", id); put("accountId", account); put("contractId", 200); put("ordStatus", "Filled")
            }
            fills += buildJsonObject {
                put("id", id); put("orderId", id); put("contractId", 200); put("qty", qty); put("price", price)
                put("active", true); put("action", if (buy) "Buy" else "Sell")
                put("timestamp", "2026-10-28T10:00:00Z")
            }
        }
        var id = 1
        while (id <= n) {
            val account = if (multi && id % 4 == 3) 101 else 100
            val legs = if (n - id == 2) 2 else 1
            fill(id, true, legs, account)
            for (leg in 1..legs) {
                // For n=1 the paired peer is unavailable. One eligible fee, no fictitious trade.
                if (id + leg <= n) fill(id + leg, false, 1, account)
                pairs += buildJsonObject {
                    put("id", pairs.size + 1); put("positionId", 90); put("buyFillId", id); put("sellFillId", id + leg)
                    put("qty", 1); put("buyPrice", 5500); put("sellPrice", 5501); put("active", true)
                }
            }
            id += legs + 1
        }
        fake.snapshot = JsonObject(fake.snapshot + mapOf("fills" to JsonArray(fills), "orders" to JsonArray(orders), "fillPairs" to JsonArray(pairs)))
    }
    fun metadataJob() = field("metadataJob") as Job?
    fun expectedFee(id: Long) = 700000L + id + priceRevision
    fun row(id: Long) = buildJsonObject {
        put("id", id)
        for ((name, currency) in listOf("clearingFee" to "clearing", "exchangeFee" to "exchange", "nfaFee" to "nfa",
            "brokerageFee" to "brokerage", "ipFee" to "ip", "commission" to "commission", "orderRoutingFee" to "orderRouting")) {
            val micros = if (name == "commission") 100000L + id + priceRevision else 100000L
            put(name, Json.parseToJsonElement("0.$micros"))
            put("${currency}CurrencyId", 1)
        }
    }
    fun complete(ids: List<Long>) = JsonArray(ids.reversed().map(::row))
    @Suppress("UNCHECKED_CAST")
    fun fees() = (field("fillFees") as Map<Long, Long?>).toMap()
    fun trades() = listOf("100", "101").flatMap { broker.openSession(it).state.value.trades }
    suspend fun connect() = broker.connect()
    suspend fun invalidate() = fake.account.entity("fillFee", row(1))
    fun replaceSockets() {
        val old = fake
        fake = MockTradovateWire().apply { snapshot = old.snapshot }
        old.account.queue.close()
    }
    suspend fun settle() {
        test.runCurrent()
        (field("historyDetailsJob") as? Job)?.join()
        test.runCurrent()
    }
    fun stop() { broker.disconnect(); test.runCurrent(); worker.cancel() }
}
