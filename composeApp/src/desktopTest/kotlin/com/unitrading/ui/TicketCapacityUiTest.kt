package com.unitrading.ui
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

class TicketCapacityUiTest {
    @get:Rule val compose = createComposeRule()
    @Test fun dock() = verify(dock = true)
    @Test fun popup() = verify(kinds = true)
    @Test fun compact() = verify()

    private fun verify(dock: Boolean = false, kinds: Boolean = false) {
        val spec = Instrument("MESZ6", "Micro", "Futures", 6, tickValueMicrosPerLot=1250000,minLotsHundredths=100,lotStepHundredths=100,quantityDecimals=0,quantityUnit="张")
        var age by mutableLongStateOf(14999)
        var clicks = 0
        compose.setContent {
            val ready = age < 15000L
            TradingTheme { Box(Modifier.requiredSize(420.dp,760.dp)) {
                OrderForm(spec,null,BrokerCapabilities(),OrderDraft(quantity="1",stopLoss="5499"),{},
                    if (ready) OrderPreview(1) else OrderPreview(null,errors=listOf("请先确认该订单的可下单数量")),false,{},
                    capacity=QuantityCapacityState(700,onDemand=true,referenceOnly=!ready),onRefreshCapacity={clicks++},
                    showKinds=kinds, onDockAdvanced=if (dock) ({ _ -> }) else null,
                    brackets=AccountBrackets(sizingRisk=5000000,sizingMaxLots=2000))
            } }
        }
        compose.onNodeWithTag("review-order").assertIsEnabled()
        for (ms in listOf(14999L,15000L,15001L)) {
            compose.runOnIdle { age=ms }
            compose.onNodeWithTag("order-risk-sized-quantity").assertExists()
            compose.onNodeWithText("刷新").assertDoesNotExist()
            compose.onNodeWithText("重新确认可下单数量").assertIsEnabled().performClick()
            if (ms>=15000) {
                compose.onNodeWithTag("review-order").assertIsNotEnabled()
                compose.onNodeWithText("请先确认该订单的可下单数量").assertExists()
            }
            println("UPDATED ms=$ms actions=1 enabled=${ms<15000}")
        }
        assertEquals(3,clicks)
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun returningToMnqFromNqOrClUsesSessionMemoryWithoutRenewingRiskApproval() {
        val scope = TestScope()
        val fake = MockTradovateWire()
        val names = listOf("MNQ", "NQ", "CL")
        val multipliers = listOf(2, 20, 1000)
        val maxima = listOf(50L, 5L, 3L)
        fun rows(make: (Int) -> String) = JsonArray(names.indices.map { Json.parseToJsonElement(make(it)) })
        fake.snapshot = JsonObject(fake.snapshot + mapOf(
            "contracts" to rows { """{"id":${200+it},"name":"${names[it]}Z6","contractMaturityId":${300+it}}""" },
            "contractMaturities" to rows { """{"id":${300+it},"productId":${400+it},"expirationMonth":202612}""" },
            "products" to rows { """{"id":${400+it},"name":"${names[it]}","currencyId":1,"productType":"Futures","tickSize":${if (it == 2) 0.01 else 0.25},"valuePerPoint":${multipliers[it]}}""" }
        ))
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,
            "synthetic-multi-ticket",null,42,"test",4102444800000),fake,scope.backgroundScope,
            now = { 1798589000000 + scope.currentTime }, budgets = TradovateRequestBudgets(scope.testScheduler.timeSource))
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue,scope.testScheduler.timeSource)
        val probes = mutableListOf<Int>()
        fake.capacityCheck = { body ->
            val row = body.getValue("orders").jsonArray.single().jsonObject
            val index = row.getValue("contractId").jsonPrimitive.int - 200
            probes += index
            val accepted = row.getValue("orderQty").jsonPrimitive.long <= maxima[index]
            buildJsonObject { put("rejectReason", if (accepted) "Success" else "MaxPosLimitReached") }
        }
        try {
            val task = scope.async { broker.connect() }
            scope.advanceTimeBy(2000)
            runBlocking { task.await() }
            val store = MemorySnapshotStore()
            val cache = OrderCapacityCache(store)
            val id = broker.descriptor.id
            val session = AccountRiskController(store).guard(broker,broker.openSession("100"))
            val specs = names.map { name -> broker.instruments.single { it.symbol == name + "Z6" } }
            // Persisted hints for all three symbols alone must never suppress their first check.
            runBlocking {
                specs.forEachIndexed { i,spec ->
                    cache.put(OrderCapacityCache.key(id,"100",spec.symbol,Side.BUY),CachedCapacity(maxima[i]*100))
                }
            }
            var selected by mutableIntStateOf(0)
            var state = QuantityCapacityState()
            compose.setContent {
                val spec = specs[selected]
                val draft = OrderDraft(quantity="1")
                val (current,refresh) = rememberQuantityCapacity(cache,id,session,spec,draft,session.state.value,
                    true,false,requirePanel=true)
                state = current
                TradingTheme { Box(Modifier.requiredSize(440.dp,760.dp)) {
                    OrderForm(spec,null,broker.capabilities,draft,{},OrderPreview(1),false,
                        { error("a switch cannot trade") },capacity=current,onRefreshCapacity=refresh)
                } }
            }
            fun visit(i: Int, expected: Int, fresh: Boolean) {
                compose.runOnIdle { selected = i }
                compose.mainClock.advanceTimeBy(650)
                compose.waitUntil(5000) {
                    scope.advanceTimeBy(50)
                    !state.loading && state.maximum == maxima[i]*100 &&
                        (!fresh || state.checkedMaximum != null) && probes.size >= expected
                }
                // Drive past the 400 ms preflight debounce and both paced boundary probes.
                compose.mainClock.advanceTimeBy(2100)
                scope.advanceTimeBy(2100)
                compose.waitForIdle()
                assertEquals(expected, probes.size, names[i])
                assertEquals(maxima[i]*100, state.maximum)
                if (fresh) assertEquals(maxima[i]*100, state.checkedMaximum)
                else {
                    assertNull(state.checkedMaximum)
                    assertNull(state.verification)
                    compose.onNodeWithTag("capacity-confirm-status").assertTextContains("历史参考",substring=true)
                }
            }
            visit(0,2,true)
            val original = state.verification!!.result
            visit(1,4,true)
            visit(0,4,true)
            assertTrue(state.verification!!.result === original)
            visit(2,6,true)
            scope.advanceTimeBy(60_000)
            compose.mainClock.advanceTimeBy(16_000)
            visit(0,6,false)
            visit(1,6,false)
            visit(0,6,false)
            visit(2,6,false)
            visit(0,6,false)
            compose.onNodeWithTag("capacity-refresh").assertIsEnabled().performClick()
            visit(0,8,true)
            assertTrue(state.verification!!.result !== original)
            assertEquals(listOf(0,0,1,1,2,2,0,0),probes)
            assertTrue(fake.requests.none { it.path.startsWith("order/") && it.path != "order/dryrun" })
        } finally {
            broker.disconnect()
            scope.runCurrent()
            scope.backgroundScope.cancel()
            scope.cancel()
        }
    }

    @Test fun mountedTicketPreflightsAndRefreshesWithIndependentSizing() = verifyMounted(protection = false)

    @Test fun linkedExitPricesRevokeProofAtOnceButShareOneTrailingSearch() = verifyMounted(protection = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun verifyMounted(protection: Boolean) {
        val scope = TestScope()
        val fake = MockTradovateWire()
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,
            "synthetic-mounted-ticket-token",null,42,"test",4102444800000),fake,scope.backgroundScope,
            now = { 1798589000000 + scope.currentTime },
            budgets = TradovateRequestBudgets(scope.testScheduler.timeSource))
        val queue = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(queue,scope.testScheduler.timeSource)
        val probes = mutableListOf<Long>()
        fake.capacityCheck = { body ->
            val n = body.getValue("orders").jsonArray.single().jsonObject.getValue("orderQty").jsonPrimitive.long
            probes.add(n)
            buildJsonObject { put("rejectReason",if (n<=5) "Success" else "MaxPosLimitReached") }
        }
        try {
            val task = scope.async { broker.connect() }
            scope.advanceTimeBy(1000)
            runBlocking { task.await() }
            val store = MemorySnapshotStore()
            val id = broker.descriptor.id
            val cache = OrderCapacityCache(store)
            runBlocking { cache.put(OrderCapacityCache.key(id,"100","MESZ6",Side.BUY),CachedCapacity(500)) }
            val session = AccountRiskController(store).guard(broker,broker.openSession("100"))
            val spec = broker.instruments.first { it.symbol == "MESZ6" }
            var sized by mutableStateOf(false)
            var draft by mutableStateOf(OrderDraft(quantity="1"))
            var state = QuantityCapacityState()
            var shown by mutableStateOf(false)
            var account by mutableStateOf(session.state.value)
            compose.setContent {
                val (current,refresh) = rememberQuantityCapacity(cache,id,session,spec,draft,account,true,false,requirePanel=true)
                state = current
                if (shown) TradingTheme { Box(Modifier.requiredSize(440.dp,760.dp)) {
                    OrderForm(spec,null,broker.capabilities,draft,{ draft = it },OrderPreview(1),false,
                        { error("verification cannot submit") },capacity=current,onRefreshCapacity=refresh,
                        brackets=if (sized) AccountBrackets(sizingRisk=5000000,sizingMaxLots=2000) else AccountBrackets())
                } }
            }
            fun drive(ms: Long) {
                compose.mainClock.advanceTimeBy(ms)
                scope.advanceTimeBy(ms)
                scope.runCurrent()
                compose.waitForIdle()
            }
            fun awaitMaximum(count: Int) {
                compose.mainClock.advanceTimeBy(500)
                compose.waitUntil(5000) {
                    scope.advanceTimeBy(25)
                    probes.size >= count && !state.loading
                }
                compose.waitForIdle()
                assertEquals(count, probes.size)
                assertEquals(500L, state.checkedMaximum)
            }
            drive(1000)
            assertTrue(probes.isEmpty())
            // Drive the broker and the mounted ticket from the same account events.
            // Updating a detached UI copy alone leaves the broker's proof valid.
            fun push(type: String, data: String) {
                runBlocking { fake.account.entity(type, Json.parseToJsonElement(data).jsonObject) }
                scope.runCurrent()
                compose.runOnIdle { account = session.state.value }
            }
            fun position(lots: Int) = push("position",
                """{"id":900,"accountId":100,"contractId":200,"netPos":$lots,"netPrice":5500,"timestamp":"2026-10-28T12:35:00Z"}""")
            if (protection) {
                position(1)
                fun leg(id: Int, other: Int) = push("order",
                    """{"id":$id,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":$other,"timestamp":"2026-10-28T12:35:00Z"}""")
                fun stop(n: Int, size: Int = 1) = push("orderVersion",
                    """{"id":${1701+n},"orderId":701,"orderQty":$size,"orderType":"Stop","stopPrice":${5480+n}}""")
                fun target(n: Int, size: Int = 1) = push("orderVersion",
                    """{"id":${1801+n},"orderId":702,"orderQty":$size,"orderType":"Limit","price":${5510+n}}""")
                leg(701, 702)
                leg(702, 701)
                stop(0)
                target(0)
                assertEquals("701", account.positions.single().stopLossOrderId)
                assertEquals("702", account.positions.single().takeProfitOrderId)
                compose.runOnIdle { shown = true }
                awaitMaximum(2)
                val prior = state.verification!!.result
                for (n in 1..10) {
                    if (n % 2 == 1) stop(n) else target(n)
                    drive(650)
                    assertNull(state.checkedMaximum)
                    assertEquals(0L, session.quantityChecks!!.remainingMs(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100), prior))
                    assertEquals(2, probes.size, "No intermediate search during edit $n")
                }
                drive(1500)
                awaitMaximum(4)
                // The user can explicitly refresh during the quiet window.
                target(11)
                drive(100)
                compose.onNodeWithTag("capacity-refresh").assertIsEnabled().performClick()
                awaitMaximum(6)
                drive(2300)
                assertEquals(6, probes.size)
                // Complete the broker's size update for both legs. Leaving either at one
                // contract would trigger a separate protection repair and require its ack.
                target(12)
                drive(150)
                position(2)
                stop(11, size = 2)
                target(13, size = 2)
                drive(550)
                assertTrue(state.loading || probes.size > 6, "Size changes must bypass the trailing delay")
                awaitMaximum(8)
                assertEquals(List(4) { listOf(5L, 6L) }.flatten(), probes)
                assertTrue(fake.requests.none { it.path.startsWith("order/") && it.path != "order/dryrun" })
                return
            }
            // The two manual buttons were removed. Keep acceptance, rejection and
            // isolation coverage at the actual broker entry point.
            fun single(lots: Long, expected: QuantityDecision) {
                val job = scope.async {
                    session.quantityChecks!!.check(QuantityCheck(OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,lots)))
                }
                scope.advanceTimeBy(2000)
                scope.runCurrent()
                assertEquals(expected, runBlocking { job.await() }.decision)
                assertNull(state.checkedMaximum)
            }
            single(100,QuantityDecision.ACCEPTED)
            single(1000,QuantityDecision.REJECTED)
            assertEquals(listOf(1L,10L),probes)
            compose.runOnIdle { shown = true }
            drive(100)
            assertNull(state.checkedMaximum)
            compose.onNodeWithTag("capacity-confirm-status").assertTextContains("历史参考",substring=true)
            compose.onNodeWithTag("capacity-single").assertDoesNotExist()
            compose.onNodeWithTag("capacity-maximum").assertDoesNotExist()
            awaitMaximum(4)
            compose.onNodeWithTag("capacity-confirm-status").assertTextContains("当前最多",substring=true)
            compose.runOnIdle { draft = draft.copy(quantity="10",stopLoss="5499") }
            drive(2000)
            assertEquals(4,probes.size)
            compose.runOnIdle { sized = true; draft = draft.copy(quantity="",stopLoss="5499") }
            compose.onNodeWithTag("capacity-confirm").assertIsEnabled().performClick()
            awaitMaximum(6)
            assertEquals(listOf(1L,10L,5L,6L,5L,6L),probes)
            fun order(status: String) = push("order",
                """{"id":710,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"$status","timestamp":"2026-10-28T12:35:00Z"}""")
            compose.runOnIdle {
                sized = false
                draft = draft.copy(quantity="1")
            }
            position(1)
            drive(100)
            assertNull(state.checkedMaximum)
            awaitMaximum(8)
            order("Working")
            repeat(5) { i ->
                push("orderVersion", """{"id":${1100+i},"orderId":710,"orderQty":${i+1},"orderType":"Limit","price":5500}""")
                drive(50)
            }
            awaitMaximum(10)
            drive(16000)
            assertNull(state.checkedMaximum)
            assertEquals(10,probes.size)
            compose.onNodeWithTag("capacity-refresh").assertIsEnabled().performClick()
            awaitMaximum(12)
            compose.runOnIdle { shown = false }
            drive(300)
            order("Canceled")
            drive(2000)
            assertEquals(12,probes.size)
            compose.runOnIdle { shown = true }
            awaitMaximum(14)
            assertEquals(listOf(1L,10L) + List(6) { listOf(5L,6L) }.flatten(), probes)
            compose.runOnIdle { draft = draft.copy(kind=OrderKind.LIMIT,entry="") }
            drive(1000)
            assertNull(state.checkedMaximum)
            assertEquals(14,probes.size)
            for (entry in listOf("5500", "5501", "5502")) {
                compose.runOnIdle { draft = draft.copy(entry=entry) }
                drive(60)
            }
            awaitMaximum(16)
            assertEquals(5502000000L,state.verification?.input?.entryPrice)
            compose.runOnIdle { draft = draft.copy(side=Side.SELL) }
            drive(1000)
            assertNull(state.checkedMaximum)
            assertEquals(16,probes.size, "No opening search for a reduction")
            runBlocking { cache.put(OrderCapacityCache.key(id,"100","MESZ6",Side.SELL),CachedCapacity(500)) }
            position(0)
            awaitMaximum(18)
            assertEquals(Side.SELL,state.verification?.input?.side)
            assertTrue(fake.requests.none { it.path.startsWith("order/") && it.path != "order/dryrun" })
            println("MOUNTED dryrun=$probes rest=${fake.requests.groupingBy { it.path.substringBefore('?') }.eachCount()}")
        } finally {
            broker.disconnect()
            scope.runCurrent()
            scope.backgroundScope.cancel()
            scope.cancel()
        }
    }
}
