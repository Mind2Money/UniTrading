package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlin.test.*

class TicketPlanTest {
    private val broker = RiskFixture()
    private val spec = broker.source.spec
    private val raw = broker.openSession("100")
    private val order = broker.request
    private val market get() = broker.market.value.quotes[spec.symbol]!!
    private val plan = TicketTerms("100", "12", TicketUnit.TICKS, "20", TicketUnit.R, "2")
    private fun build(terms: TicketTerms = plan, base: OrderRequest = order, rule: AccountRiskRule = AccountRiskRule(),
        capacity: Long? = null, snapshot: AccountSnapshot = raw.state.value) =
        terms.price(base,spec,"USD",market,rule,snapshot,false,capacity)

    @Test fun migrateOnlyObsoleteFieldsInEveryLogin() {
        val store = MemorySnapshotStore()
        val other = AccountOrderLimits(500,setOf("NQ"))
        val a = AccountRiskRule(orderLimits = other, brackets=AccountBrackets(loss=50000000,profit=200000000))
        val b = a.copy(brackets=AccountBrackets(sizingRisk=250000000,sizingMaxLots=700))
        val key="account-risk-v1"
        store.write(key,Json.encodeToString(mapOf("A" to mapOf("100" to a,"200" to b),"B" to mapOf("100" to b))))
        repeat(2) {
            val ctrl = AccountRiskController(store)
            assertFalse(ctrl.storageUnreadable.value)
            assertEquals(3,ctrl.rules.value.values.sumOf { it.size })
            ctrl.rules.value.values.flatMap { it.values }.forEach { assertEquals(AccountRiskRule(orderLimits=other),it) }
        }
        assertFalse("brackets" in store.read(key)!!)
        assertTrue(broker.events.isEmpty())
        assertFalse(TicketTerms().active)
        assertFalse(OrderDraft().stopLossEnabled || OrderDraft().takeProfitEnabled)
    }
    @Test fun corruptUnrelatedRulesAreNotErased() {
        val store=MemorySnapshotStore()
        store.write("account-risk-v1","invalid")
        assertTrue(AccountRiskController(store).storageUnreadable.value)
        assertEquals("invalid",store.read("account-risk-v1"))
    }
    @Test fun riskTickRAndCashAreAppliedOnlyOnce() {
        for(side in Side.entries) for(kind in OrderKind.entries) {
            val sign=if(side==Side.BUY) 1 else -1
            val base=order.copy(side=side,kind=kind,entryPrice=if(kind==OrderKind.MARKET)null else 550000L)
            val entry=base.entryPrice ?: if(side==Side.BUY) market.ask else market.bid
            val sized=build(plan,base)
            assertEquals(400L,sized.lotsHundredths)
            assertEquals(entry-sign*500,sized.stopLoss)
            assertEquals(entry+sign*1000,sized.takeProfit)
            val cash=build(plan.copy(tp=TicketUnit.CASH,target="150"),base)
            assertEquals(entry+sign*750,cash.takeProfit)
            val manual=build(TicketTerms(sl=TicketUnit.CASH,stop="100",tp=TicketUnit.CASH,target="200"),base.copy(lotsHundredths=400))
            assertEquals(sized,manual)
        }
        assertEquals(300L,build(capacity=300).lotsHundredths)
        assertEquals(200L,build(rule=AccountRiskRule(orderLimits=AccountOrderLimits(200))).lotsHundredths)
        assertEquals(100L,build(plan.copy(ceiling="1")).lotsHundredths)
        for (invalid in listOf(plan.copy(ceiling=""),plan.copy(ceiling="1.5"),plan.copy(risk="0"),
                plan.copy(risk="1"),plan.copy(sl=TicketUnit.CASH),plan.copy(stop="0"),plan.copy(target="0"),
                plan.copy(stop=Long.MAX_VALUE.toString()))) assertFailsWith<IllegalArgumentException> { build(invalid) }
        assertFailsWith<IllegalArgumentException> { build(rule=AccountRiskRule(brackets=AccountBrackets(loss=50000000))) }
    }
    @Test fun orderLockRejectsChangedPriceExposureAndWrongChild() = runBlocking {
        val guard=AccountRiskController(MemorySnapshotStore())
        val session=guard.guard(broker,raw)
        val priced=build()
        val proof=TicketReview(order,plan,spec,AccountBrackets(),false,"100",broker,priced)
        withContext(proof) {
            assertFalse(guard.guard(broker,broker.openSession("200")).placeOrder("wrong",priced).accepted)
            broker.quote(550025,550050)
            assertFalse(session.placeOrder("late",priced).accepted)
            broker.quote(550000,550025)
            assertFalse(session.placeOrder("more",priced.copy(lotsHundredths=500)).accepted)
            assertFalse(session.placeOrder("less",priced.copy(lotsHundredths=200)).accepted)
            broker.previewQuote=Quote(550025,550050,market.timeMs)
            assertFalse(session.placeOrder("preview",priced).accepted)
            broker.previewQuote=null
            assertTrue(broker.placed.isEmpty())
            assertTrue(session.placeOrder("good",priced).accepted)
            assertEquals(listOf(priced),broker.placed)
            val opposite=raw.state.value.copy(positions=listOf(Position("p",spec.symbol,Side.SELL,500L,550000,0,marginMicros=0)))
            broker.snapshots.getValue("100").value=opposite
            assertFalse(session.placeOrder("exposure",priced).accepted)
            val reduced=build(snapshot=opposite)
            assertNull(reduced.stopLoss)
            assertNull(reduced.takeProfit)
            assertEquals(100L,reduced.lotsHundredths)
            assertEquals(1,broker.placed.size)
        }
    }
    @Test fun presetsAndSnapshotsRemainIndependent() = runBlocking {
        val store=MemorySnapshotStore()
        val prefs=RiskPresets(store)
        val id=prefs.id("A","100","USD")
        val values=listOf("25","75","120.50","170")
        assertTrue(prefs.save(id,values))
        assertFalse(prefs.save(id,listOf("1","1.00","2","3")))
        assertFalse(prefs.save(id,listOf("-1","2","3","4")))
        val reopened=RiskPresets(store)
        assertEquals(values,reopened.state.value[id])
        assertNull(reopened.state.value[prefs.id("B","100","USD")])
        assertNull(reopened.state.value[prefs.id("A","200","USD")])
        val state=raw.state.value.copy(positions=listOf(Position("p",spec.symbol,Side.SELL,500L,550000,0,marginMicros=0)),
            orders=listOf(PendingOrder("o",order.copy(kind=OrderKind.LIMIT,entryPrice=550000),0)))
        assertEquals(PickerBalance("25000.00",1,1),pickerBalance(state,raw.account,true))
        assertEquals(PickerBalance("—",null,null),pickerBalance(state,raw.account,false))
        assertEquals(PickerBalance("—",null,null),pickerBalance(state,broker.accounts.last(),true))
        assertEquals(PickerBalance("—",null,null),pickerBalance(state.copy(holdingsComplete=false,balanceKnown=false),raw.account,true))
        assertTrue(broker.events.isEmpty())
    }

    @Test fun migrationWriteFailureBlocksOpeningAndPreservesOriginal() = runBlocking {
        val key = "account-risk-v1"
        val before = Json.encodeToString(mapOf(broker.descriptor.id to mapOf("100" to
            AccountRiskRule(orderLimits = AccountOrderLimits(300), brackets = AccountBrackets(loss = 50_000_000)))))
        val backing = MemorySnapshotStore().apply { write(key, before) }
        val broken = object : SnapshotStore by backing {
            override fun write(key: String, value: String) { error("simulated storage failure") }
        }
        val risk = AccountRiskController(broken)
        assertTrue(risk.storageUnreadable.value)
        assertFalse(risk.guard(broker, raw).placeOrder("blocked", order).accepted)
        assertTrue(broker.placed.isEmpty())
        assertEquals(before, backing.read(key))
        assertEquals(AccountRiskRule(orderLimits = AccountOrderLimits(300)), AccountRiskController(backing).rule(broker, "100"))
    }

    @Test fun compareTickSizingToIndependentIntegerArithmetic() {
        var total = 0
        var blocked = 0
        for (side in Side.entries) for (kind in OrderKind.entries) for (ticks in listOf(9, 10, 11, 20, 41, 100))
            for (risk in listOf(1, 25, 99, 100, 125, 250, 500)) for (limit in listOf(1, 3, 10)) {
                val price = if (kind == OrderKind.MARKET) null else 550000L
                val base = order.copy(side = side, kind = kind, entryPrice = price)
                val input = plan.copy(risk = risk.toString(), ceiling = limit.toString(), stop = ticks.toString())
                val contracts = minOf(limit, 8, risk * 100 / (125 * ticks))
                total++
                if (ticks < 10 || contracts == 0) {
                    assertFailsWith<IllegalArgumentException> { build(input, base, capacity = 800L) }
                    blocked++
                    continue
                }
                val result = build(input, base, capacity = 800L)
                val entry = price ?: if (side == Side.BUY) market.ask else market.bid
                val distance = ticks * (if (side == Side.BUY) 25L else -25L)
                assertEquals(contracts * 100L, result.lotsHundredths)
                assertEquals(entry - distance, result.stopLoss)
                assertEquals(entry + 2 * distance, result.takeProfit)
            }
        assertEquals(756, total)
        println("Ticket matrix: checked=$total blocked=$blocked priced=${total - blocked}")
    }
}
