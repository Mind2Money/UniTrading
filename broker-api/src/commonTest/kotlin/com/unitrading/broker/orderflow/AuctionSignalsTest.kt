package com.unitrading.broker.orderflow

import com.unitrading.broker.FootprintBar
import com.unitrading.broker.ProfileLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuctionSignalsTest {
    private val low = ProfileLevel(100, 0, 20, 0)
    private val middle = ProfileLevel(125, 12, 10, 0)
    private val high = ProfileLevel(150, 3, 0, 0)

    private fun bar(vararg rows: ProfileLevel): FootprintBar {
        val buy = rows.sumOf { it.buyVolume }
        val sell = rows.sumOf { it.sellVolume }
        return FootprintBar(0, rows.toList(), buy, sell, rows.sumOf { it.unknownVolume }, buy - sell)
    }

    private fun signals(bottom: ProfileLevel = low, inner: ProfileLevel = middle,
                        top: ProfileLevel = high, close: Long = 125) =
        auctionSignals(bar(bottom, inner, top), 150, 100, close, 25)

    @Test fun exactThresholdsWorkAtBothExtremesAndRespectAggressorSide() {
        assertEquals(listOf(AuctionSignal(100, false, AuctionKind.ABSORPTION),
            AuctionSignal(150, true, AuctionKind.EXHAUSTION)), signals())
        assertEquals(listOf(AuctionSignal(100, false, AuctionKind.EXHAUSTION),
            AuctionSignal(150, true, AuctionKind.ABSORPTION)),
            signals(low.copy(sellVolume = 2), top = high.copy(buyVolume = 24)))
        assertTrue(signals(low.copy(sellVolume = 19), top = high.copy(buyVolume = 4)).isEmpty())
        assertTrue(signals(ProfileLevel(100, 20, 0, 0), top = ProfileLevel(150, 0, 3, 0)).isEmpty())
    }

    @Test fun retestingTheExtremeWithdrawsTheCandidateButKeepsTheOtherEdge() {
        assertEquals(listOf(AuctionSignal(100, false, AuctionKind.ABSORPTION)), signals(close = 150))
        assertEquals(listOf(AuctionSignal(150, true, AuctionKind.EXHAUSTION)), signals(close = 100))
    }

    @Test fun twoSidedExtremesAreUnfinishedEvenWithoutRetreat() {
        assertEquals(listOf(AuctionSignal(100, false, AuctionKind.UNFINISHED),
            AuctionSignal(150, true, AuctionKind.UNFINISHED)),
            signals(low.copy(buyVolume = 1), top = high.copy(sellVolume = 1), close = 150))
    }

    @Test fun sparseUnknownOrGroupedRowsCannotCreateEvidence() {
        val twoSided = high.copy(sellVolume = 1)
        assertTrue(auctionSignals(bar(low, twoSided), 150, 100, 100, 25).isEmpty())
        assertTrue(auctionSignals(bar(low, middle, twoSided), 150, 100, 125, 25, ticksPerLevel = 2).isEmpty())
        assertTrue(auctionSignals(bar(low), 100, 100, 100, 25).isEmpty())
        assertTrue(signals(inner = middle.copy(unknownVolume = 1)).isEmpty())
        assertTrue(signals(low.copy(unknownVolume = 1), top = high.copy(unknownVolume = 1)).isEmpty())
        assertTrue(signals(inner = middle.copy(buyVolume = 0, sellVolume = 0), top = twoSided).isEmpty())
        assertEquals(listOf(AuctionSignal(100, false, AuctionKind.ABSORPTION)),
            signals(top = twoSided.copy(unknownVolume = 1)))
        assertTrue(auctionSignals(bar(low, middle, high), 175, 100, 125, 25).isEmpty())
        assertTrue(auctionSignals(bar(low, middle, high), 150, 100, 126, 25).isEmpty())
    }

    @Test fun lowLiquidityOrZeroBaselineDoesNotImplyPressure() {
        assertTrue(signals(low.copy(sellVolume = 8), ProfileLevel(125, 8, 4, 0),
            high.copy(buyVolume = 2)).isEmpty())
        assertTrue(signals(inner = middle.copy(sellVolume = 0), close = 150).isEmpty())
        assertTrue(signals(inner = middle.copy(buyVolume = 0), close = 100).isEmpty())
    }

    @Test fun veryLargeReferenceVolumesDoNotOverflowIntoAnAbsorption() {
        val many = Long.MAX_VALUE - 100
        val actual = signals(inner = ProfileLevel(125, many, 0, 0), top = high.copy(buyVolume = 30))
        assertEquals(listOf(AuctionSignal(150, true, AuctionKind.EXHAUSTION)), actual)
    }
}
