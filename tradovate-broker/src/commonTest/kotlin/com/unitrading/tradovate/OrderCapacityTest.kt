package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.*
import kotlin.test.*

class OrderCapacityTest {
    private fun result(reason: String) = buildJsonObject { put("rejectReason", reason) }
    // Shape observed using saved Demo credentials: successful checks omit rejectReason.
    private fun implicitSuccess() = Json.parseToJsonElement("""{"details":{
        "beforeInitialMarginReq":0,"beforeInitialFullMarginReq":0,"beforeOpenCollateralReq":0,"beforeNetPos":0,
        "isExitOrder":false,"initialMarginReq":50,"initialFullMarginReq":2000,"openCollateralReq":0,
        "totalCash":25000,"futuresOpenPnL":0,"optionsOpenPnL":0,"riskCredit":0,"netLiqValue":25000,
        "futureCommAndFees":1,"totalCashRequired":51,"excess":24949,"hypoLongPos":1,"hypoShortPos":0},"fees":{}}""").jsonObject

    @Test fun realServerSuccessWithoutRejectReasonFindsTheQuantityBoundary() = runTest {
        assertEquals(500, discoverOrderCapacity { quantity ->
            if (quantity <= 5) implicitSuccess() else result("MaxPosLimitReached")
        }.maximumLotsHundredths)
        // An explicit rejection always overrides the presence of risk details.
        assertEquals(0, discoverOrderCapacity { JsonObject(implicitSuccess() + result("NotEnoughLiquidity")) }.maximumLotsHundredths)
    }

    @Test fun contractLookupsDuringASearchDoNotVoidIt() = runTest {
        val wire = MockTradovateWire()
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4102444800000),
            wire, backgroundScope, { 1_798_589_000_000L },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        broker.connect()
        broker.watch("MESZ6", Timeframe.M5)
        runCurrent()
        var pushes = 0
        wire.capacityCheck = { body ->
            val id = 900 + pushes++
            backgroundScope.launch { wire.account.entity("contract", Json.parseToJsonElement("""{"id":$id,"name":"MESH$id","contractMaturityId":1}""").jsonObject) }
            result(if (body.array("orders").single().long("orderQty")!! <= 5) "Success" else "MaxPosLimitReached")
        }
        assertEquals(500, broker.openSession("100").orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).maximumLotsHundredths)
        assertTrue(pushes > 3, "The lookups really happened during the search")
    }

    @Test fun anUnchangedLimitIsConfirmedWithTwoChecks() = runTest {
        val calls = mutableListOf<Long>()
        assertEquals(500, discoverOrderCapacity(500) { quantity ->
            calls.add(quantity)
            if (quantity <= 5) implicitSuccess() else result("MaxPosLimitReached")
        }.maximumLotsHundredths)
        assertEquals(listOf(5L, 6L), calls)
    }

    @Test fun projectedBoundsAlwaysRequireLiveConfirmationEvenWhenTheHintIsWrong() = runTest {
        val yes = result("Success")
        val no = result("MaxPosLimitReached")
        for (known in listOf(1L, 2L, 20L, 29L, 30L)) {
            for (projected in listOf(-1L, 0L, 1L, 18L, 29L, 30L, 31L, Int.MAX_VALUE.toLong())) {
                for (actual in 0L..32L) {
                    val calls = mutableListOf<Long>()
                    val answer = discoverOrderCapacity(start = CapacityHints.Start(known, projected)) { q ->
                        assertTrue(q in 1..Int.MAX_VALUE.toLong())
                        calls += q
                        if (q <= actual) yes else no
                    }
                    assertEquals(actual * 100, answer.maximumLotsHundredths)
                    if (actual > 0L) assertEquals(listOf(actual, actual + 1), calls.takeLast(2))
                    else assertEquals(1L, calls.last())
                }
            }
        }
        val start = CapacityHints.Start(30, 20)
        for (reason in listOf("NoQuote", "TradingLocked")) {
            val calls = mutableListOf<Long>()
            assertNull(discoverOrderCapacity(start = start) { q ->
                calls += q
                when (q) { 30L -> no; 20L -> yes; else -> result(reason) }
            }.maximumLotsHundredths)
            assertEquals(listOf(30L, 20L, 21L), calls)
        }
        assertFailsWith<CancellationException> {
            discoverOrderCapacity(start = start) { q -> if (q == 30L) no else throw CancellationException() }
        }
    }

    @Test fun aChangedLimitFallsBackToTheFullSearch() = runTest {
        for ((known, actual) in listOf(500L to 3L, 300L to 9L, 0L to 4L, null to 4L)) {
            assertEquals(actual * 100, discoverOrderCapacity(known) { quantity -> result(if (quantity <= actual) "Success" else "MaxPosLimitReached") }.maximumLotsHundredths)
        }
        assertEquals(0, discoverOrderCapacity(500) { result("MaxPosLimitReached") }.maximumLotsHundredths)
        assertNull(discoverOrderCapacity(500) { result("NoQuote") }.maximumLotsHundredths, "Uncertainty is not a confirmation")
    }

    @Test fun missingReasonStillRequiresACompleteNumericRiskEvaluation() = runTest {
        val success = implicitSuccess()
        val details = success["details"]!!.jsonObject
        for (invalid in listOf(JsonObject(emptyMap()), buildJsonObject { putJsonObject("details") {} },
            JsonObject(success + ("details" to JsonObject(details - "excess"))),
            JsonObject(success + ("details" to JsonObject(details + ("excess" to JsonPrimitive("24949"))))),
            JsonObject(success + ("errorText" to JsonPrimitive("denied"))))) {
            assertNull(discoverOrderCapacity { invalid }.maximumLotsHundredths)
        }
    }

    @Test fun staleLocalQuotesDoNotBlockServerCapacityButStillBlockTradingPreview() = runTest {
        var now = 1_798_589_000_000L
        val wire = MockTradovateWire().apply {
            capacityCheck = { body ->
                if (body.array("orders").single().long("orderQty")!! <= 5) implicitSuccess() else result("MaxPosLimitReached")
            }
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4102444800000),
            wire, backgroundScope, { now },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        broker.connect()
        broker.watch("MESZ6", Timeframe.M5)
        runCurrent()
        now += 60_000
        val session = broker.openSession("100")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        assertEquals(500, session.orderCapacity(request).maximumLotsHundredths)
        assertFalse(session.preview(request).valid)
        assertTrue(wire.requests.filter { it.path.startsWith("order/") }.all { it.path == "order/dryrun" })
        assertTrue(session.state.value.positions.isEmpty())
        assertTrue(session.state.value.orders.isEmpty())
    }

    @Test fun findsTheTighterMarginAndRiskBoundIncludingBeyondTheOldThousandContractCap() = runTest {
        for ((funds, perContract, limit) in listOf(Triple(2500L, 500L, 10L), Triple(10000L, 500L, 5L), Triple(50L, 500L, 5L),
            Triple(500L, 500L, 5L), Triple(2_000_000L, 500L, 2500L))) {
            val calls = mutableListOf<Long>()
            val capacity = discoverOrderCapacity { quantity ->
                calls.add(quantity)
                result(when {
                    quantity > limit -> "MaxPosLimitReached"
                    quantity > funds / perContract -> "NotEnoughLiquidity"
                    else -> "Success"
                })
            }
            val expected = minOf(funds / perContract, limit)
            assertEquals(expected * 100, capacity.maximumLotsHundredths)
            assertTrue(calls.size < 30)
            assertTrue(calls.all { it in 1..Int.MAX_VALUE.toLong() })
        }
    }

    @Test fun uncertaintyDoesNotMasqueradeAsZeroOrAContractLimit() = runTest {
        for (reason in listOf("Unauthorized", "NoQuote", "RiskCheckTimeout", "Unsupported", "UnknownReason", "MaxPosLimitMisconfigured")) {
            assertNull(discoverOrderCapacity { result(reason) }.maximumLotsHundredths)
        }
        assertNull(discoverOrderCapacity { buildJsonObject {} }.maximumLotsHundredths)
        assertNull(discoverOrderCapacity { throw TradovateRemoteException(429, "rate limited") }.maximumLotsHundredths)
        assertFailsWith<CancellationException> { discoverOrderCapacity { throw CancellationException() } }
        assertEquals(0, discoverOrderCapacity { result("TradingLocked") }.maximumLotsHundredths)
    }

    @Test fun zeroCapacityShowsTheActualBrokerRejectionWithoutChangingTheLimit() = runTest {
        for (reason in listOf("MaxPosLimitReached", "MaxOrderQtyLimitReached", "MaxTotalPosLimitReached", "NotEnoughLiquidity", "TradingLocked")) {
            val value = discoverOrderCapacity { result(reason) }
            assertEquals(0, value.maximumLotsHundredths)
            assertTrue(value.message.orEmpty().contains(reason), "The diagnostic should identify $reason")
        }
        val unknown = discoverOrderCapacity { result("ContractNotAuthorized") }
        assertNull(unknown.maximumLotsHundredths)
        assertTrue(unknown.message.orEmpty().contains("ContractNotAuthorized"))
        val rejected = discoverOrderCapacity { buildJsonObject { put("errorText", "Product unavailable for account") } }
        assertNull(rejected.maximumLotsHundredths)
        assertTrue(rejected.message.orEmpty().contains("Product unavailable"))
    }

    @Test fun changingCapacityDuringSearchDiscardsTheBoundary() = runTest {
        var calls = 0
        assertNull(discoverOrderCapacity { quantity ->
            calls++
            result(if (quantity <= if (calls <= 5) 5 else 3) "Success" else "MaxOrderQtyLimitReached")
        }.maximumLotsHundredths)
    }

    @Test fun liquidationOnlyStillAllowsTheServerApprovedClosingQuantity() = runTest {
        assertEquals(300, discoverOrderCapacity { quantity -> result(if (quantity <= 3) "Success" else "LiquidationOnly") }.maximumLotsHundredths)
        var calls = 0
        assertNull(discoverOrderCapacity { result(if (++calls == 1) "Success" else "TradingLocked") }.maximumLotsHundredths)
    }

    /** Synthetic broker fixture: verifies routing only, not real NNQ/NMQ entitlements or exchange acceptance. */
    @Test fun nanoSymbolsUseTheSelectedAccountForRiskChecksAndOrderSubmission() = runTest {
        for (symbol in listOf("NNQZ6", "NMQZ6")) for (accountId in listOf("100", "101")) {
            val wire = MockTradovateWire()
            val contract = wire.snapshot.array("contracts").single()
            wire.snapshot = JsonObject(wire.snapshot + ("contracts" to JsonArray(listOf(JsonObject(contract + ("name" to JsonPrimitive(symbol)))))))
            wire.capacityCheck = { body ->
                assertEquals(accountId.toLong(), body.long("accountId"))
                assertEquals(200, body.array("orders").single().long("contractId"))
                result(if (body.array("orders").single().long("orderQty")!! <= 2) "Success" else "MaxPosLimitReached")
            }
            val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4102444800000),
                wire, backgroundScope, { 1_798_589_000_000L },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
            broker.connect()
            broker.watch(symbol, Timeframe.M5)
            runCurrent()
            val session = broker.openSession(accountId)
            val order = OrderRequest(symbol, Side.BUY, OrderKind.MARKET, 100)
            assertEquals(200, session.orderCapacity(order).maximumLotsHundredths)
            assertTrue(session.placeOrder("nano-$accountId", order).accepted)
            val sent = wire.requests.last { it.path == "order/placeorder" }.body!!
            assertEquals(accountId.toLong(), sent.long("accountId"))
            assertEquals(symbol, sent.str("symbol"))
        }
    }

    @Test fun dryRunUsesTheSelectedAccountContractSideAndPriceWithoutCreatingProtectionOrders() {
        val request = OrderRequest("MESZ6", Side.SELL, OrderKind.STOP, 100, 5500000000, 5501000000, 5499000000)
        val body = capacityBody(101, 200, request, 5)
        assertEquals(101, body.long("accountId"))
        val order = body.array("orders").single()
        assertEquals(200, order.long("contractId"))
        assertEquals("Sell", order.str("action"))
        assertEquals("Stop", order.str("orderType"))
        assertEquals(5, order.long("orderQty"))
        assertEquals(5500000000, order.priceValue("stopPrice"))
        assertEquals(setOf("contractId", "action", "orderQty", "orderType", "stopPrice"), order.keys)
    }

    @Test fun brokerUsesReadOnlyRiskChecksAndRecomputesForAccountAndDirection() = runTest {
        val wire = MockTradovateWire()
        wire.capacityCheck = { body ->
            val order = body.array("orders").single()
            val maximum = if (body.long("accountId") == 101L) 2 else if (order.str("action") == "Sell") 8 else 5
            result(if (order.long("orderQty")!! <= maximum) "Success" else "MaxTotalPosLimitReached")
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "test-access-token-1234567890", null, 42, "test", 4102444800000),
            wire, backgroundScope, { 1_798_589_000_000L },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        broker.connect()
        broker.watch("MESZ6", Timeframe.M5)
        runCurrent()
        val buy = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 99900)
        assertEquals(500, broker.openSession("100").orderCapacity(buy).maximumLotsHundredths)
        assertEquals(800, broker.openSession("100").orderCapacity(buy.copy(side = Side.SELL)).maximumLotsHundredths)
        assertEquals(200, broker.openSession("101").orderCapacity(buy).maximumLotsHundredths)
        assertTrue(wire.requests.filter { it.path.startsWith("order/") }.all { it.path == "order/dryrun" })
        assertTrue(broker.openSession("100").state.value.positions.isEmpty())
        assertTrue(broker.openSession("100").state.value.orders.isEmpty())
        var pushed = false
        wire.capacityCheck = {
            if (!pushed) {
                pushed = true
                backgroundScope.launch {
                    wire.account.entity("cashBalance", Json.parseToJsonElement("""{"id":1,"accountId":100,"currencyId":1,"amount":100}""").jsonObject)
                }
            }
            result("Success")
        }
        assertNull(broker.openSession("100").orderCapacity(buy).maximumLotsHundredths)
    }
}
