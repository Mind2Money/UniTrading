package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.*

// The production start path always requires an explicit reviewed selection.
internal fun CopyController.start(id: String) {
    val g = state.value.groups.single { it.id == id }
    val symbol = state.value.trialContracts[g.master.broker].orEmpty().firstOrNull()?.symbol ?: tdv.symbol
    start(id, CopyTrialSetup(symbol, g.members().associateWith { 1 }))
}

private fun instrument(name: String, decimals: Int, tick: Long, value: Long) = Instrument(
    name, name, "期货", decimals, tick, value, minLotsHundredths = 100, lotStepHundredths = 100,
    futures = FuturesContractSpec(name.trimEnd { it.isDigit() }.dropLast(1), "CME", value / 250000.0, LocalDate(2027, 3, 19))
)

internal val tdv = instrument("NQH7", 6, 250000L, 5000000L)
internal val rith = instrument("NQH27", 2, 25L, 5000000L)
private val micro = instrument("MNQH27", 2, 25L, 500000L)
private val from = CopyAccount("tdv", "a")
private val to = CopyAccount("rith", "b")
private val follower = CopyFollower(to, maxContracts = 100)
private val same = follower.copy(symbol = rith.symbol)
private val config = CopyGroup(name = "Sim", master = from, followers = listOf(follower))

internal class Sandbox(val key: CopyAccount, val spec: Instrument, env: BrokerEnvironment) : BrokerPlugin, AccountSession {
    override val descriptor = BrokerDescriptor(key.broker, key.broker, "", environment = env)
    override var capabilities = BrokerCapabilities(hedging = false)
    override val account = AccountInfo(key.account, key.account)
    override var instruments = listOf(spec)
    val queries = mutableListOf<String>()
    override suspend fun searchInstruments(query: String) {
        queries.add(query)
        if (spec.symbol.startsWith(query)) loadContract(spec.symbol)
        if (spec.symbol.startsWith("NQ") && ("M" + spec.symbol).startsWith(query)) loadContract("M" + spec.symbol)
    }
    override val accounts = listOf(account)
    override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
    val price = spec.tickSize * 40000
    override val market = MutableStateFlow(MarketSnapshot(mapOf(spec.symbol to Quote(price, price, 100))))
    override val state = MutableStateFlow(AccountSnapshot(key.account, 100000000000))
    fun loadContract(symbol: String) {
        val value = if (symbol.startsWith("MNQ")) 500000L else spec.tickValueMicrosPerLot
        if (instruments.none { it.symbol == symbol })
            instruments += instrument(symbol, spec.priceDecimals, spec.tickSize, value)
        market.value = market.value.copy(quotes = market.value.quotes + (symbol to Quote(price, price, 100)))
        catalog.value = BrokerCatalog(instruments, accounts)
    }
    init { if (spec.symbol.startsWith("NQ")) loadContract("M" + spec.symbol) }
    val endpoint = CopyEndpoint(this, this, spec, Mutex()) { true }
    val probes = mutableListOf<String>()
    var capacity: Long? = 10000L
    var result: TradeResult? = null
    var onCheck: suspend () -> Unit = {}
    var beforeSend: suspend () -> Unit = {}
    var onSend: ((OrderRequest, String) -> TradeResult)? = null
    val sent = mutableListOf<OrderRequest>()
    val net get() = endpoint.frame().net
    override fun openSession(accountId: String) = this
    override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
    override fun preview(request: OrderRequest) = OrderPreview(request.entryPrice ?: price)
    override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(entryPrice)
    override suspend fun orderCapacity(request: OrderRequest, lastKnown: Long?): OrderCapacity {
        probes += request.symbol
        onCheck()
        return OrderCapacity(capacity)
    }
    fun fill(netAfter: Long, id: String = "manual", sl: Long? = null, tp: Long? = null, symbol: String = spec.symbol, withStop: Boolean = true) {
        val previous = state.value
        val net = previous.positions.singleOrNull { it.symbol == symbol }?.net ?: 0L
        val amount = netAfter - net
        val side = if (netAfter > 0) Side.BUY else Side.SELL
        val suffix = if (symbol == spec.symbol) "" else "-$symbol"
        val pos = Position("p$suffix", symbol, side, abs(netAfter), price, 0,
            if (withStop) sl ?: price - side.direction * spec.tickSize * 20 else null, takeProfit = tp, marginMicros = 0,
            stopLossOrderId = "sl$suffix".takeIf { withStop }, takeProfitOrderId = tp?.let { "tp$suffix" })
        val leg = PendingOrder("sl$suffix", OrderRequest(symbol, if (side == Side.BUY) Side.SELL else Side.BUY,
            OrderKind.STOP, abs(netAfter), pos.stopLoss), 0, role = OrderRole.STOP_LOSS, positionId = pos.id)
        val target = tp?.let { leg.copy(id = "tp$suffix", role = OrderRole.TAKE_PROFIT,
            request = leg.request.copy(kind = OrderKind.LIMIT, entryPrice = it)) }
        val fill = Execution("fill${previous.executions.size}", symbol,
            if (amount > 0) Side.BUY else Side.SELL, abs(amount), price, 1, id)
        val otherOrders = previous.orders.filterNot { it.request.symbol == symbol && (it.id == id || it.isProtection) }
        state.value = previous.copy(
            positions = previous.positions.filterNot { it.symbol == symbol } + listOfNotNull(pos.takeUnless { netAfter == 0L }),
            executions = previous.executions + fill,
            orders = otherOrders + if (netAfter == 0L) emptyList() else listOfNotNull(leg.takeIf { withStop }, target))
    }
    fun rest(entry: Long, qty: Long = 100L) {
        val req = OrderRequest(spec.symbol, Side.BUY, OrderKind.LIMIT, qty, entry, entry - 20 * spec.tickSize)
        state.value = state.value.copy(orders = listOf(PendingOrder("entry", req, 0)))
    }
    override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
        assertSame(CopyOrderOrigin, currentCoroutineContext()[CopyOrderOrigin.Key])
        beforeSend()
        if (!currentCoroutineContext()[CopyWriteFence]!!.allowsSend())
            return TradeResult(false, "blocked", outcome = CommandOutcome.NOT_SENT)
        sent += request
        result?.let { return it }
        val id = "copy-${sent.size}"
        assertEquals(OrderKind.MARKET, request.kind)
        onSend?.let { return it(request, id) }
        val held = state.value.positions.singleOrNull { it.symbol == request.symbol }
        val stop = held?.stopLoss ?: request.stopLoss
        fill((held?.net ?: 0L) + request.side.direction * request.lotsHundredths, id, stop,
            held?.takeProfit ?: request.takeProfit, request.symbol, withStop = stop != null)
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
    var afterClose: () -> Unit = {}
    var closeOrderId: String? = null
    override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
        fill(0, "liquidate", symbol = state.value.positions.single { it.id == positionId }.symbol)
        afterClose()
        return TradeResult(true, "", closeOrderId)
    }
    override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult {
        state.value = state.value.copy(orders = state.value.orders.filterNot { it.id == orderId })
        return TradeResult(true, "")
    }
    override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
        val p = state.value.positions.single().copy(stopLoss = stopLoss, takeProfit = takeProfit,
            takeProfitOrderId = takeProfit?.let { "tp" })
        val sl = state.value.orders.single { it.role == OrderRole.STOP_LOSS }
        val tp = takeProfit?.let { sl.copy(id = "tp", role = OrderRole.TAKE_PROFIT,
            request = sl.request.copy(kind = OrderKind.LIMIT, entryPrice = it)) }
        state.value = state.value.copy(positions = listOf(p), orders = listOfNotNull(
            sl.copy(request = sl.request.copy(entryPrice = stopLoss)), tp))
        return TradeResult(true, "")
    }
}

class CopyEngineTest {
    private val a = Sandbox(from, tdv, BrokerEnvironment.REMOTE_DEMO)
    private val b = Sandbox(to, rith, BrokerEnvironment.RITHMIC_PAPER)
    private fun link(rule: CopyFollower = same, follower: Sandbox = b, requireStop: Boolean = false) =
        CopyLink(a.endpoint, follower.endpoint, CopyPlan(tdv, rith, rule), a.endpoint.frame(),
            follower.endpoint.frame(), { true }, {}, {}, requireStop = requireStop)

    @Test fun storedOrderAndFillModesMigrateToFillsOnly() {
        val expected = config.copy(followers = listOf(follower.copy(paused = true)))
        val saved = Json.encodeToString(CopyGroup.serializer(), expected)
        assertFalse("\"mode\"" in saved)
        for (old in listOf("ORDER", "FILL")) {
            val legacy = """{"mode":"$old",${saved.drop(1)}"""
            val migrated = Json.decodeFromString(CopyGroup.serializer(), legacy)
            assertEquals(expected, migrated)
            assertEquals(saved, Json.encodeToString(CopyGroup.serializer(), migrated))
        }
    }

    @Test fun matchingRequiresUniqueSameProductAndDeliveryMonth() {
        val full = tdv.copy(symbol = "NQH2027")
        val other = tdv.copy(symbol = "NQM27")
        val continuous = tdv.copy(symbol = "@NQ", isContinuous = true)
        val otherExpiry = rith.copy(futures = rith.futures!!.copy(expirationDate = LocalDate(2037, 3, 20)))
        val choices = listOf(full, micro, other, continuous, otherExpiry)
        assertEquals(full, CopyMatch(tdv, COPY_AUTO).resolve(choices))
        assertEquals(tdv, CopyMatch(rith, COPY_AUTO).resolve(listOf(tdv, micro)))
        assertNull(CopyMatch(tdv, COPY_AUTO).resolve(listOf(other, micro, continuous, otherExpiry)))
        assertNull(CopyMatch(micro, COPY_AUTO).resolve(listOf(tdv, rith)))
        val microTdv = instrument("MNQH7", 6, 250000L, 500000L)
        assertEquals(micro, CopyMatch(microTdv, COPY_AUTO).resolve(listOf(rith, micro)))
        assertEquals(100L, CopyPlan(microTdv, micro, same.copy(symbol = micro.symbol)).target(100))
        val year = java.time.Year.now(java.time.ZoneOffset.UTC).value
        val noExpiry = tdv.copy(symbol = "NQH$year", futures = tdv.futures!!.copy(expirationDate = null))
        val short = noExpiry.copy(symbol = "NQH" + year.toString().last())
        assertEquals(noExpiry, CopyMatch(short, COPY_AUTO).resolve(listOf(noExpiry)))
        val nextDecade = noExpiry.copy(symbol = "NQH" + (year + 12))
        val oneDigit = nextDecade.copy(symbol = "NQH" + nextDecade.symbol.last())
        assertNull(CopyMatch(oneDigit, COPY_AUTO).resolve(listOf(nextDecade)))
        assertFails { CopyMatch(tdv, COPY_AUTO).resolve(choices + rith) }
        assertFails { CopyMatch(continuous, COPY_AUTO) }
        assertFails { CopyMatch(tdv, "*micro") }
        assertFails { CopyMatch(micro, "*standard") }
    }

    @Test fun retiredSelectorsAndSizingCannotBeSavedOrPlanned() {
        assertEquals(listOf(CopySize.SAME, CopySize.RATIO), CopySize.entries.filter { it.supported })
        assertFalse(config.needsReview)
        for (legacy in listOf(
            config.copy(symbol = tdv.symbol, followers = listOf(same)),
            config.copy(followers = listOf(same)),
            config.copy(followers = listOf(follower.copy(symbol = "*micro"))),
            config.copy(followers = listOf(follower.copy(symbol = "*standard"))),
            config.copy(followers = listOf(follower.copy(size = CopySize.CONTRACT))),
            config.copy(followers = listOf(follower.copy(size = CopySize.FIXED))),
            config.copy(followers = listOf(follower.copy(size = CopySize.RISK, value = 100.0))),
        )) {
            assertTrue(legacy.needsReview)
            assertFails { legacy.validate(emptyList()) }
        }
        for (size in listOf(CopySize.FIXED, CopySize.CONTRACT, CopySize.RISK)) {
            assertFails { CopyPlan(tdv, rith, same.copy(size = size)) }
        }
    }

    @Test fun oldRulesRemainEditableButCannotTradeOrFlattenOtherPositions() = runBlocking {
        val store = MemorySnapshotStore()
        val old = config.copy(symbol = tdv.symbol, followers = listOf(same.copy(size = CopySize.RISK, value = 100.0)))
        val c = Sandbox(CopyAccount("second-tdv", "c"), tdv, BrokerEnvironment.REMOTE_DEMO)
        val d = Sandbox(CopyAccount("second-rith", "d"), rith, BrokerEnvironment.RITHMIC_PAPER)
        val valid = CopyGroup(name = "Other", master = c.key, followers = listOf(CopyFollower(d.key)))
        val oldConversion = CopyGroup(name = "Legacy", master = CopyAccount("tdv", "e"), followers = listOf(
            CopyFollower(CopyAccount("rith", "f"), symbol = "*micro", size = CopySize.CONTRACT)))
        val groups = listOf(old, oldConversion, valid)
        store.write("desktop-copy-v1", """{"groups":${Json.encodeToString(groups)},"logs":["prior"]}""")
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a, b, c, d)), store, lock)
        try {
            withTimeout(10000) {
                val loaded = ctrl.state.first { it.accounts.size == 4 }
                assertEquals(groups, loaded.groups)
                assertTrue(loaded.active.isEmpty())
                ctrl.start(old.id)
                val blocked = ctrl.state.first { it.logs.size > loaded.logs.size }
                assertTrue("旧规则已停用" in blocked.message, blocked.message)
                assertTrue(blocked.active.isEmpty())

                b.fill(100)
                ctrl.flatten(old.id, false)
                val unchanged = ctrl.state.first { it.logs.size > blocked.logs.size }
                assertEquals(100L, b.net)
                assertEquals(groups, unchanged.groups)
                assertEquals("prior", unchanged.logs.last())
                ctrl.start(valid.id)
                ctrl.state.first { valid.id in it.active }
                c.fill(100)
                d.state.first { it.positions.isNotEmpty() }
                assertEquals(100L, d.net)
                assertTrue(b.sent.isEmpty())

                b.fill(0)
                ctrl.save(config)
                val saved = ctrl.state.first { config in it.groups }
                assertEquals(setOf(valid.id), saved.active)
                ctrl.start(config.id)
                ctrl.state.first { config.id in it.active }
                a.fill(200)
                b.state.first { it.positions.isNotEmpty() }
                assertEquals(200L, b.sent.single().lotsHundredths)
            }
        } finally { ctrl.close(); Files.deleteIfExists(lock) }
    }

    @Test fun implicitDistanceAndIndependentRulesDoNotSilentlyBecomePriceRulesOnReload() = runBlocking {
        // v1 omitted protection for its then-default DISTANCE. An explicitly stored PRICE is already valid.
        val store = MemorySnapshotStore()
        store.write("desktop-copy-v1", """
            {"groups":[
                {"id":"implicit","name":"A","master":{"broker":"tdv","account":"a"},
                    "followers":[{"account":{"broker":"rith","account":"b"}}]},
                {"id":"ticks","name":"B","master":{"broker":"tdv","account":"c"},
                    "followers":[{"account":{"broker":"rith","account":"d"},"protection":"INDEPENDENT","stopTicks":8}]},
                {"id":"price","name":"C","master":{"broker":"tdv","account":"e"},
                    "followers":[{"account":{"broker":"rith","account":"f"},"protection":"PRICE"}]}
            ]}
        """.trimIndent())
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a, b)), store, lock)
        try {
            withTimeout(10000) {
                val loaded = ctrl.state.first { it.accounts.size == 2 }
                assertEquals(listOf("implicit", "ticks"), loaded.groups.filter { it.needsReview }.map { it.id })
                assertEquals("price", loaded.groups.single { !it.needsReview }.id)
                ctrl.start("implicit")
                val blocked = ctrl.state.first { it.logs.isNotEmpty() }
                assertTrue(blocked.active.isEmpty())
                assertTrue(blocked.groups.first().needsReview)
                val corrected = config.copy(id = "implicit")
                ctrl.save(corrected)
                ctrl.state.first { corrected in it.groups }
            }
        } finally { ctrl.close() }
        val next = CopyController(TradingRuntime(store, listOf(a, b)), store, lock)
        try {
            val loaded = withTimeout(5000) { next.state.first { it.accounts.size == 2 } }
            assertEquals(listOf("ticks"), loaded.groups.filter { it.needsReview }.map { it.id })
            assertEquals(CopyProtection.PRICE, loaded.groups.first().followers.single().protection)
            assertTrue(loaded.active.isEmpty())
        } finally { next.close(); Files.deleteIfExists(lock) }
    }

    private suspend fun exerciseAuto(
        dest: Sandbox = b,
        group: CopyGroup = config,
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

    private suspend fun withTwoFollowers(
        block: suspend (CopyController, CopyGroup, Sandbox) -> Unit,
    ) {
        val c = Sandbox(CopyAccount("second-rith", "c"), rith, BrokerEnvironment.RITHMIC_PAPER)
        val store = MemorySnapshotStore()
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a, b, c)), store, lock)
        val g = config.copy(followers = listOf(follower, follower.copy(account = c.key)))
        try {
            withTimeout(15000) {
                ctrl.state.first { it.accounts.size == 3 }
                ctrl.save(g)
                ctrl.state.first { g in it.groups }
                ctrl.start(g.id)
                ctrl.state.first { g.id in it.active }
                block(ctrl, g, c)
            }
        } finally { ctrl.close(); Files.deleteIfExists(lock) }
    }

    private fun CopyView.paused(key: CopyAccount) = groups.single().followers.single { it.account == key }.paused

    @Test fun queuedSinglePauseCannotStopLastFollowerWithoutReview() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            val shown = ctrl.state.value
            assertEquals(setOf(to, c.key), shown.runningFollowers[g.id])
            ctrl.setFollowerPaused(g.id, to, true, shown)
            ctrl.state.first { it.runningFollowers[g.id] == setOf(c.key) }
            ctrl.setFollowerPaused(g.id, c.key, true, shown)
            val guarded = ctrl.state.first { "确认暂停整组" in it.message || g.id !in it.active }
            assertTrue(g.id in guarded.active)
            assertFalse(guarded.paused(c.key))
            ctrl.setFollowerPaused(g.id, c.key, true, guarded)
            val stopped = ctrl.state.first { g.id !in it.active }
            assertTrue(stopped.paused(c.key))
            assertNull(stopped.runningFollowers[g.id])
        }
    }

    @Test fun groupPauseLeavesBothPositionsAndProtectionUntouched() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            a.fill(100, tp = a.price + 10 * tdv.tickSize)
            val held = listOf(b, c).map { child ->
                child.state.first { it.positions.isNotEmpty() }.also {
                    assertEquals(setOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT), it.orders.map { o -> o.role }.toSet())
                }
            }
            ctrl.pause(g.id)
            ctrl.state.first { g.id !in it.active }
            a.modifyProtection("edit", "p", 1L, a.price - 8 * tdv.tickSize, a.price + 24 * tdv.tickSize)
            assertEquals(held, listOf(b.state.value, c.state.value))
            a.fill(0)
            assertEquals(held, listOf(b.state.value, c.state.value))
        }
    }

    private suspend fun CopyController.expectGroupRestartBlocked(id: String) {
        val logs = state.value.logs
        start(id)
        val after = state.first { view ->
            id in view.active || view.logs.take(view.logs.size - logs.size).any { "操作未完成" in it }
        }
        assertFalse(id in after.active)
        assertNull(after.runningFollowers[id])
    }

    @Test fun groupRestartRequiresFlatLeaderAndIgnoresClosedTrades() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            ctrl.pause(g.id)
            ctrl.state.first { g.id !in it.active }
            val children = listOf(b, c)
            val original = children.map { it.state.value }

            // A fill can arrive after the user saw a flat leader. The position alone
            // must prevent restart, even with no working orders.
            a.fill(200)
            a.state.value = a.state.value.copy(orders = emptyList())
            ctrl.expectGroupRestartBlocked(g.id)
            assertEquals(original, children.map { it.state.value })

            a.fill(0)
            assertEquals(2, a.state.value.executions.size)
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            assertTrue(children.all { it.sent.isEmpty() })
            a.fill(-100)
            for (child in children) {
                child.state.first { it.positions.isNotEmpty() }
                assertEquals(-100L, child.net)
                assertEquals(100L, child.sent.single().lotsHundredths)
            }
        }
    }

    @Test fun onlyUnfilledEntriesAndTheirDormantBracketsAreSafeForAFlatLeader() {
        a.rest(a.price - tdv.tickSize, 200)
        val entry = a.state.value.orders.single().copy(stopLossOrderId = "sl", takeProfitOrderId = "tp")
        val stop = PendingOrder("sl", OrderRequest(tdv.symbol, Side.SELL, OrderKind.STOP, 200, a.price - 20 * tdv.tickSize),
            0, role = OrderRole.STOP_LOSS)
        val target = PendingOrder("tp", OrderRequest(tdv.symbol, Side.SELL, OrderKind.LIMIT, 200, a.price + 20 * tdv.tickSize),
            0, role = OrderRole.TAKE_PROFIT)
        val bracket = listOf(entry, stop, target)
        assertEquals(CopyExposure.WORKING, copyExposure(false, bracket))
        assertEquals(CopyExposure.POSITION, copyExposure(true, bracket))
        assertEquals(CopyExposure.WORKING, copyExposure(false, listOf(entry.copy(request = entry.request.copy(kind = OrderKind.STOP)))))
        for (unsafe in listOf(
            listOf(stop),
            listOf(entry, stop.copy(positionId = "p")),
            listOf(entry, target.copy(id = "orphan")),
            listOf(entry.copy(role = OrderRole.UNRESOLVED)),
            listOf(entry.copy(filledLotsHundredths = 100)),
            listOf(entry.copy(request = entry.request.copy(kind = OrderKind.MARKET))),
        )) assertEquals(CopyExposure.REVIEW, copyExposure(false, unsafe))
    }

    @Test fun groupRestartAllowsWorkingLeaderEntryAndCopiesOnlyItsSubsequentFill() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            ctrl.pause(g.id)
            ctrl.state.first { g.id !in it.active }
            a.rest(a.price - tdv.tickSize, 200)
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            assertTrue(ctrl.state.value.bound.isEmpty())
            a.modifyOrder("move", "entry", 1L, a.price - 2 * tdv.tickSize)
            a.fill(200, "entry")
            for (child in listOf(b, c)) {
                child.state.first { it.positions.isNotEmpty() }
                assertEquals(200L, child.net)
                assertEquals(OrderKind.MARKET, child.sent.single().kind)
            }
        }
    }

    @Test fun explicitFlattenDefaultsToEnabledAccountsAndPausedOptInIsOneTime() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            ctrl.setFollowerPaused(g.id, to, true)
            ctrl.state.first { it.paused(to) }
            b.fill(100, "website", symbol = "ESH27")
            b.fill(100, "website")
            a.fill(100)
            c.state.first { it.positions.isNotEmpty() }
            val paused = b.state.value
            ctrl.flatten(g.id, true)
            ctrl.state.first { it.logs.any { row -> "整组核对" in row } }
            assertEquals(paused, b.state.value)
            assertTrue(a.state.value.positions.isEmpty() && c.state.value.positions.isEmpty())
            val shown = ctrl.state.first { it.books[to]?.rows?.size == 2 }
            val targets = g.members().associateWith { shown.reviewSymbols(it) }
            ctrl.flatten(g.id, true, targets, shown.books, includePaused = true)
            b.state.first { it.positions.singleOrNull()?.symbol == "ESH27" }
            assertTrue(ctrl.state.value.paused(to))
        }
    }

    @Test fun groupPauseKeepsFollowerOrdersAndRestartChecksOnlyParticipatingFollowers() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            // Only an explicit pause opts out of automatic independent exits.
            ctrl.setFollowerPaused(g.id, to, true)
            ctrl.state.first { it.paused(to) }
            b.rest(b.price - rith.tickSize)
            val first = b.state.value
            ctrl.state.first { it.paused(to) }
            ctrl.pause(g.id)
            val paused = ctrl.state.first { g.id !in it.active }
            c.rest(c.price - rith.tickSize)
            val second = c.state.value
            assertTrue(paused.paused(to))
            assertFalse(paused.paused(c.key))
            ctrl.expectGroupRestartBlocked(g.id)
            assertEquals(first, b.state.value)
            assertEquals(second, c.state.value)

            c.fill(100, "entry")
            c.state.value = c.state.value.copy(orders = emptyList())
            ctrl.expectGroupRestartBlocked(g.id)
            assertEquals(100L, c.net)
            c.fill(0)
            ctrl.start(g.id)
            val restarted = ctrl.state.first { g.id in it.active }
            assertTrue(restarted.paused(to))
            assertFalse(restarted.paused(c.key))
            a.fill(100)
            c.state.first { it.positions.isNotEmpty() }
            assertEquals(first, b.state.value)
            assertTrue(b.sent.isEmpty())
            assertEquals(1, c.sent.size)
        }
    }

    private suspend fun CopyController.expectResumeBlocked(id: String) {
        val old = state.value.logs
        setFollowerPaused(id, to, false)
        val after = state.first { view ->
            !view.paused(to) || view.logs.take(view.logs.size - old.size).any { "操作未完成" in it }
        }
        assertTrue(after.paused(to), after.message)
        assertTrue(id in after.active)
    }

    @Test fun singlePauseLeavesPositionAndProtectionAndResumeStartsAtFreshBaseline() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            a.fill(100)
            val held = b.state.first { it.positions.isNotEmpty() }
            c.state.first { it.positions.isNotEmpty() }
            ctrl.setFollowerPaused(g.id, to, true)
            val paused = ctrl.state.first { it.paused(to) }
            assertTrue(g.id in paused.active)
            assertFalse(paused.paused(c.key))
            a.fill(200)
            c.state.first { it.positions.singleOrNull()?.lotsHundredths == 200L }
            a.fill(0)
            c.state.first { it.positions.isEmpty() }
            assertEquals(held, b.state.value)
            ctrl.expectResumeBlocked(g.id) // follower still holds the original position
            b.fill(0)
            a.fill(-100)
            c.state.first { it.positions.singleOrNull()?.side == Side.SELL }
            ctrl.expectResumeBlocked(g.id) // leader currently has a position
            a.fill(0)
            c.state.first { it.positions.isEmpty() }
            ctrl.setFollowerPaused(g.id, to, false)
            ctrl.state.first { !it.paused(to) && g.id in it.active }
            a.fill(300)
            b.state.first { it.positions.singleOrNull()?.lotsHundredths == 300L }
            c.state.first { it.positions.singleOrNull()?.lotsHundredths == 300L }
            assertEquals(listOf(100L, 300L), b.sent.map { it.lotsHundredths })
        }
    }

    @Test fun singlePausePreservesManualWorkingOrderUntilFollowerIsClean() = runBlocking {
        withTwoFollowers { ctrl, g, c ->
            b.rest(b.price - rith.tickSize)
            val working = b.state.value
            ctrl.setFollowerPaused(g.id, to, true)
            ctrl.state.first { it.paused(to) }
            ctrl.expectResumeBlocked(g.id)
            assertEquals(working, b.state.value)
            a.fill(200)
            c.state.first { it.positions.isNotEmpty() }
            assertEquals(working, b.state.value)
            assertTrue(b.sent.isEmpty())
            a.fill(0)
            c.state.first { it.positions.isEmpty() }
            b.cancelOrder("manual", "entry")
            ctrl.setFollowerPaused(g.id, to, false)
            ctrl.state.first { !it.paused(to) }
            a.fill(100)
            b.state.first { it.positions.isNotEmpty() }
            assertEquals(100L, b.sent.single().lotsHundredths)
        }
    }

    @Test fun pauseDuringQueuedCommandCancelsOnlyThatFollowersWrite() = runBlocking {
        val checking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        b.beforeSend = {
            checking.complete(Unit)
            release.await()
        }
        withTwoFollowers { ctrl, g, c ->
            a.fill(100)
            checking.await()
            ctrl.setFollowerPaused(g.id, to, true)
            ctrl.state.first { it.paused(to) }
            release.complete(Unit)
            c.state.first { it.positions.isNotEmpty() }
            a.fill(200)
            c.state.first { it.positions.singleOrNull()?.lotsHundredths == 200L }
            assertTrue(b.sent.isEmpty())
            assertTrue(g.id in ctrl.state.value.active)
        }
    }

    @Test fun lastPauseStopsGroupAndRestartRetainsOptOutUntilExplicitEnable() = runBlocking {
        val store = MemorySnapshotStore()
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(TradingRuntime(store, listOf(a, b)), store, lock)
        try {
            withTimeout(10000) {
                ctrl.state.first { it.accounts.size == 2 }
                ctrl.save(config)
                ctrl.state.first { config in it.groups }
                ctrl.start(config.id)
                ctrl.state.first { config.id in it.active }
                ctrl.setFollowerPaused(config.id, to, true)
                val stopped = ctrl.state.first { it.paused(to) && it.active.isEmpty() }
                ctrl.start(config.id)
                val rejected = ctrl.state.first { it.logs.size > stopped.logs.size }
                assertTrue(rejected.active.isEmpty())
                assertTrue(rejected.paused(to))
            }
        } finally { ctrl.close() }
        val next = CopyController(TradingRuntime(store, listOf(a, b)), store, lock)
        try {
            withTimeout(10000) {
                val loaded = next.state.first { it.accounts.size == 2 }
                assertTrue(loaded.paused(to))
                next.setFollowerPaused(config.id, to, false)
                val resumed = next.state.first { !it.paused(to) }
                assertTrue(resumed.active.isEmpty())
                next.start(config.id)
                next.state.first { config.id in it.active }
                a.fill(100)
                b.state.first { it.positions.isNotEmpty() }
                assertEquals(1, b.sent.size)
            }
        } finally { next.close(); Files.deleteIfExists(lock) }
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
            assertTrue(ctrl.state.value.logs.any { "NQH7 → b NQH27" in it })
            ctrl.pause(g.id)
            ctrl.state.first { it.active.isEmpty() }
            val other = b.state.value.positions.single().copy(id = "other", symbol = "ESH7")
            // Review reports out-of-scope holdings without making them group exit targets.
            b.state.value = b.state.value.copy(positions = b.state.value.positions + other)
            ctrl.checkGroup(g.id)
            val reviewed = ctrl.state.first { "净仓" in it.message }
            assertTrue("范围外，未操作 · ESH7" in reviewed.message)
            assertEquals(setOf(rith.symbol), reviewed.reviewSymbols(to))
            assertTrue(other in b.state.value.positions)
            assertEquals(-200L, b.net)
        }
    }

    @Test fun trialFindsSameProductButDoesNotTradeUntilFill() = runBlocking {
        val other = Sandbox(to, rith, BrokerEnvironment.RITHMIC_PAPER)
        other.instruments = emptyList()
        exerciseAuto(other) { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.rest(a.price - tdv.tickSize)
            a.cancelOrder("manual", "entry")
            assertEquals(listOf("NQH", "MNQH"), other.queries)
            assertTrue(other.sent.isEmpty())
            a.fill(100)
            other.state.first { it.positions.isNotEmpty() }
            assertEquals(listOf("NQH", "MNQH"), other.queries)
            assertEquals("NQH27", other.sent.single().symbol)
            a.fill(0)
            other.state.first { it.positions.isEmpty() }
            assertEquals(1, other.sent.size)
        }
    }

    @Test fun automaticFillsKeepSeparateLedgersAcrossContracts() = runBlocking {
        val other = instrument("MNQH7", 6, 250000L, 500000L)
        val secondSpec = instrument("MNQH27", 2, 25L, 500000L)
        a.loadContract(other.symbol)
        b.loadContract(secondSpec.symbol)
        b.market.value = b.market.value.copy(quotes = b.market.value.quotes + (secondSpec.symbol to Quote(b.price, b.price, 100)))
        exerciseAuto { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            a.fill(100)
            a.fill(-200, symbol = other.symbol)
            val opened = b.state.first { it.positions.size == 2 }
            assertEquals(mapOf("NQH27" to 100L, "MNQH27" to -200L), opened.positions.associate { it.symbol to it.net })
            a.fill(0)
            val remaining = b.state.first { it.positions.size == 1 }
            assertEquals("MNQH27", remaining.positions.single().symbol)
            assertEquals(-200L, remaining.positions.single().net)
            a.fill(0, symbol = other.symbol)
            b.state.first { it.positions.isEmpty() }
            assertEquals(2, b.sent.size)
        }
    }

    @Test fun autoDoesNotFollowAnEntryClosedWhileLoadingQuotes() = runBlocking {
        val market = b.market.value
        b.market.value = market.copy(quotes = emptyMap())
        exerciseAuto { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { it.message.contains("等待报价") }
            assertFalse(g.id in ctrl.state.value.active)
            b.market.value = market
            ctrl.state.first { g.id in it.active }
            b.market.value = market.copy(quotes = emptyMap())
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
        val wrong = Sandbox(to, micro, BrokerEnvironment.RITHMIC_PAPER)
        exerciseAuto(wrong) { ctrl, _, g ->
            ctrl.start(g.id)
            ctrl.state.first { "找不到" in it.message }
            assertTrue(ctrl.state.value.active.isEmpty())
            assertTrue(wrong.probes.isEmpty())
            assertEquals(listOf("NQH"), wrong.queries)
            assertTrue(wrong.sent.isEmpty())
            assertTrue(ctrl.state.value.bound.isEmpty())
        }
    }

    @Test fun followerRiskLockStartsAtSaveAndSurvivesGroupPause() = runBlocking {
        exerciseAuto { ctrl, runtime, g ->
            suspend fun blocked() {
                assertNotNull(runtime.accountRisk.configureOrders(b, to.account, AccountOrderLimits(maxLots = 100)))
                assertNotNull(runtime.accountRisk.configureCooldown(b, to.account, 10, false))
            }
            blocked()
            ctrl.start(g.id)
            ctrl.state.first { g.id in it.active }
            blocked()
            ctrl.pause(g.id)
            ctrl.state.first { g.id !in it.active }
            blocked()
            ctrl.remove(g.id)
            ctrl.state.first { g !in it.groups }
            assertNull(runtime.accountRisk.configureOrders(b, to.account, AccountOrderLimits(maxLots = 100)))
            ctrl.save(g)
            ctrl.state.first { it.logs.first().contains("操作未完成") || g in it.groups }
            assertTrue(ctrl.state.value.groups.isEmpty())
        }
    }

    @Test fun autoAliasesAndConfirmedBalancesAreLocal() = runBlocking {
        exerciseAuto { ctrl, runtime, _ ->
            assertTrue(runtime.accountAliases.setLogin(from.broker, "期货模拟"))
            assertTrue(runtime.accountAliases.setAccount(from.broker, from.account, "主账户甲"))
            assertTrue(runtime.accountAliases.setAccount(to.broker, to.account, "测试乙"))
            assertNotNull(runtime.accountRisk.configureCooldown(b, to.account, 10, false))
            b.state.value = b.state.value.copy(balanceConfirmed = false)
            val rows = ctrl.state.first { v -> v.accounts.any { it.alias == "测试乙" && it.balanceMicros == null } }.accounts
            val src = rows.single { it.account == from }
            assertEquals("期货模拟 · 主账户甲 (a)", src.label)
            assertEquals(100000000000L, src.balanceMicros)
            val dst = rows.single { it.account == to }
            assertFalse("冷静" in dst.risk)
            assertFalse(dst.conflict)
            assertTrue(a.queries.isEmpty() && b.queries.isEmpty())
        }
    }

    @Test fun contractsAndPricePrecision() {
        val plan = CopyPlan(tdv, rith, same)
        assertEquals(1000000L, plan.price(10000000000L))
        assertEquals(-200L, plan.target(-200))
        assertEquals(1500L, CopyPlan(rith, tdv, same.copy(symbol = tdv.symbol)).target(1500))
        assertFails { plan.price(10000000001L) }
        for (bad in listOf("NQM27", "NQH28", "ESH27", "@NQ"))
            assertFails { CopyPlan(tdv, rith.copy(symbol = bad), same.copy(symbol = bad)) }
        assertFails { CopyPlan(tdv, micro, same.copy(symbol = micro.symbol)) }
        assertFails { CopyPlan(micro, tdv, same.copy(symbol = tdv.symbol)) }
        assertFails { CopyPlan(tdv, rith.copy(tickValueMicrosPerLot = 1), same) }
        assertFails { CopyPlan(tdv, rith.copy(futures = rith.futures!!.copy(pointValue = 2.0)), same) }
    }

    @Test fun onlyExactProtectionPricesAreAllowed() {
        val price = CopyPlan(tdv, rith, same)
        assertEquals(CopyProtection.PRICE, follower.protection)
        assertFails { CopyPlan(tdv, rith, same.copy(paused = true)) }
        assertEquals(999500L to 1000250L, price.protection(a.price - 20 * tdv.tickSize, a.price + 10 * tdv.tickSize))
        assertEquals(1000500L to null, price.protection(a.price + 20 * tdv.tickSize, null))
        assertFails { price.protection(a.price - 1, null) }
        assertFails { price.protection(a.price - tdv.tickSize, a.price + 1) }
        assertFails { CopyPlan(tdv, rith, same.copy(size = CopySize.FIXED, value = 3.0)) }
        for (mode in listOf(CopyProtection.DISTANCE, CopyProtection.INDEPENDENT)) {
            val old = follower.copy(protection = mode, stopTicks = 10, targetTicks = 30)
            assertTrue(config.copy(followers = listOf(old)).needsReview)
            assertFails { CopyPlan(tdv, rith, old.copy(symbol = rith.symbol)) }
        }
    }

    @Test fun priceFollowsLeaderDespiteDifferentQuotesAndFills() = runBlocking {
        val engine = link()
        val ask = b.price + 4 * rith.tickSize
        b.market.value = MarketSnapshot(mapOf(rith.symbol to Quote(ask, ask, 100)))
        a.fill(100, tp = a.price + 10 * tdv.tickSize)
        engine.step()
        val placed = b.sent.single()
        assertEquals(999500L, placed.stopLoss)
        assertEquals(1000250L, placed.takeProfit)
        val filled = b.state.value.positions.single().copy(entryPrice = ask)
        b.state.value = b.state.value.copy(positions = listOf(filled))
        engine.step()
        assertEquals(filled, b.state.value.positions.single())
        a.modifyProtection("edit", "p", 1L, a.price - 8 * tdv.tickSize, a.price + 24 * tdv.tickSize)
        repeat(3) { engine.step() }
        assertEquals(999800L, b.state.value.positions.single().stopLoss)
        assertEquals(1000600L, b.state.value.positions.single().takeProfit)
        assertEquals(1, b.sent.size)
    }

    @Test fun requiredLeaderStopCannotOpenIncreaseOrRemoveAnExistingStopWhenMissing() = runBlocking {
        val engine = link(requireStop = true)
        a.fill(100)
        val withStop = a.state.value
        fun removeStop() {
            a.state.value = a.state.value.copy(orders = emptyList(), positions = listOf(
                a.state.value.positions.single().copy(stopLoss = null, stopLossOrderId = null)))
        }
        removeStop()
        engine.step()
        assertTrue(b.sent.isEmpty())
        a.state.value = withStop
        engine.step()
        val existing = b.state.value
        removeStop()
        engine.step()
        a.fill(200)
        removeStop()
        engine.step()
        assertEquals(existing, b.state.value)
        assertEquals(1, b.sent.size)
    }

    @Test fun pendingOrderProtectionEditsAreIgnoredUntilTheEntryFills() = runBlocking {
        val engine = link()
        a.rest(a.price - 2 * tdv.tickSize)
        val sl = a.price - 4 * tdv.tickSize
        val tp = a.price + 4 * tdv.tickSize
        a.modifyOrderProtection("edit", "entry", 1L, null, tp)
        engine.step()
        a.modifyOrderProtection("edit", "entry", 1L, sl, tp)
        engine.step()
        assertTrue(b.sent.isEmpty())
        assertTrue(b.state.value.orders.isEmpty())
        a.fill(100, "entry", sl, tp)
        repeat(3) { engine.step() }
        assertEquals(999900L, b.sent.single().stopLoss)
        assertEquals(1000100L, b.sent.single().takeProfit)
    }

    @Test fun noCyclesOrDuplicateBindings() {
        config.validate(emptyList())
        assertFails { config.copy(master = to).validate(emptyList()) }
        assertFails { config.copy(followers = listOf(follower, follower)).validate(emptyList()) }
        assertFails { config.copy(id = "other").validate(listOf(config)) }
        assertFails { config.copy(followers = listOf(follower.copy(value = Double.NaN))).validate(emptyList()) }
        assertFails { link(follower = Sandbox(to, rith, BrokerEnvironment.RITHMIC_LIVE)) }
        a.fill(100)
        assertFails { link() }
    }

    @Test fun fillRoundTripNoDuplicateOrReverse() = runBlocking {
        val engine = link(rule = same.copy(size = CopySize.RATIO, value = 1.5))
        for ((size, expected) in listOf(100L to 100L, 200L to 300L, 400L to 600L, 300L to 400L, 0L to 0L,
            -200L to -300L, 200L to 300L, 0L to 0L)) {
            a.fill(size)
            repeat(5) { engine.step() }
            assertEquals(expected, b.net)
        }
        assertEquals(6, b.sent.size)
    }

    @Test fun externalSurplusKeepsScaledTargetOnBothSidesAndAlertsOnBadEvidence() = runBlocking {
        val engine = link(rule = same.copy(size = CopySize.RATIO, value = 1.5))
        for (direction in listOf(1L, -1L)) {
            a.fill(200L * direction)
            repeat(2) { engine.step() }
            assertEquals(300L * direction, b.net)
            val count = b.sent.size
            b.fill(400L * direction, "third-party")
            val complete = b.state.value
            b.state.value = complete.copy(holdingsComplete = false)
            engine.step()
            assertEquals(count, b.sent.size)
            b.state.value = complete
            repeat(6) { engine.step() }
            assertEquals(count + 1, b.sent.size)
            assertEquals(100L, b.sent.last().lotsHundredths)
            assertEquals(-direction, b.sent.last().side.direction)
            assertEquals(300L * direction, b.net)
            a.fill(0)
            repeat(2) { engine.step() }
            assertEquals(0L, b.net)
        }
        assertTrue(a.probes.isEmpty() && b.probes.isEmpty())
    }

    @Test fun partialWebsiteAddTrimsOnlyFilledExcessWhileEntryRemainsWorking() = runBlocking {
        val engine = link()
        a.fill(200)
        repeat(2) { engine.step() }
        b.fill(300, "website")
        val external = PendingOrder("website", OrderRequest(rith.symbol, Side.BUY, OrderKind.LIMIT, 200, b.price),
            0, filledLotsHundredths = 100)
        b.state.value = b.state.value.let { it.copy(orders = it.orders + external) }
        repeat(3) { engine.step() }
        assertEquals(200L, b.net)
        assertEquals(external, b.endpoint.frame().entries.single())
        b.fill(300, "website")
        repeat(3) { engine.step() }
        assertEquals(200L, b.net)
        assertEquals(listOf(200L, 100L, 100L), b.sent.map { it.lotsHundredths })
        assertTrue(b.endpoint.frame().entries.isEmpty())
    }

    @Test fun changedMasterAtSubmissionFence() = runBlocking {
        val engine = link()
        a.fill(100)
        b.beforeSend = { a.fill(0) }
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
        b.onCheck = { fail("a fill must not issue another trial") }
        a.fill(10100)
        repeat(2) { engine.step() }
        assertTrue(b.sent.isEmpty())
    }

    @Test fun stopOrManualExitNeverReopens() = runBlocking {
        val engine = link()
        a.fill(100)
        engine.step()
        engine.step()
        a.modifyProtection("edit", "p", 1L, a.price - 4 * tdv.tickSize, null)
        engine.step()
        assertEquals(b.price - 100, b.state.value.positions.single().stopLoss)
        b.fill(0, "protect")
        repeat(4) { engine.step() }
        assertTrue(engine.waitingForNextEntry)
        assertEquals(0L, b.net)
        assertEquals(1, b.sent.size)
    }

    @Test fun leaderEntryMoveResizeAndCancellationDoNotSendFollowerOrders() = runBlocking {
        val engine = link()
        val initial = b.state.value
        for (kind in listOf(OrderKind.LIMIT, OrderKind.STOP)) {
            a.rest(a.price - tdv.tickSize)
            val pending = a.state.value.orders.single()
            a.state.value = a.state.value.copy(orders = listOf(pending.copy(request = pending.request.copy(kind = kind))))
            engine.step()
            a.modifyOrder("edit", "entry", 1L, a.price - 2 * tdv.tickSize)
            engine.step()
            val moved = a.state.value.orders.single()
            a.state.value = a.state.value.copy(orders = listOf(moved.copy(request = moved.request.copy(lotsHundredths = 300))))
            engine.step()
            a.cancelOrder("cancel", "entry")
            engine.step()
        }
        assertEquals(initial, b.state.value)
        assertTrue(b.sent.isEmpty())
    }

    @Test fun partialLeaderFillCopiesExecutedSizeOnlyAndCancellationDoesNotClose() = runBlocking {
        val engine = link()
        a.rest(a.price - tdv.tickSize, 300)
        engine.step()
        assertTrue(b.sent.isEmpty())
        val order = a.state.value.orders.single()
        a.fill(100, "entry")
        a.state.value = a.state.value.copy(orders = a.state.value.orders + order.copy(filledLotsHundredths = 100))
        repeat(3) { engine.step() }
        assertEquals(100L, b.net)
        a.cancelOrder("manual", "entry")
        repeat(3) { engine.step() }
        assertEquals(100L, b.net)
        assertEquals(100L, b.sent.single().lotsHundredths)
        assertTrue(b.state.value.orders.all { it.isProtection })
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
        val deny = Sandbox(CopyAccount("other", "c"), rith, BrokerEnvironment.RITHMIC_PAPER).also {
            it.result = TradeResult(false, "无可用额度")
        }
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(a,b,deny))
        val lock = Files.createTempFile("copy", ".lock")
        val ctrl = CopyController(runtime, store, lock)
        val g = config.copy(followers = listOf(follower, follower.copy(account = deny.key)))
        try {
            withTimeout(8000) {
                ctrl.state.first { it.accounts.size == 3 }
                ctrl.save(g)
                ctrl.state.first { g in it.groups }
                ctrl.start(g.id)
                ctrl.state.first { g.id in it.active }
                a.fill(100)
                b.state.first { it.positions.isNotEmpty() }
                ctrl.state.first { it.status[deny.key]?.let { note -> "仅管理持仓" in note || "暂停" in note } == true }
                assertEquals(1, deny.sent.size)
                assertEquals(0L, deny.net)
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
        val back = same.copy(account = from, symbol = tdv.symbol)
        val engine = CopyLink(b.endpoint, a.endpoint, CopyPlan(rith, tdv, back), b.endpoint.frame(),
            a.endpoint.frame(), { true }, {}, {})
        b.fill(-200)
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

    @Test fun stopEditDoesNotRepeatScaledQuantity() = runBlocking {
        val engine = link(rule = same.copy(size = CopySize.RATIO, value = 2.0))
        a.fill(100)
        repeat(2) { engine.step() }
        a.modifyProtection("edit", "p", 1L, a.price - 40 * tdv.tickSize, null)
        repeat(2) { engine.step() }
        assertEquals(b.price - rith.tickSize * 40, b.state.value.positions.single().stopLoss)
        assertEquals(200L, b.net)
        assertEquals(1, b.sent.size)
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
