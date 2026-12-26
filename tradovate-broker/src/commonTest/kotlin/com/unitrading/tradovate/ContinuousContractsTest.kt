package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

private const val CONTINUOUS_TIME = 1_798_589_000_000L
private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

class ContinuousContractsTest {
    private class Wire(val delegate: MockTradovateWire = MockTradovateWire(), val root: String = "MES", val fourMonths: Boolean = false) : TradovateWire by delegate {
        var clock = CONTINUOUS_TIME
        var leader = "${root}Z6"
        var failMapping = false
        var failSavedContractLookup = false
        var missingVolume = false
        var emptySymbols = emptySet<String>()
        var dailyMode: String? = "RealTime"
        var endHistory = true
        var omitFutureSessions = false
        var currentDailyBar = false
        var currentOnlySymbols = emptySet<String>()
        var quoteAtClock = false
        var closedPriceFixture = true
        var boundBroker: TradovateBroker? = null
        var fingerprintValues = emptyMap<String, Pair<Int, Int>>()
        var fingerprintByDate = emptyMap<Pair<String, String>, Pair<Int, Int>>()
        var dailyMissingClose = emptySet<String>()
        var fiveMinuteCloses = emptyMap<String, List<Long?>>()
        var rolloverCloses = emptyMap<String, List<Long?>>()
        var closeHistoryMode: String? = "RealTime"
        var closeHistoryComplete = true
        var includeLiveClosePacket = false
        val closeRequests = mutableListOf<JsonObject>()
        val closeIds = mutableListOf<Long>()

        fun matchFiveMinuteCloses(month: String = "${root}Z6") {
            val closes = listOf(550_000L, 550_050L)
            fiveMinuteCloses = contracts.associate { contract ->
                val name = requireNotNull(contract.str("name"))
                name to if (name == month) closes else listOf(549_900L, 549_950L)
            } + ("@$root" to closes)
        }
        var sessionRows: List<JsonObject>? = null
        var penalty: JsonObject? = null
        var refuseDailyRetries = false
        var maturityHolds = 0
        var chartPenalty = false
        var chartPenaltyRetries = 0
        var chartLimitRejections = 0
        var refusedQuotes = emptySet<String>()
        var olderBarSymbols = emptySet<String>()
        val dailyIds = mutableListOf<Long>()
        val cancelledCharts = mutableListOf<Long>()
        var sessionRequests = 0
        var mappingRequests = 0
        var maturityBatchRequests = 0
        private var channelId = 1000
        val dailyRequests = mutableListOf<JsonObject>()
        val chartRequests = mutableListOf<JsonObject>()
        val quoteSubscriptions = mutableListOf<String>()
        val maturities get() = if (!fourMonths) listOf(300L, 301L).map { id -> json("""{"id":$id,"productId":400,"isFront":${id == 300L},"expirationDate":"2027-03-20T00:00:00Z"}""") }
            else listOf("2027-01-20", "2027-02-20", "2027-04-20", "2027-06-20").mapIndexed { i, date ->
                json("""{"id":${300+i},"productId":400,"expirationDate":"${date}T00:00:00Z"}""")
            }
        val contracts get() = (listOf("Z6", if (root == "MGC") "G7" else "H7") +
            if (fourMonths) listOf("J7", "M7") else emptyList()).mapIndexed { i, month ->
            json("""{"id":${200+i},"name":"$root$month","contractMaturityId":${300+i}}""")
        }
        val sessions get() = sessionRows ?: maturities.map { requireNotNull(it.long("id")) }.flatMap { id -> (28..31).map { day ->
            json("""{"contractMaturityId":$id,"tradeDate":{"year":2026,"month":12,"day":$day},"startTime":"2026-12-${day-1}T23:30Z","openTime":"2026-12-${day-1}T23:00Z","closeTime":"2026-12-${day}T23:29Z","endTime":"2026-12-${day}T23:00Z"}""")
        } }
        init {
            val extras = mutableMapOf<String, JsonElement>("contractMaturities" to JsonArray(maturities), "contracts" to JsonArray(contracts))
            if (root != "MES") extras["products"] = JsonArray(listOf(json("""{"id":400,"name":"$root","description":"Micro Crude Oil","currencyId":1,"productType":"Futures","tickSize":0.01,"valuePerPoint":100}""")))
            delegate.snapshot = JsonObject(delegate.snapshot + extras)
        }
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement = when {
            path.startsWith("contractMaturity/deps") -> {
                mappingRequests++
                if (mappingRequests <= maturityHolds) json("""{"p-time":1}""") else {
                    if (failMapping) error("offline")
                    JsonArray(maturities)
                }
            }
            path.startsWith("contract/ldeps") -> {
                val ids = path.substringAfter("masterids=").split(',').map(String::toLong)
                JsonArray(contracts.filter { it.long("contractMaturityId") in ids })
            }
            path.startsWith("contract/item?id=") -> {
                if (failSavedContractLookup) error("temporary metadata failure")
                contracts.firstOrNull { it.long("id") == path.substringAfter("id=").toLongOrNull() }
                    ?: error("contract not found")
            }
            path.startsWith("contractMaturity/item?id=") -> maturities.firstOrNull { it.long("id") == path.substringAfter("id=").toLongOrNull() }
                ?: error("maturity not found")
            path.startsWith("contractMaturity/items") -> { maturityBatchRequests++; JsonArray(maturities) }
            path.startsWith("tradingSession/ldeps") -> {
                sessionRequests++
                JsonArray(sessions.filter { !omitFutureSessions || timestamp(it.str("endTime")!!)!! <= clock })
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
                        "md/cancelChart" -> json(text.substringAfter("\n\n")).long("subscriptionId")?.let(cancelledCharts::add)
                        "md/subscribequote" -> {
                            json(text.substringAfter("\n\n")).str("symbol")?.let(quoteSubscriptions::add)
                            if (json(text.substringAfter("\n\n")).str("symbol") in refusedQuotes) {
                                delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"errorText":"No market entitlement"}}]""")
                                return
                            }
                            if (quoteAtClock) {
                                delegate.market.sent.add(parts.first())
                                delegate.market.bodies[parts.first()] = text.substringAfter("\n\n")
                                delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"mode":"RealTime"}}]""")
                                val symbol = json(text.substringAfter("\n\n")).str("symbol")
                                val id = contracts.firstOrNull { it.str("name") == symbol }?.long("id")
                                val time = kotlin.time.Instant.fromEpochMilliseconds(clock).toString()
                                if (id != null) delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":$id,"timestamp":"$time","entries":{"Bid":{"price":5500.50},"Offer":{"price":5500.75}}}]}}]""")
                                return
                            }
                        }
                    }
                    if (parts.first() != "md/getChart") { socket.send(text); return }
                    val body = json(text.substringAfter("\n\n"))
                    val description = body["chartDescription"] as? JsonObject
                    val range = requireNotNull(body["timeRange"] as? JsonObject)
                    val start = range.str("asFarAsTimestamp")?.let(::timestamp)
                    val until = range.str("closestTimestamp")?.let(::timestamp)
                    val minutes = description?.long("elementSize")
                    val rolloverRange = start != null && until != null && until - start == 1_499_999L
                    val matchingRange = description?.str("underlyingType") == "MinuteBar" && minutes == 5L && start != null && until != null &&
                        (rolloverRange || until - start == 599_999L)
                    if (matchingRange) {
                        closeRequests.add(body)
                        val id = ++channelId
                        closeIds.add(id.toLong())
                        val symbol = requireNotNull(body.str("symbol"))
                        val closingSeries = (if (rolloverRange) rolloverCloses else fiveMinuteCloses)[symbol].orEmpty()
                        val bars = closingSeries.mapIndexedNotNull { index, price ->
                            price?.let {
                                val at = kotlin.time.Instant.fromEpochMilliseconds(requireNotNull(start) + index * requireNotNull(minutes) * 60_000).toString()
                                val close = price / 100.0
                                """{"timestamp":"$at","open":$close,"high":$close,"low":$close,"close":$close}"""
                            }
                        }.joinToString(",")
                        val mode = closeHistoryMode?.let { ",\"mode\":\"$it\"" }.orEmpty()
                        // Deliver the history before the acknowledgement to exercise the subscription-ID race.
                        delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"db","bars":[$bars]}]}}]""")
                        if (includeLiveClosePacket) {
                            val at = kotlin.time.Instant.fromEpochMilliseconds(requireNotNull(start)).toString()
                            val close = if (symbol.startsWith("@")) 1 else 2
                            delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"s","bars":[{"timestamp":"$at","open":$close,"high":$close,"low":$close,"close":$close}]}]}}]""")
                        }
                        if (closeHistoryComplete)
                            delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"eoh":true}]}}]""")
                        delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"historicalId":$id,"realtimeId":$id$mode}}]""")
                        return
                    }
                    val dailyVolume = description?.str("underlyingType") == "DailyBar" &&
                        description.long("elementSize") == 1L && (closedPriceFixture || body.str("symbol")?.startsWith("@") == false) &&
                        range.str("asFarAsTimestamp") != null && range.str("closestTimestamp") != null
                    if (!dailyVolume) {
                        chartRequests.add(body)
                        if (chartPenalty && body.str("p-ticket") == null) {
                            delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"p-ticket":"chart-ticket","p-time":1}}]""")
                        } else {
                            if (body.str("p-ticket") == "chart-ticket") chartPenaltyRetries++
                            socket.send(text)
                        }
                        return
                    }
                    dailyRequests.add(body)
                    if (penalty != null && (refuseDailyRetries || body.str("p-ticket") == null)) {
                        delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":$penalty}]""")
                        return
                    }
                    if (chartLimitRejections > 0) {
                        chartLimitRejections--
                        delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"errorText":"Limit for a number of simultaneous chart requests reached"}}]""")
                        return
                    }
                    val id = ++channelId
                    dailyIds.add(id.toLong())
                    val end = range.str("closestTimestamp") ?: range.str("asFarAsTimestamp")!!
                    val barTime = if (body.str("symbol") in olderBarSymbols)
                        kotlin.time.Instant.fromEpochMilliseconds(timestamp(range.str("asFarAsTimestamp")!!)!! - 2 * 86_400_000).toString()
                    else "${end.take(10)}T00:00Z"
                    val volume = if (body.str("symbol") == leader) 1000 else 10
                    val nextDate = kotlin.time.Instant.fromEpochMilliseconds(timestamp(range.str("asFarAsTimestamp")!!)!! + 86_400_000).toString()
                    val currentBar = if (currentDailyBar) {
                        val currentVolume = if (body.str("symbol") == leader) 1 else 100_000
                        """,{"timestamp":"$nextDate","upVolume":$currentVolume,"downVolume":0}"""
                    } else ""
                    // Deliver data before the response to exercise subscription registration races.
                    val bars = when {
                        body.str("symbol") in currentOnlySymbols -> """[{"timestamp":"$nextDate","close":3811,"upVolume":24,"downVolume":22}]"""
                        body.str("symbol") in emptySymbols -> "[]"
                        closedPriceFixture -> {
                            val name = body.str("symbol").orEmpty()
                            val (value, count) = fingerprintByDate[name to barTime.take(10)] ?: fingerprintValues[name]
                                ?: (if (name == "@$root" || name == "${root}Z6") 5500 to 1000 else 5400 to 10)
                            val close = if (name in dailyMissingClose) "" else ",\"close\":$value"
                            val down = if (missingVolume) "" else ",\"downVolume\":0"
                            """[{"timestamp":"$barTime","open":$value,"high":$value,"low":$value$close,"upVolume":$count$down}]"""
                        }
                        // The API treats a count limit as a different time-range strategy.
                        // Mixing it with bounds may return only the current, unfinished bar.
                        range.long("asMuchAsElements") != null -> """[{"timestamp":"$nextDate","upVolume":100000,"downVolume":0}]"""
                        missingVolume -> """[{"timestamp":"$barTime","upVolume":$volume}]"""
                        else -> """[{"timestamp":"$barTime","upVolume":$volume,"downVolume":0}$currentBar]"""
                    }
                    // Live DailyBar packets have no td, and use the same historical/realtime ID.
                    val ending = if (endHistory) ",{\"id\":$id,\"eoh\":true}" else ""
                    delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"s":"db","bars":$bars}$ending]}}]""")
                    val mode = dailyMode?.let { ",\"mode\":\"$it\"" }.orEmpty()
                    delegate.market.queue.send("""a[{"s":200,"i":${parts[1]},"d":{"historicalId":$id,"realtimeId":$id$mode}}]""")
                }
            }
        }
    }
    private class MemoryCache : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }

    @Test fun datedContractDoesNotNeedContinuousMonthDiscovery() = runTest {
        val wire = Wire().apply { quoteAtClock = true }
        val b = broker(wire)
        b.connect()
        b.apiBudget.observe(null, "contractMaturity/deps", 200, penaltyMs = 12_000)
        b.watch("MESZ6", Timeframe.M5)
        b.watchQuotes(setOf("MESZ6"))
        advanceTimeBy(5000)
        runCurrent()
        assertEquals(listOf("MESZ6"), wire.quoteSubscriptions.toList())
        assertNotNull(b.market.value.quotes["MESZ6"])
        assertTrue(b.history("MESZ6", Timeframe.M5).isNotEmpty())
        assertTrue(wire.dailyRequests.isEmpty())
    }

    @Test fun lateDailySuccessCannotReplaceAManuallyChosenMonth() = runTest {
        val wire = Wire().apply { endHistory = false; quoteAtClock = true }
        val b = ready(wire)
        assertEquals(3, wire.dailyIds.size)
        assertNull(b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        b.bindContinuousContract("@MES", "MESH7")
        for (id in wire.dailyIds.toList())
            wire.delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":$id,"eoh":true}]}}]""")
        advanceTimeBy(20_000)
        runCurrent()
        val alias = b.instruments.single { it.symbol == "@MES" }
        assertEquals("MESH7", alias.executionSymbol)
        assertEquals("手动绑定", alias.tradeSymbolStatus)
        assertEquals(listOf("MESH7"), wire.quoteSubscriptions.toList())
        assertTrue(wire.dailyIds.all { it in wire.cancelledCharts })
    }

    @Test fun chartHoldDoesNotConsumeTheLoginMatchOrSkipTheDisplayedChart() = runTest {
        blockedAtLogin("md/getChart")
    }

    @Test fun quoteHoldKeepsTheChartAndResubscribesOnlyOnce() = runTest {
        blockedAtLogin("md/subscribequote")
    }

    @Test fun tradingSessionHoldDelaysMonthResolution() = runTest {
        blockedAtLogin("tradingSession/ldeps")
    }

    @Test fun maturityHoldDelaysMonthResolution() = runTest {
        blockedAtLogin("contractMaturity/deps")
    }

    private suspend fun TestScope.blockedAtLogin(path: String) {
        val wire = Wire().apply { quoteAtClock = true }
        val b = broker(wire)
        wire.boundBroker = b
        b.connect()
        b.apiBudget.observe(null, path, 200, penaltyMs = 12_000)
        b.watch("@MES", Timeframe.M5)
        b.watchQuotes(setOf("@MES"))
        advanceTimeBy(11_999)
        runCurrent()
        assertTrue(wire.quoteSubscriptions.isEmpty())
        if (path == "md/getChart") {
            assertTrue(wire.chartRequests.isEmpty())
            assertTrue(wire.dailyRequests.isEmpty())
        } else assertTrue(b.history("@MES", Timeframe.M5).isNotEmpty())
        assertFalse(b.openSession("100").preview(request()).valid)
        advanceTimeBy(23_001)
        runCurrent()
        val alias = b.instruments.single { it.symbol == "@MES" }
        assertEquals("MESZ6", alias.executionSymbol, alias.tradeSymbolStatus)
        assertEquals("MESZ6", alias.quoteSymbol)
        assertEquals(listOf("MESZ6"), wire.quoteSubscriptions.toList())
        assertNotNull(b.market.value.quotes["MESZ6"])
        assertTrue(b.history("@MES", Timeframe.M5).isNotEmpty())
        val total = b.apiUsage.value.total
        advanceTimeBy(145_000)
        runCurrent()
        assertEquals(total, b.apiUsage.value.total)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun noDeferredMarketReplayAfterWatchAndChartAreRemoved() = runTest {
        val wire = Wire()
        val b = broker(wire)
        b.connect()
        b.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 12_000)
        b.watch("@MES", Timeframe.M5)
        b.watchQuotes(setOf("@MES"))
        advanceTimeBy(5_000)
        b.watchAll(emptyList())
        b.watchQuotes(emptySet())
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(wire.chartRequests.isEmpty())
        assertTrue(wire.dailyRequests.isEmpty())
        assertTrue(wire.quoteSubscriptions.isEmpty())
    }

    @Test fun secondDailyRefusalRecoversFromFreshEvidenceWithoutReplayingTickets() = runTest {
        val wire = Wire().apply {
            quoteAtClock = true
            refuseDailyRetries = true
            penalty = json("""{"p-ticket":"mock","p-time":1.5}""")
        }
        val b = broker(wire)
        wire.boundBroker = b
        b.connect()
        b.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 12_000)
        b.watch("@MES", Timeframe.M5)
        b.watchQuotes(setOf("@MES"))
        advanceTimeBy(11_999); runCurrent()
        assertTrue(wire.dailyRequests.isEmpty())
        advanceTimeBy(23_001); runCurrent()
        val sent = wire.dailyRequests.size
        assertTrue(sent > 0)
        assertNull(b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(b.openSession("100").preview(request()).valid)
        wire.penalty = null
        advanceTimeBy(180_000); runCurrent()
        assertEquals("MESZ6", b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(listOf("MESZ6"), wire.quoteSubscriptions.toList())
        assertEquals(3, wire.dailyRequests.size - sent)
        assertTrue(wire.dailyRequests.drop(sent).none { it.str("p-ticket") != null })
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
        assertTrue(b.marketRecovery.value.isEmpty())
    }

    @Test fun repeatedMonthHoldsRespectBackoffAndExtendedDeadline() = runTest {
        val wire = Wire().apply { maturityHolds = 3; quoteAtClock = true }
        val b = ready(wire)
        assertEquals(2, wire.mappingRequests)
        b.apiBudget.observe(null, "contractMaturity/deps", 200, penaltyMs = 12_000)
        advanceTimeBy(11_999); runCurrent()
        assertEquals(2, wire.mappingRequests)
        advanceTimeBy(2_001); runCurrent()
        assertEquals(3, wire.mappingRequests)
        advanceTimeBy(12_000); runCurrent()
        assertEquals(3, wire.mappingRequests)
        advanceTimeBy(15_000); runCurrent()
        assertEquals(4, wire.mappingRequests)
        assertEquals("MESZ6", b.instruments.single { it.symbol == "@MES" }.executionSymbol)
    }

    @Test fun removedAliasSkipsQueuedMonthRecovery() = runTest { checkQueuedRecovery(bind = false) }

    @Test fun manualBindingWinsOverQueuedMonthRecovery() = runTest { checkQueuedRecovery(bind = true) }

    private suspend fun TestScope.checkQueuedRecovery(bind: Boolean) {
        val wire = Wire().apply { maturityHolds = 2; quoteAtClock = true }
        val b = ready(wire)
        assertEquals(2, wire.mappingRequests)
        if (bind) b.bindContinuousContract("@MES", "MESH7") else b.watchAll(emptyList())
        val count = wire.mappingRequests
        advanceTimeBy(90_000); runCurrent()
        assertEquals(count, wire.mappingRequests)
        assertTrue(wire.dailyRequests.isEmpty())
        assertEquals(if (bind) "MESH7" else null, b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        b.disconnect()
    }

    @Test fun perpetualMonthHoldStopsAfterThreeRecoveryRounds() = runTest {
        val wire = Wire().apply { maturityHolds = 100 }
        val b = ready(wire)
        advanceTimeBy(300_000); runCurrent()
        assertEquals(4, wire.mappingRequests)
        assertTrue(wire.dailyRequests.isEmpty())
        assertTrue(b.marketRecovery.value.isEmpty())
        assertNull(b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(b.openSession("100").preview(request()).valid)
    }

    @Test fun fractionalDailyTicketRequiresTheFullWaitAndOnlyOneTicketRetryPerRead() = runTest {
        val wire = Wire().apply {
            quoteAtClock = true
            penalty = json("""{"p-ticket":"mock-chart","p-time":0.7501}""")
        }
        val b = broker(wire)
        b.connect()
        b.watch("@MES", Timeframe.M5)
        advanceTimeBy(750)
        runCurrent()
        assertTrue(wire.dailyRequests.none { it.str("p-ticket") != null })
        advanceTimeBy(34_250)
        runCurrent()
        assertEquals("MESZ6", b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertNotNull(b.market.value.quotes["MESZ6"])
        assertTrue(wire.dailyRequests.isNotEmpty())
        for (reads in wire.dailyRequests.groupBy { it.str("symbol") }.values)
            assertEquals(listOf(null, "mock-chart"), reads.map { it.str("p-ticket") })
    }

    @Test fun captchaDoesNotRetryOrGuessAContract() = runTest {
        val wire = Wire().apply {
            penalty = json("""{"p-ticket":"mock","p-captcha":true,"p-time":0.75}""")
        }
        val b = ready(wire)
        advanceTimeBy(180_000)
        runCurrent()
        assertTrue(wire.dailyRequests.isNotEmpty())
        assertTrue(wire.dailyRequests.none { it.str("p-ticket") != null })
        assertTrue(wire.quoteSubscriptions.isEmpty())
        assertNull(b.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(b.openSession("100").preview(request()).valid)
        assertTrue(b.apiUsage.value.routeWaitMs.getValue("md/getChart") > 0)
    }

    // Synthetic publication for testing the calendar decision independently of the broker wire.
    private fun christmas(): CmeSnapshot {
        val venues = listOf("CME" to "ES MES NQ MNQ RTY M2K 6A 6B 6C 6E 6J 6N 6S",
            "NYMEX" to "CL QM MCL", "CBOT" to "YM MYM ZN ZC", "COMEX" to "GC MGC SI SIL")
        val products = venues.flatMap { (venue, codes) -> codes.split(' ').map { JsonPrimitive("$venue:$it") } }
        val days = (0..155).mapNotNull { i ->
            if (i % 7 >= 5) return@mapNotNull null
            val time = timestamp("2026-08-03T00:00:00Z")!! + i * 86_400_000L
            val label = kotlin.time.Instant.fromEpochMilliseconds(time).toString().take(10).replace("-", "")
            when (label) {
                "20261126", "20261225" -> null
                "20261127" -> listOf(label, time - 25 * 3600000, time - 6 * 3600000, time - 3600000,
                    time + 18 * 3600000 + 900000).joinToString(",", "[", "]")
                else -> {
                    val end = if (label == "20261224") time + 18 * 3600000 + 900000 else time + 22 * 3600000
                    "[$label,${time - 3600000},$end]"
                }
            }
        }
        return CmeTradingCalendars.parse("a".repeat(64), """{"schema":1,"groups":[{"products":$products,"days":$days}]}""")
    }

    @Test fun cmeCalendarUsesLastSegmentAndNextCompleteCloseAcrossHolidays() {
        val previous = CmeTradingCalendars.snapshots.value
        try {
            val snapshot = christmas()
            CmeTradingCalendars.install(snapshot)
            fun days(t: String) = publishedCompletedSessions("@MNQ", timestamp(t)!!)!!
            assertEquals(20261125L, days("2026-11-26T19:30Z").first().day)
            assertEquals(20261125L, days("2026-11-27T18:14:59Z").first().day)
            val holiday = days("2026-11-27T18:15Z")
            assertEquals(listOf(20261127L, 20261125L), holiday.map { it.day })
            assertEquals(timestamp("2026-11-25T23:00Z"), holiday.first().start)
            val saturday = days("2026-12-26T12:31:22Z")
            assertEquals(listOf(20261224L, 20261223L), saturday.map { it.day })
            assertEquals(timestamp("2026-12-28T22:00Z"), saturday.first().validUntil)
            assertFalse(saturday.first().refreshCompletedVolume)
            assertEquals(20261224L, days("2026-12-27T23:00Z").first().day)
            assertEquals(20261228L, days("2026-12-28T22:00Z").first().day)
            val schedule = snapshot.schedule("@MNQ")!!
            assertNull(publishedCompletedSessions("@MNQ", schedule.days.first().start - 1))
            assertTrue(publishedCompletedSessions("@MNQ", schedule.days.first().start)!!.isEmpty())
            assertNull(publishedCompletedSessions("@MNQ", schedule.days.last().end))
            assertNull(publishedCompletedSessions("@ABC", timestamp("2026-12-26T12:00Z")!!))
        } finally { CmeTradingCalendars.install(previous) }
    }

    @Test fun cmeSkipsBrokerCalendarButRequiresMatchingDailyDataOnSaturday() = runTest {
        val previous = CmeTradingCalendars.snapshots.value
        try {
            CmeTradingCalendars.install(christmas())
            val wire = Wire().apply {
                clock = timestamp("2026-12-26T12:31:22Z")!!
                sessionRows = emptyList()
                fingerprintValues = mapOf("MESH7" to (5500 to 1000), "MESZ6" to (5400 to 10))
            }
            val b = ready(wire)
            advanceTimeBy(20_000); runCurrent()
            val alias = b.instruments.single { it.symbol == "@MES" }
            assertEquals("MESH7", alias.executionSymbol, alias.tradeSymbolStatus)
            assertTrue("MESH7" in wire.quoteSubscriptions)
            assertEquals(0, wire.sessionRequests)
            assertTrue(wire.dailyRequests.any { it.str("symbol") == "@MES" })
            assertTrue(wire.dailyRequests.all { it["timeRange"]!!.jsonObject.str("asFarAsTimestamp")!!.startsWith("2026-12-24") })
            assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
        } finally { CmeTradingCalendars.install(previous) }
    }

    @Test fun cmeDoesNotAuthorizeAMonthWhenTheDailyBarIsMissing() = runTest {
        val previous = CmeTradingCalendars.snapshots.value
        try {
            CmeTradingCalendars.install(christmas())
            val wire = Wire().apply { currentOnlySymbols = setOf("@MES") }
            val b = ready(wire)
            advanceTimeBy(45_000); runCurrent()
            val alias = b.instruments.single { it.symbol == "@MES" }
            assertNull(alias.executionSymbol)
            assertTrue("TDV 日线" in alias.tradeSymbolStatus.orEmpty(), alias.tradeSymbolStatus)
            assertEquals(0, wire.sessionRequests)
            assertEquals(1, wire.mappingRequests)
            assertFalse(b.openSession("100").preview(request()).valid)
        } finally { CmeTradingCalendars.install(previous) }
    }

    @Test fun cmeRecoveryAfterBrokerCalendarFailureRetriesOnceAndKeepsConfirmedBinding() = runTest {
        val previous = CmeTradingCalendars.snapshots.value
        try {
            val wire = Wire().apply { sessionRows = emptyList() }
            val b = ready(wire)
            advanceTimeBy(10_000); runCurrent()
            assertEquals(1, wire.sessionRequests)
            assertNull(b.instruments.single { it.symbol == "@MES" }.executionSymbol)
            CmeTradingCalendars.install(christmas())
            advanceTimeBy(25_000); runCurrent()
            assertEquals("MESZ6", b.instruments.single { it.symbol == "@MES" }.executionSymbol)
            assertEquals(1, wire.sessionRequests)
            assertEquals(2, wire.mappingRequests)
            CmeTradingCalendars.install(christmas())
            advanceTimeBy(90_000); runCurrent()
            assertEquals(2, wire.mappingRequests)
        } finally { CmeTradingCalendars.install(previous) }
    }

    @Test fun loginDailyMatchEnablesDatedQuotesWithoutIntradayReads() = runTest {
        val wire = Wire().apply { closedPriceFixture = true; closeHistoryComplete = false; matchFiveMinuteCloses(); quoteAtClock = true }
        val broker = ready(wire)
        advanceTimeBy(20_000); runCurrent()
        val alias = broker.instruments.single { it.symbol == "@MES" }
        assertEquals("MESZ6", alias.executionSymbol)
        assertEquals("MESZ6", alias.quoteSymbol)
        assertTrue("MESZ6" in wire.quoteSubscriptions)
        assertTrue(broker.openSession("100").preview(request()).valid, "Matching daily bars and fresh quotes permit preview")
        assertTrue(wire.dailyRequests.any { it.str("symbol") == "@MES" })
        assertTrue(wire.closeRequests.isEmpty())
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun conflictingIntradayPricesNeverStartAReviewOrReplaceTheDailyBinding() = runTest {
        val wire = Wire().apply {
            quoteAtClock = true
            matchFiveMinuteCloses("MESH7")
            val closes = listOf(550_000L, 550_025L, 550_050L, 550_075L, 550_100L)
            rolloverCloses = mapOf("@MES" to closes, "MESH7" to closes)
        }
        val broker = ready(wire)
        advanceTimeBy(240_000)
        runCurrent()
        val alias = broker.instruments.single { it.symbol == "@MES" }
        assertEquals("MESZ6", alias.executionSymbol)
        assertEquals("MESZ6", alias.quoteSymbol)
        assertTrue(alias.tradeSymbolStatus.orEmpty().contains("昨日收盘价与成交量"))
        assertTrue(wire.closeRequests.isEmpty())
        assertFalse(broker.openSession("100").preview(request().copy(symbol = "MESH7")).valid)
    }

    @Test fun manualRefreshUsesDailyFingerprintAndKeepsOldMonthOnFailure() = runTest {
        val wire = Wire().apply { closedPriceFixture = true; quoteAtClock = true; closeHistoryComplete = false; matchFiveMinuteCloses() }
        val broker = ready(wire)
        advanceTimeBy(20_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        wire.missingVolume = true
        val before = wire.dailyRequests.size
        val closeReads = wire.closeRequests.size
        broker.refreshContinuousQuotes(setOf("@MES"))
        runCurrent()
        assertTrue(wire.dailyRequests.size > before, "Manual refresh must re-read completed daily fingerprints")
        assertEquals(closeReads, wire.closeRequests.size, "A failed daily refresh cannot replace the month with a 5m match")
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(broker.openSession("100").preview(request()).valid)
        assertTrue(broker.instruments.single { it.symbol == "@MES" }.tradeSymbolStatus.orEmpty().contains("保留"))
    }

    @Test fun mgcDailyMatchAcceptsACompleteMonthWhenAnotherReturnsOnlyTheNewerDay() = runTest {
        val wire = Wire(root = "MGC", fourMonths = true).apply {
            quoteAtClock = true
            currentOnlySymbols = setOf("MGCZ6")
            fingerprintValues = mapOf("@MGC" to (3810 to 18450), "MGCG7" to (3810 to 18450), "MGCJ7" to (3841 to 72))
        }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        assertEquals("MGCG7", broker.instruments.single { it.symbol == "@MGC" }.executionSymbol)
        assertEquals(setOf("@MGC", "MGCZ6", "MGCG7", "MGCJ7"), wire.dailyRequests.map { it.str("symbol") }.toSet())
        assertTrue(wire.dailyIds.all { it in wire.cancelledCharts })
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun loginDailyMatchRequiresCompleteCloseAndVolume() = runTest {
        for (missingClose in listOf(true, false)) {
            val wire = Wire().apply {
                closedPriceFixture = true; quoteAtClock = true
                if (missingClose) dailyMissingClose = setOf("@MES") else missingVolume = true
            }
            val broker = ready(wire)
            advanceTimeBy(30_000); runCurrent()
            assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
            assertFalse(broker.openSession("100").preview(request()).valid)
            assertTrue(wire.closeRequests.isEmpty(), "An invalid daily result must not be treated as a bound route")
        }
    }

    @Test fun loginDailyMatchCannotUsePriorDayIfLatestDayDoesNotMatch() = runTest {
        val wire = Wire().apply {
            fingerprintValues = mapOf("@MES" to (5500 to 1000), "MESZ6" to (5400 to 900), "MESH7" to (5300 to 100))
            fingerprintByDate = mapOf(
                ("@MES" to "2026-12-28") to (5400 to 900),
                ("MESZ6" to "2026-12-28") to (5400 to 900),
            )
        }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(wire.closeRequests.isEmpty())
        assertFalse(broker.openSession("100").preview(request()).valid)
    }

    @Test fun loginDailyMatchManualRefreshSupersedesPendingDailyRequest() = runTest {
        val wire = Wire().apply { endHistory = false; quoteAtClock = true }
        val broker = ready(wire)
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        wire.endHistory = true
        wire.fingerprintValues = mapOf("@MES" to (5500 to 1000), "MESZ6" to (5400 to 10), "MESH7" to (5500 to 1000))
        wire.matchFiveMinuteCloses("MESH7")
        broker.refreshContinuousQuotes(setOf("@MES")); runCurrent()
        assertEquals("MESH7", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        advanceTimeBy(30_000); runCurrent()
        assertEquals("MESH7", broker.instruments.single { it.symbol == "@MES" }.executionSymbol,
            "An older daily response must not overwrite a newer manual result")
    }

    @Test fun legacyEvidenceDropsVolumesButRetainsDisplayOnlyLeaders() = runTest {
        val key = "continuous-evidence-migration"
        val now = timestamp("2026-11-03T06:11Z")!!
        for (version in listOf("", "\"version\":1,")) {
            val cache = MemoryCache().apply {
                values[key] = """{$version"volumes":{"MESZ6/20261102":1000,"MESH7/20261102":0},"leaders":{"@MES":"MESZ6"}}"""
            }
            val evidence = ContinuousEvidence(cache, key)
            evidence.load(now)
            assertNull(evidence.volume("MESZ6", 20261102))
            assertNull(evidence.volume("MESH7", 20261102))
            assertEquals("MESZ6", evidence.leader("@MES"))
            val migrated = json(evidence.snapshot())
            assertEquals(2L, migrated.long("version"))
            assertTrue((migrated["volumes"] as? JsonObject).orEmpty().isEmpty())
        }
    }

    @Test fun currentEvidenceRoundTripPersistsVersionAndCompletedVolumes() = runTest {
        val key = "continuous-evidence-roundtrip"
        val now = timestamp("2026-11-03T06:11Z")!!
        val cache = MemoryCache()
        val evidence = ContinuousEvidence(cache, key)
        evidence.load(now)
        evidence.remember("MESZ6", 20261102, 1000)
        evidence.remember("MESH7", 20261102, 0)
        evidence.lead("@MES", "MESZ6")
        val snapshot = evidence.snapshot()
        assertEquals(2L, json(snapshot).long("version"))
        evidence.save(snapshot)
        val restored = ContinuousEvidence(cache, key)
        restored.load(now)
        assertEquals(1000L, restored.volume("MESZ6", 20261102))
        assertEquals(0L, restored.volume("MESH7", 20261102))
        assertEquals("MESZ6", restored.leader("@MES"))
    }

    @Test fun unknownEvidenceVersionsCannotSupplyVolumesOrLeaders() = runTest {
        val key = "continuous-evidence-unknown-version"
        for (version in listOf(0, 3)) {
            val cache = MemoryCache().apply {
                values[key] = """{"version":$version,"volumes":{"MESZ6/20261102":1000},"leaders":{"@MES":"MESZ6"}}"""
            }
            val evidence = ContinuousEvidence(cache, key)
            evidence.load(timestamp("2026-11-03T06:11Z")!!)
            assertNull(evidence.volume("MESZ6", 20261102))
            assertNull(evidence.leader("@MES"))
        }
    }

    private fun TestScope.broker(wire: Wire, cache: CandleCacheStore? = null): TradovateBroker {
        val token = "eyJhbGciOiJub25lIn0." + Base64.UrlSafe.encode("{\"sub\":42,\"exp\":4102444800}".encodeToByteArray()).trimEnd('=') + ".test-signature-only"
        return TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, token, token, 42, "test", 4_102_444_800_000), wire, backgroundScope,
            now = { wire.clock }, candleCacheStore = cache, budgets = TradovateRequestBudgets(testScheduler.timeSource))
    }
    private suspend fun TestScope.ready(wire: Wire, cache: CandleCacheStore? = null): TradovateBroker {
        val broker = broker(wire, cache)
        wire.boundBroker = broker
        broker.connect()
        broker.watch("@${wire.root}", Timeframe.M5)
        advanceTimeBy(5_000)
        runCurrent()
        return broker
    }
    private fun request() = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MES")

    private suspend fun TestScope.matchIndex(wire: Wire) {
        wire.matchFiveMinuteCloses()
        wire.clock += Timeframe.M5.millis
        requireNotNull(wire.boundBroker).refreshContinuousQuotes(setOf("@${wire.root}"))
        advanceTimeBy(5_000)
        runCurrent()
        wire.delegate.market.quote(time = wire.clock)
        runCurrent()
    }

    @Test fun loginRechecksSavedMatchesAndStillRequiresLiveQuotes() = runTest {
        val cache = MemoryCache()
        val wire = Wire().apply { quoteAtClock = true }
        val saved = DailyContinuousMatches(cache, "continuous-daily-v1-demo-42")
        saved.load()
        saved.put("@MES", DailyContinuousMatch(400, 201, "MESH7", timestamp("2027-03-20T00:00:00Z")!!, wire.clock))
        saved.save(saved.snapshot())
        val broker = ready(wire, cache)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(wire.dailyRequests.any { it.str("symbol") == "@MES" })
        assertTrue(broker.openSession("100").preview(request()).valid)
        wire.clock += 60_000
        assertFalse(broker.openSession("100").preview(request()).valid, "A daily match still needs fresh Bid/Ask")
    }

    @Test fun loginDoesNotReuseSavedMonthWhenMetadataFails() = runTest {
        val cache = MemoryCache()
        val wire = Wire().apply { failMapping = true; quoteAtClock = true }
        val saved = DailyContinuousMatches(cache, "continuous-daily-v1-demo-42")
        saved.load()
        saved.put("@MES", DailyContinuousMatch(400, 200, "MESZ6", timestamp("2027-03-20T00:00:00Z")!!, wire.clock))
        saved.save(saved.snapshot())
        val broker = ready(wire, cache)
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(broker.openSession("100").preview(request()).valid)
        wire.failMapping = false
        matchIndex(wire)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
    }

    @Test fun openAppKeepsMatchOverDayBoundaryAndNextLoginRematches() = runTest {
        val cache = MemoryCache()
        val wire = Wire().apply { clock = timestamp("2026-12-30T23:59:00Z")!!; quoteAtClock = true; matchFiveMinuteCloses() }
        val broker = ready(wire, cache)
        advanceTimeBy(20_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val before = wire.dailyRequests.size
        wire.clock = timestamp("2026-12-31T00:00:01Z")!!
        wire.delegate.market.quote(time = wire.clock)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(before, wire.dailyRequests.size, "A day boundary alone does not trigger another daily match")
        assertTrue(broker.openSession("100").preview(request()).valid)
        val nextWire = Wire().apply { clock = wire.clock; quoteAtClock = true }
        val next = ready(nextWire, cache)
        advanceTimeBy(10_000); runCurrent()
        assertTrue(nextWire.dailyRequests.any { it.str("symbol") == "@MES" })
        assertEquals("MESZ6", next.instruments.single { it.symbol == "@MES" }.executionSymbol)
    }

    @Test fun expiryClearsTheQuoteMonthAndWaitsForManualRefresh() = runTest {
        val expiry = timestamp("2027-03-20T00:00:00Z")!!
        val wire = Wire().apply { quoteAtClock = true; matchFiveMinuteCloses() }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val before = wire.mappingRequests
        wire.clock = expiry + 1
        advanceTimeBy(5_000); runCurrent()
        val expired = broker.instruments.single { it.symbol == "@MES" }
        assertNull(expired.executionSymbol)
        assertNull(expired.quoteSymbol)
        assertEquals("已到期，请点击行情更新", expired.tradeSymbolStatus)
        assertEquals(before, wire.mappingRequests)
    }

    @Test fun weeklyOpenDoesNotStartAnotherAutomaticMatch() = runTest {
        val wire = Wire().apply { quoteAtClock = true; matchFiveMinuteCloses() }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        val mappings = wire.mappingRequests
        val closes = wire.closeRequests.size
        wire.clock = timestamp("2027-01-03T23:00:01Z")!!
        wire.delegate.market.quote(time = wire.clock)
        advanceTimeBy(15_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(mappings, wire.mappingRequests)
        assertEquals(closes, wire.closeRequests.size)
        assertTrue(broker.openSession("100").preview(request()).valid)
    }

    @Test fun liveTradeCannotOverrideDailyIdentity() = runTest {
        val wire = Wire().apply { quoteAtClock = true }
        val broker = ready(wire)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":201,"timestamp":"$at","entries":{"Trade":{"price":5500.50}}}]}}]""")
        runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        wire.includeLiveClosePacket = true
        matchIndex(wire)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(wire.closeRequests.isEmpty())
        assertTrue(wire.closeIds.all { it in wire.cancelledCharts })
        assertFalse(broker.openSession("100").preview(request().copy(symbol = "MESH7")).valid)
    }

    @Test fun dailyMatchDoesNotNeedAnyIntradayPrices() = runTest {
        for (otherClose in listOf(null, 550_075L)) {
            val wire = Wire().apply {
                matchFiveMinuteCloses()
                fiveMinuteCloses = fiveMinuteCloses + ("@MES" to listOf(550_000L, otherClose))
            }
            val broker = ready(wire)
            val instrument = broker.instruments.single { it.symbol == "@MES" }
            assertEquals("MESZ6", instrument.quoteSymbol)
            assertEquals("MESZ6", instrument.executionSymbol)
            assertTrue(wire.closeRequests.isEmpty())
            assertTrue(wire.quoteSubscriptions.contains("MESZ6"))
        }
    }

    @Test fun dailyFingerprintAuthorizesOnlyFreshCompleteDatedQuote() = runTest {
        val wire = Wire().apply { quoteAtClock = true }
        val broker = ready(wire)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val session = broker.openSession("100")
        assertTrue(session.preview(request()).valid)
        wire.clock += 60_000
        assertFalse(session.preview(request()).valid)
        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"$at","entries":{"Bid":{"price":5500.50}}}]}}]""")
        runCurrent()
        assertFalse(session.preview(request()).valid, "A fresh bid must not make an old ask tradable")
    }

    @Test fun matchedContractExplainsClockSkewWithoutRelaxingEitherQuoteBoundary() = runTest {
        val wire = Wire().apply { quoteAtClock = true }
        val broker = ready(wire)
        val session = broker.openSession("100")
        val timestamp = wire.clock + 5_001
        wire.delegate.market.quote(time = timestamp)
        runCurrent()
        assertTrue(session.preview(request()).errors.single().contains("同步系统时间"))
        assertFalse(session.placeOrder("future-quote", request()).accepted)
        wire.clock = timestamp - 5_000
        assertTrue(session.preview(request()).valid)
        wire.clock = timestamp + 15_000
        assertTrue(session.preview(request()).valid)
        wire.clock++
        assertTrue(session.preview(request()).errors.single().contains("15 秒"))
        assertFalse(session.placeOrder("old-quote", request()).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
        wire.delegate.market.quote(time = wire.clock)
        runCurrent()
        assertTrue(session.preview(request()).valid)
    }

    @Test fun nextLoginUsesFreshDailyDataInsteadOfSavedReference() = runTest {
        val cache = MemoryCache()
        val firstWire = Wire().apply { quoteAtClock = true }
        val first = ready(firstWire, cache)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESZ6", first.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val secondWire = Wire().apply {
            quoteAtClock = true
            fingerprintValues = mapOf("@MES" to (5500 to 1000), "MESZ6" to (5400 to 10), "MESH7" to (5500 to 1000))
        }
        val second = ready(secondWire, cache)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESH7", second.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(secondWire.dailyRequests.any { it.str("symbol") == "@MES" })
    }

    @Test fun verifiedMonthIsNotRepeatedWhileAppRemainsOpen() = runTest {
        val wire = Wire().apply { matchFiveMinuteCloses() }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        val daily = wire.dailyRequests.size
        val closed = wire.closeRequests.size
        wire.clock += 86_400_000
        advanceTimeBy(30_000); runCurrent()
        assertEquals(daily, wire.dailyRequests.size)
        assertEquals(closed, wire.closeRequests.size)
    }

    @Test fun previousTradingDayOnlyDisambiguatesALatestDayTie() = runTest {
        val wire = Wire().apply {
            fingerprintValues = mapOf("@MES" to (5500 to 1000), "MESZ6" to (5500 to 1000), "MESH7" to (5500 to 1000))
            fingerprintByDate = mapOf(
                ("@MES" to "2026-12-28") to (5400 to 900),
                ("MESZ6" to "2026-12-28") to (5400 to 900),
                ("MESH7" to "2026-12-28") to (5300 to 100),
            )
        }
        val broker = ready(wire)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(wire.dailyRequests.any { it["timeRange"]!!.jsonObject.str("asFarAsTimestamp")?.startsWith("2026-12-28") == true })
    }

    @Test fun continuousChartAndDatedExecutionUseSeparateSymbols() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        matchIndex(wire)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals("@MES", json(wire.delegate.market.bodies.getValue("md/getChart")).str("symbol"))
        assertTrue("MESZ6" in wire.quoteSubscriptions, "The matched dated contract must be subscribed")
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
        assertTrue(broker.history("MESZ6", Timeframe.M5).isEmpty())
        assertTrue(wire.dailyRequests.any { it.str("symbol") == "@MES" }, "The login match uses completed daily history")
        assertNull(broker.market.value.quotes["@MES"], "Do not invent a continuous Bid/Ask")
        val session = broker.openSession("100")
        assertTrue(session.preview(request()).valid)
        assertTrue(session.placeOrder("continuous", request()).accepted)
        assertEquals("MESZ6", wire.delegate.requests.single { it.path == "order/placeorder" }.body?.str("symbol"))
    }

    @Test fun stalledContinuousChartRecoversOnFreshTradeWithoutSynthesizingCandles() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        matchIndex(wire)
        val original = broker.history("@MES", Timeframe.M5)
        val requests = wire.delegate.market.sent.count { it == "md/getChart" }
        wire.clock += 31_000
        wire.delegate.market.quote(time = wire.clock) // Bid/ask changes do not prove trades occurred.
        runCurrent()
        assertEquals(requests, wire.delegate.market.sent.count { it == "md/getChart" })

        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"$at","entries":{"Trade":{"price":5500.50}}}]}}]""")
        runCurrent()
        assertTrue(wire.delegate.market.sent.count { it == "md/getChart" } > requests)
        assertEquals(original, broker.history("@MES", Timeframe.M5), "Trade ticks must never be inserted into continuous history")
        assertEquals("@MES", json(wire.delegate.market.bodies.getValue("md/getChart")).str("symbol"))
        val afterRetry = wire.delegate.market.sent.count { it == "md/getChart" }
        wire.clock += 31_000
        val again = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"$again","entries":{"Trade":{"price":5500.75}}}]}}]""")
        runCurrent()
        assertEquals(afterRetry, wire.delegate.market.sent.count { it == "md/getChart" }, "Retries are rate-limited")
    }

    @Test fun requestsDailyBarsOnlyForTheFirstThreeUnexpiredMonths() = runTest {
        val wire = Wire(root = "MCL", fourMonths = true)
        val shared = listOf(550_000L, 550_050L)
        wire.fiveMinuteCloses = mapOf("@MCL" to shared, "MCLZ6" to shared, "MCLH7" to shared, "MCLJ7" to listOf(540_000L, 540_050L))
        val broker = ready(wire)
        advanceTimeBy(20_000); runCurrent()
        assertEquals(setOf("@MCL", "MCLZ6", "MCLH7", "MCLJ7"), wire.dailyRequests.map { it.str("symbol") }.toSet())
        assertTrue(wire.closeRequests.isEmpty())
        assertEquals("MCLZ6", broker.instruments.single { it.symbol == "@MCL" }.executionSymbol)
        assertTrue("MCLZ6" in wire.quoteSubscriptions)
    }

    @Test fun manualRefreshChangesMonthOnDailyEvidenceWithoutIntradayConfirmation() = runTest {
        val wire = Wire(root = "MCL").apply {
            quoteAtClock = true
            fingerprintValues = mapOf("@MCL" to (5500 to 1000), "MCLZ6" to (5400 to 10), "MCLH7" to (5500 to 1000))
            matchFiveMinuteCloses("MCLH7")
        }
        val broker = ready(wire)
        advanceTimeBy(30_000); runCurrent()
        val old = OrderRequest("MCLH7", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MCL")
        val session = broker.openSession("100")
        assertEquals("MCLH7", broker.instruments.single { it.symbol == "@MCL" }.executionSymbol)
        assertTrue(session.preview(old).valid)
        val checks = wire.closeRequests.size
        wire.clock += 16 * 60_000
        wire.matchFiveMinuteCloses("MCLZ6")
        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":201,"timestamp":"$at","entries":{"Bid":{"price":5500.50},"Offer":{"price":5500.75}}}]}}]""")
        advanceTimeBy(5_000); runCurrent()
        assertEquals(checks, wire.closeRequests.size)
        val newer = listOf(550_000L, 550_025L, 550_050L, 550_075L, 550_100L)
        wire.fingerprintValues = mapOf("@MCL" to (5500 to 1000), "MCLZ6" to (5500 to 1000), "MCLH7" to (5400 to 10))
        wire.rolloverCloses = mapOf("@MCL" to newer, "MCLZ6" to newer.take(2))
        broker.refreshContinuousQuotes(setOf("@MCL")); runCurrent()
        assertTrue(wire.closeRequests.isEmpty())
        assertEquals("MCLZ6", broker.instruments.single { it.symbol == "@MCL" }.executionSymbol)
        assertFalse(session.preview(old).valid)
        assertTrue(session.preview(old.copy(symbol = "MCLZ6")).valid)
    }

    @Test fun intradayChannelIsNotUsedForDailyMatching() = runTest {
        for ((mode, complete) in listOf("Delayed" to true, "RealTime" to false)) {
            val wire = Wire().apply { matchFiveMinuteCloses(); closeHistoryMode = mode; closeHistoryComplete = complete; quoteAtClock = true }
            val broker = ready(wire)
            advanceTimeBy(10_000); runCurrent()
            assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
            assertTrue(broker.openSession("100").preview(request()).valid)
        }
    }

    @Test fun mclChartSurvivesMissingContractMetadata() = runTest {
        val wire = Wire(root = "MCL").apply { failMapping = true }
        val broker = ready(wire)
        assertNull(broker.instruments.single { it.symbol == "@MCL" }.executionSymbol)
        assertTrue(wire.chartRequests.any { it.str("symbol") == "@MCL" })
        assertFalse(broker.openSession("100").preview(OrderRequest("MCLZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MCL")).valid)
    }

    @Test fun matchingClosesDoNotEnableTradingWithoutLiveQuoteEntitlement() = runTest {
        val wire = Wire(root = "MCL").apply {
            matchFiveMinuteCloses()
            refusedQuotes = setOf("MCLZ6")
        }
        val broker = ready(wire)
        assertEquals("MCLZ6", broker.instruments.single { it.symbol == "@MCL" }.quoteSymbol)
        assertTrue(wire.chartRequests.any { it.str("symbol") == "@MCL" })
        assertFalse(broker.openSession("100").preview(OrderRequest("MCLZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MCL")).valid)
    }

    @Test fun liveContinuousChartIsNotRestartedWhileItsOwnBarsArrive() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val before = wire.delegate.market.sent.count { it == "md/getChart" }
        wire.clock += 25_000
        val bar = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":13,"s":"s","bars":[{"timestamp":"$bar","open":5500,"high":5501,"low":5499.75,"close":5500.25}]}]}}]""")
        runCurrent()
        wire.clock += 10_000
        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"$at","entries":{"Trade":{"price":5500.50}}}]}}]""")
        runCurrent()
        assertEquals(before, wire.delegate.market.sent.count { it == "md/getChart" })
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
    }

    @Test fun oldContinuousBarsCanBeDetectedEvenIfPacketsKeepArriving() = runTest {
        val wire = Wire()
        ready(wire)
        matchIndex(wire)
        val requests = wire.delegate.market.sent.count { it == "md/getChart" }
        wire.clock += 12 * 60_000
        val old = kotlin.time.Instant.fromEpochMilliseconds(wire.clock - 11 * 60_000).toString()
        wire.delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":13,"s":"s","bars":[{"timestamp":"$old","open":5500,"high":5501,"low":5499.75,"close":5500.25}]}]}}]""")
        runCurrent()
        val at = kotlin.time.Instant.fromEpochMilliseconds(wire.clock).toString()
        wire.delegate.market.queue.send("""a[{"e":"md","d":{"quotes":[{"contractId":200,"timestamp":"$at","entries":{"Trade":{"price":5500.50}}}]}}]""")
        runCurrent()
        assertTrue(wire.delegate.market.sent.count { it == "md/getChart" } > requests)
    }

    @Test fun continuousDailyChartIsSeparateFromCompletedDailyVolumeRequests() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val volumeRequests = wire.dailyRequests.size
        val chartRequests = wire.delegate.market.sent.count { it == "md/getChart" }
        broker.watch("@MES", Timeframe.ofMinutes(1440))
        runCurrent()
        val chart = json(wire.delegate.market.bodies.getValue("md/getChart"))
        assertEquals("@MES", chart.str("symbol"))
        assertEquals("DailyBar", chart["chartDescription"]!!.jsonObject.str("underlyingType"))
        assertEquals(1L, chart["chartDescription"]!!.jsonObject.long("elementSize"))
        assertEquals(volumeRequests, wire.dailyRequests.size)
        assertEquals(chartRequests + 1, wire.delegate.market.sent.count { it == "md/getChart" })
    }

    @Test fun bracketUsesDatedContractAndNeverSendsContinuousMetadata() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        matchIndex(wire)
        assertTrue(broker.openSession("100").placeOrder("bracket", request().copy(stopLoss = 5_490_000_000, takeProfit = 5_510_000_000)).accepted)
        val body = wire.delegate.requests.single { it.path == "order/placeoso" }.body!!
        assertEquals("MESZ6", body.str("symbol"))
        assertNotNull(body["bracket1"])
        assertNotNull(body["bracket2"])
        assertNull(body["sourceSymbol"])
    }

    @Test fun manualRefreshBetweenPreviewAndSubmitRejectsTheOldOrder() = runTest {
        val wire = Wire().apply { quoteAtClock = true }
        val broker = ready(wire)
        advanceTimeBy(10_000); runCurrent()
        val session = broker.openSession("100")
        assertTrue(session.preview(request()).valid)
        wire.fingerprintValues = mapOf("@MES" to (5500 to 1000), "MESZ6" to (5400 to 10), "MESH7" to (5500 to 1000))
        wire.matchFiveMinuteCloses("MESH7")
        val newer = listOf(550_000L, 550_025L, 550_050L, 550_075L, 550_100L)
        wire.rolloverCloses = mapOf("@MES" to newer, "MESH7" to listOf(null, null) + newer.takeLast(3))
        broker.refreshContinuousQuotes(setOf("@MES")); runCurrent()
        assertEquals("MESH7", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(session.placeOrder("refresh-changed", request()).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun missingMappingKeepsContinuousHistoryButBlocksOrders() = runTest {
        val wire = Wire().apply { failMapping = true }
        val broker = ready(wire)
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals("月份待确认：offline", broker.instruments.single { it.symbol == "@MES" }.executionLabel)
        assertEquals(1, broker.history("@MES", Timeframe.M5).size)
        assertFalse(broker.openSession("100").placeOrder("unresolved", request()).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun failedResolutionBlocksUntilManualRefreshHasAMatchingDailyBar() = runTest {
        val wire = Wire().apply { failMapping = true }
        val broker = ready(wire)
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(broker.openSession("100").preview(request()).valid)
        wire.failMapping = false
        wire.fingerprintValues = mapOf("@MES" to (5500 to 99))
        wire.matchFiveMinuteCloses()
        broker.refreshContinuousQuotes(setOf("@MES"))
        advanceTimeBy(5_000); runCurrent()
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        wire.fingerprintValues = emptyMap()
        matchIndex(wire)
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertTrue(broker.openSession("100").preview(request()).valid)
    }

    @Test fun canBindAnUnexpiredMonthOutsideTheAutomaticCandidatesAfterDailyMatchingFails() = runTest {
        val wire = Wire(fourMonths = true).apply {
            quoteAtClock = true
            fingerprintValues = mapOf("@MES" to (5500 to 99))
        }
        val broker = ready(wire)
        advanceTimeBy(10_000); runCurrent()
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertEquals(listOf("MESZ6", "MESH7", "MESJ7", "MESM7"), broker.continuousContractOptions("@MES").map { it.symbol })
        assertFailsWith<IllegalArgumentException> { broker.bindContinuousContract("@MES", "MNQH7") }
        wire.clock = timestamp("2027-01-20T00:00:01Z")!!
        assertFailsWith<IllegalArgumentException> { broker.bindContinuousContract("@MES", "MESZ6") }
        assertEquals(listOf("MESH7", "MESJ7", "MESM7"), broker.continuousContractOptions("@MES").map { it.symbol })
        broker.bindContinuousContract("@MES", "MESM7")
        runCurrent()
        val bound = broker.instruments.single { it.symbol == "@MES" }
        assertEquals("MESM7", bound.executionSymbol)
        assertEquals("手动绑定", bound.tradeSymbolStatus)
        assertTrue(broker.openSession("100").preview(request().copy(symbol = "MESM7")).valid)
        assertFalse(broker.openSession("100").preview(request()).valid)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
        wire.clock = timestamp("2027-06-20T00:00:01Z")!!
        advanceTimeBy(2_000); runCurrent()
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
    }

    @Test fun mappingFailureAtSubmitDoesNotReuseCachedTarget() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        wire.failMapping = true
        wire.clock += 86_400_000
        assertFalse(broker.openSession("100").placeOrder("failed-refresh", request()).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun missingFutureSessionOnOneCandidateRefreshesCompletedVolumeForAllCandidates() = runTest {
        val wire = Wire()
        var counts = 0
        val leader = selectVolumeLeader(400, "MES", wire.clock, read = { path ->
            if (path.startsWith("tradingSession/ldeps")) JsonArray(wire.sessions.filter {
                it.long("contractMaturityId") != 301L || timestamp(it.str("endTime")!!)!! <= wire.clock
            }) else wire.request(TradovateEnvironment.DEMO.defaultHosts, "test", "GET", path, null) as JsonArray
        }, volume = { symbol, session ->
            assertTrue(session.refreshCompletedVolume)
            counts++
            if (symbol == "MESZ6") 100 else 10
        })
        assertEquals(2, counts)
        assertTrue(leader.session.refreshCompletedVolume)
    }

    @Test fun calendarTailRequiresRealtimePermissionCompleteVolumeAndHistoryEnd() = runTest {
        for (mode in listOf(null, "Delayed")) {
            val wire = Wire().apply { omitFutureSessions = true; dailyMode = mode }
            assertNull(ready(wire).instruments.single { it.symbol == "@MES" }.executionSymbol)
        }
        for (missing in listOf(false, true)) {
            val wire = Wire().apply { omitFutureSessions = true; missingVolume = missing; endHistory = missing }
            val broker = ready(wire)
            advanceTimeBy(20_000); runCurrent()
            assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
            assertFalse(broker.openSession("100").placeOrder("incomplete-tail", request()).accepted)
            assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
        }
    }

    @Test fun oneRefusedQuoteDoesNotBlockTheOtherWatchListSymbols() = runTest {
        val wire = Wire().apply { refusedQuotes = setOf("MESH7") }
        val broker = broker(wire)
        broker.connect()
        broker.watchQuotes(setOf("MESH7", "MESZ6"))
        advanceTimeBy(1_000); runCurrent()
        assertEquals("MESZ6", json(wire.delegate.market.bodies.getValue("md/subscribequote")).str("symbol"))
        assertNotNull(broker.market.value.quotes["MESZ6"])
        assertTrue(broker.market.value.statusMessage.contains("部分自选行情订阅失败"))
    }

    @Test fun chartHistoryRetriesWithPenaltyTicket() = runTest {
        val wire = Wire().apply { chartPenalty = true }
        val broker = ready(wire)
        assertTrue(wire.chartPenaltyRetries > 0)
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
    }

    @Test fun retainedDailyHistoryIgnoresCurrentBarsButInvalidatesCompletedVolumeCorrections() = runTest {
        val collector = DailyVolumeHistory(20261030, allowEmpty = true)
        collector.accept(json("""{"bars":[{"timestamp":"2026-10-30T00:00Z","upVolume":100,"downVolume":0}],"eoh":true}"""))
        assertEquals(100, collector.result.await())
        collector.accept(json("""{"bars":[{"timestamp":"2026-11-02T00:00Z","upVolume":100000,"downVolume":0}]}"""))
        assertFalse(collector.invalidated)
        assertEquals(100, collector.result.await())
        collector.accept(json("""{"bars":[{"timestamp":"2026-10-30T00:00Z","upVolume":101,"downVolume":0}]}"""))
        assertTrue(collector.invalidated)
    }

    @Test fun rawContinuousSymbolCannotReachDryrunOrOrderEndpoints() = runTest {
        val wire = Wire()
        val broker = ready(wire)
        val raw = request().copy(symbol = "@MES", sourceSymbol = null)
        val session = broker.openSession("100")
        assertFalse(session.preview(raw).valid)
        assertNull(session.orderCapacity(raw).maximumLotsHundredths)
        assertFalse(session.placeOrder("raw", raw).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun volumeLeaderIgnoresIsFrontAndRejectsTiesMissingAndForeignData() = runTest {
        val wire = Wire()
        suspend fun select(root: String = "MES", volumes: Map<String, Long>) = selectVolumeLeader(400, root, wire.clock,
            { wire.request(TradovateEnvironment.DEMO.defaultHosts, "test", "GET", it, null) as JsonArray },
            { symbol, session -> assertEquals(20261229, session.day); volumes.getValue(symbol) })
        assertEquals("MESH7", select(volumes = mapOf("MESZ6" to 10, "MESH7" to 1000)).contract.str("name"))
        assertFailsWith<IllegalArgumentException> { select(volumes = mapOf("MESZ6" to 10, "MESH7" to 10)) }
        assertFailsWith<IllegalArgumentException> { select(volumes = mapOf("MESZ6" to 0, "MESH7" to 0)) }
        assertFailsWith<NoSuchElementException> { select(volumes = mapOf("MESZ6" to 10)) }
        assertFailsWith<IllegalArgumentException> { select("ES", mapOf("MESZ6" to 10, "MESH7" to 1000)) }
    }

    @Test fun missingDailyVolumeCannotBecomeAZeroVolumeCandidate() = runTest {
        val wire = Wire().apply { missingVolume = true }
        val broker = ready(wire)
        assertNull(broker.instruments.single { it.symbol == "@MES" }.executionSymbol)
        assertFalse(broker.openSession("100").placeOrder("missing-volume", request()).accepted)
        assertTrue(wire.delegate.requests.none { it.path.startsWith("order/") })
    }

    @Test fun dailyCollectorRequiresDateBothVolumesAndEndOfHistory() = runTest {
        val data = DailyVolumeHistory(20261229)
        val bar = json("""{"td":20261229,"bars":[{"timestamp":"2026-12-29T00:00:00Z","upVolume":100,"downVolume":5}]}""")
        data.accept(bar); data.accept(bar)
        assertFalse(data.result.isCompleted)
        data.accept(json("""{"eoh":true}"""))
        assertEquals(105, data.result.await())
        // An older trade date is not the requested date's volume; without RealTime completeness it cannot become zero.
        val wrong = DailyVolumeHistory(20261230)
        wrong.accept(bar)
        assertFalse(wrong.result.isCompleted)
        wrong.accept(json("""{"eoh":true}"""))
        assertFailsWith<IllegalArgumentException> { wrong.result.await() }
        val missing = DailyVolumeHistory(20261229)
        missing.accept(json("""{"td":20261229,"bars":[{"timestamp":"2026-12-29T00:00:00Z","upVolume":100}]}"""))
        assertFailsWith<IllegalArgumentException> { missing.result.await() }
    }

    @Test fun matchingPacketAndBarTradeDatesKeepTheExplicitDateAtNonMidnight() = runTest {
        val collector = DailyVolumeHistory(20261102)
        collector.accept(json("""{"td":20261102,"bars":[{"td":20261102,"timestamp":"2026-11-02T01:00Z","upVolume":100,"downVolume":5}],"eoh":true}"""))
        assertEquals(105, collector.result.await())
        assertFalse(collector.invalidated)
    }

    @Test fun conflictingPacketAndBarTradeDatesAreRejected() = runTest {
        val collector = DailyVolumeHistory(20261102, allowEmpty = true)
        collector.accept(json("""{"td":20261102,"bars":[{"td":20261103,"timestamp":"2026-11-03T01:00Z","upVolume":100000,"downVolume":0}],"eoh":true}"""))
        assertFailsWith<IllegalArgumentException> { collector.result.await() }
        assertTrue(collector.invalidated)
    }

    @Test fun liveDailyBarWithoutTdUsesExactUtcDateAndStillRejectsContradictions() = runTest {
        val packet = json("""{"s":"db","bars":[{"timestamp":"2026-10-29T00:00Z","upVolume":721725,"downVolume":716336}],"eoh":true}""")
        val collector = DailyVolumeHistory(20261029)
        collector.accept(packet)
        assertEquals(1_438_061, collector.result.await())
        for (bad in listOf(
            packet.toString().replace("2026-10-29T00:00Z", "2026-10-29T01:00Z"),
            packet.toString().replace("\"s\":\"db\"", "\"td\":20261030"),
            packet.toString().replace("\"s\":\"db\"", "\"td\":20261028"),
            packet.toString().replace("\"s\":\"db\"", "\"td\":null"),
        )) {
            val invalid = DailyVolumeHistory(20261029, allowEmpty = true)
            invalid.accept(json(bad))
            assertFailsWith<IllegalArgumentException> { invalid.result.await() }
        }
    }

    @Test fun olderBarFromAMonthThatDidNotTradeCountsAsZeroOnlyWithRealtimeCompleteness() = runTest {
        // Live GCN7 for trade date 2026-10-30 returned only its last bar, 2026-10-28, then eoh.
        val packet = json("""{"s":"s","bars":[{"timestamp":"2026-10-28T00:00Z","upVolume":1,"downVolume":1}],"eoh":true}""")
        val realtime = DailyVolumeHistory(20261030, allowEmpty = true)
        realtime.accept(packet)
        assertEquals(0, realtime.result.await())
        val labelled = DailyVolumeHistory(20261030, allowEmpty = true)
        labelled.accept(json("""{"td":20261028,"bars":[{"timestamp":"2026-10-28T00:00Z","upVolume":1,"downVolume":1}],"eoh":true}"""))
        assertEquals(0, labelled.result.await())
        val withoutPermission = DailyVolumeHistory(20261030)
        withoutPermission.accept(packet)
        assertFailsWith<IllegalArgumentException> { withoutPermission.result.await() }
        val unfinished = DailyVolumeHistory(20261030, allowEmpty = true)
        unfinished.accept(json("""{"bars":[{"timestamp":"2026-10-28T00:00Z","upVolume":1,"downVolume":1}]}"""))
        assertFalse(unfinished.result.isCompleted)
    }

    @Test fun mixedCurrentAndCompletedBarsUseOnlyCompletedVolume() = runTest {
        for (labelled in listOf(false, true)) {
            val label = if (labelled) "\"td\":20261103," else ""
            val collector = DailyVolumeHistory(20261102, allowEmpty = true)
            // A current bar may arrive before historical data on the shared chart channel.
            collector.accept(json("""{"bars":[{$label"timestamp":"2026-11-03T00:00Z","upVolume":100000}]}"""))
            assertFalse(collector.result.isCompleted)
            assertFalse(collector.invalidated)
            collector.accept(json("""{"bars":[{"timestamp":"2026-11-02T00:00Z","upVolume":100,"downVolume":5}],"eoh":true}"""))
            assertEquals(105, collector.result.await())
        }
    }

    @Test fun currentBarOnlyHistoryConfirmsZeroOnlyWithRealtimePermissionAndEndMarker() = runTest {
        for (allowEmpty in listOf(false, true)) {
            val collector = DailyVolumeHistory(20261102, allowEmpty = allowEmpty)
            collector.accept(json("""{"s":"db","bars":[{"timestamp":"2026-11-03T00:00Z","upVolume":100000,"downVolume":100000}]}"""))
            assertFalse(collector.result.isCompleted)
            collector.accept(json("""{"eoh":true}"""))
            if (allowEmpty) assertEquals(0, collector.result.await())
            else assertFailsWith<IllegalArgumentException> { collector.result.await() }
        }
    }

    @Test fun explicitEmptyCompletedHistoryStaysZeroWhenCurrentRealtimeBarArrives() = runTest {
        val collector = DailyVolumeHistory(20261102, allowEmpty = true)
        collector.accept(json("""{"eoh":true}"""))
        assertEquals(0, collector.result.await())
        collector.accept(json("""{"bars":[{"timestamp":"2026-11-03T00:00Z","upVolume":100000,"downVolume":0}]}"""))
        assertFalse(collector.invalidated)
        assertEquals(0, collector.result.await())
    }

    @Test fun olderHistoricalBarAndCurrentBarConfirmZeroOnlyWithRealtimeCompleteness() = runTest {
        for (allowEmpty in listOf(false, true)) {
            val collector = DailyVolumeHistory(20261102, allowEmpty = allowEmpty)
            collector.accept(json("""{"bars":[{"timestamp":"2026-10-30T00:00Z","upVolume":1,"downVolume":1},{"timestamp":"2026-11-03T00:00Z","upVolume":100000,"downVolume":0}],"eoh":true}"""))
            if (allowEmpty) assertEquals(0, collector.result.await())
            else assertFailsWith<IllegalArgumentException> { collector.result.await() }
        }
    }

    @Test fun ignoringCurrentBarsStillRejectsContradictoryOrInvalidDates() = runTest {
        for (current in listOf(
            """{"timestamp":"2026-11-03T01:00Z","upVolume":1,"downVolume":0}""",
            """{"td":20261104,"timestamp":"2026-11-03T00:00Z","upVolume":1,"downVolume":0}""",
            """{"td":null,"timestamp":"2026-11-03T00:00Z","upVolume":1,"downVolume":0}""",
        )) {
            val collector = DailyVolumeHistory(20261102, allowEmpty = true)
            collector.accept(json("""{"bars":[{"timestamp":"2026-11-02T00:00Z","upVolume":100,"downVolume":5},$current],"eoh":true}"""))
            assertFailsWith<IllegalArgumentException> { collector.result.await() }
        }
    }

    @Test fun completedEmptyHistoryIsZeroOnlyWithPermissionAndNeverHidesInvalidBars() = runTest {
        val allowed = DailyVolumeHistory(20261029, allowEmpty = true)
        allowed.accept(json("""{"bars":[]}"""))
        assertFalse(allowed.result.isCompleted)
        allowed.accept(json("""{"eoh":true}"""))
        assertEquals(0, allowed.result.await())
        for (packet in listOf("""{"eoh":true}""", """{"bars":[null],"eoh":true}""", """{"bars":{},"eoh":true}""")) {
            val invalid = DailyVolumeHistory(20261029, allowEmpty = packet.contains("bars"))
            invalid.accept(json(packet))
            assertFailsWith<IllegalArgumentException> { invalid.result.await() }
        }
    }

    @Test fun dailyRangeUsesExchangeTradeDateEvenWhenMidnightFallsOutsideSessionHours() {
        val session = CompletedSession(20261029, timestamp("2026-10-29T01:00Z")!!, timestamp("2026-10-29T09:00Z")!!, Long.MAX_VALUE)
        assertEquals("2026-10-29T00:00:00Z", dailyVolumeRange(session).str("asFarAsTimestamp"))
    }

    @Test fun completedDailyRangeUsesOnlyTimestampBoundsForBothCalendarModes() {
        val session = CompletedSession(20261102, timestamp("2026-11-01T23:00Z")!!, timestamp("2026-11-02T22:00Z")!!, Long.MAX_VALUE)
        for (refresh in listOf(false, true)) {
            val range = dailyVolumeRange(session.copy(refreshCompletedVolume = refresh))
            assertEquals(setOf("asFarAsTimestamp", "closestTimestamp"), range.keys)
            assertEquals("2026-11-02T00:00:00Z", range.str("asFarAsTimestamp"))
            assertEquals("2026-11-02T23:59:59.999Z", range.str("closestTimestamp"))
        }
    }

    @Test fun actualMesSessionHoursAcceptPreOpenAndPostCloseButRejectReversedTrading() {
        val rows = (29..30).map { day -> json("""{"contractMaturityId":63452,"tradeDate":{"year":2026,"month":10,"day":$day},"startTime":"2026-10-${day-1}T22:00Z","openTime":"2026-10-${day-1}T21:30Z","endTime":"2026-10-${day}T21:00Z","closeTime":"2026-10-${day}T21:29Z"}""") }
        assertEquals(20261029, completedSession(rows, 63452, timestamp("2026-10-30T18:00Z")!!).day)
        assertFailsWith<IllegalArgumentException> {
            completedSession(rows.map { JsonObject(it + ("endTime" to it.getValue("startTime"))) }, 63452, timestamp("2026-10-30T18:00Z")!!)
        }
    }

    @Test fun completedSessionChangesAtTheExchangeEndTimeIncludingEarlyClose() {
        val rows = listOf(
            json("""{"contractMaturityId":1,"tradeDate":{"year":2026,"month":11,"day":25},"startTime":"2026-11-24T23:00Z","endTime":"2026-11-25T22:00Z"}"""),
            json("""{"contractMaturityId":1,"tradeDate":{"year":2026,"month":11,"day":27},"startTime":"2026-11-26T23:00Z","endTime":"2026-11-27T18:15Z"}"""),
            json("""{"contractMaturityId":1,"tradeDate":{"year":2026,"month":11,"day":30},"startTime":"2026-11-29T23:00Z","endTime":"2026-11-30T22:00Z"}"""),
        )
        val end = timestamp("2026-11-27T18:15Z")!!
        val before = completedSession(rows, 1, end - 1)
        assertEquals(20261125, before.day)
        assertEquals(end, before.validUntil)
        assertEquals(20261127, completedSession(rows, 1, end).day)
        assertEquals(20261127, completedSession(rows, 1, timestamp("2026-11-29T23:00Z")!!).day)
        assertEquals(20261127, completedSession(rows.take(2), 1, end).day)
    }

    @Test fun sessionCalendarHandlesWeekendAndEarlyCloseWithoutDeviceDateGuesses() {
        val rows = listOf(
            json("""{"contractMaturityId":1,"tradeDate":{"year":2026,"month":11,"day":27},"startTime":"2026-11-26T23:00:00Z","openTime":"2026-11-26T23:00:00Z","closeTime":"2026-11-27T18:00:00Z","endTime":"2026-11-27T18:15:00Z"}"""),
            json("""{"contractMaturityId":1,"tradeDate":{"year":2026,"month":11,"day":30},"startTime":"2026-11-29T23:00:00Z","openTime":"2026-11-29T23:00:00Z","closeTime":"2026-11-30T22:00:00Z","endTime":"2026-11-30T22:15:00Z"}"""))
        assertEquals(20261127, completedSession(rows, 1, timestamp("2026-11-28T12:00:00Z")!!).day)
        assertEquals(20261127, completedSession(rows, 1, timestamp("2026-11-30T12:00:00Z")!!).day)
        val tail = completedSession(rows.take(1), 1, timestamp("2026-11-28T12:00:00Z")!!)
        assertEquals(20261127, tail.day)
        assertTrue(tail.refreshCompletedVolume)
        assertEquals(timestamp("2026-11-30T18:15:00Z"), tail.validUntil)
        assertFailsWith<IllegalArgumentException> { completedSession(rows.take(1), 1, tail.validUntil) }
    }

    @Test fun fridayCalendarWithoutMondayResolvesSaturdayButRejectsOldOrMalformedEvidence() {
        val rows = (29..30).map { day -> json("""{"contractMaturityId":63452,"tradeDate":{"year":2026,"month":10,"day":$day},"startTime":"2026-10-${day-1}T22:00Z","endTime":"2026-10-${day}T21:00Z"}""") }
        val now = timestamp("2026-10-31T15:05Z")!!
        val session = completedSession(rows, 63452, now)
        assertEquals(20261030, session.day)
        assertTrue(session.refreshCompletedVolume)
        assertEquals("2026-10-30T23:59:59.999Z", dailyVolumeRange(session).str("closestTimestamp"))
        assertFailsWith<IllegalArgumentException> { completedSession(rows, 63452, timestamp("2026-11-02T21:00Z")!!) }
        assertFailsWith<IllegalArgumentException> { completedSession(emptyList(), 63452, now) }
        assertFailsWith<IllegalArgumentException> { completedSession(rows + rows.last(), 63452, now) }
        val overlapping = rows.map { JsonObject(it + ("startTime" to JsonPrimitive("2026-10-28T22:00Z"))) }
        assertFailsWith<IllegalArgumentException> { completedSession(overlapping, 63452, now) }
    }
}

