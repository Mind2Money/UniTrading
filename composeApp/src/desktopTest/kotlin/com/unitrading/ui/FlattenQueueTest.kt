package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalCoroutinesApi::class)
class FlattenQueueTest {
    @Test fun measuredQueue() = runTest {
        for (scenario in listOf("idle", "eight", "contract", "fees", "during", "dryrun", "cancel")) measure(scenario)
    }

    @Test fun itemsQueueYieldsToConfirmedCloseAndRequiredCancel() = runTest {
        measure("fees", items = true)
        measure("cancel", items = true)
    }

    @Test fun optionalRiskReadYieldsToFlattenAndCancel() = runTest { measure("cancel", riskUpdate = true) }

    private suspend fun TestScope.measure(scenario: String, items: Boolean = false, riskUpdate: Boolean = false) = coroutineScope {
        val fake = MockTradovateWire()
        fun position(q: Int) = buildJsonObject {
            put("id", 900); put("accountId", 100); put("contractId", 200)
            put("netPos", q); put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
        }
        fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(position(1)))))
        val gate = CompletableDeferred<Unit>()
        // Fee reads leave two of eight REST slots for trade traffic.
        val feeReads = items || scenario in setOf("fees", "cancel")
        val readLimit = if (feeReads) 6 else 8
        val saturated = CompletableDeferred<Unit>()
        val configs = mutableListOf<Long>()
        val traffic = mutableListOf<Pair<Long,String>>()
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (path.startsWith("userAccountPositionLimit/")) configs += currentTime
                if (path.contains("queueTest")) {
                    traffic.add(currentTime to "bg")
                    if (traffic.size == readLimit) saturated.complete(Unit)
                    gate.await()
                    return JsonArray(emptyList())
                }
                if (path.startsWith("order/")) {
                    traffic.add(currentTime to path)
                    when (path) {
                        "order/dryrun" -> return buildJsonObject { put("rejectReason","MaxOrderQtyLimitReached") }
                        "order/liquidateposition" -> backgroundScope.launch {
                            delay(200)
                            fake.account.entity("position", position(0))
                        }
                        "order/cancelorder" -> backgroundScope.launch {
                            delay(100)
                            fake.account.entity("order", buildJsonObject {
                                put("id", 710); put("accountId",100); put("contractId",200)
                                put("action","Buy"); put("ordStatus","Canceled")
                            })
                        }
                        else -> error("Unexpected write")
                    }
                }
                return fake.request(hosts, token, method, path, body)
            }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,"synthetic-queue-test-token",null,42,"test",4102444800000),
            wire, scope, now = { 1798589000000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible=true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible=true }.set(queue,testScheduler.timeSource)
        // Inject queued reads directly so contract discovery and the history cache do not collapse test inputs.
        val rest = broker.javaClass.declaredMethods.single { it.name == "rest" }.apply { isAccessible=true }
        suspend fun read(path: String): JsonElement = suspendCoroutineUninterceptedOrReturn { continuation ->
            rest.invoke(broker,"GET",path,null,false,null,null,null,null,continuation)
        }
        try {
            broker.connect()
            val session = broker.openSession("100")
            if (scenario == "cancel") {
                fake.account.entity("order", Json.parseToJsonElement("""{"id":710,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"2026-10-28T12:35:00Z"}""").jsonObject)
                fake.account.entity("orderVersion",Json.parseToJsonElement("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Limit","price":5490}""").jsonObject)
            }
            advanceTimeBy(500)
            runCurrent()
            assertEquals(1, session.state.value.positions.size)
            if (scenario=="cancel") assertEquals(1,session.state.value.orders.size)
            val risk = AccountRiskController(MemorySnapshotStore())
            val registry = BrokerRegistry(listOf(broker))
            val targets = listOf(FlattenTarget(broker, session.account))
            val path = if (items) "fillFee/items?ids=queueTest"
                else if (scenario in setOf("fees","cancel")) "fillFee/deps?masterid=queueTest" else "contract/suggest?t=queueTest"
            val jobs = mutableListOf<Job>()
            fun submit(n: Int) { repeat(n) { i -> jobs += launch { read("$path$i") } } }
            val initial = when(scenario) { "idle" -> 0; "eight","dryrun","during" -> 8; else -> 108 }
            submit(initial)
            if (initial > 0) {
                // Trigger flatten only after the appropriate read pool is saturated.
                val interval = if (path.startsWith("contract/")) 100L else 300L
                withTimeout(readLimit * interval + 1) { saturated.await() }
                assertEquals(List(readLimit) { it * interval }, traffic.map { it.first - traffic.first().first })
            } else advanceTimeBy(800)
            runCurrent()
            assertEquals(minOf(initial, readLimit), traffic.size)
            if (scenario=="dryrun") {
                repeat(6) { jobs += launch { session.orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)) } }
                runCurrent()
            }
            val start = currentTime
            val atStart = traffic.size
            val task = async { risk.flattenAccounts(registry, targets).single() }
            runCurrent()
            if (riskUpdate) {
                assertEquals(1, configs.size)
                fake.account.entity("userAccountPositionLimit",buildJsonObject { put("id",90); put("accountId",100) })
                runCurrent()
            }
            if (scenario=="during") submit(100)
            // Slow fee reads stay in flight through both the cancel and the confirmed close.
            if (!feeReads) {
                advanceTimeBy(200)
                gate.complete(Unit)
            }
            val outcome = withTimeout(1_500) { task.await() }
            val end = currentTime
            if (feeReads) gate.complete(Unit)
            val active = traffic.drop(atStart).filter { it.first in start until end }
            val close = active.single { it.second == "order/liquidateposition" }.first
            val cancel = active.filter { it.second == "order/cancelorder" }
            assertTrue(outcome.confirmed)
            assertEquals(when (scenario) { "idle" -> 0L; "cancel" -> 600L; "fees" -> 300L; else -> 200L }, close - start, scenario)
            assertEquals(200L, end - close)
            if (scenario in listOf("fees", "cancel")) assertFalse(active.any { it.second == "bg" })
            if (scenario == "dryrun") assertTrue(active.filter { it.second == "order/dryrun" }.all { it.first > close })
            assertTrue(session.state.value.positions.isEmpty() && session.state.value.orders.isEmpty())
            assertEquals(if (scenario=="cancel") 1 else 0,cancel.size)
            jobs.joinAll()
            if (scenario == "dryrun") {
                // The old position was closed while all six callers waited. The final dispatch
                // check must discard that shared read. A fresh demand still sends exactly once.
                assertTrue(traffic.none { it.second == "order/dryrun" })
                val result = session.orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
                assertEquals(0L, result.maximumLotsHundredths)
                assertEquals(1, traffic.count { it.second == "order/dryrun" })
                assertTrue(traffic.single { it.second == "order/dryrun" }.first >= end)
            }
            if (riskUpdate) {
                // The risk worker is in backgroundScope, outside jobs. Allow it one paced turn.
                advanceTimeBy(301)
                assertEquals(2, configs.size)
                assertTrue(configs.last() >= end)
            }
            assertEquals(initial + if (scenario=="during") 100 else 0, traffic.count { it.second=="bg" })
            assertTrue(traffic.zipWithNext().all { (a,b) -> b.first-a.first>=100 })
            val standard = traffic.filterNot { it.second == "bg" && path.startsWith("contract/") }
            assertTrue(standard.zipWithNext().all { (a,b) -> b.first-a.first>=300 })
            assertEquals(1,traffic.count { it.second=="order/liquidateposition" })
            println("BENCH ${if (items) "items-" else if (riskUpdate) "risk-" else ""}$scenario ${close-start} ${end-start} ${active.count { it.second=="bg" }} ${active.count { it.second=="order/dryrun" }} ${cancel.size} ${cancel.firstOrNull()?.first?.minus(start)} ${currentTime-start} ${traffic.count { it.second=="order/dryrun" }}")
        } finally { broker.disconnect(); runCurrent(); scope.cancel() }
    }
}
