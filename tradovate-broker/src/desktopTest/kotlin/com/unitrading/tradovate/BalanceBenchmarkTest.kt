package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

internal fun jsonBalance(text: String) = Json.parseToJsonElement(text).jsonObject

@OptIn(ExperimentalCoroutinesApi::class)
internal class BalanceFixture(val test: TestScope, val n: Int) {
    val ids = (100L until 100L+n).toList()
    val base = 1798589000000L
    var fake = MockTradovateWire()
    val versions = ids.associateWith { 0 }.toMutableMap()
    data class Sent(val at: Long, val id: Long)
    val sent = mutableListOf<Sent>()
    val replies = mutableListOf<Sent>()
    var active = 0
    var peak = 0
    var beforeSync: suspend () -> Unit = {}
    var hook: suspend (Long, JsonObject) -> JsonElement = { _, value -> value }
    var writes: suspend (String, JsonObject?) -> JsonElement = { _, _ -> error("unexpected order") }
    private val scope = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job))
    private val wire = object : TradovateWire {
        override suspend fun socket(url: String): TradovateWireSocket {
            val socket = fake.socket(url)
            if (socket !== fake.account) return socket
            return object : TradovateWireSocket by socket {
                override suspend fun send(text: String) {
                    if (text.startsWith("user/syncrequest\n")) beforeSync()
                    socket.send(text)
                }
            }
        }
        override fun close() = fake.close()
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
            if (path == "cashBalance/getcashbalancesnapshot") {
                assertEquals("POST", method)
                val id = requireNotNull(body?.long("accountId"))
                check(id in ids)
                sent += Sent(test.currentTime, id)
                peak = maxOf(peak, ++active)
                try {
                    val captured = financial(id)
                    delay(20)
                    return hook(id, captured).also { replies += Sent(test.currentTime, id) }
                } finally { active-- }
            }
            if (path.startsWith("order/") && method == "POST") return writes(path, body)
            return fake.request(hosts, token, method, path, body)
        }
    }
    val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-balance-test-token", null,
        42, "test", 4102444800000), wire, scope, now = { base + test.currentTime },
            budgets = TradovateRequestBudgets(test.testScheduler.timeSource))
    fun field(name: String) = broker.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(broker)
    init {
        val queue = field("restQueue")
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, test.testScheduler.timeSource)
        fake.snapshot = JsonObject(fake.snapshot + mapOf(
            "accounts" to JsonArray(ids.map { jsonBalance("""{"id":$it,"userId":42,"name":"mock$it"}""") }),
            "cashBalances" to JsonArray(ids.map(::cash)),
            "orders" to JsonArray(ids.map { jsonBalance("""{"id":${it+500},"accountId":$it,"contractId":200,"ordStatus":"Filled"}""") }),
            "accountRiskStatuses" to JsonArray(ids.map { jsonBalance("""{"id":$it,"maxNetLiq":25000}""") }),
            "userAccountAutoLiqs" to JsonArray(ids.map { jsonBalance("""{"id":$it,"trailingMaxDrawdown":2500}""") }),
            "fillPairs" to JsonArray(emptyList())))
    }
    fun units(id: Long) = id + versions.getValue(id)
    fun financial(id: Long): JsonObject {
        val v = units(id)
        return jsonBalance("""{"totalCashValue":${25000+v},"netLiq":${25001+v},"initialMargin":${300+v},"totalPnL":-$v,"realizedPnL":-${v+1},"openPnL":1}""")
    }
    fun cash(id: Long) = jsonBalance("""{"id":${id+1000},"accountId":$id,"currencyId":1,"amount":${25000+units(id)},"tradeDate":{"year":2026,"month":11,"day":2},"timestamp":"2026-10-28T12:35:00Z"}""")
    fun position(id: Long, qty: Int = 1) = jsonBalance("""{"id":${id+2000},"accountId":$id,"contractId":200,"netPos":$qty,"netPrice":5500,"timestamp":"2026-10-28T12:35:00Z"}""")
    fun fill(id: Long, i: Int) = jsonBalance("""{"id":${id*1000+i},"orderId":${id+500},"action":"Buy","contractId":200,"active":true,"price":5500,"qty":1,"timestamp":"2026-10-28T12:35:00Z"}""")
    suspend fun change(id: Long = 100, kind: String = "position") {
        val v = versions.getValue(id)+1
        versions[id] = v
        fake.account.entity(kind, when (kind) {
            "cashBalance" -> cash(id)
            "fill" -> fill(id, v)
            else -> position(id, 1 + v%2)
        })
    }
    suspend fun deleted(kind: String, id: Long) {
        fake.account.queue.send("""a[{"e":"props","d":{"entityType":"$kind","eventType":"Deleted","entity":{"id":$id}}}]""")
    }
    fun storedValues(id: Long): JsonObject {
        val snapshot = requireNotNull((field("financials") as Map<*, *>)[id])
        return snapshot.javaClass.getDeclaredField("values").apply { isAccessible = true }.get(snapshot) as JsonObject
    }
    fun state(id: Long = 100) = broker.openSession(id.toString()).state.value
    fun replace() {
        val old = fake
        fake = MockTradovateWire().apply { snapshot = old.snapshot }
        old.account.queue.close()
    }
    suspend fun settle() {
        test.runCurrent()
        (field("balanceJob") as? Job)?.join()
        test.runCurrent()
        assertEquals(0, active)
    }
    fun finishStartup() {
        // Reserve the final startup risk-config start and its REST interval.
        // Tests using this boundary exercise already-sent reads, not queued reads.
        test.advanceTimeBy(2 * 300L)
        test.runCurrent()
    }
    fun clear() { sent.clear(); replies.clear() }
    fun stop() { broker.disconnect(); test.runCurrent(); scope.cancel(); ApiDiagnostics.disable() }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceBenchmarkTest {
    @Test fun measuredBalanceRefreshes() = runTest(timeout = 10.minutes) {
        for (n in listOf(1, 2, 5, 10, 20, 50)) {
            for (scenario in listOf("connect","fill","position","cashBalance","pos100","fill100","cash100",
                "ab","abc","all","sameFlight","otherFlight","risk","resync","reconnect")) {
                if ((scenario == "ab" || scenario == "otherFlight") && n < 2 || scenario == "abc" && n < 3) continue
                measure(n, scenario)
            }
        }
    }

    private suspend fun TestScope.measure(n: Int, scenario: String) {
        val f = BalanceFixture(this, n)
        val meter = ApiMeter({ currentTime }, backgroundScope) {}
        ApiDiagnostics.install(meter)
        val published = mutableSetOf<BalanceFixture.Sent>()
        val invalidated = mutableSetOf<Long>()
        val observers = mutableListOf<Job>()
        fun rounds(s: String) = Regex("ACCOUNT_REFRESH=([0-9]+)").find(s)?.groupValues?.get(1)?.toInt() ?: 0
        fun sources(s: String): Map<String, Int> {
            val line = s.lineSequence().firstOrNull { it.startsWith("cashBalance/getcashbalancesnapshot ") } ?: return emptyMap()
            return Regex("([A-Z_]+)/-=([0-9]+)").findAll(line.substringAfter("sourcesTotal={").substringBefore("}"))
                .associate { it.groupValues[1] to it.groupValues[2].toInt() }
        }
        fun capture() {
            for (id in f.ids) {
                val flow = f.broker.openSession(id.toString()).state
                observers += backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    flow.collect { s ->
                        if (s.dailyPnl == null && !s.marginKnown) invalidated += id
                        s.dailyPnl?.let { published += BalanceFixture.Sent(it.updatedAtMs - f.base, id) }
                    }
                }
            }
        }
        try {
            if (scenario != "connect") { f.broker.connect(); f.settle(); capture() }
            val before = meter.summary()
            val old = if (scenario == "connect") emptyMap() else f.ids.associateWith { f.state(it) }
            f.clear()
            val start = currentTime
            invalidated.clear()
            fun sample() {
                runCurrent()
                f.ids.filterTo(invalidated) { f.state(it).dailyPnl == null && !f.state(it).marginKnown }
            }
            when (scenario) {
                "connect" -> { f.broker.connect(); capture() }
                "resync" -> f.broker.resynchronize()
                "reconnect" -> { f.replace(); runCurrent(); advanceTimeBy(3000); runCurrent() }
                else -> {
                    when (scenario) {
                        "pos100", "cash100", "fill100" -> repeat(100) {
                            f.change(kind = when(scenario) { "fill100" -> "fill"; "cash100" -> "cashBalance"; else -> "position" })
                            runCurrent()
                        }
                        "ab", "abc", "all" -> f.ids.take(when (scenario) { "ab" -> 2; "abc" -> 3; else -> n }).forEach { f.change(it) }
                        "fill", "cashBalance" -> f.change(kind = scenario)
                        else -> f.change()
                    }
                    sample()
                    if (scenario in setOf("sameFlight","otherFlight","risk")) {
                        advanceTimeBy(2010); runCurrent()
                        assertEquals(1, f.sent.size)
                        if (scenario == "risk") f.broker.refreshDailyPnl("100")
                        else { f.change(if (scenario == "sameFlight") 100 else 101); sample() }
                    }
                }
            }
            if (scenario == "reconnect") {
                withTimeout((n + 5) * 300L + 20L) { while (f.replies.size < n || !f.broker.market.value.tradingReady) delay(1) }
            }
            f.settle()
            val after = meter.summary()
            val affected = f.ids.filter { f.versions.getValue(it) != 0 || scenario in setOf("connect","reconnect","resync") }
            val preserved = f.ids.filterNot { it in affected }.all { it !in invalidated && f.state(it) == old[it] }
            val sent = f.sent.groupingBy { it.id }.eachCount()
            val bySource = sources(after).mapValues { (src,v) -> v - (sources(before)[src] ?: 0) }.filterValues { it > 0 }
            assertEquals(f.sent.size, bySource.values.sum(), after.substringAfter("getcashbalancesnapshot ").take(450))
            assertTrue(f.peak <= 4)
            assertTrue(f.sent.zipWithNext().all { (a,b) -> b.at-a.at >= 300 })
            assertEquals(f.sent.size, f.replies.size)
            val stale = f.replies.count { it !in published }
            val invalid = invalidated.size
            val expected = affected.associateWith { if (it == 100L && scenario in setOf("sameFlight", "risk")) 2 else 1 }
            assertEquals(expected, sent, "$scenario/$n")
            assertTrue(preserved)
            assertEquals(if (scenario == "connect") 0 else affected.size, invalid)
            assertEquals(if (scenario == "sameFlight") 1 else 0, stale)
            if (scenario == "risk") assertEquals(mapOf("ACCOUNT_EVENT" to 1, "RISK" to 1), bySource)
            if (scenario !in setOf("connect", "resync", "reconnect")) assertEquals(2000L, f.sent.first().at - start)
            val snapshots = f.ids.joinToString(";") { id ->
                val s = f.state(id)
                assertEquals(f.financial(id), f.storedValues(id), "including raw netLiq and broker P&L components")
                val v = f.units(id)
                val p = assertNotNull(s.dailyPnl)
                assertEquals((25000+v)*1000000L, s.balanceMicros)
                assertEquals((300+v)*1000000L, s.marginMicros)
                assertEquals(-v*1000000L, p.totalMicros)
                assertEquals(-(v+1)*1000000L, p.realizedMicros)
                assertEquals(1000000L, p.openMicros)
                assertEquals("2026-11-02", p.tradingDay)
                assertTrue(s.balanceKnown && s.marginKnown && s.equityKnown)
                val drawdown = assertNotNull(s.drawdown)
                assertNotNull(drawdown.roomMicros)
                listOf(s.balanceMicros,s.equityMicros,s.marginMicros,p.totalMicros,p.realizedMicros,p.openMicros,
                    p.tradingDay,drawdown.roomMicros,drawdown.danger,s.equityEstimated).joinToString(",")
            }
            val times = f.ids.joinToString(",") { (f.state(it).dailyPnl!!.updatedAtMs - f.base).toString() }
            val counts = f.ids.joinToString(",") { (sent[it] ?: 0).toString() }
            println("BAL $n $scenario ${affected.size} ${f.sent.size} $counts ${bySource.entries.joinToString(",")} ${rounds(after)-rounds(before)} $invalid $stale ${currentTime-start} $preserved $times $snapshots")
        } finally { observers.forEach { it.cancel() }; f.stop() }
    }
}
