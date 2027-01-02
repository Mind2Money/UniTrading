package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

internal fun quotaRow(text: String) = Json.parseToJsonElement(text).jsonObject

/** Count actual calls at the mock wire, including the risk reads and both authorized sockets. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class QuotaWire(val clock: TestScope, val denied: Boolean = false, val accounts: Int = 1,
    products: List<Pair<String, String>> = listOf("MES" to "5", "NQ" to "20"),
    store: FundedNextStore? = null, val me: (suspend () -> JsonObject)? = null) : TradovateWire {
    var allowMockTrade = false
    var fake = MockTradovateWire()
    val paths = mutableListOf<String>()
    var limits = (0 until accounts).map { i ->
        quotaRow("""{"id":${90+i},"accountId":${100+i},"active":true,"totalBy":"Overall","longLimit":${5+i},"shortLimit":${5+i}}""")
    }
    var denyChildren = false
    var parameters = emptyList<JsonObject>()
    fun shared(limit: Int = 5, cap: Int = limit, hard: Boolean = true) {
        limits = listOf(quotaRow("""{"id":90,"accountId":100,"active":true,"totalBy":"Overall","fungibleExposedLimit":$limit}"""))
        parameters = listOf(quotaRow("""{"id":91,"userAccountPositionLimitId":90,"hardLimit":$hard,"fungibleMaxOpeningOrderQty":$cap}"""))
    }
    val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-capacity-test-token",
        null,42,"test",4102444800000),this,CoroutineScope(clock.backgroundScope.coroutineContext +
        SupervisorJob(clock.backgroundScope.coroutineContext.job)),now = { 1798589000000 + clock.currentTime },
            budgets = TradovateRequestBudgets(clock.testScheduler.timeSource), fundedNextStore = store)
    val account get() = broker.openSession("100")
    val checks get() = account.quantityChecks!!
    val input = OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,100)
    val sends get() = paths.count { it == "order/dryrun" }
    init {
        val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q,clock.testScheduler.timeSource)
        fake.snapshot = JsonObject(fake.snapshot + mapOf(
            "accounts" to JsonArray(fake.snapshot.array("accounts").take(accounts)),
            "contracts" to JsonArray(products.mapIndexed { i,p ->
                quotaRow("""{"id":${200+i},"name":"${p.first}Z6","contractMaturityId":${300+i}}""") }),
            "contractMaturities" to JsonArray(products.indices.map { i ->
                quotaRow("""{"id":${300+i},"productId":${400+i},"expirationMonth":202612}""") }),
            "products" to JsonArray(products.mapIndexed { i,p ->
                quotaRow("""{"id":${400+i},"name":"${p.first}","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":${p.second}}""") })))
        fake.explicitRiskRefusal = denied
        fake.capacityCheck = { b ->
            val n = b.getValue("orders").jsonArray.single().jsonObject.long("orderQty")!!
            quotaRow("""{"rejectReason":"${if (n<=7) "Success" else "MaxPosLimitReached"}"}""")
        }
    }
    override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
        paths += path.substringBefore('?')
        if (path == "auth/me") return checkNotNull(me).invoke()
        if (!denied && path.startsWith(LIMITS)) return JsonArray(limits)
        if (denyChildren && path.startsWith(PARAMETERS)) throw checkNotNull(riskFailure(403,
            quotaRow("""{"errorText":"Permission denied: $PARAMETERS"}"""),path))
        if (!denied && path.startsWith(PARAMETERS)) return JsonArray(parameters)
        check(!path.startsWith("order/") || path == "order/dryrun" || allowMockTrade && path in setOf(
            "order/placeorder", "order/liquidateposition", "order/cancelorder", "order/modifyorder"))
        return fake.request(hosts,token,method,path,body)
    }
    private var beats = 0
    override suspend fun socket(url: String): TradovateWireSocket {
        val socket = fake.socket(url)
        return object : TradovateWireSocket by socket {
            override suspend fun send(text: String) {
                if (text == "[]") beats++
                socket.send(text)
            }
        }
    }
    override fun close() = fake.close()
    fun tick(ms: Long = 0) { clock.advanceTimeBy(ms); clock.runCurrent() }
    suspend fun load() {
        broker.connect()
        tick(800)
        assertTrue(broker.market.value.tradingReady)
        checks.reference(input).first()
        tick(300)
    }
    suspend fun push(type: String, row: String) { fake.account.entity(type,quotaRow(row)); tick() }
    fun counts() = listOf(sends,paths.size,fake.account.sent.size + fake.market.sent.size)
    fun log(key: String, initial: List<Int>) {
        val end = counts()
        println("QUOTA $key dryrun/rest/ws=${end.zip(initial) { a,b -> a-b }} total=$end cumulativeHeartbeats=$beats")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class QuotaTrafficTest {
    @Test fun mountedTicketInputsAndPushes() = runTest { traffic(false) }

    @Test fun weightedRiskInputsAndPushes() = runTest { traffic(true) }

    private suspend fun TestScope.traffic(weighted: Boolean) {
        with(QuotaWire(this)) {
            if (weighted) shared()
            println("QUOTA weighted=$weighted")
            try {
                load()
                log("connect",listOf(0,0,0))
                assertEquals(50L,checks.reference(input).first().remainingNative)
                if (weighted) assertContains(checks.reference(input).first().message,"账户共享额度")
                suspend fun observe(o: OrderRequest) {
                    val ref = checks.reference(o).first()
                    assertTrue(ref.status !in setOf("METADATA","LOADING","UNAVAILABLE"),ref.toString())
                    if (ref.explicitDenial) checks.firstDeniedCheck(o,700)
                }
                for (kind in listOf("symbols","sides","positions","orders")) {
                    val start = counts()
                    if (kind == "orders") push("orderVersion","""{"id":888,"orderId":777,"orderType":"Limit","orderQty":1,"price":5000}""")
                    repeat(1000) { i ->
                        val even = i % 2 == 0
                        when (kind) {
                            "positions" -> push("position","""{"id":901,"contractId":200,"netPos":${1+i%2},"accountId":100,"netPrice":5500}""")
                            "orders" -> push("order","""{"id":777,"contractId":200,"accountId":100,"action":"Buy","ordStatus":"${if (even) "Working" else "Canceled"}"}""")
                        }
                        observe(when {
                            kind == "symbols" && even -> input.copy(symbol="NQZ6")
                            kind == "sides" && even -> input.copy(side=Side.SELL)
                            else -> input
                        })
                    }
                    tick(2400)
                    log(kind,start)
                    assertEquals(0,sends)
                    assertEquals(listOf(0,if (kind == "positions") 1 else 0,0), counts().zip(start) { a,b -> a-b })
                    if (kind == "positions") assertEquals(200L, account.state.value.positions.single().lotsHundredths)
                    if (kind == "orders") assertTrue(account.state.value.orders.isEmpty())
                }
            } finally { broker.disconnect() }
        }
    }

    @Test fun deniedTwoWindowsAndBothDirections() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                val start = counts()
                repeat(1000) { i ->
                    val o = input.copy(side=if (i%2==0) Side.BUY else Side.SELL)
                    val window = if (i%2==0) checks else broker.openSession("100").quantityChecks!!
                    if (window.reference(o).first().explicitDenial) window.firstDeniedCheck(o,700)
                }
                log("denied",start)
                assertEquals(2,sends)
                val next = counts()
                repeat(1000) { n ->
                    val order = if (n%2==0) input.copy(symbol="NQZ6") else input
                    if (checks.reference(order).first().explicitDenial) checks.firstDeniedCheck(order,700)
                }
                log("deniedSymbols",next)
                assertEquals(2,sends)
            } finally { broker.disconnect() }
        }
    }
}
