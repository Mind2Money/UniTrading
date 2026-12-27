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
    override var instruments = listOf(spec)
    val queries = mutableListOf<String>()
    override suspend fun searchInstruments(query: String) {
        queries.add(query)
        if (spec.symbol.startsWith(query)) instruments = listOf(spec)
    }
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
        else state.value = state.value.copy(orders = state.value.orders + PendingOrder(id, request, 0))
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

    @Test fun matchingRequiresUniqueMonthAndCompatibleProduct() {
        val full = tdv.copy(symbol = "NQH2027")
        val other = tdv.copy(symbol = "NQM27")
        val choices = listOf(full, rith, other, tdv.copy(symbol = "@NQ", isContinuous = true))
        assertEquals(full, CopyMatch(tdv, COPY_AUTO).resolve(choices))
        assertEquals(rith, CopyMatch(tdv, COPY_MICRO).resolve(choices))
        assertEquals(full, CopyMatch(rith, COPY_STANDARD).resolve(choices))
        assertNull(CopyMatch(tdv, COPY_AUTO).resolve(listOf(other, rith)))
        val nextDecade = tdv.copy(symbol = "NQH" + (java.time.Year.now().value + 12))
        val oneDigit = tdv.copy(symbol = "NQH" + nextDecade.symbol.last())
        assertNull(CopyMatch(oneDigit, COPY_AUTO).resolve(listOf(nextDecade)))
        assertFails { CopyMatch(tdv, COPY_AUTO).resolve(choices + tdv) }
        assertFails { CopyMatch(tdv.copy(symbol = "ZNH7"), COPY_MICRO) }
        assertFails { CopyMatch(tdv.copy(symbol = "@NQ", isContinuous = true), COPY_AUTO) }
        assertFails { config.copy(symbol = COPY_AUTO).validate(emptyList()) }
        assertFails { config.copy(followers = listOf(CopyFollower(to))).validate(emptyList()) }
    }

    private suspend fun exerciseAuto(
        dest: Sandbox = b,
        group: CopyGroup = config.copy(symbol = COPY_AUTO, followers = listOf(CopyFollower(dest.key, COPY_MICRO))),
        block: suspend (CopyController, TradingRuntime, CopyGroup) -> Unit
    ) {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(a, dest))
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(runtime, store, lock)
        try {
            withTimeout(10000) {
                ctrl.state.first { it.accounts.size == 2 }
                ctrl.save(group)
                ctrl.state.first { group in it.groups }
                block(ctrl, runtime, group)
            }
        } finally { ctrl.close(); Files.deleteIfExists(lock) }
    }

    @Test fun autoUsesFirstFillNotPreviousTradesAndKeepsPauseScoped() = runBlocking {
        a.fill(100)
        a.fill(0)
        exerciseAuto { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            assertTrue(ctrl.state.value.bound.isEmpty())
            a.fill(-200)
            b.state.first { it.positions.isNotEmpty() }
            assertEquals(-200L, b.net)
            assertEquals(listOf(rith.symbol), b.sent.map { it.symbol })
            assertEquals(setOf(tdv.symbol), ctrl.state.value.bound[from])
            assertEquals(setOf(rith.symbol), ctrl.state.value.bound[to])
            assertTrue(ctrl.state.value.logs.any { "NQH7 → b MNQH27" in it })
            ctrl.pause(g.id)
            ctrl.state.first { it.active.isEmpty() }
            val other = b.state.value.positions.single().copy(id = "other", symbol = "ESH7")
            // An unrelated symbol was never included in the review.
            b.state.value = b.state.value.copy(positions = b.state.value.positions + other)
            ctrl.checkGroup(g.id)
            ctrl.state.first { "净仓" in it.message }
            assertFalse("ESH7" in ctrl.state.value.message)
            assertEquals(-200L, b.net)
        }
    }

    @Test fun autoFindsMissingSameProductAfterOrderAndCancelsWithoutReentry() = runBlocking {
        val other = Sandbox(to, tdv.copy(symbol = "NQH27"), BrokerEnvironment.RITHMIC_PAPER)
        other.instruments = emptyList()
        val group = config.copy(symbol = COPY_AUTO, mode = CopyMode.ORDER, followers = listOf(CopyFollower(to)))
        exerciseAuto(other, group) { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            assertTrue(other.queries.isEmpty())
            a.rest(a.price - tdv.tickSize)
            other.state.first { it.orders.isNotEmpty() }
            assertEquals(listOf("NQH"), other.queries)
            assertEquals("NQH27", other.sent.single().symbol)
            a.state.value = a.state.value.copy(orders = emptyList())
            other.state.first { it.orders.isEmpty() }
            assertTrue(other.state.value.positions.isEmpty())
        }
    }

    @Test fun automaticOrdersKeepSeparateLedgersAcrossContracts() = runBlocking {
        val other = tdv.copy(symbol = "ESH7")
        val micro = rith.copy(symbol = "MESH27")
        a.instruments += other
        b.instruments += micro
        b.market.value = b.market.value.copy(quotes = b.market.value.quotes + (micro.symbol to Quote(b.price, b.price, 100)))
        val g = config.copy(symbol = COPY_AUTO, mode = CopyMode.ORDER, followers = listOf(CopyFollower(to, COPY_MICRO)))
        exerciseAuto(b, g) { ctrl, _, _ ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.rest(a.price - tdv.tickSize)
            val first = a.state.value.orders.single()
            val second = first.copy(id = "another", request = first.request.copy(symbol = other.symbol))
            a.state.value = a.state.value.copy(orders = listOf(first, second))
            b.state.first { it.orders.size == 2 }
            assertEquals(setOf("MNQH27", "MESH27"), b.sent.map { it.symbol }.toSet())
            a.state.value = a.state.value.copy(orders = listOf(second))
            val remaining = b.state.first { it.orders.size == 1 }
            assertEquals("MESH27", remaining.orders.single().request.symbol)
            a.state.value = a.state.value.copy(orders = emptyList())
            b.state.first { it.orders.isEmpty() }
            assertEquals(2, b.sent.size)
        }
    }

    @Test fun autoDoesNotFollowAnEntryClosedWhileLoadingQuotes() = runBlocking {
        val market = b.market.value
        b.market.value = market.copy(quotes = emptyMap())
        exerciseAuto { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.fill(100)
            ctrl.state.first { it.status[to]?.contains("报价") == true }
            a.fill(0)
            b.market.value = market
            ctrl.state.first { it.status[to]?.contains("同步 · 空仓") == true }
            assertTrue(b.sent.isEmpty())
        }
    }

    @Test fun autoRejectsAlreadyOpenAccount() = runBlocking {
        b.fill(100)
        exerciseAuto { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { "空仓" in it.message }
            assertTrue(ctrl.state.value.active.isEmpty())
            assertTrue(b.sent.isEmpty())
        }
    }

    @Test fun autoRefusesWrongProductAndNeverRetries() = runBlocking {
        val g = config.copy(symbol = COPY_AUTO, followers = listOf(CopyFollower(to)))
        exerciseAuto(b, g) { ctrl, _, _ ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.fill(100)
            ctrl.state.first { it.status[to]?.startsWith("暂停") == true }
            a.fill(200)
            delay(200)
            assertEquals(1, b.queries.size)
            assertTrue(b.sent.isEmpty())
            assertTrue(ctrl.state.value.bound.isEmpty())
        }
    }

    @Test fun autoEnforcesExistingFollowerAccountLimit() = runBlocking {
        exerciseAuto { ctrl, runtime, g ->
            assertNull(runtime.accountRisk.configureOrders(b, to.account, AccountOrderLimits(maxLots = 100)))
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.fill(200)
            val blocked = ctrl.state.first { it.status[to]?.startsWith("暂停") == true && it.logs.first().contains("暂停") }
            assertTrue(blocked.logs.any { "最大持仓" in it }, blocked.logs.toString())
            assertTrue(b.sent.isEmpty())
            assertEquals(200L, a.net)
        }
    }

    @Test fun autoAliasesAndConfirmedBalancesAreLocal() = runBlocking {
        exerciseAuto { ctrl, runtime, _ ->
            assertTrue(runtime.accountAliases.setLogin(from.broker, "期货模拟"))
            assertTrue(runtime.accountAliases.setAccount(from.broker, from.account, "主账户甲"))
            assertTrue(runtime.accountAliases.setAccount(to.broker, to.account, "测试乙"))
            assertNull(runtime.accountRisk.configureCooldown(b, to.account, 10, false))
            b.state.value = b.state.value.copy(balanceConfirmed = false)
            val rows = ctrl.state.first { v -> v.accounts.any { it.alias == "测试乙" && it.balanceMicros == null } }.accounts
            val src = rows.single { it.account == from }
            assertEquals("期货模拟 · 主账户甲 (a)", src.label)
            assertEquals(100000000000L, src.balanceMicros)
            val dst = rows.single { it.account == to }
            assertTrue("冷静" in dst.risk)
            assertFalse(dst.conflict)
            assertTrue(a.queries.isEmpty() && b.queries.isEmpty())
        }
    }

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
