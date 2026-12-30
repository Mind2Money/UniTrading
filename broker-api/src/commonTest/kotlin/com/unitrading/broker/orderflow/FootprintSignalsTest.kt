package com.unitrading.broker.orderflow

import com.unitrading.broker.FootprintBar
import com.unitrading.broker.ProfileLevel
import com.unitrading.broker.Side
import kotlin.test.*

class FootprintSignalsTest {
    private fun column(vararg rows: ProfileLevel): FootprintBar {
        val buy = rows.sumOf { it.buyVolume }
        val sell = rows.sumOf { it.sellVolume }
        return FootprintBar(0, rows.toList(), buy, sell, rows.sumOf { it.unknownVolume }, buy - sell)
    }

    private val horizontal = ImbalanceSettings(mode = ImbalanceMode.HORIZONTAL)

    @Test fun diagonalAndHorizontalReadDifferentPairsAndKeepDeltaSign() {
        val bar = column(ProfileLevel(100, 20, 80, 15), ProfileLevel(125, 120, 30, 0))
        val ask = assertNotNull(bar.imbalanceAt(125, Side.BUY, 25, ImbalanceMode.DIAGONAL))
        val bid = assertNotNull(bar.imbalanceAt(100, Side.SELL, 25, ImbalanceMode.DIAGONAL))
        assertEquals(Imbalance(Side.BUY, 120, 80), ask)
        assertEquals(0.20, ask.strength, 1e-12)
        assertEquals(ask.strength, bid.strength)
        assertTrue(bar.footprintSignals(25).cells.isEmpty())
        val same = bar.footprintSignals(25, horizontal)
        assertEquals(-0.60, same.cells.getValue(100L).sell!!.strength, 1e-12)
        assertEquals(0.60, same.cells.getValue(125L).buy!!.strength, 1e-12)
        assertNull(bar.imbalanceAt(100, Side.BUY, 25, ImbalanceMode.DIAGONAL))
        assertNull(bar.imbalanceAt(125, Side.SELL, 25, ImbalanceMode.DIAGONAL))
        assertNull(bar.imbalanceAt(150, Side.SELL, 25, ImbalanceMode.HORIZONTAL))
    }

    @Test fun twoIndependentDiagonalHitsCanShareAnAnchor() {
        val bar = column(ProfileLevel(100, 4, 5, 0), ProfileLevel(150, 15, 24, 0), ProfileLevel(200, 6, 8, 0))
        val result = bar.footprintSignals(50)
        assertEquals(setOf(150L), result.cells.keys)
        assertEquals(Imbalance(Side.BUY, 15, 5), result.cells.getValue(150L).buy)
        assertEquals(Imbalance(Side.SELL, 24, 6), result.cells.getValue(150L).sell)
        assertTrue(bar.footprintSignals(25, ImbalanceSettings(includeZero = true)).cells.isEmpty())
    }

    @Test fun ratioAndMinimumAreInclusiveAndDoNotRoundNearTheBoundary() {
        val bar = column(ProfileLevel(100, 9, 2, 0), ProfileLevel(125, 10, 5, 0),
            ProfileLevel(150, 30, 10, 0), ProfileLevel(175, 39, 10, 0), ProfileLevel(200, 10, 40, 0))
        fun prices(percent: Int) = bar.footprintSignals(25, horizontal.copy(ratioPercent = percent)).cells.keys
        assertEquals(setOf(125L, 150L, 175L, 200L), prices(200))
        assertEquals(setOf(150L, 175L, 200L), prices(300))
        assertEquals(setOf(200L), prices(400))
        val fractional = column(ProfileLevel(100, 12, 5, 0), ProfileLevel(125, 13, 5, 0))
        assertEquals(setOf(125L), fractional.footprintSignals(25, horizontal.copy(ratioPercent = 250)).cells.keys)
    }

    @Test fun onlyActualZeroOpposingVolumeCanBeEnabled() {
        val bar = column(ProfileLevel(100, 4, 0, 0), ProfileLevel(125, 50, 0, 8),
            ProfileLevel(150, 50, 50, 0), ProfileLevel(200, 40, 0, 0))
        assertTrue(bar.footprintSignals(25).cells.isEmpty())
        val result = bar.footprintSignals(25, ImbalanceSettings(includeZero = true))
        assertEquals(setOf(125L), result.cells.keys)
        assertEquals(1.0, result.cells.getValue(125L).buy!!.strength)
        assertNull(bar.imbalanceAt(200, Side.BUY, 25, ImbalanceMode.DIAGONAL))
        val unknown = column(ProfileLevel(100, 0, 0, 250))
        assertTrue(unknown.footprintSignals(25, horizontal.copy(includeZero = true)).cells.isEmpty())
        assertEquals(0.0, unknown.imbalanceAt(100, Side.SELL, 25, ImbalanceMode.HORIZONTAL)!!.strength)
    }

    @Test fun stackedImbalancesEmitOneZonePerContiguousRunIncludingTheTail() {
        val rows = listOf(100L, 125L, 150L, 175L, 225L, 250L, 275L, 300L, 325L).map {
            if (it in 275L..325L) ProfileLevel(it, 1, 40, 0) else ProfileLevel(it, 40, 1, 0)
        }
        val bar = column(*rows.toTypedArray())
        val result = bar.footprintSignals(25, horizontal)
        assertEquals(listOf(ImbalanceStack(Side.BUY, 100, 175, 4), ImbalanceStack(Side.SELL, 275, 325, 3)), result.stacks)
        assertTrue(result.cells.getValue(150L).buyStack)
        assertFalse(result.cells.getValue(225L).buyStack)
        assertTrue(result.cells.getValue(325L).sellStack)
        assertEquals(1, bar.footprintSignals(25, horizontal.copy(stackSize = 4)).stacks.size)
        assertTrue(column(*rows.take(2).toTypedArray()).footprintSignals(25, horizontal).stacks.isEmpty())
    }

    @Test fun diagonalStacksTrackDominantPricesInBothDirections() {
        val bar = column(ProfileLevel(100, 10, 5, 0), ProfileLevel(125, 20, 5, 0),
            ProfileLevel(150, 20, 5, 0), ProfileLevel(175, 20, 20, 0),
            ProfileLevel(200, 5, 20, 0), ProfileLevel(225, 5, 20, 0), ProfileLevel(250, 5, 10, 0))
        val result = bar.footprintSignals(25)
        assertEquals(listOf(ImbalanceStack(Side.BUY, 125, 175, 3), ImbalanceStack(Side.SELL, 175, 225, 3)), result.stacks)
        val center = result.cells.getValue(175L)
        assertTrue(center.buyStack && center.sellStack)
    }

    @Test fun exactLargeVolumeThresholdAndPriceBoundariesAreSafe() {
        val q = Long.MAX_VALUE / 4
        fun hits(size: Long) = column(ProfileLevel(100, size, q, 0)).footprintSignals(25, horizontal).cells
        assertTrue(hits(3 * q - 1).isEmpty())
        assertTrue(hits(3 * q).containsKey(100L))
        val extreme = column(ProfileLevel(Long.MAX_VALUE - 1, 5, 4, 0), ProfileLevel(Long.MAX_VALUE, 50, 10, 0))
        assertTrue(extreme.footprintSignals(25).cells.isEmpty())
        assertFailsWith<IllegalArgumentException> { extreme.footprintSignals(0) }
        assertFailsWith<IllegalArgumentException> { horizontal.copy(ratioPercent = 99) }
        assertFailsWith<IllegalArgumentException> { horizontal.copy(stackSize = 1) }
        assertFailsWith<IllegalArgumentException> { horizontal.copy(minVolume = 0) }
    }
}
