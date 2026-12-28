package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.test.*
import kotlin.time.Instant

class AnalyticsPerformanceTest {
    private val utc = AnalysisDates(false, TimeZone.UTC, CmeTradingCalendars.snapshots.value)
    private val index = AnalyticsPerformance()
    private fun trade(id: String, net: Long?, day: String = "2026-12-31", duration: Long = 300_000): ClosedTrade {
        val at = Instant.parse("${day}T23:30:00Z").toEpochMilliseconds()
        return ClosedTrade(id, "", "MNQH7", Side.BUY, 100, 1, 2, at - duration, at, net, "test")
    }

    @Test fun calendarPeriodsCrossYearAtTheRightBoundaryAndAllSplitsReconcileToDetails() {
        val rows = listOf(
            trade("a", 5_000_001).copy(grossPnlMicros = 6_000_002, feesMicros = 1_000_001),
            trade("b", -3_000_003, "2027-01-01").copy(symbol = "MESH7", side = Side.SELL),
            trade("c", 0, "2027-01-03").copy(directionKnown = false, feesMicros = 0),
            trade("d", 1, "2027-01-04").copy(symbol = "MESH7"),
            trade("e", null).copy(grossPnlMicros = 7_000_004, feesMicros = 21),
        )
        val report = index.update(rows, utc)
        val details = tradeStatistics(rows)
        with(report.total) {
            assertEquals(details.known, count)
            assertEquals(details.winRate, winRate)
            assertEquals(50.0, winRate)
            assertEquals(details.netMicros, netMicros)
            assertEquals(1_999_999L, netMicros)
            assertEquals(1, grossKnown)
            assertEquals(6_000_002L, grossMicros)
            assertEquals(2, feesKnown)
            assertEquals(1_000_001L, feesMicros)
            assertEquals(5_000_002L, positiveMicros)
            assertEquals(-3_000_003L, negativeMicros)
        }
        assertEquals(listOf("MESH7", "MNQH7"), report.symbols.keys.toList())
        assertEquals(listOf(Side.BUY, Side.SELL, null), report.sides.keys.toList())
        assertEquals(0L, report.sides.getValue(null).feesMicros)
        assertNull(report.fees.getValue(false).feesMicros)
        assertEquals(4, report.days.size)
        val firstSunday = LocalDate(2027, 1, 3)
        val calendarRow = calendarDates(firstSunday).chunked(7).single { firstSunday in it }
        val closes = rows.filter { utc.close(it).date in calendarRow }
        assertEquals(2, report.weeks.getValue(firstSunday).count)
        assertEquals(tradeStatistics(closes).netMicros, report.weeks.getValue(firstSunday).netMicros)
        assertEquals(listOf(LocalDate(2027, 1, 3), LocalDate(2026, 12, 27)), report.weeks.keys.toList())
        assertEquals(1_999_998L, report.weeks.getValue(LocalDate(2026, 12, 27)).netMicros)
        assertEquals(-3_000_002L, report.months.getValue(LocalDate(2027, 1, 1)).netMicros)
        for (groups in listOf(report.symbols, report.sides, report.holding, report.fees, report.days, report.weeks, report.months)) {
            assertEquals(details.known, groups.values.sumOf { it.count })
            assertEquals(details.netMicros, groups.values.sumOf { checkNotNull(it.netMicros) })
        }
    }

    @Test fun windowsKeepExactUpperBoundsAndUnknownTimeIsNotAQuickTrade() {
        val durations = listOf(0L, 300_000, 300_001, 600_000, 600_001, 900_000, 900_001, -1)
        val rows = durations.map { trade(it.toString(), 1, duration = it) } + trade("missing", 4).copy(openedAtMs = 0)
        val holding = index.update(rows, utc).holding
        assertEquals(HoldingBucket.entries.toList(), holding.keys.toList())
        assertEquals(listOf(2, 2, 2, 1, 2), holding.values.map { it.count })
        assertEquals(5L, holding.getValue(HoldingBucket.UNKNOWN).netMicros)
    }

    @Test fun feeArrivalReplacementAndRemovalOnlyChangeTheAffectedGroups() {
        val a = trade("shared", 123)
        val b = trade("shared", null, "2027-01-02").copy(symbol = "MESH7")
        val first = index.update(listOf(a, b), utc)
        val priced = b.copy(netPnlMicros = -7, feesMicros = 10, grossPnlMicros = 3)
        val next = index.update(listOf(priced, a), utc)
        assertSame(first.symbols.getValue(a.symbol), next.symbols.getValue(a.symbol))
        assertSame(next, index.update(listOf(a, priced), utc))
        assertEquals(123L, first.total.netMicros)
        assertEquals(116L, next.total.netMicros)
        assertEquals(-7L, next.total.worstMicros)
        val corrected = index.update(listOf(a, priced.copy(netPnlMicros = 2, feesMicros = 1)), utc)
        assertEquals(125L, corrected.total.netMicros)
        assertEquals(1L, corrected.total.feesMicros)
        assertEquals(2L, corrected.total.worstMicros)
        assertNull(corrected.total.negativeMicros)
        assertEquals(first, index.update(listOf(a, b), utc))
        val empty = index.update(listOf(b), utc)
        assertTrue(empty.days.isEmpty())
        assertNull(empty.total.winRate)
        assertNull(empty.total.bestMicros)
        assertNull(empty.total.netMicros)
    }

    @Test fun switchingDateBasisReassignsAnUnchangedPairExactlyOnce() {
        val row = trade("overnight", 975)
        val entry = Execution("a", row.symbol, Side.BUY, 100, 1, row.openedAtMs, "A")
        val exit = Execution("b", row.symbol, Side.SELL, 100, 2, row.closedAtMs, "B", tradingDay = "2027-01-04")
        val rows = listOf(row.copy(evidence = TradeEvidence(entry, exit, TradeMatch.TDV_PAIR)))
        val trading = AnalysisDates(true, chicagoZone, CmeTradingCalendars.snapshots.value)
        val broker = index.update(rows, trading)
        assertEquals(LocalDate(2027, 1, 4), broker.days.keys.single())
        val calendar = index.update(rows, utc)
        assertEquals(LocalDate(2026, 12, 31), calendar.days.keys.single())
        assertEquals(LocalDate(2026, 12, 27), calendar.weeks.keys.single())
        assertEquals(broker.total, calendar.total)
        assertEquals(broker, index.update(rows, trading))
    }

    @Test fun overflowDoesNotWrapAndExtremeAmountsCanBeWithdrawn() {
        val max = trade("max", Long.MAX_VALUE).copy(feesMicros = Long.MAX_VALUE)
        val min = trade("min", Long.MIN_VALUE)
        val overflow = index.update(listOf(max, max), utc)
        assertEquals(2, overflow.total.count)
        assertNull(overflow.total.netMicros)
        assertNull(overflow.total.feesMicros)
        assertEquals(Long.MAX_VALUE, index.update(listOf(max), utc).total.netMicros)
        assertEquals(-1L, index.update(listOf(min, max), utc).total.netMicros)
        assertNull(index.update(listOf(min, min), utc).total.netMicros)
        assertEquals(Long.MIN_VALUE, index.update(listOf(min), utc).total.netMicros)
        assertEquals(0L, index.update(listOf(trade("flat", 0)), utc).total.netMicros)
    }
}
