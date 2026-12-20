package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AccountQuotaTest {
    private suspend fun QuotaWire.ref(symbol: String = "MESZ6", side: Side = Side.BUY, accountId: String = "100") =
        broker.openSession(accountId).quantityChecks!!.reference(input.copy(symbol=symbol,side=side)).first()

    private suspend fun QuotaWire.expect(lots: Long?, symbol: String = "MESZ6") {
        val r = ref(symbol)
        assertEquals(lots,r.remainingNative,"$symbol $r")
    }

    private fun QuotaWire.entities(type: String, vararg rows: String) {
        fake.snapshot = JsonObject(fake.snapshot + (type to JsonArray(rows.map(::quotaRow))))
    }

    @Test fun documentedPortfolioAndAllEightWindows() = runTest {
        val spec = listOf("NQ" to "20","ES" to "50","MNQ" to "2","MES" to "5","SIL" to "1000",
            "MGC" to "10","GC" to "100","SI" to "5000")
        with(QuotaWire(this,products=spec)) {
            try {
                shared()
                val sizes = listOf(1,1,3,2,2,1)
                entities("positions",*sizes.mapIndexed { i,n ->
                    """{"id":${800+i},"accountId":100,"contractId":${200+i},"netPos":$n,"netPrice":100}"""
                }.toTypedArray())
                load()
                val expected = listOf(2L,2L,20L,20L,10L,20L,2L,2L)
                val start = counts()
                spec.forEachIndexed { i,p ->
                    val r = ref(p.first+"Z6")
                    assertEquals(expected[i],r.remainingNative,r.message)
                    assertContains(r.message,"持仓 3 · 挂单 0 · 余 2")
                }
                assertEquals(start,counts())
                assertEquals("REDUCTION",ref("NQZ6",Side.SELL).status)
                println("POOL held=3 remaining=2 "+ spec.map { it.first }.zip(expected))
            } finally { broker.disconnect() }
        }
    }

    @Test fun everyProductAndEveryPairWithNativeQuoting() = runTest {
        val all = quotaProducts.values.toList()
        assertTrue(all.size >= 80)
        val groups = all.groupBy { it.base }
        val pairs = groups.values.sumOf { it.size*(it.size-1)/2 }
        for (g in groups.values) for (a in g) for (b in g) {
            assertEquals(a.unit,b.unit)
            assertEquals(a.quoteDivisor,b.quoteDivisor)
            assertEquals(a.exchange,b.exchange)
            assertEquals(a.multiplier/b.multiplier,a.weight.contracts(b.weight))
        }
        val specs = all.map { it.code to formatFixed(it.pointMicros,6) }
        for (batch in specs.chunked(60)) with(QuotaWire(this,products=batch)) {
            try {
                shared()
                load()
                ref(batch.first().first+"Z6")
                tick(500)
                for ((code,_) in batch) {
                    val spec = quotaProducts.getValue(code)
                    expect(5*spec.baseMultiplier/spec.multiplier,code+"Z6")
                }
                assertEquals(0,sends)
                assertTrue(paths.none { it.startsWith("product/") || it.startsWith("contract/") })
            } finally { broker.disconnect() }
        }
        assertEquals(5_000_000,quotaProducts.getValue("MZC").pointMicros)
        assertEquals(600_000_000,quotaProducts.getValue("ZL").pointMicros)
        assertEquals(500,QuotaUnits.of(1).contracts(quotaProducts.getValue("MET").weight))
        println("QUOTA products=${all.size} groups=${groups.size} unorderedPairs=$pairs")
    }

    @Test fun accountAndWindowIsolationWithExactOverrides() = runTest {
        with(QuotaWire(this,accounts=2)) {
            try {
                load()
                ref(accountId="101")
                tick(500)
                assertEquals(60,ref(accountId="101").remainingNative)
                val first = checks
                val second = broker.openSession("100").quantityChecks!!
                val observed = mutableListOf<Long?>()
                val job = backgroundScope.launch { first.reference(input).collect { observed += it.remainingNative } }
                tick()
                broker.configureQuotaReference("100",maximum=55,weights=mapOf("MES" to (3L to 7L)))
                tick()
                assertEquals(11,second.reference(input).first().remainingNative)
                assertEquals(listOf(50L,11L),observed.distinct())
                assertEquals(60,ref(accountId="101").remainingNative)
                assertFailsWith<IllegalArgumentException> { broker.configureQuotaReference("999",5) }
                assertFailsWith<IllegalArgumentException> { broker.configureQuotaReference("100",weights=mapOf("MES" to (1L to 0L))) }
                assertFailsWith<IllegalArgumentException> { broker.configureQuotaReference("100",weights=mapOf("MFAKE" to (1L to 7L))) }
                broker.configureQuotaReference("100")
                expect(50)
                assertEquals(0,sends)
                job.cancelAndJoin()
            } finally { broker.disconnect() }
        }
    }

    @Test fun officialHardOrderQuantityAndNarrowerRulesWin() = runTest {
        with(QuotaWire(this)) {
            try {
                shared(cap=2)
                load()
                expect(20)
                expect(2,"NQZ6")
                broker.configureQuotaReference("100",200)
                expect(20)
                parameters = listOf(quotaRow("""{"id":91,"userAccountPositionLimitId":90,"hardLimit":true,"fungibleMaxOpeningOrderQty":5,"maxOpeningOrderQty":3}"""))
                broker.resynchronize()
                tick(600)
                ref()
                tick(400)
                expect(3)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun malformedOrScopedRulesNeverCreateAnOfficialPool() = runTest {
        for (mode in 0..7) with(QuotaWire(this)) {
            try {
                shared(hard=mode!=0)
                val row = limits.single()
                when (mode) {
                    1 -> parameters = emptyList()
                    2 -> limits = listOf(JsonObject(row + ("fungibleProductId" to JsonPrimitive(400))))
                    3 -> limits = listOf(JsonObject(row + ("totalBy" to JsonPrimitive("FungibleProduct"))))
                    4 -> limits = listOf(JsonObject(row + ("productId" to JsonPrimitive(400))))
                    5 -> limits = listOf(JsonObject(row + ("riskTimePeriodId" to JsonPrimitive(7))))
                    6 -> limits = listOf(JsonObject(row + ("fungibleExposedLimit" to JsonPrimitive(-1))))
                    7 -> parameters = listOf(quotaRow("""{"id":71,"userAccountPositionLimitId":90,"hardLimit":true,"fungibleMaxOpeningOrderQty":5,"unknownWeight":2}"""))
                }
                load()
                expect(null)
                assertNull(checks.firstDeniedCheck(input,700))
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun wrongCurrencyPointMonthAndUnknownRootFailClosed() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                load()
                expect(50)
                push("product","""{"id":400,"valuePerPoint":5.0000001}""")
                expect(null)
                push("product","""{"id":400,"valuePerPoint":5,"exchange":"NYMEX"}""")
                expect(null)
                push("product","""{"id":400,"exchange":"CME"}""")
                expect(50)
                push("contractMaturity","""{"id":300,"expirationMonth":202703}""")
                expect(null)
                push("contractMaturity","""{"id":300,"expirationMonth":202612}""")
                push("product","""{"id":400,"name":"MFAKE"}""")
                expect(null)
                push("product","""{"id":400,"name":"MES"}""")
                push("currency","""{"id":1,"name":"EUR"}""")
                expect(null)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun missingRulesRequireExplicitReferenceWithoutAutomaticSearch() = runTest {
        with(QuotaWire(this)) {
            try {
                limits = emptyList()
                load()
                expect(null)
                assertNull(checks.firstDeniedCheck(input,700))
                broker.configureQuotaReference("100",5)
                expect(50)
                expect(5,"NQZ6")
                assertNull(broker.capacityEvidence(100,input))
                broker.configureQuotaReference("100",0)
                expect(0)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun historicalBoundaryCannotGrantCrossProductOrSideProof() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                val proof = assertNotNull(checks.firstDeniedCheck(input,700))
                assertEquals(700,proof.maximumLotsHundredths)
                assertEquals(2,sends)
                assertTrue(checks.remainingMs(input,proof)>0)
                val other = input.copy(symbol="NQZ6")
                assertEquals(0,checks.remainingMs(other,proof))
                assertEquals(0,checks.remainingMs(input.copy(side=Side.SELL),proof))
                assertNull(checks.firstDeniedCheck(other,700))
                assertContains(ref().message,"历史空仓")
                assertNull(ref().remainingNative)
                tick(15000)
                assertEquals(0,checks.remainingMs(input,proof))
                push("cashBalance","""{"id":1,"amount":21000}""")
                assertFalse("历史空仓" in ref().message)
                assertNull(checks.firstDeniedCheck(input.copy(side=Side.SELL),700))
                assertEquals(2,sends)
                assertEquals(700,account.orderCapacity(other,700).maximumLotsHundredths)
                assertEquals(4,sends)
            } finally { broker.disconnect() }
        }
    }

    private suspend fun QuotaWire.order(key: Long, action: String, size: Long, status: String = "Working",
        extra: String = "", kind: String = "Limit") {
        push("order","""{"id":$key,"accountId":100,"contractId":200,"action":"$action","ordStatus":"$status"$extra}""")
        push("orderVersion","""{"id":${key+1000},"orderId":$key,"orderQty":$size,"orderType":"$kind","price":5500,"stopPrice":5500}""")
    }

    @Test fun partialExecutionCancelReplaceAndReverseInEitherOrder() = runTest {
        for (positionFirst in listOf(false,true)) with(QuotaWire(this)) {
            try {
                shared()
                load()
                order(700,"Buy",12)
                expect(38)
                expect(3,"NQZ6")
                val position = """{"id":801,"accountId":100,"contractId":200,"netPos":3,"netPrice":5500}"""
                val fill = """{"id":901,"orderId":700,"action":"Buy","contractId":200,"active":true,"price":5500,"qty":3}"""
                if (positionFirst) push("position",position) else push("fill",fill)
                expect(null,"NQZ6")
                if (positionFirst) push("fill",fill) else push("position",position)
                push("fill",fill)
                push("position",position)
                expect(38)
                expect(3,"NQZ6")
                push("orderVersion","""{"id":1701,"orderId":700,"orderQty":7,"orderType":"Limit","price":5500}""")
                expect(null)
                push("order","""{"id":700,"orderVersionId":1701,"cumQty":3,"leavesQty":4}""")
                expect(43)
                push("order","""{"id":700,"ordStatus":"PendingCancel"}""")
                expect(null)
                push("order","""{"id":700,"ordStatus":"Canceled"}""")
                expect(47)
                order(710,"Sell",2)
                expect(47)
                order(720,"Sell",5)
                expect(43)
                assertNull(ref(side=Side.SELL).remainingNative)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun exclusiveAndDormantProtectionLegsNeverCountTwice() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                load()
                order(700,"Buy",5)
                order(701,"Sell",5,"Suspended", ""","parentId":700""", "Stop")
                order(702,"Sell",5,"Suspended", ""","parentId":700""")
                expect(45)
                push("order","""{"id":700,"ordStatus":"Filled"}""")
                expect(null)
                push("fill","""{"id":901,"orderId":700,"action":"Buy","contractId":200,"active":true,"price":5500,"qty":5}""")
                push("position","""{"id":801,"accountId":100,"contractId":200,"netPos":5,"netPrice":5500}""")
                push("order","""{"id":701,"ordStatus":"Working","ocoId":702}""")
                push("order","""{"id":702,"ordStatus":"Working","ocoId":701}""")
                expect(45)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun openingOcoUsesLargestLegOnlyWhenClearlyPaired() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                load()
                order(710,"Buy",6,extra=""","ocoId":720""")
                expect(null)
                order(720,"Sell",7,extra=""","ocoId":710""",kind="Stop")
                expect(43)
                push("order","""{"id":720,"ocoId":999}""")
                expect(null)
            } finally { broker.disconnect() }
        }
    }

    @Test fun rollingUsesDeliveryAndInvalidatesOldAliasFlow() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                entities("contracts",
                    """{"id":200,"name":"MESH7","contractMaturityId":300}""",
                    """{"id":201,"name":"MESM7","contractMaturityId":301}""")
                entities("contractMaturities",
                    """{"id":300,"productId":400,"expirationMonth":202703,"expirationDate":"2027-03-19T13:30:00Z"}""",
                    """{"id":301,"productId":400,"expirationMonth":202706,"expirationDate":"2027-06-18T13:30:00Z"}""")
                entities("positions","""{"id":800,"accountId":100,"contractId":200,"netPos":3,"netPrice":5500}""")
                load()
                val old = input.copy(symbol="MESH7",sourceSymbol="@MES")
                val next = old.copy(symbol="MESM7")
                broker.bindContinuousContract("@MES","MESH7")
                val states = mutableListOf<CapacityReference>()
                val job = backgroundScope.launch { checks.reference(old).toList(states) }
                tick(500)
                assertEquals(47L,states.last().remainingNative,states.last().toString())
                val proof = account.orderCapacity(old,700)
                assertEquals(700,proof.maximumLotsHundredths)
                assertTrue(account.capacityCurrent(old,proof))
                broker.bindContinuousContract("@MES","MESM7")
                tick()
                assertEquals("ROUTE",states.last().status)
                assertFalse(account.capacityCurrent(old,proof))
                assertFalse(account.capacityCurrent(next,proof))
                assertEquals(47,checks.reference(next).first().remainingNative)
                assertEquals(2,sends)
                job.cancelAndJoin()
            } finally { broker.disconnect() }
        }
    }

    @Test fun automaticReconnectUsesNewAccountAndRules() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                load()
                expect(50)
                val proof = account.orderCapacity(input,700)
                val old = fake
                fake = MockTradovateWire().also { it.snapshot = old.snapshot }
                shared(2)
                old.account.queue.close()
                tick()
                assertFalse(broker.market.value.tradingReady)
                tick(6000)
                assertTrue(broker.market.value.tradingReady)
                ref()
                tick(500)
                expect(20)
                assertFalse(account.capacityCurrent(input,proof))
                assertEquals(2,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun invalidatedRulesUnknownOwnershipAndRevocation() = runTest {
        with(QuotaWire(this)) {
            try {
                shared()
                load()
                expect(50)
                val updated = limits.single().let { JsonObject(it + ("fungibleExposedLimit" to JsonPrimitive(2))) }
                limits = listOf(updated)
                push(LIMITS,updated.toString())
                ref()
                tick(600)
                expect(20)
                push("account","""{"id":100,"readonly":true}""")
                expect(null)
                assertNull(checks.firstDeniedCheck(input,700))
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun exactFloorAndOverflowDoNotInventCapacity() {
        assertEquals(2,QuotaUnits.of(5).contracts(QuotaUnits.of(7,4)))
        assertEquals(0,QuotaUnits.of(3,10).minusFloorZero(QuotaUnits.of(1)).n)
        assertEquals(1,(QuotaUnits.of(1,3) + QuotaUnits.of(2,3)).n)
        assertFailsWith<IllegalArgumentException> { QuotaUnits.of(Long.MAX_VALUE) * 2 }
    }

    @Test fun concurrentDeniedTicketsShareOnlyMatchingSearchNotProof() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                val requests = List(20) { n -> async {
                    val o = if (n%2==0) input else input.copy(side=Side.SELL)
                    broker.openSession("100").quantityChecks!!.firstDeniedCheck(o,700)
                } }.awaitAll()
                assertTrue(requests.filterIndexed { n,_ -> n%2==0 }.all { it?.maximumLotsHundredths == 700L })
                assertTrue(requests.filterIndexed { n,_ -> n%2==1 }.all { it == null })
                assertEquals(2,sends)
                assertEquals(QuantityDecision.ACCEPTED,checks.check(QuantityCheck(input.copy(side=Side.SELL))).decision)
                assertEquals(3,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun independentAccountsAndContinuousLocalPartialExecutions() = runTest {
        with(QuotaWire(this,accounts=2)) {
            try {
                load()
                ref(accountId="101")
                tick(500)
                order(710,"Buy",40)
                repeat(40) { index ->
                    val n = index+1
                    val event = """{"id":${901+n},"orderId":710,"action":"Buy","contractId":200,"active":true,"price":5500,"qty":1}"""
                    val position = """{"id":801,"accountId":100,"contractId":200,"netPos":$n,"netPrice":5500}"""
                    if (index%2==0) push("position",position) else push("fill",event)
                    expect(null)
                    assertEquals(60,ref(accountId="101").remainingNative)
                    if (index%2==0) push("fill",event) else push("position",position)
                    if (n == 40) push("order","""{"id":710,"ordStatus":"Filled"}""")
                    expect(10)
                    expect(1,"NQZ6")
                }
                order(711,"Sell",40,"Filled")
                push("position","""{"id":801,"accountId":100,"contractId":200,"netPos":0,"netPrice":5500}""")
                expect(null)
                push("fill","""{"id":942,"orderId":711,"action":"Sell","contractId":200,"active":true,"price":5500,"qty":40}""")
                expect(50)
                assertEquals(0,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun twoTradingAccountsDoNotShareAutomaticAttemptOrEvidence() = runTest {
        with(QuotaWire(this,accounts=2)) {
            try {
                limits = listOf(100,101).map {
                    quotaRow("""{"id":${it-10},"accountId":$it,"active":true,"totalBy":"Contract","longLimit":10,"shortLimit":8}""")
                }
                denyChildren = true
                load()
                val b = broker.openSession("101").quantityChecks!!
                b.reference(input).first()
                tick(500)
                val aProof = assertNotNull(checks.firstDeniedCheck(input,700))
                assertEquals(0L,b.remainingMs(input,aProof))
                assertEquals(700L,b.firstDeniedCheck(input,700)?.maximumLotsHundredths)
                assertEquals(4,sends)
            } finally { broker.disconnect() }
        }
    }
}
