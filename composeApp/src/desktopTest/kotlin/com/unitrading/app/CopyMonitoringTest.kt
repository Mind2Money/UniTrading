package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.*

class CopyMonitoringTest {
    private val leader = CopyAccount("tdv", "main")
    private val child = CopyAccount("rith", "child")
    private val f = CopyFollower(child, size = CopySize.RATIO, value = 1.5)
    private val group = CopyGroup("g", "desk", leader, followers = listOf(f))
    private val key = CopyRouteKey(child, "NQH27")
    private fun row(symbol: String, qty: Long) = CopyExposureRow(symbol, qty, 0, 1, true, true, false)
    private fun view(source: Long, target: Long): CopyView {
        fun book(r: CopyExposureRow) = CopyBook(if (r.net == 0L) emptyList() else listOf(r), true)
        return CopyView(groups = listOf(group), active = setOf(group.id),
            runningFollowers = mapOf(group.id to setOf(child)), routes = mapOf(key to CopyRouteState(CopyRouteMode.READY)),
            trialSetups = mapOf(group.id to CopyTrialSetup("NQH7", group.members().associateWith { 10 })),
            books = mapOf(leader to book(row("NQH7", source)), child to book(row("NQH27", target))))
    }

    @Test fun signedNetIsComparedPerDeliveryWithBrokerRoundingAndWithoutPendingOrPausedTrades() {
        val active = view(-500, -300)
        assertEquals(CopyDifference(-700, -300), active.difference(group, f, "NQH7"))
        assertNull(active.difference(group, f, "MNQH7"))
        assertNull(active.difference(group, f, "NQM7"))
        assertNull(active.difference(group, f.copy(paused = true), "NQH7"))
        assertNull(active.copy(waitingRoutes = setOf(key)).difference(group, f, key.symbol))
        assertNull(active.copy(busyRoutes = setOf(key)).difference(group, f, key.symbol))
        assertNull(active.copy(books = active.books + (leader to CopyBook())).difference(group, f, key.symbol))
        assertNull(active.copy(routes = mapOf(key to CopyRouteState(CopyRouteMode.STOPPED))).difference(group, f, key.symbol))
    }

    @Test fun alertsRequirePersistentMismatchButAConfirmedExitFailureEscalatesImmediately() {
        val filter = CopySignalFilter()
        val stale = view(0, 100)
        assertTrue(filter.update(stale, 0).isEmpty())
        assertTrue(filter.update(stale.copy(busyRoutes = setOf(key)), 3_000_000_000).isEmpty())
        assertTrue(filter.update(stale, 4_000_000_000).isEmpty())
        assertEquals(setOf(CopyAlert(key, CopyProblem.RESIDUAL)), filter.update(stale, 6_000_000_000))
        assertTrue(filter.update(view(0, 0), 7_000_000_000).isEmpty())
        val failed = stale.copy(routes = mapOf(key to CopyRouteState(CopyRouteMode.STOPPED, "平仓未确认")))
        assertTrue(filter.update(failed, 8_000_000_000).single().issue.urgent)
    }

    @Test fun partialLegShowsRemainingCoverageOnlyForLinkedOppositeOrders() {
        val broker = Sandbox(child, rith, BrokerEnvironment.RITHMIC_PAPER)
        broker.fill(200, tp = broker.price + 100)
        val snap = broker.state.value
        val partial = snap.copy(orders = snap.orders.map {
            if (it.role == OrderRole.TAKE_PROFIT) it.copy(filledLotsHundredths = 100) else it })
        val row = partial.copyBook(null).rows.single()
        assertEquals(100L, row.targetLots)
        assertEquals(200L, row.stopLots)
        assertFalse(row.covered)
        val other = snap.copy(orders = snap.orders.map { it.copy(positionId = "other") }).copyBook(null)
        assertNull(other.rows.single().stopLots)
    }

    @Test fun journalMigratesOrdersPrunesAndOnlyRewritesModifiedPages() {
        val memory = MemorySnapshotStore()
        var writes = 0
        val store = object : SnapshotStore by memory {
            override fun write(key: String, value: String) { writes++; memory.write(key, value) }
        }
        val now = 1_800_000_000_000L
        val journal = CopyJournal(store)
        journal.load(listOf("prior"), 1000, now)
        repeat(1200) { journal.add(CopyEvent(now, "event-$it")) }
        assertEquals(0, writes)
        journal.flush(1000, now)
        assertEquals(1000, journal.snapshot.size)
        assertEquals("event-200", journal.snapshot.last().message)
        assertEquals("event-1199", journal.snapshot.first().message)
        val before = writes
        journal.flush(1000, now)
        assertEquals(before, writes)
        journal.add(CopyEvent(now, "latest"))
        journal.flush(1000, now)
        assertTrue(writes - before <= 2)
        val restored = CopyJournal(store)
        restored.load(emptyList(), 1000, now)
        assertEquals(journal.snapshot, restored.snapshot)
        restored.flush(1000, now + 31L * 86_400_000)
        assertTrue(restored.snapshot.isEmpty())
        assertTrue(memory.keys().isEmpty())
    }

    @Test fun failedLogFlushIsRetriedWithoutDuplicatingOrReordering() {
        var unavailable = true
        val backing = MemorySnapshotStore()
        val journal = CopyJournal(object : SnapshotStore by backing {
            override fun write(key: String, value: String) {
                if (unavailable) error("storage full")
                backing.write(key, value)
            }
        })
        journal.load(listOf("old"), 1000)
        journal.add(CopyEvent(System.currentTimeMillis(), "new"))
        assertFails { journal.flush(1000) }
        unavailable = false
        journal.flush(1000)
        val reload = CopyJournal(backing)
        reload.load(emptyList(), 1000)
        assertEquals(listOf("new", "old"), reload.snapshot.map { it.message })
    }

    @Test fun statisticsUseFinalReceiptsOnlyAndExactNearestRank() {
        fun fill(n: Int) = CopyReceipt("master-$n", "fill-$n", "order-$n", 100, 100,
            n.toLong(), 0, 0, 0, 0, null)
        val rows = (1..20).map { CopyEvent(100, "ok", CopyEventKind.FILL, "g", child, key.symbol, fill(it)) } +
            CopyEvent(100, "partial", receipt = fill(999).copy(cumulative = 50)) +
            CopyEvent(100, "miss", CopyEventKind.SKIP, "g", child, key.symbol, masterFill = "last")
        assertEquals(CopyStats(10, 19, 20, 1, 20), rows.copyStats())
        assertTrue(rows.first().matches("nqh27 master-1", false))
        assertTrue(rows.last().matches("child last", true))
        assertFalse(rows.first().matches("child", true))
    }

    @Test fun completedActionsAndConfirmedMissesExcludeDuplicatesRepairsAndPendingResults() {
        val fill = CopyReceipt("lead", "child1", "ticket", 100, 300, 15, 0, 1, 3, 11, -1.0,
            CopyOperation.OPEN, listOf("lead", "lead2"), quantity = 100)
        val partial = CopyEvent(100, "a", CopyEventKind.FILL, group.id, child, key.symbol, fill)
        val final = partial.copy(receipt = fill.copy(childFill = "child2", cumulative = 300, quantity = 200, driftTicks = 3.0))
        val skip = CopyEvent(100, "late", CopyEventKind.SKIP, group.id, child, key.symbol,
            masterFill = "second", reason = CopySkip.DELAY, action = CopyOperation.ADD)
        val repair = partial.copy(receipt = fill.copy(requested = 100), action = CopyOperation.REPAIR)
        val rows = listOf(partial, final, final, skip, skip, repair)
        val stats = rows.quality()
        assertEquals(50.0, stats.success)
        assertEquals(2.0, stats.meanAdverse)
        assertEquals(3.0, stats.maxAdverse)
        assertEquals(mapOf(CopySkip.DELAY to 1), stats.reasonCounts)
        assertTrue(partial.matches("lead2", false))
        assertNull(listOf(repair, partial).quality().success)
    }

    @Test fun compareActualNetOnlyWithBothExecutionLinksForTheRightAccountAndExpiry() {
        fun trade(id: String, code: String, amount: Long) : ClosedTrade {
            val open = Execution("$id-a", code, Side.BUY, 100, 1000, 1, "open")
            val close = open.copy(id = "$id-b", side = Side.SELL, timeMs = 2, orderId = "close")
            return ClosedTrade(id, "p", code, Side.BUY, 100, 1000, 1020, 1, 2, amount, "",
                evidence = TradeEvidence(open, close, TradeMatch.TDV_PAIR))
        }
        fun event(leg: String, at: Long) = CopyEvent(at, "", CopyEventKind.FILL, group.id, child, key.symbol,
            CopyReceipt("a-$leg", "b-$leg", "o", 100, 100, 1, 0, 0, 0, 1, 0.0, sources = listOf("a-$leg"),
                masterTime = at, childTime = at), leader = leader)
        val entries = listOf(event("a", 1), event("b", 2))
        val source = trade("a", "NQH7", 3000000L)
        val dest = trade("b", "NQH27", 2500000L)
        val trades = mapOf(leader to listOf(source), child to listOf(dest, dest, trade("external", "NQH27", 6000000L)))
        assertEquals(-500000L, entries.matchedNet(leader, child, trades)?.difference)
        assertNull(entries.drop(1).matchedNet(leader, child, trades))
        assertNull(entries.matchedNet(leader, child, trades + (child to listOf(dest.copy(netPnlMicros = null)))))
        assertNull(entries.matchedNet(leader, child, trades + (child to listOf(trade("b", "MNQH27", 2500000L)))))
    }

    @Test fun disconnectedFollowerNeverRejoinsOrClosesOnItsOwn() = runBlocking {
        val a = Sandbox(leader, tdv, BrokerEnvironment.REMOTE_DEMO)
        val b = Sandbox(child, rith, BrokerEnvironment.RITHMIC_PAPER)
        val other = Sandbox(CopyAccount("tdv2", "C"), tdv, BrokerEnvironment.REMOTE_DEMO)
        val g = group.copy(followers = listOf(f.copy(size = CopySize.SAME), CopyFollower(other.key)))
        val setup = CopyTrialSetup(tdv.symbol, g.members().associateWith { 10 })
        val lock = Files.createTempFile("copy-review", ".lock")
        val store = MemorySnapshotStore()
        val ctrl = CopyController(TradingRuntime(store, listOf(a,b,other)), store, lock)
        try {
            withTimeout(15000) {
                val state = ctrl.state
                state.first { it.accounts.size == 3 }
                ctrl.save(g)
                state.first { g in it.groups }
                ctrl.start(g.id, setup)
                state.first { it.routes.size == 4 }
                a.fill(100)
                state.first { v -> v.events.any { it.receipt != null && it.account == child } }
                val online = b.market.value
                b.market.value = online.copy(connected = false)
                state.first { child in it.disconnects && child !in it.runningFollowers[g.id].orEmpty() }
                a.fill(0)
                other.state.first { it.positions.isEmpty() }
                b.market.value = online
                val reviewed = state.first { it.books[child]?.rows?.singleOrNull()?.net == 100L &&
                    it.books[leader]?.rows?.isEmpty() == true && it.disconnects.containsKey(child) }
                assertEquals(100L, reviewed.disconnects.getValue(child).follower.rows.single().net)
                ctrl.setFollowerPaused(g.id, child, false, reviewed)
                state.first { it.message.startsWith("操作未完成") }
                assertEquals(100L, b.net)
                b.fill(0, "outside")
                val flat = state.first { it.disconnects[child]?.newFills?.isNotEmpty() == true &&
                    it.books[child]?.rows?.isEmpty() == true }
                assertTrue(child !in flat.runningFollowers[g.id].orEmpty())
                ctrl.setFollowerPaused(g.id, child, false, flat)
                state.first { child in it.runningFollowers[g.id].orEmpty() && child !in it.disconnects }
                assertEquals(1, b.sent.size)
                a.fill(100)
                b.state.first { it.positions.isNotEmpty() }
                assertEquals(2, b.sent.size)
            }
        } finally { ctrl.close(); Files.deleteIfExists(lock) }
    }
}
