package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RiskTrafficTest {
    @Test fun transportComparison() = runTest {
        for ((count, attempts) in listOf(1 to 1, 1 to 100, 20 to 1, 20 to 0)) {
            val fake = MockTradovateWire()
            fake.snapshot = JsonObject(fake.snapshot + ("accounts" to buildJsonArray {
                repeat(count) { add(buildJsonObject { put("id",100 + it); put("name","Mock $it"); put("userId",42) }) }
            }))
            val calls = mutableListOf<String>()
            val sends = mutableListOf<Long>()
            val wire = object : TradovateWire by fake {
                override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                    val route = path.substringBefore('?')
                    calls.add(route)
                    return when(route) {
                        "userAccountPositionLimit/deps", "userAccountPositionLimit/ldeps" -> buildJsonArray {
                            repeat(count) { add(buildJsonObject {
                                put("id", 2000 + it); put("accountId", 100 + it)
                                put("totalBy","Overall"); put("active", true); put("exposedLimit", 10)
                            }) }
                        }
                        "userAccountRiskParameter/deps" -> buildJsonArray {
                            add(buildJsonObject {
                                put("id",5000); put("userAccountPositionLimitId",path.substringAfter('=').toLong())
                                put("hardLimit",true)
                            })
                        }
                        "order/dryrun" -> {
                            assertEquals(100L, body!!.getValue("accountId").jsonPrimitive.long)
                            val quantity = body.getValue("orders").jsonArray.single().jsonObject.getValue("orderQty").jsonPrimitive.long
                            sends += currentTime
                            delay(20)
                            buildJsonObject { put("rejectReason",if (quantity <= 7) "Success" else "MaxOrderQtyLimitReached") }
                        }
                        else -> fake.request(hosts, token, method, path, body)
                    }
                }
            }
            val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-capacity-test-token", null,
                42, "test", 4102444800000), wire, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
                now = { 1798589000000 + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
            val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
            queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, testScheduler.timeSource)
            ApiDiagnostics.enable {}
            try {
                broker.connect()
                advanceTimeBy(1000); runCurrent()
                val session = broker.openSession("100")
                val request = OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,100)
                if (attempts > 0) session.quantityChecks!!.reference(request).first()
                val results = List(attempts) { async { session.orderCapacity(request, 700) } }.awaitAll()
                assertTrue(results.all { it.maximumLotsHundredths == 700L })
                advanceTimeBy(1000); runCurrent()
                val report = ApiDiagnostics.summary()
                val searches = Regex(" SEARCH=([0-9/]+)").find(report)!!.groupValues[1].substringAfterLast('/').toInt()
                val ws = (fake.account.sent + fake.market.sent).groupingBy { it }.eachCount()
                println("TRAFFIC accounts=$count calls=$attempts searches=$searches rest=${calls.groupingBy { it }.eachCount()} ws=$ws")
                assertTrue(sends.zipWithNext().all { (a, b) -> b - a >= 1000 })
                assertTrue("user/item" !in ws)
                val needed = if (attempts == 0) 0 else 1
                assertEquals(needed, searches)
                assertEquals(2 * needed, sends.size)
                assertEquals(1,calls.count { it.startsWith("userAccountPositionLimit/") })
                assertEquals(needed,calls.count { it.startsWith("userAccountRiskParameter/") })
                assertEquals(count,calls.count { it.startsWith("cashBalance/") })
                assertEquals(mapOf("authorize" to 2, "user/syncrequest" to 1),ws)
            } finally {
                ApiDiagnostics.disable()
                broker.disconnect()
                runCurrent()
            }
        }
    }
}
