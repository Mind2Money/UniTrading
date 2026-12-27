package com.unitrading.app

import com.unitrading.broker.*
import kotlin.test.*
import kotlin.time.Instant

class AnalyticsStatementTest {
    private val instrument = Instrument("MNQH7", "MNQ", "Futures", 2, 25, 500_000, lotStepHundredths = 100)
    private val account = LedgerAccount(BrokerDescriptor("tradovate-demo-42", "TDV", "",
        environment = BrokerEnvironment.REMOTE_DEMO), "My alias", "SIM-A")
    private val now = Instant.parse("2026-12-16T00:00:00Z").toEpochMilliseconds()
    private val line = STATEMENT_SAMPLE.substringAfter('\n')
    private fun csv(vararg rows: String) = (listOf(STATEMENT_HEADER) + rows).joinToString("\r\n")
    private fun preview(text: String, existing: List<ClosedTrade> = emptyList(), executions: List<Execution> = emptyList(),
        target: LedgerAccount = account, spec: Instrument = instrument) =
        previewStatement(text, target, "USD", mapOf(spec.symbol to spec), existing, executions, now)

    @Test fun normalizedSampleAcceptsQuotedCellsBomAndOffsetTimestamps() {
        val quoted = line.split(',').joinToString(",") { "\"$it\"" }.replace("15:00:00Z", "09:00:00-06:00")
        val result = preview("\uFEFF" + csv(quoted, line))
        assertEquals(1, result.count(StatementStatus.ADD))
        assertEquals(1, result.count(StatementStatus.DUPLICATE))
        val trade = result.additions.single()
        assertEquals(2, result.rows.first().line)
        assertEquals(TradeMatch.STATEMENT, trade.evidence?.source)
        assertEquals("100", trade.evidence?.first?.orderId)
        assertEquals("202", trade.evidence?.second?.id)
        assertEquals(2_000_000L, trade.grossPnlMicros)
        assertEquals(1_240_000L, trade.feesMicros)
        assertEquals(760_000L, trade.netPnlMicros)
        assertEquals(Instant.parse("2026-12-15T15:00:00Z").toEpochMilliseconds(), trade.openedAtMs)
        assertEquals(1, preview(STATEMENT_SAMPLE, result.additions).count(StatementStatus.DUPLICATE))
    }

    @Test fun previewRejectsOnlyExpiredClosesAndKeepsEarlierOpeningLegs() {
        val boundary = line.replace("2026-12-15T15:00:00Z", "2026-04-01T00:00:00Z")
            .replace("2026-12-15T15:05:00Z", "2026-06-16T00:00:00Z")
        val expired = boundary.replace("2026-06-16T00:00:00Z", "2026-06-15T23:59:59.999Z")
        val result = preview(csv(expired, boundary))
        assertEquals(StatementStatus.CONFLICT, result.rows.first().status)
        assertTrue("6 个月" in result.rows.first().reason)
        assertEquals(Instant.parse("2026-04-01T00:00:00Z").toEpochMilliseconds(),
            result.additions.single().evidence?.first?.timeMs)
    }

    @Test fun providerPairWithAnotherCloseIdIsNotAddedAndChangesCannotReplaceIt() {
        val sample = preview(STATEMENT_SAMPLE).additions.single()
        val legs = checkNotNull(sample.evidence)
        val known = sample.copy(id = "server-A", evidence = legs.copy(source = TradeMatch.TDV_PAIR,
            first = legs.first.copy(tradingDay = "2026-12-15")))
        assertTrue(sameStatementPair(known, sample))
        assertTrue(sameStatementPair(known, sample.copy(evidence = legs.copy(first = legs.second, second = legs.first))))
        assertFalse(sameStatementPair(known, sample.copy(symbol = "MESH7")))
        assertFalse(sameStatementPair(known, sample.copy(evidence = null)))
        val same = preview(STATEMENT_SAMPLE, listOf(known))
        assertEquals(StatementStatus.DUPLICATE, same.rows.single().status)
        val changed = preview(csv(line.replace("1.24,0.76", "1.00,1.00")), listOf(known))
        assertTrue(changed.additions.isEmpty())
        assertEquals(StatementStatus.CORRECTION, changed.rows.single().status)
        val edited = preview(csv(line.replace("100,201", "102,201")), listOf(known))
        assertEquals(StatementStatus.CONFLICT, edited.rows.single().status)
        val old = preview(STATEMENT_SAMPLE, listOf(known.copy(evidence = null)))
        assertEquals(StatementStatus.CONFLICT, old.rows.single().status)
    }

    @Test fun partialClosesValidateBothOriginalAndRemainingQuantitiesRegardlessOfRowOrder() {
        val a = line.replace("201,1,", "201,2,")
        fun next(id: String) = a.replace("pair-81", "pair-$id").replace("101,202", "101,$id")
        val b = next("203")
        val c = next("204")
        val valid = preview(csv(a, b, b))
        assertEquals(2, valid.additions.size)
        assertEquals(1, valid.count(StatementStatus.DUPLICATE))
        assertEquals(200L, valid.additions.first().evidence?.first?.lotsHundredths)
        assertEquals(100L, valid.additions.first().lotsHundredths)
        assertEquals(StatementStatus.CONFLICT, preview(csv(c), valid.additions).rows.single().status)
        assertEquals(3, preview(csv(a, b, c)).count(StatementStatus.CONFLICT))
        assertEquals(3, preview(csv(c, b, a)).count(StatementStatus.CONFLICT))
        assertEquals(2, preview(csv(a, a.replace("1.24,0.76", "1.00,1.00"))).count(StatementStatus.CONFLICT))
        val collision = line.replace("201", "900").replace("202,", "901,")
        assertEquals(2, preview(csv(line, collision)).count(StatementStatus.CONFLICT))
    }

    @Test fun invalidCurrenciesUnresolvedSymbolsChangedAccountsAndBadNumbersCannotEnterAnalytics() {
        for (invalid in listOf(
            line.replace("TDV", "RITHMIC"), line.replace("demo-42", "demo-43"), line.replace("SIM-A", "SIM-B"),
            line.replace("USD", "EUR"), line.replace("MNQH7", "MNQ"), line.replace("BUY", "SHORT"),
            line.replace("201,1", "201,0"), line.replace("BUY,1", "BUY,2"), line.replace("201,1", "201,1.25"),
            line.replace("15:00:00Z", "15:00:00"), line.replace("15:05:00Z", "14:05:00Z"),
            line.replace("2026-12-15", "2026-12-20"), line.replace("21000.00", "21000.01"),
            line.replace("0.76", "0.75"), line.replace("1.24", "-1.24"), line.replace("201", "—"),
            line.replace("201", "202"), line.replace("100,", "101,"), line.replace("101,", "0101,"),
            line.replace("1.24", "99999999999999999999999999999"), line.dropLast(4),
        )) assertEquals(StatementStatus.CONFLICT, preview(csv(invalid)).rows.single().status, invalid)
        assertTrue(preview(STATEMENT_SAMPLE, target = account.copy(accountId = "SIM-B")).additions.isEmpty())
        assertTrue(preview(STATEMENT_SAMPLE, spec = instrument.copy(isContinuous = true)).additions.isEmpty())
        assertTrue(preview(line).additions.isEmpty())
        assertTrue(preview(csv("\"unterminated", line)).additions.isEmpty())
        assertTrue(preview(csv(*Array(5001) { "" })).additions.isEmpty())
    }

    @Test fun rawFillsAndSameOrderSideMustAgreeWithoutMatchingByTimestamp() {
        val sample = preview(STATEMENT_SAMPLE).additions.single()
        val a = checkNotNull(sample.evidence).first
        val conflict = preview(STATEMENT_SAMPLE, executions = listOf(a.copy(price = a.price + 25)))
        assertEquals(StatementStatus.CONFLICT, conflict.rows.single().status)
        val another = a.copy(id = "800")
        assertEquals(1, preview(STATEMENT_SAMPLE, executions = listOf(another)).additions.size)
        val wrong = preview(STATEMENT_SAMPLE, executions = listOf(another.copy(side = Side.SELL)))
        assertEquals(StatementStatus.CONFLICT, wrong.rows.single().status)
    }

    @Test fun rithmicSupportsOpaqueIdentifiersAndShortSide() {
        val rit = LedgerAccount(BrokerDescriptor("rithmic-paper-sim", "R", "",
            environment = BrokerEnvironment.RITHMIC_PAPER), "Demo", "SIM-A")
        val short = line.replace("TDV,tradovate-demo-42", "RITHMIC,rithmic-paper-sim")
            .replace("BUY", "SELL").replace("100,201,", "A-123,F-001,")
            .replace("101,202,", "A-456,F-002,").replace("0.76", "-3.24")
        val result = preview(csv(short), target = rit)
        val trade = result.additions.single()
        assertEquals(Side.SELL, trade.side)
        assertEquals(Side.BUY, trade.evidence?.second?.side)
        assertEquals("F-001", trade.evidence?.first?.id)
        assertEquals(-3_240_000L, trade.netPnlMicros)
        assertTrue(preview(csv(short), result.additions, target = rit).additions.isEmpty())
    }
}
