package com.unitrading.app

import com.unitrading.broker.*
import io.ktor.client.HttpClient
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class HyperpropChartBrokerTest {
    private class Feed(private val id: String = "tradovate-demo-1", private val environment: BrokerEnvironment = BrokerEnvironment.REMOTE_DEMO) : BrokerPlugin {
        override val descriptor = BrokerDescriptor(id, "Data source $id", "test", true, environment)
        override val capabilities = BrokerCapabilities()
        override val instruments = listOf(
            Instrument("@MES", "MES", "continuous", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000, isContinuous = true, tradeSymbol = "MESZ6"),
            Instrument("MESZ6", "MES", "futures", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000))
        override val accounts = listOf(AccountInfo("feed-account", "feed"))
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot(quotes = mapOf("MESZ6" to Quote(548500, 548525, 1))))
        var disconnected = false
        var historyReads = 0
        override fun history(symbol: String, timeframe: Timeframe) = listOf(Candle(1, 1, 1, 1, 1))
        override suspend fun historicalRange(symbol: String, timeframe: Timeframe, startMs: Long, endMs: Long): HistoricalRangeResult {
            historyReads++
            return HistoricalRangeResult(generateSequence(startMs) { it + timeframe.millis }.takeWhile { it < endMs }
                .map { Candle(it, 100, 100, 100, 100) }.toList(), cacheable = true)
        }
        override fun disconnect() { disconnected = true }
        override fun openSession(accountId: String): AccountSession = error("Feed accounts must never handle Hyperprop orders")
    }
    @Test fun snapshotUsesHyperpropAccountsAndFeedChartButNeverTradesOnFeed() = runTest {
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"success":true,"data":{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a"]}}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"PRACTICE","current_balance":50000}]}"""
                "/trade/positions" -> """{"success":true,"data":[{"account_id":"a","contract":"MESZ6","quantity":1,"avg_entry_price":5485.25}]}"""
                "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                else -> error("Unexpected trading endpoint")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) }
        val feed = Feed()
        val broker = HyperpropChartBroker(feed, personal)
        try {
            broker.resynchronize()
            assertEquals("a", broker.accounts.single().id)
            assertTrue(broker.accounts.single().readOnly)
            assertEquals("MESZ6", broker.openSession("a").state.value.positions.single().symbol)
            assertEquals(feed.history("MESZ6", Timeframe.M1), broker.history("MESZ6", Timeframe.M1))
            assertFalse(broker.openSession("a").placeOrder("1", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).accepted)
            assertFalse(broker.openSession("a").cancelOrder("2", "order").accepted)
            assertFalse(broker.openSession("a").closePosition("3", broker.openSession("a").state.value.positions.single().id).accepted)
        } finally { broker.disconnect() }
        assertFalse(feed.disconnected)
    }

    @Test fun explicitSourceBindingCanChangeFeedWithoutDisconnectingEitherLogin() = runTest {
        val engine = HyperpropTestEngine { request ->
            val body = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"success":true,"data":{"access_token":"fake","session_type":"personal_api_key","scope":"read","account_ids":["a"]}}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"A"}]}"""
                "/trade/positions", "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                else -> error("no order may reach this test engine")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) }
        val tdv = Feed()
        val rim = Feed("rithmic-paper-2", BrokerEnvironment.RITHMIC_PAPER)
        val unbound = HyperpropUnboundBroker(personal)
        val registry = BrokerRegistry(listOf(tdv, rim, unbound))
        assertEquals(listOf(tdv, rim), hyperpropSources(registry.plugins))
        assertFalse(unbound.openSession("a").placeOrder("unbound", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).accepted)
        val first = bindHyperpropSource(registry, tdv, "feed-account")
        assertSame(tdv, first.chartFeed)
        val page = ReplayHistoryCache(now = { 1_000_000L }).loadMinutePage(first.chartFeed, "@MES", 120_000, 240_000,
            backward = false, cacheEnabled = false, useCache = false, limit = 2)
        assertEquals(2, page.candles.size)
        assertEquals(1, tdv.historyReads)
        assertEquals(0, rim.historyReads)
        val second = bindHyperpropSource(registry, rim, "feed-account")
        try {
            assertSame(rim, second.chartFeed)
            second.resynchronize()
            assertFalse(tdv.disconnected); assertFalse(rim.disconnected)
            assertEquals("a", second.openSession("a").account.id)
        } finally { registry.unregister(HYPERPROP_BROKER_ID) }
        assertFalse(tdv.disconnected); assertFalse(rim.disconnected)
    }
}

class HyperpropChartTradingTest {
    private val contract = "MESZ6"
    private class Feed : BrokerPlugin {
        override val descriptor = BrokerDescriptor("tradovate-demo-1", "Tradovate Demo", "test", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = listOf(Instrument("MESZ6", "MES", "futures", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000))
        override val accounts = listOf(AccountInfo("feed-account", "feed"))
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot(quotes = mapOf("MESZ6" to Quote(548500, 548525, kotlin.time.Clock.System.now().toEpochMilliseconds()))))
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override fun openSession(accountId: String): AccountSession = error("Never send Hyperprop orders through the feed")
    }

    @Test fun rechecksBaseCapacityAndWorkingOrdersImmediatelyBeforeSubmitting() = runTest {
        var pending = 2
        var pendingSide = "buy"
        var submits = 0
        var reduceOnlySent = false
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"trade","account_ids":["a"]}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"rule":{"max_contracts":1,"micro_conversion_ratio":10}}]}"""
                "/trade/positions" -> """{"success":true,"data":[{"account_id":"a","contract":"MESZ6","quantity":3,"avg_entry_price":5485.25}]}"""
                "/trade/orders/pending" -> """{"success":true,"data":[{"id":"o1","account_id":"a","contract":"MESZ6","quantity":$pending,"filled_quantity":0,"side":"$pendingSide","order_type":"limit","limit_price":5485.25,"status":"working"}]}"""
                "/trade/order" -> {
                    val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    reduceOnlySent = (body["reduce_only"] as? JsonPrimitive)?.booleanOrNull == true
                    submits++
                    """{"accepted":true,"command_id":"01234567-89ab-cdef-0123-456789abcdef","status":"queued"}"""
                }
                "/trade/commands/01234567-89ab-cdef-0123-456789abcdef" -> """{"success":true,"data":{"status":"succeeded"}}"""
                else -> error("Unexpected endpoint")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val broker = HyperpropChartBroker(Feed(), HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) })
        try {
            broker.resynchronize()
            val session = broker.openSession("a")
            val request = OrderRequest(contract, Side.BUY, OrderKind.MARKET, 300)
            assertEquals(500L, session.orderCapacity(request).maximumLotsHundredths)
            pending = 5 // Another client changed working exposure after the UI's calculation.
            assertFalse(session.placeOrder("too-large", request).accepted)
            assertEquals(0, submits)
            assertEquals(200L, session.orderCapacity(request).maximumLotsHundredths)
            assertTrue(session.placeOrder("within-limit", request.copy(lotsHundredths = 200)).accepted)
            assertTrue(session.placeOrder("reduce", request.copy(side = Side.SELL)).accepted)
            assertEquals(2, submits)
            assertFalse(reduceOnlySent, "An ordinary reduction within the base cap retains its previous behavior")
            pending = 13; pendingSide = "sell"
            broker.resynchronize()
            val reduction = request.copy(side = Side.SELL)
            assertTrue(session.preview(reduction).warnings.any { it.contains("仅减仓") })
            assertFalse(session.preview(reduction.copy(stopLoss = 548000)).valid, "Reduce-only orders cannot carry brackets")
            assertTrue(session.placeOrder("safe-reduction", reduction).accepted)
            assertTrue(reduceOnlySent)
        } finally { broker.disconnect() }
    }

    @Test fun practiceOrderAndCancelUseHyperpropAndAreIdempotent() = runTest { orderAndCancel("PRACTICE-1", "practice") }
    @Test fun nonPracticeOrderAndCancelUseHyperpropAndAreIdempotent() = runTest { orderAndCancel("LIVE-1", "live") }

    private suspend fun orderAndCancel(accountNumber: String, accountType: String) {
        var working = false
        var submits = 0
        var cancels = 0
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"success":true,"data":{"access_token":"fake","session_type":"personal_api_key","scope":"trade","account_ids":["a"]}}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"$accountNumber","account_type":"$accountType","current_balance":50000,"rule":{"max_contracts":1,"micro_conversion_ratio":10}}]}"""
                "/trade/positions" -> """{"success":true,"data":[]}"""
                "/trade/orders/pending" -> if (!working) """{"success":true,"data":[]}""" else """{"success":true,"data":[{"id":"o1","account_id":"a","contract":"MESZ6","quantity":1,"filled_quantity":0,"side":"buy","order_type":"limit","limit_price":5485.25,"status":"working"}]}"""
                "/trade/order" -> { assertEquals("req-place", request.headers["x-idempotency-key"]); submits++; working = true; """{"accepted":true,"command_id":"01234567-89ab-cdef-0123-456789abcdef","status":"queued"}""" }
                "/trade/order/cancel" -> { assertEquals("req-cancel", request.headers["x-idempotency-key"]); cancels++; working = false; """{"success":true,"data":{"accepted":true,"command_id":"01234567-89ab-cdef-0123-456789abcdef","status":"queued"}}""" }
                "/trade/commands/01234567-89ab-cdef-0123-456789abcdef" -> """{"success":true,"data":{"status":"succeeded"}}"""
                else -> error("Unexpected endpoint")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) }
        val broker = HyperpropChartBroker(Feed(), personal)
        try {
            broker.resynchronize()
            val session = broker.openSession("a")
            assertFalse(session.account.readOnly)
            assertTrue(session.account.name.contains(accountNumber))
            assertTrue(session.account.name.contains(accountType))
            val order = OrderRequest(contract, Side.BUY, OrderKind.LIMIT, 100, 548525, stopLoss = 548000)
            assertTrue(session.preview(order).valid)
            assertTrue(session.placeOrder("req-place", order).accepted)
            assertTrue(session.placeOrder("req-place", order).accepted)
            assertEquals(1, submits)
            assertEquals("o1", session.state.value.orders.single().id)
            assertTrue(session.cancelOrder("req-cancel", "o1").accepted)
            assertEquals(1, cancels)
            assertTrue(session.state.value.orders.isEmpty())
        } finally { broker.disconnect() }
    }
    @Test fun onlyExplicitLinkedVersionedPositionStopCanBeModified() = runTest { modifyStop("PRACTICE-1", "practice") }
    @Test fun nonPracticePositionStopCanBeModifiedWhenLinkedAndVersioned() = runTest { modifyStop("LIVE-1", "live") }

    private suspend fun modifyStop(accountNumber: String, accountType: String) {
        var stopPrice = 5480.0
        var modifications = 0
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"success":true,"data":{"access_token":"fake","session_type":"personal_api_key","scope":"trade","account_ids":["a"]}}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"$accountNumber","account_type":"$accountType","current_balance":50000}]}"""
                "/trade/positions" -> """{"success":true,"data":[{"position_id":"p1","state_version":7,"account_id":"a","contract":"MESZ6","quantity":1,"avg_entry_price":5485.25}]}"""
                "/trade/orders/pending" -> """{"success":true,"data":[{"id":"sl1","position_id":"p1","bracket_type":"stop_loss","updated_at":"2026-11-26T10:00:00Z","account_id":"a","contract":"MESZ6","quantity":1,"side":"sell","order_type":"stop","stop_price":$stopPrice,"status":"working"}]}"""
                "/trade/position/set-bracket" -> { assertEquals("req-edit", request.headers["x-idempotency-key"]); modifications++; stopPrice = 5480.25; """{"success":true,"data":{"cancelled_orders":[],"stop_loss_orders":[],"take_profit_orders":[]}}""" }
                "/trade/commands/01234567-89ab-cdef-0123-456789abcdef" -> """{"success":true,"data":{"status":"succeeded"}}"""
                else -> error("Unexpected endpoint")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val personal = HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) }
        val broker = HyperpropChartBroker(Feed(), personal)
        try {
            broker.resynchronize()
            val session = broker.openSession("a")
            val position = session.state.value.positions.single()
            assertTrue(position.protectionEditable)
            assertTrue(session.modifyProtection("req-edit", position.id, position.version, 548025, null).accepted)
            assertEquals(1, modifications)
            assertEquals(548025L, session.state.value.positions.single().stopLoss)
            assertFalse(session.modifyProtection("req-remove", position.id, position.version, null, null).accepted)
        } finally { broker.disconnect() }
    }

    @Test fun existingPositionCanBeAdjustedAndUsesDatedFeedContract() = runTest {
        var requests = 0
        var hasRule = true
        var lastReduceOnly = false
        val feed = Feed()
        feed.catalog.value = BrokerCatalog(feed.instruments + Instrument("@MES", "MES", "continuous", 2,
            tickSize = 25, tickValueMicrosPerLot = 1_250_000, isContinuous = true, tradeSymbol = "MESZ6"), feed.accounts)
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"trade","account_ids":["a"]}"""
                "/trade/accounts" -> if (hasRule) """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"PRACTICE-1","rule":{"max_contracts":1,"micro_conversion_ratio":10}}]}"""
                    else """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"},"account_number":"PRACTICE-1"}]}"""
                "/trade/positions" -> """{"success":true,"data":{"positions":[{"account_id":"a","contract":"MESZ6","quantity":2,"avg_entry_price":5485.25,"state_version":7}]}}"""
                "/trade/orders/pending" -> """{"success":true,"data":[]}"""
                "/trade/order" -> {
                    val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    assertEquals("MESZ6", body["contract"]?.jsonPrimitive?.content)
                    assertFalse("stop_loss" in body); assertFalse("take_profit" in body)
                    lastReduceOnly = (body["reduce_only"] as? JsonPrimitive)?.booleanOrNull == true
                    requests++
                    """{"accepted":true,"command_id":"01234567-89ab-cdef-0123-456789abcdef","status":"queued"}"""
                }
                "/trade/commands/01234567-89ab-cdef-0123-456789abcdef" -> """{"success":true,"data":{"status":"succeeded"}}"""
                else -> error("Unexpected endpoint")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val broker = HyperpropChartBroker(feed, HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) })
        try {
            broker.resynchronize()
            val session = broker.openSession("a")
            val add = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MES")
            val reduce = OrderRequest("MESZ6", Side.SELL, OrderKind.MARKET, 100, sourceSymbol = "@MES")
            assertTrue(session.placeOrder("add", add).accepted)
            assertTrue(session.placeOrder("reduce", reduce).accepted)
            assertEquals(2, requests)
            hasRule = false
            broker.resynchronize()
            assertFalse(session.placeOrder("missing-rule-add", add).accepted, "Missing base rule must block adding risk")
            assertTrue(session.placeOrder("missing-rule-reduce", reduce).accepted, "A position may still be reduced")
            assertTrue(lastReduceOnly, "Missing base rule must send the reduction as reduce-only")
            assertEquals(3, requests)
            feed.catalog.value = feed.catalog.value.copy(instruments = feed.catalog.value.instruments.map {
                if (it.symbol == "@MES") it.copy(tradeSymbol = "MESH7") else it
            })
            assertFalse(session.placeOrder("stale-contract", add).accepted)
            assertEquals(3, requests)
        } finally { broker.disconnect() }
    }

    @Test fun setAndRemovePositionStopUseOfficialDirectEndpoints() = runTest {
        var stop = false
        val engine = HyperpropTestEngine { request ->
            val payload = when (request.url.encodedPath) {
                "/trade/api-keys/session" -> """{"access_token":"fake","session_type":"personal_api_key","scope":"trade","account_ids":["a"]}"""
                "/trade/accounts" -> """{"success":true,"data":[{"id":"a","organization":{"name":"Traders Launch"}}]}"""
                "/trade/positions" -> """{"success":true,"data":{"positions":[{"account_id":"a","contract":"MESZ6","quantity":1,"avg_entry_price":5485.25,"state_version":7}]}}"""
                "/trade/orders/pending" -> if (!stop) """{"success":true,"data":[]}""" else """{"success":true,"data":[{"id":"sl1","bracket_type":"stop_loss","account_id":"a","contract":"MESZ6","quantity":1,"side":"sell","order_type":"stop","stop_price":5480.25,"status":"working"}]}"""
                "/trade/position/set-bracket" -> {
                    val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    assertEquals("MESZ6", body["contract"]?.jsonPrimitive?.content)
                    assertEquals("5480.25", body["stop_loss"]?.jsonPrimitive?.content)
                    assertFalse("take_profit" in body)
                    stop = true
                    """{"success":true,"data":{"cancelled_orders":[],"stop_loss_orders":[],"take_profit_orders":[]}}"""
                }
                "/trade/order/detach-bracket" -> {
                    val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                    assertEquals("sl1", body["order_id"]?.jsonPrimitive?.content)
                    assertEquals("stop_loss", body["leg"]?.jsonPrimitive?.content)
                    stop = false
                    """{"success":true,"data":{"order":{"id":"sl1"}}}"""
                }
                else -> error("Unexpected endpoint ${request.url.encodedPath}")
            }
            respond(payload, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val broker = HyperpropChartBroker(Feed(), HyperpropPersonalSession.connect("hpp_test_example") { HttpClient(engine) })
        try {
            broker.resynchronize()
            val session = broker.openSession("a")
            val initial = session.state.value.positions.single()
            assertTrue(initial.protectionEditable)
            assertTrue(session.modifyProtection("set-stop", initial.id, initial.version, 548025, null).accepted)
            val protected = session.state.value.positions.single()
            assertEquals(548025L, protected.stopLoss)
            assertFalse(session.modifyProtection("stale", protected.id, initial.version, null, null).accepted)
            assertTrue(session.modifyProtection("remove-stop", protected.id, protected.version, null, null).accepted)
            assertNull(session.state.value.positions.single().stopLoss)
        } finally { broker.disconnect() }
    }
}
