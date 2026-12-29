package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.*
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

class AnalyticsLedgerTest {
    private val broker = BrokerDescriptor("rithmic-test-1", "Test", "", environment = BrokerEnvironment.RITHMIC_TEST)
    private val scope = LedgerAccount(broker, "Login", "A")
    private val date = LocalDate(2026, 12, 1)
    private val end = date.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
    private val entry = Execution("IN-5", "MNQH7", Side.BUY, 300, 10200, end - 100, "BUY-12")
    private val exit = Execution("OUT-7", "MNQH7", Side.SELL, 100, 10210, end, "SELL-24")
    private val other = exit.copy(id = "OUT-8", lotsHundredths = 200, timeMs = end + 300)
    private val close = ClosedTrade("row-1", "P", "MNQH7", Side.BUY, 100, entry.price, exit.price,
        entry.timeMs, end, null, "test", 1000, null, true, TradeEvidence(entry, exit, TradeMatch.RITHMIC_FIFO))
    private val second = close.copy(id = "row-2", closedAtMs = other.timeMs, lotsHundredths = 200, feesMicros = 2,
        netPnlMicros = 1998, grossPnlMicros = 2000, evidence = TradeEvidence(entry, other, TradeMatch.RITHMIC_FIFO))
    private val rows = listOf(close, second)
    private val snap = AccountSnapshot("A", 0, 0, trades = rows, executions = listOf(entry, exit, other))

    private fun ledger(snapshot: AccountSnapshot? = snap, trades: List<ClosedTrade> = rows) =
        analyticsLedger(scope, snapshot, trades, null, date, TimeZone.UTC)

    @Test fun bothLegsAndOneToManyOrdersSurviveMonthBoundaryAndDuplicateReplay() {
        val data = ledger(snap.copy(executions = snap.executions + exit))
        assertEquals(3, data.fills.size)
        assertEquals(2, data.orders.size)
        assertTrue(data.issues.isEmpty())
        assertEquals(2, data.orders.single { it.key.orderId == "SELL-24" }.fills.size)
        val original = data.fills.single { it.fill == entry }
        assertEquals(300L, original.allocated)
        assertEquals(rows, original.closes)
        for (q in listOf("buy-12", "SELL-24", "IN-5", "OUT-7", "row-1", "MNQH7")) assertTrue(close.matches(q))
        assertFalse(close.matches("OUT-8"))
        assertEquals(1, tradeStatistics(rows).known)
        assertEquals(1998L, tradeStatistics(rows).netMicros)
    }

    @Test fun sameTimeOrSimilarIdNeverCreatesAnAssociation() {
        val isolated = other.copy(id = "OUT-70", timeMs = exit.timeMs, orderId = "SELL-240")
        val review = ledger(snap.copy(executions = listOf(isolated), trades = emptyList()), emptyList())
        assertEquals(FillIssue.NET_MISMATCH, review.issues.single().issue)
        assertTrue(review.fills.single().closes.isEmpty())
        assertNull(tradeStatistics(emptyList()).netMicros)
        val tdv = scope.copy(broker = broker.copy(environment = BrokerEnvironment.REMOTE_DEMO))
        val one = analyticsLedger(tdv, snap.copy(executions = listOf(isolated)), emptyList(), null, null, TimeZone.UTC)
        assertEquals(FillIssue.NO_PAIR, one.issues.single().issue)
        val unknown = ledger(snap.copy(executions = listOf(isolated.copy(sideKnown = false))), emptyList())
        assertEquals(FillIssue.UNKNOWN_SIDE, unknown.issues.single().issue)
    }

    @Test fun openRemainderIsNotAnotherCloseOrMissingEntry() {
        val holding = Position("P", entry.symbol, Side.BUY, 200, entry.price, entry.timeMs, marginMicros = 0)
        val partial = snap.copy(executions = listOf(entry, exit), trades = listOf(close), positions = listOf(holding))
        val result = ledger(partial, listOf(close))
        assertTrue(result.issues.isEmpty())
        assertEquals(100L, result.fills.single { it.fill == entry }.allocated)
        assertEquals(FillIssue.INCOMPLETE, ledger(partial.copy(holdingsComplete = false), listOf(close)).issues.single().issue)
        val wrong = ledger(partial.copy(positions = emptyList()), listOf(close))
        assertTrue(wrong.issues.isNotEmpty())
        assertTrue(wrong.issues.all { it.issue == FillIssue.NET_MISMATCH })
    }

    @Test fun conflictingRawEvidenceDoesNotAllocateAndSymbolsAreIsolated() {
        val conflict = ledger(snap.copy(executions = snap.executions + exit.copy(price = 99)))
        val bad = conflict.issues.single { it.fill.id == exit.id }
        assertEquals(FillIssue.CONFLICT, bad.issue)
        assertNull(bad.allocated)
        val another = exit.copy(symbol = "MESH7")
        val selected = analyticsLedger(scope, snap.copy(executions = snap.executions + another), rows, another.symbol, date, TimeZone.UTC)
        assertEquals(another, selected.fills.single().fill)
        assertTrue(selected.fills.single().closes.isEmpty())
        assertTrue(ledger(snap.copy(accountId = "B")).orders.isEmpty())
    }

    @Test fun workingOrderWithoutExecutionRemainsAnOrderOnly() {
        val order = PendingOrder("working", OrderRequest("MNQH7", Side.BUY, OrderKind.LIMIT, 100, 10100), end)
        val result = ledger(snap.copy(orders = listOf(order), executions = emptyList(), trades = emptyList()), emptyList())
        assertEquals(order, result.orders.single().pending)
        assertTrue(result.fills.isEmpty())
        assertTrue(result.issues.isEmpty())
    }

    @Test fun oldCacheAndNewEvidenceCoexistAndStayWithinOneLoginAndAccount() = runTest {
        val legacy = close.copy(evidence = null)
        val oldJson = Json.encodeToString(legacy)
        assertFalse(oldJson.contains("evidence"))
        assertNull(Json.decodeFromString<ClosedTrade>(oldJson).evidence)
        assertFalse(legacy.matches(entry.orderId))
        val store = MemorySnapshotStore()
        val clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(end + 1000) }
        val cache = AnalyticsTradeCache(store, clock)
        cache.update("login-a", "A", listOf(legacy))
        cache.update("login-b", "A", listOf(close, second))
        cache.update("login-b", "B", listOf(legacy))
        val reopened = AnalyticsTradeCache(store, clock)
        reopened.prune()
        assertEquals(rows, reopened.rows.value.getValue("login-b").getValue("A"))
        assertEquals(listOf(legacy), reopened.rows.value.getValue("login-a").getValue("A"))
        assertEquals(listOf(legacy), reopened.rows.value.getValue("login-b").getValue("B"))
        val upgraded = mergeAnalyticsTrades(listOf(legacy.copy(netPnlMicros = 990, feesMicros = 10)), listOf(close)).single()
        assertEquals(close.evidence, upgraded.evidence)
        assertEquals(990L, upgraded.netPnlMicros)
        assertEquals(3, ledger(null, rows).fills.size)
    }
}
