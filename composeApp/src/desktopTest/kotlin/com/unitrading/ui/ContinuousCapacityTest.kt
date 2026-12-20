package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Mount the actual effect with a controllable frame clock. Only the wire is synthetic.
 * Each scenario uses its own broker, cache and diagnostic meter. All times are virtual milliseconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinuousCapacityTest {
    private class Root : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun remove(index: Int, count: Int) {}
        override fun onClear() {}
    }

    @Test fun repeatedWebSocketPositions() = runTest {
        for (interval in listOf(50L, 600L, 2000L)) measure(1, 1, interval)
        measure(20, 1, 50L)
        measure(20, 0, 50L)
        measure(20, 3, 50L)
        measure(1, 2, 600L, denied = true)
    }

    @Test fun expirationAtRestAndImmediateSubmitRecheck() = runTest { measure(1,1,50,timing = true) }

    private suspend fun TestScope.measure(n: Int, windows: Int, interval: Long, denied: Boolean = false, timing: Boolean = false) {
        var failNext = false
        val mock = MockTradovateWire()
        mock.explicitRiskRefusal = denied
        mock.snapshot = JsonObject(mock.snapshot + ("accounts" to buildJsonArray {
            repeat(n) { add(buildJsonObject { put("id", 100 + it); put("userId", 42); put("name", "Mock $it") }) }
        }))
        val rest = mutableListOf<String>()
        val frames = mutableListOf<String>()
        val sends = mutableListOf<Long>()
        val wire = object : TradovateWire by mock {
            override suspend fun socket(url: String): TradovateWireSocket {
                val socket = mock.socket(url)
                return object : TradovateWireSocket by socket {
                    override suspend fun send(text: String) {
                        frames.add(text.substringBefore('\n'))
                        socket.send(text)
                    }
                }
            }
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                val route = path.substringBefore('?')
                rest += route
                return when {
                    !denied && route.startsWith("userAccountPositionLimit/") -> buildJsonArray {
                        repeat(n) { add(buildJsonObject {
                            put("accountId", 100 + it); put("id", 700 + it); put("active", true)
                            put("totalBy", "Contract"); put("contractId", 200); put("longLimit", 10)
                        }) }
                    }
                    route == "userAccountRiskParameter/deps" -> {
                        assertEquals("700", path.substringAfter('='))
                        JsonArray(emptyList())
                    }
                    route == "order/dryrun" -> {
                        sends += currentTime
                        if (failNext) {
                            failNext = false
                            throw TradovateRemoteException(429, "Mock")
                        }
                        val q = body!!["orders"]!!.jsonArray.single().jsonObject["orderQty"]!!.jsonPrimitive.long
                        delay(20)
                        buildJsonObject { put("rejectReason", if (q <= 5) "Success" else "MaxPosLimitReached") }
                    }
                    else -> {
                        check(!route.startsWith("order/"))
                        mock.request(hosts, token, method, path, body)
                    }
                }
            }
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-capacity-test-token", null, 42, "test", 4102444800000),
            wire, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)),
            now = { 1798589000000 + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, testScheduler.timeSource)
        val store = MemorySnapshotStore()
        val id = broker.descriptor.id
        store.write("order-capacity-v1", Json.encodeToString(mapOf(OrderCapacityCache.key(id, "100", "MESZ6", Side.BUY) to CachedCapacity(500))))
        val cache = OrderCapacityCache(store)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(backgroundScope.coroutineContext + clock)
        val worker = backgroundScope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val root = Composition(Root(), recomposer)
        fun draw() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                runCurrent()
                if (clock.hasAwaiters) clock.sendFrame(currentTime * 1_000_000)
                runCurrent()
            }
        }
        var r = 0
        var f = 0
        fun log(phase: String) {
            val api = rest.drop(r).groupingBy { it }.eachCount()
            val ws = frames.drop(f).groupingBy { it }.eachCount()
            println("PUSH n=$n windows=$windows interval=$interval denied=$denied phase=$phase rest=$api ws=$ws")
            r = rest.size
            f = frames.size
        }
        ApiDiagnostics.enable {}
        try {
            broker.connect()
            advanceTimeBy(500); runCurrent()
            log("login")
            val session = AccountRiskController(store).guard(broker, broker.openSession("100"))
            val spec = broker.instruments.first { it.symbol == "MESZ6" }
            var ticket = QuantityCapacityState()
            var refresh: (() -> Unit)? = null
            root.setContent {
                val snapshot by session.state.collectAsState()
                repeat(windows) {
                    val pair = rememberQuantityCapacity(cache, id, session, spec, OrderDraft(), snapshot, true, false)
                    ticket = pair.first
                    refresh = pair.second
                }
            }
            draw()
            repeat(6) { advanceTimeBy(500); draw() }
            log("open")
            if (timing) {
                val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, stopLoss = 5_499_000_000)
                val rule = AccountRiskRule(brackets = AccountBrackets(sizingRisk = spec.tickValueMicrosPerLot * 8,
                    sizingMaxLots = 2_000))
                assertNull(ticket.checkedMaximum)
                assertEquals(500L,ticket.maximum) // disk hint only
                assertTrue(ticket.referenceOnly)
                fun confirm() {
                    checkNotNull(refresh).invoke()
                    draw()
                    advanceTimeBy(1420)
                    draw()
                }
                confirm()
                assertEquals(500L,ticket.checkedMaximum)
                val saved = ticket
                val sized = rule.bracketed(order, spec, "USD", Quote(5499750000,5500000000,currentTime),
                    session.state.value, false, ticket.forOrder(order))
                assertEquals(200L,sized.lotsHundredths)
                val reverse = sized.copy(side = Side.SELL)
                assertContains(confirmationHint(reverse), "卖出")
                assertNull(ticket.forOrder(reverse))
                assertNull(ticket.forOrder(sized.copy(kind = OrderKind.LIMIT,entryPrice = 5500000000)))
                var submitted = 0
                suspend fun review(proposal: OrderRequest) = saved.submitConfirmed(proposal) {
                    assertSame(saved.verification!!.result, currentCoroutineContext()[ReviewedCapacity]?.proof)
                    submitted++
                    TradeResult(true,"mock")
                }.accepted
                assertFalse(review(reverse))
                assertFalse(review(order.copy(lotsHundredths = 600)))
                for (age in listOf(14999L,15000L,15001L)) {
                    advanceTimeBy(if (age == 14999L) age else 1L)
                    draw()
                    assertEquals(age < 15000,review(sized))
                    assertEquals(age >= 15000,ticket.referenceOnly)
                    assertEquals(if (age < 15000) 500L else null,ticket.checkedMaximum)
                    println("DEADLINE age=$age verified=${!ticket.referenceOnly} accepted=${age < 15000} dryrun=${sends.size}")
                }
                assertEquals(1,submitted)
                assertEquals(2,sends.size)
                failNext = true
                confirm()
                assertNull(ticket.checkedMaximum)
                assertContains(ticket.message.orEmpty(),"429")
                confirm()
                assertNull(ticket.checkedMaximum)
                assertEquals(3, sends.size)
                val wait = broker.apiUsage.value.cooldownMs
                assertTrue(wait > 0)
                advanceTimeBy(wait); draw()
                assertEquals(3, sends.size)
                confirm()
                advanceTimeBy(1000); draw()
                assertEquals(500L,ticket.checkedMaximum)
                mock.account.entity("position",buildJsonObject {
                    put("id",900); put("contractId",200); put("accountId",100)
                    put("netPos",3); put("netPrice",5500)
                })
                draw()
                assertNull(ticket.checkedMaximum)
                val reduced = reverse.copy(stopLoss = null)
                assertFalse(rule.bracketsApply(session.state.value,false,reduced))
                assertEquals(reduced,rule.bracketed(reduced,spec,"USD",null,session.state.value,false))
                advanceTimeBy(3000); draw()
                assertEquals(5,sends.size)
                confirm()
                assertEquals(500L,ticket.checkedMaximum)
                assertEquals(7,sends.size)
                assertEquals(1,submitted)
                println("RECOVERY dryrun=${sends.size} failed=1 open=2 reacquire=2 afterPosition=2 matchedLots=200")
                return
            }
            val initial = sends.size
            repeat(100) { i ->
                advanceTimeBy(interval)
                mock.account.entity("position", buildJsonObject {
                    put("id", 900); put("contractId", 200); put("accountId", 100)
                    put("netPos", i % 4 + 1); put("netPrice", 5500)
                })
                draw()
                assertEquals((i % 4 + 1) * 100L, session.state.value.positions.single().lotsHundredths)
            }
            advanceTimeBy(5000); draw()
            val steady = rest.drop(r)
            log("stream")
            val summary = ApiDiagnostics.summary()
            fun count(name: String) = Regex(" $name=([0-9/]+)").find(summary)?.groupValues?.get(1)?.substringAfterLast('/')
            println("TOTAL $n $windows $interval $denied ${count("SEARCH")} ${count("SINGLE_CHECK")} ${rest.size} $initial ${sends.size-initial}")
            assertTrue(sends.zipWithNext().all { (a,b) -> b - a >= 1000 })
            assertTrue("user/item" !in frames)
            assertEquals(2, frames.count { it == "authorize" })
            assertEquals(1, frames.count { it == "user/syncrequest" })
            assertEquals(if (denied) "1" else "0", count("SEARCH"))
            assertEquals(if (denied) 2 else 0, initial)
            assertEquals(initial, sends.size)
            assertEquals(1, rest.count { it.startsWith("userAccountPositionLimit/") })
            assertEquals(if (windows > 0 && !denied) 1 else 0, rest.count { it.startsWith("userAccountRiskParameter/") })
            assertTrue(steady.none { it.startsWith("userAccount") })
        } finally {
            root.dispose()
            recomposer.cancel()
            worker.cancel()
            broker.disconnect()
            ApiDiagnostics.disable()
            runCurrent()
        }
    }
}
