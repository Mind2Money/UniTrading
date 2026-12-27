package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicAnalyticsTest {
    private val end = (FAKE_TIME / 1_000).toInt()
    private val start = FAKE_TIME - 600_000

    private suspend fun TestScope.connected(server: FakeRithmicServer): RithmicBroker {
        val env = RithmicEnvironment.TEST
        val creds = RithmicCredentials(env, FAKE_GATEWAY, env.defaultSystemName, "tester@example.com", "test-password")
        val broker = RithmicBroker(creds, server, backgroundScope, { FAKE_TIME })
        broker.connect()
        runCurrent()
        return broker
    }

    private fun fill(id: String, side: String, age: Int, symbol: String = "MESZ6", account: String = "ACC1"): ProtoWriter.() -> Unit = {
        string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME"); string(Rf.ACCOUNT_ID, account)
        string(Rf.FILL_ID, id); string(Rf.BASKET_ID, "ORDER-$id"); string(Rf.TRANSACTION_TYPE, side)
        double(Rf.FILL_PRICE, if (side == "B") 5500.0 else 5501.0); int32(Rf.FILL_SIZE, 1)
        int32(Rf.SSBOE, end - age)
    }

    private fun message(row: ProtoWriter.() -> Unit) =
        decodeProto(ProtoWriter().int32(Rf.TEMPLATE_ID, Rt.RESPONSE_SHOW_FILL_HISTORY).apply(row).toByteArray())

    private val terminal = message { string(Rf.RP_CODE, "0") }

    @Test fun offlineFillsAreReconciledWithoutChangingTradingStateOrResubscribing() = runTest {
        val server = FakeRithmicServer().apply {
            fillHistoryListed = false
            productMaxOrder = mapOf("MES" to 5)
            productCommission = mapOf("MES" to 0.75)
        }
        val broker = connected(server)
        val session = broker.openSession("ACC1")
        val before = session.state.value
        val catalogue = broker.catalog.value
        val count = server.requests.size
        server.fillHistoryOverride = listOf(fill("C", "S", 30, "MESH7"), fill("O", "B", 50, "MESH7"), fill("C", "S", 30, "MESH7"))
        val result = broker.analyticsHistory("ACC1", "MESH7", start, FAKE_TIME)
        assertTrue(result.pagesComplete)
        assertNull(result.gap)
        assertEquals(1, result.pages)
        assertEquals(2, result.executions.size)
        val close = result.trades.single()
        assertEquals("ORDER-O", close.evidence?.first?.orderId)
        assertEquals("ORDER-C", close.evidence?.second?.orderId)
        assertEquals(3_500_000L, close.netPnlMicros)
        assertEquals(result, broker.analyticsHistory("ACC1", "MESH7", start, FAKE_TIME))
        assertEquals(before, session.state.value)
        assertEquals(catalogue, broker.catalog.value)
        assertTrue(server.requests.drop(count).all { it.templateId in setOf(Rt.REQUEST_SHOW_FILL_HISTORY, Rt.REQUEST_REFERENCE_DATA) })
        assertEquals(end - 600, server.requests(Rt.REQUEST_SHOW_FILL_HISTORY).last().int(Rf.START_INDEX))
    }

    @Test fun onlyWithinWindowAndOnlyForAnEntitledAccount() = runTest {
        val server = FakeRithmicServer().apply { fillHistoryListed = false }
        val broker = connected(server)
        val cutoff = FAKE_TIME - 7 * 86_400_000L
        assertEquals(HistoryGap.WINDOW, broker.analyticsHistory("ACC1", null, 0, cutoff).gap)
        assertEquals(HistoryGap.NO_PERMISSION, broker.analyticsHistory("other", null, start, FAKE_TIME).gap)
        assertEquals(1, server.requests(Rt.REQUEST_SHOW_FILL_HISTORY).size)
        val empty = broker.analyticsHistory("ACC1", null, 0, FAKE_TIME + 5_000)
        assertEquals(cutoff, empty.fromMs)
        assertEquals(FAKE_TIME, empty.untilMs)
        assertNull(empty.gap)
        assertTrue(empty.executions.isEmpty() && empty.trades.isEmpty())
        broker.disconnect()
        assertEquals(HistoryGap.UNAVAILABLE, broker.analyticsHistory("ACC1", null, start, FAKE_TIME).gap)
    }

    @Test fun aNonFlatStartingPositionAndMissingKnownFillsCannotProduceCloses() = runTest {
        val server = FakeRithmicServer().apply { fillHistoryListed = false }
        val broker = connected(server)
        server.fillHistoryOverride = listOf(fill("E", "B", 80), fill("C", "S", 40), fill("U", "S", 20))
        val result = broker.analyticsHistory("ACC1", null, start, FAKE_TIME)
        assertEquals(HistoryGap.POSITION, result.gap)
        assertTrue(result.pagesComplete && result.trades.isEmpty())
        assertEquals(3, result.executions.size)
        server.fillHistoryOverride = listOf(fill("X", "B", 80), fill("Y", "S", 80))
        val tied = broker.analyticsHistory("ACC1", null, start, FAKE_TIME)
        assertEquals(HistoryGap.CONFLICT, tied.gap)
        assertTrue(tied.trades.isEmpty())
        server.fillHistoryOverride = listOf(fill("X", "B", 80, account = "OTHER"))
        val foreign = broker.analyticsHistory("ACC1", null, start, FAKE_TIME)
        assertEquals(HistoryGap.PARTIAL, foreign.gap)
        assertTrue(foreign.executions.isEmpty())
        val existing = FakeRithmicServer()
        val previous = connected(existing)
        existing.fillHistoryListed = false
        val missing = previous.analyticsHistory("ACC1", null, FAKE_TIME - 4_000_000, FAKE_TIME)
        assertEquals(HistoryGap.MISSING_LEG, missing.gap)
        assertTrue(missing.trades.isEmpty())
    }

    @Test fun theVerificationSuffixIsNeverAttributedToAnEarlierInterval() = runTest {
        val server = FakeRithmicServer().apply { fillHistoryListed = false }
        val broker = connected(server)
        server.fillHistoryOverride = listOf(fill("X", "B", 80), fill("Y", "S", 40))
        val result = broker.analyticsHistory("ACC1", null, start, FAKE_TIME - 40_000)
        assertNull(result.gap)
        assertEquals("X", result.executions.single().id)
        assertTrue(result.trades.isEmpty())
        assertEquals(end, server.requests(Rt.REQUEST_SHOW_FILL_HISTORY).last().int(Rf.FINISH_INDEX))
    }

    @Test fun cappedRepliesRequireEverySplitAndDeduplicateTheBoundary() = runTest {
        val first = message(fill("A", "B", 4))
        val edge = message(fill("B", "S", 3))
        val last = message(fill("C", "B", 1))
        val capped = List(FILL_HISTORY_LIMIT) { first } + terminal
        val result = readFillReplay("ACC1", null, end - 6, end) { l, r ->
            when {
                l == end - 6 && r == end -> capped
                l == end - 6 -> listOf(first, edge, terminal)
                else -> listOf(edge, last, terminal)
            }
        }
        assertNull(result.gap)
        assertEquals(3, result.pages)
        assertEquals(setOf("A", "B", "C"), result.fills.map { it.id }.toSet())
        val partial = readFillReplay("ACC1", null, end - 6, end) { l, r ->
            if (l == end - 6 && r == end) capped else listOf(terminal)
        }
        assertEquals(HistoryGap.PARTIAL, partial.gap)
        assertEquals("A", partial.fills.single().id)
        val saturated = readFillReplay("ACC1", null, end - 4, end - 3) { _, _ -> capped }
        assertEquals(HistoryGap.PARTIAL, saturated.gap)
        assertEquals(1, saturated.pages)
    }

    @Test fun absenceOfTerminalEvidenceAndRejectedRequestsAreNotEmptyCoverage() = runTest {
        val row = message(fill("A", "B", 1))
        suspend fun pages(vararg parts: ProtoMessage) = readFillReplay("ACC1", null, end - 9, end) { _, _ -> parts.toList() }
        assertEquals(HistoryGap.PARTIAL, pages(row).gap)
        assertEquals(HistoryGap.UNKNOWN_COVERAGE, pages(message { string(Rf.RP_CODE, "7") }).gap)
        assertEquals(HistoryGap.PARTIAL, pages(message { string(Rf.FILL_ID, "bad") }, terminal).gap)
        val denied = readFillReplay("ACC1", null, end - 9, end) { _, _ -> throw RithmicRemoteException("13", "permission denied") }
        assertEquals(HistoryGap.NO_PERMISSION, denied.gap)
    }
}
