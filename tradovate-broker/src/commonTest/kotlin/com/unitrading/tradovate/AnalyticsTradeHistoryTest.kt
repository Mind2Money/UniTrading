package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsTradeHistoryTest {
    private fun json(value: String) = Json.parseToJsonElement(value)
    private val origin = Instant.parse("2026-10-28T10:00:00Z").toEpochMilliseconds()
    private val end = origin + 3_600_001
    private val pair = json("""{"id":1,"positionId":90,"buyFillId":1,"sellFillId":2,"qty":1,"buyPrice":5500,"sellPrice":5501,"active":true}""").jsonObject
    private val pairs = JsonArray(listOf(pair))
    private val fills = json("""[
        {"id":1,"orderId":10,"contractId":200,"action":"Buy","qty":1,"price":5500,"active":true,"timestamp":"2026-10-28T10:00:00Z","tradeDate":{"year":2026,"month":10,"day":28}},
        {"id":2,"orderId":20,"contractId":200,"action":"Sell","qty":1,"price":5501,"active":true,"timestamp":"2026-10-28T11:00:00Z","tradeDate":"2026-10-29"}]
    """).jsonArray
    private val orders = json("""[{"id":10,"accountId":100,"contractId":200},{"id":20,"accountId":100,"contractId":200}]""").jsonArray
    private val spec = Instrument("MESZ6", "MES", "Futures", 6, 250000, 1250000)

    private fun source(ordersInBook: JsonArray = orders, known: Map<Long, Long?> = emptyMap()): TdvHistorySource {
        val book = EntityBook().apply {
            snapshot(buildJsonObject {
                put("fills", fills)
                put("orders", ordersInBook)
                put("currencies", json("""[{"id":1,"name":"USD"}]"""))
            })
        }
        return TdvHistorySource(7, 1, "host", FeeEndpoint.DEPS, book, mapOf(200L to spec), known)
    }

    @Test fun brokerDateIsOptionalAndValidatedIndependentlyOfTimestamp() {
        assertEquals("2026-10-28", fills[0].jsonObject.fillTradeDate())
        assertEquals("2026-10-29", fills[1].jsonObject.fillTradeDate())
        assertNull(json("""{"tradeDate":{"year":2026,"month":2,"day":29}}""").jsonObject.fillTradeDate())
        assertNull(json("""{"tradeDate":"2026-13-01"}""").jsonObject.fillTradeDate())
        assertNull(json("""{"timestamp":"2026-10-28T23:00:00Z"}""").jsonObject.fillTradeDate())
    }

    @Test fun emptyPairListAndBlockedOrDisconnectedReadsNeverProveAbsence() = runTest {
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-history-test-token-123456",
            null, 42, "test", 4_102_444_800_000), MockTradovateWire(), backgroundScope, budgets = TradovateRequestBudgets())
        assertEquals(HistoryGap.UNAVAILABLE, broker.analyticsHistory("100", null, origin, end).gap)
        val empty = source().read(100, null, origin, end, FeeReadPolicy(), { 0 }) { JsonArray(emptyList()) }
        assertTrue(empty.executions.isEmpty() && empty.trades.isEmpty())
        assertEquals(1, empty.pages)
        assertFalse(empty.pagesComplete)
        assertEquals(HistoryGap.UNKNOWN_COVERAGE, empty.gap)
        for ((status, reason) in listOf(403 to HistoryGap.NO_PERMISSION, 429 to HistoryGap.RATE_LIMIT, 500 to HistoryGap.FAILED)) {
            val blocked = source().read(100, null, origin, end, FeeReadPolicy(), { 0 }) {
                throw TradovateRemoteException(status, "denied")
            }
            assertEquals(reason, blocked.gap)
            assertFalse(blocked.pagesComplete)
            assertEquals(0, blocked.pages)
        }
    }

    @Test fun partialAccountAndWrongSymbolNeverBorrowAnotherAccountsFill() = runTest {
        val mixed = JsonArray(listOf(orders[0], json("""{"id":20,"accountId":101,"contractId":200}""")))
        val result = source(mixed).read(100, null, origin, end, FeeReadPolicy(), { 0 }) {
            assertEquals("fillPair/list", it)
            pairs
        }
        assertTrue(result.trades.isEmpty())
        assertEquals("1", result.executions.single().id)
        assertEquals(HistoryGap.MISSING_LEG, result.gap)
        val excluded = source().read(100, "MNQZ6", origin, end, FeeReadPolicy(), { 0 }) {
            assertEquals("fillPair/list", it)
            pairs
        }
        assertTrue(excluded.trades.isEmpty() && excluded.executions.isEmpty())
    }

    @Test fun cachedDetailsAreReusedAndFeesNeverAssumedZeroAfterRateLimit() = runTest {
        val calls = mutableListOf<String>()
        val partial = source().read(100, null, origin, end, FeeReadPolicy(), { 0 }) { path ->
            calls += path
            if (path == "fillPair/list") pairs else throw TradovateRemoteException(429, "limited")
        }
        assertEquals(listOf("fillPair/list", "fillFee/deps?masterid=1"), calls)
        assertEquals(HistoryGap.RATE_LIMIT, partial.gap)
        assertNull(partial.trades.single().netPnlMicros)
        val known = source(known = mapOf(1L to 500_000L, 2L to 700_000L))
            .read(100, "MESZ6", origin + 1, end, FeeReadPolicy(), { 0 }) {
                assertEquals("fillPair/list", it)
                pairs
            }
        assertEquals(3_800_000L, known.trades.single().netPnlMicros)
        assertEquals("2", known.executions.single().id)
        assertEquals("2026-10-29", known.trades.single().evidence!!.second.tradingDay)
        assertEquals("2026-10-28", known.trades.single().evidence!!.first.tradingDay)
    }

    @Test fun serverPairsHydrateOfflineLegsWithoutUpdatingLiveSessionOrSendingOrders() = runTest {
        val wire = MockTradovateWire()
        val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-history-test-token-123456", null, 42, "test", 4_102_444_800_000)
        val broker = TradovateBroker(session, wire, backgroundScope, budgets = TradovateRequestBudgets(testScheduler.timeSource))
        broker.connect()
        advanceTimeBy(15_000)
        runCurrent()
        val live = broker.openSession("100").state
        val before = live.value
        val start = wire.requests.size
        wire.snapshot = JsonObject(wire.snapshot + ("fillPairs" to pairs))
        wire.historyItems["fill"] = fills
        wire.historyItems["order"] = orders
        wire.feeResponses[1] = json("""[{"id":1,"commission":0.5,"commissionCurrencyId":1}]""").jsonArray
        wire.feeResponses[2] = json("""[{"id":2,"commission":0.7,"commissionCurrencyId":1}]""").jsonArray
        assertEquals(HistoryGap.NO_PERMISSION, broker.analyticsHistory("999", null, origin, end).gap)
        assertEquals(start, wire.requests.size)
        val batch = broker.analyticsHistory("100", "MESZ6", origin, end)
        assertEquals(HistoryGap.UNKNOWN_COVERAGE, batch.gap)
        assertFalse(batch.pagesComplete)
        assertEquals(3_800_000L, batch.trades.single().netPnlMicros)
        assertEquals("2026-10-29", batch.executions.single { it.id == "2" }.tradingDay)
        val sent = wire.requests.drop(start)
        assertTrue(sent.all { it.method == "GET" })
        assertEquals(listOf("fillPair/list", "fill/items", "order/items", "fillFee/items?ids=1,2"),
            sent.map { if (it.path.startsWith("fillFee/")) it.path else it.path.substringBefore('?') })
        wire.feeResponses[2] = json("""[{"id":2,"commission":0.7,"commissionCurrencyId":1,"exchangeCurrencyId":1}]""").jsonArray
        val incomplete = broker.analyticsHistory("100", "MESZ6", origin, end)
        assertEquals(HistoryGap.PARTIAL, incomplete.gap)
        assertNull(incomplete.trades.single().netPnlMicros)
        assertEquals(before.trades, live.value.trades)
        assertEquals(before.executions, live.value.executions)
        assertEquals(before.positions, live.value.positions)
        assertEquals(before.orders, live.value.orders)
    }
}
