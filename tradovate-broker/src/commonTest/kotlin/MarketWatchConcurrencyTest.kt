package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Delayed server responses exercise ordering without measuring wall-clock performance. */
class MarketWatchConcurrencyTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private inner class Wire(includeThirdProduct: Boolean = false, includePriceProducts: Boolean = false, val delegate: MockTradovateWire = MockTradovateWire()) : TradovateWire by delegate {
        var now = timestamp("2026-12-29T12:00Z")!!
        val roots = if (includePriceProducts) listOf("MGC", "MCL") else if (includeThirdProduct) listOf("MES", "MNQ", "RTY") else listOf("MES", "MNQ")
        val quoteSubscriptions = mutableSetOf<String>()
        val closedBarRequests = mutableListOf<String>()
        val activeCharts = mutableSetOf<Long>()
        val contracts = roots.flatMapIndexed { index, root ->
            listOf("Z6", "H7", "M7").mapIndexed { month, suffix ->
                json("""{"id":${200 + index * 10 + month},"name":"$root$suffix","contractMaturityId":${300 + index * 10 + month}}""")
            }
        }
        val maturities = roots.flatMapIndexed { index, _ -> (0..2).map { month ->
            json("""{"id":${300 + index * 10 + month},"productId":${400 + index},"expirationMonth":202706,"expirationDate":"2027-06-20T00:00:00Z"}""")
        } }
        private val products = roots.mapIndexed { index, root ->
            json("""{"id":${400 + index},"name":"$root","description":"$root futures","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":5}""")
        }
        val mappingRequests = mutableMapOf<String, Int>()
        val mappingGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        var slowSearchGate: CompletableDeferred<Unit>? = null
        var slowSearchRequests = 0
        var cancelledSearches = 0
        private var nextChart = 1000L

        init {
            delegate.snapshot = JsonObject(delegate.snapshot + mapOf(
                "contracts" to JsonArray(contracts), "contractMaturities" to JsonArray(maturities),
                "products" to JsonArray(products),
            ))
        }

        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement = when {
            path == "contract/suggest?t=SLOW&l=100" -> {
                slowSearchRequests++
                try { slowSearchGate?.await() }
                catch (cancel: CancellationException) { cancelledSearches++; throw cancel }
                JsonArray(emptyList())
            }
            path.startsWith("contractMaturity/deps?") -> {
                val product = path.substringAfter("masterid=").toLong()
                val root = products.single { it.long("id") == product }.str("name")!!
                mappingRequests[root] = mappingRequests.getOrElse(root) { 0 } + 1
                mappingGates[root]?.await()
                JsonArray(maturities.filter { it.long("productId") == product })
            }
            path.startsWith("contract/ldeps?") -> {
                val ids = path.substringAfter("masterids=").split(',').map(String::toLong)
                JsonArray(contracts.filter { it.long("contractMaturityId") in ids })
            }
            path.startsWith("tradingSession/ldeps?") -> {
                val ids = path.substringAfter("masterids=").split(',').map(String::toLong)
                JsonArray(ids.flatMap { id -> (28..31).map { day ->
                    json("""{"contractMaturityId":$id,"tradeDate":{"year":2026,"month":12,"day":$day},"startTime":"2026-12-${day - 1}T23:30Z","endTime":"2026-12-${day}T23:00Z"}""")
                } })
            }
            else -> delegate.request(hosts, token, method, path, body)
        }

        override suspend fun socket(url: String): TradovateWireSocket {
            val socket = delegate.socket(url)
            if (!url.contains("md")) return socket
            return object : TradovateWireSocket by socket {
                override suspend fun send(text: String) {
                    val parts = text.split('\n')
                    when (parts.first()) {
                        "md/subscribequote" -> {
                            val symbol = requireNotNull(json(text.substringAfter("\n\n")).str("symbol"))
                            quoteSubscriptions.add(symbol)
                            delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"mode":"RealTime"}}]""")
                        }
                        "md/getChart" -> {
                            val body = json(text.substringAfter("\n\n"))
                            val symbol = requireNotNull(body.str("symbol"))
                            val description = body["chartDescription"]!!.jsonObject
                            val range = body["timeRange"]!!.jsonObject
                            val start = requireNotNull(range.str("asFarAsTimestamp")?.let(::timestamp))
                            val daily = description.str("underlyingType") == "DailyBar"
                            if (!daily) {
                                assertEquals(5L, description.long("elementSize"))
                                assertEquals(start + 599_999L, range.str("closestTimestamp")?.let(::timestamp))
                                closedBarRequests.add(symbol)
                            }
                            val id = ++nextChart
                            activeCharts.add(id)
                            val alias = symbol.startsWith("@")
                            val root = if (alias) symbol.removePrefix("@") else roots.first { symbol.startsWith(it) }
                            val base = 5500 + roots.indexOf(root) * 100 +
                                if (alias || symbol.endsWith("Z6")) 0 else if (symbol.endsWith("H7")) 10 else 20
                            val bars = if (daily) {
                                val time = kotlin.time.Instant.fromEpochMilliseconds(start)
                                val volume = if (alias || symbol.endsWith("Z6")) 1000 else 10
                                """{"timestamp":"$time","open":$base,"high":$base,"low":$base,"close":$base,"upVolume":$volume,"downVolume":0}"""
                            } else (0..1).joinToString(",") { index ->
                                val time = kotlin.time.Instant.fromEpochMilliseconds(start + index * 300_000L)
                                val price = base + index * 0.25
                                """{"timestamp":"$time","open":$price,"high":$price,"low":$price,"close":$price}"""
                            }
                            delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"historicalId":$id,"realtimeId":$id,"mode":"RealTime"}}]""")
                            delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"db","bars":[$bars]},{"id":$id,"eoh":true}]}}]""")
                        }
                        "md/cancelChart" -> {
                            val id = requireNotNull(json(text.substringAfter("\n\n")).long("subscriptionId"))
                            activeCharts.remove(id)
                            socket.send(text)
                        }
                        else -> socket.send(text)
                    }
                }
            }
        }
    }

    private suspend fun TestScope.ready(wire: Wire): TradovateBroker {
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO,
            "test-access-token-1234567890", "test-md-token-1234567890", 42, "test", 4_102_444_800_000),
            wire, backgroundScope, now = { wire.now })
        broker.connect()
        assertEquals(wire.roots.map { "@$it" }.toSet(), broker.instruments.filter { it.isContinuous }.map { it.symbol }.toSet())
        return broker
    }

    @Test fun watchListMatchesTwoProductsWithoutOpeningTheirCharts() = runTest {
        val wire = Wire(includePriceProducts = true).apply { roots.forEach { mappingGates[it] = CompletableDeferred() } }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@MGC", "@MCL"))
        advanceTimeBy(3_000); runCurrent()
        assertEquals(setOf("MGC", "MCL"), wire.mappingRequests.keys, "Both products can discover months concurrently")
        wire.mappingGates.values.forEach { it.complete(Unit) }
        advanceTimeBy(20_000); runCurrent()
        assertEquals(setOf("@MGC", "@MCL"), wire.closedBarRequests.filter { it.startsWith("@") }.toSet())
        assertEquals(setOf("MGCZ6", "MCLZ6"), wire.quoteSubscriptions)
        assertTrue(wire.activeCharts.isEmpty(), "Historical matching subscriptions are retired")
        assertEquals("MGCZ6", broker.instruments.single { it.symbol == "@MGC" }.executionSymbol)
        assertEquals("MCLZ6", broker.instruments.single { it.symbol == "@MCL" }.executionSymbol)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun indexWatchListMatchesTwoProductsWithoutOpeningTheirCharts() = runTest {
        val wire = Wire().apply { roots.forEach { mappingGates[it] = CompletableDeferred() } }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@MES", "@MNQ"))
        advanceTimeBy(3_000); runCurrent()
        assertEquals(setOf("MES", "MNQ"), wire.mappingRequests.keys, "Both products can discover months concurrently")
        wire.mappingGates.values.forEach { it.complete(Unit) }
        advanceTimeBy(20_000); runCurrent()
        assertEquals(setOf("@MES", "@MNQ"), wire.closedBarRequests.filter { it.startsWith("@") }.toSet())
        assertEquals(setOf("MESZ6", "MNQZ6"), wire.quoteSubscriptions)
        assertTrue(wire.activeCharts.isEmpty(), "Historical matching subscriptions are retired")
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals("MNQZ6", broker.instruments.single { it.symbol == "@MNQ" }.executionSymbol)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun editingWatchListKeepsAnExistingSymbolSearchAlive() = runTest {
        val wire = Wire().apply { slowSearchGate = CompletableDeferred() }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@SLOW", "@MES"))
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, wire.slowSearchRequests)
        broker.watchQuotes(linkedSetOf("@MNQ", "@SLOW", "@MES"))
        advanceTimeBy(1_000); runCurrent()
        broker.watchQuotes(linkedSetOf("@MES", "@SLOW"))
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, wire.slowSearchRequests, "Unchanged symbols must reuse the work already in flight")
        assertEquals(0, wire.cancelledSearches)
        wire.slowSearchGate!!.complete(Unit)
    }

    @Test fun slowSearchDoesNotDelayAnotherProductsPriceMatch() = runTest {
        val wire = Wire().apply { slowSearchGate = CompletableDeferred() }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@SLOW", "@MES"))
        advanceTimeBy(8_000); runCurrent()
        assertFalse(wire.slowSearchGate!!.isCompleted)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        wire.slowSearchGate!!.complete(Unit)
    }

    @Test fun blockedMetadataDoesNotDelayAnotherProductsPriceMatch() = runTest {
        val wire = Wire().apply { mappingGates["MES"] = CompletableDeferred() }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@MES", "@MNQ"))
        advanceTimeBy(10_000); runCurrent()
        assertFalse(wire.mappingGates.getValue("MES").isCompleted)
        assertEquals("MNQZ6", broker.instruments.single { it.symbol == "@MNQ" }.executionSymbol)
        wire.mappingGates.getValue("MES").complete(Unit)
    }

    @Test fun concurrentRequestsShareCandidateDiscovery() = runTest {
        val wire = Wire().apply { mappingGates["MES"] = CompletableDeferred() }
        val broker = ready(wire)
        broker.watchQuotes(setOf("@MES"))
        advanceTimeBy(1_000); runCurrent()
        val second = launch { broker.refreshContinuous("@MES") }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, wire.mappingRequests["MES"])
        wire.mappingGates.getValue("MES").complete(Unit)
        advanceTimeBy(10_000); runCurrent()
        second.join()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(1, wire.mappingRequests["MES"])
    }

    @Test fun existingMatchSurvivesOtherBlockedProducts() = runTest {
        val wire = Wire(includeThirdProduct = true)
        val broker = ready(wire)
        broker.watchQuotes(setOf("@MES"))
        advanceTimeBy(10_000); runCurrent()
        wire.mappingGates["MNQ"] = CompletableDeferred()
        wire.mappingGates["RTY"] = CompletableDeferred()
        broker.watchQuotes(linkedSetOf("@MES", "@MNQ", "@RTY"))
        advanceTimeBy(4_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(1, wire.mappingRequests["MES"])
        wire.mappingGates.getValue("MNQ").complete(Unit)
        wire.mappingGates.getValue("RTY").complete(Unit)
    }

}
