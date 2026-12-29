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
        val before = state.value.logs
        pause("team")
        // pause publishes the stopped state before writing the log. A new test controller
        // using the same store must wait for that write to finish before it reads the snapshot.
        state.first {
            it.active.isEmpty() && it.logs != before && it.message.isNotEmpty() &&
                it.logs.firstOrNull()?.endsWith(it.message) == true
        }
    }

    @Test fun corruptLimitsPreserveMembershipAndManualCapButNeverCountAsFresh() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a, b)
        exercise(store = store) {
            arm(g, 10)
            stopTeam()
            confirmLimit(b.key, 3)
            state.first { it.capacities[b.key]?.max == 3 }
        }
        store.write("desktop-copy-limits-v2", "{broken")
        exercise(store = store) { runtime ->
            val view = state.value
            assertTrue(g in view.groups && view.active.isEmpty())
            assertTrue(runtime.accountRisk.copyPolicy.value!!.isFollower(b, b.key.account))
            assertEquals(3, view.capacities[b.key]?.ceilings?.manual)
            assertFalse(view.capacities[b.key]?.valid == true)
            recheck(b.key)
            state.first { it.capacities[b.key]?.valid == true }
            arm(g, 3)
        }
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
        val binding = CopyBinding(2, mapOf(b.key to CopyConstraint.SHARED))
        assertEquals(CopyLimit(10,5,3,0,2,setOf(b.key), usageDetail = CopyLimitDetail(1000L, binding, binding)),
            g.limit(cache, setup, snapshot, ledger))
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

    @Test fun unrelatedWebsiteEntryIsFlattenedWithoutChangingAnyOtherRouteOrProbing() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a,b,c)
        exercise(store = store) {
            arm(g,10)
            val probes = all.map { it.probes.size }
            a.fill(100)
            for (child in listOf(b,c)) child.state.first { it.positions.isNotEmpty() }
            b.fill(100,"website",symbol="ESH27")
            b.state.first { it.positions.singleOrNull()?.symbol == b.spec.symbol }
            assertEquals(100L, b.net)
            assertEquals(setOf(b.key, c.key), state.value.runningFollowers[g.id])
            a.fill(0)
            for (child in listOf(b,c)) child.state.first { it.positions.isEmpty() }
            assertFalse(state.value.groups.single().followers.first().paused)
            assertEquals(probes, all.map { it.probes.size })
        }
        exercise(store = store) {
            assertFalse(state.value.groups.single().followers.first().paused)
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

    @Test fun aliasesRequireAConfirmedUniqueExecutionContractWithoutQuoteFallback() {
        val alias = tdv.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = tdv.symbol, quoteSymbol = "NQM7")
        val setup = CopyTrialSetup(tdv.symbol, emptyMap(), continuousSymbol = alias.symbol)
        assertEquals(listOf(alias, tdv), listOf(alias, tdv).copyTrialChoices())
        for (catalog in listOf(listOf(alias), listOf(alias, alias, tdv), listOf(alias, tdv, tdv),
            listOf(alias.copy(tradeSymbol = null, quoteSymbol = tdv.symbol), tdv),
            listOf(alias.copy(tradeSymbol = "@NQ"), tdv), listOf(alias, tdv.copy(tickSize = 0)))) {
            assertFalse(setup.bindingCurrent(catalog))
            assertTrue(catalog.copyTrialChoices().none { it.isContinuous })
        }
        assertFalse(setup.allows("@NQ"))
        assertFalse(setup.allows("NQM7"))
    }

    @Test fun boundExpiryDrivesBothChannelsAndRebindingStillAllowsVerifiedExits() = runBlocking {
        for ((main, child) in listOf(a to b, d to c)) {
            val store = MemorySnapshotStore()
            val g = group(main, child)
            val alias = main.spec.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = main.spec.symbol)
            val other = child.spec.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = "NQM7")
            main.instruments += alias
            child.instruments += other
            val setup = CopyTrialSetup(main.spec.symbol, g.members().associateWith { 10 }, continuousSymbol = alias.symbol)
            exercise(listOf(main, child), store) { runtime ->
                save(g)
                state.first { g in it.groups && alias in it.trialContracts[main.key.broker].orEmpty() }
                start(g.id, setup)
                val armed = state.first { g.id in it.active || it.message.startsWith("操作未完成") }
                assertTrue(g.id in armed.active, armed.message)
                assertEquals(listOf(main.spec.symbol), main.probes)
                assertEquals(listOf(child.spec.symbol), child.probes)
                main.fill(100, withStop = false)
                child.state.first { it.positions.isNotEmpty() }
                assertEquals(listOf(child.spec.symbol), child.sent.map { it.symbol })
                val order = OrderRequest(main.spec.symbol, Side.BUY, OrderKind.MARKET, 100)
                val gate = assertNotNull(runtime.accountRisk.copyPolicy.value)
                val pending = assertNotNull(gate.reserve(main, main, RiskCheck.Place(order)))
                assertTrue(pending.validForSend())
                main.instruments = main.instruments - alias + alias.copy(tradeSymbol = null, quoteSymbol = main.spec.symbol)
                assertFalse(pending.validForSend())
                pending.finish(TradeResult(false, "not sent", outcome = CommandOutcome.NOT_SENT))
                assertEquals(COPY_BINDING_CHANGED, gate.entryRefusal(main, main, RiskCheck.Place(order)))
                assertNull(gate.entryRefusal(main, main, RiskCheck.Place(order.copy(side = Side.SELL))))
                main.fill(0)
                child.state.first { it.positions.isEmpty() }
                assertEquals(1, child.sent.size)
                stopTeam()
            }
            exercise(listOf(main, child), store) {
                assertEquals(setup, state.value.trialSetups[g.id])
                start(g.id, setup)
                val denied = state.first { it.message.contains(COPY_BINDING_CHANGED) || g.id in it.active }
                assertTrue(denied.active.isEmpty())
            }
        }
    }

    @Test fun multipleContractsShareOnePoolRouteEachFillOnceAndRestoreTheReviewedSet() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a, b)
        val alias = tdv.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = tdv.symbol)
        a.instruments += alias
        listOf("ESH7", "MESH7").forEach(a::loadContract)
        listOf("ESH27", "MESH27").forEach(b::loadContract)
        val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 }, continuousSymbol = alias.symbol,
            additional = listOf(CopyTrialContract("ESH7"), CopyTrialContract("MNQH7")))
        assertEquals(listOf("NQH7", "MNQH7", "ESH7", "MESH7"), setup.scope)
        b.onCheck = { b.capacity = if (b.probes.last() == "MNQH27") 2500 else 1000 }
        exercise(listOf(a, b), store) { runtime ->
            save(g)
            state.first { g in it.groups }
            start(g.id, setup)
            val live = state.first { g.id in it.active || it.message.startsWith("操作未完成") }
            assertTrue(g.id in live.active, live.message)
            assertEquals(listOf("NQH7", "ESH7", "MNQH7"), a.probes)
            assertEquals(listOf("NQH27", "ESH27", "MNQH27"), b.probes)
            val gate = assertNotNull(runtime.accountRisk.copyPolicy.value)
            fun room(symbol: String) = gate.room(a, a, OrderRequest(symbol, Side.BUY, OrderKind.MARKET, 100))
            assertEquals(200L, room("ESH7"))
            assertEquals(2000L, room("MNQH7"))
            assertEquals(0L, room("ESM7"))
            a.fill(100, withStop = false)
            b.state.first { it.positions.size == 1 }
            assertEquals(100L, room("ESH7"))
            val pending = assertNotNull(gate.reserve(a, a, RiskCheck.Place(OrderRequest("ESH7", Side.BUY, OrderKind.MARKET, 100))))
            assertEquals(0L, room("MNQH7"))
            pending.finish(TradeResult(false, "not sent", outcome = CommandOutcome.NOT_SENT))
            a.fill(100, symbol = "ESH7", withStop = false)
            b.state.first { it.positions.size == 2 }
            assertEquals(0L, room("MESH7"))
            assertEquals(listOf("NQH27", "ESH27"), b.sent.map { it.symbol })
            a.instruments = a.instruments - alias + alias.copy(tradeSymbol = "NQM7")
            a.fill(0, withStop = false)
            b.state.first { it.positions.size == 1 }
            assertEquals(0L, room("MNQH7"))
            assertEquals(100L, room("ESH7"))
            a.fill(0, symbol = "ESH7", withStop = false)
            b.state.first { it.positions.isEmpty() }
            assertEquals(2, b.sent.size)
            stopTeam()
        }
        a.instruments = a.instruments.filterNot { it.isContinuous } + alias
        exercise(listOf(a, b), store) {
            assertEquals(setup, state.value.trialSetups[g.id])
            val es = requireNotNull(copyDelivery("ESH7"))
            confirmLimit(b.key, 1, es)
            state.first { it.capacities[b.key]?.byContract?.get(es)?.max == 1 }
            assertEquals(10, state.value.capacities[b.key]?.max)
            recheck(b.key, es)
            state.first { it.capacities[b.key]?.byContract?.get(es)?.ceilings == CopyCeilings(10, 1, 1) &&
                it.message.contains("试算上限") }
            assertEquals(10, state.value.capacities[b.key]?.max)
            assertEquals(1, state.value.capacities[b.key]?.byContract?.get(es)?.max)
            start(g.id, setup)
            val live = state.first { g.id in it.active || it.message.startsWith("操作未完成") }
            assertTrue(g.id in live.active, live.message)
            assertEquals(3, a.probes.size)
            assertEquals(listOf("NQH27", "ESH27", "MNQH27", "ESH27"), b.probes)
        }
    }

    @Test fun multiContractLimitRequiresEveryTrialAndRetainsNativeRmsAndBalanceChecks() {
        val setup = CopyTrialSetup("NQH7", mapOf(b.key to 10), additional = listOf(CopyTrialContract("MESH7")))
        val first = CopyCapacity(3, "RMS", 1, unit = "Mini", liveBalanceMicros = 1,
            rms = CopyRms(10, 3, 20, 1, 9, 3))
        val second = CopyCapacity(22, "MESH7", 2, unit = "Micro", liveBalanceMicros = 2,
            rms = CopyRms(5, 2, 15, 2, 6, 3))
        val nq = setup.contract
        val mes = setup.additional.single().contract
        fun merged(vararg values: Pair<String, CopyCapacity>) = assertNotNull(setup.sharedCapacity(b.key, mapOf(*values)))
        assertFalse(merged(nq to first).valid)
        assertFalse(merged(nq to first, mes to second.copy(valid = false)).valid)
        val limit = merged(nq to first, mes to second)
        assertEquals(22, limit.max)
        assertNull(limit.liveBalanceMicros)
        assertEquals(2L, merged(nq to first.copy(liveBalanceMicros = 2), mes to second).liveBalanceMicros)
        val quota = assertNotNull(limit.quota(setup.symbol, 10))
        assertEquals(100L, quota.available(false, CopyLots()))
        assertEquals(600L, quota.available(true, CopyLots()))
        assertEquals(0L, quota.available(true, CopyLots(mini = 100, micro = 1000)))
        assertEquals(200L, quota.available(true, CopyLots(mini = 200)))
    }

    @Test fun duplicateOrUnresolvedContractStopsTheWholeStartBeforeAnyTrial() = runBlocking {
        val g = group(a, b)
        exercise(listOf(a, b)) {
            save(g)
            state.first { g in it.groups }
            val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 },
                additional = listOf(CopyTrialContract(tdv.symbol)))
            start(g.id, setup)
            state.first { "不能重复" in it.message }
            start(g.id, setup.copy(additional = listOf(CopyTrialContract("ESH7", continuousSymbol = "@ES"))))
            state.first { COPY_BINDING_CHANGED in it.message }
            assertTrue(state.value.active.isEmpty())
            assertTrue(a.probes.isEmpty() && b.probes.isEmpty())
        }
    }

    @Test fun bindingChangedDuringCapacityCheckCannotArmTheOldMonth() = runBlocking {
        val g = group(a, b)
        val alias = tdv.copy(symbol = "@NQ", isContinuous = true, tradeSymbol = tdv.symbol)
        a.instruments += alias
        b.onCheck = { a.instruments = a.instruments - alias + alias.copy(tradeSymbol = "NQM7") }
        exercise {
            save(g)
            state.first { g in it.groups }
            start(g.id, CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 }, continuousSymbol = "@NQ"))
            val checked = state.first { it.message.contains(COPY_BINDING_CHANGED) || it.active.isNotEmpty() }
            assertTrue(checked.active.isEmpty())
            assertTrue(b.sent.isEmpty())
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

    @Test fun removingManualLimitRequiresAnExplicitSuccessfulTrialAndPersistsAcrossRestart() = runBlocking {
        val store = MemorySnapshotStore()
        val g = group(a, b)
        val contract = requireNotNull(copyDelivery(tdv.symbol))
        exercise(store = store) {
            arm(g, 10)
            stopTeam()
            confirmLimit(b.key, 3, contract)
            state.first { it.capacities[b.key]?.ceilings == CopyCeilings(10, 3, 3) }
            b.capacity = 200
            recheck(b.key, contract)
            state.first { it.capacities[b.key]?.ceilings == CopyCeilings(2, 3, 2) }
            arm(g, 2)
            stopTeam()
        }
        exercise(store = store) {
            b.capacity = 1000
            recheck(b.key, contract)
            state.first { it.capacities[b.key]?.ceilings == CopyCeilings(10, 3, 3) }
            arm(g, 3)
            stopTeam()
            b.capacity = 0
            clearLimit(b.key, contract)
            state.first { "已保留手动上限" in it.message }
            assertEquals(3, state.value.capacities[b.key]?.ceilings?.manual)
        }
        exercise(store = store) {
            b.capacity = 1000
            clearLimit(b.key, contract)
            state.first { it.capacities[b.key]?.ceilings == CopyCeilings(10, null, 10) }
            arm(g, 10)
            assertEquals(mapOf("A" to 1, "B" to 5), checks)
        }
    }

    @Test fun legacyAndLiveManualLimitsSurviveBothRefreshModes() = runBlocking {
        val live = Sandbox(a.key, tdv, BrokerEnvironment.LIVE)
        val setup = CopyTrialSetup(tdv.symbol, mapOf(a.key to 10))
        val legacy = StoredCopyLimit(a.key, BrokerEnvironment.LIVE, CopyCapacity(3, "自定义", 1),
            brokerMax = 12, contract = setup.contract)
        val hints = OrderCapacityCache(MemorySnapshotStore())
        for (refresh in listOf(true, false)) {
            live.capacity = 700
            val saved = probeCopyLimit(a.key, live, live, hints, legacy, tdv, setup, liveRefresh = refresh)
            assertEquals(CopyCeilings(7, 3, 3), saved.forDisplay(tdv.symbol, 10).ceilings)
            assertEquals(3, saved.userCeiling)
        }
        val rms = StoredCopyLimit(b.key, BrokerEnvironment.RITHMIC_PAPER,
            CopyCapacity(3, "RMS", 1, unit = "Mini", rms = CopyRms(10, null, 24, null, 5, 3)),
            brokerMax = 3, contract = requireNotNull(copyDelivery("MNQH7")))
        assertEquals(CopyCeilings(24, null, 15), rms.forDisplay("MNQH7", 5).ceilings)
    }

    @Test fun preciseSharedPoolDoesNotDropMicroRemaindersOrLosePerProductBottlenecks() {
        val g = group(a, b)
        val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 },
            additional = listOf(CopyTrialContract("MESH7")))
        for (micro in listOf(8, 22)) {
            val cache = g.members().associateWith { key ->
                requireNotNull(setup.sharedCapacity(key, mapOf(
                    setup.contract to CopyCapacity(9, "NQ", 1, unit = "Mini"),
                    setup.additional.single().contract to CopyCapacity(micro, "MES", 1, unit = "Micro"))))
            }
            val limit = assertNotNull(g.limit(cache, setup, a.state.value, CopyReservations()))
            assertEquals(micro / 10, limit.miniMax)
            assertEquals(micro, limit.microMax)
            assertEquals(micro * 100L, limit.usageDetail?.pool)
        }
        val cache = mapOf(
            a.key to CopyCapacity(20, "RMS", 1, unit = "Mini", rms = CopyRms(10, null, 19, null, null, 20)),
            b.key to CopyCapacity(15, "RMS", 1, unit = "Mini", rms = CopyRms(10, null, null, 1, null, 15)))
        val limit = assertNotNull(g.limit(cache, setup, a.state.value, CopyReservations()))
        assertEquals(CopyBinding(1, mapOf(b.key to CopyConstraint.TICKET)), limit.usageDetail?.mini)
        assertEquals(CopyBinding(19, mapOf(a.key to CopyConstraint.PRODUCT)), limit.usageDetail?.micro)
    }

    @Test fun onlyMatchedQuantityDenialsInvalidateTheRelevantTrials() {
        fun trial(symbol: String) = StoredCopyLimit(a.key, BrokerEnvironment.REMOTE_DEMO,
            CopyCapacity(4, "TDV", 1), contract = requireNotNull(copyDelivery(symbol)))
        val nq = trial("NQH7")
        val mnq = trial("MNQH7")
        val es = trial("ESH7")
        val saved = listOf(nq, es)
        assertEquals(saved, copyDenial("MaxTotalPosLimitReached").affected(saved, "NQH7"))
        assertEquals(listOf(nq), copyDenial("Tradovate 拒绝：MaxPosLimitReached").affected(saved, "MNQH27"))
        assertEquals(listOf(mnq), copyDenial("MaxOrderQtyLimitReached").affected(saved + mnq, "MNQH27"))
        assertEquals(emptyList(), copyDenial("MaxPosLimitReached").affected(saved, "NQM7"))
        for (message in listOf("Invalid limit price", "SessionClosed", "HTTP 429 rate limit", "market closed",
            "委托结果不明，已保留在途额度", "未返回订单编号", "网络异常", "other limit")) {
            assertTrue(copyDenial(message).affected(saved, "NQH7").isEmpty(), message)
        }
        assertFalse(copyDenial("Invalid limit price").manage)
        assertTrue(copyDenial("other limit").manage)
        assertTrue(copyDenial("委托结果不明 · MaxTotalPosLimitReached").affected(saved, "NQH7").isEmpty())
    }

    @Test fun rejectedMicroInvalidatesOnlyThePairedTrialWithoutRecheckingOtherProducts() = runBlocking {
        val g = group(a, b)
        listOf("ESH7", "MESH7").forEach(a::loadContract)
        listOf("ESH27", "MESH27").forEach(b::loadContract)
        val setup = CopyTrialSetup("NQH7", g.members().associateWith { 10 },
            additional = listOf(CopyTrialContract("ESH7")))
        exercise(listOf(a, b)) {
            save(g)
            state.first { g in it.groups }
            start(g.id, setup)
            state.first { g.id in it.active }
            b.result = TradeResult(false, "MaxPosLimitReached")
            a.fill(100, symbol = "MNQH7", withStop = false)
            val view = state.first { it.capacities[b.key]?.valid == false }
            val scoped = view.capacities.getValue(b.key).byContract
            assertFalse(scoped.getValue(setup.contract).valid)
            assertTrue(scoped.getValue(setup.additional.single().contract).valid)
            assertTrue(view.capacities.getValue(a.key).valid)
            assertEquals(listOf("MNQH27"), b.sent.map { it.symbol })
            assertEquals(mapOf("A" to 2, "B" to 2), checks)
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
