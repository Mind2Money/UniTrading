package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import kotlin.test.*

class CopyLimitsTest {
    private val checks = mutableMapOf<String, Int>()
    private fun account(name: String, max: Int, td: Boolean = false) =
        Sandbox(CopyAccount("login-$name", name), if (td) tdv else rith,
            if (td) BrokerEnvironment.REMOTE_DEMO else BrokerEnvironment.RITHMIC_PAPER).apply {
            capacity = max * 100L
            onCheck = { checks[name] = (checks[name] ?: 0) + 1 }
        }

    private val a = account("A", 20, true)
    private val b = account("B", 10)
    private val c = account("C", 30, true)
    private val d = account("D", 20)
    private val e = account("E", 5)
    private val all = listOf(a, b, c, d, e)
    private fun group(main: Sandbox, vararg children: Sandbox) = CopyGroup("team", "team", main.key,
        followers = children.map { CopyFollower(it.key, maxContracts = COPY_QTY_CEILING) })

    private suspend fun exercise(plugins: List<Sandbox> = all, store: SnapshotStore = MemorySnapshotStore(),
                                 block: suspend CopyController.(TradingRuntime) -> Unit) {
        val lock = Files.createTempFile("copy-limit", ".lock")
        val runtime = TradingRuntime(store, plugins)
        val ctrl = CopyController(runtime, store, lock)
        try {
            withTimeout(15000) {
                ctrl.state.first { it.accounts.size == plugins.size }
                ctrl.block(runtime)
            }
        } finally {
            ctrl.close()
            Files.deleteIfExists(lock)
        }
    }

    private suspend fun CopyController.arm(g: CopyGroup, max: Int) {
        if (g !in state.value.groups) {
            save(g)
            state.first { g in it.groups }
        }
        start(g.id)
        val active = state.first { g.id in it.active || it.message.startsWith("操作未完成") }
        assertTrue(g.id in active.active, active.message)
        assertEquals(max, active.limits.getValue(g.id).max)
    }

    private suspend fun CopyController.stopTeam() {
        pause("team")
        state.first { it.active.isEmpty() }
    }

    @Test fun onlyCacheMissesEvenAcrossSwapsRecreationAndRestart() = runBlocking {
        val store = MemorySnapshotStore()
        val first = group(a, b, c, d)
        exercise(store = store) {
            arm(first, 10)
            assertEquals(setOf(b.key), state.value.limits.getValue(first.id).limiting)
            setFollowerPaused(first.id, b.key, true)
            state.first { it.runningFollowers[first.id]?.size == 2 }
            assertEquals(10, state.value.limits.getValue(first.id).max)
            stopTeam()
            val groups = listOf(first to 10, group(a,b,c) to 10, group(a,c) to 20,
                group(d,a,b,c) to 10, group(c,a,b,d) to 10)
            for ((g, expected) in groups) {
                arm(g, expected)
                stopTeam()
            }
            assertEquals(mapOf("A" to 1, "B" to 1, "C" to 1, "D" to 1), checks)
            val ratio = first.copy(followers = first.followers.map { it.copy(size = CopySize.RATIO, value = 2.0) })
            arm(ratio, 5)
            stopTeam()
            arm(group(a,b,c,d,e), 5)
            stopTeam()
            remove(first.id)
            state.first { it.groups.isEmpty() }
            arm(group(a,b,c,d), 10)
            stopTeam()
        }
        exercise(store = store) {
            arm(group(a,b,c,d,e), 5)
            a.fill(100)
            all.drop(1).forEach { it.state.first { s -> s.positions.isNotEmpty() } }
            a.fill(0)
            all.drop(1).forEach { it.state.first { s -> s.positions.isEmpty() } }
            assertEquals(all.associate { it.key.account to 1 }, checks)
        }
    }

    @Test fun workingHeldAndInFlightCannotReuseRoomBeforeBrokerSnapshot() {
        val g = group(a,b)
        val cache = mapOf(a.key to CopyCapacity(20,"A",1), b.key to CopyCapacity(10,"B",1))
        a.fill(300)
        a.fill(-200, symbol = "ESH7")
        val order = OrderRequest(tdv.symbol, Side.BUY, OrderKind.LIMIT, 300, a.price)
        val snapshot = a.state.value.let { it.copy(orders = it.orders + PendingOrder("working", order, 0)) }
        val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 1 })
        val quotas = requireNotNull(g.quotas(cache, setup)).values
        val ledger = CopyReservations()
        assertEquals(CopyLimit(10,5,3,0,2,setOf(b.key)),g.limit(cache, setup, snapshot, ledger))
        val first = RiskCheck.Place(order.copy(lotsHundredths = 200))
        val receipt = ledger.reserve(a.key,snapshot,quotas,first) {}
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
        assertFails { ledger.reserve(a.key,snapshot,quotas,first) {} }
        receipt!!.finish(TradeResult(true,"accepted","next"))
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
        val received = snapshot.copy(orders = snapshot.orders + PendingOrder("next", first.request, 0))
        assertEquals(0L, ledger.outstanding(a.key,received))
        assertEquals(0,g.limit(cache,setup,received,ledger)?.remaining)
        assertFails { ledger.reserve(a.key,received,quotas,RiskCheck.Change("working",a.price,400)) {} }
        assertNull(ledger.reserve(a.key,received,quotas,RiskCheck.Change("working",a.price,200)) {})
        assertNull(ledger.reserve(a.key,received,quotas,RiskCheck.Place(order.copy(side=Side.SELL,kind=OrderKind.MARKET))) {})
        // A working order disappearing from the next frame is not proof of cancellation.
        assertFails { ledger.reserve(a.key,snapshot,quotas,first) {} }
        ledger.settled(a.key, "next")
        ledger.reserve(a.key,snapshot,quotas,first) {}!!.finish(null)
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
    }

    @Test fun onlyConfirmedLowCapCanReplaceUnknownAndOnlyRequestedAccountIsChecked() = runBlocking {
        b.capacity = null
        exercise {
            val g = group(a,b)
            save(g)
            state.first { g in it.groups }
            start(g.id)
            state.first { it.message.contains("试算无结果") }
            assertTrue(state.value.active.isEmpty())
            confirmLimit(b.key, 4)
            state.first { it.capacities[b.key]?.max == 4 }
            arm(g,4)
            stopTeam()
            a.capacity = 900
            recheck(a.key)
            state.first { it.capacities[a.key]?.max == 9 }
            assertEquals(mapOf("A" to 2, "B" to 1), checks)
            confirmLimit(a.key, 10)
            state.first { "不能超过" in it.message }
            assertEquals(9, state.value.capacities[a.key]?.max)
        }
    }

    @Test fun unrelatedWebsiteOrderStopsOnlyThatFollowerAndSavesOptOut() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a,b,c)
        exercise(store = store) {
            arm(g,10)
            a.fill(100)
            for (child in listOf(b,c)) child.state.first { it.positions.isNotEmpty() }
            b.fill(100,"website",symbol="ESH27")
            state.first { it.runningFollowers[g.id] == setOf(c.key) }
            a.fill(0)
            c.state.first { it.positions.isEmpty() }
            assertEquals(2,b.state.value.positions.size)
            assertTrue(state.value.groups.single().followers.first().paused)
        }
        exercise(store = store) {
            assertTrue(state.value.groups.single().followers.first().paused)
            assertTrue(state.value.active.isEmpty())
        }
    }

    @Test fun activeLeaderBlockedAtCapExistingFollowerCanStillExit() = runBlocking {
        exercise { runtime ->
            val g = group(a,b)
            arm(g,10)
            a.fill(100)
            b.state.first { it.positions.isNotEmpty() }
            val guard = runtime.accountRisk.guard(a,a)
            assertFalse(guard.placeOrder("too-large",OrderRequest(tdv.symbol,Side.BUY,OrderKind.MARKET,1000)).accepted)
            a.fill(1100)
            state.first { it.status[a.key]?.contains("仅管理持仓") == true }
            assertEquals(100L,b.net)
            a.fill(0)
            b.state.first { it.positions.isEmpty() }
            assertEquals(1,b.sent.size)
        }
    }

    @Test fun membershipLocksSurvivePauseAndRejoiningRequiresDisabledRisk() = runBlocking {
        exercise { runtime ->
            val g = group(a,b)
            arm(g,10)
            stopTeam()
            val risk = runtime.accountRisk
            assertNotNull(risk.configureCooldown(b,b.key.account,10,false))
            val guard = risk.guard(b,b)
            assertFalse(guard.placeOrder("manual",OrderRequest(rith.symbol,Side.BUY,OrderKind.MARKET,100)).accepted)
            remove(g.id)
            state.first { it.groups.isEmpty() }
            assertNull(risk.configureCooldown(b,b.key.account,10,false))
            save(g)
            state.first { it.message.contains("已设置交易风控") }
            assertTrue(state.value.groups.isEmpty())
        }
        Unit
    }

    @Test fun cycleOneFiveTenTwentyFollowersBothWaysWithoutPerTradeTrials() = runBlocking {
        for (size in listOf(1,5,10,20)) {
            for (leader in listOf(a,b)) {
                val peers = List(size) { account("peer$it",20, it % 2 == 0) }
                val set = listOf(leader) + peers
                checks.clear()
                exercise(set) {
                    arm(group(leader,*peers.toTypedArray()), if (leader == a) 20 else 10)
                    leader.fill(100)
                    peers.forEach { it.state.first { s -> s.positions.isNotEmpty() } }
                    leader.fill(0)
                    peers.forEach { it.state.first { s -> s.positions.isEmpty() } }
                    assertEquals(size + 1,checks.values.sum())
                    assertTrue(peers.all { it.sent.size == 1 })
                }
            }
        }
    }

    @Test fun delayedTrialCannotRearmAfterAPauseOrAnAccountFill() = runBlocking {
        exercise {
            val g = group(a,b)
            save(g)
            state.first { g in it.groups }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            b.onCheck = { entered.complete(Unit); release.await() }
            start(g.id)
            entered.await()
            pause(g.id)
            release.complete(Unit)
            state.first { "取消启动" in it.message }
            assertTrue(state.value.active.isEmpty())
            b.onCheck = { a.fill(100) }
            recheck(b.key)
            state.first { a.net == 100L && "试算上限" in it.message }
            start(g.id)
            state.first { "仍有持仓" in it.message }
            assertTrue(state.value.active.isEmpty())
            assertTrue(b.sent.isEmpty())
        }
    }

    @Test fun manualLimitReservationIsRevokedOnAChangedBrokerSnapshot() = runBlocking {
        exercise { runtime ->
            val g = group(a,b)
            arm(g,10)
            val policy = requireNotNull(runtime.accountRisk.copyPolicy.value)
            val req = OrderRequest(tdv.symbol,Side.BUY,OrderKind.MARKET,1000)
            val ticket = requireNotNull(policy.reserve(a,a,RiskCheck.Place(req)))
            assertTrue(ticket.validForSend())
            assertEquals(0L,policy.room(a,a,req))
            a.rest(a.price, 100)
            assertFalse(ticket.validForSend())
            ticket.finish(TradeResult(false,"revoked",outcome=CommandOutcome.NOT_SENT))
            assertEquals(900L,policy.room(a,a,req))
        }
    }

    @Test fun failedAuditWriteCannotOrphanAnExistingPosition() = runBlocking {
        val memory = MemorySnapshotStore()
        var failing = false
        val store = object : SnapshotStore by memory {
            override fun write(key: String, value: String) {
                if (key == "desktop-copy-v1" && failing) error("read only")
                memory.write(key,value)
            }
        }
        exercise(store = store) {
            arm(group(a,b),10)
            a.fill(100)
            b.state.first { it.positions.isNotEmpty() }
            failing = true
            a.fill(0)
            b.state.first { it.positions.isEmpty() }
            assertEquals(1,b.sent.size)
        }
    }

    @Test fun selectedTrialIsNotFirstQuoteAndEachExpiryHasItsOwnCache() = runBlocking {
        val g = group(a, b)
        val store = MemorySnapshotStore()
        a.loadContract("NQM7")
        b.loadContract("NQM27")
        a.loadContract("MNQM7")
        b.loadContract("MNQM27")
        val micro = CopyTrialSetup("MNQH7", mapOf(a.key to 10, b.key to 5))
        val mini = CopyTrialSetup("NQH7", micro.ratios)
        exercise(store = store) {
            save(g)
            state.first { g in it.groups }
            suspend fun review(setup: CopyTrialSetup): CopyLimit {
                start(g.id, setup)
                val active = state.first { g.id in it.active || it.message.startsWith("操作未完成") }
                assertTrue(g.id in active.active, active.message)
                val limit = active.limits.getValue(g.id)
                stopTeam()
                return limit
            }
            val first = review(micro)
            assertEquals(2, first.miniMax)
            assertEquals(10, first.microMax)
            assertEquals(listOf("MNQH7"), a.probes)
            assertEquals(listOf("MNQH27"), b.probes)
            assertEquals(1, review(micro.copy(ratios = g.members().associateWith { 10 })).miniMax)
            assertEquals(50, review(mini).microMax)
            review(CopyTrialSetup("NQM7", mini.ratios))
            review(micro)
            assertEquals(listOf("MNQH7", "NQH7", "NQM7"), a.probes)
            assertEquals(listOf("MNQH27", "NQH27", "NQM27"), b.probes)
        }
        exercise(store = store) {
            assertEquals(micro, state.value.trialSetups[g.id])
            start(g.id, mini)
            state.first { g.id in it.active }
            assertEquals(mapOf("A" to 3, "B" to 3), checks)
        }
    }

    @Test fun selectedPairLimitsLeaderEntryChangesReversalAndExternalFillsUntilPause() = runBlocking {
        a.instruments += tdv.copy(symbol = "ESH7")
        b.instruments += rith.copy(symbol = "ESH27")
        b.market.value = b.market.value.copy(quotes = b.market.value.quotes + ("ESH27" to Quote(b.price, b.price, 100)))
        exercise { runtime ->
            val g = group(a,b)
            arm(g,10)
            val policy = assertNotNull(runtime.accountRisk.copyPolicy.value)
            val guard = runtime.accountRisk.guard(a,a)
            val req = OrderRequest("ESH7", Side.BUY, OrderKind.MARKET, 100)
            for (symbol in listOf("ESH7", "NQM7", "MNQH8", "NQH37", "@NQ")) {
                val entry = req.copy(symbol = symbol)
                assertEquals(0L, policy.room(a, a, entry))
                assertContains(assertNotNull(runtime.accountRisk.copyRefusal(a,a,RiskCheck.Place(entry))), "MNQH7")
                assertFalse(guard.placeOrder("blocked", entry).accepted)
                assertFalse(guard.placeOrder("blocked-limit", entry.copy(kind = OrderKind.LIMIT, entryPrice = a.price)).accepted)
            }
            assertNull(policy.room(c, c, req))
            assertEquals(1000L, policy.room(a, a, req.copy(symbol = "MNQH7")))
            a.fill(100, symbol = req.symbol)
            val sell = req.copy(side = Side.SELL)
            assertFails { policy.reserve(a, a, RiskCheck.Place(req)) }
            assertFails { policy.reserve(a, a, RiskCheck.Place(sell.copy(lotsHundredths = 200))) }
            val reduction = assertNotNull(policy.reserve(a, a, RiskCheck.Place(sell)))
            assertTrue(reduction.validForSend())
            a.fill(100)
            b.state.first { it.positions.isNotEmpty() }
            assertEquals(setOf("NQH7"), state.value.bound[a.key])
            assertEquals(listOf("NQH27"), b.sent.map { it.symbol })
            a.fill(0, symbol = req.symbol)
            assertFalse(reduction.validForSend())
            val outside = PendingOrder("outside", req.copy(kind = OrderKind.LIMIT, entryPrice = a.price), 0)
            a.state.value = a.state.value.copy(orders = a.state.value.orders + outside)
            assertFails { policy.reserve(a, a, RiskCheck.Change("outside", a.price, 200)) }
            assertFails { policy.reserve(a, a, RiskCheck.Change("outside", a.price, null)) }
            stopTeam()
            assertNull(policy.room(a, a, req))
            assertNull(policy.reserve(a, a, RiskCheck.Place(req)))
            assertNull(runtime.accountRisk.copyRefusal(a,a,RiskCheck.Place(req)))
        }
    }

    @Test fun invalidSetupOrOutOfScopeWorkingOrderStopsBeforeAnyProbe() = runBlocking {
        exercise {
            val g = group(a, b)
            val selected = CopyTrialSetup("NQH7", g.members().associateWith { 10 })
            save(g)
            state.first { g in it.groups }
            suspend fun blocked(setup: CopyTrialSetup) {
                val logs = state.value.logs
                start(g.id, setup)
                val after = state.first { it.logs != logs }
                assertContains(after.message, "操作未完成")
                assertTrue(after.active.isEmpty())
                assertTrue(checks.isEmpty())
            }
            blocked(selected.copy(symbol = ""))
            blocked(selected.copy(contract = "NQH2037"))
            blocked(selected.copy(ratios = mapOf(a.key to 10)))
            blocked(selected.copy(ratios = mapOf(a.key to 10,b.key to 101)))
            a.rest(a.price)
            val order = a.state.value.orders.single()
            a.state.value = a.state.value.copy(orders = listOf(order.copy(request = order.request.copy(symbol = "MNQM7"))))
            blocked(selected)
            assertContains(state.value.message, "MNQM7")
            a.rest(a.price)
            start(g.id, selected)
            val limit = state.first { g.id in it.active }.limits.getValue(g.id)
            assertEquals(9, limit.miniRemaining)
            assertEquals(90, limit.microRemaining)
            assertTrue(b.sent.isEmpty())
        }
    }

    @Test fun miniAndMicroInflightOrdersShareTheTightestAccountBudget() = runBlocking {
        exercise { runtime ->
            val g = group(a,b)
            save(g)
            state.first { g in it.groups }
            start(g.id, CopyTrialSetup("NQH7", mapOf(a.key to 10, b.key to 5)))
            state.first { g.id in it.active }
            val policy = assertNotNull(runtime.accountRisk.copyPolicy.value)
            val mini = OrderRequest("NQH7", Side.BUY, OrderKind.MARKET, 900)
            val micro = mini.copy(symbol = "MNQH7", lotsHundredths = 500)
            val first = assertNotNull(policy.reserve(a,a,RiskCheck.Place(mini)))
            assertEquals(500L, policy.room(a,a,micro))
            assertFails { policy.reserve(a,a,RiskCheck.Place(micro.copy(lotsHundredths = 600))) }
            val second = assertNotNull(policy.reserve(a,a,RiskCheck.Place(micro)))
            assertEquals(0L, policy.room(a,a,mini))
            assertEquals(0L, policy.room(a,a,micro))
            second.finish(TradeResult(false,"not sent",outcome = CommandOutcome.NOT_SENT))
            assertEquals(100L, policy.room(a,a,mini))
            first.finish(TradeResult(false,"not sent",outcome = CommandOutcome.NOT_SENT))
            assertEquals(5000L, policy.room(a,a,micro))
            assertEquals(mapOf("A" to 1, "B" to 1), checks)
        }
    }

    @Test fun legacyUnscopedLimitsCannotAuthorizeANewContract() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a,b)
        val json = kotlinx.serialization.json.Json
        val members = g.members().map { key ->
            val env = if (key == a.key) BrokerEnvironment.REMOTE_DEMO else BrokerEnvironment.RITHMIC_PAPER
            json.encodeToString(StoredCopyLimit.serializer(), StoredCopyLimit(key, env, CopyCapacity(99,"old",1)))
        }
        store.write("desktop-copy-v1", """{"groups":[${json.encodeToString(CopyGroup.serializer(), g)}],"limits":$members}""")
        exercise(store = store) {
            assertTrue(state.value.capacities.isEmpty())
            arm(g,10)
            assertEquals(mapOf("A" to 1, "B" to 1), checks)
        }
    }
}
