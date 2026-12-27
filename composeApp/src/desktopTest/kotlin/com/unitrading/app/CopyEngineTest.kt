package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.*

private fun instrument(name: String, decimals: Int, tick: Long, value: Long) = Instrument(
    name, name, "期货", decimals, tick, value, minLotsHundredths = 100, lotStepHundredths = 100,
    futures = FuturesContractSpec(name.dropLast(2), "CME", value / 250000.0)
)

private val tdv = instrument("NQH7", 6, 250000L, 5000000L)
private val rith = instrument("MNQH27", 2, 25L, 500000L)
private val from = CopyAccount("tdv", "a")
private val to = CopyAccount("rith", "b")
private val same = CopyFollower(to, rith.symbol, maxContracts = 100)
private val config = CopyGroup(name = "Sim", master = from, symbol = tdv.symbol, followers = listOf(same))

private class Sandbox(val key: CopyAccount, val spec: Instrument, env: BrokerEnvironment) : BrokerPlugin, AccountSession {
    override val descriptor = BrokerDescriptor(key.broker, key.broker, "", environment = env)
    override val capabilities = BrokerCapabilities(hedging = false)
    override val account = AccountInfo(key.account, key.account)
    override val instruments = listOf(spec)
    override val accounts = listOf(account)
    override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
    val price = spec.tickSize * 40000
    override val market = MutableStateFlow(MarketSnapshot(mapOf(spec.symbol to Quote(price, price, 100))))
    override val state = MutableStateFlow(AccountSnapshot(key.account, 100000000000))
    val endpoint = CopyEndpoint(this, this, spec, Mutex()) { true }
    var capacity: Long? = 10000L
    var result: TradeResult? = null
    var onCheck: () -> Unit = {}
    val sent = mutableListOf<OrderRequest>()
    val net get() = endpoint.frame().net
    override fun openSession(accountId: String) = this
    override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
    override fun preview(request: OrderRequest) = OrderPreview(request.entryPrice ?: price)
    override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(entryPrice)
    override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity {
        onCheck()
        return OrderCapacity(capacity)
    }
    fun fill(netAfter: Long, id: String = "manual", sl: Long? = null) {
        val previous = state.value
        val amount = netAfter - net
        val side = if (netAfter > 0) Side.BUY else Side.SELL
        val pos = Position("p", spec.symbol, side, abs(netAfter), price, 0,
            sl ?: price - side.direction * spec.tickSize * 20, marginMicros = 0, stopLossOrderId = "sl")
        val leg = PendingOrder("sl", OrderRequest(spec.symbol, if (side == Side.BUY) Side.SELL else Side.BUY,
            OrderKind.STOP, abs(netAfter), pos.stopLoss), 0, role = OrderRole.STOP_LOSS, positionId = pos.id)
        val fill = Execution("fill${previous.executions.size}", spec.symbol,
            if (amount > 0) Side.BUY else Side.SELL, abs(amount), price, 1, id)
        state.value = previous.copy(positions = listOfNotNull(pos.takeUnless { netAfter == 0L }),
            executions = previous.executions + fill, orders = previous.orders.filterNot { it.id == id || it.isProtection } +
                listOfNotNull(leg.takeUnless { netAfter == 0L }))
    }
    fun rest(entry: Long, qty: Long = 100L) {
        val req = OrderRequest(spec.symbol, Side.BUY, OrderKind.LIMIT, qty, entry, entry - 20 * spec.tickSize)
        state.value = state.value.copy(orders = listOf(PendingOrder("entry", req, 0)))
    }
    override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
        assertSame(CopyOrderOrigin, currentCoroutineContext()[CopyOrderOrigin.Key])
        assertTrue(currentCoroutineContext()[CopyWriteFence]!!.allowsSend())
        sent += request
        result?.let { return it }
        val id = "copy-${sent.size}"
        if (request.kind == OrderKind.MARKET) fill(net + request.side.direction * request.lotsHundredths, id, request.stopLoss)
        else state.value = state.value.copy(orders = listOf(PendingOrder(id, request, 0)))
        return TradeResult(true, "ok", id)
    }
    override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long): TradeResult {
        val o = state.value.orders.single()
        state.value = state.value.copy(orders = listOf(o.copy(request = o.request.copy(entryPrice = entryPrice))))
        return TradeResult(true,"")
    }
    override suspend fun modifyOrderProtection(requestId: String, orderId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val o = state.value.orders.single()
        state.value = state.value.copy(orders = listOf(o.copy(request = o.request.copy(stopLoss = stopLoss, takeProfit = takeProfit))))
        return TradeResult(true,"")
    }
    override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
        fill(0, "liquidate")
        return TradeResult(true, "")
    }
    override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult {
        state.value = state.value.copy(orders = state.value.orders.filterNot { it.id == orderId })
        return TradeResult(true, "")
    }
    override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val p = state.value.positions.single().copy(stopLoss = stopLoss, takeProfit = takeProfit)
        state.value = state.value.copy(positions = listOf(p))
        return TradeResult(true, "")
    }
}

class CopyEngineTest {
    private val a = Sandbox(from, tdv, BrokerEnvironment.REMOTE_DEMO)
    private val b = Sandbox(to, rith, BrokerEnvironment.RITHMIC_PAPER)
    private fun link(mode: CopyMode = CopyMode.FILL, rule: CopyFollower = same, follower: Sandbox = b) =
        CopyLink(a.endpoint, follower.endpoint, CopyPlan(tdv, rith, rule), mode, a.endpoint.frame(),
            follower.endpoint.frame(), { true }, {}, {})

    @Test fun contractsAndPricePrecision() {
        val plan = CopyPlan(tdv, rith, same.copy(size = CopySize.CONTRACT))
        assertEquals(1000000L, plan.price(10000000000L))
        assertEquals(-2000L, plan.target(-200, null, null))
        assertEquals(100L, CopyPlan(rith, tdv, same.copy(symbol = tdv.symbol, size = CopySize.CONTRACT)).target(1500, null, null))
        assertFails { plan.price(10000000001L) }
        for (bad in listOf("MNQM27","MNQH28","MESH27","@MNQ"))
            assertFails { CopyPlan(tdv, rith.copy(symbol = bad), same.copy(symbol = bad)) }
        assertFails { CopyPlan(tdv, rith.copy(tickValueMicrosPerLot = 1), same) }
    }

    @Test fun riskSizingAndProtection() {
        val risk = CopyPlan(tdv, rith, same.copy(size = CopySize.RISK, value = 100.0))
        assertEquals(1000L, risk.target(100, a.price, a.price - 20 * tdv.tickSize))
        assertFails { risk.target(100, a.price, null) }
        assertEquals(999525L, risk.protection(Side.BUY, a.price, a.price - 20 * tdv.tickSize, null, 1000025L).first)
        val price = CopyPlan(tdv, rith, same.copy(protection = CopyProtection.PRICE))
        assertEquals(999500L, price.protection(Side.BUY, a.price, a.price - 20 * tdv.tickSize, null, 1000025L).first)
        val independent = CopyPlan(tdv, rith, same.copy(protection = CopyProtection.INDEPENDENT, stopTicks = 10, targetTicks = 30))
        assertEquals(1000250L to 999250L, independent.protection(Side.SELL, a.price, null, null, b.price))
        assertEquals(-300L, CopyPlan(tdv, rith, same.copy(size = CopySize.FIXED, value = 3.0)).target(-1900, null, null))
    }

    @Test fun noCyclesOrDuplicateBindings() {
        config.validate(emptyList())
        assertFails { config.copy(master = to).validate(emptyList()) }
        assertFails { config.copy(followers = listOf(same,same)).validate(emptyList()) }
        assertFails { config.copy(id = "other").validate(listOf(config)) }
        assertFails { config.copy(followers = listOf(same.copy(value = Double.NaN))).validate(emptyList()) }
        assertFails { link(follower = Sandbox(to, rith, BrokerEnvironment.RITHMIC_LIVE)) }
        a.fill(100)
        assertFails { link() }
    }

    @Test fun fillRoundTripNoDuplicateOrReverse() = runBlocking {
        val engine = link(rule = same.copy(size = CopySize.RATIO, value = 0.5))
        for ((size, expected) in listOf(100L to 0L, 200L to 100L, 400L to 200L, 300L to 100L, 0L to 0L,
            -200L to -100L, 200L to 100L, 0L to 0L)) {
            a.fill(size)
            repeat(5) { engine.step() }
            assertEquals(expected, b.net)
        }
        assertEquals(5, b.sent.size)
    }

    @Test fun changedMasterDuringCapacityCheck() = runBlocking {
        val engine = link()
        a.fill(100)
        b.onCheck = { a.fill(0) }
        repeat(3) { engine.step() }
        assertTrue(b.sent.isEmpty())
    }

    @Test fun uncertainResultStopsWorker() = runBlocking {
        val engine = link()
        b.result = TradeResult(false, "", outcome = CommandOutcome.UNKNOWN)
        a.fill(100)
        assertFails { engine.step() }
        assertEquals(1, b.sent.size)
    }

    @Test fun limitsAndUnconfirmedNet() = runBlocking {
        val engine = link()
        a.fill(100)
        val ready = a.state.value
        a.state.value = ready.copy(executions = emptyList())
        engine.step()
        assertTrue(b.sent.isEmpty())
        a.state.value = ready
        b.capacity = null
        assertFails { engine.step() }
        b.capacity = 0
        assertFails { engine.step() }
        a.fill(10100)
        assertFails { engine.step() }
        assertTrue(b.sent.isEmpty())
    }

    @Test fun stopOrManualExitNeverReopens() = runBlocking {
        val engine = link()
        a.fill(100)
        engine.step()
        engine.step()
        val change = a.state.value.positions.single().copy(stopLoss = a.price - 4 * tdv.tickSize)
        a.state.value = a.state.value.copy(positions = listOf(change))
        engine.step()
        assertEquals(b.price - 100, b.state.value.positions.single().stopLoss)
        b.fill(0, "protect")
        assertFails { engine.step() }
        assertEquals(1, b.sent.size)
    }

    @Test fun orderMoveResizeCancel() = runBlocking {
        val engine = link(CopyMode.ORDER)
        a.rest(a.price - tdv.tickSize)
        repeat(3) { engine.step() }
        assertEquals(1, b.sent.size)
        a.rest(a.price - 2 * tdv.tickSize)
        repeat(4) { engine.step() }
        assertEquals(b.price - 2 * rith.tickSize, b.state.value.orders.single().request.entryPrice)
        a.rest(a.price - 2 * tdv.tickSize, 300)
        repeat(3) { engine.step() }
        assertEquals(300L, b.state.value.orders.single().request.lotsHundredths)
        a.state.value = a.state.value.copy(orders = emptyList())
        repeat(2) { engine.step() }
        assertTrue(b.state.value.orders.isEmpty())
        assertEquals(2, b.sent.size)
    }

    @Test fun restingPartialThenCancelOnlyCopiesDifference() = runBlocking {
        val engine = link(CopyMode.ORDER)
        a.rest(a.price - tdv.tickSize, 300)
        engine.step()
        val order = b.state.value.orders.single()
        b.fill(100, order.id)
        b.state.value = b.state.value.copy(orders = b.state.value.orders + order.copy(filledLotsHundredths = 100))
        a.fill(300, "entry")
        repeat(4) { engine.step() }
        assertEquals(listOf(300L,200L), b.sent.map { it.lotsHundredths })
        assertEquals(300L, b.net)
    }

    @Test fun burstLedgerOneHundredThousandAndRevision() {
        val baseline = Execution("old", "ES", Side.BUY, 100, 100, 1, "a")
        val ledger = CopyLedger(listOf(baseline))
        repeat(1000) { batch ->
            val events = List(100) { i -> baseline.copy(id = "$batch-$i", side = if (i % 2 == 0) Side.SELL else Side.BUY) }
            ledger.observe(events.reversed()) { true }
            ledger.observe(events) { false }
            assertEquals(0L, ledger.net)
        }
        assertFails { ledger.observe(listOf(baseline.copy(price=99))) { true } }
    }

    @Test fun controllerDisconnectRestartAndIsolation() = runBlocking {
        val deny = Sandbox(CopyAccount("other", "c"), rith, BrokerEnvironment.RITHMIC_PAPER).also { it.capacity = 0 }
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(a,b,deny))
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(runtime, store, lock)
        val g = config.copy(followers = listOf(same, same.copy(account = deny.key)))
        try {
            withTimeout(8000) {
                ctrl.state.first { it.accounts.size == 3 }
                ctrl.save(g)
                ctrl.state.first { g in it.groups }
                ctrl.start(g.id)
                ctrl.state.first { g.id in it.active }
                a.fill(100)
                b.state.first { it.positions.isNotEmpty() }
                ctrl.state.first { it.status[deny.key]?.startsWith("暂停") == true }
                assertTrue(deny.sent.isEmpty())
                assertTrue(g.id in ctrl.state.value.active)
                a.market.value = MarketSnapshot(connected = false)
                ctrl.state.first { it.active.isEmpty() }
                assertEquals(1, b.sent.size)
            }
        } finally { ctrl.close() }
        val next = CopyController(runtime, store, lock)
        try {
            val restored = withTimeout(5000) { next.state.first { it.groups.isNotEmpty() } }
            assertEquals(g, restored.groups.single())
            assertTrue(restored.active.isEmpty())
            assertTrue(restored.logs.isNotEmpty())
        } finally { next.close(); Files.deleteIfExists(lock) }
    }

    @Test fun rithmicToTradovateAndPartialSnapshots() = runBlocking {
        val back = same.copy(account = from, symbol = tdv.symbol, size = CopySize.CONTRACT)
        val engine = CopyLink(b.endpoint, a.endpoint, CopyPlan(rith, tdv, back), CopyMode.FILL, b.endpoint.frame(),
            a.endpoint.frame(), { true }, {}, {})
        b.fill(-2000)
        a.state.value = a.state.value.copy(holdingsComplete = false)
        engine.step()
        assertTrue(a.sent.isEmpty())
        a.state.value = a.state.value.copy(holdingsComplete = true)
        repeat(3) { engine.step() }
        assertEquals(-200L, a.net)
        assertEquals(a.price + 20 * tdv.tickSize, a.sent.single().stopLoss)
        b.fill(0)
        engine.step()
        assertEquals(0L, a.net)
    }

    @Test fun noGrowthUntilCorrectStopIsConfirmed() = runBlocking {
        val engine = link()
        a.fill(100)
        engine.step()
        val actual = b.state.value
        b.state.value = actual.copy(orders = emptyList())
        a.fill(200)
        engine.step()
        assertEquals(100L, b.net)
        b.state.value = actual
        engine.step()
        assertEquals(200L, b.net)
    }

    @Test fun riskDoesNotWidenAfterStopEdit() = runBlocking {
        val engine = link(rule = same.copy(size = CopySize.RISK, value = 10.0))
        a.fill(100)
        repeat(2) { engine.step() }
        val p = a.state.value.positions.single().copy(stopLoss = a.price - tdv.tickSize * 40)
        a.state.value = a.state.value.copy(positions = listOf(p))
        assertFails { engine.step() }
        assertEquals(b.price - rith.tickSize * 20, b.state.value.positions.single().stopLoss)
    }

    @Test fun pauseAndFlattenAreSeparateActions() = runBlocking {
        val store = MemorySnapshotStore()
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a,b)), store, lock)
        try {
            withTimeout(12000) {
                ctrl.state.first { it.accounts.size == 2 }
                ctrl.save(config)
                ctrl.state.first { config in it.groups }
                ctrl.start(config.id)
                ctrl.state.first { config.id in it.active }
                a.fill(100)
                b.state.first { it.positions.isNotEmpty() }
                ctrl.pause(config.id)
                ctrl.state.first { it.active.isEmpty() }
                assertEquals(100L,b.net)
                ctrl.flatten(config.id,false)
                b.state.first { it.positions.isEmpty() }
                assertEquals(100L,a.net)
                ctrl.flatten(config.id,true)
                a.state.first { it.positions.isEmpty() }
                assertEquals(0L,a.net)
            }
        } finally { ctrl.close(); Files.deleteIfExists(lock) }
    }
}
