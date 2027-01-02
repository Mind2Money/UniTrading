package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

private const val TEST_TIME = 1_798_589_000_000L
private val TEST_INSTANT get() = kotlin.time.Instant.fromEpochMilliseconds(TEST_TIME).toString()
private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
private fun fakeToken(user: Long = 42) = "eyJhbGciOiJub25lIn0." + Base64.UrlSafe.encode("{\"sub\":$user,\"exp\":4102444800}".encodeToByteArray()).trimEnd('=') + ".test-signature-only"

class MockTradovateWire : TradovateWire {
    data class Request(val method: String, val path: String, val body: JsonObject?)
    val requests = mutableListOf<Request>()
    val requestHosts = mutableListOf<TradovateHosts>()
    /** REST calls to these hosts get the redirect a moved organisation's users get from the default hosts. */
    var redirecting: TradovateHosts? = null
    val socketUrls = mutableListOf<String>()
    val account = MockSocket(false)
    val market = MockSocket(true)
    var explicitRiskRefusal = false
    var marketOrderId: Long? = null
    var failWrite = false
    var rejectWrite = false
    var rejectMarket = false
    var capacityCheck: (JsonObject) -> JsonObject = { obj("""{"rejectReason":"Success"}""") }
    /** Runs on each accepted order write before its reply: the account events the server would send for it. */
    var onOrder: suspend (path: String, body: JsonObject?) -> Unit = { _, _ -> }
    var numericChartTime = false
    var chartEventHasRequestId = false
    var fractionalChartId = false
    var reducedPrecisionChartTime = false
    var renewal = obj("""{"accessToken":"renewed-test-token-1234567890","expirationTime":"2100-01-01T00:00:00Z"}""")
    val feeResponses = mutableMapOf<Long, JsonArray>()
    val historyItems = mutableMapOf<String, JsonArray>()
    val balanceSnapshots = mutableMapOf<Long, JsonObject>()
    val deferredBalances = mutableMapOf<Long, CompletableDeferred<JsonObject>>()
    var snapshot = obj("""{
      "accounts":[{"id":100,"name":"Demo account","userId":42},{"id":101,"name":"Second account","userId":42},{"id":999,"name":"Foreign account","userId":9}],
      "contracts":[{"id":200,"name":"MESZ6","contractMaturityId":300}],
      "contractMaturities":[{"id":300,"productId":400,"expirationMonth":202612}],
      "products":[{"id":400,"name":"MES","description":"Micro E-mini S&P","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":5}],
      "currencies":[{"id":1,"name":"USD"}],
      "cashBalances":[{"id":1,"accountId":100,"currencyId":1,"amount":25000,"timestamp":"$TEST_INSTANT"}],
      "positions":[],"orders":[],"orderVersions":[],"fills":[]
    }""")
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        requests.add(Request(method, path, body))
        requestHosts.add(hosts)
        if (hosts == redirecting && !path.startsWith("auth/")) throw TradovateRemoteException(307, "Tradovate HTTP 307")
        if (riskEndpoint(path)) {
            if (explicitRiskRefusal)
                throw checkNotNull(riskFailure(403, obj("""{"errorText":"Permission denied: $LIMITS"}"""),path))
            return JsonArray(emptyList())
        }
        if (path == "order/dryrun") return capacityCheck(requireNotNull(body))
        if (path == "fillPair/list") return snapshot["fillPairs"] ?: JsonArray(emptyList())
        if (path.startsWith("fillFee/items?ids=")) {
            val ids = path.substringAfter('=').split(',').map { it.toLong() }
            return JsonArray(ids.reversed().flatMap { feeResponses[it].orEmpty() })
        }
        if (path.startsWith("fillFee/deps")) return feeResponses[path.substringAfter("masterid=").toLong()] ?: JsonArray(emptyList())
        if (path.startsWith("fill/items") || path.startsWith("order/items")) return historyItems[path.substringBefore('/')] ?: JsonArray(emptyList())
        if (path == "auth/renewaccesstoken") return renewal
        if (path == "account/list") return JsonArray(snapshot.array("accounts").filter { it.long("id") != 999L })
        if (path.startsWith("cashBalance/")) {
            deferredBalances.remove(body?.long("accountId"))?.let { return it.await() }
            return balanceSnapshots[body?.long("accountId")]
                ?: obj("""{"totalCashValue":25000,"netLiq":25000,"initialMargin":0}""")
        }
        if (path.startsWith("contract/suggest")) return snapshot["contracts"]!!
        if (path.startsWith("order/")) {
            if (failWrite) throw TradovateRemoteException(0, "timeout")
            if (rejectWrite) return obj("""{"failureReason":"Unauthorized","failureText":"Trading disabled"}""")
            onOrder(path, body)
            if (path == "order/placeorder") marketOrderId?.let { return obj("""{"orderId":$it}""") }
            if (path == "order/placeoco") return obj("""{"orderId":711,"ocoId":712}""")
            return obj("""{"orderId":700,"oso1Id":701,"oso2Id":702}""")
        }
        error("Unexpected REST request: $path")
    }
    override suspend fun socket(url: String): TradovateWireSocket {
        socketUrls.add(url)
        return if (url.contains("md")) market else account
    }
    override fun close() { account.queue.close(); market.queue.close() }

    inner class MockSocket(private val md: Boolean) : TradovateWireSocket {
        val queue = Channel<String>(Channel.UNLIMITED).apply { trySend("o") }
        val sent = mutableListOf<String>()
        val bodies = mutableMapOf<String, String>()
        override suspend fun send(text: String) {
            if (text == "[]") return
            val parts = text.split('\n')
            val route = parts[0]; val id = parts[1].toInt()
            sent.add(route)
            bodies[route] = text.substringAfter("\n\n")
            val data = when (route) {
                "user/syncrequest" -> {
                    val request = obj(bodies.getValue(route))
                    val types = request["entityTypes"] as? JsonArray
                    if (types?.any { it.jsonPrimitive.content == "account" } == true) snapshot
                    else obj("""{"accounts":[],"orders":[],"orderVersions":[],"positions":[],"fills":[]}""")
                }
                "md/subscribequote" -> if (rejectMarket) obj("""{"errorCode":"AccessDenied","errorText":"No market entitlement"}""") else obj("""{"mode":"RealTime"}""")
                "md/getChart" -> if (fractionalChartId) obj("""{"historicalId":12.5,"realtimeId":13.5}""") else obj("""{"historicalId":12,"realtimeId":13}""")
                else -> obj("{}")
            }
            queue.send("a[${buildJsonObject { put("s", 200); put("i", id); put("d", data) }}]")
            if (route == "md/subscribequote" && !rejectMarket) quote()
            if (route == "md/getChart") {
                val stamp = when {
                    reducedPrecisionChartTime -> "\"2026-10-28T12:35Z\""
                    numericChartTime -> TEST_TIME.toString()
                    else -> "\"$TEST_INSTANT\""
                }
                val correlation = if (chartEventHasRequestId) "\"i\":$id," else ""
                val chartId = if (fractionalChartId) "1.25e1" else "12"
                queue.send("""a[{$correlation"e":"chart","d":{"charts":[{"id":$chartId,"bars":[{"timestamp":$stamp,"open":5500,"high":5501,"low":5499.75,"close":5500.25,"upVolume":3,"downVolume":2}]}]}}]""")
            }
        }
        suspend fun quote(bid: String = "5500", ask: String = "5500.25", time: Long = TEST_TIME) {
            queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"${kotlin.time.Instant.fromEpochMilliseconds(time)}","entries":{"Bid":{"price":$bid},"Offer":{"price":$ask}}}]}}]""")
        }
        suspend fun entity(type: String, data: JsonObject) { queue.send("a[${buildJsonObject { put("e", "props"); putJsonObject("d") { put("entityType", type); put("eventType", "Updated"); put("entity", data) } }}]") }
        override suspend fun receive() = queue.receiveCatching().getOrNull()
        override suspend fun close() { queue.close() }
    }
}

class TradovateTests {

    @Test fun commandTakesNextSlotAndCancellationCannotParkHistory() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val order = mutableListOf<Pair<String, Long>>()
        suspend fun write(name: String) = queue.request({ true }, urgent = true) { order += name to currentTime }
        write("first")
        val fee = launch { queue.request({ true }, background = true) { order += "fee" to currentTime } }
        advanceTimeBy(100)
        queue.duringExecution {
            write("cancel")
            delay(450) // WS confirms after the next standard send slot
            write("oco")
        }
        fee.join()
        assertEquals(listOf("first" to 0L, "cancel" to 300L, "oco" to 750L, "fee" to 1050L), order)
        val cancelled = launch { queue.duringExecution { awaitCancellation() } }
        runCurrent()
        val resumed = async { queue.request({ true }, background = true) { currentTime } }
        advanceTimeBy(2000)
        assertFalse(resumed.isCompleted)
        cancelled.cancelAndJoin()
        assertEquals(3050L, resumed.await())
    }

    @Test fun slowHistoryLeavesTransportRoomForWrites() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val gate = CompletableDeferred<Unit>()
        var active = 0
        val held = List(12) { launch {
            queue.request({ true }, background = true) { active++; gate.await() }
        } }
        advanceTimeBy(2400)
        assertEquals(6, active)
        queue.duringExecution {
            queue.request({ true }, urgent = true) { assertEquals(2400L, currentTime) }
        }
        gate.complete(Unit)
        held.joinAll()
        assertEquals(12, active)
    }

    @Test fun netFirstThenPartialTargetFillOnlyShrinksExcessStop() = runTest {
        val (_, wire) = ready()
        suspend fun position(net: Int) = wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":$net,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        position(50)
        for (leg in 701..702) {
            val terms = if (leg == 701) """"orderType":"Stop","stopPrice":5490""" else """"orderType":"Limit","price":5510"""
            wire.account.entity("order", obj("""{"id":$leg,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":${1403-leg},"timestamp":"$TEST_INSTANT"}"""))
            wire.account.entity("orderVersion", obj("""{"id":${1000+leg},"orderId":$leg,"orderQty":50,$terms}"""))
        }
        runCurrent()
        position(30)
        runCurrent()
        wire.account.entity("fill", obj("""{"id":9001,"orderId":702,"contractId":200,"action":"Sell","qty":20,"price":5510,"active":true,"timestamp":"$TEST_INSTANT"}"""))
        advanceTimeBy(1000); runCurrent()
        val stop = wire.requests.single { it.path.startsWith("order/") }
        assertEquals("order/modifyorder", stop.path)
        assertEquals(701L, stop.body!!.long("orderId"))
        assertEquals(30L, stop.body!!.long("orderQty"))
        wire.account.entity("orderVersion", obj("""{"id":2701,"orderId":701,"orderQty":30,"orderType":"Stop","stopPrice":5490}"""))
        advanceTimeBy(1000); runCurrent()
        assertEquals(1, wire.requests.count { it.path.startsWith("order/") })
    }

    @Test fun copySettlesCancelledEntryFromMatchingExecutionReportOnly() = runTest {
        val (broker, wire) = ready(copyReports = true)
        assertContains(wire.account.bodies.getValue("user/syncrequest"), "\"executionReport\"")
        val orders = broker.openSession("100").state
        suspend fun terminal() = broker.copyTerminalLots("100", "MESZ6", "700")
        suspend fun report(id: Int, account: Int = 100, contract: Int = 200, order: Int = 700,
                           status: String = "Canceled", total: Int = 0) {
            wire.account.entity("executionReport", obj("""{"id":$id,"accountId":$account,"contractId":$contract,
                "orderId":$order,"action":"Buy","execType":"$status","ordStatus":"$status","cumQty":$total}"""))
            runCurrent()
        }
        wire.account.entity("order", obj("""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
        wire.account.entity("orderVersion", obj("""{"id":800,"orderId":700,"orderQty":2,"orderType":"Limit","price":5490}"""))
        runCurrent()
        assertEquals("700", orders.value.orders.single().id)
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"PendingCancel"}"""))
        report(900, status = "PendingCancel")
        assertNull(terminal())
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Canceled"}"""))
        runCurrent()
        assertTrue(orders.value.orders.isEmpty())
        assertNull(terminal(), "a missing cumulative field is not a zero fill")
        val before = wire.requests.size
        report(901, account = 101)
        report(902, contract = 201)
        report(903, order = 701)
        assertNull(terminal())
        report(904)
        assertEquals(0L, terminal())
        assertNull(broker.copyTerminalLots("101", "MESZ6", "700"))
        assertNull(broker.copyTerminalLots("100", "MESH7", "700"))
        assertEquals(before, wire.requests.size)
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Working"}"""))
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Canceled"}"""))
        runCurrent()
        assertNull(terminal(), "a previous terminal report must not survive a return to Working")
    }

    @Test fun copyCancelReportCannotSettleWhileOrderIsWorkingOrPartialFillIsMissing() = runTest {
        val (broker, wire) = ready(copyReports = true)
        suspend fun terminal() = broker.copyTerminalLots("100", "MESZ6", "700")
        wire.account.entity("order", obj("""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
        wire.account.entity("orderVersion", obj("""{"id":800,"orderId":700,"orderQty":2,"orderType":"Limit","price":5490}"""))
        wire.account.entity("executionReport", obj("""{"id":900,"accountId":100,"contractId":200,
            "orderId":700,"action":"Buy","execType":"Canceled","ordStatus":"Canceled","cumQty":1}"""))
        runCurrent()
        assertNull(terminal())
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Canceled"}"""))
        runCurrent()
        assertNull(terminal())
        wire.account.entity("fill", obj("""{"id":910,"orderId":700,"contractId":200,"action":"Buy",
            "qty":1,"price":5490,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        assertNull(terminal(), "the partial fill has not reached the position yet")
        wire.account.entity("position", obj("""{"id":920,"accountId":100,"contractId":200,"netPos":1,"netPrice":5490}"""))
        runCurrent()
        assertEquals(100L, terminal())
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Canceled","cumQty":0}"""))
        runCurrent()
        assertNull(terminal())
    }

    @Test fun copySyncAcceptsAnExplicitCancellationButNeverAMissingOrderOrStaleSnapshot() = runTest {
        val (broker, wire) = ready(copyReports = true)
        suspend fun terminal() = broker.copyTerminalLots("100", "MESZ6", "700")
        val canceled = obj("""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Canceled","cumQty":null}""")
        val version = obj("""{"id":800,"orderId":700,"orderQty":2,"orderType":"Limit","price":5490}""")
        wire.account.entity("orderVersion", version)
        wire.account.entity("order", canceled)
        val noTotal = obj("""{"id":899,"accountId":100,"contractId":200,
            "orderId":700,"action":"Buy","execType":"Canceled","cumQty":null}""")
        wire.account.entity("executionReport", noTotal)
        runCurrent()
        assertNull(terminal())
        wire.snapshot = JsonObject(wire.snapshot + mapOf("orders" to JsonArray(listOf(canceled)),
            "orderVersions" to JsonArray(listOf(version)), "executionReports" to JsonArray(listOf(noTotal))))
        broker.resynchronize()
        assertEquals(0L, terminal())
        wire.account.entity("order", obj("""{"id":700,"ordStatus":"Working"}"""))
        wire.account.entity("order", canceled)
        runCurrent()
        assertNull(terminal())
        val report = obj("""{"id":900,"accountId":100,"contractId":200,
            "orderId":700,"action":"Buy","execType":"Canceled","ordStatus":"Canceled","cumQty":1}""")
        wire.snapshot = JsonObject(wire.snapshot + ("executionReports" to JsonArray(listOf(report))))
        broker.resynchronize()
        assertNull(terminal(), "reported fill is missing from the synchronized book")
        wire.snapshot = JsonObject(wire.snapshot + ("orders" to JsonArray(emptyList())))
        broker.resynchronize()
        assertNull(terminal())
    }

    @Test fun optionalCopyEntryUsesPlainMarketOrOnlyTheRequestedTarget() = runTest {
        for (tp in listOf(null, 5_510_000_000L)) {
            val (broker, wire) = ready()
            val account = broker.openSession("100")
            val result = withContext(CopyOrderOrigin + CopyWriteFence { true }) {
                account.placeOrder("optional", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, takeProfit = tp))
            }
            assertTrue(result.accepted, result.message)
            val sent = wire.requests.single { it.path.startsWith("order/") }
            assertEquals(if (tp == null) "order/placeorder" else "order/placeoso", sent.path)
            val body = assertNotNull(sent.body)
            assertEquals(true, body.bool("isAutomated"))
            assertEquals("Market", body.str("orderType"))
            assertNull(body["bracket2"])
            if (tp == null) assertNull(body["bracket1"])
            else assertEquals("Limit", body.getValue("bracket1").jsonObject.str("orderType"))
        }
    }

    @Test fun copyRemovalRequiresTheExactCancelledOrderAndNoFill() = runTest {
        val (broker, wire) = ready()
        suspend fun update(status: String, qty: Int) {
            wire.account.entity("order", obj("""{"id":711,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"$status","cumQty":$qty}"""))
            runCurrent()
        }
        suspend fun cancelled() = broker.copyProtectionCancelled("100", "MESZ6", "711")
        assertFalse(cancelled())
        update("Working", 0)
        assertFalse(cancelled())
        update("Canceled", 0)
        assertTrue(cancelled())
        assertFalse(broker.copyProtectionCancelled("101", "MESZ6", "711"))
        assertFalse(broker.copyProtectionCancelled("100", "MESH7", "711"))
        update("Canceled", 1)
        assertFalse(cancelled())
        update("Filled", 1)
        assertFalse(cancelled())
    }

    @Test fun copyFenceIsRecheckedAtRestAdmissionAndRefusalLeavesNoPendingWrite() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        var checks = 0
        val result = withContext(CopyOrderOrigin + CopyWriteFence { ++checks == 1 }) {
            account.placeOrder("copy-stale", order)
        }
        assertEquals(CommandOutcome.NOT_SENT, result.outcome)
        assertEquals(2, checks)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
        assertTrue(broker.market.value.tradingReady)
        assertTrue(account.placeOrder("manual-next", order).accepted)
        assertEquals(false, wire.requests.single { it.path == "order/placeorder" }.body!!.bool("isAutomated"))
    }

    @Test fun copyMarksTheOsoAndPreservesTheEntryId() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 100, 5_499_000_000, 5_490_000_000, 5_510_000_000)
        val result = withContext(CopyOrderOrigin + CopyWriteFence { true }) { account.placeOrder("copy-entry", order) }
        assertTrue(result.accepted, result.message)
        assertEquals("700", result.entityId)
        assertEquals(true, wire.requests.single { it.path == "order/placeoso" }.body!!.bool("isAutomated"))
        assertEquals(result, withContext(CopyOrderOrigin + CopyWriteFence { true }) { account.placeOrder("copy-entry", order) })
        assertEquals(1, wire.requests.count { it.path.startsWith("order/") })
    }

    @Test fun copyRepriceDoesNotChangeTheNextManualCancelOnTheSameAccount() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        wire.account.entity("order", obj("""{"id":710,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Stop","stopPrice":5510}"""))
        runCurrent()
        val changed = withContext(CopyOrderOrigin) { account.modifyOrder("copy-edit", "710", 1110, 5_511_000_000) }
        assertTrue(changed.accepted, changed.message)
        assertEquals(true, wire.requests.single { it.path == "order/modifyorder" }.body!!.bool("isAutomated"))
        wire.account.entity("orderVersion", obj("""{"id":1111,"orderId":710,"orderQty":1,"orderType":"Stop","stopPrice":5511}"""))
        runCurrent()
        assertTrue(account.cancelOrder("manual-cancel", "710").accepted)
        assertEquals(false, wire.requests.single { it.path == "order/cancelorder" }.body!!.bool("isAutomated"))
    }

    @Test fun withdrawnCopyCloseNeverReachesRest() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val account = broker.openSession("100")
        val result = withContext(CopyOrderOrigin + CopyWriteFence { false }) {
            account.closePosition("paused-copy", account.state.value.positions.single().id)
        }
        assertEquals(CommandOutcome.NOT_SENT, result.outcome)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
        assertTrue(broker.market.value.tradingReady)
    }

    @Test fun unknownCopyLiquidationRecoversFromAccountEventsWithoutASecondWrite() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        suspend fun push(type: String, row: String) = wire.account.entity(type, obj(row))
        suspend fun position(qty: Int) = push("position", """{"id":900,"accountId":100,"contractId":200,"netPos":$qty,"netPrice":5500,"timestamp":"$TEST_INSTANT"}""")
        position(1)
        runCurrent()
        wire.failWrite = true
        val receipt = withContext(CopyOrderOrigin + CopyWriteFence { true }) {
            account.closePosition("copy-close", account.state.value.positions.single().id)
        }
        assertEquals(CommandOutcome.UNKNOWN, receipt.outcome)
        assertFalse(broker.market.value.tradingReady)
        wire.failWrite = false
        advanceTimeBy(539)
        push("order", """{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Filled"}""")
        push("fill", """{"id":510,"orderId":710,"contractId":200,"action":"Sell","qty":1,"price":5500,"active":true,"timestamp":"$TEST_INSTANT"}""")
        position(0)
        runCurrent()
        assertTrue(broker.market.value.tradingReady)
        assertTrue(account.state.value.holdingsComplete)
        assertTrue(account.state.value.positions.isEmpty() && account.state.value.orders.isEmpty())
        assertEquals(Side.SELL, account.state.value.executions.single().side)
        assertEquals(100L, account.state.value.executions.single().lotsHundredths)
        assertEquals(1, wire.requests.count { it.path == "order/liquidateposition" })
    }

    @Test fun lateCopyStopShrinksAndDoesNotBlockAConfirmedExit() = runTest {
        val (broker, wire) = ready()
        val session = broker.openSession("100")
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":-1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        wire.account.entity("order", obj("""{"id":701,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":2001,"orderId":701,"orderQty":3,"orderType":"Stop","stopPrice":5510,"text":"UT-P-single"}"""))
        runCurrent()
        val frame = session.state.value
        val p = frame.positions.single()
        assertTrue(frame.orders.single().isProtection)
        assertFalse(broker.shrinkCopyProtection("100", p, CopyWriteFence { false }))
        assertTrue(broker.shrinkCopyProtection("100", p, CopyWriteFence { true }))
        advanceTimeBy(1500)
        runCurrent()
        assertEquals(1L, wire.requests.single { it.path == "order/modifyorder" }.body!!.long("orderQty"))
        val exit = CopyLiquidation("100", p, frame.orders)
        assertFalse(broker.market.value.tradingReady)
        assertFalse(broker.copyReady("100"))
        assertTrue(broker.copyReady("100", exit))
        assertFalse(session.closePosition("normal", p.id).accepted)
        withContext(CopyOrderOrigin + exit + CopyWriteFence { true }) {
            val result = session.closePosition("copy", p.id)
            assertTrue(result.accepted, result.message)
            assertFalse(session.closePosition("again", p.id).accepted)
        }
        assertEquals(1, wire.requests.count { it.path == "order/liquidateposition" })
    }

    @Test fun sameLoginCapacityCheckUsesTheCopyAccountWithoutUnblockingManualOrders() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val a = broker.openSession("100")
        val b = broker.openSession("101")
        wire.failWrite = true
        assertEquals(CommandOutcome.UNKNOWN, a.closePosition("first", a.state.value.positions.single().id).outcome)
        wire.failWrite = false
        wire.capacityCheck = { body ->
            val qty = body.array("orders").single().long("orderQty")!!
            obj(if (qty <= 5) """{"rejectReason":"Success"}""" else """{"rejectReason":"MaxPosLimitReached"}""")
        }
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        assertNull(b.orderCapacity(request, 500).maximumLotsHundredths)
        withContext(CopyOrderOrigin) {
            assertNull(a.orderCapacity(request, 500).maximumLotsHundredths)
            assertEquals(500L, b.orderCapacity(request, 500).maximumLotsHundredths)
        }
        assertFalse(broker.market.value.tradingReady)
        assertNull(b.orderCapacity(request, 500).maximumLotsHundredths)
    }

    @Test fun sameLoginUnknownCopyExitDoesNotBlockOtherAccount() = runTest {
        val (broker, wire) = ready()
        for (account in 100..101) wire.account.entity("position",
            obj("""{"id":${800 + account},"accountId":$account,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val first = broker.openSession("100")
        val second = broker.openSession("101")
        val p = first.state.value.positions.single()
        val q = second.state.value.positions.single()
        wire.failWrite = true
        withContext(CopyOrderOrigin + CopyWriteFence { true }) {
            assertEquals(CommandOutcome.UNKNOWN, first.closePosition("first", p.id).outcome)
        }
        wire.failWrite = false
        assertFalse(broker.market.value.tradingReady)
        assertFalse(second.closePosition("normal", q.id).accepted)
        withContext(CopyOrderOrigin + CopyWriteFence { true }) {
            assertFalse(first.closePosition("duplicate", p.id).accepted)
            val result = second.closePosition("other", q.id)
            assertTrue(result.accepted, result.message)
        }
        assertEquals(listOf(100L, 101L), wire.requests.filter { it.path == "order/liquidateposition" }.map { it.body!!.long("accountId") })
    }

    @Test fun copyLiquidationIsAutomated() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val account = broker.openSession("100")
        val result = withContext(CopyOrderOrigin) { account.closePosition("copy-close", account.state.value.positions.single().id) }
        assertTrue(result.accepted, result.message)
        assertEquals(true, wire.requests.single { it.path == "order/liquidateposition" }.body!!.bool("isAutomated"))
    }

    @Test fun marketAddWithOco() = marketSync(long = true, oco = true)
    @Test fun marketAddWithOsoReceipt() = marketSync(long = true, oco = false)
    @Test fun shortAddAndReduce() = marketSync(long = false, oco = true)
    @Test fun shortAddAndReduceByReceipt() = marketSync(long = false, oco = false)
    @Test fun staleAddAckAfterReduction() = marketSync(long = true, oco = true, reverseEarly = true)
    @Test fun staleReductionAckAfterAdd() = marketSync(long = true, oco = false, reverseEarly = true, reduceFirst = true)
    @Test fun addWithNativeResizeIsNotDuplicated() = marketSync(long = true, oco = true, native = true)
    @Test fun addDoesNotEnlargeManualPartialProtection() = marketSync(long = true, oco = true, manual = true)
    @Test fun addDoesNotTouchAnotherOppositeOrder() = marketSync(long = true, oco = true, unrelated = true)
    @Test fun addDoesNotRetryAfterRefusal() = marketSync(long = true, oco = true, refuse = true)
    @Test fun addDoesNotSendTargetBeforeStopAcknowledgement() = marketSync(long = true, oco = true, missingAck = true)

    private fun marketSync(long: Boolean, oco: Boolean, reverseEarly: Boolean = false, reduceFirst: Boolean = false,
        native: Boolean = false, manual: Boolean = false, unrelated: Boolean = false,
        refuse: Boolean = false, missingAck: Boolean = false) = runTest {
        val (broker, wire) = ready()
        val session = broker.openSession("100")
        val direction = if (long) Side.BUY else Side.SELL
        val entry = if (long) "Buy" else "Sell"
        val exit = if (long) "Sell" else "Buy"
        val stop = if (long) 5490 else 5510
        val target = if (long) 5510 else 5490
        val firstNet = if (reduceFirst) 1 else 3
        var revision = 2000
        suspend fun push(type: String, data: String) = wire.account.entity(type, obj(data))
        suspend fun position(qty: Int) = push("position", """{"id":900,"accountId":100,"contractId":200,"netPos":${if(long) qty else -qty},"netPrice":5500,"timestamp":"$TEST_INSTANT"}""")
        suspend fun version(id: Int, qty: Int) {
            val terms = if (id == 701) """"orderType":"Stop","stopPrice":$stop""" else """"orderType":"Limit","price":$target"""
            push("orderVersion", """{"id":${++revision},"orderId":$id,"orderQty":$qty,$terms}""")
        }
        fun writes() = wire.requests.filter { it.path == "order/modifyorder" }.map { it.body!! }
        fun verify(vararg expected: Pair<Long, Long>) {
            assertEquals(expected.toList(), writes().map { it.long("orderId") to it.long("orderQty") })
            writes().forEach {
                if (it.long("orderId") == 701L) assertEquals(stop * 1_000_000L, it.priceValue("stopPrice"))
                else assertEquals(target * 1_000_000L, it.priceValue("price"))
            }
            assertTrue(wire.requests.none { it.path == "order/cancelorder" || it.path == "order/placeoco" })
        }
        val opened = session.placeOrder("open-two", OrderRequest("MESZ6", direction, OrderKind.MARKET, 200,
            stopLoss = stop * 1_000_000L, takeProfit = target * 1_000_000L))
        assertTrue(opened.accepted, opened.message)
        push("order", """{"id":700,"accountId":100,"contractId":200,"action":"$entry","ordStatus":"Filled","clOrdId":"UT-open-two"}""")
        position(2)
        for (id in 701..702) {
            val peer = if (oco) ""","ocoId":${1403-id}""" else ""
            push("order", """{"id":$id,"accountId":100,"contractId":200,"action":"$exit","ordStatus":"Working","parentId":700$peer}""")
            version(id, if (manual) 1 else 2)
        }
        if (unrelated) {
            push("order", """{"id":730,"accountId":100,"contractId":200,"action":"$exit","ordStatus":"Working"}""")
            version(730, 1)
        }
        runCurrent()
        val action = if (reduceFirst) exit else entry
        wire.marketOrderId = 710
        val placed = session.placeOrder("one", OrderRequest("MESZ6", if(action=="Buy") Side.BUY else Side.SELL, OrderKind.MARKET, 100))
        assertTrue(placed.accepted, placed.message)
        push("order", """{"id":710,"accountId":100,"contractId":200,"action":"$action","ordStatus":"Filled","clOrdId":"UT-one"}""")
        push("fill", """{"id":510,"orderId":710,"contractId":200,"action":"$action","qty":1,"price":5500,"active":true,"timestamp":"$TEST_INSTANT"}""")
        advanceTimeBy(400); runCurrent()
        verify()
        position(firstNet); position(firstNet)
        wire.rejectWrite = refuse
        if (native) { version(701, firstNet); version(702, firstNet) }
        advanceTimeBy(800); runCurrent()
        if (native || manual || unrelated) {
            advanceTimeBy(12000); runCurrent(); verify()
            return@runTest
        }
        val initial = 701L to firstNet.toLong()
        verify(initial)
        if (refuse || missingAck) {
            advanceTimeBy(12000); runCurrent(); verify(initial)
            return@runTest
        }
        if (reverseEarly) position(2)
        version(701, firstNet)
        advanceTimeBy(800); runCurrent()
        if (reverseEarly) {
            verify(initial, 701L to 2L)
            version(701, 2)
            advanceTimeBy(2000); runCurrent()
            verify(initial, 701L to 2L)
        } else {
            verify(initial, 702L to 3L)
            version(702, 3); advanceTimeBy(500); runCurrent()
            assertEquals(2, session.state.value.orders.count { it.request.lotsHundredths == 300L })
            position(1); advanceTimeBy(700); runCurrent()
            version(701, 1); advanceTimeBy(700); runCurrent()
            version(702, 1); advanceTimeBy(700); runCurrent()
            verify(initial, 702L to 3L, 701L to 1L, 702L to 1L)
            assertEquals(2, session.state.value.orders.count { it.request.lotsHundredths == 100L })
        }
    }

    @Test fun marketReductionWithExplicitOco() = marketReduction(oco = true)
    @Test fun marketReductionWithConfirmedOsoChildren() = marketReduction(oco = false)
    @Test fun marketReductionWithUnverifiedParentDoesNotWrite() = marketReduction(oco = false, placedHere = false)

    @Test fun marketReductionRejectsMismatchedOsoIds() = marketReduction(oco = false, target = 703)
    @Test fun marketReductionWaitsForBothOsoChildren() = marketReduction(oco = false, target = null)
    @Test fun marketReductionRejectsExtraExitInReceiptFallback() = marketReduction(oco = false, extraExit = true)

    private fun marketReduction(oco: Boolean, placedHere: Boolean = true, target: Int? = 702,
        extraExit: Boolean = false) = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        suspend fun push(type: String, row: String) = wire.account.entity(type, obj(row))
        suspend fun position(qty: Int) = push("position", """{"id":900,"accountId":100,"contractId":200,"netPos":$qty,"netPrice":5500,"timestamp":"$TEST_INSTANT"}""")
        suspend fun version(id: Int, qty: Int) {
            val terms = if (id == 701) """"orderType":"Stop","stopPrice":5490""" else """"orderType":"Limit","price":5510"""
            push("orderVersion", """{"id":${id + (3-qty)*1000},"orderId":$id,"orderQty":$qty,$terms}""")
        }
        if (placedHere) {
            val open = account.placeOrder("open-two", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 200,
                stopLoss = 5_490_000_000, takeProfit = 5_510_000_000))
            assertTrue(open.accepted, open.message)
        }
        push("order", """{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Filled","clOrdId":"UT-open-two"}""")
        position(2)
        for (id in listOfNotNull(701, target)) {
            val peer = if (oco) ""","ocoId":${1403-id}""" else ""
            push("order", """{"id":$id,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700$peer}""")
            version(id, 2)
        }
        if (extraExit) {
            push("order", """{"id":720,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working"}""")
            version(720, 1)
        }
        runCurrent()
        assertEquals(if (target == null) 1 else 2, account.state.value.orders.count { it.request.lotsHundredths == 200L })
        wire.marketOrderId = 710
        val sell = account.placeOrder("reduce-one", OrderRequest("MESZ6", Side.SELL, OrderKind.MARKET, 100))
        assertTrue(sell.accepted, sell.message)
        push("order", """{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Filled","clOrdId":"UT-reduce-one"}""")
        push("fill", """{"id":7100,"orderId":710,"contractId":200,"action":"Sell","qty":1,"price":5500,"active":true,"timestamp":"$TEST_INSTANT"}""")
        runCurrent()
        fun writes() = wire.requests.filter { it.path == "order/modifyorder" }.map { it.body!! }
        assertTrue(writes().isEmpty())
        position(1)
        advanceTimeBy(900); runCurrent()
        assertEquals(100L, account.state.value.positions.single().lotsHundredths)
        if (!placedHere || target != 702 || extraExit) {
            advanceTimeBy(11000); runCurrent()
            assertTrue(writes().isEmpty())
            return@runTest
        }
        assertEquals(listOf(701L), writes().map { it.long("orderId") }, "SL first after 2 -> 1")
        assertEquals(5_490_000_000L, writes().first().priceValue("stopPrice"))
        version(701, 1)
        advanceTimeBy(700); runCurrent()
        assertEquals(listOf(701L,702L), writes().map { it.long("orderId") })
        assertEquals(5_510_000_000L, writes().last().priceValue("price"))
        assertTrue(writes().all { it.long("orderQty") == 1L })
        version(702, 1)
        advanceTimeBy(11000); runCurrent()
        assertEquals(2, account.state.value.orders.count { it.request.lotsHundredths == 100L })
        assertEquals(2, writes().size)
    }

    @Test fun reductionResizesBothOcoLegsOnlyAfterQuantityAcknowledgement() = runTest {
        val (broker, wire) = ready()
        val session = broker.openSession("100")
        suspend fun position(n: Int) = wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":$n,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        suspend fun version(id: Int, leg: Int, qty: Int) {
            val price = if (leg == 701) """"orderType":"Stop","stopPrice":5490""" else """"orderType":"Limit","price":5510"""
            wire.account.entity("orderVersion",obj("""{"id":$id,"orderId":$leg,"orderQty":$qty,$price}"""))
        }
        fun writes() = wire.requests.filter { it.path.startsWith("order/") }
        position(5)
        for (leg in 701..702) {
            wire.account.entity("order", obj("""{"id":$leg,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":${1403-leg},"timestamp":"$TEST_INSTANT"}"""))
            version(1000+leg,leg,5)
        }
        runCurrent()
        assertTrue(session.state.value.positions.single().protectionEditable)
        position(4); runCurrent(); position(3); position(3)
        advanceTimeBy(1000); runCurrent()
        val first = writes().single()
        assertEquals("order/modifyorder", first.path)
        assertEquals(701L, first.body!!.long("orderId"))
        assertEquals(3L, first.body!!.long("orderQty"))
        assertEquals(5_490_000_000L, first.body!!.priceValue("stopPrice"))
        assertTrue(first.body!!.bool("isAutomated") == true)
        version(1703,701,5)
        advanceTimeBy(600); runCurrent()
        assertEquals(1,writes().size)
        version(1704,701,3)
        advanceTimeBy(1000); runCurrent()
        val second = writes().last()
        assertEquals(2,writes().size)
        assertEquals(702L, second.body!!.long("orderId"))
        assertEquals(3L, second.body!!.long("orderQty"))
        assertEquals(5_510_000_000L, second.body!!.priceValue("price"))
        version(1705,702,3)
        advanceTimeBy(500); runCurrent()
        assertTrue(session.state.value.positions.single().protectionEditable)
        assertTrue(broker.market.value.tradingReady)
        position(2); version(1706,701,2); version(1707,702,2)
        advanceTimeBy(1000); runCurrent()
        position(1); runCurrent(); position(0)
        advanceTimeBy(1000); runCurrent()
        assertEquals(2,writes().size)
    }

    @Test fun shortPartialTargetKeepsFillsAndDoesNotTouchOrdinaryOrders() = runTest {
        val (_, wire) = ready()
        suspend fun position(net: Int) = wire.account.entity("position",obj("""{"id":900,"accountId":100,"contractId":200,"netPos":$net,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        position(-5)
        for (id in 701..702) {
            wire.account.entity("order",obj("""{"id":$id,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
            val text = if (id == 701) "UT-P-single" else "unrelated"
            wire.account.entity("orderVersion",obj("""{"id":${1000+id},"orderId":$id,"orderQty":5,"orderType":"Limit","price":5490,"text":"$text"}"""))
        }
        wire.account.entity("fill",obj("""{"id":7010,"orderId":701,"contractId":200,"action":"Buy","qty":2,"price":5490,"active":true,"timestamp":"$TEST_INSTANT"}"""))
        position(-3)
        advanceTimeBy(1000); runCurrent()
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
        position(-1)
        advanceTimeBy(1000); runCurrent()
        val write = wire.requests.single { it.path.startsWith("order/") }
        assertEquals(701L,write.body!!.long("orderId"))
        assertEquals(3L,write.body!!.long("orderQty"))
        advanceTimeBy(2000); runCurrent()
        assertEquals(1,wire.requests.count { it.path.startsWith("order/") })
    }


    @Test fun nearExpiryRestorationRenewsBeforeDiscoveryAndNotifiesPersistence() = runTest {
        val wire = MockTradovateWire()
        var saved: TradovateSession? = null
        val initial = TradovateSession(TradovateEnvironment.DEMO, fakeToken(), null, 42, "test", TEST_TIME + 60_000)
        val broker = TradovateBroker(initial, wire, backgroundScope, { TEST_TIME }, { saved = it })
        broker.connect()
        assertEquals("auth/renewaccesstoken", wire.requests.first().path)
        assertEquals("renewed-test-token-1234567890", saved?.accessToken)
        assertEquals(TradovateEnvironment.DEMO, saved?.environment)
        assertEquals(saved?.accessToken, wire.account.bodies["authorize"])
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun invalidRenewalNeverPersistsAnUnusableSession() = runTest {
        val wire = MockTradovateWire().apply { renewal = obj("""{"accessToken":"renewed-test-token-1234567890"}""") }
        var persisted = false
        val initial = TradovateSession(TradovateEnvironment.DEMO, fakeToken(), null, 42, "test", TEST_TIME + 60_000)
        val broker = TradovateBroker(initial, wire, backgroundScope, { TEST_TIME }, { persisted = true })
        assertFails { broker.connect() }
        assertFalse(persisted)
        assertTrue(wire.socketUrls.isEmpty())
    }

    @Test fun runningSessionRenewalNotifiesPersistence() = runTest {
        val wire = MockTradovateWire()
        var saved: TradovateSession? = null
        var clock = TEST_TIME
        val initial = TradovateSession(TradovateEnvironment.DEMO, fakeToken(), null, 42, "test", TEST_TIME + 180_000)
        val broker = TradovateBroker(initial, wire, backgroundScope, { clock }, { saved = it })
        broker.connect()
        assertNull(saved)
        clock += 70_000
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("renewed-test-token-1234567890", saved?.accessToken)
        assertTrue(broker.market.value.connected)
    }

    private fun session() = TradovateSession(TradovateEnvironment.DEMO, fakeToken(), fakeToken(), 42, "test", 4_102_444_800_000)
    private suspend fun TestScope.ready(wire: MockTradovateWire = MockTradovateWire(), copyReports: Boolean = false): Pair<TradovateBroker, MockTradovateWire> {
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { TEST_TIME },
            budgets = TradovateRequestBudgets(testScheduler.timeSource), copyExecutionReports = copyReports)
        broker.connect()
        broker.watch("MESZ6", Timeframe.M5)
        runCurrent()
        assertTrue(broker.market.value.quotes.containsKey("MESZ6"))
        return broker to wire
    }

    @Test fun accountSocketDoesNotMeasureLatencyOnConnectOrDisconnect() = runTest {
        val (broker, wire) = ready()
        assertFalse("executionReport" in wire.account.bodies.getValue("user/syncrequest"))
        assertNull(broker.market.value.connectionLatencyMs)
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })

        advanceTimeBy(30_001); runCurrent()
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        wire.account.queue.close()
        runCurrent()
        assertFalse(broker.market.value.connected)
        assertFalse(broker.market.value.tradingReady)
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun clockJumpDoesNotScheduleLatencyRequests() = runTest {
        var currentTime = TEST_TIME
        val wire = MockTradovateWire()
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { currentTime })
        broker.connect()
        runCurrent()
        assertNull(broker.market.value.connectionLatencyMs)

        currentTime += 91_000
        advanceTimeBy(1_001); runCurrent()
        assertNull(broker.market.value.connectionLatencyMs)
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        assertTrue(broker.market.value.tradingReady)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun unmatchedRateLimitDoesNotStartRequestsOrBlockTradingState() = runTest {
        val (broker, wire) = ready()
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(broker.market.value.tradingReady)
        wire.account.queue.send("""a[{"s":429,"i":99,"d":{}}]""")
        advanceTimeBy(120_000); runCurrent()
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        assertTrue(broker.market.value.tradingReady)
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun unmatchedPenaltyTicketCannotTriggerBackgroundRequests() = runTest {
        val (broker, wire) = ready()
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(broker.market.value.tradingReady)
        wire.account.queue.send("""a[{"s":200,"i":99,"d":{"p-ticket":"test","p-time":3600,"errorText":"rate limited"}}]""")
        advanceTimeBy(120_000); runCurrent()
        assertEquals(listOf("authorize", "user/syncrequest"), wire.account.sent)
        assertTrue(broker.market.value.tradingReady)
        assertNull(broker.market.value.connectionLatencyMs)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun authorizedAccountsDoNotRequireOwnerIdToMatchLoginUser() = runTest {
        val wire = MockTradovateWire()
        wire.snapshot = JsonObject(wire.snapshot + ("accounts" to JsonArray(listOf(
            obj("""{"id":100,"name":"Authorized delegated account","userId":7}"""),
            obj("""{"id":101,"name":"Authorized account without owner field"}"""),
            obj("""{"id":999,"name":"Not returned by account/list","userId":42}"""),
        ))))
        val (broker, _) = ready(wire)
        assertEquals(listOf("100", "101"), broker.accounts.map { it.id })
        assertFailsWith<IllegalStateException> { broker.openSession("999") }
    }
    @Test fun chartEventsWithCorrelationIdsAndEpochTimesAreNotDropped() = runTest {
        val wire = MockTradovateWire().apply { numericChartTime = true; chartEventHasRequestId = true }
        val (broker, _) = ready(wire)
        assertEquals(1, broker.history("MESZ6", Timeframe.M5).size)
        assertEquals(TEST_TIME, broker.history("MESZ6", Timeframe.M5).single().timeMs)
        assertEquals(5L, broker.history("MESZ6", Timeframe.M5).single().volume)
    }
    @Test fun fractionalChartChannelsAreNotDiscardedAsInvalidEntityIds() = runTest {
        val (broker, _) = ready(MockTradovateWire().apply { fractionalChartId = true })
        assertEquals(1, broker.history("MESZ6", Timeframe.M5).size)
        assertEquals(chartSubscriptionKey(Json.parseToJsonElement("12.50")), chartSubscriptionKey(Json.parseToJsonElement("1.25e1")))
        assertNotEquals(chartSubscriptionKey(Json.parseToJsonElement("9007199254740992")), chartSubscriptionKey(Json.parseToJsonElement("9007199254740993")))
        assertNull(chartSubscriptionKey(JsonNull))
        assertNull(chartSubscriptionKey(JsonPrimitive(false)))
    }
    @Test fun minutePrecisionIsoChartTimesAreAcceptedWithoutGuessingTimezone() = runTest {
        val expected = kotlin.time.Instant.parse("2026-10-28T12:35:00Z").toEpochMilliseconds()
        assertEquals(expected, timestamp("2026-10-28T12:35Z"))
        assertEquals(expected, timestamp("2026-10-28T20:35+08:00"))
        assertEquals(expected, timestamp("2026-10-28T20:35+0800"))
        assertNull(timestamp("2026-10-28T12:35"))
        val (broker, _) = ready(MockTradovateWire().apply { reducedPrecisionChartTime = true })
        assertEquals(expected, broker.history("MESZ6", Timeframe.M5).single().timeMs)
    }
    @Test fun sharedAuthenticationHostDoesNotChangeSelectedTradingEnvironment() {
        assertEquals("https://live.tradovateapi.com/v1/auth/renewaccesstoken", tradovateRequestUrl(TradovateEnvironment.DEMO.defaultHosts, "auth/renewaccesstoken"))
        assertEquals("https://live.tradovateapi.com/v1/auth/me", tradovateRequestUrl(TradovateEnvironment.DEMO.defaultHosts, "auth/me"))
        assertEquals("https://demo.tradovateapi.com/v1/order/placeorder", tradovateRequestUrl(TradovateEnvironment.DEMO.defaultHosts, "order/placeorder"))
        assertEquals("https://live.tradovateapi.com/v1/order/placeorder", tradovateRequestUrl(TradovateEnvironment.LIVE.defaultHosts, "order/placeorder"))
    }
    @Test fun capturedAccountSessionWithoutMarketTokenConnectsDemoAccountsAndQuotes() = runTest {
        val accumulator = LoginAccumulator(TradovateEnvironment.DEMO)
        assertTrue(accumulator.accept("""{"kind":"auth","environment":"demo","accessToken":"${fakeToken()}","userId":42,"authSource":"response"}""", "https://trader.tradovate.com", true))
        val captured = accumulator.result()
        assertNull(captured.mdAccessToken)
        val wire = MockTradovateWire()
        val stages = mutableListOf<String>()
        val broker = TradovateBroker(captured, wire, backgroundScope, now = { TEST_TIME })
        broker.connect { stages.add(it) }
        assertEquals(listOf(TradovateEnvironment.DEMO.socketUrl, TradovateEnvironment.DEMO.marketUrl), wire.socketUrls)
        assertEquals(captured.accessToken, wire.market.bodies["authorize"])
        val syncRequest = obj(wire.account.bodies.getValue("user/syncrequest"))
        assertEquals(false, syncRequest.bool("splitResponses"))
        assertNull(syncRequest["users"], "Personal login must use the server's authorized context, not a live-host user selector")
        assertTrue(syncRequest["entityTypes"]!!.jsonArray.any { it.jsonPrimitive.content == "account" })
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertEquals(2, broker.accounts.size)
        assertTrue(broker.market.value.quotes.containsKey("MESZ6"))
        assertTrue(stages.any { it.contains("已同步 2 个账户") })
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }
    @Test fun incompleteSyncResponseCannotCompleteAccountLogin() = runTest {
        val wire = MockTradovateWire().apply { snapshot = JsonObject(snapshot - "orders") }
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { TEST_TIME })
        val error = assertFailsWith<TradovateRemoteException> { broker.connect() }
        assertTrue(error.message!!.contains("不完整"))
        assertFalse(broker.market.value.connected)
        assertTrue(broker.accounts.isEmpty())
        assertEquals(1, wire.socketUrls.size)
    }
    @Test fun partialBidOfferUpdatesAreMergedButTradesDoNotRefreshQuotes() = runTest {
        val (broker, wire) = ready()
        val updateTime = TEST_TIME + 1000
        wire.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"${kotlin.time.Instant.fromEpochMilliseconds(updateTime)}","entries":{"Bid":{"price":5500.25}}}]}}]""")
        runCurrent()
        assertEquals(5_500_250_000, broker.market.value.quotes.getValue("MESZ6").bid)
        assertEquals(5_500_250_000, broker.market.value.quotes.getValue("MESZ6").ask)
        wire.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"${kotlin.time.Instant.fromEpochMilliseconds(TEST_TIME + 5000)}","entries":{"Trade":{"price":5501},"SettlementPrice":{"price":5400}}}]}}]""")
        runCurrent()
        assertEquals(TEST_TIME, broker.market.value.quotes.getValue("MESZ6").timeMs,
            "A newer bid or trade must not make the older ask appear fresh")
        assertEquals(5_501_000_000, broker.market.value.quotes.getValue("MESZ6").lastTrade)
        assertEquals(5_400_000_000, broker.market.value.quotes.getValue("MESZ6").settlement)
    }
    @Test fun loginNeedsUsableExpiryEvenWithAnAccountId() {
        val accumulator = LoginAccumulator(TradovateEnvironment.DEMO)
        assertFalse(accumulator.accept("""{"kind":"auth","environment":"demo","accessToken":"opaque-token-without-expiry","userId":42}""", "https://trader.tradovate.com", true))
        assertTrue(accumulator.accept("""{"kind":"auth","environment":"demo","accessToken":"opaque-token-without-expiry","userId":42,"expires_in":3600}""", "https://trader.tradovate.com", true))
        assertNotNull(accumulator.result().expiresAtMs)
    }
    @Test fun originEnvironmentAndMainFrameAreMandatory() {
        val accumulator = LoginAccumulator(TradovateEnvironment.DEMO)
        val message = """{"kind":"auth","environment":"demo","accessToken":"${fakeToken()}","userId":42}"""
        assertFalse(accumulator.accept(message, "https://evil.example", true))
        assertFalse(accumulator.accept(message, "https://trader.tradovate.com.evil.example", true))
        assertFalse(accumulator.accept(message, "https://trader.tradovate.com", false))
        assertFalse(accumulator.accept(message.replace("\"demo\"", "\"live\""), "https://trader.tradovate.com", true))
        assertTrue(accumulator.accept(message, "https://trader.tradovate.com", true))
        assertEquals(42, accumulator.result().userId)
        assertFalse(accumulator.result().toString().contains(fakeToken()))
    }
    @Test fun websocketCaptureCanRecoverUserIdWithoutReadingBrowserStorage() {
        val accumulator = LoginAccumulator(TradovateEnvironment.DEMO)
        assertFalse(accumulator.accept("""{"kind":"auth","environment":"demo","mdAccessToken":"${fakeToken()}"}""", "https://trader.tradovate.com", true))
        assertTrue(accumulator.accept("""{"kind":"auth","environment":"demo","accessToken":"${fakeToken()}"}""", "https://trader.tradovate.com", true))
        assertEquals(fakeToken(), accumulator.result().mdAccessToken)
        assertEquals(42, accumulator.result().userId)
    }
    @Test fun loginScriptDoesNotReadPasswordFieldsOrStorage() {
        val script = TradovateLoginScript.forEnvironment(TradovateEnvironment.DEMO)
        for (forbidden in listOf("localStorage", "sessionStorage", "input[type", "data.password", "document.cookie")) assertFalse(script.contains(forbidden), forbidden)
        assertTrue(script.contains("window.top !== window"))
        assertTrue(script.contains("demo.tradovateapi.com"))
    }
    @Test fun frameDecoderHandlesAllMessagesAndIgnoresHeartbeats() {
        assertEquals(2, decodeFrames("a[{\"s\":200,\"i\":1},{\"e\":\"props\",\"d\":{}}]").size)
        assertTrue(decodeFrames("h").isEmpty())
        assertTrue(decodeFrames("o").isEmpty())
        assertTrue(decodeFrames("c[1000,\"closed\"]").isEmpty())
    }
    @Test fun exactDecimalsAndAveragePriceNeedNotLandOnTick() {
        assertEquals(250_000, decimalUnits("2.5e-1", 6))
        assertEquals(5_500_083_333, decimalUnits("5500.083333333", 6))
        assertNull(decimalUnits("NaN", 6))
        assertNull(decimalUnits("1e100", 6))
        val spec = Instrument("MESZ6", "MES", "Futures", 6, 250_000, 1_250_000, quantityUnit = "张", quantityDecimals = 0)
        assertEquals(3_750_000, grossPnl(spec, Side.BUY, 300, 5_500_250_000, 5_500_500_000))
        assertEquals(2_500_005, grossPnl(spec, Side.BUY, 300, 5_500_083_333, 5_500_250_000))
        assertNull(spec.parseQuantity("0.01"))
        assertEquals(100, spec.parseQuantity("1"))
    }
    @Test fun entityVersionsDoNotRegressAndDeletedOrdersDisappear() {
        val book = EntityBook()
        book.apply("orderVersion", obj("""{"id":12,"orderId":7,"orderQty":2,"price":5500}"""))
        book.apply("orderVersion", obj("""{"id":9,"orderId":7,"orderQty":1,"price":5400}"""))
        assertEquals(2, book.orderVersion(7)?.long("orderQty"))
        book.apply("order", obj("""{"id":7,"ordStatus":"Working"}"""))
        book.apply("order", obj("""{"id":7}"""), deleted = true)
        assertNull(book.item("order", 7))
    }
    @Test fun connectLoadsServerCatalogQuoteAndHistoryWithoutAnyOrder() = runTest {
        val (broker, wire) = ready()
        assertEquals(listOf("100", "101"), broker.accounts.map { it.id })
        val dated = broker.instruments.single { !it.isContinuous }
        assertEquals("MESZ6", dated.symbol)
        assertEquals(250_000, dated.tickSize)
        assertEquals(1_250_000, dated.tickValueMicrosPerLot)
        assertEquals(FuturesContractSpec("MES", null, 5.0), dated.futures)
        assertEquals(100, dated.lotStepHundredths)
        assertEquals(5_500_000_000, broker.market.value.quotes.getValue("MESZ6").bid)
        assertEquals(1, broker.history("MESZ6", Timeframe.M5).size)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
        assertFalse(broker.capabilities.hedging)
    }
    @Test fun contractMappingKeepsTheExchangeCalendarDateWhenProvided() {
        val contract = obj("""{"name":"MESZ6"}""")
        val product = obj("""{"name":"MES","productType":"Futures","tickSize":0.25,"valuePerPoint":5}""")
        val maturity = obj("""{"expirationDate":"2026-12-18T14:30:00Z"}""")
        assertEquals(kotlinx.datetime.LocalDate(2026, 12, 18), mapInstrument(contract, maturity, product, "USD")?.futures?.expirationDate)
        assertNull(mapInstrument(contract, obj("""{"expirationMonth":"202612","expirationDate":"unknown"}"""),
            product, "USD")?.futures?.expirationDate)
    }

    @Test fun remotePreviewUsesIntegerContractsAndUnknownFeesMargin() = runTest {
        val (broker, _) = ready()
        val account = broker.openSession("100")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, stopLoss = 5_490_000_000, takeProfit = 5_510_000_000)
        val preview = account.preview(request)
        assertTrue(preview.valid, preview.errors.toString())
        assertFalse(preview.marginKnown)
        assertFalse(preview.feesKnown)
        assertEquals(-51_250_000, preview.stopLossPnlMicros)
        assertFalse(account.preview(request.copy(lotsHundredths = 1)).valid)
        assertFalse(account.preview(request.copy(stopLoss = 5_499_900_000)).valid)
    }
    @Test fun marketableLimitsKeepTheUserPriceAndWireType() = runTest {
        for ((side, opposite) in listOf(Side.BUY to 5_500_250_000L, Side.SELL to 5_500_000_000L)) {
            val (broker, wire) = ready()
            val account = broker.openSession("100")
            val limit = opposite + if (side == Side.BUY) 500_000 else -500_000
            val request = OrderRequest("MESZ6", side, OrderKind.LIMIT, 100, limit)
            val atQuote = account.preview(request.copy(entryPrice = opposite))
            assertTrue(atQuote.valid, atQuote.errors.toString())
            assertContains(atQuote.warnings, MARKETABLE_LIMIT_WARNING)
            assertFalse(account.placeOrder("wrong-stop", request.copy(kind = OrderKind.STOP, entryPrice = opposite)).accepted)
            assertFalse(account.placeOrder("off-grid", request.copy(entryPrice = limit + 1)).accepted)

            val preview = account.preview(request)
            assertTrue(preview.valid, preview.errors.toString())
            assertEquals(limit, preview.entryPrice)
            assertContains(preview.warnings, MARKETABLE_LIMIT_WARNING)
            val placed = account.placeOrder("crossing-limit", request)
            assertTrue(placed.accepted, placed.message)
            val sent = wire.requests.single { it.path.startsWith("order/") }
            assertEquals("order/placeorder", sent.path)
            val body = sent.body!!
            assertEquals("Limit", body.str("orderType"))
            assertEquals(if (side == Side.BUY) "Buy" else "Sell", body.str("action"))
            assertEquals(limit, body.priceValue("price"))
            assertNull(body["stopPrice"])
        }
    }

    @Test fun bracketOrderIsOneServerOsoRequestNotTwoIndependentOrders() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 100, 5_499_000_000, 5_490_000_000, 5_510_000_000)
        val first = account.placeOrder("test-1", request)
        assertTrue(first.accepted, first.message)
        val sent = wire.requests.single { it.path.startsWith("order/") }
        assertEquals("order/placeoso", sent.path)
        assertEquals(1, sent.body?.long("orderQty"))
        assertEquals("5499.000000", sent.body?.str("price"))
        assertEquals("Stop", (sent.body?.get("bracket1") as JsonObject).str("orderType"))
        assertEquals("Limit", (sent.body?.get("bracket2") as JsonObject).str("orderType"))
        assertEquals(first, account.placeOrder("test-1", request))
        assertEquals(1, wire.requests.count { it.path.startsWith("order/") })
        assertTrue(account.state.value.positions.isEmpty())
    }
    /** Pins the wire format of a short's brackets as it has always been sent: both legs buy, each at its own absolute price. */
    @Test fun aShortMarketBracketIsOneOsoWithABuyStopAndABuyLimitLeg() = runTest {
        val (broker, wire) = ready()
        val account = broker.openSession("100")
        val request = OrderRequest("MESZ6", Side.SELL, OrderKind.MARKET, 100,
            stopLoss = 5_510_000_000, takeProfit = 5_490_000_000)
        val result = account.placeOrder("short-market", request)
        assertTrue(result.accepted, result.message)
        val sent = wire.requests.single { it.path == "order/placeoso" }.body!!
        assertEquals("Sell", sent.str("action"))
        val stop = sent["bracket1"]!!.jsonObject
        val target = sent["bracket2"]!!.jsonObject
        assertEquals("Buy", stop.str("action"))
        assertEquals("Stop", stop.str("orderType"))
        assertEquals("5510.000000", stop.str("stopPrice"))
        assertEquals("Buy", target.str("action"))
        assertEquals("Limit", target.str("orderType"))
        assertEquals("5490.000000", target.str("price"))
    }
    @Test fun timeoutBlocksDuplicateWritesInsteadOfPretendingFailure() = runTest {
        val wire = MockTradovateWire().apply { failWrite = true }
        val (broker, _) = ready(wire)
        val account = broker.openSession("100")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        val result = account.placeOrder("unknown", request)
        assertEquals(CommandOutcome.UNKNOWN, result.outcome)
        assertFalse(result.accepted)
        assertEquals(result, account.placeOrder("unknown", request))
        assertFalse(account.placeOrder("new-id", request).accepted)
        assertEquals(1, wire.requests.count { it.path.startsWith("order/") })
        assertFalse(broker.market.value.tradingReady)
    }
    @Test fun rejectedOrderDoesNotCreateLocalPosition() = runTest {
        val wire = MockTradovateWire().apply { rejectWrite = true }
        val (broker, _) = ready(wire)
        val account = broker.openSession("100")
        val result = account.placeOrder("reject", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertFalse(result.accepted)
        assertTrue(account.state.value.positions.isEmpty())
        assertTrue(broker.market.value.tradingReady)
    }
    @Test fun missingMarketPermissionNeverGeneratesSyntheticQuotes() = runTest {
        val wire = MockTradovateWire().apply { rejectMarket = true }
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { TEST_TIME })
        broker.connect(); broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertTrue(broker.market.value.quotes.isEmpty())
        assertFalse(broker.openSession("100").preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
    }
    @Test fun netPositionAndRawFillsRemainServerAuthoritative() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":3,"netPrice":5500.083333333,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Filled","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("fill", obj("""{"id":800,"orderId":700,"contractId":200,"action":"Buy","qty":3,"price":5500.25,"active":true,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val account = broker.openSession("100")
        assertEquals(300, account.state.value.positions.single().lotsHundredths)
        assertTrue(account.state.value.positions.single().protectionEditable, "a position without exits can take a stop loss or take profit")
        assertEquals(1, account.state.value.executions.size)
        assertTrue(account.state.value.trades.isEmpty())
        assertTrue(broker.openSession("101").state.value.positions.isEmpty())
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":-1,"netPrice":5500.25,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        assertEquals(Side.SELL, account.state.value.positions.single().side)
        assertEquals(100, account.state.value.positions.single().lotsHundredths)
    }
    @Test fun stopEntryModificationUsesStopPriceAndRejectsStaleVersions() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("order", obj("""{"id":710,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Stop","stopPrice":5510}"""))
        runCurrent()
        val account = broker.openSession("100")
        assertFalse(account.modifyOrder("stale", "710", 1100, 5_511_000_000).accepted)
        assertFalse(broker.openSession("101").modifyOrder("foreign", "710", 1110, 5_511_000_000).accepted)
        assertTrue(account.modifyOrder("move", "710", 1110, 5_511_000_000).accepted)
        val body = wire.requests.last().body!!
        assertEquals("5511.000000", body.str("stopPrice"))
        assertNull(body["price"])
        assertFalse(broker.market.value.tradingReady)
        wire.account.entity("orderVersion", obj("""{"id":1111,"orderId":710,"orderQty":1,"orderType":"Stop","stopPrice":5511}"""))
        runCurrent()
        assertTrue(broker.market.value.tradingReady)
        assertEquals(5_511_000_000, account.state.value.orders.single().request.entryPrice)
    }
    @Test fun aRestingEntryCanBeRepricedToACrossingLimit() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("order", obj("""{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Limit","price":5510}"""))
        runCurrent()
        val account = broker.openSession("100")
        val order = account.state.value.orders.single()
        val price = 5_499_500_000L
        val preview = account.previewOrderModification(order.id, price)
        assertTrue(preview.valid, preview.errors.toString())
        assertEquals(price, preview.entryPrice)
        assertContains(preview.warnings, MARKETABLE_LIMIT_WARNING)
        val result = account.modifyOrder("crossing-modify", order.id, order.version, price)
        assertTrue(result.accepted, result.message)
        val sent = wire.requests.single { it.path == "order/modifyorder" }.body!!
        assertEquals(710L, sent.long("orderId"))
        assertEquals("Limit", sent.str("orderType"))
        assertEquals(price, sent.priceValue("price"))

        wire.account.entity("order", obj("""{"id":710,"ordStatus":"Filled"}"""))
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        assertTrue(account.state.value.orders.isEmpty())
    }

    @Test fun protectiveOrdersRequireAnUnambiguousServerBracket() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":702,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":702,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":701,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1701,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5490}"""))
        wire.account.entity("orderVersion", obj("""{"id":1702,"orderId":702,"orderQty":1,"orderType":"Limit","price":5510}"""))
        runCurrent()
        val account = broker.openSession("100")
        val p = account.state.value.positions.single()
        assertTrue(p.protectionEditable)
        assertEquals(5_490_000_000, p.stopLoss)
        assertFalse(account.modifyProtection("both", p.id, p.version, 5_491_000_000, 5_512_000_000).accepted)
        assertTrue(account.modifyProtection("stop", p.id, p.version, 5_491_000_000, p.takeProfit).accepted)
        assertEquals(701, wire.requests.last().body!!.long("orderId"))
        wire.account.entity("orderVersion", obj("""{"id":1703,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5491}"""))
        runCurrent()
        assertTrue(broker.market.value.tradingReady)
        assertEquals(5_491_000_000, account.state.value.positions.single().stopLoss)
    }
    /** The quote is 5500 / 5500.25 against a 5490 entry, and the target has been reached without filling. */
    @Test fun aStopMovesToBreakEvenAndPastItButNotThroughTheMarket() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5490,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":702,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":702,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":701,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1701,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5480}"""))
        wire.account.entity("orderVersion", obj("""{"id":1702,"orderId":702,"orderQty":1,"orderType":"Limit","price":5500}"""))
        runCurrent()
        val account = broker.openSession("100")
        val p = account.state.value.positions.single()
        assertFalse(account.modifyProtection("at-bid", p.id, p.version, 5_500_000_000, p.takeProfit).accepted, "A stop at the bid would trigger at once")
        assertTrue(wire.requests.none { it.path == "order/modifyorder" })
        val even = account.modifyProtection("even", p.id, p.version, 5_490_000_000, p.takeProfit)
        assertTrue(even.accepted, even.message)
        assertEquals("5490.000000", wire.requests.last().body!!.str("stopPrice"))
        wire.account.entity("orderVersion", obj("""{"id":1703,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5490}"""))
        runCurrent()
        val moved = account.state.value.positions.single()
        assertEquals(5_490_000_000, moved.stopLoss)
        val past = account.modifyProtection("past", moved.id, moved.version, 5_495_000_000, moved.takeProfit)
        assertTrue(past.accepted, past.message)
    }
    @Test fun aFiveContractShortMovesOnlyItsBoundStopWhenNetPriceIsBetweenTicks() = runTest {
        val wire = MockTradovateWire().apply {
            snapshot = JsonObject(snapshot + mapOf(
                "contracts" to JsonArray(listOf(obj("""{"id":200,"name":"MNQZ6","contractMaturityId":300}"""))),
                "products" to JsonArray(listOf(obj("""{"id":400,"name":"MNQ","description":"Micro E-mini Nasdaq-100","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":2}"""))),
            ))
        }
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { TEST_TIME })
        broker.connect()
        broker.watch("MNQZ6", Timeframe.M5)
        runCurrent()
        wire.market.quote("26974.00", "26974.25", TEST_TIME + 1)
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":-5,"netPrice":27000.10,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":701,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","parentId":700,"ocoId":702,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("order", obj("""{"id":702,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","parentId":700,"ocoId":701,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1701,"orderId":701,"orderQty":5,"orderType":"Stop","stopPrice":27027.25}"""))
        wire.account.entity("orderVersion", obj("""{"id":1702,"orderId":702,"orderQty":5,"orderType":"Limit","price":26849.75}"""))
        runCurrent()
        val account = broker.openSession("100")
        val p = account.state.value.positions.single()
        val spec = broker.instruments.first { it.symbol == p.symbol }
        assertEquals("MNQZ6", p.symbol)
        assertEquals(27_000_100_000L, p.entryPrice)
        assertEquals(258_500_000L, positionPnl(spec, p, broker.market.value.quotes.getValue(p.symbol)))
        assertFalse(account.modifyProtection("raw", p.id, p.version, p.entryPrice, p.takeProfit).accepted)
        assertTrue(wire.requests.none { it.path == "order/modifyorder" })
        val stop = assertNotNull(p.breakEvenStop(spec))
        val result = account.modifyProtection("even", p.id, p.version, stop, p.takeProfit)
        assertTrue(result.accepted, result.message)
        val sent = wire.requests.single { it.path == "order/modifyorder" }.body!!
        assertEquals(701L, sent.long("orderId"))
        assertEquals(5L, sent.long("orderQty"))
        assertEquals("27000.000000", sent.str("stopPrice"))
        wire.account.entity("orderVersion", obj("""{"id":1703,"orderId":701,"orderQty":5,"orderType":"Stop","stopPrice":27000}"""))
        runCurrent()
        val updated = account.state.value.positions.single()
        assertEquals(stop, updated.stopLoss)
        assertEquals(26_849_750_000L, updated.takeProfit)
        assertEquals("702", updated.takeProfitOrderId)
        assertEquals(p.entryPrice, updated.entryPrice)
    }

    @Test fun aMarketOrderTargetMustClearItsFillPrice() = runTest {
        val (broker, _) = ready()
        val account = broker.openSession("100")
        fun target(side: Side, price: Long) = account.preview(OrderRequest("MESZ6", side, OrderKind.MARKET, 100, takeProfit = price))
        assertFalse(target(Side.BUY, 5_500_250_000).valid, "A buy fills at the ask")
        assertTrue(target(Side.BUY, 5_500_500_000).valid)
        assertFalse(target(Side.SELL, 5_500_000_000).valid, "A sell fills at the bid")
        assertTrue(target(Side.SELL, 5_499_750_000).valid)
    }
    @Test fun pendingBracketPricesMoveOneLineAtATimeBeforeTheEntryFills() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("order", obj("""{"id":700,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1700,"orderId":700,"orderQty":1,"orderType":"Limit","price":5490}"""))
        wire.account.entity("order", obj("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Suspended","parentId":700,"ocoId":702,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1701,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5480}"""))
        wire.account.entity("order", obj("""{"id":702,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Suspended","parentId":700,"ocoId":701,"timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1702,"orderId":702,"orderQty":1,"orderType":"Limit","price":5510}"""))
        runCurrent()
        val account = broker.openSession("100")
        val entry = account.state.value.orders.single { it.id == "700" }
        assertEquals(OrderRole.ENTRY, entry.role)
        assertEquals("701" to "702", entry.stopLossOrderId to entry.takeProfitOrderId)
        // The suspended legs the entry names wait for it, and cancel each other once it has filled: one OCO group.
        val legs = account.state.value.orders.filter { it.id in setOf("701", "702") }
        assertEquals(listOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT), legs.sortedBy { it.id }.map { it.role })
        assertNotNull(legs.first().ocoGroup)
        assertEquals(1, legs.map { it.ocoGroup }.distinct().size)
        assertNull(entry.ocoGroup)
        assertEquals(5_480_000_000L to 5_510_000_000L, entry.request.stopLoss to entry.request.takeProfit)
        assertTrue(entry.protectionEditable)
        assertEquals("入场尚未成交，保护单等待激活", account.state.value.orders.single { it.id == "701" }.note)
        val preview = account.previewOrderProtection("700", 5_485_000_000, 5_510_000_000)
        assertTrue(preview.valid, preview.errors.toString())
        assertEquals(-25_000_000, preview.stopLossPnlMicros)
        assertFalse(account.previewOrderProtection("701", 5_485_000_000, null).valid, "A bracket is moved through its entry")
        assertFalse(account.modifyOrderProtection("both", "700", entry.version, 5_485_000_000, 5_512_000_000).accepted)
        assertFalse(account.modifyOrderProtection("remove", "700", entry.version, null, 5_510_000_000).accepted)
        assertFalse(account.modifyOrderProtection("wrong-side", "700", entry.version, 5_495_000_000, 5_510_000_000).accepted)
        assertFalse(account.modifyOrderProtection("stale", "700", entry.version - 1, 5_485_000_000, 5_510_000_000).accepted)
        assertTrue(wire.requests.none { it.path.startsWith("order/") })
        assertTrue(account.modifyOrderProtection("stop", "700", entry.version, 5_485_000_000, 5_510_000_000).accepted)
        val sent = wire.requests.single { it.path == "order/modifyorder" }.body!!
        assertEquals(701, sent.long("orderId"))
        assertEquals(1, sent.long("orderQty"))
        assertEquals("Stop", sent.str("orderType"))
        assertEquals("5485.000000", sent.str("stopPrice"))
        assertNull(sent["price"])
        assertFalse(broker.market.value.tradingReady)
        wire.account.entity("orderVersion", obj("""{"id":1703,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5485}"""))
        runCurrent()
        assertTrue(broker.market.value.tradingReady)
        assertEquals(5_485_000_000, account.state.value.orders.single { it.id == "700" }.request.stopLoss)
        wire.account.entity("fill", obj("""{"id":800,"orderId":700,"contractId":200,"action":"Buy","qty":1,"price":5490,"active":true,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        assertFalse(account.state.value.orders.single { it.id == "700" }.protectionEditable, "A partly filled entry no longer moves its brackets")
        assertFalse(account.modifyOrderProtection("after-fill", "700", entry.version, 5_486_000_000, 5_510_000_000).accepted)
        assertEquals(1, wire.requests.count { it.path.startsWith("order/") })
    }
    @Test fun incompletePositionsCannotBeMistakenForAFlatAccount() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val preview = broker.openSession("100").preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertFalse(preview.valid)
        assertTrue(preview.errors.any { it.contains("未加载") })
    }
    @Test fun staleQuotesBlockNewOrdersButNotCancellation() = runTest {
        var clock = TEST_TIME
        val wire = MockTradovateWire()
        val broker = TradovateBroker(session(), wire, backgroundScope, now = { clock })
        broker.connect(); broker.watch("MESZ6", Timeframe.M5); runCurrent()
        wire.account.entity("order", obj("""{"id":710,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working","timestamp":"$TEST_INSTANT"}"""))
        wire.account.entity("orderVersion", obj("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Limit","price":5490}"""))
        runCurrent()
        clock += 16_000
        val account = broker.openSession("100")
        assertFalse(account.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).valid)
        assertTrue(account.cancelOrder("cancel", "710").accepted)
        assertEquals("order/cancelorder", wire.requests.last().path)
    }
    @Test fun closeUsesServerLiquidationAndDoesNotLocallyFlatten() = runTest {
        val (broker, wire) = ready()
        wire.account.entity("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$TEST_INSTANT"}"""))
        runCurrent()
        val account = broker.openSession("100")
        val result = account.closePosition("close", account.state.value.positions.single().id)
        assertTrue(result.accepted)
        assertEquals("order/liquidateposition", wire.requests.last().path)
        assertEquals(200, wire.requests.last().body?.long("contractId"))
        assertEquals(1, account.state.value.positions.size)
    }
}
