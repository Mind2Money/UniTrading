package com.unitrading.app

import com.unitrading.broker.*
import kotlin.test.*

class HyperpropOrderCapacityTest {
    private val base = HyperpropAccountDetails(maxContracts = "1", microRatio = "10")
    private fun request(symbol: String = "MESZ6", side: Side = Side.BUY) = OrderRequest(symbol, side, OrderKind.MARKET, 100)
    private fun position(symbol: String, side: Side, count: Long) =
        Position("$symbol-$side", symbol, side, count * 100, 100, 0, marginMicros = 0)
    private fun order(symbol: String, side: Side, total: Long, filled: Long = 0, role: OrderRole = OrderRole.UNRESOLVED, reduceOnly: Boolean = false) =
        PendingOrder("$symbol-$side-$total-$role", OrderRequest(symbol, side, OrderKind.LIMIT, total * 100, entryPrice = 100),
            0, role = role, filledLotsHundredths = filled * 100, reduceOnly = reduceOnly)
    private fun capacity(snapshot: AccountSnapshot, request: OrderRequest = request(), details: HyperpropAccountDetails = base) =
        hyperpropOrderCapacity(details, snapshot, request).maximumLotsHundredths

    @Test fun flatAccountConvertsMicroAndStandardContracts() {
        val account = AccountSnapshot("a", 0)
        assertEquals(1_000L, capacity(account))
        assertEquals(100L, capacity(account, request("ESZ6")))
        assertTrue(hyperpropOrderCapacity(base, account, request()).message.orEmpty().contains("基础值"))
    }

    @Test fun countsOtherProductsAndOnlyUnfilledOpeningOrders() {
        val account = AccountSnapshot("a", 0,
            positions = listOf(position("MESZ6", Side.BUY, 2), position("MESH7", Side.BUY, 1)),
            orders = listOf(order("MNQZ6", Side.BUY, 5, filled = 2)))
        assertEquals(400L, capacity(account), "2 MES + 1 MES + 3 remaining MNQ leave 4 micros")
        val standard = account.copy(positions = account.positions + position("ESZ6", Side.BUY, 1))
        assertEquals(0L, capacity(standard), "One standard contract consumes the whole base limit")
    }

    @Test fun confirmedProtectionAndReduceOnlyDoNotConsumeEntryBudget() {
        val account = AccountSnapshot("a", 0, positions = listOf(position("MESZ6", Side.BUY, 3)), orders = listOf(
            order("MESZ6", Side.SELL, 3, role = OrderRole.STOP_LOSS),
            order("MESZ6", Side.SELL, 3, role = OrderRole.TAKE_PROFIT),
            order("MESZ6", Side.SELL, 3, reduceOnly = true),
            order("MESZ6", Side.BUY, 4, filled = 1)))
        assertEquals(400L, capacity(account))
        assertEquals(1_300L, capacity(account, request(side = Side.SELL)), "A reverse order may close 3 and open 10")
    }

    @Test fun oppositeWorkingEntriesAreCountedAndExistingPositionsRemainReducible() {
        val account = AccountSnapshot("a", 0, positions = listOf(position("MESZ6", Side.BUY, 3)),
            orders = listOf(order("MESZ6", Side.SELL, 8)))
        assertEquals(500L, capacity(account, request(side = Side.SELL)), "3 long minus 13 sell can leave 10 short")
        val alreadyOver = account.copy(positions = listOf(position("MESZ6", Side.BUY, 12)), orders = emptyList())
        assertEquals(0L, capacity(alreadyOver))
        assertEquals(1_200L, capacity(alreadyOver, request(side = Side.SELL)), "Position reduction must remain possible")
        val fullyBooked = account.copy(orders = listOf(order("MESZ6", Side.SELL, 13)))
        val reduce = request(side = Side.SELL).copy(lotsHundredths = 300)
        assertEquals(300L, capacity(fullyBooked, reduce))
        assertTrue(hyperpropRequiresReduceOnly(base, fullyBooked, reduce), "A reduction beside booked exposure must not be able to flip")
        assertFalse(hyperpropRequiresReduceOnly(base, account, reduce), "Normal orders keep their existing semantics")
    }

    @Test fun fractionalBaseAndNonDefaultRatioUseExactArithmetic() {
        val account = AccountSnapshot("a", 0)
        val fractional = HyperpropAccountDetails(maxContracts = "0.5", microRatio = "3")
        assertEquals(100L, capacity(account, details = fractional), "1.5 micros permits one whole contract")
        assertEquals(0L, capacity(account, request("ESZ6"), fractional))
    }

    @Test fun absentOrUnrecognisedDataNeverInventsCapacity() {
        val account = AccountSnapshot("a", 0)
        assertEquals(0L, capacity(account, details = HyperpropAccountDetails()))
        assertEquals(0L, capacity(account, details = HyperpropAccountDetails(maxContracts = "0", microRatio = "10")))
        assertEquals(0L, capacity(account, details = HyperpropAccountDetails(maxContracts = "invalid", microRatio = "10")))
        assertEquals(0L, capacity(account, details = HyperpropAccountDetails(maxContracts = "1")))
        assertEquals(0L, capacity(account, request("UNKNOWNZ6")))
        assertEquals(0L, capacity(account.copy(positions = listOf(position("UNKNOWNZ6", Side.BUY, 1)))))
        val held = account.copy(positions = listOf(position("UNKNOWNZ6", Side.BUY, 2)))
        val reduction = request("UNKNOWNZ6", Side.SELL).copy(lotsHundredths = 200)
        assertEquals(200L, capacity(held, reduction))
        assertTrue(hyperpropRequiresReduceOnly(base, held, reduction))
        assertEquals(200L, capacity(held, reduction, HyperpropAccountDetails()))
        assertTrue(hyperpropRequiresReduceOnly(null, held, reduction))
    }
}
