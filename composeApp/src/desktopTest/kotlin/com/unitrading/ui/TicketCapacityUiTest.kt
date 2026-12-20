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
    @Test fun mountedTicketExercisesBothManualActionsAndIndependentSizing() {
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
            compose.setContent {
                val (current,refresh) = rememberQuantityCapacity(cache,id,session,spec,draft,session.state.value,true,false,requirePanel=true)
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
            fun click(tag: String, count: Int) {
                compose.onNodeWithTag(tag).assertIsEnabled().performClick()
                compose.mainClock.advanceTimeBy(450)
                compose.waitUntil(5000) {
                    scope.advanceTimeBy(25)
                    probes.size >= count && !state.loading && !state.checking
                }
                compose.waitForIdle()
                assertEquals(count,probes.size)
            }
            drive(1000)
            assertTrue(probes.isEmpty())
            compose.runOnIdle { shown = true }
            drive(1000)
            assertTrue(probes.isEmpty())
            click("capacity-single",1)
            assertNull(state.checkedMaximum)
            compose.onNodeWithTag("capacity-single-status").assertTextContains("通过",substring=true)
            compose.runOnIdle { draft = draft.copy(quantity="10") }
            compose.onNodeWithTag("capacity-single-status").assertDoesNotExist()
            click("capacity-single",2)
            assertNull(state.checkedMaximum)
            compose.onNodeWithTag("capacity-single-status").assertTextContains("拒绝",substring=true)
            click("capacity-maximum",4)
            assertEquals(500L,state.checkedMaximum)
            compose.runOnIdle { sized = true; draft = draft.copy(quantity="",stopLoss="5499") }
            click("capacity-confirm",6)
            assertEquals(500L,state.checkedMaximum)
            assertEquals(listOf(1L,10L,5L,6L,5L,6L),probes)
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
