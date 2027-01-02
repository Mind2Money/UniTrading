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

/** Mount the actual effect with a controllable frame clock. Only the wire and input snapshots are synthetic.
 * Each scenario uses its own broker, cache and diagnostic meter. All times in ROW are virtual milliseconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CapacityBurstTest {
    private class Root : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun remove(index: Int, count: Int) {}
        override fun onClear() {}
    }

    @Test fun scenarios() = runTest { replay(legacy = false) }

    // Retain every old search/cancellation/error assertion for sessions without this capability.
    @Test fun legacyRefreshContract() = runTest { replay(legacy = true) }

    private suspend fun TestScope.replay(legacy: Boolean) {
        for (name in listOf("pos", "orders", "mixed", "during", "same", "reorder", "contract", "account", "side",
            "limit", "stop", "manual", "known", "high", "low", "cold", "drop", "aba", "duringContract",
            "duringAccount", "duringSide", "stream", "remount", "concurrent", "revision", "reconnect", "429",
            "timeout", "off", "other", "hyperprop", "batchABA", "failBurst", "twoAccounts", "lateReorder", "lateRefresh",
            "wsBurst", "wsDuring", "wsDrop", "edgeBefore", "edgeAfter", "sameExact", "queuedChange",
            "lockedBurst", "zeroBurst", "socketTimeout", "wireReconnect")) runScenario(name, legacy)
    }

    @Test fun deniedReadAndMountedFormUseASingleSearch() = runTest {
        runScenario("denied")
        runScenario("lateDenied")
    }

    private suspend fun TestScope.runScenario(name: String, legacy: Boolean = false) {
        val fake = MockTradovateWire()
        val deniedGate = CompletableDeferred<Unit>()
        val refusal = name in setOf("denied","lateDenied")
        if (refusal) {
            fake.explicitRiskRefusal = true
            val rows = fake.snapshot.getValue("accounts").jsonArray
            fake.snapshot = JsonObject(fake.snapshot + ("accounts" to JsonArray(rows.mapIndexed { i, row ->
                if (i == 1) JsonObject(row.jsonObject + ("readonly" to JsonPrimitive(true))) else row
            })))
        }
        val contracts = fake.snapshot.getValue("contracts").jsonArray
        fake.snapshot = JsonObject(fake.snapshot + ("contracts" to JsonArray(contracts + buildJsonObject {
            put("id", 201); put("name", "MESH7"); put("contractMaturityId", 300)
        })))
        var limit = 5L
        val routes = mutableListOf<String>()
        val frames = mutableMapOf<String, Int>()
        val probes = mutableListOf<Long>()
        var sockets = fake
        val times = mutableListOf<Long>()
        val destinations = mutableListOf<Pair<Long, Long>>()
        val wire = object : TradovateWire by fake {
            override suspend fun socket(url: String): TradovateWireSocket {
                val raw = sockets.socket(url)
                return object : TradovateWireSocket by raw {
                    override suspend fun send(text: String) {
                        val label = text.substringBefore('\n')
                        frames[label] = (frames[label] ?: 0) + 1
                        raw.send(text)
                    }
                }
            }
            override fun close() {
                fake.close()
                if (sockets !== fake) sockets.close()
            }
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                routes.add(path.substringBefore('?'))
                require(!path.startsWith("order/") || path == "order/dryrun")
                if (name == "lateDenied" && path.startsWith("userAccountPositionLimit/")) deniedGate.await()
                if (path != "order/dryrun") return fake.request(hosts, token, method, path, body)
                val q = body!!.getValue("orders").jsonArray.single().jsonObject.getValue("orderQty").jsonPrimitive.long
                val order = body.getValue("orders").jsonArray.single().jsonObject
                destinations.add(body.getValue("accountId").jsonPrimitive.long to order.getValue("contractId").jsonPrimitive.long)
                times.add(currentTime)
                probes += q
                if (name == "429" || name == "failBurst" && probes.size == 1) throw TradovateRemoteException(429, "mock")
                if (name == "timeout") withTimeout(50L) { awaitCancellation() }
                delay(20)
                if (name == "socketTimeout") throw java.net.SocketTimeoutException("mock")
                if (name == "lockedBurst" && probes.size == 1)
                    return buildJsonObject { put("rejectReason", "TradingLocked") }
                if (name == "zeroBurst" && probes.size == 1)
                    return buildJsonObject { put("rejectReason", "MaxOrderQtyLimitReached") }
                return buildJsonObject { put("rejectReason", if (q <= limit) "Success" else "MaxOrderQtyLimitReached") }
            }
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-capacity-test-token", null,
            42, "test", 4102444800000), wire, CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job)), now = { 1798589000000 + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        // Run the 300 ms REST pacer on the same virtual clock as delay.
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue, testScheduler.timeSource)
        if (refusal) ApiDiagnostics.enable {}
        broker.connect()
        val store = MemorySnapshotStore()
        // Seed the on-disk hint synchronously. During a real dispatcher write the test scheduler
        // can otherwise advance background heartbeats past the 60 s permission memo.
        val loginTime = currentTime
        if (refusal) {
            val hintKey = OrderCapacityCache.key(broker.descriptor.id, "100", "MESZ6", Side.BUY)
            store.write("order-capacity-v1", Json.encodeToString(mapOf(hintKey to CachedCapacity(500))))
        }
        val cache = OrderCapacityCache(store)
        val id = when (name) {
            "other" -> "test-other"
            "hyperprop" -> HYPERPROP_BROKER_ID
            else -> broker.descriptor.id
        }
        var calls = 0
        var result: Long? = null
        var end = 0L
        val guard = AccountRiskController(store)
        val sessions = listOf("100", "101").map { uid ->
            val raw = guard.guard(broker, broker.openSession(uid))
            object : AccountSession by raw {
                override val quantityChecks = if (legacy) null else raw.quantityChecks?.let { actual ->
                    object : QuantityChecks by actual {
                        override suspend fun firstDeniedCheck(order: OrderRequest, hint: Long?): OrderCapacity? {
                            val answer = actual.firstDeniedCheck(order, hint) ?: return null
                            calls++
                            end = currentTime
                            result = answer.maximumLotsHundredths
                            return answer
                        }
                    }
                }
                override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity {
                    calls++
                    return try {
                        val value = if (name in listOf("other", "hyperprop")) {
                            if (name == "hyperprop") assertNull(lastKnown)
                            delay(20)
                            OrderCapacity(500)
                        } else raw.orderCapacity(request, lastKnown)
                        result = value.maximumLotsHundredths
                        value
                    } finally { end = currentTime }
                }
            }
        }
        val symbols = listOf("MESZ6", "MESH7").map { code -> broker.instruments.first { it.symbol == code } }
        // Match the first zero response so the cache does not dispatch an asynchronous disk write between searches.
        val zeroReason = when (name) {
            "lockedBurst" -> "券商试算拒绝当前账户或交易时段（TradingLocked）"
            "zeroBurst" -> "券商试算拒绝 1 张（MaxOrderQtyLimitReached）"
            else -> null
        }
        val hint = if (zeroReason != null) 0L else when (name) { "high" -> 800L; "low" -> 200L; "cold" -> null; else -> 500L }
        if (hint != null && !refusal) for (s in sessions) for (spec in symbols) for (side in Side.entries)
            runBlocking { cache.put(OrderCapacityCache.key(id, s.account.id, spec.symbol, side), CachedCapacity(hint, zeroReason)) }
        var selected by mutableIntStateOf(0)
        var instrument by mutableIntStateOf(0)
        var mounted by mutableStateOf(true)
        var ready by mutableStateOf(true)
        var draft by mutableStateOf(OrderDraft(kind = when (name) {
            "stop" -> OrderKind.STOP
            "limit" -> OrderKind.LIMIT
            else -> OrderKind.MARKET
        }, entry = "5500"))
        fun position(i: Int) = Position("p$i", "MESZ6", Side.BUY, 100L * i, 5500000000, 0, marginMicros = 0)
        fun pending(i: Int) = PendingOrder("o$i", OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, i * 100L, 5500000000), 0)
        val initial = AccountSnapshot("100", 0, positions = listOf(position(1), position(2)), orders = listOf(pending(1), pending(2)))
        var account by mutableStateOf(initial)
        var refresh: (() -> Unit)? = null
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(backgroundScope.coroutineContext + clock)
        val job = backgroundScope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(Root(), recomposer)
        fun draw() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                runCurrent()
                if (clock.hasAwaiters) clock.sendFrame(currentTime * 1000000)
                runCurrent()
            }
        }
        var inputs = 1
        // Isolate the legacy form timing from the two startup risk reads. Its first
        // probe must reach the wire before the simulated changes at t = 600 ms.
        if (legacy) advanceTimeBy(2 * 300L)
        val start = currentTime
        if (refusal) assertEquals(loginTime, start)
        suspend fun pushPosition(q: Int) {
            fake.account.entity("position", buildJsonObject {
                put("accountId", 100); put("id", 900); put("contractId", 200)
                put("netPos", q); put("netPrice", 5500); put("timestamp", "2026-10-28T12:35:00Z")
            })
            runCurrent()
            account = sessions[0].state.value
            assertEquals(q * 100L, account.positions.single().lotsHundredths)
            inputs++
            draw()
        }
        if (name.startsWith("ws")) account = sessions[0].state.value
        if (name != "off" && !refusal) ApiDiagnostics.enable {}
        try {
            composition.setContent {
                if (mounted) {
                    val session = sessions[selected]
                    refresh = rememberQuantityCapacity(cache, id, session, symbols[instrument], draft,
                        account.copy(accountId = session.account.id), ready, false).second
                    if (name == "twoAccounts") rememberQuantityCapacity(cache, id, sessions[1], symbols[instrument], draft, account.copy(accountId = "101"), ready, false)
                    if (name == "concurrent") rememberQuantityCapacity(cache, id, session, symbols[instrument], draft, account, ready, false)
                }
            }
            draw()
            fun change(ms: Long, block: () -> Unit) {
                advanceTimeBy(ms)
                block()
                inputs++
                draw()
            }
            when (name) {
                "pos", "orders", "mixed", "same", "reorder", "off", "other", "hyperprop" -> repeat(100) { n ->
                    change(3) {
                        account = when {
                            name == "same" -> account.copy(balanceMicros = n.toLong())
                            name == "reorder" -> account.copy(positions = account.positions.reversed(), orders = account.orders.reversed())
                            name == "orders" || name == "mixed" && n % 2 == 1 -> account.copy(orders = listOf(pending(n + 3)))
                            else -> account.copy(positions = listOf(position(n + 3)))
                        }
                    }
                }
                "during", "drop", "revision" -> change(600) {
                    if (name == "drop") limit = 2
                    account = if (name == "revision") account.copy(orderCapacityRevision = "v2")
                        else account.copy(positions = listOf(position(7)))
                }
                "wsBurst" -> repeat(100) { advanceTimeBy(3); pushPosition(it + 1) }
                "wsDuring", "wsDrop" -> {
                    advanceTimeBy(600)
                    if (name == "wsDrop") limit = 2
                    pushPosition(1)
                }
                "edgeBefore", "edgeAfter" -> change(if (name == "edgeBefore") 399 else 401) {
                    account = account.copy(positions = listOf(position(9)))
                }
                "sameExact" -> repeat(100) { change(3) { account = initial.copy() } }
                "queuedChange" -> {
                    change(200) { account = account.copy(positions = listOf(position(7))) }
                    change(400) { account = initial }
                }
                "lateRefresh" -> change(1600) { refresh!!.invoke() }
                "lateReorder" -> change(1600) { account = account.copy(orders = account.orders.reversed()) }
                "lockedBurst", "zeroBurst", "failBurst" -> change(200) { account = account.copy(positions = listOf(position(7))) }
                "batchABA" -> {
                    change(120) { account = account.copy(positions = listOf(position(7))) }
                    change(40) { account = initial }
                }
                "aba" -> {
                    change(600) { account = account.copy(positions = listOf(position(9))) }
                    change(40) { account = initial }
                }
                "contract", "account", "side", "limit", "stop", "manual" -> repeat(9) { i -> change(35) {
                    when (name) {
                        "contract" -> instrument = 1 - instrument
                        "account" -> selected = 1 - selected
                        "side" -> draft = draft.copy(side = if (draft.side == Side.BUY) Side.SELL else Side.BUY)
                        "manual" -> refresh!!.invoke()
                        else -> draft = draft.copy(entry = (5501 + i).toString())
                    }
                } }
                "duringContract" -> change(600) { instrument = 1 }
                "duringAccount" -> change(600) { selected = 1 }
                "duringSide" -> change(600) { draft = draft.copy(side = Side.SELL) }
                "stream" -> repeat(100) { n -> change(50) { account = account.copy(positions = listOf(position(n + 3))) } }
                "remount" -> { change(1600) { mounted = false }; change(10) { mounted = true } }
                "wireReconnect" -> {
                    advanceTimeBy(600)
                    fake.account.queue.close()
                    runCurrent()
                    assertFalse(broker.market.value.tradingReady)
                    change(0) { ready = false }
                    sockets = MockTradovateWire().also { it.snapshot = fake.snapshot }
                    advanceTimeBy(4500) // Actual broker reconnect loop uses a 3000 ms delay.
                    runCurrent()
                    assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
                    change(0) { ready = true }
                }
                "reconnect" -> { change(600) { ready = false }; change(300) { ready = true } }
            }
            if (name == "lateDenied") {
                advanceTimeBy(600)
                assertTrue(probes.isEmpty(), "no speculative search before the decision")
                deniedGate.complete(Unit)
            }
            if (refusal) {
                advanceTimeBy(600)
                draw()
                advanceTimeBy(29400)
            } else advanceTimeBy(30000)
            draw()
            if (legacy && name == "failBurst") {
                // The second logical search cannot reach the wire during a user 429.
                assertEquals(2, calls)
                assertEquals(listOf(5L), probes)
                assertNull(result)
                val wait = broker.apiUsage.value.cooldownMs
                assertTrue(wait > 0)
                advanceTimeBy(wait)
                draw()
                assertEquals(1, probes.size)
                change(0) { refresh!!.invoke() }
                advanceTimeBy(1420)
                draw()
            }
            if (!legacy) println("FORM $name rest=${routes.groupingBy { it }.eachCount()} ws=$frames")
            val summary = ApiDiagnostics.summary()
            fun metric(key: String) = Regex("(^| )$key=([^ ]+)", RegexOption.MULTILINE)
                .find(summary)?.groupValues?.get(2)?.substringBefore('\n')?.substringAfterLast('/') ?: "-"
            val keys = "ENTRY SEARCH REPEAT FAST_CONFIRMED FULL RESERVED SENT SEARCH_CANCEL REST_QUEUE_CANCEL sendsPerSearch maxPerSearch".split(" ")
            if (!legacy) println("ROW $name $inputs $calls " + keys.joinToString(" ") { metric(it) } + " ${probes.size} ${if (end == 0L) 0L else end - start} $result ${probes.joinToString(",")}")
            if (refusal) {
                assertEquals(1, calls)
                assertEquals(listOf("userAccountPositionLimit/deps?masterid=100"),
                    fake.requests.map { it.path }.filter { it.startsWith("userAccount") })
                assertEquals("1",metric("CONFIG_DENIED"))
                assertEquals("1",metric("SEARCH"))
                assertEquals("1",metric("CONFIG_FALLBACK"))
                assertEquals(listOf(5L, 6L), probes)
                assertTrue(destinations.all { it == (100L to 200L) })
            }
            if (name != "off") assertEquals(probes.size.toString(), metric("SENT"))
            if (!legacy && !refusal && name !in setOf("other", "hyperprop")) {
                val manual = name == "manual" || name == "lateRefresh"
                assertEquals(if (manual) 1 else 0, calls, name)
                assertEquals(if (manual) listOf(5L, 6L) else emptyList(), probes, name)
                assertEquals(if (manual) 500L else null, result, name)
                assertTrue(times.zipWithNext().all { (a,b) -> b-a >= 1000 })
                assertTrue("user/item" !in frames)
                if (name == "off") assertEquals("disabled", summary)
                else assertEquals(calls.toString(), metric("SEARCH"), name)
                return
            }
            if (name in listOf("429", "timeout", "socketTimeout")) assertNull(result, name)
            else assertEquals(limit * 100, result, name)
            assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 1000 }, name)
            if (name in listOf("contract", "duringContract")) assertEquals(201L, destinations.last().second)
            if (name in listOf("account", "duringAccount")) assertEquals(101L, destinations.last().first)
            if (name == "twoAccounts") assertEquals(setOf(100L, 101L), destinations.map { it.first }.toSet())
            if (name == "off") assertEquals("disabled", summary)
            if (name == "429" || name == "failBurst") assertEquals("1", metric("HTTP_429"))
            if (name == "socketTimeout" || name == "timeout") assertEquals("1", metric("TIMEOUT"))
            if (name == "stream") assertTrue(times.first() - start == 400L && times.last() - start > 5000L)
            val expectedCalls = when (name) {
                "stream" -> 4
                "failBurst" -> 3
                "during", "drop", "aba", "duringContract", "duringAccount", "duringSide", "remount", "concurrent",
                "revision", "reconnect", "other", "hyperprop", "twoAccounts", "lateReorder",
                "lateRefresh", "wsDuring", "wsDrop", "edgeAfter", "queuedChange", "wireReconnect", "lockedBurst", "zeroBurst" -> 2
                else -> 1
            }
            assertEquals(expectedCalls, calls, name)
            if (name == "concurrent") { assertEquals("1",metric("SEARCH")); assertEquals("1",metric("CAPACITY_SHARED")) }
            val expected = when (name) {
                "concurrent" -> "5,6" // two form callers share one verified boundary
                "high" -> "8,1,2,4,8,6,5,5,6"
                "low" -> "2,3,1,2,4,8,6,5,5,6"
                "cold" -> "1,2,4,8,6,5,5,6"
                // Only a completed prior search can probe the adjacent quantity before falling back.
                "drop" -> "5,6,5,4,1,2,4,3,2,3"
                "wsDrop" -> "5,5,1,2,4,3,2,3"
                "lockedBurst", "zeroBurst" -> "1,1,2,4,8,6,5,5,6"
                "duringContract", "duringAccount", "duringSide", "reconnect", "failBurst", "wsDuring", "wireReconnect" -> "5,5,6"
                "429", "timeout", "socketTimeout" -> "5"
                "other", "hyperprop" -> ""
                else -> List(expectedCalls) { "5,6" }.joinToString(",")
            }
            assertEquals(expected, probes.joinToString(","), name)
            if (name in listOf("pos", "orders", "mixed", "wsBurst", "batchABA", "edgeBefore", "off"))
                assertEquals(1420L, end - start, name)
        } finally {
            composition.dispose()
            recomposer.cancel()
            job.cancel()
            broker.disconnect()
            ApiDiagnostics.disable()
            runCurrent()
        }
    }
}
