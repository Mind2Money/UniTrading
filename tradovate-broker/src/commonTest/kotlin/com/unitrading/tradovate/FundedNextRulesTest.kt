package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.serialization.json.*
import kotlin.test.*

class FundedNextRulesTest {
    private val book = EntityBook()
    private val specs = mutableMapOf<Long, Instrument>()
    private val owner = RuleOwner(TradovateEnvironment.DEMO,"test",42,100)
    private var account = AccountSnapshot("100",0)
    private var config = RiskConfiguration(owner,1,RuleState.DENIED,0)
    private var learned = mapOf("MINI" to 5L,"MICRO" to 50L)

    private fun row(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun instrument(id: Long, root: String, delivery: String = "Z6", product: Long = id) {
        val point = formatFixed(quotaProducts.getValue(root).pointMicros,6)
        val p = row("""{"id":$product,"name":"$root","productType":"Futures","currencyId":1,"tickSize":0.25,"valuePerPoint":$point}""")
        val m = row("""{"id":$id,"productId":$product}""")
        val c = row("""{"id":$id,"name":"$root$delivery","contractMaturityId":$id}""")
        book.apply("currency",row("""{"id":1,"name":"USD"}"""))
        book.apply("product",p)
        book.apply("contractMaturity",m)
        book.apply("contract",c)
        specs[id] = requireNotNull(mapInstrument(c,m,p,"USD"))
    }
    private fun position(id: Long, qty: Long) {
        book.apply("position",row("""{"id":$id,"accountId":100,"contractId":$id,"netPos":$qty}"""))
        account = account.copy(positions=account.positions + Position("100:$id",specs.getValue(id).symbol,
            if (qty > 0) Side.BUY else Side.SELL,kotlin.math.abs(qty)*100,1,0,marginMicros=0))
    }
    private fun order(id: Long, side: Side = Side.BUY) = OrderRequest(specs.getValue(id).symbol,side,OrderKind.MARKET,100)
    private fun room(id: Long, product: Long = id, input: OrderRequest = order(id), reserved: Map<Long,Long> = emptyMap()) =
        FundedNextRules.room(config,id,product,input,account,book,specs,learned,reserved)

    private fun constraints(limit: String, parameter: String? = null) {
        val rules = parsePositionRules(Json.parseToJsonElement("""[{"id":10,"accountId":100,"active":true,$limit}]"""),setOf(100L))
        val read = if (parameter == null) ParameterRead(RuleState.EMPTY,1) else
            ParameterRead(RuleState.AVAILABLE,1,parseRiskParameters(Json.parseToJsonElement(
                """[{"id":11,"userAccountPositionLimitId":10,$parameter}]"""),10))
        config = config.copy(state=RuleState.AVAILABLE,rules=rules.getValue(100),parameters=mapOf(10L to read))
    }

    @Test fun eligibilityIsAnAllowlistAndOneSizeNeverSeedsAnother() {
        for (code in listOf("ES","NQ","RTY","YM","QM","QG")) assertEquals("MINI",FundedNextRules.group(code))
        for (code in listOf("MES","MNQ","M2K","MYM")) assertEquals("MICRO",FundedNextRules.group(code))
        for (code in listOf("SIL","MCL","MGC","M6A","CL","GC")) assertEquals(code,FundedNextRules.group(code))
        for (code in listOf("NNQ","NES","N2K","NDOW","BTC","MFAKE","NQZ6","MNQ!")) assertNull(FundedNextRules.group(code))
        instrument(1,"MNQ")
        instrument(2,"NQ")
        instrument(3,"MCL")
        instrument(4,"NNQ")
        learned = mapOf("MICRO" to 30L,"NNQ" to 300L)
        assertEquals(30L,room(1))
        assertNull(room(2))
        assertNull(room(3))
        assertNull(room(4))
    }

    @Test fun continuousAndLaterDeliveriesShareOnlyVerifiedRoots() {
        instrument(1,"MNQ")
        instrument(2,"MNQ","H7",1)
        instrument(3,"MES")
        assertEquals("MICRO",FundedNextRules.groupFor(2,book,specs))
        assertEquals(50L,room(2,1,order(2).copy(sourceSymbol="MNQ!")))
        assertEquals(50L,room(3))
        assertNull(room(2,2))
        assertNull(room(2,1,order(1)))
        learned = mapOf("MNQ" to 17L)
        assertEquals(17L,room(2,1))
        assertNull(room(3))
        learned = learned + ("MICRO" to 30L)
        assertEquals(17L,room(1))
        assertEquals(30L,room(3))
        book.apply("product",row("""{"id":1,"valuePerPoint":20}"""))
        assertNull(FundedNextRules.groupFor(1,book,specs))
        assertNull(room(2,1))
    }

    @Test fun learningRequiresEntireAccountFlatAndCompleteIncludingRawRows() {
        instrument(1,"MGC")
        assertTrue(FundedNextRules.flat(100,account,book))
        assertFalse(FundedNextRules.flat(101,account,book))
        assertFalse(FundedNextRules.flat(100,account.copy(holdingsComplete=false),book))
        val empty = account
        position(1,1)
        assertFalse(FundedNextRules.flat(100,account,book))
        assertFalse(FundedNextRules.flat(100,empty,book))
        book.apply("position",row("""{"id":1,"netPos":0}"""))
        book.apply("order",row("""{"id":20,"accountId":100,"contractId":1,"ordStatus":"Working"}"""))
        assertFalse(FundedNextRules.flat(100,empty,book))
        assertFalse(FundedNextRules.flat(100,empty.copy(orders=listOf(PendingOrder("20",order(1),1))),book))
    }

    @Test fun mixedPositionsAndReservationsRoundDownAtTheEndAndNeverGuessRatios() {
        instrument(1,"NQ")
        instrument(2,"MES")
        instrument(3,"MYM")
        position(1,1)
        position(2,-3)
        learned = mapOf("MINI" to 5L,"MICRO" to 44L)
        assertEquals(3L,room(1))
        assertNull(room(2))
        assertEquals(31L,room(2,input=order(2,Side.SELL)))
        assertEquals(31L,room(3))
        assertEquals(12L,room(3,reserved=mapOf(1L to 1L,2L to 9L)))
        assertEquals(0L,room(1,reserved=mapOf(2L to 38L)))
        assertNull(room(1,reserved=mapOf(99L to 1L)))
        assertNull(room(1,reserved=mapOf(1L to -1L)))
    }

    @Test fun tighterObservedAccountPoolWinsButProductExceptionOnlyCountsOwnDeliveries() {
        instrument(1,"NQ")
        instrument(2,"MNQ")
        instrument(3,"MES")
        instrument(4,"MES","H7",3)
        position(1,1)
        position(2,3)
        position(3,2)
        learned = mapOf("MINI" to 3L,"MICRO" to 50L,"MES" to 8L)
        assertEquals(15L,room(2))
        assertEquals(6L,room(4,3))
        assertEquals(0L,room(4,3,reserved=mapOf(2L to 15L)))
        learned = mapOf("MINI" to 5L,"MICRO" to 30L)
        assertEquals(1L,room(1))
        learned = mapOf("MINI" to 5L,"MICRO" to 0L)
        assertNull(room(1))
    }

    @Test fun partialEntryAndProtectiveExitAreNotCountedTwice() {
        instrument(1,"MES")
        position(1,2)
        book.apply("order",row("""{"id":20,"accountId":100,"contractId":1,"ordStatus":"Working","action":"Buy","cumQty":2,"leavesQty":3}"""))
        book.apply("orderVersion",row("""{"id":30,"orderId":20,"orderQty":5}"""))
        book.apply("fill",row("""{"id":40,"orderId":20,"contractId":1,"qty":2}"""))
        book.apply("order",row("""{"id":21,"accountId":100,"contractId":1,"ordStatus":"Working","action":"Sell"}"""))
        book.apply("orderVersion",row("""{"id":31,"orderId":21,"orderQty":2}"""))
        account = account.copy(orders=listOf(
            PendingOrder("20",order(1).copy(lotsHundredths=500),0,30,filledLotsHundredths=200),
            PendingOrder("21",order(1,Side.SELL).copy(lotsHundredths=200),0,31,OrderRole.STOP_LOSS,"100:1")))
        assertEquals(45L,room(1))
        book.apply("order",row("""{"id":20,"ordStatus":"PendingCancel"}"""))
        assertNull(room(1))
    }

    @Test fun unverifiedMixedProductsAndIncompleteOrUnownedSnapshotsYieldUnknown() {
        instrument(1,"SIL")
        instrument(2,"SIL","H7",1)
        instrument(3,"MNQ")
        learned = learned + ("SIL" to 12L)
        position(1,3)
        assertEquals(9L,room(2,1))
        assertNull(room(3))
        assertNull(room(2,1,reserved=mapOf(3L to 1L)))
        assertNull(room(1,input=order(1,Side.SELL).copy(lotsHundredths=500)))
        account = account.copy(holdingsComplete=false)
        assertNull(room(1))
        account = account.copy(holdingsComplete=true,accountId="101")
        assertNull(room(1))
    }

    @Test fun contractProductAndOverallNativeCapsHaveDifferentScopes() {
        instrument(1,"MES")
        instrument(2,"MES","H7",1)
        instrument(3,"MNQ")
        position(1,2)
        position(2,3)
        position(3,4)
        constraints(""""totalBy":"Contract","longLimit":10,"contractId":1""")
        assertEquals(8L,room(1))
        assertEquals(41L,room(2,1))
        constraints(""""totalBy":"Product","productId":1,"exposedLimit":10""")
        assertEquals(5L,room(1))
        assertEquals(4L,room(2,1,reserved=mapOf(2L to 1L)))
        constraints(""""totalBy":"Overall","exposedLimit":10""")
        assertEquals(1L,room(1))
        assertEquals(0L,room(1,reserved=mapOf(3L to 1L)))
    }

    @Test fun singleOpeningCapIsNotReducedByHoldingsAndClosingCapIsIgnored() {
        instrument(1,"MNQ")
        position(1,7)
        constraints(""""totalBy":"Overall","fungibleExposedLimit":3""",
            """"hardLimit":true,"fungibleMaxOpeningOrderQty":2,"maxClosingOrderQty":1""")
        assertEquals(20L,room(1))
        assertEquals(18L,room(1,reserved=mapOf(1L to 5L)))
        constraints(""""totalBy":"Overall","exposedLimit":30""",""""maxOpeningOrderQty":8,"maxClosingOrderQty":1""")
        assertEquals(8L,room(1))
    }

    @Test fun ambiguousRiskRulesNeverFallThroughToTheLargerObservation() {
        instrument(1,"MES")
        constraints(""""totalBy":"Overall","fungibleExposedLimit":3""")
        assertNull(room(1))
        constraints(""""totalBy":"Product","riskTimePeriodId":10,"exposedLimit":3""")
        assertNull(room(1))
        constraints(""""totalBy":"Overall","contractGroupId":10,"exposedLimit":3""")
        assertNull(room(1))
        constraints(""""totalBy":"Contract","longLimit":3""")
        config = config.copy(parameters=emptyMap())
        assertNull(room(1))
        config = config.copy(state=RuleState.LOADING,rules=emptyList())
        assertNull(room(1))
        config = config.copy(state=RuleState.DENIED,historical=true)
        assertNull(room(1))
    }
}
