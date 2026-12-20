package com.unitrading.tradovate

import com.unitrading.broker.Timeframe
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

/** Delayed server responses exercise ordering without measuring wall-clock performance. */
class MarketWatchConcurrencyTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private inner class Wire(
        val roots: List<String> = listOf("MES", "MNQ"),
        val delegate: MockTradovateWire = MockTradovateWire(),
    ) : TradovateWire by delegate {
        var now = timestamp("2026-12-29T12:00Z")!!
        val quoteSubscriptions = mutableSetOf<String>()
        val dailyRequests = mutableListOf<String>()
        val activeCharts = mutableSetOf<Long>()
        var holdDaily = false
        val replies = linkedMapOf<Long, String>()
        var peakDaily = 0
        var search: suspend (String) -> Unit = {}

        suspend fun deliver() {
            val id = replies.keys.first()
            delegate.market.queue.send(replies.remove(id)!!)
        }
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
            path.startsWith("contract/suggest?") -> {
                search(path.substringAfter("t=").substringBefore("&"))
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
                            assertTrue(daily, "Matching a watch list must not schedule intraday reviews")
                            dailyRequests.add(symbol)
                            val id = ++nextChart
                            activeCharts.add(id)
                            peakDaily = maxOf(peakDaily, activeCharts.size)
                            val alias = symbol.startsWith("@")
                            val root = if (alias) symbol.removePrefix("@") else roots.first { symbol.startsWith(it) }
                            val base = 5500 + roots.indexOf(root) * 100 +
                                if (alias || symbol.endsWith("Z6")) 0 else if (symbol.endsWith("H7")) 10 else 20
                            val time = kotlin.time.Instant.fromEpochMilliseconds(start)
                            val volume = if (alias || symbol.endsWith("Z6")) 1000 else 10
                            val bars = """{"timestamp":"$time","open":$base,"high":$base,"low":$base,"close":$base,"upVolume":$volume,"downVolume":0}"""
                            delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"historicalId":$id,"realtimeId":$id,"mode":"RealTime"}}]""")
                            val reply = """a[{"e":"chart","d":{"charts":[{"id":$id,"s":"db","bars":[$bars]},{"id":$id,"eoh":true}]}}]"""
                            if (holdDaily) replies[id] = reply else delegate.market.queue.send(reply)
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
            wire, backgroundScope, now = { wire.now }, budgets = TradovateRequestBudgets(testScheduler.timeSource))
        broker.connect()
        assertEquals(wire.roots.map { "@$it" }.toSet(), broker.instruments.filter { it.isContinuous }.map { it.symbol }.toSet())
        return broker
    }

    @Test fun restStartsAreSpacedBy300msAndLongRepliesOverlap() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val starts = mutableListOf<Long>()
        val jobs = List(10) { launch {
            queue.request({ true }) { starts.add(currentTime); delay(1_500) }
        } }
        jobs.joinAll()
        assertEquals(List(10) { it * 300L }, starts)
    }

    @Test fun metadataStartsEvery100msWithEightOverlappingReplies() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val starts = mutableListOf<Long>()
        val release = CompletableDeferred<Unit>()
        val jobs = List(10) { launch {
            queue.request({ true }, metadata = true) {
                starts += currentTime
                release.await()
            }
        } }
        advanceTimeBy(900)
        assertEquals((0L..700L step 100).toList(), starts)
        release.complete(Unit)
        jobs.joinAll()
        assertEquals(listOf(900L, 1000L), starts.takeLast(2))
    }

    @Test fun metadataCanStartBetweenStandardRequestsWithoutShorteningTheirInterval() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val starts = mutableListOf<Pair<String, Long>>()
        suspend fun send(name: String, metadata: Boolean = false) =
            queue.request({ true }, metadata = metadata) { starts += name to currentTime }
        send("cancel")
        val next = launch { send("oco") }
        runCurrent()
        send("contract", true)
        send("session", true)
        next.join()
        send("quoteMetadata", true)
        send("balance")
        assertEquals(listOf("cancel" to 0L, "contract" to 100L, "session" to 200L,
            "oco" to 300L, "quoteMetadata" to 400L, "balance" to 600L), starts)
    }

    @Test fun emergencyTakesNextStandardStartDuringOrdinaryWait() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val starts = mutableListOf<Pair<String, Long>>()
        queue.request({ true }) { starts += "first" to currentTime }
        val ordinary = launch { queue.request({ true }) { starts += "next" to currentTime } }
        advanceTimeBy(150)
        queue.request({ true }, urgent = true) { starts += "emergency" to currentTime }
        ordinary.join()
        assertEquals(listOf("first" to 0L, "emergency" to 300L, "next" to 600L), starts)
    }

    @Test fun tradingAndMetadataShareEightInFlightSlots() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val gate = CompletableDeferred<Unit>()
        val starts = mutableListOf<Pair<Int, Long>>()
        val jobs = List(8) { i -> launch {
            queue.request({ true }, metadata = i % 2 == 1) {
                starts += i to currentTime
                gate.await()
            }
        } }
        advanceTimeBy(8 * 300L)
        assertEquals((0..7).toSet(), starts.map { it.first }.toSet())
        val ninth = launch { queue.request({ true }, metadata = true) { starts += 8 to currentTime } }
        advanceTimeBy(300)
        assertEquals(8, starts.size)
        jobs.first().cancelAndJoin()
        ninth.join()
        assertEquals(8 to 2700L, starts.last())
        gate.complete(Unit)
        jobs.joinAll()
        assertTrue(starts.zipWithNext().all { (a, b) -> b.second - a.second >= 100 })
        val regular = starts.filter { it.first < 8 && it.first % 2 == 0 }
        assertTrue(regular.zipWithNext().all { (a, b) -> b.second - a.second >= 300 })
    }

    @Test fun metadataWaitYieldsToEmergencyAndCancelledReadConsumesNoStart() = runTest {
        val queue = TradovateRestQueue(testScheduler.timeSource)
        val starts = mutableListOf<Pair<String, Long>>()
        suspend fun read(name: String) = queue.request({ true }, metadata = true) { starts += name to currentTime }
        read("first")
        val cancelled = launch { read("cancelled") }
        val later = launch { read("later") }
        runCurrent()
        cancelled.cancelAndJoin()
        queue.request({ true }, urgent = true) { starts += "emergency" to currentTime }
        later.join()
        assertEquals(listOf("first" to 0L, "emergency" to 100L, "later" to 200L), starts)
    }

    @Test fun eightRestCallsCanBeInFlightAndTheNinthWaitsForAReply() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val replies = List(10) { CompletableDeferred<Unit>() }
        val started = mutableListOf<String>()
        wire.search = { name -> started.add(name); replies[name.drop(1).toInt()].await() }
        val jobs = replies.indices.map { i -> launch { broker.searchInstruments("P$i") } }
        advanceTimeBy(2_000); runCurrent()
        assertEquals((0..7).map { "P$it" }, started)
        replies[0].complete(Unit)
        advanceTimeBy(101); runCurrent()
        assertEquals(9, started.size)
        jobs[1].cancel()
        advanceTimeBy(200); runCurrent()
        assertEquals(10, started.size)
        replies.forEach { it.complete(Unit) }
        jobs.joinAll()
    }

    @Test fun focusedProductStartsFirstAndFourDailyReadsOverlapWithoutLeakingSubscriptions() = runTest {
        val wire = Wire(listOf("MES", "MNQ", "RTY")).apply { holdDaily = true }
        val broker = ready(wire)
        broker.focusHistory("@RTY", Timeframe.M5, null)
        broker.watchQuotes(linkedSetOf("@MES", "@MNQ", "@RTY"))
        advanceTimeBy(3_000); runCurrent()
        assertEquals("RTY", wire.mappingRequests.keys.first())
        assertEquals(setOf("@RTY", "RTYZ6", "RTYH7", "RTYM7"), wire.dailyRequests.toSet())
        assertEquals(4, wire.activeCharts.size)
        // Both other aliases are queued. Change focus without rebuilding the watch list.
        broker.focusHistory("@MNQ", Timeframe.H1, null)
        repeat(4) { wire.deliver(); runCurrent() }
        assertEquals(setOf("@MNQ", "MNQZ6", "MNQH7", "MNQM7"), wire.dailyRequests.drop(4).toSet())
        assertEquals(setOf("RTYZ6"), wire.quoteSubscriptions)
        repeat(8) { wire.deliver(); runCurrent() }
        assertEquals(4, wire.peakDaily)
        assertEquals(12, wire.dailyRequests.size)
        assertEquals(12, wire.dailyRequests.distinct().size)
        assertTrue(wire.activeCharts.isEmpty())
        assertEquals(setOf("MESZ6", "MNQZ6", "RTYZ6"), wire.quoteSubscriptions)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun switchingFocusMovesTheNewChartAheadOfAnAlreadyQueuedProduct() = runTest {
        val wire = Wire(listOf("MES", "MNQ", "RTY", "MGC", "MCL", "NQ")).apply {
            roots.forEach { mappingGates[it] = CompletableDeferred() }
        }
        val broker = ready(wire)
        broker.focusHistory("@MES", Timeframe.M5, null)
        broker.watchQuotes(wire.roots.mapTo(linkedSetOf()) { "@$it" })
        advanceTimeBy(2_000); runCurrent()
        assertEquals(wire.roots.take(4), wire.mappingRequests.keys.toList())
        broker.focusHistory("@NQ", Timeframe.H1, null)
        wire.mappingGates.getValue("MES").complete(Unit)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("MES", "MNQ", "RTY", "MGC", "NQ"), wire.mappingRequests.keys.toList())
        wire.mappingGates.values.forEach { it.complete(Unit) }
        advanceTimeBy(5_000); runCurrent()
        assertEquals(wire.roots.map { it + "Z6" }.toSet(), wire.quoteSubscriptions)
        assertTrue(wire.mappingRequests.values.all { it == 1 })
        assertTrue(wire.activeCharts.isEmpty())
    }

    @Test fun refreshPrioritizesTheCurrentChartAndCancellingFreesAllFourSlots() = runTest {
        val wire = Wire().apply { holdDaily = true }
        val broker = ready(wire)
        broker.focusHistory("@MNQ", Timeframe.H1, null)
        val job = launch { broker.refreshContinuousQuotes(linkedSetOf("@MES", "@MNQ")) }
        advanceTimeBy(2_000); runCurrent()
        assertEquals("MNQ", wire.mappingRequests.keys.first())
        assertEquals(4, wire.activeCharts.size)
        job.cancelAndJoin()
        assertTrue(wire.activeCharts.isEmpty())
        wire.replies.clear()
        val retry = launch { broker.refreshContinuousQuotes(setOf("@MES")) }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(4, wire.activeCharts.size)
        repeat(4) { wire.deliver(); runCurrent() }
        retry.join()
        assertTrue(wire.activeCharts.isEmpty())
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
    }

    @Test fun watchListMatchesTwoProductsWithoutOpeningTheirCharts() = runTest {
        val wire = Wire(listOf("MGC", "MCL")).apply { roots.forEach { mappingGates[it] = CompletableDeferred() } }
        val broker = ready(wire)
        broker.watchQuotes(linkedSetOf("@MGC", "@MCL"))
        advanceTimeBy(3_000); runCurrent()
        assertEquals(setOf("MGC", "MCL"), wire.mappingRequests.keys, "Both products can discover months concurrently")
        wire.mappingGates.values.forEach { it.complete(Unit) }
        advanceTimeBy(20_000); runCurrent()
        assertEquals(setOf("@MGC", "@MCL"), wire.dailyRequests.filter { it.startsWith("@") }.toSet())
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
        assertEquals(setOf("@MES", "@MNQ"), wire.dailyRequests.filter { it.startsWith("@") }.toSet())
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
        val wire = Wire(listOf("MES", "MNQ", "RTY"))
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
