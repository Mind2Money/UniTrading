package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RiskConfigurationTest {

    @Test fun sessionLookupIsReadOnlyAndExpiredResultsCannotAuthorizeAnOrder() = runTest {
        use(2) {
            load()
            val checks = account.quantityChecks!!
            assertNull(checks.cachedMaximum(request))
            val proof = account.orderCapacity(request, 700)
            val n = probes.size
            assertSame(proof, checks.cachedMaximum(request.copy(lotsHundredths = 300)))
            assertNull(checks.cachedMaximum(request.copy(side = Side.SELL)))
            assertNull(checks.cachedMaximum(request.copy(kind = OrderKind.LIMIT, entryPrice = 5_500_000_000)))
            assertNull(broker.openSession("101").quantityChecks!!.cachedMaximum(request))
            tick(CAPACITY_FRESH_MS - 1)
            assertEquals(1L, checks.remainingMs(request, assertNotNull(checks.cachedMaximum(request))))
            tick(1)
            repeat(20) {
                val old = assertNotNull(checks.cachedMaximum(request))
                assertSame(proof, old)
                assertEquals(0L, checks.remainingMs(request, old))
                assertFalse(account.capacityCurrent(request, old))
            }
            assertEquals(n, probes.size)
            push("cashBalance",obj("""{"id":1,"accountId":100,"amount":20000}"""))
            assertNull(checks.cachedMaximum(request))
            assertEquals(n, probes.size)
            val updated = assertNotNull(checks.preflight(request, 700))
            assertNotSame(proof, updated)
            assertTrue(probes.size > n)
            push("position",obj("""{"id":900,"contractId":200,"netPos":3,"accountId":100,"netPrice":5500}"""))
            assertNull(checks.cachedMaximum(request))
        }
    }

    @Test fun exactAutomaticPreflightSharesFreshProofButCannotRenewIt() = runTest {
        use {
            load()
            val checks = account.quantityChecks!!
            val first = assertNotNull(checks.preflight(request, 700))
            assertEquals(700L, first.maximumLotsHundredths)
            val count = probes.size
            repeat(20) {
                assertSame(first, checks.preflight(request.copy(lotsHundredths = 500), 700))
            }
            assertEquals(count, probes.size)
            tick(CAPACITY_FRESH_MS)
            val second = assertNotNull(checks.preflight(request, 700))
            assertNotSame(first, second)
            assertTrue(probes.size > count)
            push("position", obj("""{"id":900,"contractId":200,"netPos":3,"accountId":100,"netPrice":5500}"""))
            val third = assertNotNull(checks.preflight(request, 700))
            assertNotSame(second, third)
            assertNotSame(third, account.orderCapacity(request, 700))
        }
    }

    private val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun rule(id: Int = 90, account: Int = 100) =
        obj("""{"active":true,"totalBy":"Overall","id":$id,"accountId":$account,"longLimit":10,"shortLimit":8,"exposedLimit":10}""")
    private fun param(id: Int = 33, parent: Int = 90) =
        obj("""{"id":$id,"userAccountPositionLimitId":$parent,"productId":400,"maxOpeningOrderQty":3,"maxClosingOrderQty":4,"hardLimit":true}""")
    private fun denied(route: String) = checkNotNull(riskFailure(403,
        obj("""{"errorText":"Permission denied: ${route.substringBefore('/')}"}"""), route))

    private inner class Fixture(val clock: TestScope, count: Int) {
        val fake = MockTradovateWire()
        val config = mutableListOf<String>()
        val probes = mutableListOf<Long>()
        var read: suspend (String) -> JsonElement = { path ->
            if (path.startsWith(PARAMETERS)) JsonArray(listOf(param())) else JsonArray(listOf(rule()))
        }
        var onProbe: suspend (Long) -> Unit = {}
        var probeReply: JsonObject? = null
        var allowMockPlace = false
        var limit = 7L
        var blocked = false
        private val wire = object: TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (riskEndpoint(path)) {
                    assertEquals("GET",method)
                    assertNull(body)
                    config.add(path)
                    return read(path)
                }
                if (path == "order/dryrun") {
                    val q = body!!.getValue("orders").jsonArray.single().jsonObject.getValue("orderQty").jsonPrimitive.long
                    probes += q
                    onProbe(q)
                    probeReply?.let { return it }
                    return buildJsonObject { put("rejectReason",if (blocked) "TradingLocked" else if (q <= limit) "Success" else "MaxPosLimitReached") }
                }
                check(!path.startsWith("order/") || (allowMockPlace && path == "order/placeorder"))
                return fake.request(hosts, token, method, path, body)
            }
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,"synthetic-capacity-test-token",null,
            42,"test",4102444800000),wire,CoroutineScope(clock.backgroundScope.coroutineContext + SupervisorJob(clock.backgroundScope.coroutineContext.job)),now = { 1798589000000 + clock.currentTime },
            budgets = TradovateRequestBudgets(clock.testScheduler.timeSource))
        init {
            val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
            q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q,clock.testScheduler.timeSource)
            fake.snapshot = JsonObject(fake.snapshot + ("accounts" to JsonArray(fake.snapshot.array("accounts").take(count))))
        }
        val account get() = broker.openSession("100")
        suspend fun load() { broker.connect(); tick(600); assertTrue(broker.market.value.tradingReady) }
        fun tick(ms: Long = 0) { clock.advanceTimeBy(ms); clock.runCurrent() }
        suspend fun push(type: String, row: JsonObject) { fake.account.entity(type, row); tick() }
        suspend fun snapshot(id: Long = 100L) = assertNotNull(broker.riskConfiguration(id))
        suspend fun state() = broker.capacityEvidence(100, request)
    }
    private suspend fun TestScope.use(count: Int = 1, block: suspend Fixture.() -> Unit) {
        val f = Fixture(this, count)
        try { f.block() } finally { f.broker.disconnect(); runCurrent(); ApiDiagnostics.disable() }
    }

    @Test fun positionChangesUseFreshBoundsAndKeepFlatAndOpenSamplesSeparate() = runTest {
        use(2) {
            load()
            val checks = account.quantityChecks!!
            suspend fun change(size: Int) {
                val old = assertNotNull(checks.cachedMaximum(request))
                push("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":$size,"netPrice":5500,"timestamp":"2026-10-28T12:35:00Z"}"""))
                assertNull(checks.cachedMaximum(request))
                assertEquals(0L, checks.remainingMs(request, old))
                tick(2000)
                limit = 30L - size
            }
            suspend fun search(hint: Long, vararg expected: Long) {
                probes.clear()
                val proof = assertNotNull(checks.preflight(request, hint * 100))
                assertEquals(limit * 100, proof.maximumLotsHundredths)
                assertEquals(expected.toList(), probes)
            }
            limit = 30
            search(30, 30, 31)
            change(1)
            search(30, 30, 29, 30)
            change(0)
            search(29, 30, 31)
            change(10)
            search(30, 29, 20, 21)
            change(2)
            search(20, 20, 21, 28, 29)

            // No hint from this side or account may override another ticket's starting point.
            probes.clear()
            assertEquals(2800L, account.orderCapacity(request.copy(side = Side.SELL), 2800).maximumLotsHundredths)
            assertEquals(listOf(28L, 29L), probes)
            probes.clear()
            limit = 7
            assertEquals(700L, broker.openSession("101").orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(listOf(7L, 8L), probes)
            broker.resynchronize()
            tick(2000)
            search(7, 7, 8)
        }
    }

    @Test fun projectedSearchDoesNotHoldTheWriteQueueBetweenProbes() = runTest {
        for ((offset, expectedWait) in listOf(950L to 0L, 1050L to 250L, 3050L to 0L)) use {
            load()
            allowMockPlace = true
            broker.watch("MESZ6", Timeframe.M5)
            tick(1000)
            val session = account
            limit = 30
            assertEquals(3000L, session.orderCapacity(request, 3000).maximumLotsHundredths)
            probes.clear()
            push("position", obj("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"2026-10-28T12:35:00Z"}"""))
            tick(3300)
            fake.market.quote(time = 1798589000000 + currentTime)
            tick()
            limit = 29
            val check = async { session.quantityChecks!!.preflight(request, 3000) }
            tick(offset)
            assertEquals(listOf(30L, 29L, 30L).take((offset / 1000).toInt() + 1), probes)
            val sent = mutableListOf<Long>()
            fake.onOrder = { _, _ -> sent += currentTime }
            val before = currentTime
            val reply = session.placeOrder("add-during-preflight", request)
            assertTrue(reply.accepted, reply.message)
            // Only the remaining part of the existing 300 ms start interval can delay this order.
            assertEquals(expectedWait, sent.single() - before)
            check.cancelAndJoin()
        }
    }

    @Test fun malformedAndConflictingRowsAreNeverBoundByOrder() {
        val valid = parsePositionRules(JsonArray(listOf(rule(91, 101), rule(), rule())), setOf(100L, 101L))
        assertEquals(90L, valid[100L]!!.single().id)
        assertEquals(91L, valid[101L]!!.single().id)
        for (row in listOf(rule(90,101),rule(93,999),obj("""{"id":96,"accountId":100}"""),
            JsonObject(rule(94) + ("longLimit" to JsonPrimitive(-1))))) {
            assertFails { parsePositionRules(JsonArray(listOf(rule(), row)), setOf(100L, 101L)) }
        }
        assertFails { parseRiskParameters(JsonArray(listOf(param(33, 91))), 90) }
        assertEquals(1, parseRiskParameters(JsonArray(listOf(param(), param())), 90).size)
        val weighted = JsonObject(rule() + ("weight" to JsonPrimitive(0.1)))
        assertTrue(parsePositionRules(JsonArray(listOf(weighted)), setOf(100L)).getValue(100L).single().unsupported)
        assertTrue(parseRiskParameters(JsonArray(listOf(JsonObject(param() + ("marginPercentage" to JsonPrimitive(1.5))))),90).single().unsupported)
    }

    @Test fun validatedParentAndMatchingProductOnlyNoSpeculativeSearch() = runTest {
        use(2) {
            read = { path -> if (path.startsWith(PARAMETERS)) JsonArray(listOf(param(), param())) else JsonArray(listOf(
                rule(91,101),rule(),rule(),JsonObject(rule(92) + ("productId" to JsonPrimitive(401))),
                JsonObject(rule(93) + ("active" to JsonPrimitive(false))))) }
            load()
            account.quantityChecks!!.reference(request).first()
            assertEquals(listOf("$LIMITS/ldeps?masterids=100,101"),config)
            assertTrue(probes.isEmpty())
            assertEquals(3, snapshot().rules.size)
            assertEquals(91L, snapshot(101).rules.single().id)
            assertNull(state())
            assertEquals(700L, account.orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(700L, account.orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(listOf(7L, 8L, 7L, 8L), probes)
            assertEquals("$PARAMETERS/deps?masterid=90",config.single { it.startsWith(PARAMETERS) })
            val p = snapshot().parameters.getValue(90L).values.single()
            assertEquals(3L, p.maxOpeningOrderQty)
            assertEquals(true, p.hard)
            assertTrue(snapshot(101).parameters.isEmpty())
            assertFalse(snapshot().coversAllConstraints)
        }
    }

    @Test fun positionThreeCanAddSevenAndPriceDirectionAndFundsAreIsolated() = runTest {
        use {
            load()
            push("position",obj("""{"id":900,"contractId":200,"netPos":3,"accountId":100,"netPrice":5500}"""))
            assertEquals(300L, account.state.value.positions.single().lotsHundredths)
            val result = account.orderCapacity(request, 700)
            assertEquals(700L, result.maximumLotsHundredths)
            assertEquals(700L, state()!!.result.maximumLotsHundredths)
            assertTrue(account.capacityCurrent(request, result))
            assertFalse(account.capacityCurrent(request.copy(side = Side.SELL), result))
            assertFalse(account.capacityCurrent(request.copy(kind = OrderKind.STOP, entryPrice=5_500_000_000L), result))
            assertFalse(account.capacityCurrent(request.copy(sourceSymbol="@MES"),result))
            assertFalse(account.capacityCurrent(request.copy(symbol="MESH7"),result))
            assertNull(account.orderCapacity(request.copy(sourceSymbol="@MES"),700).maximumLotsHundredths)
            assertEquals(2, probes.size)
            push("cashBalance",obj("""{"id":1,"amount":20000}"""))
            assertFalse(account.capacityCurrent(request, result))
        }
    }

    @Test fun configurationRefusalUsesOnlyCurrentDemandAndMemoIsScoped() = runTest {
        use(2) {
            ApiDiagnostics.enable {}
            read = { path ->
                when {
                    path.startsWith(PARAMETERS) -> throw denied(path)
                    else -> JsonArray(listOf(rule(), rule(91, 101)))
                }
            }
            load()
            account.quantityChecks!!.reference(request).first()
            assertTrue(probes.isEmpty())
            account.orderCapacity(request, 700)
            account.orderCapacity(request, 700)
            assertEquals(1, config.count { it.startsWith(PARAMETERS) })
            assertEquals(RuleState.DENIED, snapshot().parameters[90L]?.state)
            assertTrue(snapshot(101).parameters.isEmpty())
            assertTrue(state()!!.fallback)
            assertEquals(listOf(7L, 8L, 7L, 8L), probes)
            val summary = ApiDiagnostics.summary()
            assertContains(summary,"CONFIG_DENIED=1/1/1")
            assertContains(summary,"CONFIG_FALLBACK=2/2/2")
            assertContains(summary,"RISK_CONFIG")
            assertFalse(summary.contains("masterid"))
            assertFalse(summary.contains("synthetic-capacity"))
        }
    }

    @Test fun earlyFormIsNeverRestartedByLateRefusalOrResync() = runTest {
        use {
            val gate = CompletableDeferred<Unit>()
            read = { gate.await(); throw denied(it) }
            load()
            assertEquals(RuleState.LOADING, snapshot().state)
            val first = async { account.orderCapacity(request, 700) }
            tick(300)
            gate.complete(Unit)
            assertEquals(700L, first.await().maximumLotsHundredths)
            assertEquals(RuleState.DENIED, snapshot().state)
            broker.resynchronize(); tick(1000)
            assertEquals(1, config.size)
            assertEquals(listOf(7L, 8L), probes)
            tick(61000)
            assertEquals(1, config.size)
            broker.resynchronize(); tick(1000)
            assertEquals(2, config.size)
            assertEquals(2, probes.size)
        }
    }

    @Test fun emptyMissingAndUnauthorizedAreNotZeroOrUnlimited() = runTest {
        use(2) {
            load()
            assertEquals(RuleState.MISSING, snapshot(101).state)
            assertEquals(RuleState.AVAILABLE, snapshot().state)
            read = { JsonArray(emptyList()) }
            broker.resynchronize(); tick(500)
            assertEquals(RuleState.EMPTY, snapshot().state)
            assertNull(state())
            read = { JsonArray(listOf(rule(), rule(91))) }
            broker.resynchronize(); tick(500)
            assertEquals(RuleState.INVALID, snapshot().state)
            assertTrue(probes.isEmpty())
        }
    }

    @Test fun timeoutPenaltyAuthenticationAndServerFailureProduceNoFallbackOrRetry() = runTest {
        val cases = listOf(401 to RuleState.UNAUTHORIZED, 403 to RuleState.FORBIDDEN, 423 to RuleState.LOCKED,
            429 to RuleState.THROTTLED, 503 to RuleState.SERVER, 0 to RuleState.TIMEOUT,
            -1 to RuleState.PENALTY,-2 to RuleState.CAPTCHA)
        for ((code, expected) in cases) use {
            read = {
                when (code) {
                    0 -> withTimeout(10) { awaitCancellation() }
                    -1 -> obj("""{"p-ticket":"mock","p-time":90}""")
                    -2 -> obj("""{"p-captcha":true}""")
                    else -> throw TradovateRemoteException(code,"Access is denied")
                }
            }
            load()
            assertEquals(expected, snapshot().state)
            assertNull(account.quantityChecks!!.firstDeniedCheck(request,700))
            assertTrue(probes.isEmpty())
            if (code == 429) assertEquals(NOT_SENT, assertFailsWith<TradovateRemoteException> { broker.resynchronize() }.status)
            else broker.resynchronize()
            tick(500)
            assertEquals(1, config.size)
            assertTrue(probes.isEmpty())
        }
        assertEquals(RuleState.FORBIDDEN, riskFailure(403,obj("""{"errorText":"Access is denied"}"""),"$LIMITS/deps")?.state)
        assertEquals(RuleState.FORBIDDEN, riskFailure(403,obj("""{"errorText":"Permission denied: $LIMITS"}"""),"$LIMITS/ldeps")?.state)
    }

    @Test fun retainPriorOnlyAsHistoryOnNetworkFailure() = runTest {
        use {
            load()
            val old = snapshot()
            read = { throw TradovateRemoteException(503,"unavailable") }
            broker.resynchronize(); tick(500)
            assertEquals(RuleState.SERVER, snapshot().state)
            assertFalse(snapshot().valid)
            val history = assertNotNull(broker.previousRiskConfiguration(100L))
            assertEquals(old.copy(historical = true), history)
            assertFalse(history.valid)
        }
    }

    @Test fun replacementVersionWinsAndOldReplyCannotRestoreARevokedAccount() = runTest {
        use {
            val gate = CompletableDeferred<Unit>()
            read = {
                val first = config.size == 1
                if (first) gate.await()
                JsonArray(listOf(rule(if (first) 90 else 91)))
            }
            load()
            val version = snapshot().version
            broker.resynchronize()
            gate.complete(Unit)
            tick(600)
            assertTrue(snapshot().version > version)
            assertEquals(91L, snapshot().rules.single().id)
            assertEquals(2, config.size)
            val old = account
            push("account",obj("""{"id":100,"restricted":true}"""))
            assertNull(broker.riskConfiguration(100))
            assertNull(old.orderCapacity(request, 700).maximumLotsHundredths)
            assertTrue(probes.isEmpty())
        }
    }

    @Test fun oneWaiterMayCancelAllWaitersLeaveNoQueuedProbe() = runTest {
        use {
            load()
            val first = async { account.orderCapacity(request, 700) }
            val next = async { account.orderCapacity(request, 700) }
            tick(300); first.cancelAndJoin()
            assertEquals(700L, next.await().maximumLotsHundredths)
            assertEquals(listOf(7L, 8L), probes)
            val rest = List(20) { async { account.orderCapacity(request, 700) } }
            tick(100)
            rest.forEach { it.cancel() }
            rest.joinAll()
            tick(2000)
            assertEquals(2, probes.size)
            assertEquals(700L, account.orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(4, probes.size)
        }
    }

    @Test fun distinctOrdersAreNotSharedAndCompletedAnswersExpireWithoutTimers() = runTest {
        use {
            load()
            val at = request.copy(kind = OrderKind.LIMIT, entryPrice=5_500_000_000)
            val requests = listOf(request, at, at.copy(entryPrice = 5_500_250_000), at.copy(kind = OrderKind.STOP), request.copy(side=Side.SELL))
            val answers = requests.map { async { account.orderCapacity(it, 700) } }.awaitAll()
            assertEquals(10, probes.size)
            for (i in answers.indices) {
                assertTrue(account.capacityCurrent(requests[i], answers[i]))
                assertFalse(account.capacityCurrent(requests[(i+1)%answers.size], answers[i]))
            }
            tick(15000)
            assertFalse(account.capacityCurrent(requests.last(), answers.last()))
            assertEquals(10, probes.size)
        }
    }

    @Test fun pendingOrderCorrectionInvalidatesAFlightAndOldAnswer() = runTest {
        use {
            load()
            push("order",obj("""{"id":510,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
            push("orderVersion",obj("""{"id":511,"orderId":510,"orderQty":3,"orderType":"Limit","price":5500}"""))
            val prior = account.orderCapacity(request, 700)
            assertTrue(account.capacityCurrent(request, prior))
            assertEquals(300L, account.state.value.orders.single().request.lotsHundredths)
            val first = async { account.orderCapacity(request, 700) }
            tick(1200)
            push("orderVersion",obj("""{"id":512,"orderId":510,"orderQty":2,"orderType":"Limit","price":5500}"""))
            val second = async { account.orderCapacity(request, 700) }
            assertNull(first.await().maximumLotsHundredths)
            assertEquals(700L, second.await().maximumLotsHundredths)
            assertEquals(listOf(7L, 8L, 7L, 7L, 8L), probes)
            assertFalse(account.capacityCurrent(request, prior))
        }
    }
    @Test fun scopeChangeOnlyReplacesOneAccountAndParametersAreRefetchedOnce() = runTest {
        use(2) {
            read = { path -> when {
                path.startsWith(PARAMETERS) -> JsonArray(listOf(param()))
                path.contains("ldeps") -> JsonArray(listOf(rule(),rule(91,101)))
                else -> JsonArray(listOf(rule()))
            } }
            load()
            account.quantityChecks!!.reference(request).first()
            account.orderCapacity(request, 700)
            val first = snapshot().version
            val other = snapshot(101)
            val row = param()
            repeat(100) { push(PARAMETERS, row) }
            tick(1000)
            assertTrue(first < snapshot().version)
            assertEquals(other, snapshot(101))
            assertEquals(1,config.count { it == "$LIMITS/deps?masterid=100" })
            assertEquals(2,config.count { it == "$PARAMETERS/deps?masterid=90" })
            assertEquals(2, probes.size)
            assertNull(state())
        }
    }

    @Test fun queuedReadAndOldSessionCannotSurviveRevocation() = runTest {
        use {
            broker.connect()
            val old = account
            push("account",obj("""{"id":100,"restricted":true}"""))
            tick(1000)
            assertTrue(config.isEmpty())
            assertNull(old.orderCapacity(request).maximumLotsHundredths)
            assertTrue(probes.isEmpty())
            push("account",obj("""{"id":100,"restricted":false}"""))
            tick(500)
            assertEquals(1, config.size)
            assertTrue(snapshot().valid)
        }
    }

    @Test fun zeroLockUnknownAndSuccessHaveDistinctEvidence() = runTest {
        use {
            load()
            limit = 0
            assertEquals(0L, account.orderCapacity(request).maximumLotsHundredths)
            assertEquals(CapacityOutcome.REJECTED, state()?.outcome)
            onProbe = { throw TradovateRemoteException(429,"mock") }
            assertNull(account.orderCapacity(request).maximumLotsHundredths)
            assertEquals(CapacityOutcome.UNKNOWN, state()?.outcome)
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            tick(broker.apiUsage.value.cooldownMs)
            onProbe = { withTimeout(20) { awaitCancellation() } }
            assertNull(account.orderCapacity(request).maximumLotsHundredths)
            assertEquals(CapacityOutcome.UNKNOWN, state()?.outcome)
            onProbe = {}
            limit = 7
            assertEquals(700L, account.orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(CapacityOutcome.CONFIRMED, state()?.outcome)
            assertEquals(2, state()?.sends)
            assertNull(state()?.localEstimate)
            assertEquals(5, probes.size)
        }
    }

    @Test fun closedSessionReasonIsTemporaryNotAConfiguration() = runTest {
        use {
            load()
            val before = snapshot().rules
            blocked = true
            assertEquals(0L, account.orderCapacity(request).maximumLotsHundredths)
            assertEquals(CapacityOutcome.LOCKED, state()?.outcome)
            blocked = false
            assertEquals(700L, account.orderCapacity(request, 700).maximumLotsHundredths)
            assertEquals(before, snapshot().rules)
        }
    }

    @Test fun sameDemandWithAndWithoutDiagnosticsHasTheSameAnswer() = runTest {
        for (enabled in listOf(false, true)) use {
            if (enabled) ApiDiagnostics.enable {}
            read = { throw denied(it) }
            load()
            val jobs = List(100) { async { account.orderCapacity(request) } }
            assertTrue(jobs.awaitAll().all { it.maximumLotsHundredths == 700L })
            assertEquals(listOf(1L, 2L, 4L, 8L, 6L, 7L, 7L, 8L), probes)
            assertTrue(state()!!.fallback)
            assertEquals(1, config.size)
            if (enabled) {
                val summary = ApiDiagnostics.summary()
                assertContains(summary,"CONFIG_FALLBACK=1/1/1")
                assertContains(summary,"CAPACITY_SHARED=99/99/99")
                assertContains(summary,"SENT=8/8/8")
            } else assertEquals("disabled",ApiDiagnostics.summary())
        }
    }

    private fun directional(extra: String = "") =
        obj("""{"id":90,"accountId":100,"active":true,"contractId":200,"totalBy":"Contract","longLimit":10,"shortLimit":8$extra}""")

    @Test fun referenceFollowsPartialExecutionsInEitherOrder() = runTest {
        for (positionFirst in listOf(false, true)) use {
            read = { if (it.startsWith(PARAMETERS)) JsonArray(emptyList()) else JsonArray(listOf(directional())) }
            load()
            val service = account.quantityChecks!!
            suspend fun space(input: OrderRequest = request) = service.reference(input).first()
            suspend fun expect(n: Long?) {
                val ref = space()
                assertEquals(n, ref.remainingNative, "$positionFirst $ref")
            }
            suspend fun order(id: Int, side: String, status: String, qty: Int) {
                push("order",obj("""{"id":$id,"accountId":100,"contractId":200,"action":"$side","ordStatus":"$status"}"""))
                push("orderVersion",obj("""{"id":${id+100},"orderId":$id,"orderQty":$qty,"orderType":"Limit","price":5500}"""))
            }
            suspend fun execution(id: Int, qty: Int, side: String, net: Int) {
                val position = obj("""{"id":900,"contractId":200,"accountId":100,"netPos":$net,"netPrice":5500}""")
                val fill = obj("""{"id":${id+500},"orderId":$id,"contractId":200,"action":"$side","qty":$qty,"price":5500,"active":true}""")
                if (positionFirst) push("position",position) else push("fill",fill)
                expect(null)
                if (!positionFirst) push("position",position) else push("fill",fill)
                push("fill",fill)
                push("position",position)
            }
            assertEquals("LOADING", space().status)
            tick(500)
            expect(10)
            assertEquals(8L,space(request.copy(side=Side.SELL)).remainingNative)
            order(510,"Buy","Filled",3)
            expect(null)
            execution(510,3,"Buy",3)
            expect(7)
            assertContains(space(request.copy(side=Side.SELL)).message,"减仓")
            assertContains(space(request.copy(side=Side.SELL,lotsHundredths=400)).message,"反手")
            order(520,"Buy","Working",2)
            expect(5)
            execution(520,1,"Buy",4)
            expect(5)
            push("order",obj("""{"id":520,"ordStatus":"PendingCancel"}"""))
            expect(null)
            push("order",obj("""{"id":520,"ordStatus":"Canceled"}"""))
            expect(6)
            order(530,"Sell","Filled",4)
            execution(530,4,"Sell",0)
            expect(10)
            order(540,"Buy","Working",2)
            push("order",obj("""{"id":540,"ocoId":541}"""))
            expect(null)
            assertEquals(2,config.size)
            assertTrue(probes.isEmpty())
            println("RULE positionFirst=$positionFirst 10/7/5/5/6/10 interim=unknown probes=0")
        }
    }

    @Test fun referenceIsAStrictNativeScenarioNotAnOrderLimit() = runTest {
        val base = directional()
        val matrix = listOf(base, directional(""","riskTimePeriodId":2"""),
            directional(""","contractGroupId":4"""), directional(""","fungibleProductId":4"""),
            directional(""","exchangeId":4"""), directional(""","exposedLimit":5"""),
            directional(""","weight":2"""), rule(),
            JsonObject(base - "contractId" + ("totalBy" to JsonPrimitive("Product"))),
            JsonObject(base - "longLimit"), JsonObject(base + ("active" to JsonPrimitive(false))),
            JsonObject(base + ("accountId" to JsonPrimitive(999))),
            JsonObject(base + ("longLimit" to JsonPrimitive("100"))))
        var parsed = 0
        var calculated = 0
        for ((index, row) in matrix.withIndex()) use {
            if (runCatching { parsePositionRules(JsonArray(listOf(row)),setOf(100L)) }.isSuccess) parsed++
            read = { if (it.startsWith(PARAMETERS)) JsonArray(listOf(param())) else JsonArray(listOf(row)) }
            load()
            val checks = account.quantityChecks!!
            checks.reference(request).first()
            tick(400)
            val ref = checks.reference(request).first()
            if (ref.remainingNative != null) calculated++
            assertEquals(if (index == 0) 10L else null,ref.remainingNative,"$index $ref")
            assertFalse(snapshot().coversAllConstraints)
            assertNull(checks.firstDeniedCheck(request,700))
            assertTrue(probes.isEmpty())
        }
        println("MATRIX rows=${matrix.size} parsed=$parsed calculated=$calculated degraded=${matrix.size-calculated}")
    }

    @Test fun parameterCommitWakesAnIdleCollectorWithoutASecondSearch() = runTest {
        use {
            val gate = CompletableDeferred<Unit>()
            read = {
                if (it.startsWith(PARAMETERS)) { gate.await(); JsonArray(listOf(param())) }
                else JsonArray(listOf(directional()))
            }
            load()
            val checks = account.quantityChecks!!
            val before = snapshot().version
            val value = async { checks.reference(request).first { it.remainingNative != null } }
            tick(100)
            assertFalse(value.isCompleted)
            assertEquals(700L, account.orderCapacity(request,700).maximumLotsHundredths)
            gate.complete(Unit)
            assertEquals(10L,value.await().remainingNative)
            assertEquals(before,snapshot().version)
            assertEquals(listOf("$LIMITS/deps?masterid=100","$PARAMETERS/deps?masterid=90"),config)
            assertEquals(listOf(7L,8L),probes)
        }
    }

    @Test fun explicitDenialHasOneAttemptPerAccountContractAndSideEvenAfterExpiry() = runTest {
        use {
            read = { throw denied(it) }
            load()
            val checks = account.quantityChecks!!
            assertTrue(checks.reference(request).first().explicitDenial)
            tick(61000)
            assertEquals(700L,checks.firstDeniedCheck(request,700)?.maximumLotsHundredths)
            tick(61000)
            repeat(100) {
                assertNull(checks.firstDeniedCheck(request.copy(kind=OrderKind.LIMIT,entryPrice=5500000000L+it*250000),700))
            }
            broker.resynchronize()
            tick(500)
            assertNull(checks.firstDeniedCheck(request,700))
            val other = request.copy(side=Side.SELL)
            onProbe = { throw TradovateRemoteException(429,"Mock") }
            assertNull(checks.firstDeniedCheck(other,700))
            assertEquals(listOf(7L,8L),probes)
            // Keep the rejected 429 and manual recovery coverage on an explicit search.
            assertNull(account.orderCapacity(other,700).maximumLotsHundredths)
            assertNull(checks.firstDeniedCheck(other,700))
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            tick(broker.apiUsage.value.cooldownMs)
            onProbe = {}
            assertEquals(700L,account.orderCapacity(other,700).maximumLotsHundredths)
            assertEquals(listOf(7L,8L,7L,7L,8L),probes)
        }
    }

    @Test fun oneSizeIsNeverAnUpperBoundAndCannotVerifyAnyOtherSize() = runTest {
        use {
            load()
            val checks = account.quantityChecks!!
            val maximum = account.orderCapacity(request,700)
            assertEquals(700L,maximum.maximumLotsHundredths)
            val small = checks.check(QuantityCheck(request))
            assertEquals(QuantityDecision.ACCEPTED,small.decision)
            val big = request.copy(lotsHundredths=1000)
            assertEquals(0L,checks.remainingMs(big,small))
            assertEquals(0L,checks.remainingMs(request.copy(stopLoss=4),small))
            assertEquals(QuantityDecision.REJECTED,checks.check(QuantityCheck(big)).decision)
            assertEquals(QuantityDecision.NOT_SENT,checks.check(QuantityCheck(request.copy(lotsHundredths=101))).decision)
            assertSame(maximum,state()!!.result)
            assertEquals(listOf(7L,8L,1L,10L),probes)
            tick(13999)
            assertEquals(1L,checks.remainingMs(request,small))
            tick(1)
            assertEquals(0L,checks.remainingMs(request,small))
        }
    }

    @Test fun alternatingSingleAndMaximumUseOneLedgerAndWirePacer() = runTest {
        use {
            load()
            limit=0
            val times = mutableListOf<Long>()
            onProbe = { times += currentTime }
            val checks = account.quantityChecks!!
            repeat(200) {
                assertEquals(0L,account.orderCapacity(request,null).maximumLotsHundredths)
                assertEquals(QuantityDecision.REJECTED,checks.check(QuantityCheck(request)).decision)
            }
            assertEquals(400,times.size)
            assertTrue(times.zipWithNext().all { (a,b) -> b-a>=1000 })
            val blocked = checks.check(QuantityCheck(request))
            assertEquals(QuantityDecision.NOT_SENT,blocked.decision)
            assertEquals(400,blocked.quota?.used)
            assertNotNull(account.orderCapacity(request,null).localQuota)
            assertEquals(400,probes.size)
            println("MIXED sent=${times.size} minInterval=${times.zipWithNext().minOf { (a,b) -> b-a }} next=blocked")
        }
    }

    @Test fun sharedSingleCancellationTimeoutPenaltyAndStaleGuard() = runTest {
        use {
            load()
            val checks = account.quantityChecks!!
            val gate = CompletableDeferred<Unit>()
            onProbe = { gate.await() }
            val callers = List(100) { async { checks.check(QuantityCheck(request)) } }
            tick(100)
            callers.take(25).forEach { it.cancel() }
            gate.complete(Unit)
            val answers = callers.drop(25).awaitAll()
            assertTrue(answers.all { it === answers.first() && it.decision == QuantityDecision.ACCEPTED })
            assertEquals(listOf(1L),probes)
            val abandoned = List(10) { async { checks.check(QuantityCheck(request)) } }
            tick(100)
            abandoned.forEach { it.cancelAndJoin() }
            tick(1200)
            assertEquals(1,probes.size)
            onProbe = { withTimeout(10) { awaitCancellation() } }
            assertEquals(QuantityDecision.UNKNOWN,checks.check(QuantityCheck(request)).decision)
            onProbe = { throw TradovateRemoteException(429,"Mock") }
            assertContains(checks.check(QuantityCheck(request)).message,"429")
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            tick(broker.apiUsage.value.cooldownMs)
            onProbe = { push("cashBalance",obj("""{"id":1,"amount":20000}""")) }
            assertEquals(QuantityDecision.UNKNOWN,checks.check(QuantityCheck(request)).decision)
            assertEquals(4,probes.size)
        }
    }
    @Test fun reviewedProofIsCheckedAgainInsideTheRestQueue() = runTest {
        for ((age, queueFirst) in listOf(14999L to false,14999L to true,15000L to false,15001L to false)) use {
            load()
            allowMockPlace = true
            broker.watch("MESZ6",Timeframe.M5)
            tick(500)
            val session = account
            val proof = session.orderCapacity(request,700)
            assertEquals(700L,proof.maximumLotsHundredths)
            tick(age)
            fake.market.quote(time=1798589000000+currentTime)
            tick()
            assertTrue(session.preview(request).valid)
            if (queueFirst) {
                val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker) as TradovateRestQueue
                queue.request({ true }) { Unit } // reserve one start on the real pacer, no wire call
            }
            val before = currentTime
            val reply = withContext(ReviewedCapacity(request,proof)) { session.placeOrder("mock-proof",request) }
            val writes = fake.requests.count { it.path == "order/placeorder" }
            val permitted = age < 15000 && !queueFirst
            assertEquals(permitted,reply.accepted,reply.message)
            assertEquals(if (permitted) 1 else 0,writes)
            if (!permitted) {
                assertTrue(broker.market.value.tradingReady,reply.message)
                assertContains(reply.message,"确认")
            }
            assertEquals(listOf(7L,8L),probes)
            println("REVIEW age=$age queue=$queueFirst wait=${currentTime-before} mockWrites=$writes")
        }
    }

    @Test fun overlappingNativeRulesAndSiblingAccountRemainSeparate() = runTest {
        use(2) {
            val shared = obj("""{"id":91,"accountId":100,"active":true,"productId":400,"totalBy":"Contract","longLimit":6}""")
            val other = obj("""{"id":92,"accountId":101,"active":true,"contractId":200,"totalBy":"Contract","longLimit":15}""")
            read = { if (it.startsWith(PARAMETERS)) JsonArray(emptyList()) else JsonArray(listOf(other,directional(),shared)) }
            load()
            val a = account.quantityChecks!!
            val b = broker.openSession("101").quantityChecks!!
            a.reference(request).first()
            b.reference(request).first()
            tick(600)
            assertEquals(6L,a.reference(request).first().remainingNative)
            assertEquals(15L,b.reference(request).first().remainingNative)
            push("position",obj("""{"id":95,"contractId":200,"accountId":100,"netPos":3,"netPrice":5500}"""))
            assertNull(a.reference(request).first().remainingNative)
            assertEquals(15L,b.reference(request).first().remainingNative)
            assertEquals(4,config.size)
            assertTrue(probes.isEmpty())
        }
    }

    @Test fun noParameterReadFromIndependentManualRequestAndNoPenaltyBypass() = runTest {
        use {
            load()
            val service = account.quantityChecks!!
            probeReply = obj("""{"p-time":20,"p-ticket":"mock"}""")
            assertEquals(QuantityDecision.UNKNOWN,service.check(QuantityCheck(request)).decision)
            assertNull(account.orderCapacity(request,700).maximumLotsHundredths)
            assertEquals(QuantityDecision.NOT_SENT,service.check(QuantityCheck(request)).decision)
            assertEquals(1,probes.size)
            tick(20000)
            probeReply = obj("{}")
            assertEquals(QuantityDecision.UNKNOWN,service.check(QuantityCheck(request)).decision)
            assertEquals(2,probes.size)
            assertEquals(1,config.size)
        }
    }

    @Test fun abandonedFirstAttemptNeverAutomaticallyReplays() = runTest {
        use {
            read = { throw denied(it) }
            load()
            val service = account.quantityChecks!!
            onProbe = { awaitCancellation() }
            val trial = async { service.firstDeniedCheck(request,700) }
            tick(200)
            trial.cancelAndJoin()
            assertEquals(1,probes.size)
            onProbe = {}
            assertNull(service.firstDeniedCheck(request,700))
            assertEquals(700L,account.orderCapacity(request,700).maximumLotsHundredths)
            assertEquals(listOf(7L,7L,8L),probes)
            push("account",obj("""{"id":100,"readonly":true}"""))
            assertEquals(QuantityDecision.NOT_SENT,service.check(QuantityCheck(request)).decision)
            assertNull(service.firstDeniedCheck(request.copy(side=Side.SELL),700))
            assertEquals(3,probes.size)
        }
    }

    @Test fun firstDemandWaitsForActualMetadataAndDeduplicatesAcrossWindows() = runTest {
        use {
            val next = request.copy(symbol = "MESH7")
            val parent = JsonObject(directional() + ("contractId" to JsonPrimitive(201)))
            read = { if (it.startsWith(PARAMETERS)) JsonArray(emptyList()) else JsonArray(listOf(parent)) }
            load()
            val service = account.quantityChecks!!
            assertEquals("METADATA",service.reference(next).first().status)
            val collectors = List(3) { async { service.reference(next).first { it.remainingNative != null } } }
            tick(1000)
            assertEquals(1,config.size)
            assertFalse(fake.requests.any { it.path.startsWith("contract/suggest") })
            val contract = obj("""{"id":201,"name":"MESH7","contractMaturityId":300}""")
            fake.snapshot = JsonObject(fake.snapshot + ("contracts" to JsonArray(listOf(contract))))
            // A user search supplies the metadata through the existing catalog.
            broker.searchInstruments(next.symbol)
            assertTrue(collectors.awaitAll().all { it.remainingNative == 10L })
            assertEquals(listOf("$LIMITS/deps?masterid=100","$PARAMETERS/deps?masterid=90"),config)
            assertEquals(1,fake.requests.count { it.path.startsWith("contract/suggest") })
            assertTrue(probes.isEmpty())
        }
    }

    @Test fun childDenialAfterResyncNotifiesEvenWhenServedFromTheMemo() = runTest {
        use {
            read = { if (it.startsWith(PARAMETERS)) throw denied(it) else JsonArray(listOf(directional())) }
            load()
            val checks = account.quantityChecks!!
            assertTrue(checks.reference(request).first { it.explicitDenial }.explicitDenial)
            assertEquals(700L,checks.firstDeniedCheck(request,700)?.maximumLotsHundredths)
            broker.resynchronize()
            tick(500)
            assertTrue(checks.reference(request).first { it.explicitDenial }.explicitDenial)
            assertNull(checks.firstDeniedCheck(request,700))
            assertEquals(1,config.count { it.startsWith(PARAMETERS) })
            assertEquals(listOf(7L,8L),probes)
        }
    }

    @Test fun smallerReplaceNeedsMatchingVersionAndProtectionIsNeverFreeRoom() = runTest {
        use {
            read = { if (it.startsWith(PARAMETERS)) JsonArray(emptyList()) else JsonArray(listOf(directional())) }
            load()
            val checks = account.quantityChecks!!
            suspend fun room() = checks.reference(request).first().remainingNative
            room()
            tick(400)
            push("order",obj("""{"id":510,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
            push("orderVersion",obj("""{"id":511,"orderId":510,"orderQty":3,"orderType":"Limit","price":5500}"""))
            assertEquals(7L,room())
            push("orderVersion",obj("""{"id":513,"orderId":510,"orderQty":1,"orderType":"Limit","price":5500}"""))
            assertNull(room())
            push("orderVersion",obj("""{"id":512,"orderId":510,"orderQty":2,"orderType":"Limit","price":5500}"""))
            assertNull(room())
            push("order",obj("""{"id":510,"ordStatus":"PendingReplace"}"""))
            assertNull(room())
            push("order",obj("""{"id":510,"ordStatus":"Working","orderVersionId":513}"""))
            assertEquals(9L,room())
            push("order",obj("""{"id":510,"parentId":9,"reduceOnly":true}"""))
            assertNull(room())
            assertTrue(probes.isEmpty())
        }
    }
}
