package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Observe the actual socket boundary, including [] frames skipped by MockSocket.sent. */
@OptIn(ExperimentalCoroutinesApi::class)
class WsTrafficTest {
    private class Traffic {
        val routes = mutableMapOf<String, Int>()
        var beats = 0
        var last: Long? = null
        var closed = false

        fun accept(text: String, at: Long) {
            check(!closed)
            if (text == "[]") {
                assertEquals(2500L, at - checkNotNull(last))
                last = at
                beats++
                return
            }
            val parts = text.split('\n', limit = 4)
            assertEquals(4, parts.size)
            assertNotNull(parts[1].toIntOrNull())
            val route = parts[0]
            if (route == "authorize") last = at
            assertEquals("", parts[2], "empty WS query line")
            routes[route] = (routes[route] ?: 0) + 1
        }
    }

    private class Wire(private val test: TestScope) : TradovateWire {
        var fake = MockTradovateWire()
        val account = mutableListOf<Traffic>()
        val market = mutableListOf<Traffic>()
        val rest = mutableListOf<String>()

        override suspend fun socket(url: String): TradovateWireSocket {
            val delegate = fake.socket(url)
            val log = Traffic()
            (if (delegate === fake.account) account else market).add(log)
            return object : TradovateWireSocket by delegate {
                override suspend fun send(text: String) {
                    log.accept(text, test.currentTime)
                    delegate.send(text)
                }
                override suspend fun close() {
                    log.closed = true
                    delegate.close()
                }
            }
        }
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String,
                                     body: JsonObject?): JsonElement {
            rest += path.substringBefore('?')
            return fake.request(hosts, token, method, path, body)
        }
        override fun close() = fake.close()
    }

    private val base = 1_798_589_000_000L
    private suspend fun TestScope.connected(block: suspend (TradovateBroker, Wire) -> Unit) {
        val wire = Wire(this)
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-test-credential",
            null, 42, "test", 4_102_444_800_000L), wire, scope, now = { base + currentTime })
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, testScheduler.timeSource)
        try {
            broker.connect()
            runCurrent()
            assertTrue(broker.market.value.tradingReady)
            block(broker, wire)
        } finally {
            broker.disconnect()
            runCurrent()
            scope.cancel()
        }
    }

    private fun observe(label: String, broker: TradovateBroker, wire: Wire) {
        val a = wire.account
        val m = wire.market
        val probes = (a + m).sumOf { it.routes["user/item"] ?: 0 }
        val ws = (a + m).sumOf { it.routes.values.sum() }
        val sync = a.sumOf { it.routes["user/syncrequest"] ?: 0 }
        println("WIRE $label probes=$probes ws=$ws accountBeats=${a.sumOf { it.beats }} marketBeats=${m.sumOf { it.beats }} accountAuth=${a.size} marketAuth=${m.size} sync=$sync rest=${wire.rest.size}")
        assertTrue((a + m).all { it.routes["authorize"] == 1 })
        assertTrue(a.all { (it.routes["user/syncrequest"] ?: 0) >= 1 })
        assertTrue(broker.market.value.connected && broker.market.value.tradingReady)
        assertTrue(wire.rest.none { it.startsWith("order/") })
        assertEquals(0, probes)
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(a.all { it.routes.keys == setOf("authorize", "user/syncrequest") })
    }

    @Test fun idleSocketsKeepOnlyTheirHeartbeatsForAnEntireDay() = runTest {
        connected { broker, wire ->
            observe("connected", broker, wire)
            val business = wire.rest.filterNot { riskEndpoint(it) }
            assertEquals(4, business.size)
            val restAtLogin = business + "userAccountPositionLimit/ldeps"
            val connectedAt = currentTime
            advanceTimeBy(500)
            runCurrent()
            assertEquals(restAtLogin, wire.rest)
            observe("configuration",broker,wire)
            for (hours in listOf(1, 24)) {
                advanceTimeBy(connectedAt + hours * 3_600_000L - currentTime)
                observe("before${hours}h", broker, wire)
                runCurrent()
                observe("at${hours}h", broker, wire)
                assertEquals(business, wire.rest.filterNot { riskEndpoint(it) })
                assertEquals(listOf("userAccountPositionLimit/ldeps"), wire.rest.filter { riskEndpoint(it) })
                assertEquals(restAtLogin, wire.rest)
                assertEquals(1, wire.account.size)
                assertEquals(1, wire.market.size)
                for (socket in listOf(wire.account.single(), wire.market.single())) {
                    assertEquals(hours * 1440, socket.beats)
                }
                assertEquals(mapOf("authorize" to 1, "user/syncrequest" to 1), wire.account.single().routes)
                assertEquals(mapOf("authorize" to 1), wire.market.single().routes)
            }
        }
    }

    @Test fun threeAutomaticReconnectsRestoreBothSocketsWithoutExtraTraffic() = runTest {
        connected { broker, wire ->
            repeat(4) { cycle ->
                advanceTimeBy(61_000)
                runCurrent()
                assertEquals(cycle + 1, wire.account.size)
                assertEquals(cycle + 1, wire.market.size)
                assertTrue(wire.account.last().beats >= 24 && wire.market.last().beats >= 24)
                assertTrue((wire.account.dropLast(1) + wire.market.dropLast(1)).all { it.closed })
                assertTrue(wire.account.all { it.routes == mapOf("authorize" to 1, "user/syncrequest" to 1) })
                assertTrue(wire.market.all { it.routes == mapOf("authorize" to 1) })
                assertEquals(cycle + 1, wire.rest.count { it == "userAccountPositionLimit/ldeps" })
                assertEquals(4 * (cycle + 1), wire.rest.count { !riskEndpoint(it) })
                observe("cycle$cycle", broker, wire)
                if (cycle < 3) {
                    val old = wire.fake
                    wire.fake = MockTradovateWire()
                    if (cycle == 1) old.market.queue.close() else old.account.queue.close()
                    runCurrent()
                    assertFalse(broker.market.value.tradingReady)
                    advanceTimeBy(5_000)
                    runCurrent()
                    assertTrue(broker.market.value.tradingReady)
                }
            }
        }
    }

    @Test fun manualSyncAccountAndMarketPushesAndRiskReadStillWork() = runTest {
        connected { broker, wire ->
            val fake = wire.fake
            val syncs = wire.account.single().routes.getValue("user/syncrequest")
            broker.resynchronize()
            assertEquals(2 * syncs, wire.account.single().routes["user/syncrequest"])
            broker.watch("MESZ6", Timeframe.M5)
            runCurrent()
            assertTrue(wire.market.single().routes.containsKey("md/subscribequote"))
            assertTrue(broker.history("MESZ6", Timeframe.M5).isNotEmpty())
            advanceTimeBy(61_000)
            fake.market.quote("5501", "5501.25", base + currentTime)
            fake.account.entity("position", Json.parseToJsonElement("""{"id":910, "accountId":100, "contractId":200, "netPos":1, "netPrice":5500}""").jsonObject)
            runCurrent()
            val session = broker.openSession("100")
            assertEquals(5_501_000_000L, broker.market.value.quotes.getValue("MESZ6").bid)
            assertEquals(1, session.state.value.positions.size)
            assertTrue(broker.openSession("101").state.value.positions.isEmpty())
            assertNull(session.state.value.dailyPnl)
            fake.balanceSnapshots[100L] = Json.parseToJsonElement("""{"totalCashValue":25000, "netLiq":24875, "initialMargin":350, "totalPnL":-125}""").jsonObject
            broker.refreshDailyPnl("100")
            assertEquals(-125_000_000L, session.state.value.dailyPnl?.totalMicros)
            assertEquals(350_000_000L, session.state.value.marginMicros)
            assertTrue(session.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
            advanceTimeBy(2100)
            runCurrent()
            observe("syncPush", broker, wire)
        }
    }

    @Test fun mockTradingStillRequiresAFreshQuoteAndSendsOnlyOneCommand() = runTest {
        connected { broker, wire ->
            broker.watch("MESZ6", Timeframe.M5)
            runCurrent()
            val session = broker.openSession("100")
            val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
            advanceTimeBy(61_000)
            runCurrent()
            assertFalse(session.preview(request).valid)
            assertTrue(wire.rest.none { it.startsWith("order/") })
            wire.fake.market.quote(time = base + currentTime)
            runCurrent()
            assertTrue(session.preview(request).valid)
            val placed = session.placeOrder("mock-trade", request)
            assertTrue(placed.accepted, placed.message)
            assertEquals(placed, session.placeOrder("mock-trade", request))
            assertEquals(listOf("order/placeorder"), wire.rest.filter { it.startsWith("order/") })
            assertTrue(session.state.value.positions.isEmpty())
            assertNull(broker.market.value.connectionLatencyMs)
            assertTrue((wire.account + wire.market).none { "user/item" in it.routes })
        }
    }
}
