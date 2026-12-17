package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.OrderKind
import com.unitrading.broker.Side
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReplayNetPositionTest {
    private val spec = Instrument("MES", "MES", "期货", 2, tickSize = 25,
        tickValueMicrosPerLot = 1_250_000, minLotsHundredths = 100,
        lotStepHundredths = 100, quantityDecimals = 0, commissionMicrosPerLot = 500_000)

    private fun bar(price: Long, time: Long = 1L) = Candle(time, price, price, price, price)

    @Test fun breakEvenUsesTheFirstValidTickOnTheProfitSideOfTheAverage() {
        for (side in Side.entries) {
            val opened = ReplayState(0).open(spec, bar(10_000), side, 300, null, null)
                .open(spec, bar(10_025, 2), side, 200, null, null)
            val position = opened.positions.single()
            assertEquals(10_010L, position.entryPrice)
            val stop = assertNotNull(opened.breakEvenPrice(spec, position))
            assertEquals(if (side == Side.BUY) 10_025L else 10_000L, stop)
            val current = if (side == Side.BUY) 10_050L else 9_975L
            val updated = opened.protect(spec, position, current, stop, null)
            assertEquals(stop, updated.positions.single().stopLoss)
            assertEquals(opened.entryCosts, updated.entryCosts)
        }
    }

    @Test fun aRoundedDisplayPriceCannotHideALossOnASingleUnitTick() {
        val oil = spec.copy(symbol = "MCL", tickSize = 1, tickValueMicrosPerLot = 1_000_000)
        for (side in Side.entries) {
            val opened = ReplayState(0).open(oil, bar(7_949), side, 200, null, null)
                .open(oil, bar(if (side == Side.BUY) 7_950 else 7_948, 2), side, 100, null, null)
            val position = opened.positions.single()
            assertEquals(7_949L, position.entryPrice)
            assertTrue(opened.positionGrossPnl(oil, position, position.entryPrice) < 0)
            val stop = assertNotNull(opened.breakEvenPrice(oil, position))
            assertEquals(if (side == Side.BUY) 7_950L else 7_948L, stop)
            assertTrue(opened.positionGrossPnl(oil, position, stop) >= 0)
        }
    }

    @Test fun sameSideOrdersMergeAndPartialAndFullOppositeOrdersRealizePnl() {
        val first = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, null, null)
        val added = first.open(spec, bar(10_075, 2), Side.BUY, 200, null, null)
        val merged = added.positions.single()
        assertEquals(first.positions.single().id, merged.id)
        assertEquals(Side.BUY, merged.side)
        assertEquals(300L, merged.lotsHundredths)
        assertEquals(10_050L, merged.entryPrice)
        assertEquals(1_500_000L, merged.entryFeeMicros)

        val reduced = added.open(spec, bar(10_100, 3), Side.SELL, 100, null, null)
        assertEquals(200L, reduced.positions.single().lotsHundredths)
        assertEquals(1_000_000L, reduced.positions.single().entryFeeMicros)
        assertEquals(1_500_000L, reduced.trades.single().pnlMicros)

        val flat = reduced.open(spec, bar(10_025, 4), Side.SELL, 200, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(2, flat.trades.size)
        assertEquals(-3_000_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun averageBetweenPriceUnitsKeepsExactPnlAcrossPartialCloses() {
        val opened = ReplayState(0)
            .open(spec, bar(10_000), Side.BUY, 100, null, null)
            .open(spec, bar(10_025, 2), Side.BUY, 100, null, null)
        assertEquals(200L, opened.positions.single().lotsHundredths)
        assertEquals(1_250_000L, opened.positionGrossPnl(spec, opened.positions.single(), 10_025))

        val risk = ReplayRiskConfig(50_000_000_000L, 2_000_000_000L, 50_000_000L, ReplayDrawdown.STATIC)
        assertEquals(49_999_250_000L, opened.closingEquity(spec, risk, 10_025))
        val half = opened.open(spec, bar(10_025, 3), Side.SELL, 100, null, null)
        assertEquals(100L, half.positions.single().lotsHundredths)
        assertEquals(-375_000L, half.trades.single().pnlMicros)
        val flat = half.open(spec, bar(10_025, 4), Side.SELL, 100, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(-750_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun fractionalShortAverageAlsoKeepsExactFloatingAndRealizedPnl() {
        val opened = ReplayState(0)
            .open(spec, bar(10_000), Side.SELL, 100, null, null)
            .open(spec, bar(10_025, 2), Side.SELL, 100, null, null)
        assertEquals(1_250_000L, opened.positionGrossPnl(spec, opened.positions.single(), 10_000))
        val flat = opened.open(spec, bar(10_000, 3), Side.BUY, 200, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(-750_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun thirdsOfAPriceUnitDoNotLosePnlWhenClosingInParts() {
        val es = spec.copy(symbol = "ES", name = "ES", tickValueMicrosPerLot = 12_500_000,
            commissionMicrosPerLot = 0)
        val opened = ReplayState(0).open(es, bar(10_000), Side.BUY, 200, null, null)
            .open(es, bar(10_025, 2), Side.BUY, 100, null, null)
        val firstClose = opened.open(es, bar(10_025, 3), Side.SELL, 100, null, null)
        assertTrue(abs(firstClose.trades.single().pnlMicros - 8_333_333L) <= 1L)
        val secondClose = firstClose.open(es, bar(10_025, 4), Side.SELL, 100, null, null)
        val flat = secondClose.open(es, bar(10_025, 5), Side.SELL, 100, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(25_000_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun addingAfterPartialClosePreservesCostAndAccumulatedRounding() {
        val es = spec.copy(symbol = "ES", name = "ES", tickValueMicrosPerLot = 12_500_000,
            commissionMicrosPerLot = 0)
        val opened = ReplayState(0).open(es, bar(10_000), Side.BUY, 200, null, null)
            .open(es, bar(10_025, 2), Side.BUY, 100, null, null)
        val reduced = opened.open(es, bar(10_025, 3), Side.SELL, 100, null, null)
        val added = reduced.open(es, bar(10_050, 4), Side.BUY, 100, null, null)
        assertEquals(300L, added.positions.single().lotsHundredths)
        val reducedAgain = added.open(es, bar(10_050, 5), Side.SELL, 100, null, null)
        val flat = reducedAgain.open(es, bar(10_050, 6), Side.SELL, 200, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(50_000_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun fractionalShortCostPreservesTheTotalAcrossPartialCloses() {
        val es = spec.copy(symbol = "ES", name = "ES", tickValueMicrosPerLot = 12_500_000,
            commissionMicrosPerLot = 0)
        val opened = ReplayState(0).open(es, bar(10_025), Side.SELL, 200, null, null)
            .open(es, bar(10_000, 2), Side.SELL, 100, null, null)
        val firstClose = opened.open(es, bar(10_000, 3), Side.BUY, 100, null, null)
        assertTrue(abs(firstClose.trades.single().pnlMicros - 8_333_333L) <= 1L)
        val secondClose = firstClose.open(es, bar(10_000, 4), Side.BUY, 100, null, null)
        val flat = secondClose.open(es, bar(10_000, 5), Side.BUY, 100, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(25_000_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun displayedAverageDoesNotDriftAfterRepeatedReductionsAndAdditions() {
        val opened = ReplayState(0).open(spec, bar(10_450), Side.BUY, 100, null, null)
            .open(spec, bar(10_200, 2), Side.BUY, 200, null, null)
            .open(spec, bar(10_200, 3), Side.SELL, 200, null, null)
            .open(spec, bar(10_100, 4), Side.BUY, 300, null, null)
            .open(spec, bar(10_100, 5), Side.SELL, 100, null, null)
            .open(spec, bar(9_700, 6), Side.BUY, 200, null, null)
        assertEquals(500L, opened.positions.single().lotsHundredths)
        // Exact average is 99.675. The displayed price rounds once, after all fills.
        assertEquals(9_968L, opened.positions.single().entryPrice)
    }

    @Test fun oversizedOppositeOrderClosesAndReversesOnlyTheExcess() {
        val long = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, 9_950, 10_100)
        val short = long.open(spec, bar(10_050, 2), Side.SELL, 300, 10_100, 9_950)
        assertEquals(1_500_000L, short.trades.single().pnlMicros)
        val position = short.positions.single()
        assertEquals(Side.SELL, position.side)
        assertEquals(200L, position.lotsHundredths)
        assertEquals(10_050L, position.entryPrice)
        assertEquals(10_100L, position.stopLoss)
        assertEquals(9_950L, position.takeProfit)
        assertEquals(1_000_000L, position.entryFeeMicros)
    }

    @Test fun shortAdditionsNetAndBuyOrdersCloseTheCorrectQuantity() {
        val opened = ReplayState(0).open(spec, bar(10_100), Side.SELL, 100, null, null)
            .open(spec, bar(10_000, 2), Side.SELL, 100, null, null)
        assertEquals(Side.SELL, opened.positions.single().side)
        assertEquals(200L, opened.positions.single().lotsHundredths)
        assertEquals(10_050L, opened.positions.single().entryPrice)

        val reduced = opened.open(spec, bar(10_000, 3), Side.BUY, 100, null, null)
        assertEquals(Side.SELL, reduced.positions.single().side)
        assertEquals(100L, reduced.positions.single().lotsHundredths)
        assertEquals(1_500_000L, reduced.trades.single().pnlMicros)
        val flat = reduced.open(spec, bar(10_000, 4), Side.BUY, 100, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(3_000_000L, flat.trades.sumOf { it.pnlMicros })
    }

    @Test fun sameSideAdditionKeepsProtectionUnlessANewValueIsSupplied() {
        val original = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, 9_950, 10_200)
        val added = original.open(spec, bar(10_050, 2), Side.BUY, 100, null, null)
        assertEquals(9_950L, added.positions.single().stopLoss)
        assertEquals(10_200L, added.positions.single().takeProfit)
        val revised = added.open(spec, bar(10_075, 3), Side.BUY, 100, 10_000, null)
        assertEquals(10_000L, revised.positions.single().stopLoss)
        assertEquals(10_200L, revised.positions.single().takeProfit)
        assertEquals(300L, revised.positions.single().lotsHundredths)
    }

    @Test fun pendingOppositeFillReducesTheExistingPosition() {
        val long = ReplayState(0).open(spec, bar(10_000), Side.BUY, 200, null, null)
        val pending = long.enqueue(spec, Side.SELL, OrderKind.LIMIT, 100, 10_050, null, null, 10_000)
        val filled = pending.advance(spec, Candle(2, 10_000, 10_075, 9_975, 10_025))
        assertTrue(filled.pending.isEmpty())
        assertEquals(Side.BUY, filled.positions.single().side)
        assertEquals(100L, filled.positions.single().lotsHundredths)
        assertEquals(1_500_000L, filled.trades.single().pnlMicros)
    }

    @Test fun sameSidePendingFillStillHonorsItsStopInTheEntryCandle() {
        val long = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, 9_800, null)
        val pending = long.enqueue(spec, Side.BUY, OrderKind.LIMIT, 100, 9_950, 9_900, null, 10_000)
        val stopped = pending.advance(spec, Candle(2, 10_000, 10_025, 9_875, 9_950))
        assertTrue(stopped.pending.isEmpty())
        assertTrue(stopped.positions.isEmpty())
        assertEquals(200L, stopped.trades.single().position.lotsHundredths)
        assertEquals(9_900L, stopped.trades.single().exit)
    }

    @Test fun ordersForDifferentSymbolsDoNotOffsetOrMerge() {
        val other = spec.copy(symbol = "MNQ", name = "MNQ")
        val first = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, null, null)
        val both = first.open(other, bar(10_025, 2), Side.SELL, 100, null, null)
        assertEquals(2, both.positions.size)
        assertTrue(both.trades.isEmpty())
        assertEquals(Side.BUY, assertNotNull(both.positions.find { it.symbol == "MES" }).side)
        assertEquals(Side.SELL, assertNotNull(both.positions.find { it.symbol == "MNQ" }).side)
    }

    @Test fun earlierSeparatePositionsCanBeMergedAndClosedWithTheirExistingFees() {
        val position = ReplayState(0).open(spec, bar(10_000), Side.BUY, 100, null, null).positions.single()
        val old = ReplayState(index = 0, positions = listOf(position,
            position.copy(id = "legacy-2", entryPrice = 10_050, openedAtMs = 2)), nextId = 3)
        val merged = old.open(spec, bar(10_100, 3), Side.BUY, 100, null, null)
        assertEquals(300L, merged.positions.single().lotsHundredths)
        assertEquals(10_050L, merged.positions.single().entryPrice)
        assertEquals(1_500_000L, merged.positions.single().entryFeeMicros)

        val flat = merged.open(spec, bar(10_100, 4), Side.SELL, 300, null, null)
        assertTrue(flat.positions.isEmpty())
        assertEquals(4_500_000L, flat.trades.sumOf { it.pnlMicros })
    }
}
