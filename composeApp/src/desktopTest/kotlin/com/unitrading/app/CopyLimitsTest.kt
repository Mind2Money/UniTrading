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
        assertEquals(CopyLimit(10,5,3,0,2,setOf(b.key)),g.limit(cache, snapshot,0))
        val ledger = CopyReservations()
        val first = RiskCheck.Place(order.copy(lotsHundredths = 200))
        val receipt = ledger.reserve(a.key,snapshot,10,first) {}
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
        assertFails { ledger.reserve(a.key,snapshot,10,first) {} }
        receipt!!.finish(TradeResult(true,"accepted","next"))
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
        val received = snapshot.copy(orders = snapshot.orders + PendingOrder("next", first.request, 0))
        assertEquals(0L, ledger.outstanding(a.key,received))
        assertEquals(0,g.limit(cache,received,0)?.remaining)
        assertFails { ledger.reserve(a.key,received,10,RiskCheck.Change("working",a.price,400)) {} }
        assertNull(ledger.reserve(a.key,received,10,RiskCheck.Change("working",a.price,200)) {})
        assertNull(ledger.reserve(a.key,received,10,RiskCheck.Place(order.copy(side=Side.SELL,kind=OrderKind.MARKET))) {})
        ledger.reserve(a.key,snapshot,10,first) {}!!.finish(null)
        assertEquals(200L, ledger.outstanding(a.key,snapshot))
    }

    @Test fun onlyConfirmedLowCapCanReplaceUnknownAndOnlyRequestedAccountIsChecked() = runBlocking {
        b.instruments = emptyList()
        exercise {
            val g = group(a,b)
            save(g)
            state.first { g in it.groups }
            start(g.id)
            state.first { it.message.contains("没有可试算") }
            assertTrue(state.value.active.isEmpty())
            confirmLimit(b.key, 4)
            state.first { it.capacities[b.key]?.max == 4 }
            arm(g,4)
            stopTeam()
            a.capacity = 900
            recheck(a.key)
            state.first { it.capacities[a.key]?.max == 9 }
            assertEquals(mapOf("A" to 2), checks)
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
}
