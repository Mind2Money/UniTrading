package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class NativeHistoricalCalendarRegressionTest {
    private fun stamp(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private class Store : CandleCacheStore {
        val rows = mutableMapOf<String, String>()
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, value: String) { rows[key] = value }
    }

    private inner class Market(private val scope: TestScope, val root: String = "ES", val store: Store = Store(),
        private val multiRoll: Boolean = false, private val missingVolume: LocalDate? = null,
        private val earlierQuarter: Boolean = false) {
        val alias = "${root}1!"
        private val exchange = requireNotNull(nativeFuturesRule(root)).exchange
        val active = if (multiRoll) "${root}H7" else when (root) { "CL" -> "CLF7"; "GC" -> "GCG7"; else -> "${root}Z6" }
        val next = if (multiRoll) "${root}M7" else when (root) { "CL" -> "CLG7"; "GC" -> "GCJ7"; else -> "${root}H7" }
        private val expiry = if (multiRoll) "2027-03-19" else when (root) { "CL" -> "2026-12-21"; "GC" -> "2027-02-24"; else -> "2026-12-18" }
        private val nextExpiry = if (multiRoll) "2027-06-18" else when (root) { "CL" -> "2027-01-20"; "GC" -> "2027-04-28"; else -> "2027-03-19" }
        private val product = FuturesProductId(exchange, root, "America/Chicago")
        private val historyDays = if (multiRoll) generateSequence(if (earlierQuarter) LocalDate(2026, 5, 27) else LocalDate(2026, 8, 10)) { it.plus(1, DateTimeUnit.DAY) }
            .takeWhile { it <= LocalDate(2026, 12, 16) }.filter { reviewedGlobexSession(product, it) != null }.toList()
        else listOf(1, 2, 3, 4, 7, 8, 9, 10).map { LocalDate(2026, 12, it) }
        private val hour = Timeframe.H1.millis
        val chartRequests = mutableListOf<Pair<String, String>>()
        fun now() = stamp(if (multiRoll) "2026-12-16T22:30:00Z" else "2026-12-10T22:30:00Z") + scope.testScheduler.currentTime

        val wire = MockTradovateWire().apply {
            if (root == "MES") snapshot = JsonObject(snapshot + mapOf(
                "contracts" to JsonArray(emptyList()), "contractMaturities" to JsonArray(emptyList()),
                "products" to JsonArray(emptyList()),
            ))
            fun month(id: Int, date: String) = json("""{"id":$id,"productId":500,"expirationDate":"$date"}""")
            fun contract(id: Int, name: String, maturity: Int) = json("""{"id":$id,"name":"$name","contractMaturityId":$maturity}""")
            val a = contract(501, active, 601)
            val b = contract(502, next, 602)
            val retired = if (multiRoll) listOf(contract(503, "${root}Z6", 603), contract(504, "${root}U6", 604)) else emptyList()
            val hours = JsonArray(historyDays.takeLast(3).map { date ->
                val session = requireNotNull(reviewedGlobexSession(product, date))
                val start = Instant.fromEpochMilliseconds(session.opensAt)
                val stop = Instant.fromEpochMilliseconds(session.closesAt)
                json("""{"contractMaturityId":601,"tradeDate":{"year":2026,"month":12,"day":${date.day}},"startTime":"$start","endTime":"$stop"}""")
            })
            for (year in 2025..2027) for (month in 1..12) for (name in NativeDelivery(year, month).names(root)) {
                referenceFixtures["contract/find?name=$name"] = JsonNull
            }
            referenceFixtures.putAll(mapOf(
                "product/find?name=$root" to json("""{"id":500,"name":"$root"}"""),
                "product/item?id=500" to json("""{"id":500,"name":"$root","exchange":"$exchange","currencyId":1,"productType":"Futures","tickSize":0.25,"valuePerPoint":50}"""),
                "currency/item?id=1" to json("""{"id":1,"name":"USD"}"""),
                "contractMaturity/deps?masterid=500" to JsonArray(listOf(month(601, expiry), month(602, nextExpiry))),
                "contract/ldeps?masterids=601,602" to JsonArray(listOf(a, b)),
                "contract/find?name=$active" to a,
                "contract/find?name=$next" to b,
                "tradingSession/ldeps?masterids=601,602" to hours,
            ))
            if (multiRoll) referenceFixtures.putAll(mapOf(
                "contract/find?name=${root}Z6" to retired[0], "contract/find?name=${root}U6" to retired[1],
                "contractMaturity/item?id=603" to month(603, "2026-12-18"),
                "contractMaturity/item?id=604" to month(604, "2026-09-18"),
                "tradingSession/ldeps?masterids=601,602,603,604" to hours,
            ))
            if (earlierQuarter) {
                referenceFixtures["contract/find?name=${root}M6"] = contract(505, "${root}M6", 605)
                referenceFixtures["contractMaturity/item?id=605"] = month(605, "2026-06-19")
                referenceFixtures["tradingSession/ldeps?masterids=601,602,603,604,605"] = hours
            }
            quoteFixture = { 501L to now() }
            chartFixture = { request ->
                val symbol = request.str("symbol").orEmpty()
                val kind = request.getValue("chartDescription").jsonObject.str("underlyingType").orEmpty()
                val daily = kind == "DailyBar"
                chartRequests += symbol to kind
                val range = request.getValue("timeRange").jsonObject
                val from = range.str("asFarAsTimestamp")?.let(::stamp) ?: 0
                val until = range.str("closestTimestamp")?.let(::stamp) ?: now()
                JsonArray(historyDays.flatMap { day ->
                    if (daily && day == missingVolume && symbol == "503") return@flatMap emptyList()
                    val session = requireNotNull(reviewedGlobexSession(product, day))
                    val times = when {
                        daily -> listOf(nativeDateStamp(day))
                        multiRoll -> generateSequence(session.opensAt) { it + hour }.takeWhile { it < session.closesAt }
                            .filter(session::contains).toList()
                        else -> listOf(nativeDateStamp(day) + 18 * hour)
                    }
                    val expected = when {
                        !multiRoll -> "501"
                        earlierQuarter && day < LocalDate(2026, 6, 12) -> "505"
                        day < LocalDate(2026, 9, 15) -> "504"
                        day < LocalDate(2026, 12, 11) -> "503"
                        else -> "501"
                    }
                    val volume = if (symbol == expected || !multiRoll && symbol == active) 100 else 10
                    val price = when (symbol) { "504" -> 5900; "503" -> 5910; else -> 5925 }
                    times.filter { it in from..until }.map { time ->
                        json("""{"timestamp":"${Instant.fromEpochMilliseconds(time)}","open":$price,"high":$price,"low":$price,"close":$price,"upVolume":$volume,"downVolume":0}""")
                    }
                })
            }
        }

        suspend fun connect(): TradovateBroker {
            val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-calendar-fixture-token", null, 42, "fixture", 4_102_444_800_000)
            val background = scope.backgroundScope.coroutineContext
            val brokerScope = CoroutineScope(background + SupervisorJob(background[Job]))
            val broker = TradovateBroker(session, wire, brokerScope, now = ::now, candleCacheStore = store, chartCacheBars = 100)
            broker.connect()
            broker.configureNativeFutures(NativeFuturesMode.UNADJUSTED, false)
            broker.watch(alias, Timeframe.H1)
            scope.advanceTimeBy(10_000)
            scope.runCurrent()
            assertEquals(active, broker.nativeStatus(alias)?.active?.symbol, broker.nativeStatus(alias)?.detail)
            return broker
        }
    }

    @Test fun esHourlyLeftPageUsesLongerHistoryThanTheThreeDayBrokerCalendar() = runTest {
        val market = Market(this)
        val broker = market.connect()
        val from = stamp("2026-12-03T00:00:00Z")
        val end = stamp("2026-12-08T00:00:00Z")
        val past = async { broker.historicalRange(market.alias, Timeframe.H1, from, end) }
        advanceTimeBy(20_000)
        val page = past.await()
        println("CALENDAR_REGRESSION ${market.alias} H1 ${Instant.fromEpochMilliseconds(from)} ${Instant.fromEpochMilliseconds(end)} candles=${page.candles.size} status=${page.status} warning=${page.warning}")
        assertEquals(3, page.candles.size, page.warning)
        assertEquals(stamp("2026-12-03T18:00:00Z"), page.candles.first().timeMs)
        assertEquals("ESZ6", broker.nativeStatus(market.alias)?.active?.symbol)
        assertTrue(market.wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun esAndNqOlderLedgerExpansionKeepsCurrentChartAndMonth() = runTest {
        for (root in listOf("ES", "NQ")) {
            val market = Market(this, root, multiRoll = true, earlierQuarter = true)
            val broker = market.connect()
            val mode = NativeFuturesMode.UNADJUSTED
            val route = assertNotNull(broker.nativeStatus(market.alias))
            val liveChecksBefore = market.wire.requests.count { it.path.startsWith("contractMaturity/deps") }
            // First confirm the recent cut. Its discovery can legitimately correct bars
            // which were previously shown under the provisional timeline.
            val firstPage = async { broker.historicalRange(market.alias, Timeframe.H1, stamp("2026-09-10T00:00:00Z"),
                stamp("2026-10-15T00:00:00Z")) }
            advanceTimeBy(20_000)
            assertTrue(firstPage.await().candles.isNotEmpty())
            // The broker projects on a real dispatcher while the fixture clock is virtual.
            // Give both schedulers a bounded opportunity to publish the corrected recent view.
            var checks = 0
            while (broker.nativeChartSnapshot(market.alias, Timeframe.H1, mode)?.version?.ready != true && checks++ < 120) {
                advanceTimeBy(1_000)
                runCurrent()
                withContext(Dispatchers.Default) { delay(5) }
            }
            val recent = assertNotNull(broker.nativeChartSnapshot(market.alias, Timeframe.H1, mode))
            assertTrue(recent.version.ready)
            assertTrue(recent.candles.isNotEmpty())
            val page = async { broker.historicalRange(market.alias, Timeframe.H1, stamp("2026-08-13T00:00:00Z"),
                stamp("2026-08-25T00:00:00Z")) }
            advanceTimeBy(20_000)
            val result = page.await()
            val updated = assertNotNull(broker.nativeChartSnapshot(market.alias, Timeframe.H1, mode))
            assertTrue(result.candles.firstOrNull()?.timeMs?.let { it < stamp("2026-08-14T00:00:00Z") } == true, result.warning)
            assertTrue(updated.version.ready)
            assertTrue(updated.version.ledgerRevision > recent.version.ledgerRevision)
            assertEquals(recent.candles, updated.candles)
            assertEquals(recent.sourceRevisionFingerprint, updated.sourceRevisionFingerprint)
            assertEquals(route.active, broker.nativeStatus(market.alias)?.active)
            assertEquals(route.generation, broker.nativeStatus(market.alias)?.generation)
            assertEquals(liveChecksBefore, market.wire.requests.count { it.path.startsWith("contractMaturity/deps") })
            broker.disconnect()
            runCurrent()
        }
    }

    @Test fun nqGoldAndCrudeRecoverDecemberHistoryAndReuseItAfterRestart() = runTest {
        val from = stamp("2026-12-03T00:00:00Z")
        val end = stamp("2026-12-08T00:00:00Z")
        for (root in listOf("NQ", "GC", "CL")) {
            val market = Market(this, root)
            val broker = market.connect()
            val generation = broker.nativeStatus(market.alias)?.generation
            val request = async { broker.historicalRange(market.alias, Timeframe.H1, from, end) }
            advanceTimeBy(20_000)
            val result = request.await()
            assertEquals(3, result.candles.size, "${market.alias} ${result.warning}")
            assertEquals(HistoricalRangeStatus.COMPLETE, result.status)
            assertFalse(result.cacheable)
            assertEquals(generation, broker.nativeStatus(market.alias)?.generation)
            broker.disconnect()
            runCurrent()

            val reopened = Market(this, root, market.store)
            val connection = reopened.connect()
            val read = async { connection.historicalRange(market.alias, Timeframe.H1, from, end) }
            advanceTimeBy(20_000)
            val restored = read.await()
            assertEquals(result.candles, restored.candles, restored.warning)
            assertEquals(3, restored.requestStatistics?.cachedBars)
            val trace = Json.parseToJsonElement(assertNotNull(market.store.rows[NATIVE_HISTORY_DIAGNOSTICS])).jsonArray
                .map { it.jsonObject }.last { it.str("stage") == "page" && it.str("symbol") == market.alias }
            assertEquals(3L, trace.long("published"))
            assertTrue(trace.getValue("requestDetails").jsonArray.all { it.jsonObject.str("period") == "DailyBar/1" })
            assertContains(trace.getValue("bounds").jsonObject.getValue("start").jsonObject.str("exchange").orEmpty(), "America/Chicago")
            assertFalse(trace.toString().contains("synthetic-calendar-fixture-token"))
            val left = async { connection.historicalRange(market.alias, Timeframe.H1, stamp("2026-12-01T00:00:00Z"), from) }
            advanceTimeBy(20_000)
            assertEquals(stamp("2026-12-01T18:00:00Z"), left.await().candles.first().timeMs)
            connection.disconnect()
            runCurrent()
        }
    }

    @Test fun retiredMesMonthsPassBothSeptemberBoundariesWithSameDayCloses() = runTest {
        val market = Market(this, root = "MES", multiRoll = true)
        val broker = market.connect()
        val live = broker.nativeStatus(market.alias)
        val from = stamp("2026-09-03T00:00:00Z")
        val end = stamp("2026-12-16T21:00:00Z")
        val query = async { broker.nativeHistory(market.alias, Timeframe.H1, from, end) }
        advanceTimeBy(35_000)
        val page = assertNotNull(query.await())
        assertEquals(listOf("MESU6", "MESZ6", "MESH7"), page.sourceBars.map { it.contract.symbol }.distinct(), page.warning)
        assertEquals(2, page.timeline.boundaries.size)
        assertEquals(listOf(10_000_000L, 15_000_000L), page.records.map { it.evidence.difference })
        assertTrue(page.records.all { it.evidence.old.type == FuturesReferencePriceType.DAILY_CLOSE &&
            it.evidence.old.tradingDate == it.evidence.boundary.referenceDate })
        val raw = page.project(Timeframe.H1, NativeFuturesMode.UNADJUSTED, market.now())
        val adjusted = page.project(Timeframe.H1, NativeFuturesMode.BACK_ADJUSTED, market.now())
        assertTrue(adjusted.adjustmentComplete)
        assertEquals(raw.candles.map(Candle::timeMs), adjusted.candles.map(Candle::timeMs))
        assertTrue(adjusted.candles.all { it.close == 5_925_000_000L })
        assertEquals(from, adjusted.candles.first().timeMs)
        assertTrue(adjusted.candles.size > 1_000)
        assertEquals(live, broker.nativeStatus(market.alias))
        assertTrue(market.chartRequests.any { it.first == "504" })

        broker.configureNativeFutures(NativeFuturesMode.BACK_ADJUSTED, false)
        advanceTimeBy(10_000)
        val pageRequest = async { broker.historicalRange(market.alias, Timeframe.H1, from, end) }
        advanceTimeBy(30_000)
        assertEquals(adjusted.candles, pageRequest.await().candles)
        assertEquals(live?.active, broker.nativeStatus(market.alias)?.active)
        assertTrue(market.wire.requests.none { it.path.startsWith("order/") })
    }

    @Test fun missingMesComparisonCannotPublishTheEarlierMonthAsVerified() = runTest {
        val date = LocalDate(2026, 9, 11)
        val market = Market(this, root = "MES", multiRoll = true, missingVolume = date)
        val broker = market.connect()
        val from = stamp("2026-09-03T00:00:00Z")
        val result = async { broker.nativeHistory(market.alias, Timeframe.H1, from, stamp("2026-12-16T21:00:00Z")) }
        advanceTimeBy(40_000)
        val page = assertNotNull(result.await())
        assertTrue(page.sourceBars.isNotEmpty())
        assertTrue(page.sourceBars.none { it.candle.timeMs < stamp("2026-09-11T21:00:00Z") })
        assertTrue(page.missing.any { it.start == from })
        assertEquals("MESH7", broker.nativeStatus(market.alias)?.active?.symbol)
        val logs = assertNotNull(market.store.rows[NATIVE_HISTORY_DIAGNOSTICS])
        assertContains(logs, "volumeWindows")
        assertTrue(page.timeline.boundaries.none { it.old.broker.symbol == "MESU6" })
    }

    @Test fun exchangeHoursUseChicagoDstAndThePublishedThanksgivingSessions() {
        fun session(exchange: String, root: String, date: String) =
            reviewedGlobexSession(FuturesProductId(exchange, root, "America/Chicago"), LocalDate.parse(date))
        val summer = assertNotNull(session("CME", "ES", "2026-10-30"))
        val winter = assertNotNull(session("CME", "ES", "2026-11-02"))
        assertEquals(stamp("2026-10-29T22:00:00Z"), summer.opensAt)
        assertEquals(stamp("2026-11-01T23:00:00Z"), winter.opensAt)
        assertEquals(stamp("2026-03-08T22:00:00Z"), session("CME", "NQ", "2026-03-09")?.opensAt)
        assertNull(session("CME", "ES", "2026-11-01"))
        assertNull(session("CME", "ES", "2026-09-07"))
        val labor = assertNotNull(session("CME", "MES", "2026-09-08"))
        assertEquals(stamp("2026-09-06T22:00:00Z"), labor.opensAt)
        assertTrue(labor.contains(stamp("2026-09-07T16:00:00Z")))
        assertFalse(labor.contains(stamp("2026-09-07T18:00:00Z")))
        assertTrue(assertNotNull(session("NYMEX", "CL", "2026-09-08")).contains(stamp("2026-09-07T18:00:00Z")))
        assertNotNull(session("CME", "ES", "2025-12-31"))
        assertNull(session("CME", "ES", "2026-01-01"))
        assertEquals(stamp("2026-01-01T23:00:00Z"), session("CME", "ES", "2026-01-02")?.opensAt)
        assertEquals(stamp("2026-12-24T18:15:00Z"), session("CME", "ES", "2026-12-24")?.closesAt)
        assertNull(session("CME", "ES", "2026-11-26"))
        val friday = assertNotNull(session("CME", "ES", "2026-11-27"))
        assertEquals(stamp("2026-11-27T18:15:00Z"), friday.closesAt)
        assertTrue(friday.contains(stamp("2026-11-26T16:00:00Z")))
        assertFalse(friday.contains(stamp("2026-11-26T20:00:00Z")))
        val commodityClose = stamp("2026-11-27T19:45:00Z")
        assertEquals(commodityClose, session("NYMEX", "CL", "2026-11-27")?.closesAt)
        assertEquals(commodityClose, session("COMEX", "GC", "2026-11-27")?.closesAt)
    }
}
