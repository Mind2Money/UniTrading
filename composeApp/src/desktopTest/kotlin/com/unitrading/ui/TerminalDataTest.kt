package com.unitrading.ui

import com.unitrading.app.AccountRiskController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.*
import com.unitrading.demo.DemoBroker
import com.unitrading.demo.DemoConfigs
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

class TerminalDataTest {
    private val broker = OfflineOrderBroker()
    private val spec = broker.spec
    private val catalog = broker.instruments.associateBy { it.symbol }
    private val long = Position("long", spec.symbol, Side.BUY, 300, 549_950, 1L, marginMicros = 0)
    private val short = long.copy(id = "short", symbol = broker.other.symbol, side = Side.SELL, lotsHundredths = 100)
    private val account = AccountSnapshot("100", 0, positions = listOf(long, short))
    private val sl = PendingOrder("s", OrderRequest(spec.symbol, Side.SELL, OrderKind.STOP, 300, 548000), 1L,
        role = OrderRole.STOP_LOSS, positionId = long.id)
    private val tp = sl.copy(id = "t", role = OrderRole.TAKE_PROFIT,
        request = sl.request.copy(kind = OrderKind.LIMIT, entryPrice = 553000))
    private fun rows(a: AccountSnapshot = account, market: MarketSnapshot = broker.market.value, local: Boolean = false) =
        terminalRows(a, terminalOrders(a), catalog, market, local)

    @Test fun protectionCoverageDoesNotDoubleCountOrInventOwnership() {
        fun coverage(vararg orders: PendingOrder) = rows(account.copy(orders = orders.toList())).first().exitCoverage()
        assertEquals(300L, coverage(sl, tp)?.paired)
        assertEquals(ExitCoverage(100, 300), coverage(sl.copy(request = sl.request.copy(lotsHundredths = 100)), tp))
        assertEquals(ExitCoverage(300, 0), coverage(sl))
        assertEquals(0L, coverage(sl)?.paired)
        assertNull(coverage(sl.copy(filledLotsHundredths = 50), tp))
        assertNull(coverage(sl.copy(positionId = null), tp))
        assertNull(coverage(sl.copy(request = sl.request.copy(lotsHundredths = 400)), tp))
        val levels = account.copy(positions = listOf(long.copy(stopLoss = 548000, takeProfit = 553000)))
        assertNull(rows(levels).single().exitCoverage())
        assertFalse(rows(levels).single().localDemo)
        val demo = rows(levels, local = true).single()
        assertTrue(demo.localDemo)
        assertEquals(300L, demo.exitCoverage()?.paired)
    }

    @Test fun quotesUseTheExecutableSideAndKeepTheLastTradeSeparate() {
        val quotes = broker.market.value.quotes.mapValues { it.value.copy(lastTrade = 550_100) }
        val (one, two) = rows(market = MarketSnapshot(quotes))
        assertEquals(550_100L, one.last)
        assertEquals(550_000L, one.mark)
        assertEquals(550_025L, two.mark)
        assertEquals(7_500_000L, one.pnl)
        assertEquals(-3_750_000L, two.pnl)
        assertEquals(200L, one.ticks)
        assertEquals(-300L, two.ticks)
        val totals = terminalSummary(listOf(one, two), emptyList(), emptyList(), emptyList(), TerminalSection.POSITIONS, catalog)
        assertEquals(3_750_000L, totals.amount)
        assertEquals(400L, totals.quantity)
        assertEquals(300L, totals.buys)
    }

    @Test fun onlyUnambiguousWorkingOrdersCountAsRemoteProtection() {
        fun state(vararg exits: PendingOrder) = rows(account.copy(orders = exits.toList())).first().state
        assertEquals(ExitState.NONE, state())
        assertEquals(ExitState.STOP, state(sl))
        assertEquals(ExitState.TARGET, state(tp))
        assertEquals(ExitState.BOTH, state(sl, tp))
        assertEquals(ExitState.SIZE, state(tp, sl.copy(request = sl.request.copy(lotsHundredths = 100))))
        assertEquals(ExitState.VERIFY, state(tp, sl, sl.copy(id = "s2")))
        assertEquals(ExitState.VERIFY, state(sl.copy(filledLotsHundredths = 1), tp))
        assertEquals(ExitState.VERIFY, state(sl, tp, sl.copy(id = "unlinked", positionId = null)))
        assertEquals(ExitState.VERIFY, rows(account.copy(holdingsComplete = false, orders = listOf(sl, tp))).first().state)
        val embedded = account.copy(positions = listOf(long.copy(stopLoss = 548000, takeProfit = 553000)))
        assertEquals(ExitState.VERIFY, rows(embedded).single().state)
        assertEquals(ExitState.BOTH, rows(embedded, local = true).single().state)
        val mismatch = embedded.copy(orders = listOf(sl.copy(request = sl.request.copy(entryPrice = 548100)), tp))
        assertEquals(ExitState.VERIFY, rows(mismatch).single().state)
    }

    @Test fun filtersUseTheRealContractAndTheSubtotalOnlyIncludesVisibleRows() {
        val data = rows(account.copy(orders = listOf(sl, tp)))
        fun match(query: String, filter: TerminalFilter) = data.forDisplay(TerminalQuery(query, filter, spec.symbol), null, true, false)
        assertEquals(short, match(" othr ", TerminalFilter.ALL).single().position)
        assertEquals(long, match("offline", TerminalFilter.CURRENT).single().position)
        assertTrue(match("other", TerminalFilter.LONG).isEmpty())
        assertEquals(short, match("", TerminalFilter.SHORT).single().position)
        val risk = match("", TerminalFilter.ATTENTION)
        assertEquals(1, risk.size)
        val subtotal = terminalSummary(risk, emptyList(), emptyList(), emptyList(), TerminalSection.POSITIONS, catalog)
        assertEquals(1, subtotal.attention)
        assertEquals(-3_750_000L, subtotal.amount)
        assertEquals(0L, subtotal.buys)
    }

    @Test fun missingQuotesAndFeesNeverTurnIntoZeros() {
        val partial = rows(market = MarketSnapshot(broker.market.value.quotes - broker.other.symbol))
        assertNull(partial.last().pnl)
        assertNull(terminalSum(partial.map { it.pnl }))
        assertNull(terminalSum(listOf(Long.MAX_VALUE, 1L)))
        assertNull(terminalSum(emptyList()))
        assertNull(rows(market = broker.market.value.copy(connected = false)).first().mark)
        val trade = ClosedTrade("c", long.id, spec.symbol, Side.BUY, 300, 549950, 550000, 1L, 2L, null, "test", grossPnlMicros = 1_000_000)
        val total = terminalSummary(emptyList(), emptyList(), emptyList(), listOf(trade), TerminalSection.CLOSED_TRADES, catalog)
        assertNull(total.amount)
    }

    @Test fun sortingRespectsDecimalsUnitsAndMissingQuotesInBothDirections() {
        val a = rows().first().copy(pnl = 8, ticks = 1)
        val b = rows().last().copy(pnl = 1, ticks = 8, spec = broker.other.copy(priceDecimals = 5),
            position = short.copy(entryPrice = 9_000_000))
        val c = a.copy(pnl = null, ticks = null)
        fun sorted(key: PositionSort, asc: Boolean, ticks: Boolean) =
            listOf(c, a, b).forDisplay(TerminalQuery("", TerminalFilter.ALL, null), key, asc, ticks)
        assertEquals(listOf(a, b, c), sorted(PositionSort.PNL, false, false))
        assertEquals(listOf(b, a, c), sorted(PositionSort.PNL, false, true))
        assertEquals(listOf(b, a, c), sorted(PositionSort.PNL, true, false))
        assertEquals(b, sorted(PositionSort.ENTRY, true, false).first())
    }

    @Test fun sparklineBoundsAndResetsOnCloseResizeOrDisconnect() {
        val trace = TerminalSeries()
        val first = rows().first()
        fun push(row: PositionRow) = trace.record(listOf(row)).getValue(long.id)
        assertEquals(push(first), push(first))
        for (i in 1L..80L) push(first.copy(quoteTime = broker.time + i, pnl = i))
        val last = push(first.copy(quoteTime = broker.time + 80, pnl = 80))
        assertEquals((33L..80L).toList(), last)
        assertEquals(1, push(first.copy(position = long.copy(lotsHundredths = 200), quoteTime = broker.time + 81)).size)
        assertTrue(trace.record(listOf(first.copy(pnl = null))).isEmpty())
        assertEquals(1, push(first).size)
        assertTrue(trace.record(emptyList()).isEmpty())
    }

    @Test fun demoSizeMustLeaveALegalRemainder() {
        val size = spec.copy(minLotsHundredths = 200)
        for (bad in listOf("0", "1", "4", "5.1", "6", "-2", "")) assertNull(reviewedDemoSize(size, 500L, bad))
        assertEquals(200L, reviewedDemoSize(size, 500L, "2"))
        assertEquals(500L, reviewedDemoSize(size, 500L, "5"))
    }

    @Test fun localReductionRetainsExitsAndBalancesAcrossReloadAndRetry() = runBlocking {
        val config = DemoConfigs.all.first()
        val demo = DemoBroker(config)
        val id = demo.accounts.first().id
        val raw = demo.openSession(id)
        val guarded = AccountRiskController(MemorySnapshotStore()).guard(demo, raw)
        val before = raw.state.value
        val position = before.positions.single()
        val quantity = position.lotsHundredths / 2
        assertFalse(guarded.reduceDemoPosition("stale", position.copy(version = position.version + 1), quantity).accepted)
        assertFalse(guarded.reduceDemoPosition("oversize", position, position.lotsHundredths).accepted)
        assertEquals(before.positions, raw.state.value.positions)
        val response = guarded.reduceDemoPosition("half", position, quantity)
        assertTrue(response.accepted, response.message)
        val after = raw.state.value
        val left = after.positions.single()
        assertNotEquals(left.id, position.id)
        assertEquals(position.lotsHundredths - quantity, left.lotsHundredths)
        assertEquals(position.stopLoss, left.stopLoss)
        assertEquals(position.takeProfit, left.takeProfit)
        assertEquals(position.openedAtMs, left.openedAtMs)
        val record = after.trades.last()
        assertEquals(position.id, record.positionId)
        assertEquals(quantity, record.lotsHundredths)
        assertEquals(before.balanceMicros + requireNotNull(record.netPnlMicros) + position.entryFeeMicros - left.entryFeeMicros, after.balanceMicros)
        val restored = DemoBroker(config, demo.exportState())
        assertEquals(after, restored.openSession(id).state.value)
        assertEquals(response, restored.reducePosition(id, "half", position, quantity))
        assertEquals(after.positions, restored.openSession(id).state.value.positions)
        assertFalse(restored.reducePosition(id, "another", position, quantity).accepted)
        assertTrue(restored.openSession(id).closePosition("rest", left.id).accepted)
        assertTrue(DemoBroker(config, restored.exportState()).openSession(id).state.value.positions.isEmpty())
    }

    @Test fun remoteReductionNeverPlacesAnOppositeOrder() = runBlocking {
        val guarded = AccountRiskController(MemorySnapshotStore()).guard(broker, broker.openSession("100"))
        assertFalse(guarded.reduceDemoPosition("refuse", long, 100L).accepted)
        assertTrue(broker.placed.isEmpty())
    }
}
